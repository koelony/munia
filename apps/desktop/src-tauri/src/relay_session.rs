//! The saved account session, shared by the UI, Relay host and client.
use std::{
    sync::Mutex,
    time::{Duration, Instant},
};

use anyhow::Result;

use crate::credentials::{
    after_credential_prompt, relay_credential, CredentialSecretReader, CredentialVault,
    SystemCredentialVault,
};

const NAMESPACE: &str = "account-dev";
/// A read this slow was waiting for a person to answer a prompt.
const PROMPTED: Duration = Duration::from_secs(1);
/// Long enough for everything that waited on that prompt to pick up the answer.
const SHARED: Duration = Duration::from_secs(30);

struct Answer {
    origin: String,
    token: Option<String>,
    at: Instant,
}

/// macOS asks again for every read after "Allow", so one answer serves everything waiting on it.
/// Only changed inside a vault operation, which keeps it in step with the saved session.
static ANSWER: Mutex<Option<Answer>> = Mutex::new(None);

fn set_answer(answer: Option<Answer>) {
    *ANSWER.lock().unwrap_or_else(|e| e.into_inner()) = answer;
}

fn answered(origin: &str) -> Option<Option<String>> {
    let mut answer = ANSWER.lock().unwrap_or_else(|e| e.into_inner());
    if answer.as_ref().is_some_and(|a| a.at.elapsed() >= SHARED) {
        *answer = None;
    }
    answer
        .as_ref()
        .filter(|a| a.origin == origin)
        .map(|a| a.token.clone())
}

fn read(vault: &impl CredentialSecretReader, origin: String) -> Result<Option<String>> {
    let started = Instant::now();
    let token = vault.get_secret(NAMESPACE, &origin)?;
    if started.elapsed() >= PROMPTED {
        set_answer(Some(Answer {
            origin,
            token: token.clone(),
            at: Instant::now(),
        }));
    }
    Ok(token)
}

/// Fails with `CredentialPending` while a permission prompt is open.
pub(crate) async fn load(origin: &str) -> Result<Option<String>> {
    if let Some(token) = answered(origin) {
        return Ok(token);
    }
    let origin = origin.to_owned();
    relay_credential(move || read(&SystemCredentialVault, origin)).await
}

/// Waits for an open permission prompt. Never call this while holding a lock.
pub(crate) async fn load_after_prompt(origin: &str) -> Result<Option<String>> {
    after_credential_prompt(|| load(origin)).await
}

pub(crate) async fn save(origin: &str, token: &str) -> Result<()> {
    let (origin, token) = (origin.to_owned(), token.to_owned());
    relay_credential(move || {
        set_answer(None);
        SystemCredentialVault.set_secret(NAMESPACE, &origin, &token)
    })
    .await
}

pub(crate) async fn remove(origin: &str) -> Result<()> {
    let origin = origin.to_owned();
    relay_credential(move || {
        set_answer(None);
        SystemCredentialVault.remove_secret(NAMESPACE, &origin)
    })
    .await
}

/// Drops an expired session without erasing a concurrent new sign-in.
#[cfg(not(test))]
pub(crate) async fn remove_expired(origin: &str, token: &str) -> Result<()> {
    let (origin, token) = (origin.to_owned(), token.to_owned());
    relay_credential(move || {
        set_answer(None);
        let vault = SystemCredentialVault;
        if vault.get_secret(NAMESPACE, &origin)?.as_deref() == Some(&token) {
            vault.remove_secret(NAMESPACE, &origin)?;
        }
        Ok(())
    })
    .await
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Vault(Duration);

    impl CredentialSecretReader for Vault {
        fn get_secret(&self, _namespace: &str, _provider: &str) -> Result<Option<String>> {
            std::thread::sleep(self.0);
            Ok(Some("session".into()))
        }
    }

    #[test]
    fn only_a_prompted_read_is_shared_and_only_briefly() {
        const ORIGIN: &str = "https://prompt.test";
        read(&Vault(Duration::ZERO), ORIGIN.into()).unwrap();
        assert_eq!(answered(ORIGIN), None);

        read(&Vault(PROMPTED), ORIGIN.into()).unwrap();
        assert_eq!(answered(ORIGIN), Some(Some("session".into())));
        assert_eq!(answered("https://other.test"), None);

        if let Some(at) = Instant::now().checked_sub(SHARED) {
            set_answer(Some(Answer {
                origin: ORIGIN.into(),
                token: Some("session".into()),
                at,
            }));
            assert_eq!(answered(ORIGIN), None);
        }
    }
}
