//! One account-service circuit breaker shared by callers in the UI, Relay host and client.
use std::{
    collections::{HashMap, HashSet},
    sync::{LazyLock, Mutex},
    time::Duration,
};

use anyhow::Result;
use reqwest::{header::RETRY_AFTER, Response, StatusCode};
use sha2::{Digest, Sha256};
use tokio::time::Instant;

#[derive(Debug)]
pub(crate) struct SessionExpired;
impl std::fmt::Display for SessionExpired {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("Sign in again")
    }
}
impl std::error::Error for SessionExpired {}

#[derive(Debug)]
pub(crate) struct RateLimited;
impl std::fmt::Display for RateLimited {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("Koelony Cloud is busy. Try again shortly.")
    }
}
impl std::error::Error for RateLimited {}

type Fingerprint = [u8; 32];

#[derive(Default)]
struct Budget {
    expired: HashSet<Fingerprint>,
    hosted: Option<(Fingerprint, tokio::sync::watch::Sender<()>)>,
    retry_at: Option<Instant>,
    strikes: u32,
    #[cfg(any(feature = "relay-dev-logs", feature = "cloud-staging"))]
    session_trace: diagnostics::SessionTrace,
}

static ORIGINS: LazyLock<Mutex<HashMap<String, Budget>>> = LazyLock::new(Mutex::default);

pub(crate) fn fingerprint(token: &str) -> Fingerprint {
    Sha256::digest(token.as_bytes()).into()
}

fn budget<T>(origin: &str, body: impl FnOnce(&mut Budget) -> T) -> T {
    body(
        ORIGINS
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .entry(origin.into())
            .or_default(),
    )
}

pub(crate) fn check_session(origin: &str, token: &str) -> Result<()> {
    if budget(origin, |state| {
        let token = fingerprint(token);
        let expired = state.expired.contains(&token);
        #[cfg(any(feature = "relay-dev-logs", feature = "cloud-staging"))]
        if !expired {
            state.session_trace.observe(token);
        }
        expired
    }) {
        return Err(SessionExpired.into());
    }
    Ok(())
}

/// All work for one account session shares a cancellation signal. Dropping the
/// sender also invalidates a recording still buffered on this device.
pub(crate) fn hosted_session(origin: &str, token: &str) -> tokio::sync::watch::Receiver<()> {
    budget(origin, |state| {
        let key = fingerprint(token);
        if let Some((current, tx)) = &state.hosted {
            if *current == key {
                return tx.subscribe();
            }
        }
        let (tx, rx) = tokio::sync::watch::channel(());
        state.hosted = Some((key, tx));
        rx
    })
}

pub(crate) fn end_hosted_session(origin: &str) {
    budget(origin, |state| state.hosted = None);
}

pub(crate) fn before_request(origin: &str, token: Option<&str>) -> Result<()> {
    if let Some(token) = token {
        check_session(origin, token)?;
    }
    if budget(origin, |state| {
        state.retry_at.is_some_and(|until| Instant::now() < until)
    }) {
        return Err(RateLimited.into());
    }
    Ok(())
}

impl Budget {
    fn rate_limited(&mut self, now: Instant, retry_after: Option<Duration>) {
        // Concurrent replies for the same burst cannot grow the exponential backoff.
        if !self.retry_at.is_some_and(|until| now < until) {
            self.strikes = self.strikes.saturating_add(1);
        }
        let fallback = Duration::from_secs((5 << self.strikes.saturating_sub(1).min(6)).min(300));
        let until = now + retry_after.unwrap_or(fallback).max(Duration::from_secs(1));
        self.retry_at = Some(self.retry_at.map_or(until, |old| old.max(until)));
    }
}

