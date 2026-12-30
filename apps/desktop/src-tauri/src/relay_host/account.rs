pub mod dictionary;
use super::*;
use crate::credentials::{CredentialSecretReader, CredentialVault};
use crate::relay_account_http::{self as budget, RateLimited, SessionExpired};
use base64::{engine::general_purpose::STANDARD, Engine};
use serde_json::{json, Value};
use std::sync::{LazyLock, Mutex};

/// The deletion attempt whose Google verification the user cancelled.
static CANCELLED_DELETION: Mutex<Option<String>> = Mutex::new(None);
static DELETION_CANCEL: LazyLock<tokio::sync::Notify> = LazyLock::new(tokio::sync::Notify::new);

fn valid_attempt(attempt: &str) -> bool {
    (8..=64).contains(&attempt.len())
        && attempt
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-')
}

fn cancel_deletion(attempt: &str) {
    if valid_attempt(attempt) {
        *CANCELLED_DELETION.lock().unwrap_or_else(|e| e.into_inner()) = Some(attempt.to_owned());
        DELETION_CANCEL.notify_waiters();
    }
}

fn deletion_was_cancelled(attempt: &str, clear: bool) -> bool {
    let mut cancelled = CANCELLED_DELETION.lock().unwrap_or_else(|e| e.into_inner());
    let matched = cancelled.as_deref() == Some(attempt);
    if matched && clear {
        *cancelled = None;
    }
    matched
}

/// Resolves once this attempt is cancelled. Cancelling only abandons the wait for Google:
/// nothing has been deleted yet, and the server-side challenge simply expires.
async fn deletion_cancelled(attempt: &str) {
    if !valid_attempt(attempt) {
        return std::future::pending().await;
    }
    loop {
        // Created before the check, so a cancel between the two still wakes it.
        let notified = DELETION_CANCEL.notified();
        if deletion_was_cancelled(attempt, false) {
            return;
        }
        notified.await;
    }
}

/// Wait for Google unless the user cancels this attempt first.
async fn deletion_proof<F>(attempt: &str, verification: F) -> Result<Value>
where
    F: std::future::Future<Output = Result<Value>>,
{
    let proof = tokio::select! {
        proof = verification => proof,
        () = deletion_cancelled(attempt) => Err(anyhow::anyhow!("cancelled")),
    };
    deletion_was_cancelled(attempt, true);
    proof
}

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
    listener: Host,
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
    pub(super) async fn shutdown(self, cause: &str) -> Result<()> {
        let result = self.listener.shutdown().await;
        if result.is_ok() {
            tracing::info!(listener = "cloud", cause, "Relay host stopped");
        } else {
            tracing::warn!(listener = "cloud", cause, "Relay host shutdown failed");
        }
        result?;
        Ok(())
    }
}

// Unknown peer lookups are event-driven and fail closed. Bound traffic even if an
// authenticated transport peer repeatedly dials random or unregistered identities.
const UNKNOWN_LOOKUPS_PER_DAY: u32 = 96;

#[derive(Default)]
pub(super) struct AuthorizationCache {
    generation: u64,
    window_start: Option<tokio::time::Instant>,
    count: u32,
    last_lookup: Option<tokio::time::Instant>,
}

impl AuthorizationCache {
    fn claim(&mut self, now: tokio::time::Instant) -> Option<u64> {
        if self
            .window_start
            .is_none_or(|start| now >= start + Duration::from_secs(86400))
        {
            self.window_start = Some(now);
            self.count = 0;
        }
        if self.count >= UNKNOWN_LOOKUPS_PER_DAY
            || self
                .last_lookup
                .is_some_and(|at| now < at + Duration::from_secs(10))
        {
            return None;
        }
        self.count += 1;
        self.last_lookup = Some(now);
        Some(self.generation)
    }

    fn reset(&mut self) {
        self.generation += 1;
    }
}

#[derive(Default)]
pub(super) struct AccountSync {
    role: Option<bool>,
    presence: Option<(PresencePath, bool)>,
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
struct AuthResponseStatus(u16);

impl std::fmt::Display for AuthResponseStatus {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "Account auth HTTP {}", self.0)
    }
}

impl std::error::Error for AuthResponseStatus {}

impl Client {
    pub(super) fn new(api: &str) -> Result<Self> {
        let origin = crate::relay_client::parse_api_origin(api)?;
        Ok(Self {
            http: crate::http_client::account(&origin)?,
            origin,
            token: None,
            authorization: None,
            advertise_direct: true,
        })
    }

