use super::qwen_cloud;
use crate::storage::AppConfig;

pub const CLIENT_FILE_BUFFER_BYTES: u64 = 24 * 1024 * 1024;
/// Ten minutes of 16 kHz mono PCM16 is 19.2 MB, below the local upload buffer.
pub const RECORDING_LIMIT_SECONDS: u32 = 10 * 60;

pub struct ResolvedRecordingLimit {
    pub provider_id: String,
    pub effective_max_seconds: u32,
    pub explanation_key: String,
}

/// Apply the same automatic deadline to dictation and Ask, even for older
/// configurations that contain a custom duration. A shorter provider limit wins.
pub fn resolve_recording_limit(config: &AppConfig) -> ResolvedRecordingLimit {
    let preset = config.active_speech_preset();
    let (effective_max_seconds, reason) = if preset.is_qwen_cloud() {
        (
            qwen_cloud::RECOMMENDED_MAX_SECONDS
                .min(qwen_cloud::HARD_MAX_SECONDS)
                .min(RECORDING_LIMIT_SECONDS),
            "recordingLimits.reasons.provider",
        )
    } else {
        (
            RECORDING_LIMIT_SECONDS,
            "recordingLimits.reasons.clientBuffer",
        )
    };
    ResolvedRecordingLimit {
        provider_id: preset.id.clone(),
        effective_max_seconds,
        explanation_key: reason.into(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::storage::SpeechPreset;

    #[test]
    fn ten_minute_recording_fits_the_upload_buffer() {
        let limit = resolve_recording_limit(&AppConfig::default());
        assert_eq!(limit.effective_max_seconds, 600);
        let pcm_bytes = u64::from(limit.effective_max_seconds) * 16_000 * 2;
        assert!(pcm_bytes + 44 < CLIENT_FILE_BUFFER_BYTES);
        assert_eq!(
            limit.explanation_key,
            "recordingLimits.reasons.clientBuffer"
        );
    }

    #[test]
    fn qwen_cloud_presets_use_the_shorter_service_limit() {
        let mut config = AppConfig::default();
        config.speech_presets.push(SpeechPreset::qwen_cloud(
            "qwen",
            "Qwen Cloud",
            qwen_cloud::DEFAULT_BASE_URL,
            qwen_cloud::DEFAULT_MODEL,
        ));
        config.active_speech_preset_id = "qwen".to_string();
        let limit = resolve_recording_limit(&config);
        assert_eq!(limit.effective_max_seconds, 240);
        assert_eq!(limit.explanation_key, "recordingLimits.reasons.provider");
    }

    #[test]
    fn relay_uses_the_same_ten_minute_deadline() {
        let mut config = AppConfig::default();
        config.upsert_relay_speech_preset(
            "Workstation",
            "https://relay-dev.koelony.com",
            &"c".repeat(64),
            Some(1),
        );
        let limit = resolve_recording_limit(&config);
        assert_eq!(limit.provider_id, "relay-speech-host");
        assert_eq!(limit.effective_max_seconds, 600);
    }
}
