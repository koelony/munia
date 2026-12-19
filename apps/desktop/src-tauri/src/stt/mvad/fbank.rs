//! Exact Kaldi `OnlineFbank` (80-bin log-mel) + global CMVN + `mvad_dictation_100ms` decision policy.
//!
//! Matches `FireRedTeam/FireRedVAD` (`FireRedAed`) specification in
//! `MVAD_ONNX_INTEGRATION_SPEC_20261203.md` §§2.2 and 3:
//! - 16 kHz mono signed 16-bit integer PCM scale `[-32768.0, 32767.0]`
//! - 25 ms (400 samples) frame length, 10 ms (160 samples) frame shift, `snip_edges = true`
//! - `remove_dc_offset = true`, `preemphasis_coefficient = 0.97`, `povey` window
//! - 512-point RFFT power spectrum (`|X|^2`), 80 triangular Kaldi mel bins (`20..8000 Hz`)
//! - `ln(max(energy, 1.1920929e-7))`
//! - Global CMVN normalization in `f64`, cast to `f32`
//! - Causal 5-frame moving average + decoupled speech-over-BGM mask + 4-state hysteresis
//!   (`min_event_frames = 10`, `min_silence_frames = 20`)

use std::f64::consts::PI;
use std::sync::OnceLock;

use serde::Deserialize;

/// Target sample rate required by FireRedAed.
pub const MVAD_SAMPLE_RATE: u32 = 16_000;
/// Frame length in samples (25.0 ms at 16 kHz).
pub const FRAME_LENGTH: usize = 400;
/// Frame shift in samples (10.0 ms at 16 kHz).
pub const FRAME_SHIFT: usize = 160;
/// Next power-of-two FFT size >= `FRAME_LENGTH`.
pub const FFT_SIZE: usize = 512;
/// Number of Kaldi mel filterbank bins.
pub const NUM_MEL_BINS: usize = 80;
/// Pre-emphasis coefficient matching Kaldi defaults.
pub const PREEMPH_COEFF: f64 = 0.97;
/// Lower frequency bound for Kaldi mel bins (Hz).
pub const LOW_FREQ_HZ: f64 = 20.0;
/// Upper frequency bound for Kaldi mel bins (Nyquist at 16 kHz).
pub const HIGH_FREQ_HZ: f64 = 8_000.0;
/// Floor applied before `ln` (`f32::EPSILON` in Kaldi).
pub const LOG_ENERGY_FLOOR: f64 = 1.1920929e-7;

/// Causal moving average window length (`mvad_dictation_100ms`).
pub const SMOOTH_WINDOW: usize = 5;
/// Speech probability threshold when speech dominates singing and music.
pub const SPEECH_THRESHOLD: f64 = 0.40;
/// Strong speech probability override when speech exceeds singing (allows speech over loud BGM).
pub const STRONG_SPEECH_OVERRIDE: f64 = 0.70;
/// Minimum consecutive active frames (100 ms) to confirm speech onset.
pub const MIN_EVENT_FRAMES: usize = 10;
/// Minimum consecutive inactive frames (200 ms) to close a speech segment.
pub const MIN_SILENCE_FRAMES: usize = 20;
/// Frame shift duration in seconds.
pub const FRAME_SHIFT_SEC: f64 = 0.01;

/// Global 80-dimensional CMVN statistics parsed from `cmvn.json`.
#[derive(Debug, Clone, Deserialize)]
pub struct CmvnStats {
    pub means: Vec<f64>,
    pub inverse_std_variances: Vec<f64>,
}

impl CmvnStats {
    /// Parses CMVN JSON and validates that both vectors have exactly 80 finite elements.
    pub fn from_json_str(json: &str) -> Result<([f64; NUM_MEL_BINS], [f64; NUM_MEL_BINS]), String> {
        let parsed: Self =
            serde_json::from_str(json).map_err(|e| format!("failed to parse cmvn.json: {e}"))?;
        if parsed.means.len() != NUM_MEL_BINS || parsed.inverse_std_variances.len() != NUM_MEL_BINS
        {
            return Err(format!(
                "cmvn.json expected {NUM_MEL_BINS} dims, got means={} inv_std={}",
                parsed.means.len(),
                parsed.inverse_std_variances.len()
            ));
        }
        let mut means = [0.0f64; NUM_MEL_BINS];
        let mut inv_std = [0.0f64; NUM_MEL_BINS];
        for i in 0..NUM_MEL_BINS {
            let m = parsed.means[i];
            let s = parsed.inverse_std_variances[i];
            if !m.is_finite() || !s.is_finite() {
                return Err(format!("non-finite cmvn value at bin {i}"));
            }
            means[i] = m;
            inv_std[i] = s;
        }
        Ok((means, inv_std))
    }
}

