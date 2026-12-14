//! FireRedAed mVAD (`0.589M` DFSMN, Apache-2.0) ONNX Runtime pre-ASR speech gate.
//!
//! Filters out music, singing, ambient sound, and room noise while preserving genuine user
//! dictation (including speech over background music) via the `mvad_dictation_100ms` framewise
//! hysteresis policy defined in `MVAD_ONNX_INTEGRATION_SPEC_20261203.md`.

pub mod fbank;

use std::sync::{Mutex, OnceLock};

use ort::environment::Environment;
use ort::session::{builder::GraphOptimizationLevel, Session};
use ort::value::TensorRef;

pub use fbank::{
    apply_cmvn, evaluate_mvad_dictation_100ms, extract_kaldi_fbank, float_pcm_to_int16_scale_16k,
    pcm_le_to_int16_scale_16k, CmvnStats, MvadDecision, SpeechSegment, MVAD_SAMPLE_RATE,
    NUM_MEL_BINS,
};

/// Embedded FireRedAed INT8 weight-only QDQ ONNX model (`0.72 MiB`, Apache-2.0).
pub const EMBEDDED_MODEL_BYTES: &[u8] =
    include_bytes!("../../../assets/mvad/firered_aed_int8.onnx");
/// Embedded 80-dim global CMVN statistics (`cmvn.json`).
pub const EMBEDDED_CMVN_JSON: &str = include_str!("../../../assets/mvad/cmvn.json");

/// Stateful ONNX Runtime session + global CMVN statistics for FireRedAed mVAD.
pub struct MvadGate {
    session: Session,
    cmvn_means: [f64; NUM_MEL_BINS],
    cmvn_inv_std: [f64; NUM_MEL_BINS],
}

impl MvadGate {
    /// Builds an `MvadGate` from raw ONNX model bytes and pre-parsed 80-dim CMVN stats.
    ///
    /// Session configuration follows spec §5.1:
    /// - `GraphOptimizationLevel::Level3` (`ORT_ENABLE_ALL`)
    /// - `intra_threads(1)`, `inter_threads(1)` (zero thread-pool contention with `llama-server`)
    fn shared_env() -> Result<&'static Environment, String> {
        static ENV: OnceLock<Result<Environment, String>> = OnceLock::new();
        match ENV.get_or_init(|| {
            ort::init()
                .with_name("munia-mvad")
                .build()
                .map_err(|e| format!("failed to initialize ONNX Runtime environment: {e}"))
        }) {
            Ok(env) => Ok(env),
            Err(err) => Err(err.clone()),
        }
    }

    pub fn load(
        onnx_bytes: &[u8],
        cmvn_means: [f64; NUM_MEL_BINS],
        cmvn_inv_std: [f64; NUM_MEL_BINS],
    ) -> Result<Self, String> {
        let env = Self::shared_env()?;
        let mut builder = Session::builder(env)
            .map_err(|e| format!("failed to create ONNX session builder: {e}"))?
            .with_optimization_level(GraphOptimizationLevel::Level3)
            .map_err(|e| format!("failed to set ORT optimization level: {e}"))?
            .with_intra_threads(1)
            .map_err(|e| format!("failed to set ORT intra threads: {e}"))?
            .with_inter_threads(1)
            .map_err(|e| format!("failed to set ORT inter threads: {e}"))?;
        let session = builder
            .commit_from_memory(onnx_bytes)
            .map_err(|e| format!("failed to load FireRedAed ONNX model: {e}"))?;
        Ok(Self {
            session,
            cmvn_means,
            cmvn_inv_std,
        })
    }

    /// Loads the embedded `firered_aed_int8.onnx` and `cmvn.json`.
    pub fn load_embedded() -> Result<Self, String> {
        let (means, inv_std) = CmvnStats::from_json_str(EMBEDDED_CMVN_JSON)?;
        Self::load(EMBEDDED_MODEL_BYTES, means, inv_std)
    }

    /// Runs CMVN + ONNX inference on pre-extracted 80-bin Kaldi log-fbank frames, returning
    /// framewise `[P(speech), P(singing), P(music)]` probabilities.
    pub fn infer_probs(
        &mut self,
        raw_fbank: &[[f64; NUM_MEL_BINS]],
    ) -> Result<Vec<[f32; 3]>, String> {
        let t = raw_fbank.len();
        if t == 0 {
            return Ok(Vec::new());
        }
        let feat = apply_cmvn(raw_fbank, &self.cmvn_means, &self.cmvn_inv_std);
        let input = TensorRef::from_array_view(([1usize, t, NUM_MEL_BINS], feat.as_slice()))
            .map_err(|e| format!("failed to build mVAD input tensor: {e}"))?;
        let outputs = self
            .session
            .run(ort::inputs!["feat" => input])
            .map_err(|e| format!("mVAD ONNX inference failed: {e}"))?;
        let (shape, data) = outputs["probs"]
            .try_extract_tensor::<f32>()
            .map_err(|e| format!("failed to extract mVAD probs tensor: {e}"))?;
        let expected_len = t * 3;
        if data.len() != expected_len {
            return Err(format!(
                "unexpected mVAD probs tensor shape {shape:?} (len={}, expected={expected_len})",
                data.len()
            ));
        }
        let mut probs = Vec::with_capacity(t);
        for chunk in data.chunks_exact(3) {
            probs.push([chunk[0], chunk[1], chunk[2]]);
        }
        Ok(probs)
    }

    /// Evaluates 16 kHz mono PCM already scaled to signed 16-bit integer range `[-32768.0, 32767.0]`.
    pub fn evaluate_int16_scale_16k(&mut self, samples: &[f64]) -> Result<MvadDecision, String> {
        let raw_fbank = extract_kaldi_fbank(samples);
        if raw_fbank.is_empty() {
            return Ok(evaluate_mvad_dictation_100ms(&[]));
        }
        let probs = self.infer_probs(&raw_fbank)?;
        Ok(evaluate_mvad_dictation_100ms(&probs))
    }

    /// Evaluates 16-bit little-endian mono PCM at `sample_rate` Hz.
    pub fn evaluate_pcm_le(
        &mut self,
        pcm: &[u8],
        sample_rate: u32,
    ) -> Result<MvadDecision, String> {
        let samples = pcm_le_to_int16_scale_16k(pcm, sample_rate);
        self.evaluate_int16_scale_16k(&samples)
    }
}

