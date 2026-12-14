use std::{sync::OnceLock, time::Duration};

use reqwest::header::{CONTENT_TYPE, RETRY_AFTER};
use serde::{Deserialize, Serialize};
use tokio::{
    sync::{Mutex, RwLock},
    time::Instant,
};

use super::{
    decode_model_bytes, load_account_token, parse_api_origin, Capabilities, HostTransport,
    TextReply, CAPABILITIES_TIMEOUT,
};
use crate::relay_account_http as account;
use crate::relay_models::{self, Reply};
use serde_json::{json, Value};

// Serialize the brief credential read and selection commit with sign-in and
// sign-out. Never hold this over an inference request.
pub(crate) static SESSION_CHANGE: RwLock<()> = RwLock::const_new(());

const DICTATION_HEADER: &str = "x-koel-dictation";
const MAX_PAYLOAD: usize = 1024 * 1024;

#[derive(Clone, Copy, Debug, Deserialize, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Code {
    InvalidRequest,
    Unauthenticated,
    PlanRequired,
    QuotaExhausted,
    KindNotAvailable,
    TooLarge,
    HandlerFailed,
    RateLimited,
    Busy,
    Unavailable,
    Network,
}

impl Code {
    fn from_status(status: u16, body: Option<Code>) -> Self {
        match status {
            400 => Self::InvalidRequest,
            401 => Self::Unauthenticated,
            402 if body == Some(Self::QuotaExhausted) => Self::QuotaExhausted,
            402 => Self::PlanRequired,
            403 => Self::KindNotAvailable,
            413 => Self::TooLarge,
            422 => Self::HandlerFailed,
            429 => Self::RateLimited,
            503 if body == Some(Self::Busy) => Self::Busy,
            _ => Self::Unavailable,
        }
    }
}

#[derive(Clone, Copy, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HostedError {
    pub code: Code,
    #[serde(skip_serializing_if = "Option::is_none")]
    retry_after_seconds: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    resets_at_ms: Option<i64>,
}

impl From<Code> for HostedError {
    fn from(code: Code) -> Self {
        Self {
            code,
            retry_after_seconds: None,
            resets_at_ms: None,
        }
    }
}

impl std::fmt::Display for HostedError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "Koel Cloud ({:?})", self.code)
    }
}

impl std::error::Error for HostedError {}

impl HostedError {
    pub(crate) fn from_request(error: anyhow::Error) -> Self {
        error
            .downcast::<Self>()
            .unwrap_or_else(|_| Code::HandlerFailed.into())
    }

    pub(crate) fn user_error(self) -> crate::error::UserError {
        crate::error::UserError {
            code: "hosted_inference".into(),
            details: serde_json::to_string(&self).ok(),
            retry_count: 0,
        }
    }
}

#[derive(Clone, Copy)]
struct Cooldown {
    session: [u8; 32],
    until: Instant,
    code: Code,
}

struct HostedClient {
    origin: String,
    http: reqwest::Client,
    cooldown: Mutex<Option<Cooldown>>,
}

impl HostedClient {
    fn new(api: &str) -> anyhow::Result<Self> {
        let origin = parse_api_origin(api)?;
        let http = crate::http_client::scoped(
            reqwest::Client::builder()
                .connect_timeout(Duration::from_secs(8))
                .timeout(Duration::from_secs(110))
                .retry(reqwest::retry::never())
                .redirect(reqwest::redirect::Policy::none()),
            &origin,
        )
        .build()?;
        Ok(Self {
            origin,
            http,
            cooldown: Mutex::new(None),
        })
    }
}

// A take retains its original session through speech and the following text step.
// This value is never serialized, logged or shared with the webview.
pub(crate) type Take = HostedTransport<'static>;

pub(crate) struct HostedTransport<'a> {
    client: &'a HostedClient,
    token: String,
    ended: tokio::sync::watch::Receiver<()>,
    speech_receipts: Vec<String>,
    continuation: Option<String>,
    missing_receipt: bool,
}

impl<'a> HostedTransport<'a> {
    fn new(client: &'a HostedClient, token: String) -> Self {
        Self {
            client,
            ended: account::hosted_session(&client.origin, &token),
            token,
            speech_receipts: Vec::new(),
            continuation: None,
            missing_receipt: false,
        }
    }

    fn receipt(&self) -> Option<String> {
        (!self.speech_receipts.is_empty()).then(|| self.speech_receipts.join(","))
    }
}