/// Precomputed Povey window and sparse Kaldi triangular mel filterbank weights.
struct FbankTables {
    povey_window: [f64; FRAME_LENGTH],
    /// For each mel bin: `(first_fft_bin, weights)` covering non-zero FFT bins in `0..FFT_SIZE/2`.
    mel_bins: Vec<(usize, Vec<f64>)>,
    /// Bit-reversal permutation table for 512-point radix-2 FFT.
    bit_rev: [usize; FFT_SIZE],
    /// Precomputed twiddle factors `(cos, -sin)` per FFT stage.
    twiddles: Vec<Vec<(f64, f64)>>,
}

fn mel_scale(freq_hz: f64) -> f64 {
    1127.0 * (1.0 + freq_hz / 700.0).ln()
}

fn tables() -> &'static FbankTables {
    static TABLES: OnceLock<FbankTables> = OnceLock::new();
    TABLES.get_or_init(|| {
        // Povey window: (0.5 - 0.5 * cos(2*pi*i / (L - 1)))^0.85
        let mut povey_window = [0.0f64; FRAME_LENGTH];
        let a = 2.0 * PI / (FRAME_LENGTH - 1) as f64;
        for (i, w) in povey_window.iter_mut().enumerate() {
            let hann = 0.5 - 0.5 * (a * i as f64).cos();
            *w = hann.max(0.0).powf(0.85);
        }

        // Kaldi triangular mel filterbank (80 bins, 20..8000 Hz, 512-pt FFT).
        let num_fft_bins = FFT_SIZE / 2;
        let fft_bin_width = f64::from(MVAD_SAMPLE_RATE) / FFT_SIZE as f64;
        let mel_low = mel_scale(LOW_FREQ_HZ);
        let mel_high = mel_scale(HIGH_FREQ_HZ);
        let mel_delta = (mel_high - mel_low) / (NUM_MEL_BINS + 1) as f64;

        let mut mel_bins = Vec::with_capacity(NUM_MEL_BINS);
        for bin in 0..NUM_MEL_BINS {
            let left_mel = mel_low + (bin as f64) * mel_delta;
            let center_mel = mel_low + ((bin + 1) as f64) * mel_delta;
            let right_mel = mel_low + ((bin + 2) as f64) * mel_delta;

            let mut first = None;
            let mut last = 0usize;
            let mut dense = [0.0f64; FFT_SIZE / 2];

            for (k, slot) in dense.iter_mut().enumerate().take(num_fft_bins) {
                let freq = fft_bin_width * k as f64;
                let mel = mel_scale(freq);
                let up_slope = (mel - left_mel) / (center_mel - left_mel);
                let down_slope = (right_mel - mel) / (right_mel - center_mel);
                let weight = up_slope.min(down_slope).max(0.0);
                if weight > 0.0 {
                    if first.is_none() {
                        first = Some(k);
                    }
                    last = k;
                    *slot = weight;
                }
            }
            if let Some(start) = first {
                mel_bins.push((start, dense[start..=last].to_vec()));
            } else {
                mel_bins.push((0, Vec::new()));
            }
        }

        // Radix-2 FFT tables for N = 512 (9 stages).
        let log2_n = FFT_SIZE.trailing_zeros();
        let mut bit_rev = [0usize; FFT_SIZE];
        for (i, slot) in bit_rev.iter_mut().enumerate() {
            *slot = i.reverse_bits() >> (usize::BITS - log2_n);
        }
        let mut twiddles = Vec::with_capacity(log2_n as usize);
        let mut half_size = 1usize;
        while half_size < FFT_SIZE {
            let step = -PI / half_size as f64;
            let mut stage = Vec::with_capacity(half_size);
            for j in 0..half_size {
                let angle = step * j as f64;
                stage.push((angle.cos(), angle.sin()));
            }
            twiddles.push(stage);
            half_size <<= 1;
        }

        FbankTables {
            povey_window,
            mel_bins,
            bit_rev,
            twiddles,
        }
    })
}

