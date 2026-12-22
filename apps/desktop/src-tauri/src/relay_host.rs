pub mod account;
#[cfg(all(test, feature = "relay-dev", debug_assertions))]
mod cloud_test;
mod google;
mod pairing;
mod tailscale;
use tailscale::Tailnet;

use std::{
    collections::{HashMap, HashSet},
    fs,
    io::{self, Write},
    net::{SocketAddr, SocketAddrV4},
    path::{Path, PathBuf},
    sync::{Arc, RwLock},
    time::Duration,
};

use anyhow::{anyhow, ensure, Context, Result};
use koel_connect::short_pairing::{Code, Listener, Offer};
use koel_connect::{ApprovedClients, EndpointId, HandlerError, Host, Node, SecretKey, Transport};
use serde::{Deserialize, Serialize};
use tauri::{Emitter, Manager};
use tokio::sync::Mutex;

use crate::{
    credentials::{resolve_stt_config_secret, SystemCredentialVault},
    relay_health::{self, Checks},
    relay_models::{self, Capabilities, Failure, ModelBudget, TextReply},
    relay_wav::{read_identity, speech_request, SAMPLE_RATE},
    storage::{AppConfig, ConfigManager, SpeechPreset, SpeechProviderKind},
    stt::{
        builtin::{BuiltinConfig, BuiltinProvider},
        llama_asr::{self, LlamaAsrConfig, LlamaAsrProvider},
        silence::{log_decision, NoSpeechGuard, SpeechProfile},
        vocabulary::Term,
        whisper_compat::{WhisperCompatConfig, WhisperCompatProvider},
        SttConfig, SttProvider,
    },
    timing::UploadProbe,
};

pub const BUNDLE_ID: &str = env!("MUNIA_BUNDLE_ID");

/// Only debug Relay Dev allows a suffix for an isolated preview.
pub fn matches_bundle_id(identifier: &str) -> bool {
    identifier == BUNDLE_ID
        || (cfg!(all(feature = "relay-dev", debug_assertions))
            && identifier
                .strip_prefix(BUNDLE_ID)
                .and_then(|rest| rest.strip_prefix('.'))
                .is_some_and(|suffix| !suffix.is_empty()))
}

const SPEECH_SETUP_REQUIRED: &str = "Set up a Speech preset before hosting";
const MODEL_RELOAD_DEBOUNCE: Duration = Duration::from_millis(1500);
const CHUNK_JOB_LIMIT: usize = 2;
// Android sends a small keepalive each minute. Allow for delayed ticks during
// screen-off grace or Doze before severing an otherwise admitted Cloud session.
const CLOUD_SESSION_IDLE_TIMEOUT: Duration = Duration::from_secs(12 * 60);
const SPEECH_HTTP_TIMEOUT: Duration = Duration::from_secs(90);
const SPEECH_JOB_TIMEOUT: Duration = Duration::from_secs(100);
const _: () = assert!(
    SPEECH_HTTP_TIMEOUT.as_secs() < SPEECH_JOB_TIMEOUT.as_secs()
        && CHUNK_JOB_LIMIT as u64 * SPEECH_JOB_TIMEOUT.as_secs()
            < koel_connect::HANDLER_TIMEOUT.as_secs()
        && koel_connect::HANDLER_TIMEOUT.as_secs() < koel_connect::REQUEST_TIMEOUT.as_secs()
);

#[derive(Clone, Deserialize, Serialize)]
struct DeviceMetadata {
    device_name: Option<String>,
    platform: Option<String>,
    approved_at: i64,
}

#[derive(Clone, Default, Deserialize, Serialize)]
#[serde(default, deny_unknown_fields)]
struct Settings {
    enabled: Option<bool>,
    allow_tailscale: Option<bool>,
    bind: Option<SocketAddr>,
    identity: Option<PathBuf>,
    #[serde(skip_serializing)]
    allowed_client: Option<EndpointId>,
    allowed_clients: HashSet<EndpointId>,
    device_metadata: HashMap<EndpointId, DeviceMetadata>,
    account: Option<account::Registration>,
    speech_preset_id: Option<String>,
}

impl Settings {
    fn load(path: &Path) -> Result<Self> {
        let bytes = match fs::read(path) {
            Ok(bytes) => bytes,
            Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(Self::default()),
            Err(error) => return Err(error.into()),
        };
        let mut settings: Self = serde_json::from_slice(&bytes)?;
        // The Xperia POC had one approved client and always started on launch.
        if let Some(client) = settings.allowed_client.take() {
            settings.allowed_clients.insert(client);
            settings.enabled.get_or_insert(true);
        }
        Ok(settings)
    }

