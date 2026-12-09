use super::*;
use crate::credentials::{CredentialSecretReader, CredentialVault};
use base64::{engine::general_purpose::STANDARD, Engine};
use serde_json::{json, Value};

const SIGN_IN: &str = "Sign in again";
const OFFLINE: &str = "Offline";

#[derive(Clone, Copy, Default, Deserialize, Serialize, PartialEq)]
#[serde(rename_all = "lowercase")]
pub(super) enum PresencePath {
    #[default]
    Unknown,
    Lan,
    Tailscale,
    Relay,
}

#[derive(Clone, Deserialize, Serialize, PartialEq)]
pub(super) struct Registration {
    pub(super) origin: String,
    pub(super) username: String,
    pub(super) host: EndpointId,
    pub(super) name: String,
    pub(super) relay_url: String,
    pub(super) grants: HashMap<EndpointId, String>,
    #[serde(default, skip_serializing_if = "HashSet::is_empty")]
    pub(super) awaiting_validation: HashSet<EndpointId>,
    #[serde(default)]
    pub(super) last_path: PresencePath,
    pub(super) checked_at: Option<i64>,
    pub(super) suspended: bool,
}

pub(super) struct CloudHost {
    relay: Option<Host>,
    direct: Option<Host>,
    clients: ApprovedClients,
    settings: CloudListenerSettings,
    authorization: Arc<std::sync::Mutex<AuthorizationCache>>,
    grants: HashMap<EndpointId, String>,
}

#[derive(PartialEq, Eq)]
struct CloudListenerSettings {
    origin: String,
    relay_url: String,
    direct_bind: SocketAddr,
    wildcard: bool,
    host: EndpointId,
    token: Option<String>,
}

impl CloudHost {
    pub(super) async fn shutdown(self) -> Result<()> {
        let relay = async {
            if let Some(host) = self.relay {
                host.shutdown().await?;
            }
            Ok::<_, anyhow::Error>(())
        };
        let direct = async {
            if let Some(host) = self.direct {
                host.shutdown().await?;
            }
            Ok::<_, anyhow::Error>(())
        };
        let (relay, direct) = tokio::join!(relay, direct);
        relay.and(direct)
    }
}

const AUTHORIZATION_TTL: Duration = Duration::from_secs(30 * 60);

#[derive(Default)]
struct AuthorizationCache {
    generation: u64,
    accepted: HashMap<EndpointId, tokio::time::Instant>,
}

impl AuthorizationCache {
    fn fresh(&self, peer: EndpointId, now: tokio::time::Instant) -> bool {
        self.accepted.get(&peer).is_some_and(|until| now < *until)
    }

    fn reset(&mut self) {
        self.generation += 1;
        self.accepted.clear();
    }
}

const MONITOR_BASE_SECS: u64 = 5;
const MONITOR_MAX_BACKOFF_SECS: u64 = 30;

fn monitor_backoff(consecutive_failures: u32) -> Duration {
    let shift = consecutive_failures.min(4);
    let secs = MONITOR_BASE_SECS
        .saturating_mul(1u64 << shift)
        .min(MONITOR_MAX_BACKOFF_SECS);
    Duration::from_secs(secs)
}

pub(crate) fn host_platform() -> &'static str {
    #[cfg(target_os = "windows")]
    {
        "Windows"
    }
    #[cfg(target_os = "macos")]
    {
        "macOS"
    }
    #[cfg(not(any(target_os = "macos", target_os = "windows")))]
    {
        "Linux"
    }
}

#[derive(Clone)]
pub(super) struct Client {
    origin: String,
    http: reqwest::Client,
    pub(super) token: Option<String>,
    authorization: Option<Arc<std::sync::Mutex<AuthorizationCache>>>,
    pub(super) advertise_direct: bool,
}

#[derive(Debug)]
struct MissingSession;
impl std::fmt::Display for MissingSession {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(SIGN_IN)
    }
}
impl std::error::Error for MissingSession {}

#[derive(Debug)]
struct AuthResponseStatus(u16);

impl std::fmt::Display for AuthResponseStatus {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "Account auth HTTP {}", self.0)
    }
}

impl std::error::Error for AuthResponseStatus {}

impl Client {
    pub(super) fn new(api: &str) -> Result<Self> {
        let url = url::Url::parse(api)?;
        ensure!(
            url.host().is_some()
                && url.path() == "/"
                && url.username().is_empty()
                && url.password().is_none()
                && url.fragment().is_none()
                && url.query().is_none(),
            "Invalid API origin"
        );
        ensure!(
            url.scheme() == "https"
                || (url.scheme() == "http"
                    && matches!(url.host_str(), Some("localhost" | "127.0.0.1"))),
            "Local HTTP or HTTPS required"
        );
        Ok(Self {
            origin: url.origin().ascii_serialization(),
            http: crate::http_client::scoped(
                reqwest::Client::builder()
                    .connect_timeout(Duration::from_secs(8))
                    .timeout(Duration::from_secs(15))
                    .redirect(reqwest::redirect::Policy::none()),
                url.as_str(),
            )
            .build()?,
            token: None,
            authorization: None,
            advertise_direct: true,
        })
    }

    pub(super) fn with_authorization_cache(&self) -> Self {
        Self {
            authorization: Some(Arc::new(std::sync::Mutex::default())),
            ..self.clone()
        }
    }

    async fn load_session(&mut self) -> Result<()> {
        let origin = self.origin.clone();
        self.token = crate::credentials::relay_credential(move || {
            SystemCredentialVault.get_secret("account-dev", &origin)
        })
        .await?;
        Ok(())
    }

    async fn rpc(&self, method: &str, body: Value, authenticated: bool) -> Result<Value> {
        let mut request = self
            .http
            .post(format!("{}/koel.cloud.v1.{}", self.origin, method))
            .header("Connect-Protocol-Version", "1")
            .json(&body);
        if method == "PairingService/AuthorizeClient" {
            request = request.timeout(Duration::from_secs(4));
        }
        if authenticated {
            request = request.bearer_auth(self.token.as_ref().ok_or(MissingSession)?);
        }
        let response = request.send().await?;
        if method == "DeviceService/Register" {
            match response.status() {
                reqwest::StatusCode::CONFLICT => {
                    anyhow::bail!("This device is registered to another account")
                }
                reqwest::StatusCode::FORBIDDEN => anyhow::bail!("This device has been revoked"),
                _ => {}
            }
        }
        let response = response.error_for_status()?;
        ensure!(
            response.status().is_success(),
            "Unexpected account service redirect"
        );
        Ok(response.json().await?)
    }