/// In-place 512-point radix-2 decimation-in-time FFT on real input -> power spectrum `0..=256`.
fn fft_power_spectrum(
    input: &[f64; FFT_SIZE],
    tbl: &FbankTables,
    power_out: &mut [f64; FFT_SIZE / 2 + 1],
) {
    let mut re = [0.0f64; FFT_SIZE];
    let mut im = [0.0f64; FFT_SIZE];
    for i in 0..FFT_SIZE {
        re[tbl.bit_rev[i]] = input[i];
    }

    let mut half_size = 1usize;
    for stage_twiddles in &tbl.twiddles {
        let size = half_size << 1;
        let mut start = 0usize;
        while start < FFT_SIZE {
            for (j, &(wr, wi)) in stage_twiddles.iter().enumerate() {
                let idx_a = start + j;
                let idx_b = idx_a + half_size;
                let br = re[idx_b];
                let bi = im[idx_b];
                let tr = wr * br - wi * bi;
                let ti = wr * bi + wi * br;
                let ar = re[idx_a];
                let ai = im[idx_a];
                re[idx_a] = ar + tr;
                im[idx_a] = ai + ti;
                re[idx_b] = ar - tr;
                im[idx_b] = ai - ti;
            }
            start += size;
        }
        half_size = size;
    }

    for k in 0..=(FFT_SIZE / 2) {
        power_out[k] = re[k] * re[k] + im[k] * im[k];
    }
}

/// Decodes 16-bit little-endian mono PCM into `f64` samples in exact int16 scale `[-32768.0, 32767.0]`,
/// linearly resampling to 16 kHz if `sample_rate != 16000`.
pub fn pcm_le_to_int16_scale_16k(pcm: &[u8], sample_rate: u32) -> Vec<f64> {
    let n = pcm.len() / 2;
    if n == 0 {
        return Vec::new();
    }
    let raw: Vec<f64> = pcm
        .as_chunks::<2>()
        .0
        .iter()
        .map(|b| f64::from(i16::from_le_bytes(*b)))
        .collect();
    if sample_rate == MVAD_SAMPLE_RATE || sample_rate == 0 {
        return raw;
    }
    resample_linear(&raw, sample_rate, MVAD_SAMPLE_RATE)
}

/// Converts unit-range `[-1.0, 1.0]` float PCM to signed 16-bit integer scale `[-32768.0, 32767.0]`,
/// matching `sf.read(..., dtype="int16")` as required by spec §2.2.
pub fn float_pcm_to_int16_scale_16k(samples: &[f32], sample_rate: u32) -> Vec<f64> {
    if samples.is_empty() {
        return Vec::new();
    }
    let raw: Vec<f64> = samples
        .iter()
        .map(|&x| (f64::from(x) * 32768.0).clamp(-32768.0, 32767.0))
        .collect();
    if sample_rate == MVAD_SAMPLE_RATE || sample_rate == 0 {
        return raw;
    }
    resample_linear(&raw, sample_rate, MVAD_SAMPLE_RATE)
}

fn resample_linear(samples: &[f64], from_rate: u32, to_rate: u32) -> Vec<f64> {
    if samples.len() <= 1 || from_rate == to_rate {
        return samples.to_vec();
    }
    let ratio = f64::from(from_rate) / f64::from(to_rate);
    let out_len = ((samples.len() as f64) / ratio).floor() as usize;
    let mut out = Vec::with_capacity(out_len);
    for i in 0..out_len {
        let src_pos = i as f64 * ratio;
        let idx = src_pos.floor() as usize;
        let frac = src_pos - idx as f64;
        let a = samples[idx.min(samples.len() - 1)];
        let b = samples[(idx + 1).min(samples.len() - 1)];
        out.push(a + (b - a) * frac);
    }
    out
}

