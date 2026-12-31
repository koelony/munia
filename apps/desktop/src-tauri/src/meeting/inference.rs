//! One meeting, one choice of providers. No dictation context, commands or history.

mod minutes;
#[cfg(test)]
mod tests;

use crate::credentials::{
    resolve_llm_config_secret, resolve_stt_config_secret, CredentialSecretReader,
    SystemCredentialVault,
};
use crate::storage::{AiPreset, AppConfig, ConfigManager, SpeechPreset};
use crate::stt::{self, silence, SttConfig};
use std::time::Duration;
use tauri::Manager;

pub(super) const REMOTE: &str = "Choose built-in Speech or your own speech service for meetings.";
pub(super) const CLOUD_SETUP: &str = "Meeting service unavailable.";
const SETTINGS: &str = "Could not read meeting settings.";
pub(super) const SPEECH_SETUP: &str = "Set up and test Speech before starting a meeting.";
const SPEECH_FAILED: &str = "Could not transcribe meeting audio.";
const AI_SETUP: &str = "Enable and test AI polish to generate meeting notes.";
const RATE: usize = 16_000;

// sections() looks for a newline in the final third of each input window.
// Reserve 64 bytes for the time range, source label and newline.
pub(super) const JOINED_TURN_BYTES: usize = minutes::INPUT_BYTES / 3 - 64;

pub(super) struct Engine {
    pub(super) input_device: String,
    #[cfg(feature = "cloud-integration")]
    cloud: Option<crate::relay_client::hosted::Take>,
    client: reqwest::Client,
    speech: SpeechPreset,
    stt: SttConfig,
    ai: Option<(AiPreset, String)>,
}

impl Engine {
    /// Called on the meeting worker before it starts processing audio.
    pub(super) fn new(app: &tauri::AppHandle) -> Result<Self, String> {
        let settings = app.try_state::<ConfigManager>().ok_or(SETTINGS)?;
        let config = tauri::async_runtime::block_on(settings.load()).map_err(|_| SETTINGS)?;
        #[cfg(feature = "cloud-integration")]
        if config.active_speech_preset().is_cloud_host() {
            let take = tauri::async_runtime::block_on(async {
                crate::relay_client::hosted::Take::signed_in()
                    .await?
                    .meeting_session()
                    .await
            })
            .map_err(|_| CLOUD_SETUP)?;
            return Ok(Self {
                input_device: config.input_device.clone(),
                cloud: Some(take),
                speech: config.active_speech_preset().clone(),
                stt: SttConfig {
                    mvad_enabled: true,
                    ..SttConfig::default()
                },
                client: crate::http_client::shared_builder()
                    .build()
                    .map_err(|_| SETTINGS)?,
                ai: None,
            });
        }
        Self::snapshot(&config, &SystemCredentialVault)
    }

    fn snapshot(config: &AppConfig, vault: &impl CredentialSecretReader) -> Result<Self, String> {
        let speech = config.active_speech_preset();
        // The local/custom path must never impersonate a hosted or paired session.
        if speech.is_relay() {
            return Err(REMOTE.into());
        }
        if speech.id != config.active_speech_preset_id || !config.speech_ready() {
            return Err(SPEECH_SETUP.into());
        }

        let client = crate::http_client::shared_builder()
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .map_err(|_| SETTINGS)?;
        let stt = SttConfig {
            api_key: if speech.is_builtin_whisper() {
                String::new()
            } else {
                resolve_stt_config_secret(config, vault).map_err(|_| SPEECH_SETUP)?
            },
            language: config.speech_language().map(str::to_owned),
            mvad_enabled: config.mvad_enabled,
            ..SttConfig::default()
        };
        if (speech.is_qwen_cloud() || speech.is_elevenlabs()) && stt.api_key.trim().is_empty() {
            return Err(SPEECH_SETUP.into());
        }

        // An unavailable AI preset must not cost the user their transcript.
        let preset = config.active_ai_preset();
        let ai = if config.polish_enabled
            && config.ai_ready()
            && preset.id == config.active_ai_preset_id
        {
            let key = if preset.is_builtin_llama() {
                Some(String::new())
            } else {
                resolve_llm_config_secret(config, vault).ok()
            };
            key.map(|key| (preset.clone(), key))
        } else {
            None
        };
        Ok(Self {
            input_device: config.input_device.clone(),
            #[cfg(feature = "cloud-integration")]
            cloud: None,
            client,
            speech: speech.clone(),
            stt,
            ai,
        })
    }

    pub(super) async fn transcribe(&self, pcm: Vec<f32>) -> Result<String, String> {
        if pcm.len() < RATE * 3 / 10 {
            return Ok(String::new());
        }
        if pcm.len() > RATE * 25 {
            return Err(SPEECH_FAILED.into());
        }
        let mvad_enabled = {
            #[cfg(feature = "cloud-integration")]
            {
                self.stt.mvad_enabled || self.cloud.is_some()
            }
            #[cfg(not(feature = "cloud-integration"))]
            {
                self.stt.mvad_enabled
            }
        };
        let Some((audio, activity)) = gate_meeting_audio(
            pcm,
            self.stt.sample_rate,
            mvad_enabled,
            self.stt.speech_profile,
        ) else {
            return Ok(String::new());
        };

        #[cfg(feature = "cloud-integration")]
        let raw = if let Some(cloud) = &self.cloud {
            cloud
                .meeting_turn(&audio)
                .await
                .map(Option::unwrap_or_default)
                .map_err(|_| CLOUD_SETUP.to_string())?
        } else {
            self.transcribe_local(&audio).await?
        };
        #[cfg(not(feature = "cloud-integration"))]
        let raw = self.transcribe_local(&audio).await?;

        Ok(clean_meeting_transcript(&raw, &activity))
    }