    async fn auth_rpc(&self, method: &str, fields: Value) -> Result<Value> {
        self.rpc(method, fields, false).await.map_err(|error| {
            if let Some(status) = error
                .downcast_ref::<reqwest::Error>()
                .and_then(|e| e.status())
            {
                AuthResponseStatus(status.as_u16()).into()
            } else {
                error
            }
        })
    }

    async fn prove(&self, key: &SecretKey) -> Result<Value> {
        let endpoint = key.public().to_string();
        let response = self
            .rpc(
                "DeviceService/Challenge",
                json!({"endpoint":endpoint}),
                true,
            )
            .await?;
        let challenge = response["challenge"]
            .as_str()
            .context("Missing challenge")?;
        Ok(json!({
            "endpoint": endpoint,
            "challenge": challenge,
            "signature": STANDARD.encode(key.sign(challenge.as_bytes()).to_bytes()),
        }))
    }

    async fn register(&self, key: &SecretKey, name: &str, is_host: bool) -> Result<()> {
        let mut proof = self.prove(key).await?;
        proof["name"] = json!(name);
        proof["platform"] = json!(host_platform());
        proof["role"] = json!(if is_host { "host" } else { "client" });
        self.rpc("DeviceService/Register", proof, true).await?;
        Ok(())
    }

    async fn consolidate(&self, key: &SecretKey) -> Result<()> {
        let proof = self.prove(key).await?;
        self.rpc("DeviceService/Consolidate", proof, true).await?;
        Ok(())
    }

    async fn set_role(&self, host: bool) -> Result<()> {
        self.rpc(
            "DeviceService/SetRole",
            json!({"role": if host {"host"} else {"client"}}),
            true,
        )
        .await?;
        Ok(())
    }

    pub(super) async fn authorize(
        &self,
        peer: EndpointId,
    ) -> std::result::Result<(), HandlerError> {
        let start = tokio::time::Instant::now();
        let generation = if let Some(cache) = &self.authorization {
            let cache = cache.lock().map_err(|_| HandlerError)?;
            if cache.fresh(peer, start) {
                tracing::info!(cached = true, account_ms = 0, "Koel Cloud authorization");
                return Ok(());
            }
            Some(cache.generation)
        } else {
            None
        };
        let result = self
            .rpc(
                "PairingService/AuthorizeClient",
                json!({"client": peer.to_string()}),
                true,
            )
            .await;
        tracing::info!(
            cached = false,
            account_ms = start.elapsed().as_millis(),
            success = result.is_ok(),
            "Koel Cloud authorization"
        );
        if let (Some(cache), Some(generation)) = (&self.authorization, generation) {
            let mut cache = cache.lock().map_err(|_| HandlerError)?;
            // A refresh may have revoked or replaced the grant while the RPC was in flight.
            if cache.generation != generation {
                return Err(HandlerError);
            }
            if result.is_ok() {
                cache.accepted.insert(peer, start + AUTHORIZATION_TTL);
            } else {
                cache.accepted.remove(&peer);
            }
        }
        result.map(|_| ()).map_err(|_| HandlerError)
    }

    async fn validate(&self, registration: &Registration, speech_ready: bool) -> Result<Approved> {
        self.rpc(
            "DeviceService/Heartbeat",
            json!({"path": registration.last_path, "speechReady": speech_ready}),
            true,
        )
        .await?;
        let directory = self
            .rpc(
                "PairingService/ListApproved",
                json!({"host":registration.host}),
                true,
            )
            .await?;
        let approved: Approved = serde_json::from_value(directory)?;
        ensure!(
            approved.username == registration.username,
            "Account changed. Register this device again."
        );
        Ok(approved)
    }
}

#[derive(Deserialize)]
struct Approved {
    username: String,
    #[serde(default)]
    requests: Vec<ApprovedPair>,
}
#[derive(Deserialize)]
struct ApprovedPair {
    id: String,
    client: EndpointId,
    host: EndpointId,
    status: String,
}

enum Validation {
    Online(Approved),
    Offline,
    Expired,
    Rejected,
}
impl Validation {
    fn from_result(result: Result<Approved>) -> Self {
        let err = match result {
            Ok(rows) => return Self::Online(rows),
            Err(err) => err,
        };
        if err.is::<MissingSession>() {
            return Self::Expired;
        }
        if let Some(err) = err.downcast_ref::<reqwest::Error>() {
            if err.status() == Some(reqwest::StatusCode::UNAUTHORIZED) {
                return Self::Expired;
            }
            if err.is_timeout()
                || err.is_connect()
                || err.status().is_some_and(|s| s.is_server_error())
            {
                return Self::Offline;
            }
        }
        Self::Rejected
    }
}

impl Registration {
    fn validate(
        &mut self,
        result: Validation,
        now: i64,
    ) -> (HashSet<EndpointId>, Option<&'static str>) {
        let mut active = false;
        let warning = match result {
            Validation::Online(directory) if directory.username == self.username => {
                self.grants = directory
                    .requests
                    .into_iter()
                    .filter(|row| row.host == self.host && row.status == "approved")
                    .map(|row| (row.client, row.id))
                    .collect();
                self.awaiting_validation.clear();
                // Persist at most once per minute. Rounding down only shortens the offline lease.
                self.checked_at = Some(now - now.rem_euclid(60));
                self.suspended = false;
                active = true;
                None
            }
            Validation::Offline => Some(if self.suspended { SIGN_IN } else { OFFLINE }),
            Validation::Expired => {
                self.suspended = true;
                Some(SIGN_IN)
            }
            Validation::Rejected | Validation::Online(_) => {
                self.checked_at = None;
                Some("Account validation failed. Check the account and this device’s registration.")
            }
        };
        let clients = if active {
            self.grants
                .keys()
                .filter(|c| !self.awaiting_validation.contains(*c))
                .copied()
                .collect()
        } else {
            HashSet::new()
        };
        (clients, warning)
    }
}