impl HostedTransport<'static> {
    pub(crate) async fn signed_in() -> Result<Self, HostedError> {
        if !cfg!(all(feature = "cloud-integration", debug_assertions)) {
            return Err(Code::Unavailable.into());
        }
        let _change = SESSION_CHANGE.try_read().map_err(|_| Code::Unavailable)?;
        // Use the account's existing configured origin. No inference host or
        // credential can be supplied by an imported speech preset.
        static CLIENT: OnceLock<HostedClient> = OnceLock::new();
        if CLIENT.get().is_none() {
            let dir = super::data_dir().map_err(|_| Code::Unauthenticated)?;
            let api = super::ClientSettings::load(&dir.join(super::CLIENT_SETTINGS_FILE))
                .ok()
                .and_then(|settings| settings.api_origin)
                .ok_or(Code::Unauthenticated)?;
            let _ = CLIENT.set(HostedClient::new(&api).map_err(|_| Code::Unavailable)?);
        }
        let client = CLIENT.get().ok_or(Code::Unavailable)?;
        let token = load_account_token(&client.origin).await.map_err(|error| {
            if error.is::<account::SessionExpired>() {
                Code::Unauthenticated
            } else {
                Code::Network
            }
        })?;
        Ok(Self::new(client, token))
    }
}

#[async_trait::async_trait]
impl HostTransport for HostedTransport<'_> {
    async fn send_wav(&mut self, payload: &[u8]) -> anyhow::Result<Vec<u8>> {
        self.post(payload, Duration::from_secs(110))
            .await
            .map_err(Into::into)
    }
}

