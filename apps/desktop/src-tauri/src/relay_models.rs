//! Version-one model requests shared by the host and desktop client.
pub(crate) mod dictionary;
use std::{
    collections::VecDeque,
    sync::Mutex,
    time::{Duration, Instant},
};

use koel_connect::EndpointId;
use serde::{Deserialize, Serialize};
use serde_json::{json, Map, Value};
use tokio::sync::Semaphore;

use crate::{
    credentials::{resolve_llm_preset_secret, CredentialSecretReader, SystemCredentialVault},
    llm,
    relay_health::{Check, Health, ModelHealth},
    storage::AppConfig,
    web_search::{self, SearchFocus, SearchProviderKind, SearchResult},
};

pub(crate) const TEXT_BYTES: usize = 16 * 1024;
pub(crate) const CHAT_BYTES: usize = 64 * 1024;
pub(crate) const QUERY_BYTES: usize = 2048;
// A JSON string may occupy six bytes for each input byte (e.g. an escaped control character).
pub(crate) const JSON_BYTES: usize = CHAT_BYTES * 6 + 4096;
const MAX_MESSAGES: usize = 12;
const MAX_PROVIDER_BYTES: usize = 256 * 1024;
pub(crate) const SEARCH_TIMEOUT: Duration = Duration::from_secs(8);
pub(crate) const CHAT_TIMEOUT: Duration = Duration::from_secs(120);