fn identity(relay: &RelayHost, settings: &Settings) -> Result<SecretKey> {
    let path = relay
        .data_dir
        .join(crate::relay_client::ACCOUNT_IDENTITY_FILE);
    if path.try_exists()? {
        return read_identity(&path);
    }
    if let Some(registration) = &settings.account {
        let lan_path = settings
            .identity
            .clone()
            .unwrap_or_else(|| relay.data_dir.join("relay-host.key"));
        let key = read_identity(&lan_path)?;
        ensure!(
            key.public() == registration.host,
            "This device’s saved account key does not match"
        );
        return persist_account_key(&path, &key);
    }
    let legacy_path = relay
        .data_dir
        .join(crate::relay_client::CLIENT_IDENTITY_FILE);
    if legacy_path.try_exists()? {
        return persist_account_key(&path, &read_identity(&legacy_path)?);
    }
    load_or_create_identity(&path)
}

fn persist_account_key(path: &Path, key: &SecretKey) -> Result<SecretKey> {
    let mut file =
        tempfile::NamedTempFile::new_in(path.parent().context("Account identity directory")?)?;
    file.write_all(&key.to_bytes())?;
    file.as_file().sync_all()?;
    match file.persist_noclobber(path) {
        Ok(_) => Ok(key.clone()),
        Err(error) if error.error.kind() == std::io::ErrorKind::AlreadyExists => {
            read_identity(path)
        }
        Err(error) => Err(error.into()),
    }
}

async fn stop_cloud(rt: &mut Runtime) -> Result<()> {
    if let Some(cloud) = rt.cloud.take() {
        cloud.shutdown().await?;
    }
    Ok(())
}

async fn update_host(
    relay: &RelayHost,
    rt: &mut Runtime,
    clients: HashSet<EndpointId>,
    access: &Client,
) -> Result<()> {
    if rt.settings.enabled != Some(true)
        || rt.cloud_warning.is_some()
        || (clients.is_empty() && rt.cloud.is_none())
    {
        return stop_cloud(rt).await;
    }
    // Network reconciliation uses the applied snapshot, even if a newer save is
    // still being debounced. Reloading always shuts down the old cloud listeners.
    let Some((config, checks)) = rt.model_config.clone() else {
        return stop_cloud(rt).await;
    };
    let account = rt
        .settings
        .account
        .as_ref()
        .context("Register this device")?;
    let mut direct_settings = rt.settings.clone();
    let bind = direct_settings
        .bind
        .context("Configure this device’s Wi-Fi address")?;
    let port = bind
        .port()
        .checked_add(1)
        .context("Choose a different UDP port")?;
    let direct_bind = SocketAddr::new(bind.ip(), port);
    direct_settings.bind = Some(direct_bind);
    let wildcard = rt.tailnet().is_some();
    let settings = CloudListenerSettings {
        origin: access.origin.clone(),
        relay_url: account.relay_url.clone(),
        direct_bind,
        wildcard,
        host: account.host,
        token: access.token.clone(),
    };
    if let Some(cloud) = rt.cloud.as_mut().filter(|cloud| cloud.settings == settings) {
        let changed = *cloud
            .clients
            .read()
            .map_err(|_| anyhow!("Admission unavailable"))?
            != clients;
        if changed || cloud.grants != account.grants {
            let mut authorization = cloud
                .authorization
                .lock()
                .map_err(|_| anyhow!("Authorization unavailable"))?;
            if changed {
                for host in cloud.direct.iter().chain(&cloud.relay) {
                    host.replace_clients(&clients);
                }
            }
            authorization.reset();
        }
        cloud.grants.clone_from(&account.grants);
        return Ok(());
    }
    let grants = account.grants.clone();
    stop_cloud(rt).await?;
    if clients.is_empty() {
        return Ok(());
    }
    let key = identity(relay, &rt.settings)?;
    ensure!(
        key.public() == settings.host,
        "Host identity changed. Register this device again."
    );
    let clients = Arc::new(RwLock::new(clients));
    let access = access.with_authorization_cache();
    let authorization = access
        .authorization
        .clone()
        .expect("new authorization cache");
    let direct_result = async {
        let node = Node::bind(
            key.clone(),
            Transport::Lan {
                bind: listener_address(direct_bind, wildcard)?,
            },
        )
        .await?;
        bind_host(
            &relay.data_dir,
            &direct_settings,
            wildcard,
            rt.tailscale.subscribe(),
            &config,
            clients.clone(),
            rt.models.clone(),
            checks.clone(),
            rt.pairing.clone(),
            rt.last_path.clone(),
            Some(node),
            Some(access.clone()),
        )
        .await
    }
    .await;
    if direct_result.is_err() {
        tracing::warn!("Koel Cloud direct listener unavailable");
    }
    let relay_result = async {
        let url = settings.relay_url.parse()?;
        let node = match fs::read(relay.data_dir.join("relay-ca.der")) {
            Ok(ca) => Node::bind_dev_relay(key, url, ca).await?,
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => {
                Node::bind(key, Transport::RelayOnly { url }).await?
            }
            Err(err) => return Err(err).context("Could not read configured relay CA"),
        };
        bind_host(
            &relay.data_dir,
            &direct_settings,
            wildcard,
            rt.tailscale.subscribe(),
            &config,
            clients.clone(),
            rt.models.clone(),
            checks.clone(),
            rt.pairing.clone(),
            rt.last_path.clone(),
            Some(node),
            Some(Client {
                advertise_direct: direct_result.is_ok(),
                ..access.clone()
            }),
        )
        .await
    }
    .await;
    let (relay, direct) = match (relay_result, direct_result) {
        (Ok(relay), Ok(direct)) => (Some(relay), Some(direct)),
        (Ok(relay), Err(_)) => (Some(relay), None),
        (Err(_), Ok(direct)) => (None, Some(direct)),
        (Err(error), Err(_)) => return Err(error).context("Could not start Koel Cloud relay"),
    };
    rt.cloud = Some(CloudHost {
        relay,
        direct,
        clients,
        settings,
        authorization,
        grants,
    });
    Ok(())
}

