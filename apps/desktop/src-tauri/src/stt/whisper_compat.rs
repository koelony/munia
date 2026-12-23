use std::borrow::Cow;

use async_trait::async_trait;

use crate::error::AppError;

use super::silence::{
    accept_transcript_given_with_prefix_echo, check_speech_gate, log_decision, NoSpeechGuard,
};
use super::transcript::{
    collapse_repetitions, is_no_speech_language_tag, normalize_transcript, split_language_tag,
    QWEN3_ASR_REPETITION_THRESHOLD,
};
use super::{SttConfig, SttProvider, TranscriptEvent};

/// Configuration for a Whisper-compatible HTTP file-upload STT provider.
#[derive(Clone, Debug)]
pub struct WhisperCompatConfig {
    /// The user-defined speech preset name. Keep it out of logs.
    pub provider_name: String,
    /// Full `.../audio/transcriptions` URL.
    pub endpoint: String,
    pub model: String,
    /// Ask for `verbose_json` (it carries the detected language) when auto-detecting. False for a
    /// server known to refuse it: the built-in speech server (plan `language-model-suggestions`)
    /// answers only plain JSON, and Qwen3-ASR's own language tag gives the language anyway.
    pub verbose_json: bool,
    /// Enable runtime guards specific to Munia's built-in `llama-server` (Qwen3-ASR) speech
    /// provider (duration-scaled `max_tokens`, duration-scaled request timeout
    /// `max(60, ceil(30 + 1.5 * dur_s))` s with no timeout retries in the tested range,
    /// prompt-echo filtering, and privacy-safe output-cap logging).
    ///
    /// Must stay `false` for all external OpenAI / Groq / Whisper-compatible servers.
    pub builtin_llama_server: bool,
}

/// Only opt in named Qwen3-ASR models. A Whisper-compatible endpoint
/// alone says nothing about the model or the sampling options it accepts.
pub(crate) fn qwen3_asr_model(model: &str) -> bool {
    let name = model
        .trim()
        .rsplit('/')
        .next()
        .unwrap_or_default()
        .to_ascii_lowercase();
    name.strip_prefix("qwen3-asr")
        .is_some_and(|suffix| suffix.is_empty() || suffix.starts_with(['-', '.', '_', ':']))
}

/// Plan `language-prompt-library`: endpoints that refused `response_format=verbose_json` in this
/// session. They get plain JSON (no detected language) from then on.
static NO_VERBOSE_JSON: std::sync::Mutex<Vec<String>> = std::sync::Mutex::new(Vec::new());

fn verbose_json_refused(endpoint: &str) -> bool {
    NO_VERBOSE_JSON
        .lock()
        .unwrap_or_else(|error| error.into_inner())
        .iter()
        .any(|known| known == endpoint)
}

fn remember_verbose_json_refused(endpoint: &str) {
    let mut refused = NO_VERBOSE_JSON
        .lock()
        .unwrap_or_else(|error| error.into_inner());
    if !refused.iter().any(|known| known == endpoint) {
        refused.push(endpoint.to_string());
    }
}

/// A transcription answer: the text, and the language when the server reported one.
#[derive(Debug, Clone, PartialEq)]
struct Answer {
    text: Option<String>,
    language: Option<String>,
    /// Plan `qwen3-asr-support`: the text carried Qwen3-ASR's language tag.
    qwen3_asr: bool,
    hit_output_cap: bool,
    /// Qwen3-ASR explicitly tagged the audio as no speech (`language None<asr_text>`).
    language_none: bool,
}

/// Max audio buffer: ~24 MB PCM ≈ 12.5 min at 16kHz 16-bit mono.
/// Keeps the resulting WAV under 25 MB, the usual upload limit of OpenAI-compatible servers.
const MAX_AUDIO_BYTES: usize = 24 * 1024 * 1024;
const DEFAULT_REQUEST_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(60);
const DEFAULT_RETRY_BACKOFF_MS: u64 = 1000;
// Above the tested range the 0.6B model can fill its context and enter a decoding loop.
// Keep the existing timeout policy for those uploads until speech chunking is available.
const SMALL_MODEL_SCALED_TIMEOUT_MAX_SECS: f64 = 400.0;

/// Duration-scaled output token cap for built-in `llama-server` (Qwen3-ASR 1.7B & 0.6B):
/// `max(32, ceil(dur_s) * 16 + 32)`, intentionally without a context-window cap (`ctx_cap`).
///
/// Validated across `<= 30 s` dictation and `<= 600 s` long audio with `0` truncations while
/// eliminating all `0.6B` >65 s timeouts. Pause-based chunking for recordings longer than
/// `300-360 s` is deferred to a follow-up PR.
pub(crate) fn builtin_llama_max_tokens(pcm_bytes: usize, sample_rate: u32) -> u32 {
    let samples = pcm_bytes / 2;
    let rate = sample_rate.max(1) as usize;
    let ceil_secs = samples.div_ceil(rate) as u64;
    let scaled = ceil_secs.saturating_mul(16).saturating_add(32);
    scaled.max(32).min(u64::from(u32::MAX)) as u32
}