    fn save(&self, path: &Path) -> Result<()> {
        let mut file =
            tempfile::NamedTempFile::new_in(path.parent().context("settings directory")?)?;
        serde_json::to_writer_pretty(&mut file, self)?;
        file.as_file().sync_all()?;
        file.persist(path)?;
        Ok(())
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Status {
    enabled: bool,
    running: bool,
    tailscale: Option<Tailnet>,
    allow_tailscale: bool,
    error: Option<String>,
    bind: Option<SocketAddr>,
    suggested_bind: Option<SocketAddr>,
    models: Option<Capabilities>,
    approved_devices: Vec<ApprovedDevice>,
    pairing_config: Option<String>,
    pairing_expires_in_ms: Option<u64>,
    pairing_expired: bool,
    short_code: Option<String>,
    short_port: Option<u16>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ApprovedDevice {
    endpoint_id: String,
    device_name: Option<String>,
    platform: Option<String>,
    approved_at: Option<i64>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ConnectionConfig {
    version: u8,
    transport: &'static str,
    locator: SocketAddr,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    extra_locators: Vec<SocketAddr>,
    host_endpoint_id: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct PairingConfig<'a> {
    version: u8,
    transport: &'static str,
    locator: SocketAddr,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    extra_locators: Vec<SocketAddr>,
    host_endpoint_id: String,
    pairing_token: String,
    host_name: &'a str,
}

struct Runtime {
    settings: Settings,
    tailscale: tokio::sync::watch::Sender<Option<Tailnet>>,
    admitted: ApprovedClients,
    models: Arc<ModelBudget>,
    model_config: Option<(AppConfig, Arc<Checks>)>,
    app: Option<tauri::AppHandle>,
    pairing: Arc<pairing::Pairing>,
    short_listener: Option<(Code, Listener)>,
    readable: bool,
    host: Option<Host>,
    cloud: Option<account::CloudHost>,
    last_path: tokio::sync::watch::Sender<Option<account::PresencePath>>,
    cloud_warning: Option<String>,
    account_save_pending: bool,
    account_sync: account::AccountSync,
    error: Option<String>,
}

impl Runtime {
    fn tailnet(&self) -> Option<Tailnet> {
        self.tailscale
            .borrow()
            .clone()
            .filter(|_| self.settings.allow_tailscale.unwrap_or(true))
    }

    fn extra_locators(&self, primary: SocketAddr) -> Vec<SocketAddr> {
        self.tailnet()
            .map(|net| SocketAddr::new(net.ip.into(), primary.port()))
            .into_iter()
            .collect()
    }

    fn status(&self) -> Status {
        let mut approved_devices: Vec<_> = self
            .settings
            .allowed_clients
            .iter()
            .map(|id| {
                let metadata = self.settings.device_metadata.get(id);
                ApprovedDevice {
                    endpoint_id: id.to_string(),
                    device_name: metadata.and_then(|m| m.device_name.clone()),
                    platform: metadata.and_then(|m| m.platform.clone()),
                    approved_at: metadata.map(|m| m.approved_at),
                }
            })
            .collect();
        approved_devices.sort_unstable_by(|a, b| {
            b.approved_at
                .cmp(&a.approved_at)
                .then_with(|| a.endpoint_id.cmp(&b.endpoint_id))
        });
        let offer = self
            .host
            .as_ref()
            .zip(self.settings.bind)
            .and_then(|(host, locator)| {
                let (pairing_token, remaining) = self.pairing.offer()?;
                let config = serde_json::to_string(&PairingConfig {
                    version: 2,
                    transport: "lan",
                    locator,
                    extra_locators: self.extra_locators(locator),
                    host_endpoint_id: host.addr().id.to_string(),
                    pairing_token,
                    host_name: &self.pairing.host_name,
                })
                .ok()?;
                Some((config, remaining))
            });
        let (pairing_config, pairing_expires_in_ms) = offer
            .map_or((None, None), |(config, remaining)| {
                (Some(config), Some(remaining))
            });
        Status {
            enabled: self.settings.enabled == Some(true),
            running: self.host.is_some(),
            tailscale: self.tailscale.borrow().clone(),
            allow_tailscale: self.tailnet().is_some(),
            error: self.error.clone(),
            bind: self.settings.bind,
            suggested_bind: suggested_lan_socket(self.settings.bind),
            models: self
                .model_config
                .as_ref()
                .map(|(_, checks)| checks.capabilities()),
            approved_devices,
            short_code: pairing_config
                .as_ref()
                .and(self.short_listener.as_ref())
                .map(|(code, _)| code.grouped()),
            short_port: pairing_config
                .as_ref()
                .and(self.short_listener.as_ref())
                .map(|(_, listener)| listener.port),
            pairing_config,
            pairing_expires_in_ms,
            pairing_expired: self.host.is_some() && self.pairing.has_expired_offer(),
        }
    }

    async fn stop_offer(&mut self) {
        self.pairing.clear();
        if let Some((_, listener)) = self.short_listener.take() {
            listener.close().await;
        }
    }

    async fn generate_offer(&mut self) -> Result<()> {
        self.stop_offer().await;
        let host = self
            .host
            .as_ref()
            .context("Start hosting before pairing")?
            .addr()
            .id;
        let main = self.settings.bind.context("Choose a device address")?;
        let mut bind = listener_address(main, self.tailnet().is_some())?;
        bind.set_port(0);
        let code = Code::generate();
        let pairing = self.pairing.clone();
        self.pairing.refresh();
        let (generation, deadline) = pairing
            .current_token()
            .context("Could not generate a pairing code")?;
        let listener = Listener::bind(&code, bind, deadline, move || {
            let (token, _) = pairing.current_token()?;
            (token == generation).then(|| Offer {
                host,
                port: main.port(),
                token,
                name: pairing.host_name.clone(),
            })
        })
        .await;
        match listener {
            Ok(listener) => self.short_listener = Some((code, listener)),
            Err(error) => {
                self.pairing.clear();
                return Err(error.into());
            }
        }
        Ok(())
    }

    async fn stop(&mut self, cause: &str) -> Result<()> {
        self.stop_offer().await;
        self.model_config = None;
        let cloud_result = match self.cloud.take() {
            Some(cloud) => cloud.shutdown(cause).await,
            None => Ok(()),
        };
        let lan_result = match self.host.take() {
            Some(host) => {
                let result = host.shutdown().await;
                if result.is_ok() {
                    tracing::info!(listener = "lan", cause, "Relay host stopped");
                } else {
                    tracing::warn!(listener = "lan", cause, "Relay host shutdown failed");
                }
                result.map_err(|_| anyhow!("Could not shut down the Relay Host"))
            }
            None => Ok(()),
        };
        cloud_result?;
        lan_result
    }

    async fn reload_models(&mut self, data_dir: &Path, config: &AppConfig) {
        if self.settings.enabled != Some(true) {
            return;
        }
        if let Err(error) = self.stop("model_reload").await {
            self.error = Some(error.to_string());
            return;
        }
        self.start(data_dir, config, "model_reload").await;
    }

    fn start_failed(&mut self, cause: &str, stage: &str, error: String) {
        tracing::warn!(listener = "lan", cause, stage, "Relay host start failed");
        self.error = Some(error);
    }

    async fn start(&mut self, data_dir: &Path, config: &AppConfig, cause: &str) {
        if !relay_speech_preset_ready(config.active_speech_preset()) {
            self.start_failed(cause, "speech_not_ready", SPEECH_SETUP_REQUIRED.into());
            return;
        }
        let checks = Checks::new(config, self.app.clone());
        let host = bind_host(
            data_dir,
            &self.settings,
            self.tailnet().is_some(),
            self.tailscale.subscribe(),
            config,
            self.admitted.clone(),
            self.models.clone(),
            checks.clone(),
            self.pairing.clone(),
            self.last_path.clone(),
            None,
            None,
        )
        .await;
        // The account relay can still bind when the local UDP listener cannot.
        self.model_config = Some((config.clone(), checks));
        match host {
            Ok(host) => {
                self.host = Some(host);
                self.error = None;
                tracing::info!(listener = "lan", cause, "Relay host started");
            }
            Err(error) => self.start_failed(cause, "prepare_listener", error.to_string()),
        }
    }
}

pub struct RelayHost {
    data_dir: PathBuf,
    settings_file: PathBuf,
    pub(crate) config_transition: Mutex<()>,
    account_lock: Mutex<()>,
    account_admissions: Arc<std::sync::Mutex<account::AuthorizationCache>>,
    runtime: Mutex<Runtime>,
}

impl RelayHost {
    fn new(data_dir: PathBuf, app: Option<tauri::AppHandle>) -> Self {
        let settings_file = data_dir.join("relay-host.json");
        let loaded = Settings::load(&settings_file);
        let readable = loaded.is_ok();
        let settings = loaded.unwrap_or_default();
        let admitted = Arc::new(RwLock::new(settings.allowed_clients.clone()));
        let signed_out = settings
            .account
            .as_ref()
            .is_some_and(|account| account.suspended);
        Self {
            data_dir,
            settings_file,
            config_transition: Mutex::new(()),
            account_lock: Mutex::new(()),
            account_admissions: Arc::new(std::sync::Mutex::default()),
            runtime: Mutex::new(Runtime {
                settings,
                tailscale: tokio::sync::watch::channel(None).0,
                admitted,
                models: Arc::new(ModelBudget::new()),
                model_config: None,
                app: app.clone(),
                pairing: Arc::new(pairing::Pairing::new(app)),
                short_listener: None,
                readable,
                host: None,
                cloud: None,
                last_path: tokio::sync::watch::channel(None).0,
                cloud_warning: signed_out.then(|| "Sign in again".to_owned()),
                account_save_pending: false,
                account_sync: account::AccountSync::default(),
                error: (!readable).then(|| "Could not read the saved Relay settings".to_string()),
            }),
        }
    }

    pub(crate) async fn is_hosting(&self) -> bool {
        self.runtime.lock().await.settings.enabled == Some(true)
    }

    async fn set_enabled(
        &self,
        enable: bool,
        bind: String,
        config: impl std::future::Future<Output = Result<AppConfig, String>>,
    ) -> Result<Status> {
        let mut runtime = self.runtime.lock().await;
        ensure!(runtime.readable, "Could not read the saved Relay settings");
        if enable && runtime.host.is_some() {
            return Ok(runtime.status());
        }

        let mut next = runtime.settings.clone();
        next.enabled = Some(enable);
        if enable {
            next.bind = Some(parse_lan_socket(&bind)?);
            // Commit the user preference before touching the model store, the vault or the socket.
            next.save(&self.settings_file)
                .map_err(|_| anyhow!("Could not save the Relay settings"))?;
            runtime.settings = next;
            tracing::info!(
                enabled = true,
                cause = "user_toggle",
                "Saved Relay hosting preference"
            );
            match config.await {
                Ok(config) => {
                    runtime.start(&self.data_dir, &config, "user_toggle").await;
                    if runtime.host.is_some() {
                        runtime.error = runtime.generate_offer().await.err().map(|e| e.to_string());
                    }
                }
                Err(error) => runtime.start_failed("user_toggle", "speech_settings", error),
            }
        } else {
            let saved = next.save(&self.settings_file);
            if saved.is_ok() {
                tracing::info!(
                    enabled = false,
                    cause = "user_toggle",
                    "Saved Relay hosting preference"
                );
            }
            runtime.settings = next;
            let stopped = runtime.stop("user_toggle").await;
            runtime.error = if saved.is_err() {
                Some("Relay stopped, but its Off preference could not be saved".to_string())
            } else {
                stopped.err().map(|error| error.to_string())
            };
        }
        Ok(runtime.status())
    }

    fn approve(
        &self,
        runtime: &mut Runtime,
        client: EndpointId,
        identity: Option<(String, String)>,
    ) -> Result<()> {
        ensure!(runtime.readable, "Could not read the saved Relay settings");
        let mut next = runtime.settings.clone();
        let newly_approved = next.allowed_clients.insert(client);
        if newly_approved || identity.is_some() {
            let (device_name, platform) = identity.map_or((None, None), |(name, platform)| {
                (Some(name), Some(platform))
            });
            next.device_metadata.insert(
                client,
                DeviceMetadata {
                    device_name,
                    platform,
                    approved_at: chrono::Utc::now().timestamp(),
                },
            );
            next.save(&self.settings_file)
                .map_err(|_| anyhow!("Could not save the approved device"))?;
            runtime.admitted.write().unwrap().insert(client);
            runtime.settings = next;
        }
        Ok(())
    }

    fn remove(&self, runtime: &mut Runtime, client: EndpointId) -> Result<()> {
        ensure!(runtime.readable, "Could not read the saved Relay settings");
        let mut next = runtime.settings.clone();
        if next.allowed_clients.remove(&client) {
            next.device_metadata.remove(&client);
            next.save(&self.settings_file)
                .map_err(|_| anyhow!("Could not remove the approved device"))?;
            runtime.admitted.write().unwrap().remove(&client);
            runtime.settings = next;
        }
        Ok(())
    }
}

pub async fn init(app: &tauri::AppHandle, data_dir: PathBuf, config: &AppConfig) {
    #[cfg(any(feature = "relay-dev-logs", feature = "cloud-staging"))]
    crate::relay_account_http::start_hourly_diagnostics();
    let relay = RelayHost::new(data_dir, Some(app.clone()));
    let manager = app.state::<ConfigManager>();
    let changes = manager.subscribe_hosted_models();
    {
        let mut runtime = relay.runtime.lock().await;
        runtime.tailscale.send_replace(tailscale::detect().await);
        if runtime.settings.enabled == Some(true) {
            runtime.settings.bind =
                suggested_lan_socket(runtime.settings.bind).or(runtime.settings.bind);
            manager.set_host_models_locked(true);
            match prepare_host_config(app, &manager, config.clone()) {
                Ok(config) => runtime.start(&relay.data_dir, &config, "startup").await,
                Err(error) => runtime.start_failed("startup", "speech_settings", error),
            }
            manager.finish_host_models_transition(true);
        }
    }
    app.manage(relay);
    watch_hosted_models(app.clone(), changes);
    account::sync_at_start(app.clone());
    let app = app.clone();
    tauri::async_runtime::spawn(async move {
        loop {
            tokio::time::sleep(Duration::from_secs(30)).await;
            let relay = app.state::<RelayHost>();
            if relay.runtime.lock().await.settings.enabled == Some(true) {
                refresh_network(&app).await;
            }
        }
    });
}

fn watch_hosted_models(app: tauri::AppHandle, mut changes: tokio::sync::watch::Receiver<()>) {
    tauri::async_runtime::spawn(async move {
        while changes.changed().await.is_ok() {
            // Give consecutive saves and the credential/verification writes time to settle.
            loop {
                match tokio::time::timeout(MODEL_RELOAD_DEBOUNCE, changes.changed()).await {
                    Ok(Ok(())) => continue,
                    Ok(Err(_)) => return,
                    Err(_) => break,
                }
            }
            let relay = app.state::<RelayHost>();
            {
                let _transition = relay.config_transition.lock().await;
                let mut runtime = relay.runtime.lock().await;
                if runtime.settings.enabled != Some(true) {
                    continue;
                }
                let manager = app.state::<ConfigManager>();
                manager.set_host_models_locked(true);
                // One snapshot includes writes received while waiting for the transition lock.
                changes.borrow_and_update();
                match load_host_config(&app, &manager).await {
                    Ok(config) => runtime.reload_models(&relay.data_dir, &config).await,
                    Err(error) => runtime.start_failed("model_reload", "speech_settings", error),
                }
                manager.finish_host_models_transition(true);
            }
            let _ = app.emit("relay-pairing-changed", ());
            {
                let app = app.clone();
                tauri::async_runtime::spawn(async move {
                    let _ = account::refresh_role(&app).await;
                });
            }
        }
    });
}

pub fn stop(app: &tauri::AppHandle) {
    if let Some(relay) = app.try_state::<RelayHost>() {
        tauri::async_runtime::block_on(async {
            let _ = relay.runtime.lock().await.stop("application_exit").await;
        });
    }
}

pub async fn refresh_network(app: &tauri::AppHandle) {
    let relay = app.state::<RelayHost>();
    let before = relay.runtime.lock().await.cloud.is_some();
    if update_tailnet(app, &relay, &app.state::<ConfigManager>(), None)
        .await
        .is_ok()
    {
        if before && relay.runtime.lock().await.cloud.is_none() {
            let _ = account::refresh_role(app).await;
        }
        let _ = app.emit("relay-pairing-changed", ());
    }
}

async fn update_tailnet(
    app: &tauri::AppHandle,
    relay: &RelayHost,
    manager: &ConfigManager,
    choice: Option<bool>,
) -> Result<Status, String> {
    let _transition = relay.config_transition.lock().await;
    let mut rt = relay.runtime.lock().await;
    let detected = tailscale::detect().await;
    manager.set_host_models_locked(rt.settings.enabled == Some(true));
    let result = apply_network(
        relay,
        &mut rt,
        detected,
        choice,
        load_host_config(app, manager),
    )
    .await;
    manager.finish_host_models_transition(rt.settings.enabled == Some(true));
    result
}

async fn apply_network(
    relay: &RelayHost,
    rt: &mut Runtime,
    detected: Option<Tailnet>,
    choice: Option<bool>,
    config: impl std::future::Future<Output = Result<AppConfig, String>>,
) -> Result<Status, String> {
    let previous = rt.tailnet().map(|network| network.ip);
    let next = detected
        .as_ref()
        .filter(|_| choice.or(rt.settings.allow_tailscale).unwrap_or(true))
        .map(|network| network.ip);
    let rebind = previous.is_some() != next.is_some();
    let restart = rt.settings.enabled == Some(true) && (rebind || rt.host.is_none());
    if let Some(choice) = choice {
        if !rt.readable {
            return Err("Could not read the saved Relay settings".into());
        }
        let mut next = rt.settings.clone();
        next.allow_tailscale = Some(choice);
        next.save(&relay.settings_file).map_err(|e| e.to_string())?;
        rt.settings = next;
    }
    rt.tailscale.send_replace(detected);
    if restart {
        let cause = if rebind { "network_rebind" } else { "retry" };
        if let Err(error) = rt.stop(cause).await {
            rt.error = Some(error.to_string());
        } else {
            match config.await {
                Ok(config) => rt.start(&relay.data_dir, &config, cause).await,
                Err(error) => rt.start_failed(cause, "speech_settings", error),
            }
        }
    } else if previous != next {
        // The wildcard listener can keep serving after an IP rotation, but an
        // existing offer may still point to the former address.
        rt.stop_offer().await;
    }
    Ok(rt.status())
}

#[tauri::command]
pub async fn refresh_relay_network(
    app: tauri::AppHandle,
    relay: tauri::State<'_, RelayHost>,
    config: tauri::State<'_, ConfigManager>,
    choice: Option<bool>,
) -> Result<Status, String> {
    let status = update_tailnet(&app, &relay, &config, choice).await?;
    if status.enabled {
        tauri::async_runtime::spawn(async move {
            let _ = account::refresh_role(&app).await;
        });
    }
    Ok(status)
}

#[tauri::command]
pub async fn relay_status(
    relay: tauri::State<'_, RelayHost>,
    check_models: Option<bool>,
) -> Result<Status, String> {
    if check_models.unwrap_or(false) {
        let checks = relay
            .runtime
            .lock()
            .await
            .model_config
            .as_ref()
            .map(|(_, checks)| checks.clone());
        if let Some(checks) = checks {
            checks
                .refresh(tokio::time::Instant::now() + relay_health::PROBE_BUDGET)
                .await;
        }
    }
    Ok(relay.runtime.lock().await.status())
}

async fn load_host_config(
    app: &tauri::AppHandle,
    manager: &ConfigManager,
) -> Result<AppConfig, String> {
    let config = manager
        .load()
        .await
        .map_err(|_| "Could not read Speech settings")?;
    prepare_host_config(app, manager, config)
}

fn prepare_host_config(
    app: &tauri::AppHandle,
    manager: &ConfigManager,
    mut config: AppConfig,
) -> Result<AppConfig, String> {
    if !config.active_speech_preset().is_relay() {
        return Ok(config);
    }
    config.restore_speech_preset_after_relay();
    if !relay_speech_preset_ready(config.active_speech_preset()) {
        let preset = config
            .speech_presets
            .iter()
            .filter(|preset| relay_speech_preset_ready(preset))
            .max_by_key(|preset| preset.verified_at)
            .ok_or(SPEECH_SETUP_REQUIRED)?;
        config.active_speech_preset_id = preset.id.clone();
    }
    // Finish switching away from the remote preset before any listener starts.
    let config = manager
        .finish_host_speech_transition(&config.active_speech_preset_id)
        .map_err(|error| format!("Could not save the local Speech preset: {error}"))?;
    let _ = app.emit(
        "config:patch",
        serde_json::json!({ "active_speech_preset_id": config.active_speech_preset_id }),
    );
    Ok(config)
}

#[tauri::command]
pub async fn set_relay_enabled(
    app: tauri::AppHandle,
    relay: tauri::State<'_, RelayHost>,
    config: tauri::State<'_, ConfigManager>,
    enabled: bool,
    bind: String,
) -> Result<Status, String> {
    let _transition = relay
        .config_transition
        .try_lock()
        .map_err(|_| "Finish the current model or host change before hosting")?;
    config.set_host_models_locked(true);
    let bind = if enabled && bind.is_empty() {
        suggested_lan_socket(None)
            .map(|socket| socket.to_string())
            .unwrap_or_default()
    } else {
        bind
    };
    let change = relay
        .set_enabled(enabled, bind, load_host_config(&app, &config))
        .await
        .map_err(|error| error.to_string());
    config.finish_host_models_transition(relay.is_hosting().await);
    let status = change?;
    let _ = app.emit("relay-pairing-changed", ());
    {
        if status.running {
            app.state::<crate::relay_client::RelayClient>()
                .clear_account_route()
                .await
                .map_err(|error| error.to_string())?;
        }
        let handle = app.clone();
        tauri::async_runtime::spawn(async move {
            let _ = account::refresh_role(&handle).await;
        });
    }
    Ok(status)
}

#[tauri::command]
pub async fn remove_relay_client(
    relay: tauri::State<'_, RelayHost>,
    endpoint_id: String,
) -> Result<Status, String> {
    let client = parse_endpoint_id(&endpoint_id).map_err(|error| error.to_string())?;
    let mut runtime = relay.runtime.lock().await;
    relay
        .remove(&mut runtime, client)
        .map_err(|error| error.to_string())?;
    Ok(runtime.status())
}

#[tauri::command]
pub async fn refresh_relay_pairing(relay: tauri::State<'_, RelayHost>) -> Result<Status, String> {
    let mut runtime = relay.runtime.lock().await;
    if runtime.host.is_some() {
        runtime.generate_offer().await.map_err(|e| e.to_string())?;
    }
    Ok(runtime.status())
}

#[tauri::command]
pub async fn stop_relay_pairing(relay: tauri::State<'_, RelayHost>) -> Result<Status, String> {
    let mut runtime = relay.runtime.lock().await;
    runtime.stop_offer().await;
    Ok(runtime.status())
}

#[tauri::command]
pub async fn relay_pairing_prompt(
    relay: tauri::State<'_, RelayHost>,
) -> Result<Option<pairing::Prompt>, String> {
    Ok(relay.runtime.lock().await.pairing.prompt())
}

#[tauri::command]
pub async fn decide_relay_pairing(
    relay: tauri::State<'_, RelayHost>,
    id: uuid::Uuid,
    allow: bool,
) -> Result<(), String> {
    let mut runtime = relay.runtime.lock().await;
    let pairing = runtime.pairing.clone();
    pairing
        .decide(id, allow, |peer, name, platform| {
            relay.approve(&mut runtime, peer, Some((name, platform)))
        })
        .map_err(|error| error.to_string())?;
    if allow {
        runtime.stop_offer().await;
    }
    Ok(())
}

fn parse_endpoint_id(value: &str) -> Result<EndpointId> {
    ensure!(
        value.len() == 64 && value.bytes().all(|b| b.is_ascii_hexdigit()),
        "Enter the device’s 64-character public Endpoint ID"
    );
    value
        .parse()
        .map_err(|_| anyhow!("Enter a valid public Endpoint ID"))
}

fn parse_lan_socket(value: &str) -> Result<SocketAddr> {
    let socket: SocketAddrV4 = value.trim().parse().map_err(|_| {
        anyhow!("Enter a Wi-Fi IPv4 address and UDP port, such as 192.168.1.20:42179")
    })?;
    ensure!(
        socket.ip().is_private() && socket.port() != 0,
        "Use a private Wi-Fi IPv4 address and a nonzero UDP port"
    );
    Ok(SocketAddr::V4(socket))
}

fn suggested_lan_socket(saved: Option<SocketAddr>) -> Option<SocketAddr> {
    // UDP connect asks the kernel which local address it would use. It sends no packet.
    let socket = std::net::UdpSocket::bind("0.0.0.0:0").ok()?;
    if let Some(saved) =
        saved.filter(|addr| std::net::UdpSocket::bind(SocketAddr::new(addr.ip(), 0)).is_ok())
    {
        return Some(saved);
    }
    socket.connect("192.0.2.1:9").ok()?;
    let mut addr = socket.local_addr().ok()?;
    addr.set_port(saved.map_or(42179, |addr| addr.port()));
    parse_lan_socket(&addr.to_string()).ok()
}

fn listener_address(primary: SocketAddr, wildcard: bool) -> Result<SocketAddr> {
    let primary = parse_lan_socket(&primary.to_string())?;
    Ok(if wildcard {
        SocketAddr::from(([0, 0, 0, 0], primary.port()))
    } else {
        primary
    })
}

fn load_or_create_identity(path: &Path) -> Result<SecretKey> {
    match fs::symlink_metadata(path) {
        Ok(_) => return read_identity(path),
        Err(error) if error.kind() == io::ErrorKind::NotFound => {}
        Err(error) => return Err(error.into()),
    }
    let key = SecretKey::generate();
    let mut file = tempfile::NamedTempFile::new_in(path.parent().context("identity directory")?)?;
    file.write_all(&key.to_bytes())?;
    file.as_file().sync_all()?;
    match file.persist_noclobber(path) {
        Ok(_) => Ok(key),
        Err(error) if error.error.kind() == io::ErrorKind::AlreadyExists => read_identity(path),
        Err(error) => Err(error.into()),
    }
}

use relay_models::dictionary::Dictionary;

enum Request<'a> {
    Keepalive,
    Locators,
    Speech(&'a [u8], Vec<Term>),
    Translate {
        text: String,
        target: String,
        dictionary: Dictionary,
    },
    Capabilities,
    InvalidDictionary,
    Polish(String, Dictionary),
    Chat(Vec<relay_models::Message>),
    Search {
        query: String,
        focus: Option<relay_models::Focus>,
        language: Option<String>,
    },
}

fn parse_request(payload: &[u8]) -> Result<Request<'_>, HandlerError> {
    if payload.starts_with(b"RIFF") {
        return speech_request(payload)
            .map(|(pcm, words)| Request::Speech(pcm, words))
            .ok_or(HandlerError);
    }
    #[derive(serde::Deserialize)]
    #[serde(deny_unknown_fields)]
    #[serde(tag = "kind", rename_all = "lowercase")]
    enum Message {
        Keepalive {
            v: u8,
        },
        Locators {
            v: u8,
        },
        Translate {
            v: u8,
            text: String,
            target: String,
            #[serde(default)]
            dictionary: Dictionary,
        },
        Capabilities {
            v: u8,
        },
        Polish {
            v: u8,
            text: String,
            #[serde(default)]
            dictionary: Dictionary,
        },
        Chat {
            v: u8,
            messages: Vec<relay_models::Message>,
        },
        Search {
            v: u8,
            query: String,
            focus: Option<relay_models::Focus>,
            language: Option<String>,
        },
    }
    if payload.len() > relay_models::JSON_BYTES {
        return Err(HandlerError);
    }
    let message = match serde_json::from_slice(payload) {
        Ok(message) => message,
        Err(_) if relay_models::dictionary::raw_size(payload).is_some() => {
            return Ok(Request::InvalidDictionary)
        }
        Err(_) => return Err(HandlerError),
    };
    if let Message::Polish { dictionary, .. } | Message::Translate { dictionary, .. } = &message {
        if !dictionary.valid(relay_models::dictionary::raw_size(payload)) {
            return Ok(Request::InvalidDictionary);
        }
    }
    let (text, target, dictionary) = match message {
        Message::Keepalive { v: 1 } => return Ok(Request::Keepalive),
        Message::Locators { v: 1 } => return Ok(Request::Locators),
        Message::Capabilities { v: 1 } => return Ok(Request::Capabilities),
        Message::Polish {
            v: 1,
            text,
            dictionary,
        } if !text.trim().is_empty() && text.len() <= relay_models::TEXT_BYTES => {
            return Ok(Request::Polish(text, dictionary));
        }
        Message::Chat { v: 1, messages } if relay_models::valid_messages(&messages) => {
            return Ok(Request::Chat(messages));
        }
        Message::Search {
            v: 1,
            query,
            focus,
            language,
        } if !query.trim().is_empty()
            && query.len() <= relay_models::QUERY_BYTES
            && language.as_ref().is_none_or(|code| {
                code.len() <= 30
                    && code
                        .bytes()
                        .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-')
            }) =>
        {
            return Ok(Request::Search {
                query,
                focus,
                language,
            });
        }
        Message::Translate {
            v: 1,
            text,
            target,
            dictionary,
        } if !text.trim().is_empty() => (text, target, dictionary),
        _ => return Err(HandlerError),
    };
    let target = crate::storage::normalize_translation_code(match target.as_str() {
        "yue-Hant-HK" => "zh-Hant-HK",
        "zh-Hant" => "zh-Hant-TW",
        code => code,
    })
    .ok_or(HandlerError)?;
    Ok(Request::Translate {
        text,
        target,
        dictionary,
    })
}

struct HostRequestTiming {
    start: std::time::Instant,
    kind: &'static str,
    listener: &'static str,
    received_bytes: usize,
}

impl Drop for HostRequestTiming {
    fn drop(&mut self) {
        tracing::info!(
            kind = self.kind,
            listener = self.listener,
            received_bytes = self.received_bytes,
            host_total_ms = self.start.elapsed().as_millis(),
            "Relay host request"
        );
    }
}

#[derive(Clone, Debug)]
enum RelaySpeechBackend {
    OpenaiCompatible(WhisperCompatConfig),
    BuiltinLlamaAsr(LlamaAsrConfig),
    BuiltinWhisper(BuiltinConfig),
}

fn resolve_relay_speech_backend(preset: &SpeechPreset) -> Result<RelaySpeechBackend> {
    match preset.kind {
        SpeechProviderKind::OpenaiCompatible => {
            let config = crate::stt::config::build_whisper_config(preset)
                .map_err(|_| anyhow!("Complete the Speech preset in Settings first"))?;
            Ok(RelaySpeechBackend::OpenaiCompatible(config))
        }
        SpeechProviderKind::Builtin => {
            if llama_asr::asr_model_of(preset).is_some() {
                let config = llama_asr::config_for(preset)
                    .map_err(|_| anyhow!("Complete the Speech preset in Settings first"))?;
                Ok(RelaySpeechBackend::BuiltinLlamaAsr(config))
            } else {
                let config = crate::stt::config::build_builtin_config(preset)
                    .map_err(|_| anyhow!("Complete the Speech preset in Settings first"))?;
                Ok(RelaySpeechBackend::BuiltinWhisper(config))
            }
        }
        _ => Err(anyhow!(
            "Select a Built-in or OpenAI-compatible Speech preset in Settings first"
        )),
    }
}

/// Words and pronunciations with the audio are only for Qwen3-ASR hosts.
fn qwen3_asr(backend: &RelaySpeechBackend) -> bool {
    match backend {
        RelaySpeechBackend::OpenaiCompatible(config) => {
            crate::stt::whisper_compat::qwen3_asr_model(&config.model)
        }
        RelaySpeechBackend::BuiltinLlamaAsr(_) => true,
        RelaySpeechBackend::BuiltinWhisper(_) => false,
    }
}

pub(crate) fn takes_speech_dictionary(preset: &SpeechPreset) -> bool {
    resolve_relay_speech_backend(preset).is_ok_and(|backend| qwen3_asr(&backend))
}

pub(crate) fn relay_speech_preset_ready(preset: &SpeechPreset) -> bool {
    let Ok(backend) = resolve_relay_speech_backend(preset) else {
        return false;
    };
    let installed = |file: &str| crate::stt::builtin::engine().model_path(file).is_ok();
    match backend {
        RelaySpeechBackend::OpenaiCompatible(_) => preset.verified_at.is_some(),
        RelaySpeechBackend::BuiltinLlamaAsr(model) => {
            crate::llm::builtin::speech_server().binary_available()
                && installed(&model.model_file)
                && installed(&model.projector_file)
        }
        RelaySpeechBackend::BuiltinWhisper(model) => installed(&model.model_file),
    }
}

fn resolve_active_speech_preset(config: &AppConfig) -> Result<(SpeechPreset, RelaySpeechBackend)> {
    let preset = config.active_speech_preset().clone();
    ensure!(
        preset.id == config.active_speech_preset_id,
        "Select a Built-in or OpenAI-compatible Speech preset in Settings first"
    );
    let backend = resolve_relay_speech_backend(&preset)?;
    Ok((preset, backend))
}

#[expect(
    clippy::too_many_arguments,
    reason = "LAN and Cloud listeners share the same host resources and pass separate transports"
)]
async fn bind_host(
    data_dir: &Path,
    settings: &Settings,
    wildcard: bool,
    tailnet: tokio::sync::watch::Receiver<Option<Tailnet>>,
    config: &AppConfig,
    admitted: ApprovedClients,
    models: Arc<ModelBudget>,
    checks: Arc<Checks>,
    pairing: Arc<pairing::Pairing>,
    last_path: tokio::sync::watch::Sender<Option<account::PresencePath>>,
    relay_node: Option<Node>,
    account_access: Option<account::Client>,
) -> Result<Host> {
    let bind = settings
        .bind
        .context("Enter this computer’s Wi-Fi IPv4 address and UDP port")?;
    let primary = bind;
    let bind = listener_address(primary, wildcard)?;
    let identity = settings
        .identity
        .clone()
        .unwrap_or_else(|| data_dir.join("relay-host.key"));
    let secret = load_or_create_identity(&identity)
        .map_err(|_| anyhow!("Could not access the private Host identity"))?;
    let (preset, speech_backend) = resolve_active_speech_preset(config)?;
    let api_key = if preset.kind == SpeechProviderKind::Builtin {
        String::new()
    } else {
        let config = config.clone();
        crate::credentials::relay_credential(move || {
            resolve_stt_config_secret(&config, &SystemCredentialVault)
        })
        .await?
    };
    let stt_config = SttConfig {
        api_key,
        language: config.speech_language().map(str::to_owned),
        sample_rate: SAMPLE_RATE,
        speech_profile: SpeechProfile::Relay,
        mvad_enabled: config.mvad_enabled,
        vocabulary: Vec::new(),
    };
    let speech_endpoint = match &speech_backend {
        RelaySpeechBackend::OpenaiCompatible(config) => config.endpoint.as_str(),
        _ => "",
    };
    let client = crate::http_client::scoped(
        reqwest::Client::builder().redirect(reqwest::redirect::Policy::none()),
        speech_endpoint,
    )
    .build()
    .map_err(|_| anyhow!("Unable to prepare Speech HTTP client"))?;
    // Bound connection setup separately from inference on a reachable AI service.
    let translation_client = crate::http_client::Clients::build(|| {
        reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .connect_timeout(std::time::Duration::from_secs(2))
    })?;
    let cloud = relay_node.is_some();
    let node = match relay_node {
        Some(node) => node,
        None => Node::bind(secret, Transport::Lan { bind })
            .await
            .map_err(|_| anyhow!("Unable to bind the Relay LAN socket"))?,
    };
    let speech_backend = Arc::new(speech_backend);
    let stt_config = Arc::new(stt_config);
    let inference = Arc::new(tokio::sync::Semaphore::new(1));
    let jobs = Arc::new(tokio::sync::Semaphore::new(CHUNK_JOB_LIMIT));
    let host_id = node.addr().id;
    let router = pairing::Router {
        host: node.addr().id,
        pairing,
    };
    let config = Arc::new(config.clone());
    let store = Arc::new(crate::llm::language_library::store::LibraryStore::in_app_data(data_dir));
    let admission = Arc::clone(&admitted);
    let address = node.addr();
    let relayed = address.relay_urls().next().is_some();
    let direct = address.ip_addrs().next().is_some();
    let observed = if relayed && direct {
        // QUIC can switch paths on the same connection. The transport logs each selection.
        account::PresencePath::Unknown
    } else if relayed {
        account::PresencePath::Relay
    } else if wildcard {
        // A wildcard socket accepts both Wi-Fi and tailnet traffic. The handler has no peer address.
        account::PresencePath::Unknown
    } else if matches!(primary.ip(), std::net::IpAddr::V4(ip) if tailscale::cgnat(ip)) {
        account::PresencePath::Tailscale
    } else {
        account::PresencePath::Lan
    };
    let listener = match (relayed, direct) {
        (true, true) => "multipath",
        (true, false) => "relay",
        _ => "direct",
    };
    let refresh = account_access
        .clone()
        .map(|client| (client, admitted.clone()));
    let handler = move |peer, wav: Vec<u8>| {
        let translation_client = translation_client.clone();
        let models = Arc::clone(&models);
        let checks = Arc::clone(&checks);
        let account_access = account_access.clone();
        let last_path = last_path.clone();
        let tailnet = tailnet.clone();
        let admission = Arc::clone(&admission);
        let config = config.clone();
        let store = store.clone();
        let speech_backend = Arc::clone(&speech_backend);
        let jobs = Arc::clone(&jobs);
        let stt_config = Arc::clone(&stt_config);
        let inference = Arc::clone(&inference);
        let client = client.clone();
        async move {
            let request = parse_request(&wav)?;
            let _timing = HostRequestTiming {
                start: std::time::Instant::now(),
                listener,
                received_bytes: wav.len(),
                kind: match &request {
                    Request::Capabilities => "capabilities",
                    Request::Locators => "locators",
                    Request::Keepalive => "keepalive",
                    Request::Speech(..) => "speech",
                    Request::Translate { .. } => "translate",
                    Request::Polish(..) => "polish",
                    Request::InvalidDictionary => "invalid",
                    Request::Chat(_) => "chat",
                    Request::Search { .. } => "search",
                },
            };
            let check_admission = || {
                if account_access
                    .as_ref()
                    .is_some_and(|access| !access.session_valid())
                {
                    return Err(HandlerError);
                }
                admission
                    .read()
                    .is_ok_and(|clients| clients.contains(&peer))
                    .then_some(())
                    .ok_or(HandlerError)
            };
            let authorize_model = || async { check_admission().map_err(|_| Failure::Failed) };
            if matches!(request, Request::Capabilities) {
                let result = async {
                    check_admission().map_err(|_| Failure::Failed)?;
                    // Only locally admitted peers reach this point. Check the account grant
                    // during the probe and again before returning any model data.
                    tokio::try_join!(authorize_model(), async {
                        checks
                            .refresh(tokio::time::Instant::now() + relay_health::PROBE_BUDGET)
                            .await;
                        Ok(())
                    })?;
                    authorize_model().await?;
                    Ok(checks.capabilities())
                }
                .await;
                // HandlerFailed is the legacy protocol signal. A current host can return
                // a generic failure with no model data if the grant cannot be verified.
                return relay_models::reply(result);
            }
            check_admission()?;
            if matches!(request, Request::Keepalive) {
                return Ok(Vec::new());
            }
            let serve = async {
                last_path.send_replace(Some(observed));
                let (pcm, words) = match request {
                    Request::Locators => {
                        if account_access
                            .as_ref()
                            .is_some_and(|access| !access.advertise_direct)
                        {
                            return Err(HandlerError);
                        }
                        let extra_locators: Vec<_> = tailnet
                            .borrow()
                            .as_ref()
                            .filter(|_| wildcard)
                            .map(|net| SocketAddr::new(net.ip.into(), primary.port()))
                            .filter(|addr| *addr != primary)
                            .into_iter()
                            .collect();
                        if cloud {
                            tracing::info!(
                                listener,
                                direct_locators = 1 + extra_locators.len(),
                                tailscale = !extra_locators.is_empty(),
                                "Koel Cloud locator advertisement"
                            );
                        }
                        return serde_json::to_vec(&ConnectionConfig {
                            version: 1,
                            transport: "lan",
                            locator: primary,
                            extra_locators,
                            host_endpoint_id: host_id.to_string(),
                        })
                        .map_err(|_| HandlerError);
                    }
                    Request::InvalidDictionary => {
                        return relay_models::reply(Err::<(), _>(Failure::InvalidRequest))
                    }
                    Request::Speech(pcm, words) => (pcm, words),
                    Request::Capabilities | Request::Keepalive => {
                        unreachable!("handled before inference")
                    }
                    Request::Translate {
                        text,
                        target,
                        dictionary,
                    } => {
                        return models
                            .run(peer, false, SPEECH_JOB_TIMEOUT, authorize_model(), async {
                                let started = std::time::Instant::now();
                                let answer = crate::pipeline::relay_translate(
                                    &config,
                                    &store,
                                    translation_client,
                                    &text,
                                    target,
                                    dictionary,
                                    &checks.polish,
                                )
                                .await;
                                tracing::info!(
                                    provider_ms = started.elapsed().as_millis(),
                                    "Relay translation provider"
                                );
                                answer.map(String::into_bytes).ok_or(Failure::Failed)
                            })
                            .await
                            .map_err(|_| HandlerError);
                    }
                    Request::Polish(text, dictionary) => {
                        let result = models
                            .run(
                                peer,
                                false,
                                relay_models::polish_timeout(text.len()),
                                authorize_model(),
                                async {
                                    let req = crate::pipeline::relay_polish_request(
                                        &config, &store, &text, dictionary,
                                    );
                                    let messages = crate::llm::openai::polish_messages(&req);
                                    let started = std::time::Instant::now();
                                    let answer = relay_models::completion(
                                        &config,
                                        &translation_client,
                                        messages,
                                        8192,
                                        &checks.polish,
                                    )
                                    .await;
                                    tracing::info!(
                                        provider_ms = started.elapsed().as_millis(),
                                        "Relay polish provider"
                                    );
                                    let answer = answer?;
                                    let text = if crate::llm::output_guard::dictation_rejection(
                                        &text,
                                        &answer,
                                        &config.polish_chinese_script,
                                        req.known_words(),
                                    )
                                    .is_some()
                                    {
                                        return Err(Failure::Failed);
                                    } else {
                                        crate::llm::prompt::clean_dictation_output(
                                            &crate::llm::prompt::plain_spaces(&answer),
                                            &text,
                                            req.context.family,
                                        )
                                    };
                                    if text.trim().is_empty()
                                        || text.len() > relay_models::TEXT_BYTES
                                    {
                                        return Err(Failure::Failed);
                                    }
                                    checks.polish.observe(relay_health::Health::Ok);
                                    Ok(TextReply { text })
                                },
                            )
                            .await;
                        return relay_models::reply(result);
                    }
                    Request::Chat(messages) => {
                        let result = models
                            .run(
                                peer,
                                false,
                                relay_models::CHAT_TIMEOUT,
                                authorize_model(),
                                async {
                                    let messages = messages
                                        .into_iter()
                                        .map(serde_json::to_value)
                                        .collect::<serde_json::Result<Vec<_>>>()
                                        .map_err(|_| Failure::Failed)?;
                                    let text = relay_models::completion(
                                        &config,
                                        &translation_client,
                                        messages,
                                        4096,
                                        &checks.polish,
                                    )
                                    .await?;
                                    checks.polish.observe(relay_health::Health::Ok);
                                    Ok(TextReply { text })
                                },
                            )
                            .await;
                        return relay_models::reply(result);
                    }
                    Request::Search {
                        query,
                        focus,
                        language,
                    } => {
                        let result = models
                            .run(
                                peer,
                                true,
                                relay_models::SEARCH_TIMEOUT,
                                authorize_model(),
                                relay_models::search(
                                    &config,
                                    &translation_client,
                                    &query,
                                    focus,
                                    language.as_deref(),
                                ),
                            )
                            .await;
                        return relay_models::reply(result);
                    }
                };
                // Another speech model may have been chosen since the client asked.
                let words = if qwen3_asr(&speech_backend) {
                    words
                } else {
                    Vec::new()
                };
                let stt_config = SttConfig {
                    vocabulary: words,
                    ..(*stt_config).clone()
                };
                let activity = stt_config.voice_activity(pcm);
                if !activity.has_speech_with_profile(stt_config.speech_profile) {
                    log_decision("Relay host", &activity, Some(NoSpeechGuard::VoiceCheck));
                    return Ok(Vec::new());
                }
                let _job = jobs.try_acquire().map_err(|_| HandlerError)?;
                let _permit = inference.acquire().await.map_err(|_| HandlerError)?;
                check_admission()?;
                let provider_started = std::time::Instant::now();
                let probe = UploadProbe::default();
                let backend = match speech_backend.as_ref() {
                    RelaySpeechBackend::OpenaiCompatible(_) => "openai-compatible",
                    RelaySpeechBackend::BuiltinLlamaAsr(_) => "llama-asr",
                    RelaySpeechBackend::BuiltinWhisper(_) => "whisper",
                };
                let mut provider: Box<dyn SttProvider> = match speech_backend.as_ref() {
                    RelaySpeechBackend::OpenaiCompatible(cfg) => Box::new(
                        WhisperCompatProvider::with_client(cfg.clone(), client)
                            .with_relay_timeout(SPEECH_HTTP_TIMEOUT),
                    ),
                    RelaySpeechBackend::BuiltinLlamaAsr(cfg) => {
                        Box::new(LlamaAsrProvider::new(cfg.clone()))
                    }
                    RelaySpeechBackend::BuiltinWhisper(cfg) => {
                        Box::new(BuiltinProvider::new(cfg.clone()))
                    }
                };
                provider.set_upload_probe(probe.clone());
                if provider.connect(&stt_config).await.is_err() {
                    tracing::warn!(backend, "Relay speech connect failed");
                    return Err(HandlerError);
                }
                if provider.send_audio(pcm).await.is_err() {
                    tracing::warn!(backend, "Relay speech audio buffer failed");
                    return Err(HandlerError);
                }
                let answer = tokio::time::timeout(SPEECH_JOB_TIMEOUT, provider.disconnect()).await;
                let marks = probe.snapshot();
                tracing::info!(
                    backend,
                    provider_ms = provider_started.elapsed().as_millis(),
                    provider_upload_ms = marks
                        .started_at
                        .zip(marks.finished_at)
                        .map(|(start, end)| end.saturating_duration_since(start).as_millis()),
                    success = answer.as_ref().is_ok_and(|result| result.is_ok()),
                    "Relay speech provider"
                );
                let answer = answer.map_err(|_| HandlerError)?;
                if answer.is_err() || marks.started_at.is_some() {
                    checks.speech.record(&answer);
                }
                let detected_language = provider.detected_language();
                let answered_as_qwen3_asr = provider.answered_as_qwen3_asr();
                match answer {
                    Ok(text) => {
                        let text = text.unwrap_or_default();
                        let text = if answered_as_qwen3_asr && !text.is_empty() {
                            crate::pipeline::transcript_in_language_script(
                                &config,
                                Some(&store),
                                &text,
                                detected_language.as_deref(),
                            )
                        } else {
                            text
                        };
                        Ok(text.into_bytes())
                    }
                    Err(_) => Err(HandlerError),
                }
            };
            let invalidated = async {
                loop {
                    tokio::time::sleep(Duration::from_millis(250)).await;
                    check_admission()?;
                }
            };
            let result = tokio::select! {
                result = serve => result,
                error = invalidated => error,
            }?;
            check_admission()?;
            Ok(result)
        }
    };
    if let Some((client, clients)) = refresh {
        return Ok(node.serve_with_admission_refresh(
            admitted,
            CLOUD_SESSION_IDLE_TIMEOUT,
            move |peer| {
                let client = client.clone();
                let clients = clients.clone();
                async move { client.refresh_admission(peer, &clients).await }
            },
            handler,
        ));
    }
    let host = node.serve_with_pairing(admitted, router, handler)?;
    Ok(host)
}

#[cfg(test)]
mod tests {
    use std::{
        io::{BufRead, BufReader, Read},
        net::{Ipv4Addr, TcpListener, UdpSocket},
        time::Duration,
    };

