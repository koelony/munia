//! The voice check shared by every speech provider.
//!
//! Whisper invents text ("Thank you.") for audio without speech, so a recording that does not
//! contain enough voice is never transcribed, whether it would be uploaded to a server or run
//! on this Mac.
//!
//! A single loud moment is not enough: the shortcut key's click, a bump on the desk or a USB
//! microphone's switch-on pop is loud for less than 100 ms. The check therefore:
//!
//! 1. ignores the first and last [`EDGE_IGNORE_MS`] (the key press and release clicks);
//! 2. measures the level of every [`WINDOW_MS`] window and takes the quiet end of them
//!    ([`NOISE_PERCENTILE`]) as the room's noise floor;
//! 3. counts a window as voiced when it is louder than [`ABSOLUTE_FLOOR_DB`] and at least
//!    [`ABOVE_NOISE_DB`] above the noise floor;
//! 4. needs at least [`MIN_VOICED_MS`] of voiced windows. That is more than two clicks can
//!    give, and less than one short word ("yes", "OK").

/// Length of one measuring window.
pub const WINDOW_MS: u32 = 20;
/// Ignored at the start and end of a recording: the shortcut key's press and release clicks.
pub const EDGE_IGNORE_MS: u32 = 80;
/// A voiced window must be louder than this, whatever the room noise.
pub const ABSOLUTE_FLOOR_DB: f64 = -45.0;
/// A voiced window must be this much louder than the noise floor.
pub const ABOVE_NOISE_DB: f64 = 12.0;
/// Windows microphones with OS noise suppression / low gain can keep quiet speech windows
/// between `-58` and `-45 dBFS` over a `-100 dBFS` noise floor.
pub const WINDOWS_ABSOLUTE_FLOOR_DB: f64 = -58.0;
/// Minimum voiced duration on Windows when strong SNR indicates real quiet speech rather
/// than momentary key clicks (`~20-40 ms`) or a mic bump (`~100 ms`).
pub const WINDOWS_SNR_MIN_VOICED_MS: u32 = 120;
/// Minimum peak-over-noise-floor separation required to accept sub-200 ms voiced audio on Windows.
pub const WINDOWS_MIN_SNR_DB: f64 = 20.0;
/// Ignore ultra-faint spikes even with `-100 dBFS` digital floor.
pub const WINDOWS_SNR_PEAK_FLOOR_DB: f64 = -55.0;
/// The noise floor is the level that this share of the windows stays below.
pub const NOISE_PERCENTILE: f64 = 0.10;
/// A recording needs this much voiced audio to count as speech. Measured: a key click gives
/// 20 ms, a mic bump 100 ms; "Yes." spoken 20 dB quieter than normal gives 300 ms.
pub const MIN_VOICED_MS: u32 = 200;
/// Level given to a window of digital silence, so the maths stays finite.
const SILENT_WINDOW_DB: f64 = -100.0;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SpeechProfile {
    MacOs,
    Windows,
    /// PCM captured by another device, independent of the host platform. Keep this
    /// profile in sync with Android's RelayVoice.
    Relay,
}

impl SpeechProfile {
    pub const fn current() -> Self {
        if cfg!(target_os = "windows") {
            Self::Windows
        } else {
            Self::MacOs
        }
    }

    const fn absolute_floor_db(self) -> f64 {
        match self {
            Self::MacOs | Self::Relay => ABSOLUTE_FLOOR_DB,
            Self::Windows => WINDOWS_ABSOLUTE_FLOOR_DB,
        }
    }
}

/// The numbers the voice check measured. Safe to log: it holds levels, not audio or text.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct VoiceActivity {
    /// Length of the whole recording.
    pub duration_ms: u32,
    /// Loudest window, edges excluded (dBFS).
    pub peak_db: f64,
    /// Quiet end of the windows, edges excluded (dBFS).
    pub noise_floor_db: f64,
    /// Total length of the voiced windows.
    pub voiced_ms: u32,
}

impl VoiceActivity {
    /// Measures 16-bit little-endian mono PCM using the active platform's speech profile.
    pub fn measure(pcm: &[u8], sample_rate: u32) -> Self {
        Self::measure_with_profile(pcm, sample_rate, SpeechProfile::current())
    }