/// Record only the RPC name, HTTP status and duration. Status 0 means no HTTP response.
pub(crate) async fn send(
    method: &'static str,
    request: reqwest::RequestBuilder,
) -> reqwest::Result<Response> {
    #[cfg(any(feature = "relay-dev-logs", feature = "cloud-staging"))]
    let mut call = diagnostics::Call::start(method);
    #[cfg(not(any(feature = "relay-dev-logs", feature = "cloud-staging")))]
    let _ = method;

    let result = request.send().await;
    #[cfg(any(feature = "relay-dev-logs", feature = "cloud-staging"))]
    if let Ok(response) = &result {
        call.status = response.status().as_u16();
    }
    result
}

#[cfg(any(feature = "relay-dev-logs", feature = "cloud-staging"))]
pub(crate) fn start_hourly_diagnostics() {
    diagnostics::start_hourly();
}

pub(crate) fn missing_session(origin: &str) -> SessionExpired {
    #[cfg(any(feature = "relay-dev-logs", feature = "cloud-staging"))]
    if budget(origin, |state| state.session_trace.pause(None)) {
        diagnostics::trace_expiry();
    }
    #[cfg(not(any(feature = "relay-dev-logs", feature = "cloud-staging")))]
    let _ = origin;
    SessionExpired
}

#[cfg(any(feature = "relay-dev-logs", feature = "cloud-staging"))]
pub(crate) fn session_saved(origin: &str, token: &str) {
    if budget(origin, |state| {
        state.session_trace.resume(fingerprint(token))
    }) {
        diagnostics::transition("polling-resumed");
    }
}

pub(crate) fn retry_after(value: &str) -> Option<Duration> {
    if let Ok(seconds) = value.parse::<u32>() {
        return Some(Duration::from_secs(seconds.into()));
    }
    let date = chrono::DateTime::parse_from_rfc2822(value).ok()?;
    Some(
        (date.with_timezone(&chrono::Utc) - chrono::Utc::now())
            .to_std()
            .unwrap_or_default(),
    )
}

/// Install the breaker even when a caller handles an HTTP error locally.
pub(crate) async fn after_response(
    origin: &str,
    token: Option<&str>,
    response: &Response,
) -> Result<()> {
    let status = response.status();
    if status == StatusCode::UNAUTHORIZED {
        if let Some(token) = token {
            let expired_token = fingerprint(token);
            let first = budget(origin, |state| {
                if state
                    .hosted
                    .as_ref()
                    .is_some_and(|(key, _)| *key == expired_token)
                {
                    state.hosted = None;
                }
                state.expired.insert(expired_token)
            });
            #[cfg(any(feature = "relay-dev-logs", feature = "cloud-staging"))]
            if first
                && budget(origin, |state| {
                    state.session_trace.pause(Some(expired_token))
                })
            {
                diagnostics::trace_expiry();
            }
            // Drop the saved expired token as well, without erasing a concurrent new sign-in.
            #[cfg(not(test))]
            if first {
                use crate::credentials::{
                    relay_credential, CredentialSecretReader, SystemCredentialVault,
                };
                let origin = origin.to_owned();
                let token = token.to_owned();
                let _ = relay_credential(move || {
                    let vault = SystemCredentialVault;
                    if vault.get_secret("account-dev", &origin)?.as_deref() == Some(&token) {
                        vault.remove_secret("account-dev", &origin)?;
                    }
                    Ok(())
                })
                .await;
            }
            #[cfg(test)]
            let _ = first;
            return Err(SessionExpired.into());
        }
    }
    if status == StatusCode::TOO_MANY_REQUESTS {
        let retry = response
            .headers()
            .get(RETRY_AFTER)
            .and_then(|v| v.to_str().ok())
            .and_then(retry_after);
        budget(origin, |state| state.rate_limited(Instant::now(), retry));
        return Err(RateLimited.into());
    }
    if status.is_success() {
        budget(origin, |state| {
            if !state.retry_at.is_some_and(|until| Instant::now() < until) {
                state.strikes = 0;
                state.retry_at = None;
            }
        });
    }
    Ok(())
}

