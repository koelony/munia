use anyhow::{anyhow, Context, Result};
use chrono::SecondsFormat;
use serde::{Deserialize, Serialize};

use crate::storage::AppConfig;

const SERVICE_NAME: &str = crate::APP_NAME;
const API_KEY_ACCOUNT_SUFFIX: &str = "api_key";
const STORED_CREDENTIAL_VERSION: u8 = 1;

#[cfg(any(all(test, feature = "cloud-integration"), feature = "relay-dev"))]
static PREVIEW_CREDENTIALS: std::sync::OnceLock<
    std::sync::Mutex<std::collections::HashMap<String, String>>,
> = std::sync::OnceLock::new();

#[cfg(any(all(test, feature = "cloud-integration"), feature = "relay-dev"))]
pub(crate) fn isolate_preview_credentials() {
    PREVIEW_CREDENTIALS.get_or_init(Default::default);
}

/// A vault read is still waiting, usually for the person to answer a system permission prompt.
#[cfg(feature = "cloud-integration")]
#[derive(Debug)]
pub(crate) struct CredentialPending;

#[cfg(feature = "cloud-integration")]
impl std::fmt::Display for CredentialPending {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(
            "Waiting for credential access. Check for a system permission prompt, then try again.",
        )
    }
}

#[cfg(feature = "cloud-integration")]
impl std::error::Error for CredentialPending {}

/// Lets one vault operation run at a time, so only one permission prompt is open.
#[cfg(feature = "cloud-integration")]
struct CredentialAccess {
    /// Held until the operation ends, even after its caller gave up. True when it succeeded.
    succeeded: tokio::sync::Mutex<bool>,
    queue: std::time::Duration,
    answer: std::time::Duration,
}

#[cfg(feature = "cloud-integration")]
static CREDENTIAL_ACCESS: CredentialAccess = CredentialAccess::new(
    std::time::Duration::from_secs(1),
    std::time::Duration::from_secs(4),
);

#[cfg(feature = "cloud-integration")]
impl CredentialAccess {
    /// The prompts that may each delay one attempt: the speech key, then the account session.
    const ATTEMPTS: usize = 3;

    const fn new(queue: std::time::Duration, answer: std::time::Duration) -> Self {
        Self {
            succeeded: tokio::sync::Mutex::const_new(true),
            queue,
            answer,
        }
    }

    async fn run<T: Send + 'static>(
        &'static self,
        operation: impl FnOnce() -> Result<T> + Send + 'static,
    ) -> Result<T> {
        let mut succeeded = tokio::time::timeout(self.queue, self.succeeded.lock())
            .await
            .map_err(|_| CredentialPending)?;
        tokio::time::timeout(
            self.answer,
            tokio::task::spawn_blocking(move || {
                *succeeded = false;
                let result = operation();
                *succeeded = result.is_ok();
                result
            }),
        )
        .await
        .map_err(|_| CredentialPending)??
    }

    async fn after_prompt<T, F: std::future::Future<Output = Result<T>>>(
        &'static self,
        mut attempt: impl FnMut() -> F,
    ) -> Result<T> {
        for _ in 1..Self::ATTEMPTS {
            match attempt().await {
                Err(error) if error.is::<CredentialPending>() => {
                    // A refused prompt must not open again by itself.
                    if !*self.succeeded.lock().await {
                        return Err(error);
                    }
                }
                result => return result,
            }
        }
        attempt().await
    }
}

/// Runs one vault operation. Fails with `CredentialPending` instead of waiting for a prompt.
#[cfg(feature = "cloud-integration")]
pub(crate) async fn relay_credential<T: Send + 'static>(
    operation: impl FnOnce() -> Result<T> + Send + 'static,
) -> Result<T> {
    CREDENTIAL_ACCESS.run(operation).await
}

/// Repeats `attempt` once an open permission prompt has been allowed. This can wait as long as
/// the prompt stays open, so never call it while holding a lock.
#[cfg(feature = "cloud-integration")]
pub(crate) async fn after_credential_prompt<T, F: std::future::Future<Output = Result<T>>>(
    attempt: impl FnMut() -> F,
) -> Result<T> {
    CREDENTIAL_ACCESS.after_prompt(attempt).await
}