    #[cfg(all(test, feature = "relay-dev", debug_assertions))]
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

    async fn rpc(&self, method: &'static str, body: Value, authenticated: bool) -> Result<Value> {
        let token = if authenticated {
            Some(
                self.token
                    .as_deref()
                    .ok_or_else(|| budget::missing_session(&self.origin))?,
            )
        } else {
            None
        };
        budget::before_request(&self.origin, token)?;
        let mut request = self
            .http
            .post(format!("{}/koel.cloud.v1.{}", self.origin, method))
            .header("Connect-Protocol-Version", "1")
            .json(&body);
        if method == "PairingService/AuthorizeClient" {
            request = request.timeout(Duration::from_secs(4));
        } else if method == "AuthService/DeleteAccount" {
            request = request.timeout(Duration::from_secs(30));
        }
        if let Some(token) = token {
            request = request.bearer_auth(token);
        }
        let response = budget::send(method, request).await?;
        budget::after_response(&self.origin, token, &response).await?;
        if method == "DeviceService/Register" {
            match response.status() {
                reqwest::StatusCode::CONFLICT => {
                    anyhow::bail!("This device is registered to another account")
                }
                reqwest::StatusCode::FORBIDDEN => anyhow::bail!("This device has been revoked"),
                _ => {}
            }
        }
        if method == "DictionaryService/Sync" && !response.status().is_success() {
            let error: Value = response.json().await?;
            match error["message"].as_str() {
                Some("dictionary_reset") => anyhow::bail!("dictionary_reset"),
                Some("full_sync_required") => anyhow::bail!("full_sync_required"),
                _ => anyhow::bail!("dictionary_request_failed"),
            }
        }
        let response = response.error_for_status()?;
        ensure!(
            response.status().is_success(),
            "Unexpected account service redirect"
        );
        Ok(response.json().await?)
    }

    // SignInWithGoogle has no plan. Use the freshly saved token and account from that
    // exchange. Don't delay sign-in or keep looking after the page or session closes.
    fn send_browser_plan(
        self,
        user: &str,
        mut page: tokio::sync::oneshot::Sender<super::google::Plan>,
    ) {
        let Some(token) = self.token.as_deref().filter(|s| !s.is_empty()) else {
            return;
        };
        if page.is_closed() || user.is_empty() {
            return;
        }
        let user = user.to_owned();
        let mut ended = budget::hosted_session(&self.origin, token);
        tokio::spawn(async move {
            let session = tokio::select! {
                biased;
                _ = ended.changed() => return,
                _ = page.closed() => return,
                _ = tokio::time::sleep(Duration::from_secs(2)) => return,
                result = self.rpc("AuthService/GetSession", json!({}), true) => result,
            };
            if let Some(plan) = session
                .ok()
                .and_then(|s| super::google::Plan::verified(&user, &s))
            {
                let _ = page.send(plan);
            }
        });
    }