    /// Measures 16-bit little-endian mono PCM with an explicit platform profile.
    pub fn measure_with_profile(pcm: &[u8], sample_rate: u32, profile: SpeechProfile) -> Self {
        let rate = sample_rate.max(1) as usize;
        // Decode each window directly: expanding a long recording into f64 samples would
        // temporarily require four times the PCM buffer's memory before transcription.
        let samples = pcm.len() / 2;
        let duration_ms = (samples * 1000 / rate) as u32;
        let window = (rate * WINDOW_MS as usize / 1000).max(1);
        let edge = rate * EDGE_IGNORE_MS as usize / 1000;
        let inner = if samples > 2 * edge {
            &pcm[edge * 2..(samples - edge) * 2]
        } else {
            &[][..]
        };
        let mut levels: Vec<f64> = inner
            .chunks_exact(window * 2)
            .map(window_level_db)
            .collect();
        if levels.is_empty() {
            return Self {
                duration_ms,
                peak_db: SILENT_WINDOW_DB,
                noise_floor_db: SILENT_WINDOW_DB,
                voiced_ms: 0,
            };
        }
        let peak_db = levels.iter().copied().fold(SILENT_WINDOW_DB, f64::max);
        let floor_db = profile.absolute_floor_db();
        let voiced_windows = |noise_floor_db: f64, levels: &[f64]| {
            let threshold = floor_db.max(noise_floor_db + ABOVE_NOISE_DB);
            levels.iter().filter(|&&db| db >= threshold).count()
        };
        let index = ((levels.len() as f64 * NOISE_PERCENTILE) as usize).min(levels.len() - 1);
        // Only the percentile value matters; counting voiced windows does not require
        // their original order or a fully sorted copy.
        let noise_floor_db = *levels.select_nth_unstable_by(index, f64::total_cmp).1;
        Self {
            duration_ms,
            peak_db,
            noise_floor_db,
            voiced_ms: (voiced_windows(noise_floor_db, &levels) as u32) * WINDOW_MS,
        }
    }

    /// True when the recording holds enough voice to be worth transcribing.
    pub fn has_speech(&self) -> bool {
        self.has_speech_with_profile(SpeechProfile::current())
    }

    /// True when the recording holds enough voice under the requested profile.
    pub fn has_speech_with_profile(&self, profile: SpeechProfile) -> bool {
        match profile {
            SpeechProfile::MacOs | SpeechProfile::Relay => self.voiced_ms >= MIN_VOICED_MS,
            SpeechProfile::Windows => {
                self.voiced_ms >= MIN_VOICED_MS
                    || (self.voiced_ms >= WINDOWS_SNR_MIN_VOICED_MS
                        && (self.peak_db - self.noise_floor_db) >= WINDOWS_MIN_SNR_DB
                        && self.peak_db >= WINDOWS_SNR_PEAK_FLOOR_DB)
            }
        }
    }
}

/// RMS level of one window in dBFS.
fn window_level_db(window: &[u8]) -> f64 {
    let squares = window.chunks_exact(2).map(|bytes| {
        let sample = f64::from(i16::from_le_bytes([bytes[0], bytes[1]])) / 32768.0;
        sample * sample
    });
    let rms = (squares.sum::<f64>() / (window.len() / 2) as f64).sqrt();
    if rms <= 0.0 {
        SILENT_WINDOW_DB
    } else {
        (20.0 * rms.log10()).max(SILENT_WINDOW_DB)
    }
}

/// Which check decided that a recording held no speech.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NoSpeechGuard {
    /// Not enough voiced audio ([`VoiceActivity::has_speech`]); nothing was transcribed.
    VoiceCheck,
    /// FireRedAed mVAD classified the audio as non-speech (music, singing, or noise); nothing was transcribed.
    MvadFilter,
    /// The built-in model marked every segment as probably not speech.
    WhisperNoSpeech,
    /// Qwen3-ASR reported no speech (`language None<asr_text>`).
    QwenLanguageNone,
    /// A short known subtitle echo or an extreme transcription loop.
    Hallucination,
    /// The speech engine returned no text.
    EmptyTranscript,
    /// The transcript was only the dictionary words the recognizer was given (plan
    /// `dictionary-to-speech`).
    PromptEcho,
}