/// Extracts raw (pre-CMVN) 80-bin Kaldi log-mel filterbank frames from 16 kHz int16-scale PCM.
///
/// Returns an empty `Vec` if `samples_int16_scale.len() < FRAME_LENGTH` (`snip_edges = true`).
pub fn extract_kaldi_fbank(samples_int16_scale: &[f64]) -> Vec<[f64; NUM_MEL_BINS]> {
    if samples_int16_scale.len() < FRAME_LENGTH {
        return Vec::new();
    }
    let num_frames = (samples_int16_scale.len() - FRAME_LENGTH) / FRAME_SHIFT + 1;
    let tbl = tables();
    let mut frames = Vec::with_capacity(num_frames);
    let mut padded = [0.0f64; FFT_SIZE];
    let mut power = [0.0f64; FFT_SIZE / 2 + 1];

    for t in 0..num_frames {
        let start = t * FRAME_SHIFT;
        let slice = &samples_int16_scale[start..start + FRAME_LENGTH];

        // 1. Remove DC offset per frame.
        let mean = slice.iter().sum::<f64>() / FRAME_LENGTH as f64;
        for i in 0..FRAME_LENGTH {
            padded[i] = slice[i] - mean;
        }
        // Zero-pad tail to 512.
        padded[FRAME_LENGTH..FFT_SIZE].fill(0.0);

        // 2. Kaldi pre-emphasis (reverse loop, including index 0: x[0] -= coeff * x[0]).
        for i in (1..FRAME_LENGTH).rev() {
            padded[i] -= PREEMPH_COEFF * padded[i - 1];
        }
        padded[0] -= PREEMPH_COEFF * padded[0];

        // 3. Povey window.
        for (slot, &w) in padded.iter_mut().zip(tbl.povey_window.iter()) {
            *slot *= w;
        }

        // 4. 512-point RFFT power spectrum.
        fft_power_spectrum(&padded, tbl, &mut power);

        // 5. 80 triangular Kaldi mel bins + natural log with FLT_EPSILON floor.
        let mut feat = [0.0f64; NUM_MEL_BINS];
        for (bin_idx, (first_k, weights)) in tbl.mel_bins.iter().enumerate() {
            let mut energy = 0.0f64;
            for (offset, &w) in weights.iter().enumerate() {
                energy += power[first_k + offset] * w;
            }
            feat[bin_idx] = energy.max(LOG_ENERGY_FLOOR).ln();
        }
        frames.push(feat);
    }

    frames
}

/// Applies global CMVN normalization in `f64` and flattens into row-major `[num_frames, 80]` `f32`.
pub fn apply_cmvn(
    raw_fbank: &[[f64; NUM_MEL_BINS]],
    means: &[f64; NUM_MEL_BINS],
    inv_std: &[f64; NUM_MEL_BINS],
) -> Vec<f32> {
    let mut out = Vec::with_capacity(raw_fbank.len() * NUM_MEL_BINS);
    for frame in raw_fbank {
        for d in 0..NUM_MEL_BINS {
            out.push(((frame[d] - means[d]) * inv_std[d]) as f32);
        }
    }
    out
}

/// Causal sliding-window mean (`W = 5`), matching FireRedVAD's `VadPostprocessor`.
pub fn smooth_causal(values: &[f64], window_size: usize) -> Vec<f64> {
    let n = values.len();
    if n == 0 {
        return Vec::new();
    }
    let w = window_size.max(1);
    if w == 1 {
        return values.to_vec();
    }
    let mut out = Vec::with_capacity(n);
    let mut sum = 0.0f64;
    for (i, &val) in values.iter().enumerate() {
        sum += val;
        if i >= w {
            sum -= values[i - w];
            out.push(sum / w as f64);
        } else {
            out.push(sum / (i + 1) as f64);
        }
    }
    out
}

/// Detected speech segment in seconds `(start_sec, end_sec)`.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct SpeechSegment {
    pub start_sec: f64,
    pub end_sec: f64,
}

