//! Speech-to-text provider that forwards captured 16 kHz mono PCM16 audio over `koel-relay`
//! to a paired remote Munia Host (`relay-dev` feature).

use std::path::PathBuf;

use async_trait::async_trait;

use crate::error::AppError;
use crate::relay_client::{parse_endpoint_id, transcribe_pcm_for_preset};

use super::silence::{log_decision, NoSpeechGuard, SpeechProfile, VoiceActivity};
use super::{SttConfig, SttProvider, TranscriptEvent};

/// Max buffered PCM: ~24 MB (~12.5 min at 16 kHz 16-bit mono), sent in <=30 s WAV chunks.
const MAX_AUDIO_BYTES: usize = 24 * 1024 * 1024;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RelaySpeechConfig {
    pub provider_name: String,
    pub relay_url: String,
    pub host_endpoint_id: String,
}

pub struct RelaySttProvider {
    config: RelaySpeechConfig,
    stt_config: Option<SttConfig>,
    audio_buffer: Vec<u8>,
    upload_probe: Option<crate::timing::UploadProbe>,
    data_dir_override: Option<PathBuf>,
}

impl RelaySttProvider {
    pub fn new(config: RelaySpeechConfig) -> Self {
        Self {
            config,
            stt_config: None,
            audio_buffer: Vec::new(),
            upload_probe: None,
            data_dir_override: None,
        }
    }

    #[cfg(test)]
    pub fn with_data_dir(config: RelaySpeechConfig, data_dir: PathBuf) -> Self {
        Self {
            data_dir_override: Some(data_dir),
            ..Self::new(config)
        }
    }
}

#[async_trait]
impl SttProvider for RelaySttProvider {
    async fn connect(&mut self, config: &SttConfig) -> Result<(), AppError> {
        // Validate the configured Host Endpoint ID before recording starts.
        parse_endpoint_id(&self.config.host_endpoint_id)
            .map_err(|error| AppError::Config(error.to_string()))?;
        self.stt_config = Some(config.clone());
        self.audio_buffer.clear();
        tracing::info!(
            "{} relay speech provider ready (buffering mode)",
            self.config.provider_name
        );
        Ok(())
    }

    async fn send_audio(&mut self, chunk: &[u8]) -> Result<(), AppError> {
        if self.audio_buffer.len() + chunk.len() > MAX_AUDIO_BYTES {
            return Err(AppError::Config(format!(
                "{}: audio exceeds maximum length (~12 min)",
                self.config.provider_name
            )));
        }
        self.audio_buffer.extend_from_slice(chunk);
        Ok(())
    }

    async fn recv_transcript(&mut self) -> Result<Option<TranscriptEvent>, AppError> {
        Ok(None)
    }

    async fn disconnect(&mut self) -> Result<Option<String>, AppError> {
        let pcm = std::mem::take(&mut self.audio_buffer);
        if pcm.is_empty() {
            return Ok(None);
        }
        let sample_rate = self
            .stt_config
            .as_ref()
            .map_or(crate::relay_wav::SAMPLE_RATE, |cfg| cfg.sample_rate);
        if let Some(probe) = self.upload_probe.as_ref() {
            probe.note_audio(pcm.len(), sample_rate);
        }
        let profile = SpeechProfile::Relay;
        let activity = VoiceActivity::measure_with_profile(&pcm, sample_rate, profile);
        if !activity.has_speech_with_profile(profile) {
            log_decision(
                &self.config.provider_name,
                &activity,
                Some(NoSpeechGuard::VoiceCheck),
            );
            return Ok(None);
        }

        let host_id = parse_endpoint_id(&self.config.host_endpoint_id)
            .map_err(|error| AppError::Config(error.to_string()))?;
        transcribe_pcm_for_preset(
            self.data_dir_override.as_deref(),
            host_id,
            &self.config.relay_url,
            &pcm,
            self.upload_probe.as_ref(),
        )
        .await
        .map_err(|error| AppError::Network(error.to_string()))
    }

    fn name(&self) -> &str {
        &self.config.provider_name
    }

    fn set_upload_probe(&mut self, probe: crate::timing::UploadProbe) {
        self.upload_probe = Some(probe);
    }
}
