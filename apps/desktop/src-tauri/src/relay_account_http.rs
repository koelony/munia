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
        f.write_str("Koel Cloud is busy. Try again shortly.")
    }
}
impl std::error::Error for RateLimited {}

type Fingerprint = [u8; 32];

#[derive(Default)]
struct Budget {
    expired: HashSet<Fingerprint>,
    retry_at: Option<Instant>,
    strikes: u32,
    counts: HashMap<String, u32>,
    hour: Option<Instant>,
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
    if budget(origin, |state| state.expired.contains(&fingerprint(token))) {
        return Err(SessionExpired.into());
    }
    Ok(())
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

/// Log only a static method name, HTTP status (0 for transport failure), and timings.
pub(crate) async fn send(
    origin: &str,
    method: &str,
    request: reqwest::RequestBuilder,
) -> reqwest::Result<Response> {
    let start = Instant::now();
    let result = request.send().await;
    let count = budget(origin, |state| {
        if state
            .hour
            .is_none_or(|hour| start.saturating_duration_since(hour) >= Duration::from_secs(3600))
        {
            state.counts.clear();
            state.hour = Some(start);
        }
        let count = state.counts.entry(method.into()).or_default();
        *count += 1;
        *count
    });
    tracing::info!(target: "munia_lib::relay_account_http", endpoint = method,
        status = result.as_ref().map_or(0, |response| response.status().as_u16()),
        duration_ms = start.elapsed().as_millis(), hour_count = count, "Koel Cloud API");
    result
}

fn retry_after(value: &str) -> Option<Duration> {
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
            let first = budget(origin, |state| state.expired.insert(fingerprint(token)));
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
