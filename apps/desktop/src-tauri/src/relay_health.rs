//! On-demand reachability for one snapshot of a host's presets.
use std::{
    sync::{Arc, Mutex, OnceLock},
    time::Duration,
};

use serde::{Deserialize, Deserializer, Serialize};
use tauri::Emitter;
use tokio::{
    sync::watch,
    time::{sleep, timeout_at, Instant},
};
use url::Url;

use crate::{
    error::AppError,
    relay_models::Capabilities,
    storage::{AppConfig, SpeechPreset, SpeechProviderKind},
};

pub(crate) const EVENT: &str = "relay-model-health-changed";
pub(crate) const PROBE_BUDGET: Duration = Duration::from_millis(2100);
// The inner connector deadline lets reqwest identify a connect timeout separately
// from a server that accepted the connection and was slow to send HTTP headers.
const CONNECT_TIMEOUT: Duration = Duration::from_millis(900);
const REQUEST_TIMEOUT: Duration = Duration::from_millis(975);
const RETRY_DELAY: Duration = Duration::from_millis(100);
const RECHECK_OK: Duration = Duration::from_secs(20);
const RECHECK_OTHER: Duration = Duration::from_secs(5);
const MAX_SAMPLE_AGE: Duration = Duration::from_secs(60);

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub(crate) enum Health {
    Ok,
    Down,
    #[default]
    Unknown,
}

impl<'de> Deserialize<'de> for Health {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        Ok(
            match serde_json::Value::deserialize(deserializer)?.as_str() {
                Some("ok") => Self::Ok,
                Some("down") => Self::Down,
                _ => Self::Unknown,
            },
        )
    }
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct ModelHealth {
    pub speech: Health,
    pub polish: Health,
}

pub(crate) struct Checks {
    names: Capabilities,
    pub speech: Arc<Check>,
    pub polish: Arc<Check>,
}

impl Checks {
    pub(crate) fn new(config: &AppConfig, app: Option<tauri::AppHandle>) -> Arc<Self> {
        let names = Capabilities::from_config(config);
        let speech = config.active_speech_preset();
        let ai = config.active_ai_preset();
        let speech_target =
            if speech.kind == SpeechProviderKind::Builtin && !speech.model_file.trim().is_empty() {
                Target::BuiltinSpeech(speech.clone())
            } else if names.speech.is_some() {
                Target::server(&speech.base_url, "/audio/transcriptions")
            } else {
                Target::Unknown
            };
        let polish_target = if ai.is_builtin_llama()
            && (!ai.model_file.trim().is_empty() || names.polish.is_some())
        {
            Target::BuiltinPolish(ai.model_file.clone())
        } else if names.polish.is_some() {
            Target::server(&ai.base_url, "/chat/completions")
        } else {
            Target::Unknown
        };
        Arc::new(Self {
            names,
            speech: Check::new(speech_target, app.clone()),
            polish: Check::new(polish_target, app),
        })
    }

    pub(crate) fn capabilities(&self) -> Capabilities {
        Capabilities {
            health: ModelHealth {
                speech: self.speech.health(),
                polish: self.polish.health(),
            },
            ..self.names.clone()
        }
    }

    pub(crate) async fn refresh(&self, deadline: Instant) {
        // Keep one probe running per service even if a caller has to answer sooner.
        // A fast service can contribute its result while the other is still pending.
        let _ = tokio::join!(
            timeout_at(deadline, self.speech.refresh()),
            timeout_at(deadline, self.polish.refresh()),
        );
    }
}

enum Target {
    Unknown,
    Invalid,
    Server { url: Url, client: reqwest::Client },
    BuiltinSpeech(SpeechPreset),
    BuiltinPolish(String),
}

impl Target {
    fn server(base_url: &str, request_path: &str) -> Self {
        let Ok(mut url) = Url::parse(base_url.trim()) else {
            return Self::Invalid;
        };
        if !matches!(url.scheme(), "http" | "https")
            || !url.username().is_empty()
            || url.password().is_some()
        {
            return Self::Invalid;
        }
        let path = url.path().trim_end_matches('/');
        let root = path.strip_suffix(request_path).unwrap_or(path);
        url.set_path(&format!("{root}/models"));
        // A preset may have credentials in its query. No request-specific query goes on a probe.
        url.set_query(None);
        url.set_fragment(None);
        static CLIENT: OnceLock<Option<crate::http_client::Clients>> = OnceLock::new();
        match CLIENT.get_or_init(|| crate::http_client::Clients::build(probe_client).ok()) {
            Some(client) => Self::Server {
                client: client.for_url(url.as_str()).clone(),
                url,
            },
            None => Self::Unknown,
        }
    }
}