impl NoSpeechGuard {
    fn label(self) -> &'static str {
        match self {
            Self::VoiceCheck => "voice check",
            Self::MvadFilter => "mvad filter",
            Self::WhisperNoSpeech => "whisper no-speech",
            Self::QwenLanguageNone => "qwen3-asr language none",
            Self::Hallucination => "hallucination guard",
            Self::EmptyTranscript => "empty transcript",
            Self::PromptEcho => "dictionary echo",
        }
    }
}

/// Chained pre-ASR speech gate: runs the fast energy/SNR [`VoiceActivity`] check first, then
/// (when `mvad_enabled` is true) runs FireRedAed mVAD (`mvad_dictation_100ms`). Both gates must
/// pass before audio is sent to ASR.
pub fn check_speech_gate(
    provider: &str,
    pcm: &[u8],
    sample_rate: u32,
    mvad_enabled: bool,
    profile: SpeechProfile,
) -> (VoiceActivity, Option<NoSpeechGuard>) {
    let activity = VoiceActivity::measure_with_profile(pcm, sample_rate, profile);
    if !activity.has_speech_with_profile(profile) {
        return (activity, Some(NoSpeechGuard::VoiceCheck));
    }
    if mvad_enabled {
        let started = std::time::Instant::now();
        match super::mvad::evaluate_pcm_le(pcm, sample_rate) {
            Ok(decision) => {
                let elapsed_ms = started.elapsed().as_secs_f64() * 1000.0;
                tracing::info!(
                    "{provider}: mvad check: frames={}, active={}, max_probs=[s={:.2}, g={:.2}, m={:.2}], {:.1} ms: {}",
                    decision.num_frames,
                    decision.active_frames,
                    decision.max_speech_prob,
                    decision.max_singing_prob,
                    decision.max_music_prob,
                    elapsed_ms,
                    if decision.has_speech { "speech" } else { "no speech" }
                );
                if !decision.has_speech {
                    return (activity, Some(NoSpeechGuard::MvadFilter));
                }
            }
            Err(err) => {
                tracing::warn!(
                    "{provider}: mvad unavailable ({err}); falling back to voice check only"
                );
            }
        }
    }
    (activity, None)
}

/// Logs the voice check's numbers and the decision. Never logs the transcript.
pub fn log_decision(provider: &str, activity: &VoiceActivity, guard: Option<NoSpeechGuard>) {
    let decision = match guard {
        Some(guard) => format!("no speech ({})", guard.label()),
        None => "speech".to_string(),
    };
    tracing::info!(
        "{provider}: speech check: {} ms, peak {:.0} dBFS, noise floor {:.0} dBFS, voiced {} ms: {decision}",
        activity.duration_ms,
        activity.peak_db,
        activity.noise_floor_db,
        activity.voiced_ms,
    );
}

/// The last step of every provider: drops a transcript the hallucination guard rejects and
/// logs the decision. `None` means no speech.
pub fn accept_transcript(
    provider: &str,
    activity: &VoiceActivity,
    text: Option<String>,
) -> Option<String> {
    accept_transcript_given(provider, activity, text, &[])
}

/// [`accept_transcript`] for a recognizer that was given the dictionary's words: a transcript
/// that is only those words read back is dropped as well.
pub fn accept_transcript_given(
    provider: &str,
    activity: &VoiceActivity,
    text: Option<String>,
    vocabulary: &[String],
) -> Option<String> {
    accept_transcript_given_with_prefix_echo(provider, activity, text, vocabulary, false)
}

/// [`accept_transcript_given`] with an optional prefix-aware prompt-echo check for the built-in
/// `llama-server` provider, catching hotword prompt echoes truncated mid-word by `max_tokens`.
pub fn accept_transcript_given_with_prefix_echo(
    provider: &str,
    activity: &VoiceActivity,
    text: Option<String>,
    vocabulary: &[String],
    prefix_aware_echo: bool,
) -> Option<String> {
    let text = text.filter(|t| !t.trim().is_empty());
    let prompt_echo = text.as_deref().is_some_and(|text| {
        super::vocabulary::is_transcript_prompt_echo(text, vocabulary, prefix_aware_echo)
    });
    match text {
        Some(_) if prompt_echo => {
            log_decision(provider, activity, Some(NoSpeechGuard::PromptEcho));
            None
        }
        Some(text)
            if super::hallucination::is_likely_hallucination(
                &text,
                activity.voiced_ms,
                activity.duration_ms,
            ) =>
        {
            log_decision(provider, activity, Some(NoSpeechGuard::Hallucination));
            None
        }
        Some(text) => {
            log_decision(provider, activity, None);
            Some(text)
        }
        None => {
            log_decision(provider, activity, Some(NoSpeechGuard::EmptyTranscript));
            None
        }
    }
}

