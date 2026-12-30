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
                stt: SttConfig::default(),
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
        let audio = pcm16(pcm);
        // Skip silent tracks before connect can start a local model. Each provider
        // also runs its normal mVAD and hallucination checks on disconnect.
        if !silence::VoiceActivity::measure(&audio, self.stt.sample_rate).has_speech() {
            return Ok(String::new());
        }

        #[cfg(feature = "cloud-integration")]
        if let Some(cloud) = &self.cloud {
            return cloud
                .meeting_turn(&audio)
                .await
                .map(Option::unwrap_or_default)
                .map_err(|_| CLOUD_SETUP.into());
        }
        let mut provider = stt::provider_for_preset(&self.speech, Some(self.client.clone()))
            .map_err(|_| SPEECH_SETUP)?;
        let recognize = async {
            provider.connect(&self.stt).await?;
            provider.send_audio(&audio).await?;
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