    async fn auth_rpc(&self, method: &'static str, fields: Value) -> Result<Value> {
        self.rpc(method, fields, false).await.map_err(|error| {
            if error.is::<RateLimited>() {
                return AuthResponseStatus(429).into();
            }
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

    pub(super) fn session_valid(&self) -> bool {
        self.token
            .as_deref()
            .is_some_and(|token| budget::check_session(&self.origin, token).is_ok())
    }

    pub(super) async fn refresh_admission(&self, peer: EndpointId, clients: &ApprovedClients) {
        let Some(cache) = &self.authorization else {
            return;
        };
        let generation = {
            let Ok(mut guard) = cache.lock() else {
                return;
            };
            let Some(generation) = guard.claim(tokio::time::Instant::now()) else {
                return;
            };
            generation
        };
        let answer = self
            .rpc(
                "PairingService/AuthorizeClient",
                json!({"client": peer.to_string()}),
                true,
            )
            .await;
        if let Ok(guard) = cache.lock() {
            if guard.generation != generation {
                return;
            }
            if let Ok(mut clients) = clients.write() {
                if answer.is_ok() {
                    clients.insert(peer);
                } else if !self.session_valid() {
                    clients.clear();
                }
            }
        }
    }

    async fn heartbeat(&self, registration: &Registration, speech_ready: bool) -> Result<()> {
        self.rpc(
            "DeviceService/Heartbeat",
            json!({"path": registration.last_path, "speechReady": speech_ready}),
            true,
        )
        .await?;
        Ok(())
    }

    async fn list_approved(&self, registration: &Registration) -> Result<Approved> {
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
        if err.is::<SessionExpired>() {
            return Self::Expired;
        }
        if err.is::<RateLimited>() {
            return Self::Offline;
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

async fn stop_cloud(rt: &mut Runtime, cause: &str) -> Result<()> {
    if let Some(cloud) = rt.cloud.take() {
        if let Ok(mut cache) = cloud.authorization.lock() {
            cache.reset();
        }
        cloud.shutdown(cause).await?;
    }
    Ok(())
}

async fn update_host(
    relay: &RelayHost,
    rt: &mut Runtime,
    clients: HashSet<EndpointId>,
    access: &Client,
) -> Result<()> {
    if rt.settings.enabled != Some(true) {
        return stop_cloud(rt, "hosting_disabled").await;
    }
    if rt.cloud_warning.is_some() {
        return stop_cloud(rt, "account_validation").await;
    }
    // Network reconciliation uses the applied snapshot, even if a newer save is
    // still being debounced. Reloading always shuts down the old cloud listeners.
    let Some((config, checks)) = rt.model_config.clone() else {
        return stop_cloud(rt, "speech_unavailable").await;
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
                cloud.listener.replace_clients(&clients);
            }
            authorization.reset();
        }
        cloud.grants.clone_from(&account.grants);
        return Ok(());
    }
    let grants = account.grants.clone();
    stop_cloud(rt, "cloud_settings_changed").await?;
    let key = identity(relay, &rt.settings)?;
    ensure!(
        key.public() == settings.host,
        "Host identity changed. Register this device again."
    );
    let clients = Arc::new(RwLock::new(clients));
    let authorization = relay.account_admissions.clone();
    let access = Client {
        authorization: Some(authorization.clone()),
        ..access.clone()
    };
    let url = crate::relay_client::validate_relay_url(&settings.relay_url)?;
    #[cfg(feature = "relay-dev")]
    let ca = match fs::read(relay.data_dir.join("relay-ca.der")) {
        Ok(ca) => Some(ca),
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => None,
        Err(err) => return Err(err).context("Could not read configured relay CA"),
    };
    let bind = listener_address(direct_bind, wildcard)?;
    #[cfg(not(feature = "relay-dev"))]
    let node = Node::bind_multipath(key.clone(), url.clone(), bind).await;
    #[cfg(feature = "relay-dev")]
    let node = match &ca {
        Some(ca) => Node::bind_dev_multipath(key.clone(), url.clone(), bind, ca.clone()).await,
        None => Node::bind_multipath(key.clone(), url.clone(), bind).await,
    };
    let (node, advertise_direct) = match node {
        Ok(node) => (node, true),
        Err(_) => {
            tracing::warn!("Koel Cloud direct listener unavailable; using relay");
            #[cfg(not(feature = "relay-dev"))]
            let node = Node::bind(key, Transport::RelayOnly { url }).await?;
            #[cfg(feature = "relay-dev")]
            let node = match ca {
                Some(ca) => Node::bind_dev_relay(key, url, ca).await?,
                None => Node::bind(key, Transport::RelayOnly { url }).await?,
            };
            (node, false)
        }
    };
    let listener = bind_host(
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
            advertise_direct,
            ..access
        }),
    )
    .await?;
    rt.cloud = Some(CloudHost {
        listener,
        clients,
        settings,
        authorization,
        grants,
    });
    tracing::info!(
        listener = "cloud",
        cause = "account_reconciled",
        "Relay host started"
    );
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
    let (mut registration, hosting, speech_ready, send_role, send_presence) = {
        let rt = relay.runtime.lock().await;
        let Some(mut account) = rt.settings.account.clone() else {
            return Ok(());
        };
        if account.suspended {
            return Ok(());
        }
        ensure!(account.origin == client.origin, "Account origin changed");
        if let Some(path) = *rt.last_path.borrow() {
            account.last_path = path;
        }
        let hosting = rt.settings.enabled == Some(true);
        let ready = rt.host.is_some()
            && rt
                .model_config
                .as_ref()
                .is_some_and(|(config, _)| speech_ready(&rt.settings, config));
        let send_role = rt.account_sync.role != Some(hosting);
        let send_presence =
            send_role || rt.account_sync.presence != Some((account.last_path, ready));
        (account, hosting, ready, send_role, send_presence)
    };
    let result: Result<Approved> = async {
        if send_role {
            client.set_role(hosting).await?;
            relay.runtime.lock().await.account_sync.role = Some(hosting);
        }
        if send_presence {
            // One compatibility update for older clients when the role/readiness changes.
            client.heartbeat(&registration, speech_ready).await?;
            relay.runtime.lock().await.account_sync.presence =
                Some((registration.last_path, speech_ready));
        }
        if hosting {
            client.list_approved(&registration).await
        } else {
            Ok(Approved {
                username: registration.username.clone(),
                requests: Vec::new(),
            })
        }
    }
    .await;
    let (clients, warning) = registration.validate(
        Validation::from_result(result),
        chrono::Utc::now().timestamp(),
    );
    let mut rt = relay.runtime.lock().await;
    rt.cloud_warning = warning.map(str::to_owned);
    if rt.settings.account.as_ref() != Some(&registration) {
        rt.settings.account = Some(registration);
        rt.account_save_pending = true;
    }
    if rt.account_save_pending {
        if let Err(e) = rt.settings.save(&relay.settings_file) {
            stop_cloud(&mut rt, "account_settings_save_failed").await?;
            return Err(e);
        }
        rt.account_save_pending = false;
    }
    update_host(relay, &mut rt, clients, client).await
}

pub(super) async fn refresh_role(app: &tauri::AppHandle) -> Result<()> {
    let relay = app.state::<RelayHost>();
    let _operation = relay.account_lock.lock().await;
    let origin = {
        let rt = relay.runtime.lock().await;
        let Some(account) = &rt.settings.account else {
            return Ok(());
        };
        if account.suspended {
            let _ = budget::missing_session(&account.origin);
            return Ok(());
        }
        account.origin.clone()
    };
    let mut client = Client::new(&origin)?;
    client.load_session().await?;
    reconcile(&relay, &client).await?;
    let _ = app.emit("relay-pairing-changed", ());
    Ok(())
}

pub(super) fn sync_at_start(app: tauri::AppHandle) {
    tauri::async_runtime::spawn(async move {
        if refresh_role(&app).await.is_err() {
            tracing::warn!("Koel Cloud startup sync failed");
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
    #[cfg(not(feature = "relay-dev"))]
    if matches!(action.as_str(), "createAccount" | "signin" | "linkGoogle") {
        return Err(json!("Unsupported account action"));
    }
    if action == "cancelDeleteAccount" {
        // Takes no lock: the deletion it cancels holds the session lock while it waits.
        cancel_deletion(fields["attempt"].as_str().unwrap_or_default());
        return Ok(json!({}));
    }
    let _change = if matches!(
        action.as_str(),
        "signout" | "signin" | "google" | "linkGoogle"
    ) {
        let guard = crate::relay_client::hosted::SESSION_CHANGE.write().await;
        let origin = Client::new(&api).map_err(|_| json!("failed"))?.origin;
        budget::end_hosted_session(&origin);
        crate::relay_client::clear_cloud_host(&app, &config)
            .await
            .map_err(|_| json!("failed"))?;
        Some(guard)
    } else {
        None
    };
    let _deletion = if action == "deleteAccount" {
        Some(crate::relay_client::hosted::SESSION_CHANGE.write().await)
    } else {
        None
    };
    if matches!(action.as_str(), "signout" | "signin" | "google") {
        dictionary::stop(&app.state::<crate::storage::DictionaryStore>())
            .map_err(|_| json!("failed"))?;
    }
    let client_device = app.state::<crate::relay_client::RelayClient>();
    let result = run(&app, &relay, &client_device, &api, &action, fields).await;
    if result
        .as_ref()
        .is_err_and(|error| error.is::<SessionExpired>())
    {
        let _ = dictionary::stop(&app.state::<crate::storage::DictionaryStore>());
        let _ = crate::relay_client::clear_cloud_host(&app, &config).await;
    }
    if action == "deleteAccount" && result.is_ok() {
        let _ = dictionary::stop(&app.state::<crate::storage::DictionaryStore>());
        let _ = crate::relay_client::clear_cloud_host(&app, &config).await;
        let _ = client_device.on_host_account_change(true).await;
        let _ = crate::relay_client::clear_account_speech_presets(&app, &config).await;
        let _ = app.emit("relay-pairing-changed", ());
    }
    let result = result.map_err(|e| match e.downcast_ref::<AuthResponseStatus>() {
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
    let expired =
        rt.settings.account.as_ref().is_some_and(|a| a.suspended)
            || rt.cloud.as_ref().is_some_and(|cloud| {
                cloud.settings.token.as_deref().is_some_and(|token| {
                    budget::check_session(&cloud.settings.origin, token).is_err()
                })
            });
    json!({
        "warning": if expired { Some(SIGN_IN) } else { rt.cloud_warning.as_deref() },
        "expired": expired,
        "hostEndpoint": host_endpoint,
        "cloudRunning": rt.cloud.is_some(),
        "cloudRelay": rt.cloud.as_ref().is_some_and(|host| host.listener.addr().relay_urls().next().is_some()),
        "cloudDirect": rt.cloud.as_ref().is_some_and(|host| host.listener.addr().ip_addrs().next().is_some()),
        "approvedClients": approved_clients,
    })
}

async fn run(
    app: &tauri::AppHandle,
    relay: &RelayHost,
    client_device: &crate::relay_client::RelayClient,
    api: &str,
    action: &str,
    fields: Value,
) -> Result<Value> {
    if action == "status" {
        let rt = relay.runtime.lock().await;
        return Ok(account_status_value(&rt));
    }
    let mut client = Client::new(api)?;
    if let Some(method) = match action {
        "session" => Some("AuthService/GetSession"),
        "wordUsage" => Some("UsageService/GetCurrent"),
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
        #[cfg(feature = "relay-dev")]
        "createAccount" => {
            return client.auth_rpc("AuthService/Register", fields).await;
        }
        "signin" | "google" | "linkGoogle" => {
            let mut browser_plan = None;
            let response = match action {
                #[cfg(feature = "relay-dev")]
                "signin" => {
                    client
                        .auth_rpc("AuthService/SignInWithPassword", fields.clone())
                        .await?
                }
                _ => {
                    ensure!(
                        client.origin == crate::relay_client::GOOGLE_API_ORIGIN,
                        "Google sign-in requires the Koelony Cloud API"
                    );
                    let challenge = client
                        .auth_rpc("AuthService/BeginGoogleSignIn", json!({}))
                        .await?;
                    let (grant, page) = super::google::authorize(
                        app,
                        challenge["nonce"].as_str().context("Missing nonce")?,
                        false,
                    )
                    .await?;
                    if action == "google" {
                        browser_plan = Some(page);
                    }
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
                }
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
            #[cfg(any(feature = "relay-dev-logs", feature = "cloud-staging"))]
            budget::session_saved(&client.origin, &token);
            let _operation = relay.account_lock.lock().await;
            let (old, hosting) = {
                let mut rt = relay.runtime.lock().await;
                rt.account_sync = AccountSync::default();
                rt.cloud_warning = None;
                if let Some(account) = rt.settings.account.as_mut() {
                    account.suspended = false;
                }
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
            if let (Some(page), Some(name)) = (browser_plan, response["username"].as_str()) {
                client.send_browser_plan(name, page);
            }
            return Ok(json!({
                "username": user,
                "displayName": response.get("displayName"),
                "email": response.get("email"),
            }));
        }
        "deleteAccount" => {
            ensure!(fields["confirmation"] == "DELETE", "Confirmation required");
            ensure!(
                client.origin == crate::relay_client::GOOGLE_API_ORIGIN,
                "Google sign-in requires the Koelony Cloud API"
            );
            let challenge = client
                .rpc(
                    "AuthService/BeginGoogleSignIn",
                    json!({"forDeletion": true}),
                    true,
                )
                .await?;
            let nonce = challenge["nonce"].as_str().context("Missing nonce")?;
            let attempt = fields["attempt"].as_str().unwrap_or_default();
            let mut proof = deletion_proof(attempt, async {
                let (proof, _) = super::google::authorize(app, nonce, true).await?;
                Ok(proof)
            })
            .await?;
            proof["reauthenticate"] = json!(true);
            client
                .rpc("AuthService/SignInWithGoogle", proof, true)
                .await?;
            let result = client
                .rpc(
                    "AuthService/DeleteAccount",
                    json!({"confirmation": "DELETE", "reauthenticationNonce": nonce}),
                    true,
                )
                .await?;
            budget::end_hosted_session(&client.origin);
            let origin = client.origin.clone();
            let _ = crate::credentials::relay_credential(move || {
                SystemCredentialVault.remove_secret("account-dev", &origin)
            })
            .await;
            let _ = clear_registration(relay).await;
            return Ok(result);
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
            crate::relay_client::validate_relay_url(relay_url)?;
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
                stop_cloud(&mut rt, "relay_url_changed").await?;
            }
            let existing = rt.settings.account.as_mut().filter(|a| {
                a.host == key.public() && a.origin == client.origin && a.username == username
            });
            if let Some(existing) = existing {
                existing.name = name.into();
                existing.relay_url = relay_url.into();
            } else {
                stop_cloud(&mut rt, "account_registration_changed").await?;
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
            rt.account_sync.role = Some(hosting);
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
        "remove" => {
            let response = client.rpc("DeviceService/Remove", fields, true).await?;
            reconcile(relay, &client).await?;
            return Ok(response);
        }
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
        #[cfg(feature = "relay-dev")]
        "relayUrl" => {
            let url = fields["relay"].as_str().context("Missing relay URL")?;
            crate::relay_client::validate_relay_url(url)?;
            let mut rt = relay.runtime.lock().await;
            if let Some(account) = rt.settings.account.as_mut() {
                ensure!(account.origin == client.origin, "Different account origin");
                if account.relay_url != url {
                    account.relay_url = url.into();
                    stop_cloud(&mut rt, "relay_url_changed").await?;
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
    stop_cloud(&mut rt, "account_registration_cleared").await?;
    rt.settings.account = None;
    rt.cloud_warning = None;
    rt.account_sync = AccountSync::default();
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
    async fn cancelling_a_deletion_abandons_only_that_attempts_google_wait() {
        // One test, because the cancel record is a single process-wide slot.
        let waiting = tokio::spawn(deletion_proof(
            "attempt-one-0001",
            std::future::pending::<Result<Value>>(),
        ));
        tokio::task::yield_now().await;
        cancel_deletion("attempt-other-002");
        cancel_deletion("bad id");
        tokio::task::yield_now().await;
        assert!(!waiting.is_finished());
        cancel_deletion("attempt-one-0001");
        let error = waiting.await.unwrap().unwrap_err();
        assert_eq!(error.to_string(), "cancelled");

        // A cancel that lands before the wait starts still applies to its attempt.
        cancel_deletion("attempt-early-03");
        let early = deletion_proof("attempt-early-03", std::future::pending::<Result<Value>>());
        assert_eq!(early.await.unwrap_err().to_string(), "cancelled");

        // A stale cancel for a finished attempt never touches a new one.
        let proof = deletion_proof("attempt-later-04", async {
            Ok(json!({"idToken": "fixture"}))
        })
        .await
        .unwrap();
        assert_eq!(proof["idToken"], "fixture");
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
    async fn browser_plan_uses_the_new_session_and_stops_at_sign_out() {
        use wiremock::matchers::{header, method, path};
        use wiremock::{Mock, MockServer, ResponseTemplate};

        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/koel.cloud.v1.AuthService/GetSession"))
            .and(header("authorization", "Bearer fixture-session"))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({
                "username":"fixture", "plan":"free"
            })))
            .expect(2)
            .mount(&server)
            .await;
        let mut client = Client::new(&server.uri()).unwrap();
        client.token = Some("fixture-session".into());
        let request = |user| {
            let (tx, rx) = tokio::sync::oneshot::channel();
            client.clone().send_browser_plan(user, tx);
            rx
        };
        assert!(request("previous").await.is_err());
        assert_eq!(
            request("fixture").await.unwrap(),
            crate::relay_host::google::Plan::Free
        );
        let pending = request("fixture");
        budget::end_hosted_session(&server.uri());
        assert!(pending.await.is_err());
    }

    #[tokio::test]
    async fn unauthorized_requests_suspend_persistently_and_never_retry_the_token() {
        use wiremock::matchers::{method, path};
        use wiremock::{Mock, MockServer, ResponseTemplate};

        let server = MockServer::start().await;
        Mock::given(method("POST"))
            .and(path("/koel.cloud.v1.DeviceService/SetRole"))
            .respond_with(ResponseTemplate::new(401))
            .expect(1)
            .mount(&server)
            .await;
        let fixture = Fixture::new();
        let relay = RelayHost::new(fixture.dir.path().into(), None);
        relay
            .runtime
            .lock()
            .await
            .settings
            .account
            .as_mut()
            .unwrap()
            .origin = server.uri();
        let mut client = Client::new(&server.uri()).unwrap();
        client.token = Some("expired-fixture".into());
        reconcile(&relay, &client).await.unwrap();
        for _ in 0..4 {
            reconcile(&relay, &client).await.unwrap();
        }
        assert!(client
            .rpc("DeviceService/List", json!({}), true)
            .await
            .unwrap_err()
            .is::<SessionExpired>());
        assert!(budget::before_request(&server.uri(), Some("new-sign-in-token")).is_ok());
        let restored = RelayHost::new(fixture.dir.path().into(), None);
        let rt = restored.runtime.lock().await;
        assert_eq!(account_status_value(&rt)["warning"], SIGN_IN);
        assert_eq!(account_status_value(&rt)["expired"], true);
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
                .heartbeat(&registration, speech_ready(&settings, &config))
                .await
                .unwrap();
            client.list_approved(&registration).await.unwrap();
        }
    }

    #[test]
    fn unknown_peer_admission_respects_its_daily_limit_and_quiet_period() {
        let now = tokio::time::Instant::now();
        let mut budget = AuthorizationCache::default();
        for i in 0..UNKNOWN_LOOKUPS_PER_DAY {
            let tick = now + Duration::from_secs(u64::from(i) * 10);
            assert_eq!(budget.claim(tick), Some(0));
            assert_eq!(budget.claim(tick + Duration::from_secs(1)), None);
        }
        assert_eq!(budget.claim(now + Duration::from_secs(86399)), None);
        budget.reset();
        assert_eq!(budget.claim(now + Duration::from_secs(86400)), Some(1));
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
}

/// Run alone with cargo test --lib --features relay-dev,relay-dev-logs
/// account_pool_samples -- --ignored --nocapture. Does not touch the vault.
#[tokio::test]
#[ignore = "local timing samples"]
async fn account_pool_samples() -> Result<()> {
    use wiremock::{matchers::method, Mock, MockServer, ResponseTemplate};
    let server = MockServer::start().await;
    Mock::given(method("POST"))
        .respond_with(ResponseTemplate::new(200).set_body_json(json!({"ok":true})))
        .expect(660)
        .mount(&server)
        .await;
    let origin = server.uri();
    for i in 0..220 {
        for method in [
            "AuthService/GetSession",
            "DeviceService/List",
            "PairingService/ListPending",
        ] {
            let start = std::time::Instant::now();
            let mut client = Client::new(&origin)?;
            client.token = Some("fixture".into());
            let result = client.rpc(method, json!({}), true).await?;
            let elapsed = start.elapsed().as_secs_f64() * 1000.;
            assert_eq!(result["ok"], true);
            if i >= 20 {
                println!("sample {method} {elapsed}");
            }
        }
    }
    Ok(())
}

#[tokio::test]
async fn pooled_account_requests_keep_credentials_per_call_and_reject_redirects() {
    use wiremock::matchers::{header, path};
    use wiremock::{Mock, MockServer, ResponseTemplate};
    let origin = MockServer::start().await;
    let other = MockServer::start().await;
    Mock::given(wiremock::matchers::any())
        .respond_with(ResponseTemplate::new(200))
        .expect(0)
        .mount(&other)
        .await;
    for token in ["first", "second"] {
        Mock::given(path("/koel.cloud.v1.DeviceService/List"))
            .and(header("Authorization", format!("Bearer {token}")))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({})))
            .expect(1)
            .mount(&origin)
            .await;
        let mut client = Client::new(&origin.uri()).unwrap();
        client.token = Some(token.into());
        client
            .rpc("DeviceService/List", json!({}), true)
            .await
            .unwrap();
    }
    Mock::given(path("/koel.cloud.v1.AuthService/GetSession"))
        .respond_with(ResponseTemplate::new(307).insert_header("Location", other.uri()))
        .expect(1)
        .mount(&origin)
        .await;
    let mut client = Client::new(&origin.uri()).unwrap();
    client.token = Some("second".into());
    assert!(client
        .rpc("AuthService/GetSession", json!({}), true)
        .await
        .is_err());
}