/// Duration-scaled request timeout for built-in `llama-server` (`builtin_llama_server == true`):
/// `max(60, ceil(30.0 + 1.5 * dur_s))` seconds.
///
/// Short recordings (`<= 20 s`) stay at 60 s; longer recordings scale linearly (`60 s -> 120 s`,
/// `180 s -> 300 s`, `600 s -> 930 s`, `720 s -> 1110 s`) to prevent premature timeouts on
/// slower CPUs or entry-level GPUs once timeout retries are disabled. External servers keep
/// [`DEFAULT_REQUEST_TIMEOUT`] (60 s) unchanged.
fn builtin_llama_request_timeout(dur_s: f64) -> std::time::Duration {
    let min_secs = DEFAULT_REQUEST_TIMEOUT.as_secs();
    if !dur_s.is_finite() || dur_s <= 0.0 {
        return DEFAULT_REQUEST_TIMEOUT;
    }
    let scaled = 30.0 + 1.5 * dur_s;
    if !scaled.is_finite() {
        return DEFAULT_REQUEST_TIMEOUT;
    }
    std::time::Duration::from_secs((scaled.ceil() as u64).max(min_secs))
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct CapHitMetrics {
    max_tokens: u32,
    output_tokens: Option<u64>,
    finish_reason_length: bool,
}

fn detect_output_cap_hit(v: &serde_json::Value, max_tokens: u32) -> Option<CapHitMetrics> {
    let output_tokens = v["usage"]["output_tokens"]
        .as_u64()
        .or_else(|| v["usage"]["completion_tokens"].as_u64());
    let finish_reason_length = v["finish_reason"].as_str() == Some("length")
        || v["choices"]
            .as_array()
            .and_then(|choices| choices.first())
            .and_then(|choice| choice["finish_reason"].as_str())
            == Some("length");
    let reached_token_cap = output_tokens.is_some_and(|out| out >= u64::from(max_tokens));
    (reached_token_cap || finish_reason_length).then_some(CapHitMetrics {
        max_tokens,
        output_tokens,
        finish_reason_length,
    })
}

/// Provider for any OpenAI Whisper-compatible transcription API
/// (whisper.cpp `whisper-server`, Speaches, and similar servers).
pub struct WhisperCompatProvider {
    provider_config: WhisperCompatConfig,
    stt_config: Option<SttConfig>,
    audio_buffer: Vec<u8>,
    client: reqwest::Client,
    request_timeout_override: Option<std::time::Duration>,
    retry_timeouts: bool,
    #[cfg(test)]
    retry_backoff_base_ms: u64,
    upload_probe: Option<crate::timing::UploadProbe>,
    detected_language: Option<String>,
    answered_as_qwen3_asr: bool,
}

impl WhisperCompatProvider {
    pub fn new(provider_config: WhisperCompatConfig) -> Self {
        let network = reqwest::Client::new();
        let client = crate::http_client::for_url(&network, &provider_config.endpoint).clone();
        Self::with_client(provider_config, client)
    }

    pub fn with_client(provider_config: WhisperCompatConfig, client: reqwest::Client) -> Self {
        Self {
            provider_config,
            stt_config: None,
            audio_buffer: Vec::new(),
            client,
            request_timeout_override: None,
            retry_timeouts: true,
            #[cfg(test)]
            retry_backoff_base_ms: DEFAULT_RETRY_BACKOFF_MS,
            upload_probe: None,
            detected_language: None,
            answered_as_qwen3_asr: false,
        }
    }

    #[cfg(any(test, feature = "cloud-integration"))]
    fn with_request_timeout(mut self, timeout: std::time::Duration) -> Self {
        self.request_timeout_override = Some(timeout);
        self
    }

    /// Relay bounds each job separately and cannot safely retry a timed-out upload.
    #[cfg(feature = "cloud-integration")]
    pub(crate) fn with_relay_timeout(self, timeout: std::time::Duration) -> Self {
        let mut provider = self.with_request_timeout(timeout);
        provider.retry_timeouts = false;
        provider
    }

    #[cfg(test)]
    fn with_retry_backoff_ms(mut self, base_ms: u64) -> Self {
        self.retry_backoff_base_ms = base_ms;
        self
    }

    fn uses_scaled_timeout(&self, audio_len_secs: f64) -> bool {
        self.provider_config.builtin_llama_server
            && (self.provider_config.model != super::models::QWEN3_ASR_SMALL_MODEL_ID
                || audio_len_secs <= SMALL_MODEL_SCALED_TIMEOUT_MAX_SECS)
    }

    fn request_timeout_for(&self, audio_len_secs: f64) -> std::time::Duration {
        if let Some(override_timeout) = self.request_timeout_override {
            return override_timeout;
        }
        if self.uses_scaled_timeout(audio_len_secs) {
            builtin_llama_request_timeout(audio_len_secs)
        } else {
            DEFAULT_REQUEST_TIMEOUT
        }
    }

    fn retry_delay(&self, attempt: u32) -> std::time::Duration {
        #[cfg(test)]
        let base_ms = self.retry_backoff_base_ms;
        #[cfg(not(test))]
        let base_ms = DEFAULT_RETRY_BACKOFF_MS;
        std::time::Duration::from_millis(base_ms * 2u64.pow(attempt - 1))
    }

    /// Build a WAV file from raw PCM 16-bit mono audio. Public so test helpers can reuse it.
    pub fn build_wav(pcm: &[u8], sample_rate: u32) -> Vec<u8> {
        let data_len = pcm.len() as u32;
        let channels: u16 = 1;
        let bits_per_sample: u16 = 16;
        let byte_rate = sample_rate * (channels as u32) * (bits_per_sample as u32) / 8;
        let block_align = channels * bits_per_sample / 8;
        let file_size = 36 + data_len;

        let mut wav = Vec::with_capacity(44 + pcm.len());
        wav.extend_from_slice(b"RIFF");
        wav.extend_from_slice(&file_size.to_le_bytes());
        wav.extend_from_slice(b"WAVE");
        wav.extend_from_slice(b"fmt ");
        wav.extend_from_slice(&16u32.to_le_bytes());
        wav.extend_from_slice(&1u16.to_le_bytes()); // PCM
        wav.extend_from_slice(&channels.to_le_bytes());
        wav.extend_from_slice(&sample_rate.to_le_bytes());
        wav.extend_from_slice(&byte_rate.to_le_bytes());
        wav.extend_from_slice(&block_align.to_le_bytes());
        wav.extend_from_slice(&bits_per_sample.to_le_bytes());
        wav.extend_from_slice(b"data");
        wav.extend_from_slice(&data_len.to_le_bytes());
        wav.extend_from_slice(pcm);
        wav
    }
}

#[async_trait]
impl SttProvider for WhisperCompatProvider {
    async fn connect(&mut self, config: &SttConfig) -> Result<(), AppError> {
        let qwen = self.provider_config.builtin_llama_server
            || qwen3_asr_model(&self.provider_config.model);
        self.stt_config = Some(if qwen {
            config.clone()
        } else {
            config.clone().words_only()
        });
        self.audio_buffer.clear();
        tracing::info!("Whisper-compatible provider ready (buffering mode)");
        Ok(())
    }

    async fn send_audio(&mut self, chunk: &[u8]) -> Result<(), AppError> {
        if self.audio_buffer.len() + chunk.len() > MAX_AUDIO_BYTES {
            return Err(AppError::Config(format!(
                "{}: audio exceeds maximum length (~12 min)",
                self.provider_config.provider_name
            )));
        }
        self.audio_buffer.extend_from_slice(chunk);
        Ok(())
    }

    async fn recv_transcript(&mut self) -> Result<Option<TranscriptEvent>, AppError> {
        // File-based providers transcribe in disconnect(); keep this future
        // pending so the pipeline select loop does not busy-spin while recording.
        std::future::pending().await
    }

    async fn disconnect(&mut self) -> Result<Option<String>, AppError> {
        self.detected_language = None;
        self.answered_as_qwen3_asr = false;
        let config = match &self.stt_config {
            Some(c) => c.clone(),
            None => return Ok(None),
        };

        if self.audio_buffer.is_empty() {
            tracing::info!("Whisper-compatible: no audio buffered, skipping");
            return Ok(None);
        }

        if let Some(probe) = &self.upload_probe {
            probe.note_audio(self.audio_buffer.len(), config.sample_rate);
        }
        let (activity, blocked) = check_speech_gate(
            &self.provider_config.provider_name,
            &self.audio_buffer,
            config.sample_rate,
            config.mvad_enabled,
            config.speech_profile,
        );
        if let Some(guard) = blocked {
            log_decision(&self.provider_config.provider_name, &activity, Some(guard));
            self.audio_buffer.clear();
            return Ok(None);
        }

        let pcm_bytes = self.audio_buffer.len();
        let audio_len_secs = pcm_bytes as f64 / (config.sample_rate as f64 * 2.0);
        let max_tokens = self
            .provider_config
            .builtin_llama_server
            .then(|| builtin_llama_max_tokens(pcm_bytes, config.sample_rate));
        let wav_data = Self::build_wav(&self.audio_buffer, config.sample_rate);
        if let Some(probe) = &self.upload_probe {
            probe.mark_started(wav_data.len());
        }
        self.audio_buffer.clear();
        tracing::info!(
            "Whisper-compatible: sending {:.1}s of audio for transcription",
            audio_len_secs
        );

        // Plan `language-prompt-library`: with auto-detect, ask for `verbose_json`, which
        // carries the detected language; a server that refuses it gets plain JSON again.
        let verbose = self.provider_config.verbose_json
            && config.language.is_none()
            && !verbose_json_refused(&self.provider_config.endpoint);
        let upload_timeout = self.request_timeout_for(audio_len_secs);
        let recovery_deadline = tokio::time::Instant::now() + upload_timeout;
        let mut result = self
            .upload_wav(
                &config,
                &wav_data,
                verbose,
                audio_len_secs,
                max_tokens,
                false,
            )
            .await;
        if verbose {
            if let Err(AppError::Api { status, .. }) = &result {
                if matches!(status, 400 | 415 | 422) {
                    tracing::info!(
                        "Speech server refused verbose_json (HTTP {status}), using plain JSON"
                    );
                    remember_verbose_json_refused(&self.provider_config.endpoint);
                    result = self
                        .upload_wav(&config, &wav_data, false, audio_len_secs, max_tokens, false)
                        .await;
                }
            }
        }
        // llama-server can read its default instruction back on short bursts of noise.
        let default_instruction_echo = |answer: &Answer| {
            self.provider_config.builtin_llama_server
                && activity.voiced_ms < super::hallucination::MAX_VOICED_MS
                && answer.text.as_deref().is_some_and(|text| {
                    super::hallucination::normalise(text) == "transcribeaudiototext"
                })
        };
        if let Ok(answer) = &result {
            if self.provider_config.builtin_llama_server
                && !answer.language_none
                && super::vocabulary::speech_prompt(&config.vocabulary).is_some()
            {
                let first_is_echo = default_instruction_echo(answer)
                    || answer.text.as_deref().is_some_and(|text| {
                        super::vocabulary::is_transcript_prompt_echo(
                            text,
                            &config.vocabulary,
                            answer.hit_output_cap,
                        )
                    });
                // The bundled GGUFs tag regular replies. An untagged reply can be a
                // paraphrase of the prompt that the exact and prefix guards miss.
                if !answer.qwen3_asr || first_is_echo {
                    tracing::info!("Whisper-compatible: retrying transcription without vocabulary");
                    let mut retry_config = config.clone();
                    retry_config.vocabulary.clear();
                    // Share the initial upload's time budget and make only one recovery request.
                    let retry = tokio::time::timeout_at(
                        recovery_deadline,
                        self.upload_wav(
                            &retry_config,
                            &wav_data,
                            false,
                            audio_len_secs,
                            max_tokens,
                            true,
                        ),
                    )
                    .await
                    .unwrap_or(Err(AppError::Timeout(upload_timeout)));
                    // An absent tag alone does not make the original text an echo.
                    if retry.is_ok() || first_is_echo {
                        result = retry;
                    }
                }
            }
        }
        if let Some(probe) = &self.upload_probe {
            probe.mark_finished();
        }
        let answer = result?;
        self.detected_language = answer.language.clone();
        self.answered_as_qwen3_asr = answer.qwen3_asr;
        if let Some(language) = &answer.language {
            tracing::info!("Whisper-compatible: detected language {language}");
        }
        if answer.language_none {
            log_decision(
                &self.provider_config.provider_name,
                &activity,
                Some(NoSpeechGuard::QwenLanguageNone),
            );
            return Ok(None);
        }
        if default_instruction_echo(&answer) {
            log_decision(
                &self.provider_config.provider_name,
                &activity,
                Some(NoSpeechGuard::PromptEcho),
            );
            return Ok(None);
        }
        Ok(accept_transcript_given_with_prefix_echo(
            &self.provider_config.provider_name,
            &activity,
            answer.text,
            &config.vocabulary,
            answer.hit_output_cap,
        ))
    }

    fn name(&self) -> &str {
        &self.provider_config.provider_name
    }

    fn set_upload_probe(&mut self, probe: crate::timing::UploadProbe) {
        self.upload_probe = Some(probe);
    }

    fn detected_language(&self) -> Option<String> {
        self.detected_language.clone()
    }

    fn answered_as_qwen3_asr(&self) -> bool {
        self.answered_as_qwen3_asr
    }
}

impl WhisperCompatProvider {
    /// Sends the WAV file. Regular uploads retry server errors up to twice and also retry
    /// timeouts under the default timeout policy. Vocabulary recovery makes a single attempt.
    /// `verbose` asks for `verbose_json`, whose `language` field says what the server heard.
    async fn upload_wav(
        &self,
        config: &SttConfig,
        wav_data: &[u8],
        verbose: bool,
        audio_len_secs: f64,
        max_tokens: Option<u32>,
        single_attempt: bool,
    ) -> Result<Answer, AppError> {
        let timeout = self.request_timeout_for(audio_len_secs);
        let retry_timeouts = self.retry_timeouts && !self.uses_scaled_timeout(audio_len_secs);
        let mut attempt = 0u32;
        loop {
            let file_part = reqwest::multipart::Part::bytes(wav_data.to_vec())
                .file_name("audio.wav")
                .mime_str("audio/wav")
                .map_err(|e| AppError::Config(e.to_string()))?;

            let mut form = reqwest::multipart::Form::new()
                .text("model", self.provider_config.model.to_string())
                .part("file", file_part);

            // Language hint. `None` means auto-detect, so the field is left out.
            if let Some(ref lang) = config.language {
                form = form.text("language", lang.clone());
            }
            if verbose {
                form = form.text("response_format", "verbose_json");
            }
            // Plan `dictionary-to-speech`: the words to expect, as OpenAI's `prompt` field.
            if let Some(prompt) = super::vocabulary::speech_prompt(&config.vocabulary) {
                form = form.text("prompt", prompt);
            }
            // With server-default sampling Qwen3-ASR can translate even the
            // same recording differently on successive attempts. Keep auto
            // detection and the user's explicit language hint unchanged.
            if self.provider_config.builtin_llama_server
                || qwen3_asr_model(&self.provider_config.model)
            {
                form = form.text("temperature", "0");
            }
            if let Some(max_tokens) = max_tokens {
                form = form.text("max_tokens", max_tokens.to_string());
            }

            let mut request = self
                .client
                .post(&self.provider_config.endpoint)
                .multipart(form)
                .timeout(timeout);

            if !config.api_key.trim().is_empty() {
                request = request.header("Authorization", format!("Bearer {}", config.api_key));
            }

            let request_started = std::time::Instant::now();
            let resp_result = request.send().await;
            tracing::info!(
                "Whisper-compatible: POST answered after {} ms ({})",
                request_started.elapsed().as_millis(),
                match &resp_result {
                    Ok(resp) => format!("HTTP {}", resp.status().as_u16()),
                    Err(_) => "request failed".to_string(),
                }
            );

            match resp_result {
                Ok(resp) => {
                    let status = resp.status();
                    let body = resp.text().await.unwrap_or_default();

                    if status.is_success() {
                        let v: serde_json::Value = serde_json::from_str(&body)
                            .map_err(|e| AppError::Config(e.to_string()))?;
                        let cap_hit = max_tokens.and_then(|cap| detect_output_cap_hit(&v, cap));
                        if let Some(hit) = cap_hit {
                            tracing::warn!(
                                provider = "llama-server",
                                dur_s = format_args!("{audio_len_secs:.2}"),
                                max_tokens = hit.max_tokens,
                                output_tokens = ?hit.output_tokens,
                                finish_reason_length = hit.finish_reason_length,
                                hit_cap = true,
                                "built-in llama-server transcription hit max_tokens cap"
                            );
                        }
                        // Plan `qwen3-asr-support`: Qwen3-ASR servers put the language in
                        // front of the text; a `language` field, when present, wins.
                        let (body, tagged) = split_language_tag(v["text"].as_str().unwrap_or(""));
                        if tagged.is_some_and(is_no_speech_language_tag) {
                            return Ok(Answer {
                                text: None,
                                language: None,
                                qwen3_asr: true,
                                hit_output_cap: cap_hit.is_some(),
                                language_none: true,
                            });
                        }
                        let cleaned = if tagged.is_some() {
                            Cow::Owned(collapse_repetitions(body, QWEN3_ASR_REPETITION_THRESHOLD))
                        } else {
                            Cow::Borrowed(body)
                        };
                        let text = normalize_transcript(&cleaned);
                        let language = v["language"]
                            .as_str()
                            .and_then(super::normalize_detected_language)
                            .or_else(|| tagged.and_then(super::normalize_detected_language));

                        tracing::info!("Whisper-compatible transcription: {} chars", text.len());

                        return Ok(Answer {
                            text: (!text.is_empty()).then_some(text),
                            language,
                            qwen3_asr: tagged.is_some(),
                            hit_output_cap: cap_hit.is_some(),
                            language_none: false,
                        });
                    } else if !single_attempt && status.as_u16() >= 500 && attempt < 2 {
                        tracing::warn!("Speech server HTTP {status} (attempt {}/3)", attempt + 1);
                        attempt += 1;
                        tokio::time::sleep(self.retry_delay(attempt)).await;
                        continue;
                    } else {
                        // Truncate at a valid UTF-8 char boundary to avoid panic on multi-byte chars
                        let truncate_at = body
                            .char_indices()
                            .take_while(|&(i, _)| i < 200)
                            .last()
                            .map(|(i, c)| i + c.len_utf8())
                            .unwrap_or(body.len());
                        let sanitized = &body[..truncate_at];
                        // A refused verbose_json is expected once per server (the caller asks
                        // again with plain JSON), so it is not an error in the log.
                        if verbose && matches!(status.as_u16(), 400 | 415 | 422) {
                            tracing::debug!("Speech server HTTP {status} for verbose_json");
                        } else {
                            tracing::error!("Speech server HTTP {status}");
                        }
                        return Err(AppError::Api {
                            status: status.as_u16(),
                            body: sanitized.to_string(),
                        });
                    }
                }
                Err(e) if !single_attempt && e.is_timeout() && retry_timeouts && attempt < 2 => {
                    tracing::warn!("Whisper-compatible timeout (attempt {}/3)", attempt + 1);
                    attempt += 1;
                    tokio::time::sleep(self.retry_delay(attempt)).await;
                    continue;
                }
                Err(e) if e.is_timeout() => {
                    tracing::warn!(
                        "Whisper-compatible timeout (attempt {}/3), stopping retries",
                        attempt + 1
                    );
                    return Err(e.into());
                }
                Err(e) => return Err(e.into()),
            }
        }
    }
}

#[cfg(test)]
mod tests {
    /// Existing protocol tests feed synthetic 440 Hz sine tones (`pcm_tone`), which FireRedAed
    /// mVAD correctly classifies as non-speech. Disable mVAD for those protocol tests; dedicated
    /// tests below exercise `SttConfig::default()` (`mvad_enabled: true`).
    fn test_stt_config() -> SttConfig {
        SttConfig {
            mvad_enabled: false,
            ..SttConfig::default()
        }
    }

    use super::super::silence::{pcm_tone, VoiceActivity};
    use super::*;

    #[tokio::test]
    async fn connect_allows_empty_api_key() {
        let mut provider = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "local-whisper".to_string(),
            endpoint: "http://localhost:8000/v1/audio/transcriptions".to_string(),
            model: "test-model".to_string(),
            verbose_json: true,
            builtin_llama_server: false,
        });

        let result = provider
            .connect(&SttConfig {
                api_key: String::new(),
                language: None,
                sample_rate: 16000,
                ..test_stt_config()
            })
            .await;

        assert!(result.is_ok());
    }

    #[tokio::test]
    async fn disconnect_marks_the_upload_on_the_probe_even_when_it_fails() {
        let mut provider = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "test-whisper".to_string(),
            // Port 9 on localhost refuses the connection at once, so no retry wait.
            endpoint: "http://127.0.0.1:9/v1/audio/transcriptions".to_string(),
            model: "test-model".to_string(),
            verbose_json: true,
            builtin_llama_server: false,
        });
        let probe = crate::timing::UploadProbe::default();
        provider.set_upload_probe(probe.clone());
        provider.connect(&test_stt_config()).await.unwrap();
        // A tone between two quiet stretches passes the voice check.
        let mut audio = vec![0u8; 16_000];
        audio.extend(pcm_tone(0.3, 1.0, 16_000));
        audio.extend(vec![0u8; 16_000]);
        provider.send_audio(&audio).await.unwrap();

        assert!(provider.disconnect().await.is_err());

        let marks = probe.snapshot();
        assert!(marks.started_at.is_some());
        assert!(marks.finished_at.is_some());
        assert_eq!(marks.pcm_bytes, 64_000);
        assert_eq!(marks.wav_bytes, 64_044);
        assert!((marks.recording_secs() - 2.0).abs() < f64::EPSILON);
    }

    #[tokio::test]
    async fn disconnect_without_audio_leaves_the_probe_empty() {
        let mut provider = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "test-whisper".to_string(),
            endpoint: "http://127.0.0.1:9/v1/audio/transcriptions".to_string(),
            model: "test-model".to_string(),
            verbose_json: true,
            builtin_llama_server: false,
        });
        let probe = crate::timing::UploadProbe::default();
        provider.set_upload_probe(probe.clone());
        provider.connect(&test_stt_config()).await.unwrap();

        assert!(matches!(provider.disconnect().await, Ok(None)));
        assert_eq!(probe.snapshot(), crate::timing::UploadMarks::default());
    }

    #[tokio::test]
    async fn silent_recording_notes_its_length_but_no_upload() {
        let mut provider = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "test-whisper".to_string(),
            endpoint: "http://127.0.0.1:9/v1/audio/transcriptions".to_string(),
            model: "test-model".to_string(),
            verbose_json: true,
            builtin_llama_server: false,
        });
        let probe = crate::timing::UploadProbe::default();
        provider.set_upload_probe(probe.clone());
        provider.connect(&test_stt_config()).await.unwrap();
        provider.send_audio(&[0u8; 64_000]).await.unwrap();

        assert!(matches!(provider.disconnect().await, Ok(None)));
        let marks = probe.snapshot();
        assert!(marks.started_at.is_none());
        assert!(marks.finished_at.is_none());
        assert_eq!(marks.wav_bytes, 0);
        assert!((marks.recording_secs() - 2.0).abs() < f64::EPSILON);
    }

    /// A transcription server that answers `verbose_json` requests with `verbose` and others
    /// with `plain` (status, body). Returns the endpoint and how many requests asked for it.
    async fn language_server(
        verbose: (u16, &'static str),
        plain: (u16, &'static str),
    ) -> (String, std::sync::Arc<std::sync::atomic::AtomicUsize>) {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!(
            "http://{}/v1/audio/transcriptions",
            listener.local_addr().unwrap()
        );
        let verbose_hits = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let counter = verbose_hits.clone();
        tokio::spawn(async move {
            while let Ok((mut socket, _)) = listener.accept().await {
                let counter = counter.clone();
                tokio::spawn(async move {
                    let mut request = Vec::new();
                    let mut buf = [0u8; 65536];
                    let header_end = loop {
                        let Ok(n) = socket.read(&mut buf).await else {
                            return;
                        };
                        if n == 0 {
                            return;
                        }
                        request.extend_from_slice(&buf[..n]);
                        if let Some(at) = request.windows(4).position(|w| w == b"\r\n\r\n") {
                            break at + 4;
                        }
                    };
                    let headers = String::from_utf8_lossy(&request[..header_end]).to_lowercase();
                    let length: usize = headers
                        .lines()
                        .find_map(|line| line.strip_prefix("content-length:"))
                        .and_then(|value| value.trim().parse().ok())
                        .unwrap_or(0);
                    while request.len() < header_end + length {
                        match socket.read(&mut buf).await {
                            Ok(0) | Err(_) => return,
                            Ok(n) => request.extend_from_slice(&buf[..n]),
                        }
                    }
                    let asks_verbose = request.windows(12).any(|w| w == b"verbose_json");
                    let (status, body) = if asks_verbose {
                        counter.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                        verbose
                    } else {
                        plain
                    };
                    let reply = format!(
                        "HTTP/1.1 {status} X\r\ncontent-type: application/json\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{body}",
                        body.len()
                    );
                    let _ = socket.write_all(reply.as_bytes()).await;
                });
            }
        });
        (url, verbose_hits)
    }

    /// A transcription server that answers every request with `body` and keeps the last
    /// request's bytes.
    async fn recording_server(
        body: impl Into<String>,
    ) -> (String, std::sync::Arc<std::sync::Mutex<Vec<u8>>>) {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let body = body.into();
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!(
            "http://{}/v1/audio/transcriptions",
            listener.local_addr().unwrap()
        );
        let seen = std::sync::Arc::new(std::sync::Mutex::new(Vec::new()));
        let keep = seen.clone();
        tokio::spawn(async move {
            while let Ok((mut socket, _)) = listener.accept().await {
                let mut request = Vec::new();
                let mut buf = [0u8; 65536];
                let header_end = loop {
                    let Ok(n) = socket.read(&mut buf).await else {
                        break None;
                    };
                    if n == 0 {
                        break None;
                    }
                    request.extend_from_slice(&buf[..n]);
                    if let Some(at) = request.windows(4).position(|w| w == b"\r\n\r\n") {
                        break Some(at + 4);
                    }
                };
                let Some(header_end) = header_end else {
                    continue;
                };
                let headers = String::from_utf8_lossy(&request[..header_end]).to_lowercase();
                let length: usize = headers
                    .lines()
                    .find_map(|line| line.strip_prefix("content-length:"))
                    .and_then(|value| value.trim().parse().ok())
                    .unwrap_or(0);
                while request.len() < header_end + length {
                    match socket.read(&mut buf).await {
                        Ok(n) if n > 0 => request.extend_from_slice(&buf[..n]),
                        _ => break,
                    }
                }
                *keep.lock().unwrap() = request;
                let reply = format!(
                    "HTTP/1.1 200 OK\r\ncontent-type: application/json\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{body}",
                    body.len()
                );
                let _ = socket.write_all(reply.as_bytes()).await;
            }
        });
        (url, seen)
    }

    async fn transcribe_answer(endpoint: &str) -> (Option<String>, WhisperCompatProvider) {
        let mut audio = vec![0u8; 16_000];
        audio.extend(pcm_tone(0.3, 1.0, 16_000));
        audio.extend(vec![0u8; 16_000]);
        transcribe_answer_with_audio(endpoint, &audio).await
    }

    async fn transcribe_answer_with_audio(
        endpoint: &str,
        audio: &[u8],
    ) -> (Option<String>, WhisperCompatProvider) {
        let mut provider = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "test-whisper".to_string(),
            endpoint: endpoint.to_string(),
            model: "test-model".to_string(),
            verbose_json: false,
            builtin_llama_server: true,
        });
        provider.connect(&test_stt_config()).await.unwrap();
        provider.send_audio(audio).await.unwrap();
        let text = provider.disconnect().await.unwrap();
        (text, provider)
    }

    async fn transcribe_given(endpoint: &str, vocabulary: &[&str]) -> Option<String> {
        let mut provider = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "test-whisper".to_string(),
            endpoint: endpoint.to_string(),
            model: "test-model".to_string(),
            verbose_json: false,
            builtin_llama_server: false,
        });
        provider
            .connect(&SttConfig {
                vocabulary: vocabulary.iter().map(|w| (*w).into()).collect(),
                ..test_stt_config()
            })
            .await
            .unwrap();
        let mut audio = vec![0u8; 16_000];
        audio.extend(pcm_tone(0.3, 1.0, 16_000));
        audio.extend(vec![0u8; 16_000]);
        provider.send_audio(&audio).await.unwrap();
        provider.disconnect().await.unwrap()
    }

    /// Plan `dictionary-to-speech`: the dictionary goes as the `prompt` field, only when there
    /// is one, and a transcript that is only those words is dropped.
    #[tokio::test]
    async fn the_dictionary_goes_as_the_prompt_field() {
        let (url, seen) = recording_server(r#"{"text":"Ask Sennett about Seabryn."}"#).await;
        let text = transcribe_given(&url, &["Seabryn", "Sennett"]).await;
        assert_eq!(text.as_deref(), Some("Ask Sennett about Seabryn."));
        let request = String::from_utf8_lossy(&seen.lock().unwrap()).to_string();
        assert!(request.contains("name=\"prompt\"\r\n\r\nSeabryn, Sennett\r\n"));

        transcribe_given(&url, &[]).await;
        let request = String::from_utf8_lossy(&seen.lock().unwrap()).to_string();
        assert!(!request.contains("name=\"prompt\""));

        let (echo, _) = recording_server(r#"{"text":"Seabryn, Sennett."}"#).await;
        assert_eq!(transcribe_given(&echo, &["Seabryn", "Sennett"]).await, None);
    }

    /// Qwen3-ASR reads "Claude (claw-ed)". Other models get the word alone.
    #[tokio::test]
    async fn only_qwen3_asr_gets_pronunciations() {
        for (model, builtin, prompt) in [
            ("whisper-1", false, "Claude, Sennett"),
            ("Qwen/Qwen3-ASR-1.7B", false, "Claude (claw-ed), Sennett"),
            ("local", true, "Claude (claw-ed), Sennett"),
        ] {
            let (url, seen) =
                recording_server(r#"{"text":"language English<asr_text>Hello there"}"#).await;
            let mut provider = WhisperCompatProvider::new(WhisperCompatConfig {
                provider_name: "test-speech".into(),
                endpoint: url,
                model: model.into(),
                verbose_json: false,
                builtin_llama_server: builtin,
            });
            let claude = super::super::vocabulary::Term {
                word: "Claude".into(),
                pronunciation: Some("claw-ed".into()),
            };
            provider
                .connect(&SttConfig {
                    vocabulary: vec![claude, "Sennett".into()],
                    ..test_stt_config()
                })
                .await
                .unwrap();
            provider.send_audio(&test_audio_2s()).await.unwrap();
            provider.disconnect().await.unwrap();
            let request = String::from_utf8_lossy(&seen.lock().unwrap()).to_string();
            assert!(
                request.contains(&format!("name=\"prompt\"\r\n\r\n{prompt}\r\n")),
                "{model}"
            );
        }
    }

    async fn transcribe_with(endpoint: &str, language: Option<&str>) -> WhisperCompatProvider {
        let mut provider = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "test-whisper".to_string(),
            endpoint: endpoint.to_string(),
            model: "test-model".to_string(),
            verbose_json: true,
            builtin_llama_server: false,
        });
        provider
            .connect(&SttConfig {
                language: language.map(str::to_string),
                ..test_stt_config()
            })
            .await
            .unwrap();
        let mut audio = vec![0u8; 16_000];
        audio.extend(pcm_tone(0.3, 1.0, 16_000));
        audio.extend(vec![0u8; 16_000]);
        provider.send_audio(&audio).await.unwrap();
        let text = provider.disconnect().await.unwrap();
        assert_eq!(text.as_deref(), Some("Hello there"));
        provider
    }

    /// Plan `language-prompt-library`: with auto-detect the provider asks for verbose_json and
    /// passes the language on; a full name becomes its code.
    #[tokio::test]
    async fn verbose_json_reports_the_detected_language() {
        let (url, verbose_hits) = language_server(
            (
                200,
                r#"{"text":"Hello there","language":"english","segments":[]}"#,
            ),
            (200, r#"{"text":"Hello there"}"#),
        )
        .await;
        let provider = transcribe_with(&url, None).await;
        assert_eq!(provider.detected_language().as_deref(), Some("en"));
        assert!(!provider.answered_as_qwen3_asr());
        assert_eq!(verbose_hits.load(std::sync::atomic::Ordering::SeqCst), 1);

        // A fixed language needs no detection: plain JSON, no detected language.
        let provider = transcribe_with(&url, Some("en")).await;
        assert_eq!(provider.detected_language(), None);
        assert_eq!(verbose_hits.load(std::sync::atomic::Ordering::SeqCst), 1);
    }

    /// Plan `qwen3-asr-support`: a Qwen3-ASR answer loses its language tag, and the tag's
    /// language counts as detected when the answer has no `language` field.
    #[tokio::test]
    async fn a_qwen3_asr_language_tag_is_removed_and_used_as_the_language() {
        let (url, _) = language_server(
            (
                200,
                r#"{"text":"language Cantonese<asr_text>Hello there","usage":{"type":"tokens"}}"#,
            ),
            (200, r#"{"text":"language English<asr_text>Hello there"}"#),
        )
        .await;
        let provider = transcribe_with(&url, None).await;
        assert_eq!(provider.detected_language().as_deref(), Some("yue"));
        assert!(provider.answered_as_qwen3_asr());

        // With a fixed language the tag is still removed.
        let provider = transcribe_with(&url, Some("en")).await;
        assert_eq!(provider.detected_language().as_deref(), Some("en"));
        assert!(provider.answered_as_qwen3_asr());
    }

    #[tokio::test]
    async fn a_server_that_refuses_verbose_json_gets_plain_json_from_then_on() {
        let (url, verbose_hits) = language_server(
            (400, r#"{"error":"response_format not supported"}"#),
            (200, r#"{"text":"Hello there"}"#),
        )
        .await;
        let provider = transcribe_with(&url, None).await;
        assert_eq!(provider.detected_language(), None);
        assert_eq!(verbose_hits.load(std::sync::atomic::Ordering::SeqCst), 1);
        // The next recording does not ask again.
        transcribe_with(&url, None).await;
        assert_eq!(verbose_hits.load(std::sync::atomic::Ordering::SeqCst), 1);
    }

    #[tokio::test]
    async fn recv_transcript_waits_for_file_based_provider() {
        let mut provider = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "test-whisper".to_string(),
            endpoint: "https://example.test/transcriptions".to_string(),
            model: "test-model".to_string(),
            verbose_json: true,
            builtin_llama_server: false,
        });

        let result = tokio::time::timeout(
            std::time::Duration::from_millis(20),
            provider.recv_transcript(),
        )
        .await;

        assert!(result.is_err());
    }

    fn test_audio_2s() -> Vec<u8> {
        let mut audio = vec![0u8; 16_000];
        audio.extend(pcm_tone(0.3, 1.0, 16_000));
        audio.extend(vec![0u8; 16_000]);
        audio
    }

    /// A server that executes `handler(attempt_index)` (1-based) on each request after reading
    /// the full HTTP request body.
    async fn scripted_server(
        handler: impl Fn(usize) -> (std::time::Duration, u16, String) + Send + Sync + 'static,
    ) -> (String, std::sync::Arc<std::sync::atomic::AtomicUsize>) {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!(
            "http://{}/v1/audio/transcriptions",
            listener.local_addr().unwrap()
        );
        let hits = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let counter = hits.clone();
        let handler = std::sync::Arc::new(handler);
        tokio::spawn(async move {
            while let Ok((mut socket, _)) = listener.accept().await {
                let counter = counter.clone();
                let handler = handler.clone();
                tokio::spawn(async move {
                    let mut request = Vec::new();
                    let mut buf = [0u8; 65536];
                    let header_end = loop {
                        let Ok(n) = socket.read(&mut buf).await else {
                            return;
                        };
                        if n == 0 {
                            return;
                        }
                        request.extend_from_slice(&buf[..n]);
                        if let Some(at) = request.windows(4).position(|w| w == b"\r\n\r\n") {
                            break at + 4;
                        }
                    };
                    let headers = String::from_utf8_lossy(&request[..header_end]).to_lowercase();
                    let length: usize = headers
                        .lines()
                        .find_map(|line| line.strip_prefix("content-length:"))
                        .and_then(|value| value.trim().parse().ok())
                        .unwrap_or(0);
                    while request.len() < header_end + length {
                        match socket.read(&mut buf).await {
                            Ok(0) | Err(_) => return,
                            Ok(n) => request.extend_from_slice(&buf[..n]),
                        }
                    }
                    let attempt = counter.fetch_add(1, std::sync::atomic::Ordering::SeqCst) + 1;
                    let (delay, status, body) = handler(attempt);
                    if !delay.is_zero() {
                        tokio::time::sleep(delay).await;
                    }
                    let reply = format!(
                        "HTTP/1.1 {status} X\r\ncontent-type: application/json\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{body}",
                        body.len()
                    );
                    let _ = socket.write_all(reply.as_bytes()).await;
                });
            }
        });
        (url, hits)
    }

    #[derive(Clone, Default)]
    struct TestLogBuffer(std::sync::Arc<std::sync::Mutex<Vec<u8>>>);

    impl TestLogBuffer {
        fn text(&self) -> String {
            String::from_utf8_lossy(&self.0.lock().unwrap()).into_owned()
        }
    }

    impl std::io::Write for TestLogBuffer {
        fn write(&mut self, bytes: &[u8]) -> std::io::Result<usize> {
            self.0.lock().unwrap().extend_from_slice(bytes);
            Ok(bytes.len())
        }

        fn flush(&mut self) -> std::io::Result<()> {
            Ok(())
        }
    }

    #[test]
    fn builtin_llama_max_tokens_scales_linearly_without_ctx_cap() {
        assert_eq!(builtin_llama_max_tokens(0, 16_000), 32);
        assert_eq!(builtin_llama_max_tokens(2, 16_000), 48);
        assert_eq!(builtin_llama_max_tokens(32_000, 16_000), 48);
        assert_eq!(builtin_llama_max_tokens(32_001, 16_000), 48);
        assert_eq!(builtin_llama_max_tokens(32_002, 16_000), 64);
        assert_eq!(builtin_llama_max_tokens(64_000, 16_000), 64);
        assert_eq!(builtin_llama_max_tokens(960_000, 16_000), 512);
        assert_eq!(builtin_llama_max_tokens(1_920_000, 16_000), 992);
        assert_eq!(builtin_llama_max_tokens(19_200_000, 16_000), 9632);
        assert_eq!(builtin_llama_max_tokens(2, 0), 48);
    }

    #[test]
    fn sampling_override_requires_a_qwen3_asr_model_name() {
        for name in [
            "qwen3-asr",
            "qwen3-asr-hk",
            "Qwen/Qwen3-ASR-1.7B",
            "qwen3-asr:latest",
        ] {
            assert!(qwen3_asr_model(name), "{name}");
        }
        for name in [
            "whisper-1",
            "some-qwen3-asr",
            "qwen3-asrtest",
            "qwen3-asr/other",
            "",
        ] {
            assert!(!qwen3_asr_model(name), "{name}");
        }
    }

    #[tokio::test]
    async fn external_qwen_uses_zero_temperature_without_forcing_language_or_token_cap() {
        for language in [None, Some("ja".to_owned())] {
            let (url, seen) =
                recording_server(r#"{"text":"language Japanese<asr_text>今日は"}"#).await;
            let mut provider = WhisperCompatProvider::new(WhisperCompatConfig {
                provider_name: "Speech".into(),
                endpoint: url,
                model: "qwen3-asr-hk".into(),
                verbose_json: true,
                builtin_llama_server: false,
            });
            provider
                .connect(&SttConfig {
                    language: language.clone(),
                    ..test_stt_config()
                })
                .await
                .unwrap();
            provider.send_audio(&test_audio_2s()).await.unwrap();
            assert_eq!(
                provider.disconnect().await.unwrap().as_deref(),
                Some("今日は")
            );
            let request = String::from_utf8_lossy(&seen.lock().unwrap()).to_string();
            assert_eq!(
                request.matches("name=\"temperature\"\r\n\r\n0\r\n").count(),
                1
            );
            assert!(!request.contains("name=\"max_tokens\""));
            assert!(!request.contains("name=\"task\""));
            assert_eq!(request.contains("name=\"language\""), language.is_some());
            assert_eq!(request.contains("verbose_json"), language.is_none());
        }
    }

    #[tokio::test]
    async fn builtin_llama_sends_temperature_zero_and_max_tokens_while_whisper_omits_them() {
        let (url, seen) = recording_server(r#"{"text":"language Cantonese<asr_text>你好"}"#).await;

        let mut builtin = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "builtin-qwen".to_string(),
            endpoint: url.clone(),
            model: "qwen3-asr-1.7b".to_string(),
            verbose_json: false,
            builtin_llama_server: true,
        });
        builtin.connect(&test_stt_config()).await.unwrap();
        builtin.send_audio(&test_audio_2s()).await.unwrap();
        assert_eq!(builtin.disconnect().await.unwrap().as_deref(), Some("你好"));
        let builtin_req = String::from_utf8_lossy(&seen.lock().unwrap()).to_string();
        assert!(builtin_req.contains("name=\"temperature\"\r\n\r\n0\r\n"));
        assert!(builtin_req.contains("name=\"max_tokens\"\r\n\r\n64\r\n"));

        let mut external = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "external-whisper".to_string(),
            endpoint: url,
            model: "whisper-1".to_string(),
            verbose_json: false,
            builtin_llama_server: false,
        });
        external.connect(&test_stt_config()).await.unwrap();
        external.send_audio(&test_audio_2s()).await.unwrap();
        assert_eq!(
            external.disconnect().await.unwrap().as_deref(),
            Some("你好")
        );
        let external_req = String::from_utf8_lossy(&seen.lock().unwrap()).to_string();
        assert!(!external_req.contains("name=\"temperature\""));
        assert!(!external_req.contains("name=\"max_tokens\""));
    }

    // Exercise the real multipart upload path and check every actual request, including
    // requests unexpectedly retried on HTTP errors.
    async fn transcribe_with_prompt(
        builtin: bool,
        vocabulary: &[&str],
        first: wiremock::ResponseTemplate,
        retry: Option<wiremock::ResponseTemplate>,
        timeout: std::time::Duration,
    ) -> (Result<Option<String>, AppError>, WhisperCompatProvider) {
        use wiremock::matchers::method;
        use wiremock::{Mock, MockServer};

        let vocabulary: Vec<_> = vocabulary.iter().map(|word| (*word).into()).collect();
        let prompt = super::super::vocabulary::speech_prompt(&vocabulary);
        let server = MockServer::builder().start().await;
        Mock::given(method("POST"))
            .and(|request: &wiremock::Request| {
                let field = b"name=\"prompt\"";
                request
                    .body
                    .windows(field.len())
                    .any(|value| value == field)
            })
            .respond_with(first.clone())
            .with_priority(1)
            .expect(u64::from(prompt.is_some()))
            .mount(&server)
            .await;
        let expected_retry = retry.is_some();
        Mock::given(method("POST"))
            .respond_with(retry.unwrap_or(first))
            .with_priority(2)
            .expect(u64::from(expected_retry || prompt.is_none()))
            .mount(&server)
            .await;

        let mut provider = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "test-speech".into(),
            endpoint: format!("{}/v1/audio/transcriptions", server.uri()),
            model: "qwen3-asr-1.7b".into(),
            verbose_json: false,
            builtin_llama_server: builtin,
        })
        .with_request_timeout(timeout)
        .with_retry_backoff_ms(10);
        provider
            .connect(&SttConfig {
                vocabulary,
                ..test_stt_config()
            })
            .await
            .unwrap();
        provider.send_audio(&test_audio_2s()).await.unwrap();
        let result = provider.disconnect().await;

        let requests = server.received_requests().await.unwrap();
        assert_eq!(requests.len(), 1 + usize::from(expected_retry));
        let first_body = String::from_utf8_lossy(&requests[0].body);
        if let Some(prompt) = prompt {
            assert!(first_body.contains(&format!("name=\"prompt\"\r\n\r\n{prompt}\r\n")));
        } else {
            assert!(!first_body.contains("name=\"prompt\""));
        }
        if expected_retry {
            let retry_body = String::from_utf8_lossy(&requests[1].body);
            assert!(!retry_body.contains("name=\"prompt\""));
            assert!(retry_body.contains("name=\"max_tokens\"\r\n\r\n64\r\n"));
        }
        (result, provider)
    }

    fn transcription(text: &str) -> wiremock::ResponseTemplate {
        wiremock::ResponseTemplate::new(200).set_body_json(serde_json::json!({ "text": text }))
    }

    #[tokio::test]
    async fn builtin_llama_retries_untagged_vocabulary_with_any_last_word() {
        let (result, provider) = transcribe_with_prompt(
            true,
            &["Seabryn", "Tyde", "Greyson", "Sennett", "鰂魚涌", "廣東話"],
            transcription("Seabryn, Tyde, Greyson, Sennett, 鰂魚涌, Cantonese"),
            Some(transcription("language Cantonese<asr_text>記得帶遮")),
            DEFAULT_REQUEST_TIMEOUT,
        )
        .await;
        assert_eq!(result.unwrap().as_deref(), Some("記得帶遮"));
        assert!(provider.answered_as_qwen3_asr());
        assert_eq!(provider.detected_language().as_deref(), Some("yue"));

        let (result, provider) = transcribe_with_prompt(
            true,
            &["Seabryn", "鰂魚涌", "九龍"],
            transcription("Seabryn, 鰂魚涌, Kowloon"),
            Some(transcription("聽朝去九龍")),
            DEFAULT_REQUEST_TIMEOUT,
        )
        .await;
        assert_eq!(result.unwrap().as_deref(), Some("聽朝去九龍"));
        assert!(!provider.answered_as_qwen3_asr());
    }

    const ECHO_DICTIONARY: &[&str] = &["Seabryn", "Sennett", "鰂魚涌", "太古坊"];
    const TAGGED_ECHO: &str = "language Cantonese<asr_text>Seabryn, Sennett";

    fn capped_transcription(text: &str) -> wiremock::ResponseTemplate {
        wiremock::ResponseTemplate::new(200).set_body_json(serde_json::json!({
            "text": text,
            "finish_reason": "length",
        }))
    }

    #[tokio::test]
    async fn builtin_llama_recovers_tagged_exact_and_truncated_echoes() {
        for first in [
            transcription(TAGGED_ECHO),
            capped_transcription("language Cantonese<asr_text>Seabryn, Sennett, 鰂魚"),
        ] {
            let (result, _) = transcribe_with_prompt(
                true,
                ECHO_DICTIONARY,
                first,
                Some(transcription("language Cantonese<asr_text>聽日見")),
                DEFAULT_REQUEST_TIMEOUT,
            )
            .await;
            assert_eq!(result.unwrap().as_deref(), Some("聽日見"));
        }
    }

    #[tokio::test]
    async fn builtin_llama_drops_echo_and_empty_text_after_one_retry() {
        for retry in [
            transcription("Seabryn, Sennett"),
            capped_transcription("language Cantonese<asr_text>Seabryn, Sennett, 鰂魚"),
            transcription(""),
        ] {
            let (result, _) = transcribe_with_prompt(
                true,
                ECHO_DICTIONARY,
                transcription(TAGGED_ECHO),
                Some(retry),
                DEFAULT_REQUEST_TIMEOUT,
            )
            .await;
            assert_eq!(result.unwrap(), None);
        }
    }

    #[tokio::test]
    async fn failed_vocabulary_retry_keeps_only_a_first_answer_that_is_not_an_echo() {
        let retry = wiremock::ResponseTemplate::new(503);
        let (result, _) = transcribe_with_prompt(
            true,
            ECHO_DICTIONARY,
            transcription("聽日見"),
            Some(retry.clone()),
            DEFAULT_REQUEST_TIMEOUT,
        )
        .await;
        assert_eq!(result.unwrap().as_deref(), Some("聽日見"));

        let (result, _) = transcribe_with_prompt(
            true,
            ECHO_DICTIONARY,
            transcription(TAGGED_ECHO),
            Some(retry),
            DEFAULT_REQUEST_TIMEOUT,
        )
        .await;
        assert!(matches!(result, Err(AppError::Api { status: 503, .. })));
    }

    #[tokio::test]
    async fn vocabulary_retry_uses_remaining_upload_time() {
        use std::time::Duration;

        let budget = Duration::from_millis(800);
        let (result, _) = transcribe_with_prompt(
            true,
            ECHO_DICTIONARY,
            transcription(TAGGED_ECHO).set_delay(Duration::from_millis(350)),
            Some(transcription("聽日見").set_delay(Duration::from_millis(600))),
            budget,
        )
        .await;
        assert!(matches!(result, Err(AppError::Timeout(duration)) if duration == budget));
    }

    #[tokio::test]
    async fn builtin_llama_keeps_tagged_speech_and_no_speech_to_one_request() {
        for (response, expected) in [
            (
                transcription("language Cantonese<asr_text>聽日見"),
                Some("聽日見"),
            ),
            (
                capped_transcription("language Cantonese<asr_text>我陣間用 Seabryn 去鰂魚涌開會。"),
                Some("我陣間用 Seabryn 去鰂魚涌開會。"),
            ),
            (
                wiremock::ResponseTemplate::new(200).set_body_json(serde_json::json!({
                    "text": "language Cantonese<asr_text>Seabryn, Sennett, 鰂魚",
                    "finish_reason": "stop",
                })),
                Some("Seabryn, Sennett, 鰂魚"),
            ),
            (
                transcription("language None<asr_text>Seabryn, Sennett"),
                None,
            ),
        ] {
            let (result, _) = transcribe_with_prompt(
                true,
                ECHO_DICTIONARY,
                response,
                None,
                DEFAULT_REQUEST_TIMEOUT,
            )
            .await;
            assert_eq!(result.unwrap().as_deref(), expected);
        }
    }

    #[tokio::test]
    async fn external_server_and_builtin_without_a_prompt_do_not_retry_untagged_text() {
        for (builtin, dictionary, response, expected) in [
            (
                true,
                &[" ", ""][..],
                transcription("聽日見"),
                Some("聽日見"),
            ),
            (
                false,
                ECHO_DICTIONARY,
                transcription("聽日見"),
                Some("聽日見"),
            ),
            (
                false,
                ECHO_DICTIONARY,
                transcription("Seabryn, Sennett"),
                None,
            ),
            (
                false,
                ECHO_DICTIONARY,
                capped_transcription("language Cantonese<asr_text>Seabryn, Sennett, 鰂魚"),
                Some("Seabryn, Sennett, 鰂魚"),
            ),
        ] {
            let (result, _) = transcribe_with_prompt(
                builtin,
                dictionary,
                response,
                None,
                DEFAULT_REQUEST_TIMEOUT,
            )
            .await;
            assert_eq!(result.unwrap().as_deref(), expected);
        }
    }

    #[tokio::test]
    async fn builtin_llama_fails_fast_on_timeout_but_retries_5xx_while_external_retries_timeout() {
        let slow_delay = std::time::Duration::from_millis(400);
        let fast_timeout = std::time::Duration::from_millis(80);

        // 1. Built-in llama-server fails fast on timeout (1 attempt, no retry).
        let (timeout_url, timeout_hits) =
            scripted_server(move |_| (slow_delay, 200, r#"{"text":"late"}"#.to_string())).await;
        let mut builtin_timeout = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "builtin-qwen".to_string(),
            endpoint: timeout_url,
            model: "qwen3-asr-0.6b".to_string(),
            verbose_json: false,
            builtin_llama_server: true,
        })
        .with_request_timeout(fast_timeout)
        .with_retry_backoff_ms(10);
        builtin_timeout.connect(&test_stt_config()).await.unwrap();
        builtin_timeout.send_audio(&test_audio_2s()).await.unwrap();
        assert!(builtin_timeout.disconnect().await.is_err());
        assert_eq!(timeout_hits.load(std::sync::atomic::Ordering::SeqCst), 1);

        // 2. Built-in llama-server still retries HTTP 5xx up to 3 total attempts.
        let (retry_5xx_url, retry_5xx_hits) = scripted_server(|attempt| {
            if attempt < 3 {
                (
                    std::time::Duration::ZERO,
                    503,
                    r#"{"error":"busy"}"#.to_string(),
                )
            } else {
                (
                    std::time::Duration::ZERO,
                    200,
                    r#"{"text":"language Cantonese<asr_text>得咗"}"#.to_string(),
                )
            }
        })
        .await;
        let mut builtin_5xx = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "builtin-qwen".to_string(),
            endpoint: retry_5xx_url,
            model: "qwen3-asr-0.6b".to_string(),
            verbose_json: false,
            builtin_llama_server: true,
        })
        .with_request_timeout(fast_timeout)
        .with_retry_backoff_ms(10);
        builtin_5xx.connect(&test_stt_config()).await.unwrap();
        builtin_5xx.send_audio(&test_audio_2s()).await.unwrap();
        assert_eq!(
            builtin_5xx.disconnect().await.unwrap().as_deref(),
            Some("得咗")
        );
        assert_eq!(retry_5xx_hits.load(std::sync::atomic::Ordering::SeqCst), 3);

        // 3. Built-in llama-server fails promptly on connect errors.
        let mut builtin_connect = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "builtin-qwen".to_string(),
            endpoint: "http://127.0.0.1:9/v1/audio/transcriptions".to_string(),
            model: "qwen3-asr-0.6b".to_string(),
            verbose_json: false,
            builtin_llama_server: true,
        })
        .with_request_timeout(fast_timeout)
        .with_retry_backoff_ms(10);
        builtin_connect.connect(&test_stt_config()).await.unwrap();
        builtin_connect.send_audio(&test_audio_2s()).await.unwrap();
        assert!(builtin_connect.disconnect().await.is_err());

        // 4. External server preserves existing timeout retries (3 total attempts).
        let (ext_timeout_url, ext_hits) = scripted_server(move |attempt| {
            if attempt < 3 {
                (slow_delay, 200, r#"{"text":"late"}"#.to_string())
            } else {
                (
                    std::time::Duration::ZERO,
                    200,
                    r#"{"text":"Recovered"}"#.to_string(),
                )
            }
        })
        .await;
        let mut external_timeout = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "external-whisper".to_string(),
            endpoint: ext_timeout_url,
            model: "whisper-1".to_string(),
            verbose_json: false,
            builtin_llama_server: false,
        })
        .with_request_timeout(fast_timeout)
        .with_retry_backoff_ms(10);
        external_timeout.connect(&test_stt_config()).await.unwrap();
        external_timeout.send_audio(&test_audio_2s()).await.unwrap();
        assert_eq!(
            external_timeout.disconnect().await.unwrap().as_deref(),
            Some("Recovered")
        );
        assert_eq!(ext_hits.load(std::sync::atomic::Ordering::SeqCst), 3);
    }

    #[tokio::test]
    async fn builtin_llama_logs_cap_hit_metrics_privately_and_keeps_transcript() {
        use tracing::instrument::WithSubscriber as _;

        // Unit checks on `detect_output_cap_hit`.
        assert_eq!(
            detect_output_cap_hit(&serde_json::json!({"usage": {"output_tokens": 64}}), 64),
            Some(CapHitMetrics {
                max_tokens: 64,
                output_tokens: Some(64),
                finish_reason_length: false,
            })
        );
        assert_eq!(
            detect_output_cap_hit(&serde_json::json!({"usage": {"completion_tokens": 65}}), 64),
            Some(CapHitMetrics {
                max_tokens: 64,
                output_tokens: Some(65),
                finish_reason_length: false,
            })
        );
        assert_eq!(
            detect_output_cap_hit(&serde_json::json!({"finish_reason": "length"}), 64),
            Some(CapHitMetrics {
                max_tokens: 64,
                output_tokens: None,
                finish_reason_length: true,
            })
        );
        assert_eq!(
            detect_output_cap_hit(
                &serde_json::json!({"choices": [{"finish_reason": "length"}]}),
                64
            ),
            Some(CapHitMetrics {
                max_tokens: 64,
                output_tokens: None,
                finish_reason_length: true,
            })
        );
        assert_eq!(
            detect_output_cap_hit(
                &serde_json::json!({"usage": {"output_tokens": 63}, "finish_reason": "stop"}),
                64
            ),
            None
        );

        let transcript = "呢句係正常轉寫內容";
        let payload = serde_json::json!({
            "text": format!("language Cantonese<asr_text>{transcript}"),
            "usage": {
                "type": "tokens",
                "input_tokens": 30,
                "output_tokens": 64,
                "total_tokens": 94
            }
        })
        .to_string();
        let (url, _) = recording_server(payload).await;

        let buffer = TestLogBuffer::default();
        let writer = buffer.clone();
        let subscriber = tracing_subscriber::fmt()
            .with_max_level(tracing::Level::WARN)
            .with_ansi(false)
            .with_writer(move || writer.clone())
            .finish();

        async {
            let mut builtin = WhisperCompatProvider::new(WhisperCompatConfig {
                provider_name: "builtin-qwen".to_string(),
                endpoint: url.clone(),
                model: "qwen3-asr-1.7b".to_string(),
                verbose_json: false,
                builtin_llama_server: true,
            });
            builtin.connect(&test_stt_config()).await.unwrap();
            builtin.send_audio(&test_audio_2s()).await.unwrap();
            assert_eq!(
                builtin.disconnect().await.unwrap().as_deref(),
                Some(transcript)
            );
        }
        .with_subscriber(subscriber)
        .await;

        let builtin_logs = buffer.text();
        assert!(builtin_logs.contains("hit_cap=true"), "{builtin_logs}");
        assert!(builtin_logs.contains("max_tokens=64"), "{builtin_logs}");
        assert!(
            builtin_logs.contains("output_tokens=Some(64)"),
            "{builtin_logs}"
        );
        assert!(!builtin_logs.contains(transcript), "{builtin_logs}");

        let ext_buffer = TestLogBuffer::default();
        let ext_writer = ext_buffer.clone();
        let ext_subscriber = tracing_subscriber::fmt()
            .with_max_level(tracing::Level::WARN)
            .with_ansi(false)
            .with_writer(move || ext_writer.clone())
            .finish();

        async {
            let mut external = WhisperCompatProvider::new(WhisperCompatConfig {
                provider_name: "external-whisper".to_string(),
                endpoint: url,
                model: "whisper-1".to_string(),
                verbose_json: false,
                builtin_llama_server: false,
            });
            external.connect(&test_stt_config()).await.unwrap();
            external.send_audio(&test_audio_2s()).await.unwrap();
            assert_eq!(
                external.disconnect().await.unwrap().as_deref(),
                Some(transcript)
            );
        }
        .with_subscriber(ext_subscriber)
        .await;

        assert!(!ext_buffer.text().contains("hit_cap=true"));
    }

    #[tokio::test]
    async fn default_llama_server_prompt_echo_is_only_dropped_for_builtin_on_short_audio() {
        let prompt_payload = serde_json::json!({
            "text": "language English<asr_text>Transcribe audio to text"
        })
        .to_string();
        let (prompt_url, _) = recording_server(prompt_payload).await;
        let mut provider = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "builtin-qwen".to_string(),
            endpoint: prompt_url,
            model: "qwen3-asr-1.7b".to_string(),
            verbose_json: false,
            builtin_llama_server: true,
        });
        provider.connect(&test_stt_config()).await.unwrap();
        provider.send_audio(&test_audio_2s()).await.unwrap();
        assert_eq!(provider.disconnect().await.unwrap(), None);

        provider.provider_config.builtin_llama_server = false;
        provider.connect(&test_stt_config()).await.unwrap();
        provider.send_audio(&test_audio_2s()).await.unwrap();
        assert_eq!(
            provider.disconnect().await.unwrap().as_deref(),
            Some("Transcribe audio to text")
        );
    }

    #[test]
    fn builtin_llama_request_timeout_scales_with_duration_while_external_stays_60s() {
        let builtin = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "builtin-qwen".to_string(),
            endpoint: "http://127.0.0.1:4321/v1/audio/transcriptions".to_string(),
            model: "qwen3-asr-1.7b".to_string(),
            verbose_json: false,
            builtin_llama_server: true,
        });
        let external = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "external-whisper".to_string(),
            endpoint: "https://example.test/v1/audio/transcriptions".to_string(),
            model: "whisper-1".to_string(),
            verbose_json: true,
            builtin_llama_server: false,
        });

        let small = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "builtin-qwen".to_string(),
            endpoint: builtin.provider_config.endpoint.clone(),
            model: super::super::models::QWEN3_ASR_SMALL_MODEL_ID.to_string(),
            verbose_json: false,
            builtin_llama_server: true,
        });
        assert!(small.uses_scaled_timeout(400.0));
        assert_eq!(small.request_timeout_for(400.0).as_secs(), 630);
        assert!(!small.uses_scaled_timeout(400.1));
        assert_eq!(small.request_timeout_for(600.0).as_secs(), 60);

        for (dur_s, expected_secs) in [
            (0.0, 60),
            (10.0, 60),
            (20.0, 60),
            (20.1, 61),
            (60.0, 120),
            (180.0, 300),
            (600.0, 930),
            (720.0, 1110),
            (-1.0, 60),
            (-600.0, 60),
            (f64::NAN, 60),
            (f64::INFINITY, 60),
            (f64::NEG_INFINITY, 60),
            (f64::MAX, 60),
        ] {
            let expected = std::time::Duration::from_secs(expected_secs);
            assert_eq!(
                builtin_llama_request_timeout(dur_s),
                expected,
                "dur_s={dur_s:?}"
            );
            assert_eq!(
                builtin.request_timeout_for(dur_s),
                expected,
                "builtin provider dur_s={dur_s:?}"
            );
            assert_eq!(
                external.request_timeout_for(dur_s),
                std::time::Duration::from_secs(60),
                "external provider must stay at 60s for dur_s={dur_s:?}"
            );
        }
    }

    #[tokio::test]
    async fn qwen3_asr_language_none_drops_empty_and_trailing_leakage() {
        for raw in [
            "language None<asr_text>",
            "language None<asr_text>language Cantonese<asr_text>我哋嘅生活",
            "language None<asr_text>係呀",
            "language none<asr_text>雜字",
        ] {
            let payload = serde_json::json!({ "text": raw }).to_string();
            let (url, _) = recording_server(payload).await;
            let (text, provider) = transcribe_answer(&url).await;
            assert_eq!(text, None, "{raw:?}");
            assert_eq!(provider.detected_language(), None, "{raw:?}");
            assert!(provider.answered_as_qwen3_asr(), "{raw:?}");
        }
    }

    #[tokio::test]
    async fn qwen3_asr_repetition_tail_is_collapsed_before_hallucination_guard() {
        let cases = [
            (
                format!("最後尾嗰首歌唔知乜嘢內容{}", " 唔好講".repeat(41)),
                "最後尾嗰首歌唔知乜嘢內容唔好講",
            ),
            (
                format!(
                    "諗下先啦。 佢喺度搣嗰啲鬚呢，其實開始喺度縮嘅。 {}絲毫",
                    "絲毫絲毫。 ".repeat(31)
                ),
                "諗下先啦。佢喺度搣嗰啲鬚呢，其實開始喺度縮嘅。絲毫絲毫。絲毫",
            ),
            (
                format!(
                    "加油啦！擘開隻眼。腫腫咗呀？Streaming spectator，哎呀幾好睇喎講真。冇啦冇啦冇啦，心態已崩。{}哎",
                    "哎呀！".repeat(68)
                ),
                "加油啦！擘開隻眼。腫腫咗呀？Streaming spectator，哎呀幾好睇喎講真。冇啦冇啦冇啦，心態已崩。哎呀！哎",
            ),
            ("係呀！".repeat(84), "係呀！"),
        ];

        for (raw_body, expected_clean) in cases {
            // Red check: without repetition collapsing, the full-segment loop guard drops it.
            let raw_normalized = normalize_transcript(&raw_body);
            assert!(
                super::super::hallucination::is_likely_hallucination(&raw_normalized, 1000, 2000,),
                "expected uncollapsed loop to be dropped by full-segment guard: {raw_normalized:?}"
            );

            // Green check: collapsing before hallucination guard recovers the spoken prefix.
            let payload = serde_json::json!({
                "text": format!("language Cantonese<asr_text>{raw_body}")
            })
            .to_string();
            let (url, _) = recording_server(payload).await;
            let (text, provider) = transcribe_answer(&url).await;
            assert_eq!(text.as_deref(), Some(expected_clean));
            assert_eq!(provider.detected_language().as_deref(), Some("yue"));
            assert!(provider.answered_as_qwen3_asr());
        }

        // Natural Cantonese reduplication and mixed-language dictation stay untouched.
        let natural = "慢慢行，睇睇先，我哋聽日 three o'clock 喺會議室開會，記得帶齊 laptop 呀。";
        let payload = serde_json::json!({
            "text": format!("language Cantonese<asr_text>{natural}")
        })
        .to_string();
        let (url, _) = recording_server(payload).await;
        let (text, provider) = transcribe_answer(&url).await;
        assert_eq!(text.as_deref(), Some(natural));
        assert_eq!(provider.detected_language().as_deref(), Some("yue"));
        assert!(provider.answered_as_qwen3_asr());
    }

    #[tokio::test]
    async fn extreme_loops_and_collapsed_subtitle_echoes_are_dropped() {
        // Without a Qwen3-ASR tag, a high token-rate loop is still dropped by the guard.
        let untagged_loop = serde_json::json!({
            "text": "有好多嘅節奏，".repeat(25)
        })
        .to_string();
        let (url, _) = recording_server(untagged_loop).await;
        let (text, provider) = transcribe_answer(&url).await;
        assert_eq!(text, None);
        assert!(!provider.answered_as_qwen3_asr());

        // Below the Qwen3-ASR pattern threshold (< 20), an extreme >12 tok/s loop is still dropped.
        let short_qwen_loop = serde_json::json!({
            "text": format!("language Cantonese<asr_text>{}", "有好多嘅節奏，".repeat(12))
        })
        .to_string();
        let (url, _) = recording_server(short_qwen_loop).await;
        let (text, provider) = transcribe_answer(&url).await;
        assert_eq!(text, None);
        assert_eq!(provider.detected_language().as_deref(), Some("yue"));
        assert!(provider.answered_as_qwen3_asr());

        // The repeat collapse leaves an exact subtitle echo that the short-audio guard drops.
        let prior_loop = serde_json::json!({
            "text": format!("language Cantonese<asr_text>{}", "多謝收看。".repeat(25))
        })
        .to_string();
        let (url, _) = recording_server(prior_loop).await;
        let (text, provider) = transcribe_answer(&url).await;
        assert_eq!(text, None);
        assert_eq!(provider.detected_language().as_deref(), Some("yue"));
        assert!(provider.answered_as_qwen3_asr());
    }

    #[test]
    fn qwen3_asr_language_none_logs_single_unified_speech_check_decision() {
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        let buffer = TestLogBuffer::default();
        let writer = buffer.clone();
        let subscriber = tracing_subscriber::fmt()
            .with_max_level(tracing::Level::INFO)
            .with_ansi(false)
            .with_writer(move || writer.clone())
            .finish();
        tracing::subscriber::with_default(subscriber, || {
            rt.block_on(async {
                let payload = serde_json::json!({
                    "text": "language None<asr_text>我哋嘅生活"
                })
                .to_string();
                let (url, _) = recording_server(payload).await;
                let (text, provider) = transcribe_answer(&url).await;
                assert_eq!(text, None);
                assert_eq!(provider.detected_language(), None);
                assert!(provider.answered_as_qwen3_asr());
            });
        });
        let logs = buffer.text();
        let speech_check_lines: Vec<&str> = logs
            .lines()
            .filter(|line| line.contains("speech check:"))
            .collect();
        assert_eq!(speech_check_lines.len(), 1, "{logs}");
        assert!(
            speech_check_lines[0].contains("no speech (qwen3-asr language none)"),
            "{logs}"
        );
        assert!(!logs.contains("test-whisper"), "{logs}");
        assert!(!logs.contains("127.0.0.1"), "{logs}");
        assert!(!logs.contains("我哋嘅生活"), "{logs}");
        assert!(!logs.contains("empty transcript"), "{logs}");
        assert!(!logs.contains("reported no speech"), "{logs}");
    }

    #[tokio::test]
    async fn qwen3_asr_preserves_slow_short_dictation() {
        // Leave enough quiet windows after edge trimming to establish the noise floor.
        // The measured rate is still below the old 2.5 chars/s threshold.
        let mut audio = vec![0u8; 9_600];
        audio.extend(pcm_tone(0.3, 3.4, 16_000));
        audio.extend(vec![0u8; 9_600]);
        let activity = VoiceActivity::measure(&audio, 16_000);
        assert_eq!(activity.duration_ms, 4000);
        assert_eq!(activity.voiced_ms, 3400);
        assert!(activity.has_speech());

        let payload = r#"{"text":"language Cantonese<asr_text>我哋嘅生活好開心"}"#;
        let (url, _) = recording_server(payload).await;
        let (text, provider) = transcribe_answer_with_audio(&url, &audio).await;
        assert_eq!(text.as_deref(), Some("我哋嘅生活好開心"));
        assert_eq!(provider.detected_language().as_deref(), Some("yue"));
        assert!(provider.answered_as_qwen3_asr());
    }

    #[tokio::test]
    async fn mvad_blocks_loud_instrumental_music_without_uploading() {
        let (endpoint, captured) = recording_server(r#"{"text":"should not be called"}"#).await;
        let wav_path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("tests/fixtures/mvad/nonspeech_instrumental.wav");
        let wav = std::fs::read(&wav_path).unwrap();
        let (pcm, sr) = super::super::mvad::parse_wav_pcm16_mono(&wav).unwrap();
        let mut padded = vec![0u8; (sr as usize / 2) * 2];
        padded.extend_from_slice(&pcm);
        padded.extend(vec![0u8; (sr as usize / 2) * 2]);

        let mut provider = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "Test".to_string(),
            endpoint,
            model: "test-model".to_string(),
            verbose_json: true,
            builtin_llama_server: false,
        });
        provider.connect(&SttConfig::default()).await.unwrap();
        provider.send_audio(&padded).await.unwrap();
        let result = provider.disconnect().await.unwrap();
        assert_eq!(result, None);
        assert!(
            captured.lock().unwrap().is_empty(),
            "instrumental music must be blocked by mVAD before HTTP upload"
        );
    }

    #[tokio::test]
    async fn mvad_allows_real_speech_fixture_through_to_transcription() {
        let (endpoint, captured) = recording_server(r#"{"text":"Send it now."}"#).await;
        let wav_path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("tests/fixtures/mvad/speech_en.wav");
        let wav = std::fs::read(&wav_path).unwrap();
        let (pcm, sr) = super::super::mvad::parse_wav_pcm16_mono(&wav).unwrap();
        let mut padded = vec![0u8; (sr as usize / 4) * 2];
        padded.extend_from_slice(&pcm);
        padded.extend(vec![0u8; (sr as usize / 4) * 2]);

        let mut provider = WhisperCompatProvider::new(WhisperCompatConfig {
            provider_name: "Test".to_string(),
            endpoint,
            model: "test-model".to_string(),
            verbose_json: true,
            builtin_llama_server: false,
        });
        provider.connect(&SttConfig::default()).await.unwrap();
        provider.send_audio(&padded).await.unwrap();
        let result = provider.disconnect().await.unwrap();
        assert_eq!(result.as_deref(), Some("Send it now."));
        assert!(!captured.lock().unwrap().is_empty());
    }
}