/// A 440 Hz tone as 16-bit little-endian PCM. Used by tests and by the built-in model's
/// automatic check after setup.
pub fn pcm_tone(amplitude: f64, seconds: f64, sample_rate: u32) -> Vec<u8> {
    (0..(seconds * sample_rate as f64) as usize)
        .flat_map(|n| {
            let v =
                amplitude * (n as f64 * 440.0 * std::f64::consts::TAU / sample_rate as f64).sin();
            ((v * 32767.0) as i16).to_le_bytes()
        })
        .collect()
}

#[cfg(test)]
pub(crate) mod test_audio {
    //! Synthetic recordings for the voice check tests.

    pub const RATE: u32 = 16_000;

    /// Deterministic white noise with the given RMS level in dBFS.
    pub fn hiss(level_db: f64, seconds: f64) -> Vec<f64> {
        let amplitude = 10f64.powf(level_db / 20.0) * 3f64.sqrt(); // uniform noise: rms = a/√3
        let mut state: u32 = 0x1234_5678;
        (0..(seconds * f64::from(RATE)) as usize)
            .map(|_| {
                state = state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                (f64::from(state >> 8) / f64::from(1u32 << 24) * 2.0 - 1.0) * amplitude
            })
            .collect()
    }

    /// Adds a key click at `at_ms`: 5 ms of full-scale noise that dies away over ~15 ms.
    pub fn add_click(samples: &mut [f64], at_ms: u32) {
        let start = (at_ms * RATE / 1000) as usize;
        let noise = hiss(-3.0, 0.03);
        for (i, n) in noise.iter().enumerate() {
            let decay = (-(i as f64) / (0.004 * f64::from(RATE))).exp();
            if let Some(s) = samples.get_mut(start + i) {
                *s = (*s + n * decay).clamp(-1.0, 1.0);
            }
        }
    }

    /// Adds a mic bump at `at_ms`: an 80 Hz thump that dies away over ~40 ms.
    pub fn add_bump(samples: &mut [f64], at_ms: u32) {
        let start = (at_ms * RATE / 1000) as usize;
        for i in 0..(RATE as usize / 10) {
            let t = i as f64 / f64::from(RATE);
            let v = 0.8 * (t * 80.0 * std::f64::consts::TAU).sin() * (-t / 0.02).exp();
            if let Some(s) = samples.get_mut(start + i) {
                *s = (*s + v).clamp(-1.0, 1.0);
            }
        }
    }

    pub fn to_pcm(samples: &[f64]) -> Vec<u8> {
        samples
            .iter()
            .flat_map(|s| ((s.clamp(-1.0, 1.0) * 32767.0) as i16).to_le_bytes())
            .collect()
    }

    pub fn from_pcm(pcm: &[u8]) -> Vec<f64> {
        pcm.chunks_exact(2)
            .map(|b| f64::from(i16::from_le_bytes([b[0], b[1]])) / 32768.0)
            .collect()
    }

    /// Loads a checked-in 16 kHz mono PCM benchmark recording on every test host.
    pub fn fixture(id: &str) -> Vec<f64> {
        let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../../benchmarks/runtime/fixtures")
            .join(format!("{id}.wav"));
        let wav = std::fs::read(path).unwrap();
        let mut chunks = &wav[12..];
        while chunks.len() >= 8 {
            let size = u32::from_le_bytes(chunks[4..8].try_into().unwrap()) as usize;
            if &chunks[..4] == b"data" {
                return from_pcm(&chunks[8..8 + size]);
            }
            chunks = &chunks[8 + size + size % 2..];
        }
        panic!("Missing PCM data in fixture {id}");
    }