fn speech_ready(settings: &Settings, config: &AppConfig) -> bool {
    if settings.enabled != Some(true) || settings.bind.is_none() {
        return false;
    }
    let preset = config.active_speech_preset();
    preset.id == config.active_speech_preset_id && relay_speech_preset_ready(preset)
}

/// Account commands and the monitor serialize through account_lock. LAN operations can continue during RPCs.
pub(super) async fn reconcile(relay: &RelayHost, client: &Client) -> Result<()> {
    let (mut registration, hosting, speech_ready) = {
        let rt = relay.runtime.lock().await;
        let Some(mut account) = rt.settings.account.clone() else {
            return Ok(());
        };
        ensure!(account.origin == client.origin, "Account origin changed");
        if let Some(path) = *rt.last_path.borrow() {
            account.last_path = path;
        }
        (
            account,
            rt.settings.enabled == Some(true),
            rt.host.is_some()
                && rt
                    .model_config
                    .as_ref()
                    .is_some_and(|(config, _)| speech_ready(&rt.settings, config)),
        )
    };
    let validation = async {
        client.set_role(hosting).await?;
        if hosting {
            client.validate(&registration, speech_ready).await
        } else {
            client
                .rpc(
                    "DeviceService/Heartbeat",
                    json!({"path":registration.last_path}),
                    true,
                )
                .await?;
            Ok(Approved {
                username: registration.username.clone(),
                requests: Vec::new(),
            })
        }
    }
    .await;
    let result = Validation::from_result(validation);
    let (clients, warning) = registration.validate(result, chrono::Utc::now().timestamp());
    let mut rt = relay.runtime.lock().await;
    rt.cloud_warning = warning.map(str::to_owned);
    if rt.settings.account.as_ref() != Some(&registration) {
        rt.settings.account = Some(registration);
        rt.account_save_pending = true;
    }
    if rt.account_save_pending {
        if let Err(e) = rt.settings.save(&relay.settings_file) {
            stop_cloud(&mut rt).await?;
            return Err(e);
        }
        rt.account_save_pending = false;
    }
    update_host(relay, &mut rt, clients, client).await
}

pub(super) async fn refresh_role(app: &tauri::AppHandle) -> Result<()> {
    let relay = app.state::<RelayHost>();
    let Some(origin) = relay
        .runtime
        .lock()
        .await
        .settings
        .account
        .as_ref()
        .map(|account| account.origin.clone())
    else {
        return Ok(());
    };
    let mut client = Client::new(&origin)?;
    client.load_session().await?;
    let _operation = relay.account_lock.lock().await;
    reconcile(&relay, &client).await?;
    let _ = app.emit("relay-pairing-changed", ());
    Ok(())
}

pub(super) fn start_monitor(app: tauri::AppHandle) {
    tauri::async_runtime::spawn(async move {
        let relay = app.state::<RelayHost>();
        let mut consecutive_failures = 0u32;
        loop {
            let mut failed = false;
            let mut state_changed = false;
            {
                let (origin, prev_cloud_running, prev_grants) = {
                    let rt = relay.runtime.lock().await;
                    (
                        rt.settings.account.as_ref().map(|a| a.origin.clone()),
                        rt.cloud.is_some(),
                        rt.settings
                            .account
                            .as_ref()
                            .map(|a| a.grants.clone())
                            .unwrap_or_default(),
                    )
                };
                if let Some(origin) = origin {
                    let result: Result<()> = async {
                        let mut client = Client::new(&origin)?;
                        client.load_session().await?;
                        let _operation = relay.account_lock.lock().await;
                        reconcile(&relay, &client).await
                    }
                    .await;
                    if let Err(e) = result {
                        failed = true;
                        tracing::warn!(error = %e, "Koel Cloud host monitor tick failed");
                        let mut rt = relay.runtime.lock().await;
                        let _ = stop_cloud(&mut rt).await;
                        rt.cloud_warning = Some(e.to_string());
                    }
                    let rt = relay.runtime.lock().await;
                    let next_grants = rt
                        .settings
                        .account
                        .as_ref()
                        .map(|a| a.grants.clone())
                        .unwrap_or_default();
                    state_changed =
                        rt.cloud.is_some() != prev_cloud_running || next_grants != prev_grants;
                }
            }
            if state_changed {
                let _ = app.emit("relay-pairing-changed", ());
            }
            if failed {
                consecutive_failures = consecutive_failures.saturating_add(1);
            } else {
                consecutive_failures = 0;
            }
            tokio::time::sleep(monitor_backoff(consecutive_failures)).await;
        }
    });
}

#[tauri::command]
pub async fn cloud_account(
    app: tauri::AppHandle,
    config: tauri::State<'_, ConfigManager>,
    relay: tauri::State<'_, RelayHost>,
    api: String,
    action: String,
    fields: Value,
) -> Result<Value, Value> {
    let client_device = app.state::<crate::relay_client::RelayClient>();
    let result = run(&relay, &client_device, &api, &action, fields)
        .await
        .map_err(|e| match e.downcast_ref::<AuthResponseStatus>() {
            Some(status) => json!({ "status": status.0 }),
            None => json!(e.to_string()),
        });
    if result.is_ok()
        && matches!(
            action.as_str(),
            "approve" | "revoke" | "remove" | "register" | "signout" | "newAccountKey"
        )
    {
        if matches!(action.as_str(), "signout" | "newAccountKey") {
            client_device
                .on_host_account_change(true)
                .await
                .map_err(|e| json!(e.to_string()))?;
            crate::relay_client::clear_account_speech_presets(&app, &config)
                .await
                .map_err(|e| json!(e.to_string()))?;
        }
        let _ = app.emit("relay-pairing-changed", ());
    }
    result
}