#[cfg(any(feature = "relay-dev-logs", feature = "cloud-staging"))]
mod diagnostics {
    use super::Fingerprint;
    use std::{collections::BTreeMap, sync::Mutex};
    use std::{sync::Once, time::Duration};
    use tokio::time::Instant;

    const HOUR: Duration = Duration::from_secs(3600);

    #[derive(Default)]
    pub(super) struct SessionTrace {
        active: Option<Fingerprint>,
        paused: bool,
    }

    impl SessionTrace {
        pub(super) fn observe(&mut self, token: Fingerprint) {
            if !self.paused && self.active.is_none() {
                self.active = Some(token);
            }
        }

        pub(super) fn pause(&mut self, token: Option<Fingerprint>) -> bool {
            if self.paused || (token.is_some() && self.active.is_some() && self.active != token) {
                return false;
            }
            self.paused = true;
            true
        }

        pub(super) fn resume(&mut self, token: Fingerprint) -> bool {
            self.active = Some(token);
            std::mem::replace(&mut self.paused, false)
        }
    }

    pub(super) fn transition(state: &'static str) {
        tracing::info!(transition = state, "Koel Cloud account");
    }

    pub(super) fn trace_expiry() {
        transition("session-expired");
        transition("polling-stopped");
    }

    #[derive(Default)]
    struct RequestCounts {
        by_status: BTreeMap<(&'static str, u16), u64>,
    }

    impl RequestCounts {
        fn record(&mut self, endpoint: &'static str, status: u16) {
            *self.by_status.entry((endpoint, status)).or_default() += 1;
        }

        fn take(&mut self) -> (u64, String) {
            let counts = std::mem::take(&mut self.by_status);
            let total = counts.values().sum();
            let detail = counts
                .into_iter()
                .map(|((endpoint, status), n)| format!("{endpoint}:{status}={n}"))
                .collect::<Vec<_>>()
                .join(",");
            (
                total,
                if detail.is_empty() {
                    "-".into()
                } else {
                    detail
                },
            )
        }
    }

    static COUNTS: Mutex<RequestCounts> = Mutex::new(RequestCounts {
        by_status: BTreeMap::new(),
    });

    pub(super) struct Call {
        endpoint: &'static str,
        started: Instant,
        pub(super) status: u16,
    }

    impl Call {
        pub(super) fn start(endpoint: &'static str) -> Self {
            Self {
                endpoint,
                started: Instant::now(),
                status: 0,
            }
        }
    }

    impl Drop for Call {
        fn drop(&mut self) {
            // A cancelled future can already have reached the Worker.
            COUNTS
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .record(self.endpoint, self.status);
            tracing::info!(
                endpoint = self.endpoint,
                status = self.status,
                duration_ms = self.started.elapsed().as_millis(),
                "Koel Cloud API"
            );
        }
    }

    async fn hourly(mut summarize: impl FnMut(Duration)) {
        let mut start = Instant::now();
        loop {
            tokio::time::sleep_until(start + HOUR).await;
            let now = Instant::now();
            summarize(now - start);
            start = now;
        }
    }

    pub(super) fn start_hourly() {
        static START: Once = Once::new();
        START.call_once(|| {
            tauri::async_runtime::spawn(hourly(|window| {
                let (total, counts) = COUNTS.lock().unwrap_or_else(|e| e.into_inner()).take();
                tracing::info!(window_ms = window.as_millis(), total, counts = %counts,
                    "Koel Cloud API hour_summary");
            }));
        });
    }

    #[cfg(test)]
    mod tests {
        use super::*;

        #[test]
        fn summary_counts_each_endpoint_and_status_and_clears_the_previous_hour() {
            let mut counts = RequestCounts::default();
            for status in [200, 401, 200] {
                counts.record("DeviceService/List", status);
            }
            counts.record("AuthService/GetSession", 0);
            assert_eq!(
                counts.take(),
                (
                    4,
                    "AuthService/GetSession:0=1,DeviceService/List:200=2,DeviceService/List:401=1"
                        .into()
                )
            );
            assert_eq!(counts.take(), (0, "-".into()));
            counts.record("DeviceService/List", 200);
            assert_eq!(counts.take(), (1, "DeviceService/List:200=1".into()));
        }