/// Shared lazily-initialized FireRedAed mVAD gate for the desktop process.
fn shared_gate() -> Result<&'static Mutex<MvadGate>, String> {
    static GATE: OnceLock<Result<Mutex<MvadGate>, String>> = OnceLock::new();
    match GATE.get_or_init(|| MvadGate::load_embedded().map(Mutex::new)) {
        Ok(gate) => Ok(gate),
        Err(err) => Err(err.clone()),
    }
}

/// Evaluates 16-bit little-endian mono PCM with the shared embedded FireRedAed INT8 mVAD gate.
pub fn evaluate_pcm_le(pcm: &[u8], sample_rate: u32) -> Result<MvadDecision, String> {
    let gate = shared_gate()?;
    let mut guard = gate.lock().unwrap_or_else(|e| e.into_inner());
    guard.evaluate_pcm_le(pcm, sample_rate)
}

/// Minimal RIFF/WAVE parser for 16-bit PCM mono WAV files (used by tests and offline parity tools).
pub fn parse_wav_pcm16_mono(wav: &[u8]) -> Result<(Vec<u8>, u32), String> {
    if wav.len() < 12 || &wav[0..4] != b"RIFF" || &wav[8..12] != b"WAVE" {
        return Err("not a RIFF/WAVE file".to_string());
    }
    let mut chunks = &wav[12..];
    let mut sample_rate = None;
    let mut channels = None;
    let mut bits_per_sample = None;
    let mut audio_format = None;
    let mut pcm_data = None;

    while chunks.len() >= 8 {
        let id = &chunks[0..4];
        let size = u32::from_le_bytes(chunks[4..8].try_into().unwrap()) as usize;
        if chunks.len() < 8 + size {
            return Err("truncated WAV chunk".to_string());
        }
        let body = &chunks[8..8 + size];
        if id == b"fmt " {
            if body.len() < 16 {
                return Err("truncated WAV fmt chunk".to_string());
            }
            audio_format = Some(u16::from_le_bytes([body[0], body[1]]));
            channels = Some(u16::from_le_bytes([body[2], body[3]]));
            sample_rate = Some(u32::from_le_bytes([body[4], body[5], body[6], body[7]]));
            bits_per_sample = Some(u16::from_le_bytes([body[14], body[15]]));
        } else if id == b"data" {
            pcm_data = Some(body.to_vec());
        }
        let padded = size + (size % 2);
        if chunks.len() < 8 + padded {
            break;
        }
        chunks = &chunks[8 + padded..];
    }

    if audio_format != Some(1) {
        return Err(format!("unsupported WAV audio format: {audio_format:?}"));
    }
    if channels != Some(1) {
        return Err(format!("expected mono WAV, got channels={channels:?}"));
    }
    if bits_per_sample != Some(16) {
        return Err(format!(
            "expected 16-bit PCM WAV, got bits={bits_per_sample:?}"
        ));
    }
    let sr = sample_rate.ok_or_else(|| "WAV missing fmt chunk".to_string())?;
    let data = pcm_data.ok_or_else(|| "WAV missing data chunk".to_string())?;
    Ok((data, sr))
}