fn account_status_value(rt: &Runtime) -> Value {
    let (host_endpoint, approved_clients) = match rt.settings.account.as_ref() {
        Some(account) => {
            let mut rows: Vec<Value> = account
                .grants
                .iter()
                .map(|(endpoint, pairing_id)| {
                    json!({
                        "endpoint": endpoint,
                        "pairingId": pairing_id,
                        "validated": !account.awaiting_validation.contains(endpoint),
                    })
                })
                .collect();
            rows.sort_by(|a, b| a["endpoint"].as_str().cmp(&b["endpoint"].as_str()));
            (Some(account.host), rows)
        }
        None => (None, Vec::new()),
    };
    json!({
        "warning": rt.cloud_warning,
        "expired": rt.settings.account.as_ref().is_some_and(|a| a.suspended),
        "hostEndpoint": host_endpoint,
        "cloudRunning": rt.cloud.is_some(),
        "cloudRelay": rt.cloud.as_ref().is_some_and(|host| host.relay.is_some()),
        "cloudDirect": rt.cloud.as_ref().is_some_and(|host| host.direct.is_some()),
        "approvedClients": approved_clients,
    })
}

async fn run(
    relay: &RelayHost,
    client_device: &crate::relay_client::RelayClient,
    api: &str,
    action: &str,
    fields: Value,
) -> Result<Value> {
    let mut client = Client::new(api)?;
    if action == "status" {
        let rt = relay.runtime.lock().await;
        return Ok(account_status_value(&rt));
    }
    if let Some(method) = match action {
        "session" => Some("AuthService/GetSession"),
        "list" => Some("DeviceService/List"),
        "pending" => Some("PairingService/ListPending"),
        _ => None,
    } {
        client.load_session().await?;
        let mut result = client.rpc(method, fields, true).await?;
        if action == "list" {
            let rt = relay.runtime.lock().await;
            if let Some(registration) = &rt.settings.account {
                result["localEndpoint"] = json!(registration.host);
            } else if let Some((endpoint, _)) = client_device.legacy_registered_device().await {
                result["localEndpoint"] = json!(endpoint);
            }
        }
        return Ok(result);
    }
    if !matches!(action, "signin" | "google" | "createAccount") {
        client.load_session().await?;
    }
    let _operation = if matches!(action, "signin" | "google" | "linkGoogle" | "signout") {
        None
    } else {
        Some(relay.account_lock.lock().await)
    };
    ensure!(
        relay.runtime.lock().await.readable,
        "Could not read the saved Relay settings"
    );
    match action {
        "createAccount" => {
            return client.auth_rpc("AuthService/Register", fields).await;
        }
        "signin" | "google" | "linkGoogle" => {
            let response = if action == "signin" {
                client
                    .auth_rpc("AuthService/SignInWithPassword", fields.clone())
                    .await?
            } else {
                ensure!(
                    client.origin == "https://api-dev.koelony.com",
                    "Google sign-in requires the Koel Cloud API"
                );
                let challenge = client
                    .auth_rpc("AuthService/BeginGoogleSignIn", json!({}))
                    .await?;
                let grant =
                    super::google::authorize(challenge["nonce"].as_str().context("Missing nonce")?)
                        .await?;
                client
                    .rpc(
                        "AuthService/SignInWithGoogle",
                        grant,
                        action == "linkGoogle",
                    )
                    .await
                    .map_err(|error| {
                        if error
                            .downcast_ref::<reqwest::Error>()
                            .and_then(|e| e.status())
                            == Some(reqwest::StatusCode::FORBIDDEN)
                        {
                            anyhow::anyhow!("This Google account is not allowed.")
                        } else {
                            error
                        }
                    })?
            };
            let user = response["username"]
                .as_str()
                .or_else(|| fields["username"].as_str())
                .context("Missing username")?
                .to_owned();
            let token = response["token"]
                .as_str()
                .context("Missing session")?
                .to_owned();
            let origin = client.origin.clone();
            let stored_token = token.clone();
            crate::credentials::relay_credential(move || {
                SystemCredentialVault.set_secret("account-dev", &origin, &stored_token)
            })
            .await?;
            let _operation = relay.account_lock.lock().await;
            let (old, hosting) = {
                let rt = relay.runtime.lock().await;
                (
                    rt.settings.account.clone(),
                    rt.settings.enabled == Some(true),
                )
            };
            if let Some(old) = old {
                if old.origin == client.origin && old.username == user {
                    client.token = Some(token.clone());
                    let key = identity(relay, &relay.runtime.lock().await.settings)?;
                    if key.public() != old.host {
                        clear_registration(relay).await?;
                    } else if let Err(err) = client.register(&key, &old.name, hosting).await {
                        // A revoked host may still use Account to manage its other devices.
                        if err
                            .downcast_ref::<reqwest::Error>()
                            .and_then(|e| e.status())
                            == Some(reqwest::StatusCode::BAD_REQUEST)
                        {
                            clear_registration(relay).await?;
                        } else {
                            return Err(err);
                        }
                    }
                } else {
                    clear_registration(relay).await?;
                }
            }
            client.token = Some(token);
            let current_registration = relay.runtime.lock().await.settings.account.clone();
            if current_registration.is_none() {
                if let Some((endpoint, name)) = client_device.legacy_registered_device().await {
                    let saved_relay = client_device.account_relay_url().await;
                    let mut rt = relay.runtime.lock().await;
                    let key = identity(relay, &rt.settings)?;
                    if key.public() == endpoint {
                        drop(rt);
                        if client.register(&key, &name, hosting).await.is_ok() {
                            rt = relay.runtime.lock().await;
                            rt.settings.account = Some(Registration {
                                origin: client.origin.clone(),
                                username: user.clone(),
                                host: endpoint,
                                name,
                                relay_url: saved_relay,
                                grants: HashMap::new(),
                                awaiting_validation: HashSet::new(),
                                last_path: PresencePath::Unknown,
                                checked_at: None,
                                suspended: false,
                            });
                            rt.settings.save(&relay.settings_file)?;
                        }
                    }
                }
            } else if let Some(registration) = current_registration {
                let canonical = registration.host;
                if let Some((legacy, _)) = client_device.legacy_registered_device().await {
                    if canonical != legacy {
                        let key = read_identity(
                            &relay
                                .data_dir
                                .join(crate::relay_client::CLIENT_IDENTITY_FILE),
                        )?;
                        ensure!(
                            key.public() == legacy,
                            "The previous device key does not match"
                        );
                        client.consolidate(&key).await?;
                        client_device
                            .remember_account_device(
                                canonical,
                                client.origin.clone(),
                                registration.relay_url,
                                registration.name,
                            )
                            .await?;
                    }
                }
            }
            reconcile(relay, &client).await?;
            return Ok(json!({
                "username": user,
                "displayName": response.get("displayName"),
                "email": response.get("email"),
            }));
        }
        "signout" => {
            {
                let _operation = relay.account_lock.lock().await;
                clear_registration(relay).await?;
                client.rpc("AuthService/SignOut", json!({}), true).await?;
            }
            let origin = client.origin.clone();
            crate::credentials::relay_credential(move || {
                SystemCredentialVault.remove_secret("account-dev", &origin)
            })
            .await?;
        }
        "register" => {
            let name = fields["name"].as_str().context("Missing name")?;
            let relay_url = fields["relay"]
                .as_str()
                .unwrap_or(crate::relay_client::DEFAULT_RELAY_URL);
            let (key, hosting) = {
                let rt = relay.runtime.lock().await;
                (
                    identity(relay, &rt.settings)?,
                    rt.settings.enabled == Some(true),
                )
            };
            let session = client
                .rpc("AuthService/GetSession", json!({}), true)
                .await?;
            let username = session["username"]
                .as_str()
                .context("Missing account name")?;
            client.register(&key, name, hosting).await?;
            if let Some((legacy, _)) = client_device.legacy_registered_device().await {
                if legacy != key.public() {
                    let old_key = read_identity(
                        &relay
                            .data_dir
                            .join(crate::relay_client::CLIENT_IDENTITY_FILE),
                    )?;
                    ensure!(
                        old_key.public() == legacy,
                        "The previous device key does not match"
                    );
                    client.consolidate(&old_key).await?;
                }
            }
            let mut rt = relay.runtime.lock().await;
            if rt
                .settings
                .account
                .as_ref()
                .is_some_and(|a| a.relay_url != relay_url)
            {
                stop_cloud(&mut rt).await?;
            }
            let existing = rt.settings.account.as_mut().filter(|a| {
                a.host == key.public() && a.origin == client.origin && a.username == username
            });
            if let Some(existing) = existing {
                existing.name = name.into();
                existing.relay_url = relay_url.into();
            } else {
                stop_cloud(&mut rt).await?;
                rt.settings.account = Some(Registration {
                    origin: client.origin.clone(),
                    username: username.into(),
                    host: key.public(),
                    name: name.into(),
                    relay_url: relay_url.into(),
                    grants: HashMap::new(),
                    awaiting_validation: HashSet::new(),
                    last_path: PresencePath::Unknown,
                    checked_at: None,
                    suspended: false,
                });
            }
            rt.settings.save(&relay.settings_file)?;
            drop(rt);
            client_device
                .remember_account_device(
                    key.public(),
                    client.origin.clone(),
                    relay_url.into(),
                    name.into(),
                )
                .await?;
            reconcile(relay, &client).await?;
            return Ok(json!({"endpoint":key.public()}));
        }
        "newAccountKey" => {
            clear_registration(relay).await?;
            let path = relay
                .data_dir
                .join(crate::relay_client::ACCOUNT_IDENTITY_FILE);
            let key = SecretKey::generate();
            let mut file = tempfile::NamedTempFile::new_in(&relay.data_dir)?;
            file.write_all(&key.to_bytes())?;
            file.as_file().sync_all()?;
            file.persist(path)?;
        }
        "remove" => return client.rpc("DeviceService/Remove", fields, true).await,
        "rename" => {
            let name = fields["name"]
                .as_str()
                .context("Missing device name")?
                .trim()
                .to_owned();
            let endpoint =
                parse_endpoint_id(fields["endpoint"].as_str().context("Missing endpoint")?)?;
            client.rpc("DeviceService/Rename", fields, true).await?;
            let mut rt = relay.runtime.lock().await;
            if let Some(account) = rt
                .settings
                .account
                .as_mut()
                .filter(|a| a.host == endpoint && a.origin == client.origin)
            {
                account.name = name;
                rt.settings.save(&relay.settings_file)?;
            }
        }
        "approve" => {
            let id = fields["id"].as_str().context("Missing request ID")?;
            let pending = client
                .rpc("PairingService/ListPending", json!({}), true)
                .await?;
            let row = pending["requests"]
                .as_array()
                .and_then(|rows| rows.iter().find(|r| r["id"] == id))
                .context("Request expired")?;
            let endpoint = parse_endpoint_id(row["client"].as_str().context("Missing client")?)?;
            let host = parse_endpoint_id(row["host"].as_str().context("Missing host")?)?;
            approve(relay, &client, host, endpoint, id).await?;
            reconcile(relay, &client).await?;
        }
        "relayUrl" => {
            let url = fields["relay"].as_str().context("Missing relay URL")?;
            let parsed = url::Url::parse(url)?;
            ensure!(
                parsed.scheme() == "https"
                    && parsed.host().is_some()
                    && parsed.username().is_empty()
                    && parsed.password().is_none()
                    && parsed.fragment().is_none()
                    && parsed.query().is_none(),
                "Invalid relay URL"
            );
            let mut rt = relay.runtime.lock().await;
            if let Some(account) = rt.settings.account.as_mut() {
                ensure!(account.origin == client.origin, "Different account origin");
                if account.relay_url != url {
                    account.relay_url = url.into();
                    stop_cloud(&mut rt).await?;
                    rt.settings.save(&relay.settings_file)?;
                }
            }
        }
        "deny" | "revoke" => {
            let method = if action == "deny" {
                "PairingService/Deny"
            } else {
                "DeviceService/Revoke"
            };
            let response = client.rpc(method, fields, true).await?;
            if action == "revoke" {
                reconcile(relay, &client).await?;
            }
            return Ok(response);
        }
        _ => anyhow::bail!("Unknown account action"),
    }
    Ok(json!({}))
}