#[derive(Default)]
struct State {
    sample: Option<(Health, Instant)>,
    checked: Option<Instant>,
    revision: u64,
    pending: Option<watch::Receiver<()>>,
}

impl State {
    fn health(&self) -> Health {
        self.sample
            .filter(|(_, time)| time.elapsed() < MAX_SAMPLE_AGE)
            .map_or(Health::Unknown, |(health, _)| health)
    }

    fn should_check(&self) -> bool {
        let interval = if self.health() == Health::Ok {
            RECHECK_OK
        } else {
            RECHECK_OTHER
        };
        self.checked
            .is_none_or(|checked| checked.elapsed() >= interval)
    }

    fn update(&mut self, health: Health) -> bool {
        let previous = self.health();
        let expired = self.sample.is_some() && previous == Health::Unknown;
        let now = Instant::now();
        self.checked = Some(now);
        if health != Health::Unknown {
            self.sample = Some((health, now));
        } else if expired {
            self.sample = None;
        }
        expired || previous != self.health()
    }
}

pub(crate) struct Check {
    target: Target,
    state: Mutex<State>,
    app: Option<tauri::AppHandle>,
}

impl Check {
    fn new(target: Target, app: Option<tauri::AppHandle>) -> Arc<Self> {
        Arc::new(Self {
            target,
            state: Mutex::new(State::default()),
            app,
        })
    }

    fn state(&self) -> std::sync::MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn health(&self) -> Health {
        self.state().health()
    }

    fn emit(&self) {
        if let Some(app) = &self.app {
            let _ = app.emit(EVENT, ());
        }
    }

    pub(crate) fn record<T>(&self, result: &Result<T, AppError>) {
        match result {
            Ok(_) => self.observe(Health::Ok),
            Err(AppError::Connect(_)) => self.observe(Health::Down),
            _ => {}
        }
    }

    pub(crate) fn observe(&self, health: Health) {
        if matches!(self.target, Target::Unknown) {
            return;
        }
        let changed = {
            let mut state = self.state();
            state.revision += 1;
            state.update(health)
        };
        if changed {
            self.emit();
        }
    }

    async fn refresh(self: &Arc<Self>) {
        if matches!(self.target, Target::Unknown) {
            return;
        }
        let mut pending = {
            let mut state = self.state();
            if !state.should_check() {
                return;
            }
            if let Some(pending) = &state.pending {
                pending.clone()
            } else {
                let (done, pending) = watch::channel(());
                state.pending = Some(pending.clone());
                let revision = state.revision;
                let check = self.clone();
                tokio::spawn(async move {
                    let health = check.probe().await;
                    let changed = {
                        let mut state = check.state();
                        state.pending = None;
                        // A real request completed after this probe started.
                        state.revision == revision && state.update(health)
                    };
                    if changed {
                        check.emit();
                    }
                    drop(done);
                });
                pending
            }
        };
        // The sender lives until the shared check finishes, including when this caller times out.
        let _ = pending.changed().await;
    }

    async fn probe(&self) -> Health {
        match &self.target {
            Target::Unknown => Health::Unknown,
            Target::Invalid => Health::Down,
            Target::Server { url, client } => probe_server(client, url).await,
            Target::BuiltinSpeech(preset) => {
                let preset = preset.clone();
                builtin_ready(move || crate::relay_host::relay_speech_preset_ready(&preset)).await
            }
            Target::BuiltinPolish(file) => {
                let file = file.clone();
                builtin_ready(move || {
                    crate::llm::builtin::server().binary_available()
                        && crate::stt::builtin::engine().model_path(&file).is_ok()
                })
                .await
            }
        }
    }
}

async fn builtin_ready(check: impl FnOnce() -> bool + Send + 'static) -> Health {
    match tokio::task::spawn_blocking(check).await {
        Ok(true) => Health::Ok,
        Ok(false) => Health::Down,
        Err(_) => Health::Unknown,
    }
}