    use koel_connect::{EndpointAddr, Error, Path as NetworkPath};

    use super::*;
    use crate::{storage::SpeechPreset, stt::whisper_compat::WhisperCompatProvider};

    #[test]
    fn only_relay_dev_accepts_an_isolated_preview_identity() {
        assert!(matches_bundle_id(BUNDLE_ID));
        assert_eq!(
            matches_bundle_id(&format!("{BUNDLE_ID}.ui-preview")),
            cfg!(all(feature = "relay-dev", debug_assertions))
        );
        assert!(!matches_bundle_id(&format!("{BUNDLE_ID}.")));
        assert!(!matches_bundle_id(&format!("{BUNDLE_ID}other")));
    }

    #[tokio::test]
    async fn reloading_an_enabled_host_serves_the_new_speech_endpoint() -> Result<()> {
        use wiremock::matchers::{body_partial_json, method, path};
        use wiremock::{Mock, MockServer, ResponseTemplate};

        crate::credentials::isolate_preview_credentials();
        let dir = tempfile::tempdir()?;
        let first = MockServer::start().await;
        let second = MockServer::start().await;
        for (server, marker) in [
            (&first, "First speech server"),
            (&second, "Second speech server"),
        ] {
            Mock::given(method("POST"))
                .and(path("/v1/audio/transcriptions"))
                .respond_with(
                    ResponseTemplate::new(200).set_body_json(serde_json::json!({"text": marker})),
                )
                .expect(1)
                .mount(server)
                .await;
        }
        let directory = MockServer::start().await;
        for (rpc, response) in [
            ("DeviceService/SetRole", serde_json::json!({})),
            (
                "PairingService/ListApproved",
                serde_json::json!({"username":"fixture"}),
            ),
        ] {
            Mock::given(method("POST"))
                .and(path(format!("/koel.cloud.v1.{rpc}")))
                .respond_with(ResponseTemplate::new(200).set_body_json(response))
                .expect(if rpc == "DeviceService/SetRole" { 1 } else { 3 })
                .mount(&directory)
                .await;
        }
        for (ready, count) in [(true, 2), (false, 1)] {
            Mock::given(method("POST"))
                .and(path("/koel.cloud.v1.DeviceService/Heartbeat"))
                .and(body_partial_json(serde_json::json!({"speechReady":ready})))
                .respond_with(ResponseTemplate::new(200).set_body_json(serde_json::json!({})))
                .expect(count)
                .mount(&directory)
                .await;
        }
        let mut access = account::Client::new(&directory.uri())?;
        access.token = Some("test-only".into());
        // The wildcard route lets the fixture use loopback without changing the product's
        // private-address validation or depending on a Wi-Fi interface.
        let port = UdpSocket::bind("127.0.0.1:0")?.local_addr()?.port();
        let bind = SocketAddr::from(([192, 168, 4, 10], port));
        let mut preset = SpeechPreset::server(
            "reload-fixture",
            "Speech fixture",
            &format!("{}/v1", first.uri()),
            "test-only",
        );
        preset.verified_at = Some(1);
        preset.language = "en".into();
        let mut config = AppConfig {
            active_speech_preset_id: preset.id.clone(),
            speech_presets: vec![preset],
            ..AppConfig::new_install_default()
        };
        let relay = RelayHost::new(dir.path().into(), None);
        let client = Node::bind(
            SecretKey::generate(),
            Transport::Lan {
                bind: "127.0.0.1:0".parse()?,
            },
        )
        .await?;
        let host_id = {
            let mut rt = relay.runtime.lock().await;
            rt.settings.enabled = Some(true);
            rt.settings.bind = Some(bind);
            rt.tailscale.send_replace(Some(Tailnet {
                ip: "100.64.0.3".parse()?,
                dns: None,
            }));
            relay.approve(&mut rt, client.addr().id, None)?;
            rt.start(dir.path(), &config, "test").await;
            assert!(rt.status().running, "{:?}", rt.status().error);
            let host_id = rt.host.as_ref().unwrap().addr().id;
            rt.settings.account = Some(account::Registration {
                origin: directory.uri(),
                username: "fixture".into(),
                host: host_id,
                name: "Fixture".into(),
                relay_url: "https://127.0.0.1:1".into(),
                grants: HashMap::new(),
                awaiting_validation: HashSet::new(),
                last_path: account::PresencePath::Unknown,
                checked_at: None,
                suspended: false,
            });
            host_id
        };
        let address =
            EndpointAddr::new(host_id).with_ip_addr(SocketAddr::from(([127, 0, 0, 1], port)));
        account::reconcile(&relay, &access).await?;
        let audio = synthetic_chunk(8);
        let mut session = client.connect(address.clone()).await?;
        // The speech stub expects just one upload. Digital silence gets an empty reply locally.
        let silence = vec![0; SAMPLE_RATE as usize * 580 / 1000 * 2];
        let silence = WhisperCompatProvider::build_wav(&silence, SAMPLE_RATE);
        assert!(session.request(&silence).await?.is_empty());
        let word = WhisperCompatProvider::build_wav(
            include_bytes!("../tests/fixtures/relay-short-cantonese.pcm"),
            SAMPLE_RATE,
        );
        assert_eq!(session.request(&word).await?, b"First speech server");

        config.speech_presets[0].base_url = format!("{}/v1", second.uri());
        config.speech_presets[0].verified_at = None;
        {
            let mut rt = relay.runtime.lock().await;
            rt.reload_models(dir.path(), &config).await;
            assert!(rt.status().enabled);
            assert!(!rt.status().running);
            assert_eq!(rt.status().error.as_deref(), Some(SPEECH_SETUP_REQUIRED));
            assert_eq!(Settings::load(&relay.settings_file)?.enabled, Some(true));
        }
        account::reconcile(&relay, &access).await?;
        drop(session);

        config.speech_presets[0].verified_at = Some(2);
        {
            let mut rt = relay.runtime.lock().await;
            rt.reload_models(dir.path(), &config).await;
            assert!(rt.status().running, "{:?}", rt.status().error);
            assert!(rt.status().pairing_config.is_none());
        }
        account::reconcile(&relay, &access).await?;
        let mut session = client.connect(address).await?;
        assert_eq!(session.request(&audio).await?, b"Second speech server");
        relay.runtime.lock().await.stop("test").await?;
        client.close().await;
        Ok(())
    }