pub trait CredentialVault {
    fn set_secret(&self, namespace: &str, provider: &str, secret: &str) -> Result<()>;
}

pub trait CredentialSecretReader {
    fn get_secret(&self, namespace: &str, provider: &str) -> Result<Option<String>>;

    fn get_secret_updated_at(&self, _namespace: &str, _provider: &str) -> Result<Option<String>> {
        Ok(None)
    }
}

pub trait CredentialSecretRemover {
    fn remove_secret(&self, namespace: &str, provider: &str) -> Result<()>;
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StoredCredential {
    pub value: String,
    pub updated_at: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct StoredCredentialPayload {
    version: u8,
    secret_kind: String,
    value: String,
    updated_at: String,
}

#[derive(Debug, Clone, Copy, Default)]
pub struct SystemCredentialVault;

impl SystemCredentialVault {
    fn account(namespace: &str, provider: &str) -> String {
        format!(
            "{}.{}.{}",
            namespace.trim(),
            provider.trim(),
            API_KEY_ACCOUNT_SUFFIX
        )
    }

    pub fn has_secret(&self, namespace: &str, provider: &str) -> Result<bool> {
        Ok(self.get_secret(namespace, provider)?.is_some())
    }

    pub fn remove_secret(&self, namespace: &str, provider: &str) -> Result<()> {
        delete_system_secret(&Self::account(namespace, provider))
    }
}

impl CredentialVault for SystemCredentialVault {
    fn set_secret(&self, namespace: &str, provider: &str, secret: &str) -> Result<()> {
        let stored = encode_stored_credential(secret, &current_credential_timestamp())
            .map_err(|e| anyhow!("encode credential payload for {namespace}.{provider}: {e}"))?;
        write_system_secret(&Self::account(namespace, provider), &stored)
    }
}

impl CredentialSecretReader for SystemCredentialVault {
    fn get_secret(&self, namespace: &str, provider: &str) -> Result<Option<String>> {
        read_system_secret(&Self::account(namespace, provider))?
            .map(|stored| decode_stored_credential(&stored).map(|credential| credential.value))
            .transpose()
    }

    fn get_secret_updated_at(&self, namespace: &str, provider: &str) -> Result<Option<String>> {
        read_system_secret(&Self::account(namespace, provider))?
            .map(|stored| decode_stored_credential(&stored).map(|credential| credential.updated_at))
            .transpose()
            .map(Option::flatten)
    }
}

impl CredentialSecretRemover for SystemCredentialVault {
    fn remove_secret(&self, namespace: &str, provider: &str) -> Result<()> {
        Self::remove_secret(self, namespace, provider)
    }
}

#[cfg(any(target_os = "macos", target_os = "windows", target_os = "linux"))]
fn system_entry(account: &str) -> Result<keyring::Entry> {
    keyring::Entry::new(SERVICE_NAME, account).context("open system credential vault")
}

#[cfg(any(target_os = "macos", target_os = "windows", target_os = "linux"))]
fn write_system_secret(account: &str, secret: &str) -> Result<()> {
    #[cfg(any(all(test, feature = "cloud-integration"), feature = "relay-dev"))]
    if let Some(preview) = PREVIEW_CREDENTIALS.get() {
        let mut preview = preview
            .lock()
            .map_err(|_| anyhow!("Preview credential store unavailable"))?;
        preview.insert(account.into(), secret.into());
        return Ok(());
    }
    system_entry(account)?
        .set_password(secret)
        .with_context(|| format!("write system credential vault {account}"))
}

#[cfg(not(any(target_os = "macos", target_os = "windows", target_os = "linux")))]
fn write_system_secret(_account: &str, _secret: &str) -> Result<()> {
    Err(anyhow!(
        "system credential vault is not supported on this platform"
    ))
}

#[cfg(any(target_os = "macos", target_os = "windows", target_os = "linux"))]
fn read_system_secret(account: &str) -> Result<Option<String>> {
    #[cfg(any(all(test, feature = "cloud-integration"), feature = "relay-dev"))]
    if let Some(preview) = PREVIEW_CREDENTIALS.get() {
        let preview = preview
            .lock()
            .map_err(|_| anyhow!("Preview credential store unavailable"))?;
        return Ok(preview.get(account).cloned());
    }
    match system_entry(account)?.get_password() {
        Ok(secret) => Ok(Some(secret)),
        Err(keyring::Error::NoEntry) => Ok(None),
        Err(error) => Err(anyhow!("read system credential vault {account}: {error}")),
    }
}

#[cfg(not(any(target_os = "macos", target_os = "windows", target_os = "linux")))]
fn read_system_secret(_account: &str) -> Result<Option<String>> {
    Err(anyhow!(
        "system credential vault is not supported on this platform"
    ))
}

#[cfg(any(target_os = "macos", target_os = "windows", target_os = "linux"))]
fn delete_system_secret(account: &str) -> Result<()> {
    #[cfg(any(all(test, feature = "cloud-integration"), feature = "relay-dev"))]
    if let Some(preview) = PREVIEW_CREDENTIALS.get() {
        let mut preview = preview
            .lock()
            .map_err(|_| anyhow!("Preview credential store unavailable"))?;
        preview.remove(account);
        return Ok(());
    }
    match system_entry(account)?.delete_credential() {
        Ok(()) | Err(keyring::Error::NoEntry) => Ok(()),
        Err(error) => Err(anyhow!("delete system credential vault {account}: {error}")),
    }
}

#[cfg(not(any(target_os = "macos", target_os = "windows", target_os = "linux")))]
fn delete_system_secret(_account: &str) -> Result<()> {
    Err(anyhow!(
        "system credential vault is not supported on this platform"
    ))
}

fn current_credential_timestamp() -> String {
    chrono::Utc::now().to_rfc3339_opts(SecondsFormat::Secs, true)
}

fn encode_stored_credential(secret: &str, updated_at: &str) -> Result<String> {
    serde_json::to_string(&StoredCredentialPayload {
        version: STORED_CREDENTIAL_VERSION,
        secret_kind: "apiKey".to_string(),
        value: secret.to_string(),
        updated_at: updated_at.to_string(),
    })
    .context("serialize credential payload")
}

fn decode_stored_credential(stored: &str) -> Result<StoredCredential> {
    match serde_json::from_str::<StoredCredentialPayload>(stored) {
        Ok(payload) if payload.version == STORED_CREDENTIAL_VERSION => Ok(StoredCredential {
            value: payload.value,
            updated_at: Some(payload.updated_at),
        }),
        _ => Ok(StoredCredential {
            value: stored.to_string(),
            updated_at: None,
        }),
    }
}

pub fn resolve_config_secret<V: CredentialSecretReader>(
    legacy_secret: &str,
    namespace: &str,
    provider: &str,
    vault: &V,
) -> Result<String> {
    if !legacy_secret.trim().is_empty() {
        return Ok(legacy_secret.to_string());
    }
    Ok(vault.get_secret(namespace, provider)?.unwrap_or_default())
}

/// Keychain account for the active speech preset's API key.
pub fn stt_credential_provider(config: &AppConfig) -> &str {
    &config.active_speech_preset().id
}

/// Keychain account for the active AI preset's API key.
pub fn llm_credential_provider(config: &AppConfig) -> &str {
    &config.active_ai_preset().id
}

/// API key of the active speech preset, or an empty string when none is stored.
pub fn resolve_stt_config_secret<V: CredentialSecretReader>(
    config: &AppConfig,
    vault: &V,
) -> Result<String> {
    Ok(vault
        .get_secret("stt", stt_credential_provider(config))?
        .unwrap_or_default())
}

/// API key of the active AI preset, or an empty string when none is stored.
pub fn resolve_llm_config_secret<V: CredentialSecretReader>(
    config: &AppConfig,
    vault: &V,
) -> Result<String> {
    Ok(vault
        .get_secret("llm", llm_credential_provider(config))?
        .unwrap_or_default())
}

/// API key of one AI preset (plan `translation-language-presets`: a translation language can use
/// another preset than AI polish), or an empty string when none is stored.
pub fn resolve_llm_preset_secret<V: CredentialSecretReader>(
    preset_id: &str,
    vault: &V,
) -> Result<String> {
    Ok(vault.get_secret("llm", preset_id)?.unwrap_or_default())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[cfg(feature = "cloud-integration")]
    use std::sync::Arc;
    use std::sync::Mutex;

    #[derive(Default)]
    struct MemoryVault {
        records: Mutex<Vec<(String, String, String)>>,
    }

    impl CredentialVault for MemoryVault {
        fn set_secret(&self, namespace: &str, provider: &str, secret: &str) -> Result<()> {
            self.records.lock().unwrap().push((
                namespace.to_string(),
                provider.to_string(),
                secret.to_string(),
            ));
            Ok(())
        }
    }

    impl CredentialSecretReader for MemoryVault {
        fn get_secret(&self, namespace: &str, provider: &str) -> Result<Option<String>> {
            Ok(self
                .records
                .lock()
                .unwrap()
                .iter()
                .rev()
                .find(|(record_namespace, record_provider, _)| {
                    record_namespace == namespace && record_provider == provider
                })
                .map(|(_, _, secret)| secret.clone()))
        }
    }

    #[test]
    fn resolves_missing_config_secret_from_vault() {
        struct ReadVault;

        impl CredentialSecretReader for ReadVault {
            fn get_secret(&self, namespace: &str, provider: &str) -> Result<Option<String>> {
                assert_eq!(namespace, "llm");
                assert_eq!(provider, "openai");
                Ok(Some("vault-secret".to_string()))
            }
        }

        let secret = resolve_config_secret("", "llm", "openai", &ReadVault).unwrap();

        assert_eq!(secret, "vault-secret");
    }

    #[test]
    fn resolves_in_memory_secret_before_vault() {
        struct PanicVault;

        impl CredentialSecretReader for PanicVault {
            fn get_secret(&self, _namespace: &str, _provider: &str) -> Result<Option<String>> {
                panic!("vault should not be read when legacy secret is present");
            }
        }

        let secret = resolve_config_secret("typed-secret", "llm", "openai", &PanicVault).unwrap();

        assert_eq!(secret, "typed-secret");
    }

    #[test]
    fn stored_credential_payload_round_trips_secret_and_metadata() {
        let stored = encode_stored_credential("vault-secret", "2026-07-06T00:00:00Z").unwrap();

        assert_ne!(stored, "vault-secret");

        let decoded = decode_stored_credential(&stored).unwrap();

        assert_eq!(decoded.value, "vault-secret");
        assert_eq!(decoded.updated_at.as_deref(), Some("2026-07-06T00:00:00Z"));
    }

    #[test]
    fn stored_credential_decoder_preserves_legacy_plaintext_secret() {
        let decoded = decode_stored_credential("legacy-secret").unwrap();

        assert_eq!(decoded.value, "legacy-secret");
        assert_eq!(decoded.updated_at, None);
    }

    #[test]
    fn resolves_stt_secret_from_active_speech_preset() {
        let mut config = AppConfig::default();
        let mut second = config.speech_presets[0].clone();
        second.id = "second".to_string();
        config.speech_presets.push(second);
        config.active_speech_preset_id = "second".to_string();
        let vault = MemoryVault::default();
        vault.set_secret("stt", "second", "second-secret").unwrap();

        assert_eq!(stt_credential_provider(&config), "second");
        assert_eq!(
            resolve_stt_config_secret(&config, &vault).unwrap(),
            "second-secret"
        );
    }

    #[test]
    fn resolves_llm_secret_from_active_ai_preset() {
        let config = AppConfig::default();
        let vault = MemoryVault::default();
        vault
            .set_secret("llm", crate::storage::BUILTIN_AI_PRESET_ID, "llm-secret")
            .unwrap();

        assert_eq!(
            llm_credential_provider(&config),
            crate::storage::BUILTIN_AI_PRESET_ID
        );
        assert_eq!(
            resolve_llm_config_secret(&config, &vault).unwrap(),
            "llm-secret"
        );
    }

    #[test]
    fn missing_secret_resolves_to_empty_key() {
        let config = AppConfig::default();
        let vault = MemoryVault::default();

        assert_eq!(resolve_stt_config_secret(&config, &vault).unwrap(), "");
        assert_eq!(resolve_llm_config_secret(&config, &vault).unwrap(), "");
    }

    #[test]
    fn service_name_isolates_relay_dev_from_release_credentials() {
        #[cfg(feature = "relay-dev")]
        {
            assert_eq!(SERVICE_NAME, "Munia Dev Relay");
            assert_ne!(SERVICE_NAME, "Munia");
        }
        #[cfg(not(feature = "relay-dev"))]
        assert_eq!(SERVICE_NAME, crate::APP_NAME);
    }

    #[cfg(feature = "cloud-integration")]
    mod prompts {
        use super::*;
        use std::sync::atomic::{AtomicUsize, Ordering};
        use std::time::Duration;

        fn access() -> &'static CredentialAccess {
            Box::leak(Box::new(CredentialAccess::new(
                Duration::from_millis(20),
                Duration::from_millis(80),
            )))
        }

        /// Attempts whose first `slow` reads wait for a prompt that is then allowed or refused.
        async fn attempts(slow: usize, allow: bool) -> (Result<&'static str>, usize) {
            let access = access();
            let reads = Arc::new(AtomicUsize::new(0));
            let result = access
                .after_prompt(|| {
                    let reads = reads.clone();
                    access.run(move || {
                        if reads.fetch_add(1, Ordering::SeqCst) < slow {
                            std::thread::sleep(Duration::from_millis(400));
                            anyhow::ensure!(allow, "denied");
                        }
                        Ok("session")
                    })
                })
                .await;
            (result, reads.load(Ordering::SeqCst))
        }

        #[tokio::test]
        async fn an_allowed_prompt_repeats_the_attempt() {
            let (result, reads) = attempts(1, true).await;
            assert_eq!(result.unwrap(), "session");
            assert_eq!(reads, 2);
        }

        #[tokio::test]
        async fn a_refused_prompt_is_not_repeated() {
            let (result, reads) = attempts(1, false).await;
            assert!(result.unwrap_err().is::<CredentialPending>());
            assert_eq!(reads, 1);
        }

        #[tokio::test]
        async fn prompts_cannot_repeat_forever() {
            let (result, reads) = attempts(usize::MAX, true).await;
            assert!(result.unwrap_err().is::<CredentialPending>());
            assert_eq!(reads, CredentialAccess::ATTEMPTS);
        }

        #[tokio::test]
        async fn other_errors_are_not_repeated() {
            let access = access();
            let mut calls = 0;
            let result: Result<()> = access
                .after_prompt(|| {
                    calls += 1;
                    async { Err(anyhow!("offline")) }
                })
                .await;
            assert_eq!(result.unwrap_err().to_string(), "offline");
            assert_eq!(calls, 1);
        }

        #[tokio::test]
        async fn a_read_behind_an_open_prompt_waits_for_it() {
            let access = access();
            let prompt = tokio::spawn(access.run(|| {
                std::thread::sleep(Duration::from_millis(400));
                Ok(())
            }));
            tokio::time::sleep(Duration::from_millis(30)).await;
            let blocked = access.run(|| Ok("early")).await;
            assert!(blocked.unwrap_err().is::<CredentialPending>());
            let read = access.after_prompt(|| access.run(|| Ok("late"))).await;
            assert_eq!(read.unwrap(), "late");
            assert!(prompt.await.unwrap().is_err());
        }
    }
}