    /// `speech` with half a second of `room` noise before and after, as a recording is.
    pub fn in_room(speech: &[f64], room_db: f64) -> Vec<f64> {
        let mut out = hiss(room_db, 0.5);
        let noise = hiss(room_db, speech.len() as f64 / f64::from(RATE));
        out.extend(speech.iter().zip(noise).map(|(s, n)| s + n));
        out.extend(hiss(room_db, 0.5));
        out
    }

    pub fn scaled(samples: &[f64], db: f64) -> Vec<f64> {
        let gain = 10f64.powf(db / 20.0);
        samples.iter().map(|s| s * gain).collect()
    }
}

#[cfg(test)]
mod tests {
    use super::test_audio::*;
    use super::*;

    fn check(name: &str, samples: &[f64]) -> VoiceActivity {
        let activity = VoiceActivity::measure(&to_pcm(samples), RATE);
        println!(
            "{name}: {} ms, peak {:.1} dBFS, noise floor {:.1} dBFS, voiced {} ms",
            activity.duration_ms, activity.peak_db, activity.noise_floor_db, activity.voiced_ms
        );
        activity
    }

    #[test]
    fn relay_profile_rejects_silence_noise_and_a_click_but_keeps_a_short_word() {
        let profile = SpeechProfile::Relay;
        let mut click = vec![0.0; RATE as usize / 2];
        add_click(&mut click, 250);
        for samples in [
            vec![0.0; RATE as usize * 58 / 100],
            hiss(-55.0, 0.58),
            hiss(-38.0, 0.58),
            click,
        ] {
            let activity = VoiceActivity::measure_with_profile(&to_pcm(&samples), RATE, profile);
            assert!(!activity.has_speech_with_profile(profile), "{activity:?}");
        }

        // 580 ms of PCM16 mono including the synthetic Cantonese word 好 (macOS Sinji).
        let pcm = include_bytes!("../../tests/fixtures/relay-short-cantonese.pcm");
        let activity = VoiceActivity::measure_with_profile(pcm, RATE, profile);
        assert_eq!(activity.duration_ms, 580);
        assert_eq!(activity.voiced_ms, 340);
        assert!(activity.has_speech_with_profile(profile));
        assert!(accept_transcript("fixture", &activity, Some("我哋嘅生活。".into())).is_none());
        assert_eq!(
            accept_transcript("fixture", &activity, Some("好".into())).as_deref(),
            Some("好")
        );
    }

    #[test]
    fn relay_does_not_inherit_the_hosts_quiet_windows_exception() {
        let mut transient = vec![0.0; RATE as usize * 58 / 100];
        transient[2560..5120].copy_from_slice(&hiss(-50.0, 0.16));
        let pcm = to_pcm(&transient);
        for (profile, expected) in [
            (SpeechProfile::Windows, true),
            (SpeechProfile::Relay, false),
        ] {
            let activity = VoiceActivity::measure_with_profile(&pcm, RATE, profile);
            assert_eq!(
                activity.has_speech_with_profile(profile),
                expected,
                "{activity:?}"
            );
        }
    }

    #[test]
    fn short_audio_that_only_says_thank_you_has_no_speech() {
        let short = VoiceActivity {
            duration_ms: 700,
            peak_db: -12.0,
            noise_floor_db: -60.0,
            voiced_ms: 220,
        };
        assert_eq!(
            accept_transcript("p", &short, Some("Thank you.".into())),
            None
        );
        assert_eq!(accept_transcript("p", &short, Some("  ".into())), None);
        assert_eq!(accept_transcript("p", &short, None), None);
        assert_eq!(
            accept_transcript("p", &short, Some("Yes, please.".into())).as_deref(),
            Some("Yes, please.")
        );
        let long = VoiceActivity {
            voiced_ms: 2000,
            ..short
        };
        assert_eq!(
            accept_transcript("p", &long, Some("Thank you.".into())).as_deref(),
            Some("Thank you.")
        );
    }

