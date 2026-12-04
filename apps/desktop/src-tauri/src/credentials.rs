use anyhow::{anyhow, Context, Result};
use chrono::SecondsFormat;
use serde::{Deserialize, Serialize};

use crate::storage::AppConfig;

/// The Keychain service the keys are stored under. The development build (`dev-build` feature)
/// keeps its own, so testing never reads or changes the release app's keys.
#[cfg(all(target_os = "windows", not(feature = "relay-dev")))]
const SERVICE_NAME: &str = crate::APP_NAME;
#[cfg(all(not(target_os = "windows"), not(feature = "dev-build")))]
const SERVICE_NAME: &str = "OraType";
#[cfg(all(
    not(target_os = "windows"),
    feature = "dev-build",
    not(feature = "relay-dev")
))]
const SERVICE_NAME: &str = "OraType Dev";
#[cfg(feature = "relay-dev")]
const SERVICE_NAME: &str = "Munia Dev Relay";
/// Plan `rename-oratype`: where Typelite (before 1.2.0) kept the keys. A key missing under
/// [`SERVICE_NAME`] is read from here once and copied across. macOS may ask once to let OraType
/// use the old item, because a different app (Typelite) created it.
#[cfg(all(
    any(target_os = "macos", target_os = "linux"),
    not(feature = "dev-build")
))]
const LEGACY_SERVICE_NAME: &str = "Typelite";
#[cfg(all(
    any(target_os = "macos", target_os = "linux"),
    feature = "dev-build",
    not(feature = "relay-dev")
))]
const LEGACY_SERVICE_NAME: &str = "Typelite Dev";
#[cfg(all(any(target_os = "macos", target_os = "linux"), feature = "relay-dev"))]
const LEGACY_SERVICE_NAME: &str = SERVICE_NAME;
const API_KEY_ACCOUNT_SUFFIX: &str = "api_key";
const STORED_CREDENTIAL_VERSION: u8 = 1;

#[cfg(all(feature = "relay-dev", debug_assertions))]
static PREVIEW_CREDENTIALS: std::sync::OnceLock<
    std::sync::Mutex<std::collections::HashMap<String, String>>,
> = std::sync::OnceLock::new();

#[cfg(all(feature = "relay-dev", debug_assertions))]
pub(crate) fn isolate_preview_credentials() {
    PREVIEW_CREDENTIALS.get_or_init(Default::default);
}

#[cfg(feature = "relay-dev")]
pub(crate) async fn relay_credential<T: Send + 'static>(
    operation: impl FnOnce() -> Result<T> + Send + 'static,
) -> Result<T> {
    static ACCESS: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());
    const HINT: &str =
        "Waiting for credential access. Check for a system permission prompt, then try again.";
    let permit = tokio::time::timeout(std::time::Duration::from_secs(1), ACCESS.lock())
        .await
        .map_err(|_| anyhow!(HINT))?;
    tokio::time::timeout(
        std::time::Duration::from_secs(4),
        tokio::task::spawn_blocking(move || {
            let _permit = permit;
            operation()
        }),
    )
    .await
    .map_err(|_| anyhow!(HINT))??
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

#[cfg(any(target_os = "macos", target_os = "linux"))]
fn legacy_entry(account: &str) -> Result<keyring::Entry> {
    keyring::Entry::new(LEGACY_SERVICE_NAME, account).context("open system credential vault")
}

#[cfg(any(target_os = "macos", target_os = "windows", target_os = "linux"))]
fn write_system_secret(account: &str, secret: &str) -> Result<()> {
    #[cfg(all(feature = "relay-dev", debug_assertions))]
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
    #[cfg(all(feature = "relay-dev", debug_assertions))]
    if let Some(preview) = PREVIEW_CREDENTIALS.get() {
        let preview = preview
            .lock()
            .map_err(|_| anyhow!("Preview credential store unavailable"))?;
        return Ok(preview.get(account).cloned());
    }
    match system_entry(account)?.get_password() {
        Ok(secret) => Ok(Some(secret)),
        #[cfg(any(target_os = "macos", target_os = "linux"))]
        Err(keyring::Error::NoEntry) => read_legacy_secret(account),
        #[cfg(target_os = "windows")]
        Err(keyring::Error::NoEntry) => Ok(None),
        Err(error) => Err(anyhow!("read system credential vault {account}: {error}")),
    }
}

/// A key saved by Typelite: copied under the new service name, so it is read from there next
/// time. The old item stays (deleting it could ask again); removing the key removes both.
#[cfg(any(target_os = "macos", target_os = "linux"))]
fn read_legacy_secret(account: &str) -> Result<Option<String>> {
    let Ok(secret) = legacy_entry(account)?.get_password() else {
        return Ok(None);
    };
    match write_system_secret(account, &secret) {
        Ok(()) => tracing::info!("Credentials: moved a key saved by Typelite to OraType"),
        Err(error) => {
            tracing::warn!("Credentials: could not move a key saved by Typelite: {error}")
        }
    }
    Ok(Some(secret))
}

#[cfg(not(any(target_os = "macos", target_os = "windows", target_os = "linux")))]
fn read_system_secret(_account: &str) -> Result<Option<String>> {
    Err(anyhow!(
        "system credential vault is not supported on this platform"
    ))
}

#[cfg(any(target_os = "macos", target_os = "windows", target_os = "linux"))]
fn delete_system_secret(account: &str) -> Result<()> {
    #[cfg(all(feature = "relay-dev", debug_assertions))]
    if let Some(preview) = PREVIEW_CREDENTIALS.get() {
        let mut preview = preview
            .lock()
            .map_err(|_| anyhow!("Preview credential store unavailable"))?;
        preview.remove(account);
        return Ok(());
    }
    // A removed key must not come back from Typelite's copy.
    #[cfg(any(target_os = "macos", target_os = "linux"))]
    if let Ok(legacy) = legacy_entry(account) {
        let _ = legacy.delete_credential();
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
            assert_ne!(SERVICE_NAME, "OraType");
        }
        #[cfg(all(target_os = "windows", not(feature = "relay-dev")))]
        assert_eq!(SERVICE_NAME, crate::APP_NAME);
        #[cfg(all(not(target_os = "windows"), not(feature = "dev-build")))]
        assert_eq!(SERVICE_NAME, "OraType");
        #[cfg(all(
            not(target_os = "windows"),
            feature = "dev-build",
            not(feature = "relay-dev")
        ))]
        assert_eq!(SERVICE_NAME, "OraType Dev");
    }
}