impl HostedTransport<'_> {
    pub(super) fn ensure_current(&self) -> Result<(), HostedError> {
        self.ended
            .has_changed()
            .map_err(|_| Code::Unauthenticated)?;
        account::check_session(&self.client.origin, &self.token)
            .map_err(|_| Code::Unauthenticated.into())
    }

    pub(crate) async fn transcribe(
        &mut self,
        pcm: &[u8],
        probe: Option<&crate::timing::UploadProbe>,
    ) -> Result<Option<String>, HostedError> {
        super::transcribe_pcm(self, pcm, probe)
            .await
            .map_err(HostedError::from_request)
    }

    pub(super) async fn models(&mut self) -> Result<Capabilities, HostedError> {
        let bytes = self
            .post(br#"{"v":1,"kind":"capabilities"}"#, CAPABILITIES_TIMEOUT)
            .await?;
        let mut models: Capabilities =
            decode_model_bytes(&bytes).map_err(|_| Code::HandlerFailed)?;
        models.search = None;
        Ok(models)
    }

    pub(super) async fn process(
        &mut self,
        req: &crate::llm::PolishRequest,
        sizes: &[(usize, usize)],
    ) -> Result<String, HostedError> {
        use crate::voice_intent::VoiceIntentKind;
        let selection = req.voice_intent.kind == VoiceIntentKind::TranslateSelection;
        let source = match req.voice_intent.kind {
            VoiceIntentKind::TranslateSelection => req.selected_text.as_deref().unwrap_or_default(),
            VoiceIntentKind::DictateInsert | VoiceIntentKind::TranslateInsert => &req.raw_text,
            _ => return Err(Code::KindNotAvailable.into()),
        }
        .trim();
        // Without a complete receipt a text follow-up could be counted again.
        if !selection && self.missing_receipt {
            return Err(Code::HandlerFailed.into());
        }
        if source.is_empty() {
            return Err(Code::InvalidRequest.into());
        }
        if !req.translate_enabled && source.len() > relay_models::TEXT_BYTES {
            return Err(Code::TooLarge.into());
        }
        let mut request = if req.translate_enabled {
            json!({"v":1,"kind":"translate","text":source,"target":req.target_lang.trim()})
        } else {
            json!({"v":1,"kind":"polish","text":source})
        };
        if (!req.dictionary.is_empty() || !req.correction_rules.is_empty())
            && self.models().await?.dictionary
        {
            request["dictionary"] =
                json!(relay_models::dictionary::Dictionary::bounded(req, sizes));
        }
        let payload = serde_json::to_vec(&request).map_err(|_| Code::InvalidRequest)?;
        if payload.len() > relay_models::JSON_BYTES {
            return Err(Code::TooLarge.into());
        }
        let timeout = if req.translate_enabled {
            relay_models::CHAT_TIMEOUT
        } else {
            relay_models::polish_timeout(source.len())
        };
        self.continuation = if selection { None } else { self.receipt() };
        let response = self
            .post(&payload, timeout + Duration::from_secs(3))
            .await?;
        let text = if req.translate_enabled {
            if matches!(
                serde_json::from_slice::<Reply<Value>>(&response),
                Ok(Reply::Failure { .. })
            ) {
                return Err(Code::HandlerFailed.into());
            }
            String::from_utf8(response).map_err(|_| Code::HandlerFailed)?
        } else {
            decode_model_bytes::<TextReply>(&response)
                .map_err(|_| Code::HandlerFailed)?
                .text
        };
        if text.trim().is_empty() || text.len() > relay_models::TEXT_BYTES {
            return Err(Code::HandlerFailed.into());
        }
        Ok(text)
    }

    async fn post(&mut self, payload: &[u8], timeout: Duration) -> Result<Vec<u8>, HostedError> {
        self.ensure_current()?;
        let mut ended = self.ended.clone();
        tokio::select! {
            biased;
            _ = ended.changed() => Err(Code::Unauthenticated.into()),
            result = self.send(payload, timeout) => {
                self.ensure_current()?;
                result
            }
        }
    }

    async fn send(&mut self, payload: &[u8], timeout: Duration) -> Result<Vec<u8>, HostedError> {
        if payload.len() > MAX_PAYLOAD {
            return Err(Code::TooLarge.into());
        }
        let session = account::fingerprint(&self.token);
        if let Some(cooldown) = *self.client.cooldown.lock().await {
            let remaining = cooldown.until.saturating_duration_since(Instant::now());
            if cooldown.session == session && !remaining.is_zero() {
                return Err(HostedError {
                    code: cooldown.code,
                    retry_after_seconds: Some(remaining.as_secs_f64().ceil() as u64),
                    resets_at_ms: None,
                });
            }
        }
        let started = Instant::now();
        let speech = payload.starts_with(b"RIFF");
        let mut request = self
            .client
            .http
            .post(format!("{}/inference/v1/host", self.client.origin))
            .bearer_auth(&self.token)
            .header(
                CONTENT_TYPE,
                if speech {
                    "audio/wav"
                } else {
                    "application/json"
                },
            )
            .timeout(timeout)
            .body(payload.to_vec());
        if let Some(receipt) = self.continuation.take().filter(|_| !speech) {
            request = request.header(DICTATION_HEADER, receipt);
        }
        let response = request.send().await;
        let (status, result) = match response {
            Ok(response) => (
                response.status().as_u16(),
                self.read_response(response, session, speech).await,
            ),
            Err(_) => (0, Err(Code::Network.into())),
        };
        #[cfg(all(feature = "relay-dev-logs", debug_assertions))]
        tracing::info!(
            elapsed_ms = started.elapsed().as_millis(),
            status,
            error_code = ?result.as_ref().err().map(|error| error.code),
            "Koel Cloud request"
        );
        #[cfg(not(all(feature = "relay-dev-logs", debug_assertions)))]
        let _ = (status, started);
        result
    }

    async fn read_response(
        &mut self,
        mut response: reqwest::Response,
        session: [u8; 32],
        speech: bool,
    ) -> Result<Vec<u8>, HostedError> {
        let status = response.status().as_u16();
        if status == 200 {
            let mut bytes = Vec::new();
            while let Some(chunk) = response.chunk().await.map_err(|_| Code::Network)? {
                if bytes.len() + chunk.len() > MAX_PAYLOAD {
                    return Err(Code::HandlerFailed.into());
                }
                bytes.extend_from_slice(&chunk);
            }
            if speech {
                let text = std::str::from_utf8(&bytes).map_err(|_| Code::HandlerFailed)?;
                let length = text.trim().encode_utf16().count();
                if length > 0 {
                    match response
                        .headers()
                        .get(DICTATION_HEADER)
                        .and_then(|value| value.to_str().ok())
                    {
                        Some(receipt)
                            if !receipt.is_empty()
                                && receipt.len() <= 80
                                && !receipt.contains([',', ':']) =>
                        {
                            self.speech_receipts.push(format!("{length}:{receipt}"));
                        }
                        _ => self.missing_receipt = true,
                    }
                }
            }
            return Ok(bytes);
        }
        if status == 401 {
            let _ =
                account::after_response(&self.client.origin, Some(&self.token), &response).await;
        }
        let delay = if matches!(status, 429 | 503) {
            response
                .headers()
                .get(RETRY_AFTER)
                .and_then(|value| value.to_str().ok())
                .and_then(account::retry_after)
        } else {
            None
        };
        // Only these statuses have multiple outcomes. Read a bounded error document.
        #[derive(Deserialize)]
        struct Failure {
            error: Code,
            resets_at: Option<String>,
        }
        let body = if matches!(status, 402 | 503) {
            let mut bytes = Vec::new();
            while let Ok(Some(chunk)) = response.chunk().await {
                if bytes.len() + chunk.len() > 1024 {
                    bytes.clear();
                    break;
                }
                bytes.extend_from_slice(&chunk);
            }
            serde_json::from_slice::<Failure>(&bytes).ok()
        } else {
            None
        };
        let code = Code::from_status(status, body.as_ref().map(|body| body.error));
        if code == Code::QuotaExhausted {
            let resets_at_ms = body
                .and_then(|failure| failure.resets_at)
                .and_then(|value| chrono::DateTime::parse_from_rfc3339(&value).ok())
                .map(|value| value.timestamp_millis());
            return Err(HostedError {
                code,
                resets_at_ms,
                retry_after_seconds: None,
            });
        }
        if let Some(delay) = delay.filter(|delay| !delay.is_zero()) {
            let until = Instant::now() + delay;
            let mut cooldown = self.client.cooldown.lock().await;
            if !cooldown.is_some_and(|current| current.session == session && current.until > until)
            {
                *cooldown = Some(Cooldown {
                    session,
                    until,
                    code,
                });
            }
            return Err(HostedError {
                code,
                retry_after_seconds: Some(delay.as_secs_f64().ceil() as u64),
                resets_at_ms: None,
            });
        }
        Err(code.into())
    }
}
