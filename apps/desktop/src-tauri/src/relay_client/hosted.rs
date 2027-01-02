pub(crate) mod live;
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
use crate::stt::vocabulary::Term;
use serde_json::{json, Value};

// Serialize the brief credential read and selection commit with sign-in and
// sign-out. Never hold this over an inference request.
pub(crate) static SESSION_CHANGE: RwLock<()> = RwLock::const_new(());

const DICTATION_HEADER: &str = "x-koel-dictation";
const CAPABILITIES: &str = r#"{"v":1,"kind":"capabilities"}"#;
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
        write!(f, "Koelony Cloud ({:?})", self.code)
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
    /// For WebSockets, which need HTTP/1.1 and stay open longer than any request.
    live: reqwest::Client,
    cooldown: Mutex<Option<Cooldown>>,
    offer: Mutex<Option<Offer>>,
}

/// What the service last told this session that it can do with a recording.
#[derive(Clone, Copy)]
struct Offer {
    session: [u8; 32],
    checked: Instant,
    /// It takes dictionary words with the audio.
    speech_dictionary: bool,
    /// It takes the audio while it is spoken.
    live: bool,
}

const OFFER_FOR: Duration = Duration::from_secs(5 * 60);

impl HostedClient {
    fn new(api: &str) -> anyhow::Result<Self> {
        let origin = parse_api_origin(api)?;
        let builder = || {
            let builder = reqwest::Client::builder()
                .connect_timeout(Duration::from_secs(8))
                .retry(reqwest::retry::never())
                .redirect(reqwest::redirect::Policy::none());
            crate::http_client::scoped(builder, &origin)
        };
        Ok(Self {
            http: builder().timeout(Duration::from_secs(110)).build()?,
            live: builder().http1_only().build()?,
            origin,
            cooldown: Mutex::new(None),
            offer: Mutex::new(None),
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
    signed_text: Vec<[u8; 32]>,
    live_final: Option<live::Finals>,
    speech_receipts: Vec<String>,
    continuation: Option<String>,
    missing_receipt: bool,
    vocabulary: Vec<Term>,
}

impl<'a> HostedTransport<'a> {
    fn new(client: &'a HostedClient, token: String) -> Self {
        let ended = account::hosted_session(&client.origin, &token);
        Self::in_session(client, token, ended)
    }

    // Secondary requests must never register an old token again after an account switch.
    fn in_session(
        client: &'a HostedClient,
        token: String,
        ended: tokio::sync::watch::Receiver<()>,
    ) -> Self {
        Self {
            client,
            ended,
            token,
            signed_text: Vec::new(),
            live_final: None,
            speech_receipts: Vec::new(),
            continuation: None,
            missing_receipt: false,
            vocabulary: Vec::new(),
        }
    }

    fn matches_speech(&self, text: &str) -> bool {
        let mut rest = text.trim();
        for (digest, receipt) in self.signed_text.iter().zip(&self.speech_receipts) {
            let Some(len) = receipt
                .split_once(':')
                .and_then(|(len, _)| len.parse::<usize>().ok())
            else {
                return false;
            };
            let mut units = 0;
            let mut end = 0;
            for c in rest.chars() {
                units += c.len_utf16();
                end += c.len_utf8();
                if units >= len {
                    break;
                }
            }
            if units != len || account::fingerprint(&rest[..end]) != *digest {
                return false;
            }
            rest = rest[end..].trim_start();
        }
        !self.signed_text.is_empty() && rest.is_empty()
    }

    fn receipt(&self) -> Option<String> {
        (!self.speech_receipts.is_empty()).then(|| self.speech_receipts.join(","))
    }
}

impl HostedTransport<'static> {
    pub(crate) async fn signed_in() -> Result<Self, HostedError> {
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

    /// A meeting is bound to the account that was active before capture started.
    /// Never pick up a replacement account, vocabulary or dictation receipt.
    pub(crate) async fn meeting_session(mut self) -> Result<Self, HostedError> {
        let reply = self
            .post(br#"{"v":1,"kind":"capabilities"}"#, CAPABILITIES_TIMEOUT)
            .await?;
        let caps: Value = decode_model_bytes(&reply).map_err(|_| Code::HandlerFailed)?;
        if caps["meeting"] != true {
            return Err(Code::KindNotAvailable.into());
        }
        Ok(self)
    }

    fn meeting_request(&self) -> Result<Self, HostedError> {
        self.ensure_current()?;
        let mut request = Self::new(self.client, self.token.clone());
        request.ended = self.ended.clone();
        Ok(request)
    }

    pub(crate) async fn meeting_turn(&self, pcm: &[u8]) -> Result<Option<String>, HostedError> {
        let text = self.meeting_request()?.transcribe(pcm, None).await?;
        Ok(text.and_then(|raw| {
            let cleaned = crate::stt::transcript::strip_asr_text_prefix(&raw).trim();
            (!cleaned.is_empty()).then(|| cleaned.to_owned())
        }))
    }

    pub(crate) async fn meeting_notes(
        &self,
        text: &str,
        partial: bool,
    ) -> Result<String, HostedError> {
        let payload = json!({"v":1,"kind":"meeting","text":text,"partial":partial}).to_string();
        let reply = self
            .meeting_request()?
            .post(payload.as_bytes(), relay_models::CHAT_TIMEOUT)
            .await?;
        let result = decode_model_bytes::<TextReply>(&reply)
            .map_err(|_| Code::HandlerFailed)?
            .text;
        if result.trim().is_empty() || result.len() > relay_models::TEXT_BYTES {
            return Err(Code::HandlerFailed.into());
        }
        Ok(result)
    }

    /// Gives the recognizer the words to expect. Support is checked while the user speaks, so
    /// stopping does not wait for it.
    pub(crate) fn set_vocabulary(&mut self, terms: &[Term]) {
        self.vocabulary = crate::stt::vocabulary::bounded(terms);
        if !self.vocabulary.is_empty() {
            let mut check = Self::in_session(self.client, self.token.clone(), self.ended.clone());
            tokio::spawn(async move { check.offer().await });
        }
    }
}

#[async_trait::async_trait]
impl HostTransport for HostedTransport<'_> {
    async fn send_wav(&mut self, payload: &[u8]) -> anyhow::Result<Vec<u8>> {
        let with_words = self.takes_words().await;
        let with_words = with_words
            .then(|| crate::relay_wav::with_dictionary(payload.to_vec(), &self.vocabulary));
        self.post(
            with_words.as_deref().unwrap_or(payload),
            Duration::from_secs(110),
        )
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

    /// A failed check sends the recording without the words instead of failing it.
    async fn takes_words(&mut self) -> bool {
        !self.vocabulary.is_empty()
            && self
                .offer()
                .await
                .is_some_and(|offer| offer.speech_dictionary)
    }

    /// A failed check never ends the session or holds up the recording. That gets its own answer.
    async fn offer(&mut self) -> Option<Offer> {
        let client = self.client;
        let session = account::fingerprint(&self.token);
        // Held during the check, so a recording that ends early waits for its answer.
        let mut last = client.offer.lock().await;
        if let Some(offer) = *last {
            if offer.session == session && offer.checked.elapsed() < OFFER_FOR {
                return Some(offer);
            }
        }
        self.ensure_current().ok()?;
        let request = client
            .http
            .post(format!("{}/inference/v1/host", client.origin))
            .bearer_auth(&self.token)
            .header(CONTENT_TYPE, "application/json")
            .timeout(CAPABILITIES_TIMEOUT)
            .body(CAPABILITIES);
        let mut ended = self.ended.clone();
        let check = async {
            let response = request.send().await.ok()?;
            if response.status() != 200 {
                return None;
            }
            let bytes = self.read_response(response, session, false).await.ok()?;
            decode_model_bytes::<Capabilities>(&bytes).ok()
        };
        let models = tokio::select! {
            biased;
            _ = ended.changed() => None,
            models = check => models,
        }?;
        *last = Some(Offer {
            session,
            checked: Instant::now(),
            speech_dictionary: models.speech_dictionary,
            live: models.takes_live_audio(),
        });
        *last
    }

    pub(super) async fn models(&mut self) -> Result<Capabilities, HostedError> {
        let bytes = self
            .post(CAPABILITIES.as_bytes(), CAPABILITIES_TIMEOUT)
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
        let spoken = crate::llm::spoken_text(&req.raw_text);
        let source = match req.voice_intent.kind {
            VoiceIntentKind::TranslateSelection => req.selected_text.as_deref().unwrap_or_default(),
            // A dictation receipt covers exactly the original transcript. Editing it
            // before submission would turn polish into a separately metered request.
            VoiceIntentKind::DictateInsert | VoiceIntentKind::TranslateInsert
                if self.matches_speech(&req.raw_text) =>
            {
                &req.raw_text
            }
            // A hold has already paid for its finished phrases. Never submit an edited
            // join as new text if it no longer matches the receipts.
            VoiceIntentKind::DictateInsert | VoiceIntentKind::TranslateInsert
                if self.live_final.is_some() =>
            {
                return Err(Code::HandlerFailed.into());
            }
            VoiceIntentKind::DictateInsert | VoiceIntentKind::TranslateInsert => &spoken,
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
        if !req.dictionary.is_empty() || !req.correction_rules.is_empty() {
            let host = self.models().await?;
            if host.dictionary {
                let mut words = relay_models::dictionary::Dictionary::bounded(req, sizes);
                if !host.pronunciations {
                    words = words.without_pronunciations();
                }
                request["dictionary"] = json!(words);
            }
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
        if !req.translate_enabled && spoken.as_ref() != req.raw_text {
            return Ok(crate::llm::spoken_text(&text).into_owned());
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
        if let Some(hold) = self.live_final.as_mut().filter(|_| speech) {
            request = request.header(live::HOLD_HEADER, hold.next_header());
        }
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
        #[cfg(any(feature = "relay-dev-logs", feature = "cloud-staging"))]
        tracing::info!(
            elapsed_ms = started.elapsed().as_millis(),
            status,
            error_code = ?result.as_ref().err().map(|error| error.code),
            "Koel Cloud request"
        );
        #[cfg(not(any(feature = "relay-dev-logs", feature = "cloud-staging")))]
        let _ = (status, started);
        result
    }

    /// Keeps the receipt of a transcript, so the text step that follows isn't counted again.
    fn note_speech(&mut self, text: &str, receipt: Option<&str>) {
        let text = text.trim();
        if text.is_empty() {
            return;
        }
        match receipt {
            Some(receipt)
                if !receipt.is_empty() && receipt.len() <= 80 && !receipt.contains([',', ':']) =>
            {
                let length = text.encode_utf16().count();
                self.signed_text.push(account::fingerprint(text));
                self.speech_receipts.push(format!("{length}:{receipt}"));
            }
            _ => self.missing_receipt = true,
        }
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
                let receipt = response.headers().get(DICTATION_HEADER);
                self.note_speech(text, receipt.and_then(|value| value.to_str().ok()));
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

#[cfg(test)]
mod tests {
    use super::*;
    use crate::relay_client::transcribe_pcm;
    use crate::relay_wav::{MAX_PCM_BYTES, SAMPLE_RATE};
    use crate::stt::whisper_compat::WhisperCompatProvider;
    use serde_json::json;
    use wiremock::{
        matchers::{body_bytes, body_json, header, headers, method, path},
        Mock, MockBuilder, MockServer, ResponseTemplate,
    };

    pub(super) fn text_request(text: &str) -> crate::llm::PolishRequest {
        let dir = tempfile::tempdir().unwrap();
        crate::pipeline::relay_polish_request(
            &crate::storage::AppConfig::new_install_default(),
            &crate::llm::language_library::store::LibraryStore::new(dir.path().to_owned()),
            text,
            Default::default(),
        )
    }

    fn host_request(content_type: &str, token: &str) -> MockBuilder {
        Mock::given(method("POST"))
            .and(path("/inference/v1/host"))
            .and(header("Authorization", format!("Bearer {token}")))
            .and(header("Content-Type", content_type))
    }

    #[tokio::test]
    async fn shared_host_builders_send_wav_and_versioned_json_and_decode_results() {
        let server = MockServer::start().await;
        let client = HostedClient::new(&server.uri()).unwrap();
        let mut transport = HostedTransport::new(&client, "fixture-session".into());

        let (first, last) = (vec![0x12; MAX_PCM_BYTES], vec![0x34; 4]);
        for (pcm, reply, marker) in [(&first, "hello", "first"), (&last, "world", "second")] {
            host_request("audio/wav", "fixture-session")
                .and(body_bytes(WhisperCompatProvider::build_wav(
                    pcm,
                    SAMPLE_RATE,
                )))
                .respond_with(
                    ResponseTemplate::new(200)
                        .set_body_string(reply)
                        .insert_header(DICTATION_HEADER, marker),
                )
                .expect(1)
                .mount(&server)
                .await;
        }
        for (body, response) in [
            (
                json!({ "v": 1, "kind": "polish", "text": "hello world" }),
                r#"{"text":"Hello world."}"#,
            ),
            (
                json!({ "v": 1, "kind": "translate", "text": "hello world", "target": "ja" }),
                "こんにちは",
            ),
            (
                json!({ "v": 1, "kind": "capabilities" }),
                r#"{"speech":"Speech","polish":"Polish","search":"Search"}"#,
            ),
        ] {
            let request = host_request("application/json", "fixture-session");
            let request = if body["kind"] == "capabilities" {
                request
            } else {
                request.and(headers(DICTATION_HEADER, vec!["5:first", "5:second"]))
            };
            request
                .and(body_json(body))
                .respond_with(ResponseTemplate::new(200).set_body_string(response))
                .expect(1)
                .mount(&server)
                .await;
        }

        assert_eq!(
            transcribe_pcm(&mut transport, &[first, last].concat(), None)
                .await
                .unwrap(),
            Some("hello world".into())
        );
        assert_eq!(transport.receipt().as_deref(), Some("5:first,5:second"));
        let mut req = text_request("hello wurld, W-O-R-L-D");
        assert_eq!(transport.process(&req, &[]).await.unwrap(), "Hello world.");
        req.translate_enabled = true;
        req.target_lang = "ja".into();
        assert_eq!(transport.process(&req, &[]).await.unwrap(), "こんにちは");
        let models = transport.models().await.unwrap();
        assert_eq!(models.speech.as_deref(), Some("Speech"));
        assert_eq!(models.polish.as_deref(), Some("Polish"));
        assert!(models.search.is_none());
    }

    #[tokio::test]
    async fn sends_words_with_the_audio_only_after_the_service_says_it_takes_them() {
        // An answer is remembered. A failed check is asked again with the next piece.
        for (status, reply, supported, checks) in [
            (200, json!({}), false, 1),
            (200, json!({"speech_dictionary":true}), true, 1),
            (422, json!({"error":"handler_failed"}), false, 2),
        ] {
            let server = MockServer::start().await;
            let client = HostedClient::new(&server.uri()).unwrap();
            let mut transport = HostedTransport::new(&client, "fixture-words".into());
            transport.vocabulary = vec![
                Term {
                    word: "Claude".into(),
                    pronunciation: Some("claw-ed".into()),
                },
                "Sennett".into(),
            ];
            host_request("application/json", "fixture-words")
                .respond_with(ResponseTemplate::new(status).set_body_json(reply))
                .expect(checks)
                .mount(&server)
                .await;
            host_request("audio/wav", "fixture-words")
                .respond_with(ResponseTemplate::new(200).set_body_string("Claude"))
                .expect(2)
                .mount(&server)
                .await;
            let wav = WhisperCompatProvider::build_wav(&[0x12; 6], SAMPLE_RATE);
            for _ in 0..2 {
                assert_eq!(transport.send_wav(&wav).await.unwrap(), b"Claude");
                let requests = server.received_requests().await.unwrap();
                let body = &requests.last().unwrap().body;
                if supported {
                    let json = br#"{"words":[{"pronunciation":"claw-ed","word":"Claude"},{"word":"Sennett"}]}"#;
                    assert_eq!(body[4..8], (body.len() as u32 - 8).to_le_bytes());
                    assert_eq!(body[8..wav.len()], wav[8..]);
                    assert_eq!(&body[wav.len()..wav.len() + 4], b"kdic");
                    assert_eq!(
                        body[wav.len() + 4..][..4],
                        (json.len() as u32).to_le_bytes()
                    );
                    assert_eq!(&body[wav.len() + 8..][..json.len()], json);
                    assert_eq!(body.len() % 2, 0);
                } else {
                    assert_eq!(body, &wav);
                }
            }
        }
    }

    #[tokio::test]
    async fn sends_only_the_negotiated_bounded_dictionary_and_no_receipt_for_selection() {
        for advertised in [None, Some(false), Some(true)] {
            let server = MockServer::start().await;
            let client = HostedClient::new(&server.uri()).unwrap();
            let mut transport = HostedTransport::new(&client, "fixture-dictionary".into());
            let mut capabilities = json!({"polish":"Polish"});
            if let Some(value) = advertised {
                capabilities["dictionary"] = json!(value);
            }
            host_request("application/json", "fixture-dictionary")
                .and(body_json(json!({"v":1,"kind":"capabilities"})))
                .respond_with(ResponseTemplate::new(200).set_body_json(capabilities))
                .expect(2)
                .mount(&server)
                .await;
            let mut req = text_request("hello");
            req.dictionary = (0..300)
                .map(|i| format!("{}-{i}", "詞".repeat(70)).as_str().into())
                .collect();
            req.correction_rules.push(crate::llm::CorrectionRule {
                id: 1,
                enabled: true,
                pattern: "a".into(),
                replacement: "b".into(),
            });
            transport.speech_receipts.push("5:first".into());
            for translate in [false, true] {
                req.translate_enabled = translate;
                let (kind, reply) = if translate {
                    req.voice_intent.kind =
                        crate::voice_intent::VoiceIntentKind::TranslateSelection;
                    req.selected_text = Some("selection".into());
                    req.target_lang = "ja".into();
                    ("translate", "result")
                } else {
                    ("polish", r#"{"text":"result"}"#)
                };
                host_request("application/json", "fixture-dictionary")
                    .and(wiremock::matchers::body_partial_json(json!({"kind":kind})))
                    .respond_with(ResponseTemplate::new(200).set_body_string(reply))
                    .expect(1)
                    .mount(&server)
                    .await;
                assert_eq!(
                    transport.process(&req, &[(1, 1), (299, 0)]).await.unwrap(),
                    "result"
                );
                let requests = server.received_requests().await.unwrap();
                let request = requests.last().unwrap();
                let body: Value = serde_json::from_slice(&request.body).unwrap();
                assert_eq!(body["text"], if translate { "selection" } else { "hello" });
                assert_eq!(request.headers.contains_key(DICTATION_HEADER), !translate);
                assert!(!requests[requests.len() - 2]
                    .headers
                    .contains_key(DICTATION_HEADER));
                if advertised == Some(true) {
                    let dict = &body["dictionary"];
                    assert_eq!(dict["words"][0], req.dictionary[0].word);
                    assert!(dict["words"].as_array().unwrap().len() <= 200);
                    assert_eq!(dict["corrections"], json!([{"from":"a","to":"b"}]));
                    assert!(serde_json::to_vec(dict).unwrap().len() <= 8192);
                } else {
                    assert!(body.get("dictionary").is_none());
                }
            }
        }
    }

    #[tokio::test]
    async fn meeting_requires_capability_and_never_follows_a_switched_account() {
        for enabled in [false, true] {
            let server = MockServer::start().await;
            let client = Box::leak(Box::new(HostedClient::new(&server.uri()).unwrap()));
            let take = HostedTransport::new(client, "meeting-test".into());
            host_request("application/json", "meeting-test")
                .and(body_json(json!({"v":1,"kind":"capabilities"})))
                .respond_with(ResponseTemplate::new(200).set_body_json(if enabled {
                    json!({"meeting":true})
                } else {
                    json!({})
                }))
                .expect(1)
                .mount(&server)
                .await;
            let result = take.meeting_session().await;
            if !enabled {
                assert!(result.is_err());
                continue;
            }
            let session = result.unwrap();
            host_request("audio/wav", "meeting-test")
                .respond_with(
                    ResponseTemplate::new(200).set_body_string("Cantonese<asr_text>今日開會。"),
                )
                .expect(1)
                .mount(&server)
                .await;
            assert_eq!(
                session.meeting_turn(&[0; 320]).await.unwrap().as_deref(),
                Some("今日開會。")
            );
            host_request("application/json","meeting-test")
                .and(body_json(json!({"v":1,"kind":"meeting","partial":false,"text":"[00:01] Speaker 1: Thursday."})))
                .respond_with(ResponseTemplate::new(200).set_body_json(json!({"text":"Thursday."})))
                .expect(1).mount(&server).await;
            assert_eq!(
                session
                    .meeting_notes("[00:01] Speaker 1: Thursday.", false)
                    .await
                    .unwrap(),
                "Thursday."
            );
            let _other = HostedTransport::new(client, "other-account".into());
            assert!(session.meeting_notes("unused", true).await.is_err());
            assert!(session.meeting_turn(&[0; 320]).await.is_err());
            assert_eq!(server.received_requests().await.unwrap().len(), 3);
        }
    }

    #[tokio::test]
    async fn cancelling_or_ending_the_session_drops_the_inflight_upload_without_sending_the_next_piece(
    ) {
        for action in ["cancel", "signout", "switch", "revoked"] {
            let server = MockServer::start().await;
            let client = HostedClient::new(&server.uri()).unwrap();
            let token = format!("fixture-{action}");
            let mut transport = HostedTransport::new(&client, token.clone());
            let seen = std::sync::Arc::new(tokio::sync::Notify::new());
            let signal = seen.clone();
            host_request("audio/wav", &token)
                .respond_with(move |_: &wiremock::Request| {
                    signal.notify_one();
                    ResponseTemplate::new(200).set_delay(Duration::from_secs(10))
                })
                .expect(1)
                .mount(&server)
                .await;
            let pcm = vec![1; MAX_PCM_BYTES + 4];
            let mut request = Box::pin(transport.transcribe(&pcm, None));
            tokio::select! {
                _ = seen.notified() => {}
                _ = &mut request => panic!("expected a pending upload"),
            }
            match action {
                "cancel" => {
                    drop(request);
                    continue;
                }
                "signout" => account::end_hosted_session(&client.origin),
                "switch" => {
                    let _new = HostedTransport::new(&client, "other-session".into());
                }
                _ => {
                    host_request("application/json", &token)
                        .respond_with(ResponseTemplate::new(401))
                        .expect(1)
                        .mount(&server)
                        .await;
                    let mut check = HostedTransport::new(&client, token.clone());
                    assert_eq!(
                        check.models().await.unwrap_err().code,
                        Code::Unauthenticated
                    );
                }
            }
            let err = tokio::time::timeout(Duration::from_secs(1), request)
                .await
                .unwrap()
                .unwrap_err();
            assert_eq!(err.code, Code::Unauthenticated);
            assert_eq!(
                transport.models().await.unwrap_err().code,
                Code::Unauthenticated
            );
        }
    }

    #[tokio::test]
    async fn counts_receipt_lengths_as_utf16_and_never_resubmits_an_unreceipted_transcript() {
        for receipt in [true, false] {
            let server = MockServer::start().await;
            let client = HostedClient::new(&server.uri()).unwrap();
            let mut transport = HostedTransport::new(&client, "fixture-length".into());
            let reply = ResponseTemplate::new(200).set_body_string(" 𠵱家 ");
            host_request("audio/wav", "fixture-length")
                .respond_with(if receipt {
                    reply.insert_header(DICTATION_HEADER, "part")
                } else {
                    reply
                })
                .expect(1)
                .mount(&server)
                .await;
            let text = transport.transcribe(&[0; 32], None).await.unwrap().unwrap();
            if receipt {
                assert_eq!(transport.receipt().as_deref(), Some("3:part"));
            } else {
                assert_eq!(
                    transport
                        .process(&text_request(&text), &[])
                        .await
                        .unwrap_err()
                        .code,
                    Code::HandlerFailed
                );
                assert_eq!(server.received_requests().await.unwrap().len(), 1);
            }
        }
    }

    #[tokio::test]
    async fn maps_endpoint_errors_without_retrying_or_exposing_unsigned_text() {
        for (status, error, code) in [
            (400, "invalid_request", Code::InvalidRequest),
            (401, "unauthenticated", Code::Unauthenticated),
            (402, "plan_required", Code::PlanRequired),
            (402, "quota_exhausted", Code::QuotaExhausted),
            (403, "kind_not_available", Code::KindNotAvailable),
            (413, "too_large", Code::TooLarge),
            (422, "handler_failed", Code::HandlerFailed),
            (429, "rate_limited", Code::RateLimited),
            (503, "busy", Code::Busy),
            (503, "unavailable", Code::Unavailable),
            (502, "untrusted fixture", Code::Unavailable),
        ] {
            let server = MockServer::start().await;
            let client = HostedClient::new(&server.uri()).unwrap();
            // The OS may reuse the stub server port. Expiry is scoped to origin and token.
            let token = format!("fixture-{status}-{error}");
            let mut transport = HostedTransport::new(&client, token.clone());
            host_request("application/json", &token)
                .respond_with(
                    ResponseTemplate::new(status)
                        .set_body_json(json!({"error": error, "resets_at": "2026-12-20T16:00:00Z"}))
                        .insert_header("Retry-After", "15"),
                )
                .expect(1)
                .mount(&server)
                .await;
            let error = transport.models().await.unwrap_err();
            assert_eq!(error.code, code, "HTTP {status}");
            assert_eq!(
                error.retry_after_seconds,
                matches!(status, 429 | 503).then_some(15)
            );
            assert_eq!(
                error.resets_at_ms,
                (code == Code::QuotaExhausted).then_some(1797782400000)
            );
            assert!(!crate::error::AppError::HostedInference(error).is_retryable());
        }
    }

    #[tokio::test]
    async fn cooldown_blocks_new_requests_until_retry_after_without_sleeping_or_replaying() {
        let server = MockServer::start().await;
        let client = HostedClient::new(&server.uri()).unwrap();
        let mut transport = HostedTransport::new(&client, "fixture-session".into());
        let busy = host_request("application/json", "fixture-session")
            .respond_with(
                ResponseTemplate::new(503)
                    .set_body_json(json!({"error": "busy"}))
                    .insert_header("Retry-After", "15"),
            )
            .expect(1)
            .mount_as_scoped(&server)
            .await;

        assert_eq!(transport.models().await.unwrap_err().code, Code::Busy);
        let blocked = transport.models().await.unwrap_err();
        assert_eq!(blocked.code, Code::Busy);
        assert!(blocked.retry_after_seconds.is_some());
        drop(busy);

        tokio::time::pause();
        tokio::time::advance(Duration::from_secs(15)).await;
        tokio::time::resume();
        host_request("application/json", "fixture-session")
            .respond_with(ResponseTemplate::new(200).set_body_string(r#"{"speech":"Speech"}"#))
            .expect(1)
            .mount(&server)
            .await;
        assert!(transport.models().await.is_ok());
    }

    #[tokio::test]
    async fn oversize_payload_and_redirect_never_send_audio_to_another_origin() {
        let server = MockServer::start().await;
        let other = MockServer::start().await;
        let client = HostedClient::new(&server.uri()).unwrap();
        let mut transport = HostedTransport::new(&client, "fixture-session".into());
        host_request("audio/wav", "fixture-session")
            .respond_with(
                ResponseTemplate::new(307)
                    .insert_header("Location", format!("{}/capture", other.uri())),
            )
            .expect(1)
            .mount(&server)
            .await;

        assert_eq!(
            transport
                .post(&vec![0; MAX_PAYLOAD + 1], Duration::from_secs(2))
                .await
                .unwrap_err()
                .code,
            Code::TooLarge
        );
        assert_eq!(
            transport
                .post(b"RIFF", Duration::from_secs(2))
                .await
                .unwrap_err()
                .code,
            Code::Unavailable
        );
        assert!(other.received_requests().await.unwrap().is_empty());
    }
}