        #[tokio::test(start_paused = true)]
        async fn hourly_clock_emits_on_time_even_without_an_http_request() {
            let (send, mut receive) = tokio::sync::mpsc::unbounded_channel();
            let task = tokio::spawn(hourly(move |duration| {
                send.send(duration).unwrap();
            }));
            tokio::task::yield_now().await;
            tokio::time::advance(HOUR - Duration::from_secs(1)).await;
            assert!(receive.try_recv().is_err());
            tokio::time::advance(Duration::from_secs(1)).await;
            assert_eq!(receive.recv().await, Some(HOUR));
            tokio::time::advance(HOUR).await;
            assert_eq!(receive.recv().await, Some(HOUR));
            task.abort();
        }

        #[tokio::test]
        async fn file_diagnostics_record_http_metadata_and_transitions_without_user_data() {
            use wiremock::{matchers::method, Mock, MockServer, ResponseTemplate};

            let dir = tempfile::tempdir().unwrap();
            let path = dir.path().join("diagnostics.log");
            let _subscriber =
                tracing::subscriber::set_default(crate::logging_subscriber(Some(&path)));
            let stub = MockServer::start().await;
            Mock::given(method("POST"))
                .respond_with(ResponseTemplate::new(401))
                .expect(1)
                .mount(&stub)
                .await;
            let origin = stub.uri();
            let token = "private-test-token";
            let body = "private-test-content";
            super::super::before_request(&origin, Some(token)).unwrap();
            let request = reqwest::Client::new()
                .post(&origin)
                .bearer_auth(token)
                .body(body);
            let response = super::super::send("DeviceService/SetRole", request)
                .await
                .unwrap();
            assert!(
                super::super::after_response(&origin, Some(token), &response)
                    .await
                    .is_err()
            );
            assert!(super::super::before_request(&origin, Some(token)).is_err());
            super::super::session_saved(&origin, "new-test-token");

            let written = std::fs::read_to_string(path).unwrap();
            assert!(
                written
                    .lines()
                    .any(|line| line.contains("endpoint=\"DeviceService/SetRole\"")
                        && line.contains("status=401")
                        && line.contains("duration_ms=")),
                "{written}"
            );
            for transition in ["session-expired", "polling-stopped", "polling-resumed"] {
                assert_eq!(written.matches(transition).count(), 1, "{written}");
            }
            assert!(!written.contains(token));
            assert!(!written.contains(body));
            assert!(!written.contains(&origin));
        }

        #[test]
        fn session_transitions_are_deduplicated_and_late_401_cannot_pause_a_new_login() {
            let mut trace = SessionTrace::default();
            let old = [1; 32];
            let new = [2; 32];
            trace.observe(old);
            assert!(trace.pause(Some(old)));
            assert!(!trace.pause(None));
            assert!(trace.resume(new));
            assert!(!trace.pause(Some(old)));
            assert!(!trace.resume(new));
            assert!(trace.pause(Some(new)));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rate_limit_honours_the_header_and_otherwise_caps_exponential_backoff() {
        let mut budget = Budget::default();
        let base = Instant::now();
        let mut now = base;
        for seconds in [5, 10, 20, 40, 80, 160, 300, 300] {
            budget.rate_limited(now, None);
            let until = now + Duration::from_secs(seconds);
            assert_eq!(budget.retry_at, Some(until));
            budget.rate_limited(now, None);
            assert_eq!(budget.retry_at, Some(until));
            now = until;
        }
        budget.rate_limited(now, retry_after("94"));
        assert_eq!(budget.retry_at, Some(now + Duration::from_secs(94)));
    }
}