#[cfg(test)]
mod tests {
    use std::path::Path;

    use serde::Deserialize;

    use super::*;
    use crate::stt::silence::pcm_tone;

    #[derive(Deserialize)]
    struct FixtureRef {
        file: String,
        num_frames: usize,
        has_speech: bool,
        fbank_sample_0: Vec<f64>,
        fbank_sample_mid: Vec<f64>,
        probs_max: [f32; 3],
    }

    #[test]
    fn embedded_fixtures_match_python_fbank_and_mvad_decisions() {
        let fixtures_dir = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/mvad");
        let ref_json = std::fs::read_to_string(fixtures_dir.join("reference.json"))
            .expect("missing mvad reference.json");
        let refs: Vec<FixtureRef> =
            serde_json::from_str(&ref_json).expect("invalid mvad reference.json");
        assert_eq!(refs.len(), 4);

        let mut gate = MvadGate::load_embedded().expect("embedded mVAD model must load");

        let mut max_fbank_diff = 0.0f64;
        for item in &refs {
            let wav = std::fs::read(fixtures_dir.join(&item.file))
                .unwrap_or_else(|e| panic!("failed to read fixture {}: {e}", item.file));
            let (pcm, sr) = parse_wav_pcm16_mono(&wav).expect("valid 16k mono PCM16 WAV");
            assert_eq!(sr, MVAD_SAMPLE_RATE);

            let samples = pcm_le_to_int16_scale_16k(&pcm, sr);
            let fb = extract_kaldi_fbank(&samples);
            assert_eq!(
                fb.len(),
                item.num_frames,
                "frame count mismatch for {}",
                item.file
            );

            for (d, &py_val) in item.fbank_sample_0.iter().enumerate() {
                let diff = (fb[0][d] - py_val).abs();
                max_fbank_diff = max_fbank_diff.max(diff);
            }
            let mid = fb.len() / 2;
            for (d, &py_val) in item.fbank_sample_mid.iter().enumerate() {
                let diff = (fb[mid][d] - py_val).abs();
                max_fbank_diff = max_fbank_diff.max(diff);
            }

            let decision = gate
                .evaluate_pcm_le(&pcm, sr)
                .expect("mVAD inference should succeed");
            assert_eq!(
                decision.has_speech,
                item.has_speech,
                "decision mismatch for {} (max_s={:.4}, max_g={:.4}, max_m={:.4})",
                item.file,
                decision.max_speech_prob,
                decision.max_singing_prob,
                decision.max_music_prob
            );
            assert!(
                (decision.max_speech_prob - item.probs_max[0]).abs() < 1e-2,
                "speech prob drift for {}: rust={} py={}",
                item.file,
                decision.max_speech_prob,
                item.probs_max[0]
            );
            assert!(
                (decision.max_music_prob - item.probs_max[2]).abs() < 1e-2,
                "music prob drift for {}: rust={} py={}",
                item.file,
                decision.max_music_prob,
                item.probs_max[2]
            );
        }

        assert!(
            max_fbank_diff < 1e-2,
            "Rust Kaldi fbank drifted too far from Python reference: max_abs_diff={max_fbank_diff}"
        );
    }

    #[test]
    fn pure_tone_and_short_clips_are_rejected_as_non_speech() {
        let tone = pcm_tone(0.3, 2.0, MVAD_SAMPLE_RATE);
        let tone_decision = evaluate_pcm_le(&tone, MVAD_SAMPLE_RATE).unwrap();
        assert!(
            !tone_decision.has_speech,
            "440 Hz tone should not be classified as speech: {tone_decision:?}"
        );

        let too_short = vec![0u8; 300 * 2];
        let short_decision = evaluate_pcm_le(&too_short, MVAD_SAMPLE_RATE).unwrap();
        assert_eq!(short_decision.num_frames, 0);
        assert!(!short_decision.has_speech);
    }
}