/// Write the host's decision before confirming it remotely. Only a matching service
/// record can activate it, including after a crash between these two writes.
pub(super) async fn approve(
    relay: &RelayHost,
    client: &Client,
    host: EndpointId,
    endpoint: EndpointId,
    id: &str,
) -> Result<()> {
    {
        let mut rt = relay.runtime.lock().await;
        ensure!(
            rt.readable && rt.settings.enabled == Some(true),
            "Enable the local Relay host first"
        );
        let mut next = rt.settings.clone();
        let registration = next
            .account
            .as_mut()
            .context("Register this device first")?;
        ensure!(
            registration.origin == client.origin && registration.host == host,
            "Different account host"
        );
        registration.grants.insert(endpoint, id.to_owned());
        registration.awaiting_validation.insert(endpoint);
        next.save(&relay.settings_file)?;
        rt.settings = next;
    }
    client
        .rpc("PairingService/Approve", json!({"id":id}), true)
        .await?;
    Ok(())
}

async fn clear_registration(relay: &RelayHost) -> Result<()> {
    let mut rt = relay.runtime.lock().await;
    stop_cloud(&mut rt).await?;
    rt.settings.account = None;
    rt.cloud_warning = None;
    rt.settings.save(&relay.settings_file)
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Fixture {
        dir: tempfile::TempDir,
        host: EndpointId,
        phone: EndpointId,
    }

    impl Fixture {
        fn new() -> Self {
            let host = SecretKey::generate().public();
            let phone = SecretKey::generate().public();
            let dir = tempfile::tempdir().unwrap();
            let account = Registration {
                origin: "http://127.0.0.1:8787".into(),
                relay_url: "https://127.0.0.1:8443".into(),
                username: "fixture".into(),
                name: "Mac".into(),
                host,
                grants: HashMap::from([(phone, "pair-1".into())]),
                awaiting_validation: HashSet::new(),
                last_path: PresencePath::Unknown,
                checked_at: Some(600),
                suspended: false,
            };
            let settings = Settings {
                account: Some(account),
                allowed_clients: HashSet::from([host]),
                ..Settings::default()
            };
            settings.save(&dir.path().join("relay-host.json")).unwrap();
            Self { dir, host, phone }
        }

        async fn restart(
            &self,
            result: Validation,
            now: i64,
        ) -> (HashSet<EndpointId>, Option<&'static str>) {
            let relay = RelayHost::new(self.dir.path().into(), None);
            let mut rt = relay.runtime.lock().await;
            assert_eq!(rt.settings.allowed_clients, HashSet::from([self.host]));
            let account = rt.settings.account.as_mut().unwrap();
            let decision = account.validate(result, now);
            rt.settings.save(&relay.settings_file).unwrap();
            decision
        }

        fn online(&self, id: &str) -> Validation {
            Validation::Online(Approved {
                username: "fixture".into(),
                requests: vec![ApprovedPair {
                    id: id.into(),
                    client: self.phone,
                    host: self.host,
                    status: "approved".into(),
                }],
            })
        }
    }

    #[tokio::test]
    async fn restart_restores_the_current_server_authorized_selection() {
        let f = Fixture::new();
        assert_eq!(
            f.restart(f.online("pair-1"), 660).await,
            (HashSet::from([f.phone]), None)
        );
        assert_eq!(
            f.restart(f.online("replacement"), 720).await.0,
            HashSet::from([f.phone])
        );
        assert!(f.restart(Validation::Offline, 780).await.0.is_empty());
    }

    #[tokio::test]
    async fn restart_removes_revoked_client_from_disk() {
        let f = Fixture::new();
        let revoked = Validation::Online(Approved {
            username: "fixture".into(),
            requests: vec![],
        });
        assert!(f.restart(revoked, 660).await.0.is_empty());
        assert!(f.restart(Validation::Offline, 661).await.0.is_empty());
    }

    #[tokio::test]
    async fn interrupted_approval_cannot_enable_cached_grants() {
        let f = Fixture::new();
        let relay = RelayHost::new(f.dir.path().into(), None);
        let mut rt = relay.runtime.lock().await;
        let account = rt.settings.account.as_mut().unwrap();
        let new = SecretKey::generate().public();
        account.grants.insert(new, "in-flight".into());
        account.awaiting_validation.insert(new);
        rt.settings.save(&relay.settings_file).unwrap();
        drop(rt);
        assert_eq!(f.restart(Validation::Offline, 661).await.0, HashSet::new());
    }

    #[tokio::test]
    async fn account_connections_pause_offline_and_recover_after_revalidation() {
        let f = Fixture::new();
        assert_eq!(
            f.restart(Validation::Offline, 660).await,
            (HashSet::new(), Some(OFFLINE))
        );
        assert_eq!(
            f.restart(f.online("pair-1"), 661).await,
            (HashSet::from([f.phone]), None)
        );
    }

    #[tokio::test]
    async fn expired_session_suspends_cloud_even_on_next_offline_restart() {
        let f = Fixture::new();
        assert_eq!(
            f.restart(Validation::Expired, 660).await,
            (HashSet::new(), Some(SIGN_IN))
        );
        assert_eq!(
            f.restart(Validation::Offline, 661).await,
            (HashSet::new(), Some(SIGN_IN))
        );
        assert_eq!(
            f.restart(f.online("pair-1"), 720).await,
            (HashSet::from([f.phone]), None)
        );
    }

    #[tokio::test]
    async fn account_mismatch_and_unverified_responses_cannot_enable_offline_access() {
        let f = Fixture::new();
        let mismatch = Validation::Online(Approved {
            username: "another-account".into(),
            requests: vec![],
        });
        assert!(f.restart(mismatch, 660).await.0.is_empty());
        assert!(f.restart(Validation::Offline, 661).await.0.is_empty());
    }

    #[tokio::test]
    async fn heartbeat_reports_readiness_only_for_an_enabled_host_with_a_ready_engine() {
        use wiremock::matchers::{body_json, method, path};
        use wiremock::{Mock, MockServer, ResponseTemplate};

        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/koel.cloud.v1.PairingService/ListApproved"))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({"username":"fixture"})))
            .expect(3)
            .mount(&server)
            .await;
        for (ready, count) in [(false, 2), (true, 1)] {
            Mock::given(method("POST"))
                .and(path("/koel.cloud.v1.DeviceService/Heartbeat"))
                .and(body_json(json!({"path":"unknown","speechReady":ready})))
                .respond_with(ResponseTemplate::new(200).set_body_json(json!({})))
                .expect(count)
                .mount(&server)
                .await;
        }

        let fixture = Fixture::new();
        let mut settings = Settings::load(&fixture.dir.path().join("relay-host.json")).unwrap();
        let registration = settings.account.clone().unwrap();
        let mut preset = SpeechPreset {
            kind: crate::storage::SpeechProviderKind::OpenaiCompatible,
            base_url: "http://127.0.0.1:1/v1".into(),
            model: "fixture".into(),
            verified_at: Some(1),
            ..SpeechPreset::builtin_default()
        };
        let mut config = AppConfig {
            active_speech_preset_id: preset.id.clone(),
            speech_presets: vec![preset.clone()],
            ..AppConfig::default()
        };
        settings.bind = Some("127.0.0.1:42179".parse().unwrap());
        let mut client = Client::new(&server.uri()).unwrap();
        client.token = Some("fixture-session".into());
        for (enabled, tested) in [(false, true), (true, false), (true, true)] {
            settings.enabled = Some(enabled);
            preset.verified_at = tested.then_some(1);
            config.speech_presets[0] = preset.clone();
            client
                .validate(&registration, speech_ready(&settings, &config))
                .await
                .unwrap();
        }
    }

    #[tokio::test]
    async fn authorize_caches_success_until_expiry_or_grant_refresh() {
        use wiremock::matchers::{method, path};
        use wiremock::{Mock, MockServer, ResponseTemplate};

        let server = MockServer::start().await;
        let endpoint = "/koel.cloud.v1.PairingService/AuthorizeClient";
        Mock::given(method("POST"))
            .and(path(endpoint))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({})))
            .mount(&server)
            .await;
        let peer = SecretKey::generate().public();
        let cache = Arc::new(std::sync::Mutex::new(AuthorizationCache::default()));
        let client = Client {
            token: Some("fixture-session".into()),
            authorization: Some(cache.clone()),
            ..Client::new(&server.uri()).unwrap()
        };
        client.authorize(peer).await.unwrap();
        client.clone().authorize(peer).await.unwrap();
        assert_eq!(server.received_requests().await.unwrap().len(), 1);
        {
            let mut cache = cache.lock().unwrap();
            let expiry = cache.accepted[&peer];
            assert!(cache.fresh(peer, expiry - Duration::from_millis(1)));
            assert!(!cache.fresh(peer, expiry));
            cache.accepted.insert(peer, tokio::time::Instant::now());
        }
        client.authorize(peer).await.unwrap();
        assert_eq!(server.received_requests().await.unwrap().len(), 2);
        cache.lock().unwrap().reset();
        server.reset().await;
        Mock::given(method("POST"))
            .and(path(endpoint))
            .respond_with(ResponseTemplate::new(403))
            .expect(2)
            .mount(&server)
            .await;
        assert!(client.authorize(peer).await.is_err());
        assert!(client.authorize(peer).await.is_err());
        assert!(cache.lock().unwrap().accepted.is_empty());
    }

    #[tokio::test]
    async fn register_reports_compile_target_platform() {
        use wiremock::matchers::{method, path};
        use wiremock::{Mock, MockServer, ResponseTemplate};

        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/koel.cloud.v1.DeviceService/Challenge"))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({
                "challenge": "test-challenge-nonce"
            })))
            .mount(&server)
            .await;
        Mock::given(method("POST"))
            .and(path("/koel.cloud.v1.DeviceService/Register"))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({})))
            .mount(&server)
            .await;

        let mut client = Client::new(&server.uri()).unwrap();
        client.token = Some("test-session-token".into());
        let key = SecretKey::generate();
        client.register(&key, "Desktop Host", true).await.unwrap();

        let requests = server.received_requests().await.unwrap();
        let register_req = requests
            .iter()
            .find(|r| r.url.path() == "/koel.cloud.v1.DeviceService/Register")
            .expect("DeviceService/Register request");
        let body: Value = serde_json::from_slice(&register_req.body).unwrap();
        let expected_platform = if cfg!(target_os = "windows") {
            "Windows"
        } else if cfg!(target_os = "macos") {
            "macOS"
        } else {
            "Linux"
        };
        assert_eq!(body["platform"].as_str(), Some(expected_platform));
        assert_eq!(body["role"].as_str(), Some("host"));
        assert_eq!(body["name"].as_str(), Some("Desktop Host"));
        assert_eq!(
            body["endpoint"].as_str(),
            Some(key.public().to_string().as_str())
        );
    }

    #[tokio::test]
    async fn status_reports_cloud_approved_clients_and_validation_state() {
        let f = Fixture::new();
        let relay = RelayHost::new(f.dir.path().into(), None);
        let pending_client = SecretKey::generate().public();
        {
            let mut rt = relay.runtime.lock().await;
            let account = rt.settings.account.as_mut().unwrap();
            account.grants.insert(pending_client, "pair-2".into());
            account.awaiting_validation.insert(pending_client);
        }
        let rt = relay.runtime.lock().await;
        let status = account_status_value(&rt);
        assert_eq!(
            status["hostEndpoint"].as_str(),
            Some(f.host.to_string().as_str())
        );
        assert_eq!(status["cloudRunning"], false);
        assert_eq!(status["expired"], false);
        let rows = status["approvedClients"].as_array().unwrap();
        assert_eq!(rows.len(), 2);
        let validated = rows
            .iter()
            .find(|r| r["endpoint"].as_str() == Some(f.phone.to_string().as_str()))
            .unwrap();
        assert_eq!(validated["pairingId"], "pair-1");
        assert_eq!(validated["validated"], true);
        let in_flight = rows
            .iter()
            .find(|r| r["endpoint"].as_str() == Some(pending_client.to_string().as_str()))
            .unwrap();
        assert_eq!(in_flight["pairingId"], "pair-2");
        assert_eq!(in_flight["validated"], false);
    }

    #[test]
    fn monitor_backoff_scales_and_caps_at_thirty_seconds() {
        assert_eq!(monitor_backoff(0), Duration::from_secs(5));
        assert_eq!(monitor_backoff(1), Duration::from_secs(10));
        assert_eq!(monitor_backoff(2), Duration::from_secs(20));
        assert_eq!(monitor_backoff(3), Duration::from_secs(30));
        assert_eq!(monitor_backoff(10), Duration::from_secs(30));
    }
}