    #[tokio::test]
    async fn real_model_results_update_capabilities_through_the_relay_handler() -> Result<()> {
        use crate::relay_health::Health;

        crate::credentials::isolate_preview_credentials();
        let dir = tempfile::tempdir()?;
        let speech_stub = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))?;
        let ai_stub = tokio::net::TcpListener::bind("127.0.0.1:0").await?;
        let mut speech = SpeechPreset::server(
            "health-speech-fixture",
            "Speech fixture",
            &format!("http://{}/v1", speech_stub.local_addr()?),
            "test-only",
        );
        speech.verified_at = Some(1);
        speech.language = "en".into();
        let mut ai = crate::storage::AiPreset::server(
            "health-ai-fixture",
            "AI fixture",
            &format!("http://{}/v1", ai_stub.local_addr()?),
            "test-only",
        );
        ai.verified_at = Some(1);
        let config = AppConfig {
            active_speech_preset_id: speech.id.clone(),
            speech_presets: vec![speech],
            active_ai_preset_id: ai.id.clone(),
            ai_presets: vec![ai],
            ..AppConfig::new_install_default()
        };
        let checks = Checks::new(&config, None);
        assert_eq!(checks.capabilities().health.speech, Health::Unknown);
        assert_eq!(checks.capabilities().health.polish, Health::Unknown);
        let transport = Transport::Lan {
            bind: "127.0.0.1:0".parse()?,
        };
        let host_node = Node::bind(SecretKey::generate(), transport.clone()).await?;
        let client = Node::bind(SecretKey::generate(), transport).await?;
        let host = bind_host(
            dir.path(),
            &Settings {
                bind: Some("192.168.4.10:49152".parse()?),
                ..Settings::default()
            },
            false,
            tokio::sync::watch::channel(None).1,
            &config,
            Arc::new(RwLock::new(HashSet::from([client.addr().id]))),
            Arc::new(ModelBudget::new()),
            checks.clone(),
            Arc::new(pairing::Pairing::new(None)),
            tokio::sync::watch::channel(None).0,
            Some(host_node),
            None,
        )
        .await?;
        let mut session = client.connect(host.addr().clone()).await?;
        let speech =
            tokio::task::spawn_blocking(move || serve_speech_stub(&speech_stub, Duration::ZERO));
        assert!(!session.request(&synthetic_chunk(8)).await?.is_empty());
        assert_eq!(speech.await?, 8);
        let ai = tokio::spawn(async move {
            for with_dictionary in [false, true, true, false] {
                use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt};
                let (socket, _) = ai_stub.accept().await?;
                let mut reader = tokio::io::BufReader::new(socket);
                let mut line = String::new();
                reader.read_line(&mut line).await?;
                assert!(line.starts_with("POST /v1/chat/completions "));
                let mut length = 0;
                loop {
                    line.clear();
                    ensure!(
                        reader.read_line(&mut line).await? > 0,
                        "incomplete HTTP request"
                    );
                    if line == "\r\n" {
                        break;
                    }
                    if let Some(value) = line.to_ascii_lowercase().strip_prefix("content-length:") {
                        length = value.trim().parse()?;
                    }
                }
                let mut bytes = vec![0; length];
                reader.read_exact(&mut bytes).await?;
                let request: serde_json::Value = serde_json::from_slice(&bytes)?;
                let prompt = request["messages"][0]["content"].as_str().unwrap();
                assert_eq!(prompt.contains("ClientSpelling"), with_dictionary);
                assert_eq!(prompt.contains("ClientReplacement"), with_dictionary);
                assert!(!prompt.contains("HostPrivate"));
                let body = r#"{"choices":[{"message":{"content":"Fixture reply"}}]}"#;
                reader.get_mut().write_all(format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: {}\r\n\r\n{body}",
                body.len(),
            ).as_bytes()).await?;
            }
            anyhow::Ok(())
        });
        let chat =
            br#"{"v":1,"kind":"chat","messages":[{"role":"user","content":"Fixture prompt"}]}"#;
        let answer = session.request(chat).await?;
        assert!(String::from_utf8(answer)?.contains("Fixture reply"));
        let library = crate::llm::language_library::store::LibraryStore::new(dir.path().to_owned());
        let dictionary: Dictionary = serde_json::from_value(serde_json::json!({
            "words":["ClientSpelling"],"corrections":[{"from":"original","to":"ClientReplacement"}]
        }))?;
        let mut req =
            crate::pipeline::relay_polish_request(&config, &library, "Fixture reply", dictionary);
        let local = crate::storage::DictionaryStore::new(dir.path().join("munia.db"))?;
        local.add("HostPrivate", None).await?;
        for translate in [false, true] {
            req.translate_enabled = translate;
            req.target_lang = "fr".into();
            let result =
                crate::relay_client::paired_polish_on_session(&mut session, &req, &[]).await?;
            assert!(result.contains("Fixture reply"));
        }
        let invalid=br#"{"v":1,"kind":"translate","text":"fixture","target":"fr","dictionary":{"words":[]}}"#;
        assert_eq!(
            session.request(invalid).await?,
            br#"{"error":"invalid_request"}"#
        );
        // A legacy peer's next request sees neither the previous request nor host words.
        let legacy = br#"{"v":1,"kind":"polish","text":"Fixture reply"}"#;
        let _: TextReply = serde_json::from_slice(&session.request(legacy).await?)?;
        ai.await??;
        let capability_request = br#"{"v":1,"kind":"capabilities"}"#;
        let first: Capabilities =
            serde_json::from_slice(&session.request(capability_request).await?)?;
        assert_eq!(
            (first.health.speech, first.health.polish),
            (Health::Ok, Health::Ok)
        );

        // Both loopback listeners are closed. A cached OK does not gate either real request.
        assert!(matches!(
            session.request(&synthetic_chunk(8)).await,
            Err(Error::HandlerFailed)
        ));
        assert!(!String::from_utf8(session.request(chat).await?)?.contains("Fixture reply"));
        let second: Capabilities =
            serde_json::from_slice(&session.request(capability_request).await?)?;
        assert_eq!(
            (second.health.speech, second.health.polish),
            (Health::Down, Health::Down)
        );
        host.shutdown().await?;
        client.close().await;
        Ok(())
    }

    #[tokio::test]
    async fn failed_speech_transition_keeps_hosting_enabled_across_relaunch() -> Result<()> {
        let dir = tempfile::tempdir()?;
        let relay = RelayHost::new(dir.path().into(), None);
        let failure = "Could not save the local Speech preset: fixture write failure";
        let status = relay
            .set_enabled(true, "192.168.4.10:49152".into(), async {
                let saved = Settings::load(&relay.settings_file).map_err(|e| e.to_string())?;
                assert_eq!(saved.enabled, Some(true));
                Err(failure.to_owned())
            })
            .await?;
        assert!(status.enabled);
        assert!(!status.running);
        assert_eq!(status.error.as_deref(), Some(failure));

        let relaunched = RelayHost::new(dir.path().into(), None);
        assert!(relaunched.is_hosting().await);
        let mut rt = relaunched.runtime.lock().await;
        let retry = apply_network(&relaunched, &mut rt, None, Some(false), async {
            Err(SPEECH_SETUP_REQUIRED.into())
        })
        .await
        .map_err(anyhow::Error::msg)?;
        assert!(retry.enabled);
        assert!(!retry.running);
        assert_eq!(retry.error.as_deref(), Some(SPEECH_SETUP_REQUIRED));
        assert_eq!(Settings::load(&relay.settings_file)?.enabled, Some(true));
        Ok(())
    }

    #[tokio::test]
    async fn network_retry_recovers_a_busy_socket_without_changing_host_preference() -> Result<()> {
        crate::credentials::isolate_preview_credentials();
        let dir = tempfile::tempdir()?;
        let reserved = UdpSocket::bind("0.0.0.0:0")?;
        let bind = SocketAddr::from(([192, 168, 4, 10], reserved.local_addr()?.port()));
        let tailnet = Some(Tailnet {
            ip: "100.64.0.3".parse()?,
            dns: None,
        });
        let mut preset = SpeechPreset::server(
            "relay-retry-fixture",
            "Speech fixture",
            "http://127.0.0.1:1/v1",
            "fixture",
        );
        preset.verified_at = Some(1);
        let config = AppConfig {
            active_speech_preset_id: preset.id.clone(),
            speech_presets: vec![preset],
            ..AppConfig::default()
        };
        let relay = RelayHost::new(dir.path().into(), None);
        relay
            .runtime
            .lock()
            .await
            .tailscale
            .send_replace(tailnet.clone());
        let on = relay
            .set_enabled(true, bind.to_string(), async { Ok(config.clone()) })
            .await?;
        assert!(on.enabled);
        assert!(!on.running);
        assert!(on.error.is_some());
        assert_eq!(Settings::load(&relay.settings_file)?.enabled, Some(true));

        drop(reserved);
        {
            let mut rt = relay.runtime.lock().await;
            let recovered =
                apply_network(&relay, &mut rt, tailnet.clone(), None, async { Ok(config) })
                    .await
                    .map_err(anyhow::Error::msg)?;
            assert!(recovered.enabled);
            assert!(recovered.running, "{:?}", recovered.error);
            assert!(recovered.error.is_none());
        }
        assert_eq!(Settings::load(&relay.settings_file)?.enabled, Some(true));
        let off = relay
            .set_enabled(false, String::new(), async {
                panic!("Off does not need Speech settings")
            })
            .await?;
        assert!(!off.enabled);
        assert!(!off.running);
        assert_eq!(Settings::load(&relay.settings_file)?.enabled, Some(false));

        let mut rt = relay.runtime.lock().await;
        let after_tick = apply_network(&relay, &mut rt, tailnet, None, async {
            panic!("the periodic retry must respect Off")
        })
        .await
        .map_err(anyhow::Error::msg)?;
        assert!(!after_tick.enabled);
        assert!(!after_tick.running);
        Ok(())
    }

    #[test]
    fn preserves_legacy_pairing_and_fresh_settings_are_off() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("relay-host.json");
        assert_ne!(Settings::load(&path).unwrap().enabled, Some(true));

        let peer = SecretKey::generate().public();
        fs::write(
            &path,
            serde_json::to_vec(&serde_json::json!({
                "bind": "192.168.1.20:42179",
                "identity": "/test/host.key",
                "allowed_client": peer,
                "speech_preset_id": "existing-pc"
            }))
            .unwrap(),
        )
        .unwrap();
        let old = Settings::load(&path).unwrap();
        assert_eq!(old.enabled, Some(true));
        assert!(old.allowed_clients.contains(&peer));
        assert!(!old.device_metadata.contains_key(&peer));
        assert_eq!(old.identity.as_deref(), Some(Path::new("/test/host.key")));
        assert_eq!(old.speech_preset_id.as_deref(), Some("existing-pc"));
        for invalid in [
            "0.0.0.0:42179",
            "127.0.0.1:42179",
            "8.8.8.8:42179",
            "192.168.1.20:0",
        ] {
            assert!(parse_lan_socket(invalid).is_err());
        }
    }

    #[tokio::test]
    async fn tailnet_preference_and_locator_compatibility() {
        let dir = tempfile::tempdir().unwrap();
        let relay = RelayHost::new(dir.path().into(), None);
        let primary = "192.168.1.20:42179".parse().unwrap();
        let mut rt = relay.runtime.lock().await;
        assert!(rt.tailnet().is_none());
        rt.tailscale.send_replace(Some(Tailnet {
            ip: "100.64.0.10".parse().unwrap(),
            dns: None,
        }));
        assert!(rt.status().allow_tailscale);
        assert_eq!(
            listener_address(primary, true).unwrap().to_string(),
            "0.0.0.0:42179"
        );
        assert_eq!(listener_address(primary, false).unwrap(), primary);
        let config = ConnectionConfig {
            version: 1,
            transport: "lan",
            locator: primary,
            extra_locators: rt.extra_locators(primary),
            host_endpoint_id: "a".repeat(64),
        };
        #[derive(Deserialize)]
        struct Legacy {
            locator: SocketAddr,
        }
        let json = serde_json::to_value(config).unwrap();
        assert_eq!(json["extraLocators"][0], "100.64.0.10:42179");
        assert_eq!(
            serde_json::from_value::<Legacy>(json).unwrap().locator,
            primary
        );
        rt.settings.allow_tailscale = Some(false);
        rt.settings.save(&relay.settings_file).unwrap();
        rt.settings = Settings::load(&relay.settings_file).unwrap();
        assert!(rt.extra_locators(primary).is_empty());
    }

    #[test]
    fn only_qwen3_asr_hosts_take_words_with_the_audio() {
        let mut preset = SpeechPreset::server("qa", "Speech", "http://127.0.0.1:1/v1", "");
        preset.verified_at = Some(1);
        for (model, takes) in [
            ("Qwen/Qwen3-ASR-1.7B", true),
            ("qwen3-asr", true),
            ("whisper-large-v3", false),
        ] {
            preset.model = model.into();
            assert_eq!(takes_speech_dictionary(&preset), takes, "{model}");
        }
    }

    #[test]
    fn route_audio_and_translation() {
        assert!(matches!(
            parse_request(&synthetic_chunk(8)),
            Ok(Request::Speech(..))
        ));
        let valid = br#"{"v":1,"kind":"translate","text":"hello","target":"yue-Hant-HK"}"#;
        assert!(
            matches!(parse_request(valid), Ok(Request::Translate {target, ..}) if target == "zh-Hant-HK")
        );
        for invalid in [b"RIFF".as_slice(), b"{}", &[0xff], &vec![0; 1048577]] {
            assert!(parse_request(invalid).is_err());
        }
        for (field, value) in [("kind", "other"), ("text", " "), ("target", "unknown")] {
            let mut req: serde_json::Value = serde_json::from_slice(valid).unwrap();
            req[field] = value.into();
            assert!(parse_request(&serde_json::to_vec(&req).unwrap()).is_err());
        }
    }

    #[test]
    fn dictionary_limits_include_json_escapes_whitespace_and_multibyte_terms() {
        use serde_json::json;
        let accepts = |object: &str, kind: &str| {
            let target = if kind == "translate" {
                r#","target":"fr""#
            } else {
                ""
            };
            let frame = format!(
                r#"{{"v":1,"kind":"{kind}","text":"fixture"{target},"dictionary":{object}}}"#
            );
            match parse_request(frame.as_bytes()) {
                Ok(Request::Polish(..) | Request::Translate { .. }) => true,
                Ok(Request::InvalidDictionary) => false,
                _ => panic!("unexpected request type"),
            }
        };
        let base = r#"{"words":["鰂魚涌","\u0061"],"corrections":[]}"#;
        for kind in ["polish", "translate"] {
            let padded = |limit: usize| {
                base.replacen('{', &format!("{{{}", " ".repeat(limit - base.len())), 1)
            };
            assert!(accepts(&padded(8192), kind));
            assert!(!accepts(&padded(8193), kind));
            let rule = json!({"from":"x","to":"y"});
            assert!(accepts(
                &json!({"words":vec!["x";200],"corrections":vec![&rule;100]}).to_string(),
                kind
            ));
            for value in [
                json!(null),
                json!({}),
                json!({"words":[]}),
                json!({"words":[],"corrections":[],"extra":true}),
                json!({"words":vec!["x";201],"corrections":[]}),
                json!({"words":[],"corrections":vec![&rule;101]}),
                json!({"words":[],"corrections":[{"from":"x","to":"y","id":2}]}),
            ] {
                assert!(!accepts(&value.to_string(), kind));
            }
        }
    }

    #[test]
    fn model_requests_reject_unknown_fields_roles_and_oversize() {
        use serde_json::json;
        let payload = |value| serde_json::to_vec(&value).unwrap();
        let polish = |n| payload(json!({ "v": 1, "kind": "polish", "text": "x".repeat(n) }));
        for size in [1, relay_models::TEXT_BYTES] {
            assert!(
                matches!(parse_request(&polish(size)), Ok(Request::Polish(text, _)) if text.len() == size)
            );
        }
        for size in [0, relay_models::TEXT_BYTES + 1] {
            assert!(parse_request(&polish(size)).is_err());
        }
        assert!(matches!(
            parse_request(br#"{"v":1,"kind":"capabilities"}"#),
            Ok(Request::Capabilities)
        ));
        assert!(matches!(
            parse_request(br#"{"v":1,"kind":"search","query":"weather"}"#),
            Ok(Request::Search { .. })
        ));
        assert!(matches!(
            parse_request(
                br#"{"v":1,"kind":"chat","messages":[{"role":"user","content":"hello"}]}"#
            ),
            Ok(Request::Chat(_))
        ));
        for value in [
            json!({"v":2,"kind":"capabilities"}),
            json!({"v":1,"kind":"chat","messages":[{"role":"tool","content":"hello"}]}),
            json!({"v":1,"kind":"chat","messages":[{"role":"user","content":"hello"}],"model":"other"}),
            json!({"v":1,"kind":"chat","messages":[{"role":"user","content":"x".repeat(relay_models::CHAT_BYTES + 1)}]}),
            json!({"v":1,"kind":"search","query":"weather","url":"http://example.org/"}),
            json!({"v":1,"kind":"search","query":"x".repeat(relay_models::QUERY_BYTES + 1)}),
        ] {
            assert!(parse_request(&payload(value)).is_err());
        }
    }

    #[test]
    fn resolves_builtin_and_openai_speech_backends_and_rejects_metered_presets() {
        let qwen_17b = SpeechPreset::builtin_whisper(
            crate::stt::models::QWEN3_ASR_MODEL_ID,
            "Qwen3-ASR-1.7B.Q4_K_M.gguf",
        );
        assert!(matches!(
            resolve_relay_speech_backend(&qwen_17b).unwrap(),
            RelaySpeechBackend::BuiltinLlamaAsr(cfg) if cfg.model_id == "qwen3-asr-1.7b"
        ));

        let qwen_06b = SpeechPreset::builtin_whisper(
            crate::stt::models::QWEN3_ASR_SMALL_MODEL_ID,
            "Qwen3-ASR-0.6B-Cantonese-HK.Q6_K.gguf",
        );
        assert!(matches!(
            resolve_relay_speech_backend(&qwen_06b).unwrap(),
            RelaySpeechBackend::BuiltinLlamaAsr(cfg) if cfg.model_id == "qwen3-asr-0.6b"
        ));

        let whisper =
            SpeechPreset::builtin_whisper("large-v3-turbo", "ggml-large-v3-turbo-q5_0.bin");
        assert!(matches!(
            resolve_relay_speech_backend(&whisper).unwrap(),
            RelaySpeechBackend::BuiltinWhisper(cfg) if cfg.model_file == "ggml-large-v3-turbo-q5_0.bin"
        ));

        let missing_model =
            SpeechPreset::builtin_whisper(crate::stt::models::QWEN3_ASR_MODEL_ID, "");
        assert!(resolve_relay_speech_backend(&missing_model).is_err());

        let openai = SpeechPreset::server(
            "local-whisper",
            "Local Whisper",
            "http://127.0.0.1:8178/v1",
            "large-v3-turbo",
        );
        assert!(matches!(
            resolve_relay_speech_backend(&openai).unwrap(),
            RelaySpeechBackend::OpenaiCompatible(cfg) if cfg.model == "large-v3-turbo"
        ));

        let qwen_cloud = SpeechPreset::qwen_cloud(
            "qwen-cloud",
            "Qwen Cloud",
            crate::stt::qwen_cloud::DEFAULT_BASE_URL,
            crate::stt::qwen_cloud::DEFAULT_MODEL,
        );
        assert!(resolve_relay_speech_backend(&qwen_cloud).is_err());

        let elevenlabs = SpeechPreset::elevenlabs(
            "elevenlabs",
            "ElevenLabs",
            crate::stt::elevenlabs::DEFAULT_BASE_URL,
            crate::stt::elevenlabs::DEFAULT_MODEL,
        );
        assert!(resolve_relay_speech_backend(&elevenlabs).is_err());
    }

    #[tokio::test]
    async fn stale_speech_preset_id_accepts_active_builtin_preset() {
        let dir = tempfile::tempdir().unwrap();
        let settings_path = dir.path().join("relay-host.json");
        fs::write(
            &settings_path,
            serde_json::to_vec(&serde_json::json!({
                "enabled": false,
                "bind": "192.168.1.20:42179",
                "speech_preset_id": "stale-openai-preset"
            }))
            .unwrap(),
        )
        .unwrap();

        let builtin = SpeechPreset::builtin_whisper(
            crate::stt::models::QWEN3_ASR_MODEL_ID,
            "Qwen3-ASR-1.7B.Q4_K_M.gguf",
        );
        let config = AppConfig {
            active_speech_preset_id: builtin.id.clone(),
            speech_presets: vec![builtin.clone()],
            ..AppConfig::default()
        };
        let (resolved_preset, backend) = resolve_active_speech_preset(&config).unwrap();
        assert_eq!(resolved_preset.id, builtin.id);
        assert!(matches!(backend, RelaySpeechBackend::BuiltinLlamaAsr(_)));

        // A legacy pin does not take precedence over the current preset when enabling.
        let relay = RelayHost::new(dir.path().to_path_buf(), None);
        let result = relay
            .set_enabled(true, "192.0.2.10:42179".to_string(), async {
                Ok(config.clone())
            })
            .await;
        assert!(result.is_err()); // 192.0.2.10 is non-private; check private address passes validation
        let status = relay
            .set_enabled(true, "10.255.255.254:42179".to_string(), async {
                Ok(config.clone())
            })
            .await
            .unwrap();
        assert!(status.enabled);
        assert_eq!(Settings::load(&settings_path).unwrap().enabled, Some(true));
    }

    // This uses the Mac's own Wi-Fi IP for iroh and a separate loopback-only HTTP stub for speech.
    #[tokio::test]
    #[ignore = "requires MUNIA_TEST_LAN_IP pointing to this Mac’s private Wi-Fi interface"]
    async fn lan_lifecycle_admission_and_local_speech_chunks() {
        crate::credentials::isolate_preview_credentials();
        let ip: Ipv4Addr = std::env::var("MUNIA_TEST_LAN_IP").unwrap().parse().unwrap();
        let reserved = UdpSocket::bind((ip, 0)).unwrap();
        let bind = reserved.local_addr().unwrap();
        let dir = tempfile::tempdir().unwrap();
        let stub = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
        let stub_url = format!("http://{}/v1", stub.local_addr().unwrap());
        let mut preset =
            SpeechPreset::server("relay-local-test", "Local stub", &stub_url, "test-only");
        preset.language = "en".to_string();
        preset.verified_at = Some(1);
        let ai =
            crate::storage::AiPreset::server("relay-ai-test", "AI stub", &stub_url, "test-chat");
        let config = AppConfig {
            polish_enabled: true,
            active_ai_preset_id: ai.id.clone(),
            ai_presets: vec![ai],
            active_speech_preset_id: preset.id.clone(),
            speech_presets: vec![preset],
            ..AppConfig::default()
        };

        let relay = RelayHost::new(dir.path().to_path_buf(), None);
        assert!(!relay.runtime.lock().await.status().running);
        let blocked = relay
            .set_enabled(true, bind.to_string(), async { Ok(config.clone()) })
            .await
            .unwrap();
        assert!(!blocked.running);
        assert!(blocked.error.is_some());
        assert!(blocked.pairing_config.is_none());
        drop(reserved);

        let tailnet = std::env::var("MUNIA_TEST_TAILNET_IP")
            .ok()
            .map(|ip| Tailnet {
                ip: ip.parse().unwrap(),
                dns: None,
            });
        relay
            .runtime
            .lock()
            .await
            .tailscale
            .send_replace(tailnet.clone());
        let first = relay
            .set_enabled(true, bind.to_string(), async { Ok(config.clone()) })
            .await
            .unwrap();
        assert!(first.running, "{:?}", first.error);
        let pairing: serde_json::Value =
            serde_json::from_str(&first.pairing_config.unwrap()).unwrap();
        assert_eq!(pairing["version"], 2);
        assert_eq!(pairing["transport"], "lan");
        assert_eq!(pairing["locator"], bind.to_string());
        assert_eq!(pairing["pairingToken"].as_str().unwrap().len(), 22);
        assert!(first.short_code.is_some());
        let host = parse_endpoint_id(pairing["hostEndpointId"].as_str().unwrap()).unwrap();
        let target_addr = if tailnet.is_some() {
            pairing["extraLocators"][0]
                .as_str()
                .unwrap()
                .parse()
                .unwrap()
        } else {
            bind
        };
        let mut expected_locators = serde_json::json!({
            "version": 1,
            "transport": "lan",
            "locator": bind.to_string(),
            "hostEndpointId": host.to_string(),
        });
        if tailnet.is_some() {
            expected_locators["extraLocators"] = serde_json::json!([target_addr.to_string()]);
        }
        let target = EndpointAddr::new(host).with_ip_addr(target_addr);

        let key = SecretKey::generate();
        let client_id = key.public();
        let client = Node::bind(
            key,
            Transport::Lan {
                bind: SocketAddr::from((
                    if tailnet.is_some() {
                        Ipv4Addr::UNSPECIFIED
                    } else {
                        ip
                    },
                    0,
                )),
            },
        )
        .await
        .unwrap();
        assert!(matches!(
            client.connect(target.clone()).await,
            Err(Error::Unauthorized)
        ));
        let approved = {
            let mut runtime = relay.runtime.lock().await;
            relay.approve(&mut runtime, client_id, None).unwrap();
            runtime.status()
        };
        assert!(approved.running);
        assert_eq!(approved.approved_devices.len(), 1);
        assert_eq!(
            approved.approved_devices[0].endpoint_id,
            client_id.to_string()
        );
        assert!(approved.approved_devices[0].device_name.is_none());
        assert!(approved.approved_devices[0].approved_at.is_some());

        // Installation, explicit opt-out, disconnect, reconnect and address rotation.
        let sample = |last| {
            Some(Tailnet {
                ip: Ipv4Addr::new(100, 64, 0, last),
                dns: None,
            })
        };
        // A live offer ends on each address change, including a rotation that
        // leaves the main wildcard socket active.
        let initial =
            if tailnet.as_ref().map(|network| network.ip) == Some(Ipv4Addr::new(100, 64, 0, 10)) {
                sample(9)
            } else {
                sample(10)
            };
        for detected in [initial, sample(11), None] {
            let mut rt = relay.runtime.lock().await;
            if rt.short_listener.is_none() {
                rt.generate_offer().await.unwrap();
            }
            let before = rt.status();
            assert!(before.pairing_config.is_some());
            let mut short = listener_address(bind, before.allow_tailscale).unwrap();
            short.set_port(before.short_port.unwrap());
            assert_eq!(
                UdpSocket::bind(short).unwrap_err().kind(),
                io::ErrorKind::AddrInUse
            );
            let state = apply_network(&relay, &mut rt, detected, None, async {
                Ok(config.clone())
            })
            .await
            .unwrap();
            assert!(state.running, "{:?}", state.error);
            assert!(state.pairing_config.is_none());
            assert!(state.pairing_expires_in_ms.is_none());
            assert!(state.short_code.is_none());
            assert!(state.short_port.is_none());
            assert!(!state.pairing_expired);
            assert!(rt.short_listener.is_none());
            UdpSocket::bind(short).expect("The old short-code listener must release its socket");
        }
        for (detected, choice, expected) in [
            (None, None, None),
            (sample(10), None, Some(10)),
            (sample(10), Some(false), None),
            (None, None, None),
            (sample(11), None, None),
            (sample(11), Some(true), Some(11)),
            (sample(12), None, Some(12)),
            (None, None, None),
        ] {
            let mut rt = relay.runtime.lock().await;
            let state = apply_network(&relay, &mut rt, detected, choice, async {
                Ok(config.clone())
            })
            .await
            .unwrap();
            assert!(state.running, "{:?}", state.error);
            assert!(rt.admitted.read().unwrap().contains(&client_id));
            assert_eq!(
                rt.extra_locators(bind),
                expected
                    .map(|last| SocketAddr::from(([100, 64, 0, last], bind.port())))
                    .into_iter()
                    .collect::<Vec<_>>()
            );
            assert_eq!(state.allow_tailscale, expected.is_some());
            assert!(state.pairing_config.is_none());
            assert!(state.pairing_expires_in_ms.is_none());
            assert!(state.short_code.is_none());
            assert!(state.short_port.is_none());
            assert!(!state.pairing_expired);
            assert!(rt.short_listener.is_none());
        }
        {
            let mut rt = relay.runtime.lock().await;
            apply_network(&relay, &mut rt, tailnet.clone(), None, async {
                Ok(config.clone())
            })
            .await
            .unwrap();
        }
        let mut session = client.connect(target.clone()).await.unwrap();
        let metadata = session
            .request(br#"{"v":1,"kind":"locators"}"#)
            .await
            .unwrap();
        assert_eq!(
            serde_json::from_slice::<serde_json::Value>(&metadata).unwrap(),
            expected_locators
        );
        let mut second = client.connect(target.clone()).await.unwrap();
        assert_eq!(session.selected_path(), Some(NetworkPath::Direct));
        assert_eq!(second.selected_path(), Some(NetworkPath::Direct));

        let slow_chunk = std::env::var("MUNIA_TEST_SLOW_CHUNK_SECONDS")
            .ok()
            .map(|seconds| Duration::from_secs(seconds.parse().unwrap()));
        let reply = tokio::task::spawn_blocking(move || {
            let received: Vec<_> = (0..4)
                .map(|index| {
                    let delay = if index == 2 {
                        slow_chunk.unwrap_or(Duration::from_millis(80))
                    } else {
                        Duration::ZERO
                    };
                    serve_speech_stub(&stub, delay)
                })
                .collect();
            assert_eq!(&received[..2], &[28, 30]);
            let mut overlapping = received[2..].to_vec();
            overlapping.sort_unstable();
            assert_eq!(overlapping, [28, 30]);
            let deadline = std::time::Instant::now() + Duration::from_secs(15);
            let (mut stream, _) = loop {
                assert!(std::time::Instant::now() < deadline);
                match stub.accept() {
                    Ok(pair) => break pair,
                    Err(e) if e.kind() == io::ErrorKind::WouldBlock => {
                        std::thread::sleep(Duration::from_millis(5))
                    }
                    Err(e) => panic!("{e}"),
                }
            };
            stream.set_nonblocking(false).unwrap();
            let mut reader = BufReader::new(&mut stream);
            let mut headers = String::new();
            while !headers.ends_with("\r\n\r\n") {
                assert!(reader.read_line(&mut headers).unwrap() > 0);
            }
            assert!(headers.starts_with("POST /v1/chat/completions "));
            let length = headers
                .to_lowercase()
                .lines()
                .find_map(|l| {
                    l.strip_prefix("content-length: ")
                        .map(|n| n.parse::<usize>().unwrap())
                })
                .unwrap();
            let mut body = vec![0; length];
            reader.read_exact(&mut body).unwrap();
            let req: serde_json::Value = serde_json::from_slice(&body).unwrap();
            assert_eq!(req["model"], "test-chat");
            assert!(req["messages"][1]["content"]
                .as_str()
                .unwrap()
                .contains("Good morning"));
            let reply = r#"{"choices":[{"message":{"content":"Bonjour"}}]}"#;
            write!(
                stream,
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{}",
                reply.len(),
                reply
            )
            .unwrap();
            stub
        });
        let wav_28 = synthetic_chunk(28);
        let wav_30 = synthetic_chunk(30);
        let transcript_28 = b"Local speech chunk of 28 seconds.";
        let transcript_30 = b"Local speech chunk of 30 seconds.";
        assert_eq!(session.request(&wav_28).await.unwrap(), transcript_28);
        assert_eq!(session.request(&wav_30).await.unwrap(), transcript_30);

        // Both authenticated sessions are active together. Replies are scoped to
        // their own request futures and may arrive in either order.
        let (first, second_reply) = tokio::join!(session.request(&wav_28), second.request(&wav_30));
        assert_eq!(first.unwrap(), transcript_28);
        assert_eq!(second_reply.unwrap(), transcript_30);
        drop(second);
        assert_eq!(
            session
                .request(br#"{"v":1,"kind":"translate","text":"Good morning","target":"fr"}"#)
                .await
                .unwrap(),
            b"Bonjour"
        );
        let stub = reply.await.unwrap();

        {
            let mut runtime = relay.runtime.lock().await;
            relay.remove(&mut runtime, client_id).unwrap();
            assert!(runtime.status().approved_devices.is_empty());
        }
        assert!(matches!(
            tokio::time::timeout(Duration::from_secs(3), session.request(&wav_28)).await,
            Ok(Err(Error::HandlerFailed))
        ));
        assert!(matches!(stub.accept(), Err(error) if error.kind() == io::ErrorKind::WouldBlock));
        assert!(matches!(
            client.connect(target.clone()).await,
            Err(Error::Unauthorized)
        ));
        assert!(!Settings::load(&relay.settings_file)
            .unwrap()
            .device_metadata
            .contains_key(&client_id));
        {
            let mut runtime = relay.runtime.lock().await;
            relay.approve(&mut runtime, client_id, None).unwrap();
        }

        let stopped = relay
            .set_enabled(false, String::new(), async { Ok(config.clone()) })
            .await
            .unwrap();
        assert!(!stopped.running);
        assert!(stopped.error.is_none());
        assert!(stopped.pairing_config.is_none());
        assert!(stopped.short_port.is_none());
        assert_eq!(
            Settings::load(&relay.settings_file).unwrap().enabled,
            Some(false)
        );
        // The UDP port must actually be free after stop.
        drop(UdpSocket::bind(bind).unwrap());
        let restarted = relay
            .set_enabled(true, bind.to_string(), async { Ok(config.clone()) })
            .await
            .unwrap();
        assert!(restarted.running);
        let admitted = client.connect(target).await.unwrap();
        assert_eq!(admitted.selected_path(), Some(NetworkPath::Direct));
        drop(admitted);
        client.close().await;
        relay
            .set_enabled(false, String::new(), async { Ok(config.clone()) })
            .await
            .unwrap();
    }

    pub(super) fn synthetic_chunk(seconds: u32) -> Vec<u8> {
        let pcm = crate::relay_wav::speech_fixture(seconds);
        WhisperCompatProvider::build_wav(&pcm, SAMPLE_RATE)
    }

    pub(super) fn serve_speech_stub(stub: &TcpListener, delay: Duration) -> u32 {
        stub.set_nonblocking(true).unwrap();
        let deadline = std::time::Instant::now() + Duration::from_secs(20);
        let mut stream = loop {
            match stub.accept() {
                Ok((stream, _)) => break stream,
                Err(error) if error.kind() == io::ErrorKind::WouldBlock => {
                    assert!(
                        std::time::Instant::now() < deadline,
                        "local Speech request never arrived"
                    );
                    std::thread::sleep(Duration::from_millis(10));
                }
                Err(error) => panic!("local Speech accept failed: {error}"),
            }
        };
        stream.set_nonblocking(false).unwrap();
        stream
            .set_read_timeout(Some(Duration::from_secs(10)))
            .unwrap();
        let mut reader = BufReader::new(&mut stream);
        let mut line = String::new();
        reader.read_line(&mut line).unwrap();
        assert!(line.starts_with("POST /v1/audio/transcriptions "));
        let mut length = None;
        loop {
            line.clear();
            assert!(reader.read_line(&mut line).unwrap() > 0);
            if line == "\r\n" {
                break;
            }
            if let Some(value) = line.to_ascii_lowercase().strip_prefix("content-length:") {
                length = Some(value.trim().parse::<usize>().unwrap());
            }
        }
        let mut body = vec![0; length.unwrap()];
        reader.read_exact(&mut body).unwrap();
        let wav_start = body.windows(4).position(|bytes| bytes == b"RIFF").unwrap();
        assert!(body.windows(9).any(|bytes| bytes == b"test-only"));
        let pcm_size = u32::from_le_bytes(body[wav_start + 40..wav_start + 44].try_into().unwrap());
        let wav = &body[wav_start..wav_start + 44 + pcm_size as usize];
        assert_eq!(
            crate::relay_wav::canonical_pcm(wav).unwrap().len(),
            pcm_size as usize
        );
        assert_eq!(pcm_size % (SAMPLE_RATE * 2), 0);
        let seconds = pcm_size / (SAMPLE_RATE * 2);
        let answer =
            serde_json::json!({ "text": format!("Local speech chunk of {seconds} seconds.") })
                .to_string();
        // Keep the first overlapping request active while its peer is uploaded.
        std::thread::sleep(delay);
        write!(stream, "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{answer}", answer.len()).unwrap();
        seconds
    }
}