    async fn transcribe_local(&self, audio: &[u8]) -> Result<String, String> {
        let mut provider = stt::provider_for_preset(&self.speech, Some(self.client.clone()))
            .map_err(|_| SPEECH_SETUP)?;
        let recognize = async {
            provider.connect(&self.stt).await?;
            provider.send_audio(audio).await?;
            provider.disconnect().await
        };
        let text = tokio::time::timeout(Duration::from_secs(120), recognize)
            .await
            .map_err(|_| SPEECH_FAILED)?
            .map_err(|_| SPEECH_FAILED)?;
        Ok(text.unwrap_or_default())
    }

    pub(super) async fn minutes(&self, transcript: &str) -> Result<String, String> {
        #[cfg(feature = "cloud-integration")]
        if let Some(cloud) = &self.cloud {
            return minutes::reduce(minutes::sections(transcript)?, async |part, partial| {
                cloud
                    .meeting_notes(part, partial)
                    .await
                    .map_err(|_| CLOUD_SETUP.to_string())
            })
            .await;
        }
        let (preset, key) = self.ai.as_ref().ok_or(AI_SETUP)?;
        minutes::summarize(&self.client, preset, key, transcript).await
    }
}

fn clean_meeting_transcript(raw: &str, activity: &silence::VoiceActivity) -> String {
    let stripped = stt::transcript::strip_asr_text_prefix(raw).trim();
    if stripped.is_empty() {
        return String::new();
    }
    silence::accept_transcript("meeting", activity, Some(stripped.to_owned())).unwrap_or_default()
}

/// Rejects silent or low-energy flat ambient-noise chunks before sending audio to ASR.
/// When `mvad_enabled` is true (default on and always on for cloud meetings), FireRedAed
/// mVAD also filters non-speech noise, room hum, music, and breathing.
pub(super) fn gate_meeting_audio(
    pcm: Vec<f32>,
    sample_rate: u32,
    mvad_enabled: bool,
    profile: silence::SpeechProfile,
) -> Option<(Vec<u8>, silence::VoiceActivity)> {
    if is_low_energy_or_flat_noise(&pcm, profile) {
        return None;
    }
    let audio = pcm16(pcm);
    let (activity, guard) =
        silence::check_speech_gate("meeting", &audio, sample_rate, mvad_enabled, profile);
    if guard.is_some() {
        return None;
    }
    Some((audio, activity))
}

fn is_low_energy_or_flat_noise(pcm: &[f32], profile: silence::SpeechProfile) -> bool {
    let mut peak_abs = 0.0_f32;
    let mut active_db = Vec::new();
    for frame in pcm.chunks_exact(320) {
        let mut sum_sq = 0.0_f32;
        for &s in frame {
            if s.is_finite() {
                peak_abs = peak_abs.max(s.abs());
                sum_sq += s * s;
            }
        }
        let rms = (sum_sq / 320.0).sqrt();
        // Collect non-silent frames (>= -60 dBFS) to detect flat ambient room noise
        // even when a digital-silence lead-in or dropout drags the overall floor down.
        if rms >= 0.001 {
            active_db.push(20.0 * rms.log10());
        }
    }
    let min_peak = match profile {
        silence::SpeechProfile::Windows => 0.002,
        silence::SpeechProfile::MacOs | silence::SpeechProfile::Relay => 0.010,
    };
    if peak_abs < min_peak || active_db.is_empty() {
        return true;
    }
    active_db.sort_by(f32::total_cmp);
    let max_db = *active_db.last().unwrap();
    let p10 = active_db[(active_db.len() as f32 * 0.10) as usize];
    let p90 = active_db[((active_db.len() - 1) as f32 * 0.90) as usize];
    // Quiet, spectrally flat room hiss/hum stays below -30 dBFS with < 4 dB spread
    // across its active frames, whereas real quiet speech has syllable modulation.
    max_db < -30.0 && (p90 - p10) < 4.0
}

fn pcm16(pcm: Vec<f32>) -> Vec<u8> {
    // The dictation gate ignores 80 ms at each end for key clicks. Preserve the
    // 200 ms it needs to measure even on a 300 ms turn at a recording boundary.
    let pad = if pcm.len() < RATE {
        RATE * silence::EDGE_IGNORE_MS as usize / 1000 * 2
    } else {
        0
    };
    let mut bytes = Vec::with_capacity(pcm.len() * 2 + 2 * pad);
    bytes.resize(pad, 0);
    for sample in pcm {
        let sample = if sample.is_finite() {
            (sample * 32768.0) as i16
        } else {
            0
        };
        bytes.extend_from_slice(&sample.to_le_bytes());
    }
    bytes.resize(bytes.len() + pad, 0);
    bytes
}