fn probe_client() -> reqwest::ClientBuilder {
    reqwest::Client::builder()
        .connect_timeout(CONNECT_TIMEOUT)
        .timeout(REQUEST_TIMEOUT)
        .redirect(reqwest::redirect::Policy::none())
}

async fn probe_server(client: &reqwest::Client, url: &Url) -> Health {
    for attempt in 0..2 {
        match client.get(url.clone()).send().await {
            Ok(reply) if reply.status().as_u16() < 500 => return Health::Ok,
            Ok(_) => {}
            Err(error) if error.is_connect() => {}
            Err(_) => return Health::Unknown,
        }
        if attempt == 0 {
            sleep(RETRY_DELAY).await;
        }
    }
    Health::Down
}

#[cfg(test)]
pub(crate) fn hanging_check(on_connect: impl Fn() + Send + Sync + 'static) -> Arc<Check> {
    use reqwest::dns::{Name, Resolve, Resolving};

    // Stall the actual HTTP connector inside its connect deadline, without a DNS server.
    struct NoReply<F>(F);
    impl<F: Fn() + Send + Sync> Resolve for NoReply<F> {
        fn resolve(&self, _: Name) -> Resolving {
            (self.0)();
            Box::pin(std::future::pending())
        }
    }
    let client = probe_client()
        .no_proxy()
        .dns_resolver(Arc::new(NoReply(on_connect)))
        .build()
        .unwrap();
    let url = Url::parse("http://no-reply.test/v1/models").unwrap();
    Check::new(Target::Server { url, client }, None)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    use tokio::{
        io::{AsyncReadExt, AsyncWriteExt},
        net::TcpListener,
        time::{advance, timeout},
    };

    fn server_check(url: &str) -> Arc<Check> {
        Check::new(Target::server(url, "/audio/transcriptions"), None)
    }

    async fn reply(listener: &TcpListener, code: u16) -> String {
        let (mut socket, _) = listener.accept().await.unwrap();
        let mut request = Vec::new();
        while !request.ends_with(b"\r\n\r\n") {
            let byte = socket.read_u8().await.unwrap();
            request.push(byte);
        }
        socket.write_all(format!(
            "HTTP/1.1 {code} Fixture\r\nLocation: /forbidden-redirect\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        ).as_bytes()).await.unwrap();
        String::from_utf8(request).unwrap()
    }

    #[tokio::test]
    async fn probes_are_unauthenticated_no_redirect_and_retry_only_failures() {
        for (statuses, expected) in [
            (vec![200], Health::Ok),
            (vec![302], Health::Ok),
            (vec![401], Health::Ok),
            (vec![404], Health::Ok),
            (vec![503, 200], Health::Ok),
            (vec![500, 502], Health::Down),
        ] {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let check = server_check(&format!(
                "http://{}/v1/audio/transcriptions/?api_key=fixture-secret",
                listener.local_addr().unwrap()
            ));
            let server = async {
                for status in statuses {
                    let request = reply(&listener, status).await.to_ascii_lowercase();
                    assert!(request.starts_with("get /v1/models http/1.1\r\n"));
                    assert!(!request.contains("authorization:"));
                    assert!(!request.contains("fixture-secret"));
                }
                if let Ok(Ok(_)) = timeout(Duration::from_millis(120), listener.accept()).await {
                    panic!("Probe made an unexpected follow-up request");
                }
            };
            timeout(Duration::from_secs(3), async {
                tokio::join!(server, check.refresh())
            })
            .await
            .unwrap();
            assert_eq!(check.health(), expected);
        }

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let refused = server_check(&format!("http://{}/v1", listener.local_addr().unwrap()));
        drop(listener);
        refused.refresh().await;
        assert_eq!(refused.health(), Health::Down);
        let unconfigured = Check::new(Target::Unknown, None);
        unconfigured.refresh().await;
        assert_eq!(unconfigured.health(), Health::Unknown);
        assert!(matches!(
            Target::server("http://name:secret@localhost", ""),
            Target::Invalid
        ));
    }

    #[tokio::test]
    async fn builtin_file_checks_need_no_model_process() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("model.gguf");
        std::fs::write(&file, b"placeholder").unwrap();
        let installed = file.clone();
        assert_eq!(builtin_ready(move || installed.is_file()).await, Health::Ok);
        std::fs::remove_file(&file).unwrap();
        assert_eq!(builtin_ready(move || file.is_file()).await, Health::Down);
        let mut config = AppConfig::new_install_default();
        let file = uuid::Uuid::new_v4().to_string();
        config.speech_presets[0].model_file = file.clone();
        config.ai_presets[0].model_file = file;
        let checks = Checks::new(&config, None);
        checks.refresh(Instant::now() + PROBE_BUDGET).await;
        let health = checks.capabilities().health;
        assert_eq!((health.speech, health.polish), (Health::Down, Health::Down));
    }

    #[tokio::test]
    async fn checks_share_in_flight_work_and_a_later_real_result_wins() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let check = server_check(&format!("http://{}/v1", listener.local_addr().unwrap()));
        let server = async {
            let (mut socket, _) = listener.accept().await.unwrap();
            // The real request completes while this shared probe is in flight.
            check.record(&Ok::<_, AppError>(()));
            socket
                .write_all(
                    b"HTTP/1.1 503 Fixture\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                )
                .await
                .unwrap();
            reply(&listener, 503).await;
        };
        timeout(Duration::from_secs(3), async {
            tokio::join!(check.refresh(), check.refresh(), check.refresh(), server);
        })
        .await
        .unwrap();
        assert_eq!(check.health(), Health::Ok);
        check.refresh().await;
        assert!(timeout(Duration::from_millis(150), listener.accept())
            .await
            .is_err());
    }

    #[tokio::test(start_paused = true)]
    async fn cache_lifetimes_and_real_results_are_scoped_to_a_preset_snapshot() {
        let check = server_check("http://127.0.0.1:1/v1");
        check.record(&Ok::<_, AppError>(()));
        advance(RECHECK_OK - Duration::from_millis(1)).await;
        assert_eq!(check.health(), Health::Ok);
        assert!(!check.state().should_check());
        advance(Duration::from_millis(1)).await;
        assert!(check.state().should_check());
        assert_eq!(check.health(), Health::Ok);
        check.observe(Health::Down);
        advance(RECHECK_OTHER - Duration::from_millis(1)).await;
        check.record(&Err::<(), _>(AppError::Timeout(Duration::from_secs(100))));
        check.record(&Err::<(), _>(AppError::Api {
            status: 500,
            body: String::new(),
        }));
        assert_eq!(check.health(), Health::Down);
        assert!(!check.state().should_check());
        advance(Duration::from_millis(1)).await;
        assert!(check.state().should_check());
        assert_eq!(check.health(), Health::Down);
        check.state().update(Health::Unknown);
        assert_eq!(check.health(), Health::Down);
        assert!(!check.state().should_check());
        advance(MAX_SAMPLE_AGE - RECHECK_OTHER - Duration::from_millis(1)).await;
        assert_eq!(check.health(), Health::Down);
        advance(Duration::from_millis(1)).await;
        assert_eq!(check.health(), Health::Unknown);

        let mut config = fixture_config("http://127.0.0.1:1/v1");
        let old = Checks::new(&config, None);
        old.speech.observe(Health::Down);
        config.speech_presets[0].base_url = "http://127.0.0.1:2/v1".into();
        let new = Checks::new(&config, None);
        old.speech.record(&Ok::<_, AppError>(()));
        assert_eq!(old.capabilities().health.speech, Health::Ok);
        assert_eq!(new.capabilities().health.speech, Health::Unknown);
    }

    pub(crate) fn fixture_config(url: &str) -> AppConfig {
        let mut speech = SpeechPreset::server("health-test", "Speech fixture", url, "speech");
        speech.verified_at = Some(1);
        let mut ai = crate::storage::AiPreset::server("health-ai", "AI fixture", url, "polish");
        ai.verified_at = Some(1);
        AppConfig {
            active_speech_preset_id: speech.id.clone(),
            speech_presets: vec![speech],
            active_ai_preset_id: ai.id.clone(),
            ai_presets: vec![ai],
            ..AppConfig::new_install_default()
        }
    }

    #[tokio::test(start_paused = true)]
    async fn hanging_connects_report_down_in_first_reply_and_at_15_and_30_seconds() {
        use std::sync::atomic::{AtomicUsize, Ordering};

        let attempts = Arc::new(AtomicUsize::new(0));
        let count_attempt = {
            let attempts = attempts.clone();
            move || {
                attempts.fetch_add(1, Ordering::Relaxed);
            }
        };
        let mut checks = Checks::new(&fixture_config("http://no-reply.test/v1"), None);
        let host = Arc::get_mut(&mut checks).unwrap();
        host.speech = hanging_check(count_attempt.clone());
        host.polish = hanging_check(count_attempt);
        let start = Instant::now();
        for (round, seconds) in [0, 15, 30].into_iter().enumerate() {
            tokio::time::sleep_until(start + Duration::from_secs(seconds)).await;
            let asked = Instant::now();
            checks.refresh(asked + PROBE_BUDGET).await;
            let reply = serde_json::to_value(checks.capabilities()).unwrap();
            assert_eq!(
                reply["health"],
                json!({"speech":"down","polish":"down"}),
                "round {round}"
            );
            assert!(asked.elapsed() <= Duration::from_secs(2));
            assert_eq!(attempts.load(Ordering::Relaxed), (round + 1) * 4);
        }
    }

    #[tokio::test]
    async fn slow_http_keeps_the_last_result_and_a_successful_probe_recovers() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let check = server_check(&format!("http://{}/v1", listener.local_addr().unwrap()));
        for last in [Health::Unknown, Health::Ok, Health::Down] {
            if last != Health::Unknown {
                check.observe(last);
            }
            check.state().checked = None;
            let slow = async {
                let (_socket, _) = listener.accept().await.unwrap();
                sleep(REQUEST_TIMEOUT + Duration::from_millis(80)).await;
            };
            timeout(Duration::from_secs(3), async {
                tokio::join!(check.refresh(), slow)
            })
            .await
            .unwrap();
            assert_eq!(check.health(), last);
        }
        check.state().checked = None;
        tokio::join!(reply(&listener, 200), check.refresh());
        assert_eq!(check.health(), Health::Ok);
    }

    #[tokio::test]
    async fn reply_keeps_fast_result_when_other_models_endpoint_is_pending() {
        let fast = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let slow = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let mut config = fixture_config(&format!("http://{}/v1", fast.local_addr().unwrap()));
        config.ai_presets[0].base_url = format!("http://{}/v1", slow.local_addr().unwrap());
        let checks = Checks::new(&config, None);
        tokio::join!(
            reply(&fast, 404),
            checks.refresh(Instant::now() + Duration::from_millis(400))
        );
        let health = checks.capabilities().health;
        assert_eq!(
            (health.speech, health.polish),
            (Health::Ok, Health::Unknown)
        );
    }

    #[test]
    fn old_and_new_capability_replies_are_compatible() {
        #[derive(Deserialize)]
        struct OldCapabilities {
            speech: Option<String>,
            polish: Option<String>,
            search: Option<String>,
        }

        let old = json!({"speech":"Speech","polish":"AI","search":null});
        let read: Capabilities = serde_json::from_value(old.clone()).unwrap();
        assert_eq!(read.health.speech, Health::Unknown);
        assert_eq!(read.health.polish, Health::Unknown);
        assert!(!read.dictionary);
        let mut new = old;
        new["dictionary"] = json!(true);
        new["health"] = json!({"speech":"down","polish":"future"});
        let old_reader: OldCapabilities = serde_json::from_value(new.clone()).unwrap();
        assert_eq!(old_reader.speech.as_deref(), Some("Speech"));
        assert_eq!(old_reader.polish.as_deref(), Some("AI"));
        assert_eq!(old_reader.search, None);
        let read: Capabilities = serde_json::from_value(new.clone()).unwrap();
        assert!(read.dictionary);
        assert_eq!(read.health.speech, Health::Down);
        assert_eq!(read.health.polish, Health::Unknown);
        new["health"] = json!({"polish":null});
        let read: Capabilities = serde_json::from_value(new).unwrap();
        assert_eq!(read.health.speech, Health::Unknown);
        assert_eq!(read.health.polish, Health::Unknown);
    }
}