    #[test]
    fn prefix_aware_prompt_echo_only_drops_when_enabled() {
        let activity = VoiceActivity {
            duration_ms: 2000,
            peak_db: -18.0,
            noise_floor_db: -55.0,
            voiced_ms: 1200,
        };
        let vocabulary = vec![
            "Munia".to_string(),
            "Sennett".to_string(),
            "鰂魚涌".to_string(),
        ];
        let truncated = "Munia, Sennett, 鰂魚";

        // Strict path (external Whisper servers) leaves truncated echo untouched.
        assert_eq!(
            accept_transcript_given("ext", &activity, Some(truncated.into()), &vocabulary)
                .as_deref(),
            Some(truncated)
        );
        // Prefix-aware path (built-in llama-server) drops it.
        assert_eq!(
            accept_transcript_given_with_prefix_echo(
                "builtin",
                &activity,
                Some(truncated.into()),
                &vocabulary,
                true,
            ),
            None
        );
        // Real Cantonese speech containing hotwords still passes when enabled.
        let genuine = "我陣間去鰂魚涌用 Munia 測試。";
        assert_eq!(
            accept_transcript_given_with_prefix_echo(
                "builtin",
                &activity,
                Some(genuine.into()),
                &vocabulary,
                true,
            )
            .as_deref(),
            Some(genuine)
        );
    }

    #[test]
    fn pure_silence_has_no_speech() {
        let activity = VoiceActivity::measure(&[0u8; 32_000], RATE);
        assert_eq!(activity.voiced_ms, 0);
        assert_eq!(activity.duration_ms, 1000);
        assert!(!activity.has_speech());
    }

    #[test]
    fn empty_and_tiny_recordings_have_no_speech() {
        assert!(!VoiceActivity::measure(&[], RATE).has_speech());
        let tiny = to_pcm(&hiss(-10.0, 0.15));
        assert!(!VoiceActivity::measure(&tiny, RATE).has_speech());
    }

    #[test]
    fn macos_voice_thresholds_require_both_level_and_duration() {
        let profile = SpeechProfile::MacOs;
        // 184/185 straddle -45 dBFS. With a background of 64, 254/255 straddle
        // the stronger threshold of 12 dB above the measured room noise.
        for (background, amplitude, above_threshold) in [
            (0_i16, 184_i16, false),
            (0, 185, true),
            (64, 254, false),
            (64, 255, true),
        ] {
            for windows in [9, 10] {
                let mut pcm = background.to_le_bytes().repeat(16_000);
                for sample in 3_200..3_200 + windows * 320 {
                    pcm[sample * 2..sample * 2 + 2].copy_from_slice(&amplitude.to_le_bytes());
                }
                let activity = VoiceActivity::measure_with_profile(&pcm, RATE, profile);
                assert_eq!(
                    activity.voiced_ms,
                    if above_threshold {
                        windows as u32 * 20
                    } else {
                        0
                    },
                    "background {background}, amplitude {amplitude}, windows {windows}"
                );
                assert_eq!(
                    activity.has_speech_with_profile(profile),
                    above_threshold && windows == 10
                );

                // A trailing byte is not a complete PCM sample and must change no field.
                pcm.push(0xff);
                assert_eq!(
                    VoiceActivity::measure_with_profile(&pcm, RATE, profile),
                    activity
                );
            }
        }
    }

    #[test]
    fn room_hiss_has_no_speech() {
        assert!(!check("quiet hiss", &hiss(-60.0, 2.0)).has_speech());
        // A loud fan is above the absolute floor but never above its own noise floor.
        assert!(!check("loud hiss", &hiss(-35.0, 2.0)).has_speech());
    }

    #[test]
    fn a_single_click_has_no_speech() {
        let mut audio = hiss(-60.0, 0.7);
        add_click(&mut audio, 300);
        let activity = check("one click", &audio);
        assert!(activity.peak_db > -20.0, "the click is loud");
        assert!(!activity.has_speech());
    }

    #[test]
    fn two_clicks_have_no_speech() {
        let mut audio = hiss(-60.0, 1.5);
        add_click(&mut audio, 300);
        add_click(&mut audio, 1000);
        assert!(!check("two clicks", &audio).has_speech());
    }

    #[test]
    fn a_mic_bump_has_no_speech() {
        let mut audio = hiss(-60.0, 1.0);
        add_bump(&mut audio, 400);
        assert!(!check("mic bump", &audio).has_speech());
    }