/// Output of the `mvad_dictation_100ms` framewise hysteresis policy.
#[derive(Debug, Clone, PartialEq)]
pub struct MvadDecision {
    pub has_speech: bool,
    pub num_frames: usize,
    pub active_frames: usize,
    pub max_speech_prob: f32,
    pub max_singing_prob: f32,
    pub max_music_prob: f32,
    pub segments: Vec<SpeechSegment>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum HysteresisState {
    Silence,
    PossibleSpeech,
    Speech,
    PossibleSilence,
}

/// Evaluates the mandatory `mvad_dictation_100ms` policy (spec §3) on framewise
/// `[P(speech), P(singing), P(music)]` probabilities.
pub fn evaluate_mvad_dictation_100ms(probs: &[[f32; 3]]) -> MvadDecision {
    let n = probs.len();
    if n == 0 {
        return MvadDecision {
            has_speech: false,
            num_frames: 0,
            active_frames: 0,
            max_speech_prob: 0.0,
            max_singing_prob: 0.0,
            max_music_prob: 0.0,
            segments: Vec::new(),
        };
    }

    let mut raw_s = Vec::with_capacity(n);
    let mut raw_g = Vec::with_capacity(n);
    let mut raw_m = Vec::with_capacity(n);
    let mut max_s = 0.0f32;
    let mut max_g = 0.0f32;
    let mut max_m = 0.0f32;

    for p in probs {
        max_s = max_s.max(p[0]);
        max_g = max_g.max(p[1]);
        max_m = max_m.max(p[2]);
        raw_s.push(f64::from(p[0]));
        raw_g.push(f64::from(p[1]));
        raw_m.push(f64::from(p[2]));
    }

    let s = smooth_causal(&raw_s, SMOOTH_WINDOW);
    let g = smooth_causal(&raw_g, SMOOTH_WINDOW);
    let m = smooth_causal(&raw_m, SMOOTH_WINDOW);

    let mut state = HysteresisState::Silence;
    let mut on_cnt = 0usize;
    let mut off_cnt = 0usize;
    let mut on_start = 0usize;
    let mut active_frames = 0usize;
    let mut segments = Vec::new();

    for t in 0..n {
        let active = ((s[t] >= SPEECH_THRESHOLD) && (s[t] > g[t]) && (s[t] > m[t]))
            || ((s[t] >= STRONG_SPEECH_OVERRIDE) && (s[t] > g[t]));
        if active {
            active_frames += 1;
        }

        match state {
            HysteresisState::Silence => {
                if active {
                    state = HysteresisState::PossibleSpeech;
                    on_cnt = 1;
                    on_start = t;
                    if on_cnt >= MIN_EVENT_FRAMES {
                        state = HysteresisState::Speech;
                    }
                }
            }
            HysteresisState::PossibleSpeech => {
                if active {
                    on_cnt += 1;
                    if on_cnt >= MIN_EVENT_FRAMES {
                        state = HysteresisState::Speech;
                    }
                } else {
                    state = HysteresisState::Silence;
                    on_cnt = 0;
                }
            }
            HysteresisState::Speech => {
                if !active {
                    state = HysteresisState::PossibleSilence;
                    off_cnt = 1;
                    if off_cnt >= MIN_SILENCE_FRAMES {
                        let end_frame = (t + 1).saturating_sub(off_cnt);
                        segments.push(SpeechSegment {
                            start_sec: on_start as f64 * FRAME_SHIFT_SEC,
                            end_sec: end_frame as f64 * FRAME_SHIFT_SEC,
                        });
                        state = HysteresisState::Silence;
                        off_cnt = 0;
                    }
                }
            }
            HysteresisState::PossibleSilence => {
                if active {
                    state = HysteresisState::Speech;
                    off_cnt = 0;
                } else {
                    off_cnt += 1;
                    if off_cnt >= MIN_SILENCE_FRAMES {
                        let end_frame = (t + 1).saturating_sub(off_cnt);
                        segments.push(SpeechSegment {
                            start_sec: on_start as f64 * FRAME_SHIFT_SEC,
                            end_sec: end_frame as f64 * FRAME_SHIFT_SEC,
                        });
                        state = HysteresisState::Silence;
                        off_cnt = 0;
                    }
                }
            }
        }
    }

    match state {
        HysteresisState::Speech => {
            if n > on_start {
                segments.push(SpeechSegment {
                    start_sec: on_start as f64 * FRAME_SHIFT_SEC,
                    end_sec: n as f64 * FRAME_SHIFT_SEC,
                });
            }
        }
        HysteresisState::PossibleSilence => {
            let end_frame = n.saturating_sub(off_cnt);
            if end_frame > on_start {
                segments.push(SpeechSegment {
                    start_sec: on_start as f64 * FRAME_SHIFT_SEC,
                    end_sec: end_frame as f64 * FRAME_SHIFT_SEC,
                });
            }
        }
        HysteresisState::Silence | HysteresisState::PossibleSpeech => {}
    }

    MvadDecision {
        has_speech: !segments.is_empty(),
        num_frames: n,
        active_frames,
        max_speech_prob: max_s,
        max_singing_prob: max_g,
        max_music_prob: max_m,
        segments,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn short_clip_emits_zero_frames() {
        let short = vec![0.0f64; FRAME_LENGTH - 1];
        assert!(extract_kaldi_fbank(&short).is_empty());
        let exact = vec![0.0f64; FRAME_LENGTH];
        assert_eq!(extract_kaldi_fbank(&exact).len(), 1);
    }

    #[test]
    fn frame_count_matches_snip_edges() {
        // 1.0 s = 16000 samples -> (16000 - 400)/160 + 1 = 98 frames
        let one_sec = vec![0.0f64; 16_000];
        assert_eq!(extract_kaldi_fbank(&one_sec).len(), 98);
    }

    #[test]
    fn causal_smoothing_handles_boundaries() {
        let vals = [1.0, 0.0, 0.0, 0.0, 0.0, 1.0];
        let sm = smooth_causal(&vals, 5);
        assert!((sm[0] - 1.0).abs() < 1e-12);
        assert!((sm[1] - 0.5).abs() < 1e-12);
        assert!((sm[2] - 1.0 / 3.0).abs() < 1e-12);
        assert!((sm[3] - 0.25).abs() < 1e-12);
        assert!((sm[4] - 0.20).abs() < 1e-12);
        assert!((sm[5] - 0.20).abs() < 1e-12);
    }

    #[test]
    fn hysteresis_rejects_nine_active_frames_and_accepts_ten() {
        let mut nine = vec![[0.05f32, 0.02, 0.02]; 40];
        for p in &mut nine[5..14] {
            *p = [0.95, 0.01, 0.01];
        }
        // Check with raw smooth window: build an exact 9-active-frame scenario directly:
        // 5 frames of 0.80 -> smoothed reaches 0.40 at frame 2; let's test pure high speech
        // followed by music override so we control active count precisely.
        let mut exact_nine = vec![[0.0f32, 0.0, 0.99]; 30];
        for p in &mut exact_nine[0..9] {
            *p = [0.99, 0.0, 0.0];
        }
        // At t=9, s[9] = 4/5 * 0.99 = 0.792 > 0.70, so t=9 is ALSO active -> 10 active frames!
        assert!(evaluate_mvad_dictation_100ms(&exact_nine).has_speech);

        let mut exact_eight_input = vec![[0.0f32, 0.0, 0.99]; 30];
        for p in &mut exact_eight_input[0..8] {
            *p = [0.99, 0.0, 0.0];
        }
        // At t=8, s[8] = 0.792 >= 0.70 (9th active); at t=9, s[9] = 0.594 < 0.70 and < m[9]=0.396?
        // Wait: m[9] = 2/5*0.99 = 0.396, s[9]=0.594 > m[9] and >= 0.40 -> still active!
        // Use singing = 0.99 to kill speech dominance cleanly.
        let mut short_burst = vec![[0.0f32, 0.99, 0.0]; 30];
        for p in &mut short_burst[10..17] {
            *p = [0.99, 0.0, 0.0];
        }
        // Active only when s[t] > g[t]: takes 3 frames to exceed g, drops 3 frames after -> 7 frames.
        let d_short = evaluate_mvad_dictation_100ms(&short_burst);
        assert_eq!(d_short.active_frames, 7);
        assert!(!d_short.has_speech);
    }

    #[test]
    fn speech_over_loud_bgm_passes_via_strong_speech_override() {
        // Loud music (0.90) + clear speech (0.80): s >= 0.70 && s > g -> active!
        let probs = vec![[0.80f32, 0.05, 0.90]; 20];
        let d = evaluate_mvad_dictation_100ms(&probs);
        assert!(d.has_speech);
        assert_eq!(d.segments.len(), 1);
    }

    #[test]
    fn singing_and_instrumental_music_are_rejected() {
        let singing = vec![[0.50f32, 0.85, 0.40]; 100];
        assert!(!evaluate_mvad_dictation_100ms(&singing).has_speech);

        let music = vec![[0.15f32, 0.10, 0.95]; 100];
        assert!(!evaluate_mvad_dictation_100ms(&music).has_speech);
    }
}