pub(crate) fn polish_timeout(bytes: usize) -> Duration {
    Duration::from_secs((15 + 8 * bytes.div_ceil(1024) as u64).min(120))
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
pub(crate) struct Capabilities {
    pub speech: Option<String>,
    pub polish: Option<String>,
    pub search: Option<String>,
    #[serde(default)]
    pub health: ModelHealth,
    #[serde(default)]
    pub dictionary: bool,
    /// The dictionary of a text request may carry pronunciations.
    #[serde(default)]
    pub pronunciations: bool,
    /// The host takes words and pronunciations with the audio ([`crate::relay_wav::with_dictionary`]).
    #[serde(default)]
    pub speech_dictionary: bool,
    /// How Koelony Cloud takes audio while it is spoken. Paired hosts don't.
    #[serde(default, skip_serializing)]
    pub live: Value,
}

pub(crate) fn display_name(name: &str, fallback: &str) -> String {
    let name = name.trim();
    if name.is_empty() || name.contains(['/', '\\', '@', ':']) || name.chars().any(char::is_control)
    {
        fallback.to_owned()
    } else {
        name.chars().take(80).collect()
    }
}

impl Capabilities {
    pub fn takes_live_audio(&self) -> bool {
        let modes = self.live.as_array();
        modes.is_some_and(|modes| modes.iter().any(|mode| mode == "socket"))
    }

    pub fn from_config(config: &AppConfig) -> Self {
        Self {
            speech: crate::relay_host::relay_speech_preset_ready(config.active_speech_preset())
                .then(|| display_name(&config.active_speech_preset().name, "Speech")),
            polish: config
                .ai_ready()
                .then(|| display_name(&config.active_ai_preset().name, "AI")),
            search: config.web_search.is_configured().then(|| {
                match config.web_search.provider {
                    SearchProviderKind::Builtin => "Built-in Search",
                    _ => "SearXNG",
                }
                .to_owned()
            }),
            health: ModelHealth::default(),
            dictionary: true,
            pronunciations: true,
            speech_dictionary: crate::relay_host::takes_speech_dictionary(
                config.active_speech_preset(),
            ),
            live: Value::Null,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum Failure {
    InvalidRequest,
    NotConfigured,
    Busy,
    Timeout,
    Failed,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
enum Role {
    System,
    User,
    Assistant,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Message {
    role: Role,
    content: String,
}

pub(crate) fn valid_messages(messages: &[Message]) -> bool {
    !messages.is_empty()
        && messages.len() <= MAX_MESSAGES
        && messages
            .iter()
            .any(|message| matches!(message.role, Role::User))
        && messages
            .iter()
            .map(|message| message.content.len())
            .sum::<usize>()
            <= CHAT_BYTES
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct TextReply {
    pub text: String,
}

#[derive(Clone, Copy, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub(crate) enum Focus {
    General,
    News,
    Upcoming,
}

impl From<SearchFocus> for Focus {
    fn from(focus: SearchFocus) -> Self {
        match focus {
            SearchFocus::General => Self::General,
            SearchFocus::News => Self::News,
            SearchFocus::Upcoming(_) => Self::Upcoming,
        }
    }
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct SearchReply {
    pub results: Vec<SearchResult>,
}

#[derive(Deserialize)]
#[serde(untagged)]
pub(crate) enum Reply<T> {
    Failure { error: Failure },
    Success(T),
}

pub(crate) fn reply(
    result: Result<impl Serialize, Failure>,
) -> Result<Vec<u8>, koel_connect::HandlerError> {
    match result {
        Ok(value) => serde_json::to_vec(&value),
        Err(error) => serde_json::to_vec(&json!({ "error": error })),
    }
    .map_err(|_| koel_connect::HandlerError)
}

const PER_DEVICE_PER_MINUTE: usize = 30;
const PER_HOST_PER_HOUR: usize = 600;
const MODEL_CONCURRENCY: usize = 2;
const MODEL_QUEUE: usize = 4;

/// One budget across LAN, Tailscale and relayed listeners. Speech has separate inference slots.
pub(crate) struct ModelBudget {
    starts: Mutex<VecDeque<(EndpointId, Instant)>>,
    ai: Semaphore,
    search: Semaphore,
    // Bound outstanding model work below the relay's eight sessions even when both
    // lanes are busy, leaving room in the transport for independent Speech sessions.
    outstanding: Semaphore,
}

fn record_start(
    starts: &mut VecDeque<(EndpointId, Instant)>,
    peer: EndpointId,
    now: Instant,
) -> Result<(), Failure> {
    const HOUR: Duration = Duration::from_secs(3600);
    const MINUTE: Duration = Duration::from_secs(60);
    // Compare elapsed times so a newly booted host never subtracts before clock zero.
    while starts
        .front()
        .is_some_and(|(_, time)| now.saturating_duration_since(*time) >= HOUR)
    {
        starts.pop_front();
    }
    if starts.len() >= PER_HOST_PER_HOUR
        || starts
            .iter()
            .rev()
            .take_while(|(_, time)| now.saturating_duration_since(*time) < MINUTE)
            .filter(|(id, _)| *id == peer)
            .count()
            >= PER_DEVICE_PER_MINUTE
    {
        return Err(Failure::Busy);
    }
    starts.push_back((peer, now));
    Ok(())
}

impl ModelBudget {
    pub fn new() -> Self {
        Self {
            starts: Mutex::default(),
            ai: Semaphore::new(MODEL_CONCURRENCY),
            search: Semaphore::new(MODEL_CONCURRENCY),
            outstanding: Semaphore::new(MODEL_CONCURRENCY + MODEL_QUEUE),
        }
    }

    fn charge(&self, peer: EndpointId) -> Result<(), Failure> {
        let mut starts = self.starts.lock().map_err(|_| Failure::Failed)?;
        record_start(&mut starts, peer, Instant::now())
    }

    pub(crate) async fn run<T>(
        &self,
        peer: EndpointId,
        search: bool,
        timeout: Duration,
        authorize: impl std::future::Future<Output = Result<(), Failure>>,
        job: impl std::future::Future<Output = Result<T, Failure>>,
    ) -> Result<T, Failure> {
        let lane = if search { &self.search } else { &self.ai };
        let deadline = tokio::time::Instant::now() + timeout;
        let _reserved = self.outstanding.try_acquire().map_err(|_| Failure::Busy)?;
        let _active = tokio::time::timeout_at(deadline, lane.acquire())
            .await
            .map_err(|_| Failure::Busy)?
            .map_err(|_| Failure::Failed)?;
        tokio::time::timeout_at(deadline, authorize)
            .await
            .map_err(|_| Failure::Busy)??;
        self.charge(peer)?;
        // Both permits are owned by this request future. Dropping a queued or running
        // request on session close releases its permits and drops any provider request.
        tokio::time::timeout_at(deadline, job)
            .await
            .map_err(|_| Failure::Timeout)?
    }
}

pub(crate) async fn completion(
    config: &AppConfig,
    client: &crate::http_client::Clients,
    messages: Vec<Value>,
    max_tokens: u32,
    health: &Check,
) -> Result<String, Failure> {
    if !config.ai_ready() {
        return Err(Failure::NotConfigured);
    }
    let preset = config.active_ai_preset();
    let preset_id = preset.id.clone();
    let api_key = crate::credentials::relay_credential(move || {
        resolve_llm_preset_secret(&preset_id, &SystemCredentialVault)
    })
    .await
    .map_err(|_| Failure::Failed)?;
    let settings = llm::builtin::llm_config(preset, api_key)
        .await
        .map_err(|_| Failure::Failed)?;
    let url = llm::protocol::chat_endpoint(&settings.base_url).map_err(|_| Failure::Failed)?;
    // Keep provider compatibility settings. The client controls messages only, never
    // model, endpoint, key, tools, token allowance or how many completions are billed.
    const PROVIDER_OPTIONS: &[&str] = &[
        "reasoning_effort",
        "enable_thinking",
        "chat_template_kwargs",
        "top_p",
        "top_k",
        "repetition_penalty",
        "frequency_penalty",
        "presence_penalty",
    ];
    let options: Map<String, Value> = settings
        .extra_request_fields
        .into_iter()
        .filter(|(key, _)| PROVIDER_OPTIONS.contains(&key.as_str()))
        .collect();
    let body = llm::protocol::build_chat_body(
        &settings.model,
        messages,
        max_tokens,
        settings.temperature,
        false,
        &options,
    );
    let request =
        llm::protocol::apply_auth_headers(client.for_url(&url).post(url), &settings.api_key);
    let mut response = request.json(&body).send().await.map_err(|error| {
        if error.is_connect() {
            health.observe(Health::Down);
        }
        Failure::Failed
    })?;
    if !response.status().is_success() {
        return Err(Failure::Failed);
    }
    let mut bytes = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(|_| Failure::Failed)? {
        if bytes.len() + chunk.len() > MAX_PROVIDER_BYTES {
            return Err(Failure::Failed);
        }
        bytes.extend_from_slice(&chunk);
    }
    let body: Value = serde_json::from_slice(&bytes).map_err(|_| Failure::Failed)?;
    if body
        .pointer("/choices/0/finish_reason")
        .and_then(Value::as_str)
        == Some("length")
    {
        return Err(Failure::Failed);
    }
    let answer = llm::protocol::response_text(&body);
    if answer.trim().is_empty() || answer.len() > TEXT_BYTES {
        return Err(Failure::Failed);
    }
    Ok(answer)
}

pub(crate) async fn search(
    config: &AppConfig,
    client: &crate::http_client::Clients,
    query: &str,
    focus: Option<Focus>,
    language: Option<&str>,
) -> Result<SearchReply, Failure> {
    if !config.web_search.is_configured() {
        return Err(Failure::NotConfigured);
    }
    let provider = config.web_search.provider;
    let api_key = crate::credentials::relay_credential(move || {
        Ok(SystemCredentialVault
            .get_secret(web_search::CREDENTIAL_NAMESPACE, provider.id())?
            .unwrap_or_default())
    })
    .await
    .map_err(|_| Failure::Failed)?;
    let result = web_search::relay_search(
        client,
        &config.web_search,
        &api_key,
        query,
        match focus.unwrap_or(Focus::General) {
            Focus::General => SearchFocus::General,
            Focus::News => SearchFocus::News,
            Focus::Upcoming => SearchFocus::Upcoming(chrono::Local::now().date_naive()),
        },
        language,
    )
    .await
    .map_err(|_| Failure::Failed)?;
    Ok(SearchReply {
        results: result
            .results
            .into_iter()
            .filter(|row| row.url.len() <= 2048)
            .collect(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn polish_timeout_vectors() {
        for (bytes, host, client) in [
            (1, 23, 26),
            (1024, 23, 26),
            (1025, 31, 34),
            (12288, 111, 114),
            (13312, 119, 122),
            (13313, 120, 123),
            (16384, 120, 123),
            ("字".repeat(341).len(), 23, 26),
            ("字".repeat(342).len(), 31, 34),
        ] {
            let seconds = polish_timeout(bytes).as_secs();
            assert_eq!((seconds, seconds + 3), (host, client), "{bytes} bytes");
        }
    }

    #[test]
    fn capabilities_have_only_supported_display_names() {
        let mut cfg = AppConfig::new_install_default();
        let empty = Capabilities::from_config(&cfg);
        assert_eq!(
            serde_json::to_value(empty).unwrap(),
            json!({
                "speech": null, "polish": null, "search": null,
                "health": {"speech": "unknown", "polish": "unknown"}, "dictionary": true,
                "pronunciations": true, "speech_dictionary": false,
            })
        );
        let mut speech = crate::storage::SpeechPreset::server(
            "qa",
            "Speech fixture",
            "http://127.0.0.1:1/v1",
            "qa-model",
        );
        speech.verified_at = Some(1);
        cfg.active_speech_preset_id = speech.id.clone();
        cfg.speech_presets.push(speech);
        cfg.web_search.provider = SearchProviderKind::Searxng;
        assert_eq!(Capabilities::from_config(&cfg).search, None);
        cfg.web_search.base_url = "http://127.0.0.1:1".into();
        assert_eq!(
            serde_json::to_value(Capabilities::from_config(&cfg)).unwrap(),
            json!({
                "speech": "Speech fixture", "polish": null, "search": "SearXNG",
                "health": {"speech": "unknown", "polish": "unknown"}, "dictionary": true,
                "pronunciations": true, "speech_dictionary": false,
            })
        );
        let ai = cfg
            .ai_presets
            .iter_mut()
            .find(|preset| preset.id == cfg.active_ai_preset_id)
            .unwrap();
        ai.name = "http://example.invalid/v1".into();
        ai.verified_at = Some(1);
        let models = Capabilities::from_config(&cfg);
        assert_eq!(models.polish.as_deref(), Some("AI"));
        assert!(!serde_json::to_string(&models)
            .unwrap()
            .contains("example.invalid"));
    }

    #[test]
    fn rate_windows_work_from_the_first_instant_and_expire_at_the_boundary() {
        let first = Instant::now();
        let peer = koel_connect::SecretKey::generate().public();
        let other = koel_connect::SecretKey::generate().public();
        let mut starts = VecDeque::new();
        for _ in 0..PER_DEVICE_PER_MINUTE {
            assert_eq!(record_start(&mut starts, peer, first), Ok(()));
        }
        assert_eq!(
            record_start(&mut starts, peer, first + Duration::from_secs(59)),
            Err(Failure::Busy)
        );
        assert_eq!(
            record_start(&mut starts, peer, first + Duration::from_secs(60)),
            Ok(())
        );
        assert_eq!(
            record_start(&mut starts, other, first + Duration::from_secs(60)),
            Ok(())
        );

        // Expiring the one-minute quota does not reset the hour-long host cap.
        starts = (0..PER_HOST_PER_HOUR).map(|_| (peer, first)).collect();
        assert_eq!(
            record_start(&mut starts, other, first + Duration::from_secs(3599)),
            Err(Failure::Busy)
        );
        assert_eq!(
            record_start(&mut starts, other, first + Duration::from_secs(3600)),
            Ok(())
        );
        assert_eq!(starts.len(), 1);
    }

    #[tokio::test]
    async fn two_ai_jobs_can_run_four_can_wait_and_cancellation_frees_both_permits() {
        use std::future::{pending, ready};
        let budget = ModelBudget::new();
        let peer = koel_connect::SecretKey::generate().public();
        let mut jobs = (0..6)
            .map(|_| {
                Box::pin(budget.run(
                    peer,
                    false,
                    Duration::from_secs(10),
                    ready(Ok(())),
                    pending::<Result<(), Failure>>(),
                ))
            })
            .collect::<Vec<_>>();
        for job in &mut jobs {
            assert!(futures_util::poll!(job.as_mut()).is_pending());
        }
        assert_eq!(budget.ai.available_permits(), 0);
        assert_eq!(budget.outstanding.available_permits(), 0);
        assert_eq!(budget.starts.lock().unwrap().len(), 2);
        assert_eq!(
            budget
                .run(
                    peer,
                    false,
                    Duration::from_secs(1),
                    ready(Ok(())),
                    ready(Ok(()))
                )
                .await,
            Err(Failure::Busy)
        );
        // Drop a queued request to make room for Search, which has its own running slots.
        drop(jobs.pop().unwrap());
        assert_eq!(budget.outstanding.available_permits(), 1);
        assert_eq!(
            budget
                .run(
                    peer,
                    true,
                    Duration::from_secs(1),
                    ready(Ok(())),
                    ready(Ok(()))
                )
                .await,
            Ok(())
        );

        // Cancelling a running request admits the oldest queued one.
        drop(jobs.remove(0));
        assert_eq!(budget.outstanding.available_permits(), 2);
        assert!(futures_util::poll!(jobs[1].as_mut()).is_pending());
        assert_eq!(budget.starts.lock().unwrap().len(), 4);
        drop(jobs);
        assert_eq!(budget.ai.available_permits(), 2);
        assert_eq!(budget.outstanding.available_permits(), 6);
    }

    #[tokio::test]
    async fn a_waiting_job_checks_authorization_before_spending_or_inference() {
        use std::{cell::Cell, future::ready};
        let budget = ModelBudget::new();
        let peer = koel_connect::SecretKey::generate().public();
        let allowed = Cell::new(true);
        let running = budget.ai.acquire_many(2).await.unwrap();
        let queued = budget.run(
            peer,
            false,
            Duration::from_secs(10),
            async { allowed.get().then_some(()).ok_or(Failure::Failed) },
            async {
                panic!("A revoked device must not run inference");
                #[allow(unreachable_code)]
                Ok(())
            },
        );
        tokio::pin!(queued);
        assert!(futures_util::poll!(queued.as_mut()).is_pending());
        allowed.set(false);
        drop(running);
        assert_eq!(queued.await, Err(Failure::Failed));
        assert!(budget.starts.lock().unwrap().is_empty());
        assert_eq!(
            budget
                .run(
                    peer,
                    false,
                    Duration::from_secs(1),
                    ready(Ok(())),
                    ready(Ok(()))
                )
                .await,
            Ok(())
        );
    }

    #[tokio::test]
    async fn queue_and_provider_share_one_deadline() {
        use std::future::{pending, ready};
        let budget = ModelBudget::new();
        let peer = koel_connect::SecretKey::generate().public();
        let running = budget.ai.acquire_many(2).await.unwrap();
        let limit = Duration::from_millis(5);
        assert_eq!(
            budget
                .run(peer, false, limit, ready(Ok(())), ready(Ok(())))
                .await,
            Err(Failure::Busy)
        );
        assert!(budget.starts.lock().unwrap().is_empty());
        drop(running);
        assert_eq!(
            budget
                .run(
                    peer,
                    false,
                    limit,
                    ready(Ok(())),
                    pending::<Result<(), Failure>>()
                )
                .await,
            Err(Failure::Timeout)
        );
        assert_eq!(budget.ai.available_permits(), 2);
    }
}