    #[test]
    fn clicks_at_the_start_and_end_are_ignored() {
        let mut audio = hiss(-60.0, 0.7);
        add_click(&mut audio, 10);
        add_click(&mut audio, 660);
        let activity = check("edge clicks", &audio);
        assert!(activity.peak_db < -50.0, "edge clicks are not measured");
        assert!(!activity.has_speech());
    }

    #[test]
    fn a_steady_tone_counts_as_voice_above_a_quiet_room() {
        let mut audio = hiss(-60.0, 0.5);
        audio.extend(from_pcm(&pcm_tone(0.03, 1.0, RATE)));
        audio.extend(hiss(-60.0, 0.5));
        assert!(check("tone", &audio).has_speech());
    }

    #[test]
    fn spoken_words_pass_at_normal_and_low_volume() {
        let short = fixture("en-short");
        // Include the last word of the short clip on its own as well as full utterances.
        let cases = [
            ("short word", short[(RATE as usize * 42 / 100)..].to_vec()),
            ("short phrase", short),
            ("sentence", fixture("en")),
            ("Cantonese", fixture("yue")),
        ];
        for (text, speech) in cases {
            let normal = check(text, &in_room(&speech, -60.0));
            assert!(normal.has_speech(), "{text:?} at normal volume");
            let quiet = check(
                &format!("{text} -20 dB"),
                &in_room(&scaled(&speech, -20.0), -60.0),
            );
            assert!(quiet.has_speech(), "{text:?} 20 dB quieter");
            let fan = check(&format!("{text} over a fan"), &in_room(&speech, -45.0));
            assert!(fan.has_speech(), "{text:?} over a -45 dB fan");
        }
    }

    #[test]
    fn continuous_speech_without_pauses_passes() {
        let speech = fixture("en-long");
        // No room noise around it: the whole recording is speech.
        assert!(check("speech only", &speech).has_speech());
    }

    #[test]
    fn windows_profile_accepts_razer_seiren_mini_quiet_speech_logs_and_keeps_macos_unchanged() {
        let log_160ms = VoiceActivity {
            duration_ms: 6_400,
            peak_db: -37.0,
            noise_floor_db: -100.0,
            voiced_ms: 160,
        };
        assert!(!log_160ms.has_speech_with_profile(SpeechProfile::MacOs));
        assert!(log_160ms.has_speech_with_profile(SpeechProfile::Windows));

        let log_180ms = VoiceActivity {
            duration_ms: 6_400,
            peak_db: -42.0,
            noise_floor_db: -100.0,
            voiced_ms: 180,
        };
        assert!(!log_180ms.has_speech_with_profile(SpeechProfile::MacOs));
        assert!(log_180ms.has_speech_with_profile(SpeechProfile::Windows));

        let log_200ms = VoiceActivity {
            duration_ms: 1_500,
            peak_db: -37.0,
            noise_floor_db: -69.0,
            voiced_ms: 200,
        };
        assert!(log_200ms.has_speech_with_profile(SpeechProfile::MacOs));
        assert!(log_200ms.has_speech_with_profile(SpeechProfile::Windows));
    }

    #[test]
    fn windows_profile_detects_quiet_speech_pcm_between_minus_58_and_minus_45_dbfs() {
        // Digital silence with a -50 dBFS speech burst (0.0045 peak ~ -47 dBFS peak, ~-50 dBFS RMS)
        let mut pcm = vec![0u8; 16_000 * 2 * 2]; // 2.0 s @ 16kHz
        let tone_pcm = pcm_tone(0.0045, 0.36, RATE);
        let start = 8_000 * 2;
        pcm[start..start + tone_pcm.len()].copy_from_slice(&tone_pcm);

        let mac = VoiceActivity::measure_with_profile(&pcm, RATE, SpeechProfile::MacOs);
        let win = VoiceActivity::measure_with_profile(&pcm, RATE, SpeechProfile::Windows);
        assert_eq!(
            check_speech_gate("test", &pcm, RATE, false, SpeechProfile::Windows).1,
            None
        );
        for enabled in [false, true] {
            assert_eq!(
                check_speech_gate("test", &pcm, RATE, enabled, SpeechProfile::Relay).1,
                Some(NoSpeechGuard::VoiceCheck)
            );
        }
        assert_eq!(mac.voiced_ms, 0);
        assert!(!mac.has_speech_with_profile(SpeechProfile::MacOs));
        assert!(win.voiced_ms >= 300, "win voiced_ms = {}", win.voiced_ms);
        assert!(win.has_speech_with_profile(SpeechProfile::Windows));
    }

