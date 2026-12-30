//! Speech-to-text provider that forwards captured 16 kHz mono PCM16 audio over `koel-relay`
//! to a paired remote Munia Host (`cloud-integration` feature).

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
    pub target: RelaySpeechTarget,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum RelaySpeechTarget {
    Paired {
        relay_url: String,
        host_endpoint_id: String,
    },
    Hosted,
}

pub struct RelaySttProvider {
    config: RelaySpeechConfig,
    stt_config: Option<SttConfig>,
    audio_buffer: Vec<u8>,
    upload_probe: Option<crate::timing::UploadProbe>,
    data_dir_override: Option<PathBuf>,
    live: Option<crate::relay_client::hosted::live::Live>,
    hosted: Option<crate::relay_client::hosted::Take>,
}

impl RelaySttProvider {
    pub fn new(config: RelaySpeechConfig) -> Self {
        Self {
            config,
            stt_config: None,
            audio_buffer: Vec::new(),
            upload_probe: None,
            data_dir_override: None,
            live: None,
            hosted: None,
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
        self.live = None;
        // Validate the configured Host Endpoint ID before recording starts.
        if let RelaySpeechTarget::Paired {
            host_endpoint_id, ..
        } = &self.config.target
        {
            parse_endpoint_id(host_endpoint_id)
                .map_err(|error| AppError::Config(error.to_string()))?;
        }
        if self.config.target == RelaySpeechTarget::Hosted {
            let mut take = crate::relay_client::hosted::Take::signed_in()
                .await
                .map_err(AppError::HostedInference)?;
            take.set_vocabulary(&config.vocabulary);
            self.hosted = Some(take);
        }
        self.stt_config = Some(config.clone());
        self.audio_buffer.clear();
        tracing::info!("Relay speech provider ready (buffering mode)");
        Ok(())
    }

    fn enable_hold_preview(&mut self) {
        if let Some(take) = self.hosted.take() {
            self.live = Some(crate::relay_client::hosted::live::Live::start(take));
        }
    }

    async fn send_audio(&mut self, chunk: &[u8]) -> Result<(), AppError> {
        if self.audio_buffer.len() + chunk.len() > MAX_AUDIO_BYTES {
            return Err(AppError::Config(format!(
                "{}: audio exceeds maximum length (~12 min)",
                self.config.provider_name
            )));
        }
        self.audio_buffer.extend_from_slice(chunk);
        if let Some(live) = &mut self.live {
            live.push(&self.audio_buffer);
        }
        Ok(())
    }

    async fn recv_transcript(&mut self) -> Result<Option<TranscriptEvent>, AppError> {
        if let Some(live) = &mut self.live {
            if let Some((settled, draft)) = live
                .recv(&self.audio_buffer)
                .await
                .map_err(AppError::HostedInference)?
            {
                return Ok(Some(TranscriptEvent::HoldPhrase { settled, draft }));
            }
        }
        // A closed preview channel must not spin the capture loop.
        std::future::pending().await
    }

    async fn disconnect(&mut self) -> Result<Option<String>, AppError> {
        let pcm = std::mem::take(&mut self.audio_buffer);
        if pcm.is_empty() {
            self.live = None;
            return Ok(None);
        }
        let sample_rate = self
            .stt_config
            .as_ref()
            .map_or(crate::relay_wav::SAMPLE_RATE, |cfg| cfg.sample_rate);
        if let Some(probe) = self.upload_probe.as_ref() {
            probe.note_audio(pcm.len(), sample_rate);
        }
        // The held take checks the open tail separately. Rechecking the whole
        // recording here could suppress a phrase that already has a final.
        if let Some(live) = self.live.take() {
            let (take, result) = live
                .finalize(&pcm, self.upload_probe.as_ref())
                .await
                .map_err(AppError::HostedInference)?;
            if let Some(probe) = &self.upload_probe {
                probe.set_cloud_take(take);
            }
            return Ok(result);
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

        match &self.config.target {
            RelaySpeechTarget::Hosted => {
                let mut take = self.hosted.take().ok_or_else(|| {
                    AppError::HostedInference(
                        crate::relay_client::hosted::Code::Unauthenticated.into(),
                    )
                })?;
                let result = take
                    .transcribe(&pcm, self.upload_probe.as_ref())
                    .await
                    .map_err(AppError::HostedInference)?;
                if let Some(probe) = &self.upload_probe {
                    probe.set_cloud_take(take);
                }
                Ok(result)
            }
            RelaySpeechTarget::Paired {
                relay_url,
                host_endpoint_id,
            } => {
                let host_id = parse_endpoint_id(host_endpoint_id)
                    .map_err(|error| AppError::Config(error.to_string()))?;
                transcribe_pcm_for_preset(
                    self.data_dir_override.as_deref(),
                    host_id,
                    relay_url,
                    &pcm,
                    self.stt_config
                        .as_ref()
                        .map_or(&[], |config| &config.vocabulary),
                    self.upload_probe.as_ref(),
                )
                .await
                .map_err(|error| AppError::Network(error.to_string()))
            }
        }
    }

    fn name(&self) -> &str {
        &self.config.provider_name
    }

    fn set_upload_probe(&mut self, probe: crate::timing::UploadProbe) {
        self.upload_probe = Some(probe);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn transcript_wait_stays_pending_until_capture_finishes() {
        let mut provider = RelaySttProvider::new(RelaySpeechConfig {
            provider_name: crate::storage::CLOUD_SERVICE_NAME.into(),
            target: RelaySpeechTarget::Hosted,
        });
        let result = tokio::time::timeout(
            std::time::Duration::from_millis(20),
            provider.recv_transcript(),
        )
        .await;
        assert!(result.is_err());
    }
}