    #[test]
    fn windows_profile_rejects_silence_hiss_clicks_and_mic_bump() {
        let silence =
            VoiceActivity::measure_with_profile(&vec![0u8; 32_000], RATE, SpeechProfile::Windows);
        assert!(!silence.has_speech_with_profile(SpeechProfile::Windows));

        for db in [-60.0, -35.0] {
            let hiss_pcm = to_pcm(&hiss(db, 2.0));
            let a = VoiceActivity::measure_with_profile(&hiss_pcm, RATE, SpeechProfile::Windows);
            assert!(
                !a.has_speech_with_profile(SpeechProfile::Windows),
                "hiss {db}"
            );
        }

        let mut clicks = hiss(-60.0, 1.5);
        add_click(&mut clicks, 300);
        add_click(&mut clicks, 1000);
        let clicks_act =
            VoiceActivity::measure_with_profile(&to_pcm(&clicks), RATE, SpeechProfile::Windows);
        assert!(
            !clicks_act.has_speech_with_profile(SpeechProfile::Windows),
            "clicks: {clicks_act:?}"
        );

        let mut bump = hiss(-60.0, 1.0);
        add_bump(&mut bump, 400);
        let bump_act =
            VoiceActivity::measure_with_profile(&to_pcm(&bump), RATE, SpeechProfile::Windows);
        assert!(
            !bump_act.has_speech_with_profile(SpeechProfile::Windows),
            "bump: {bump_act:?}"
        );

        // Even with -100 floor and -40 peak, 80 ms (below 120 ms) must not pass.
        let brief_spike = VoiceActivity {
            duration_ms: 1_000,
            peak_db: -40.0,
            noise_floor_db: -100.0,
            voiced_ms: 80,
        };
        assert!(!brief_spike.has_speech_with_profile(SpeechProfile::Windows));
    }

    #[test]
    fn chained_gate_blocks_loud_instrumental_music_when_mvad_enabled() {
        let wav_path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("tests/fixtures/mvad/nonspeech_instrumental.wav");
        let wav = std::fs::read(&wav_path).expect("missing nonspeech_instrumental.wav fixture");
        let (pcm, sr) = super::super::mvad::parse_wav_pcm16_mono(&wav).unwrap();
        // Add quiet lead/tail so the energy voice check sees the loud instrumental burst above
        // the room noise floor, proving that mVAD is what rejects it.
        let mut padded = vec![0u8; (sr as usize / 2) * 2];
        padded.extend_from_slice(&pcm);
        padded.extend(vec![0u8; (sr as usize / 2) * 2]);

        let (activity_off, guard_off) =
            check_speech_gate("test", &padded, sr, false, SpeechProfile::Relay);
        assert!(activity_off.has_speech());
        assert_eq!(guard_off, None);

        let (activity_on, guard_on) =
            check_speech_gate("test", &padded, sr, true, SpeechProfile::Relay);
        assert!(activity_on.has_speech());
        assert_eq!(guard_on, Some(NoSpeechGuard::MvadFilter));
    }

    #[test]
    fn chained_gate_passes_real_speech_fixtures_with_mvad_enabled() {
        for file in ["speech_en.wav", "speech_yue.wav"] {
            let wav_path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
                .join("tests/fixtures/mvad")
                .join(file);
            let wav = std::fs::read(&wav_path).expect("missing speech fixture");
            let (pcm, sr) = super::super::mvad::parse_wav_pcm16_mono(&wav).unwrap();
            let mut padded = vec![0u8; (sr as usize / 4) * 2];
            padded.extend_from_slice(&pcm);
            padded.extend(vec![0u8; (sr as usize / 4) * 2]);

            let (activity, guard) =
                check_speech_gate("test", &padded, sr, true, SpeechProfile::Relay);
            assert!(activity.has_speech(), "{file} should pass VoiceCheck");
            assert_eq!(guard, None, "{file} should pass chained VoiceCheck + mVAD");
        }
    }
}
