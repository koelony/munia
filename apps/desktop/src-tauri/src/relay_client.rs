//! Desktop Relay Client (`cloud-integration` feature).
//!
//! Allows a desktop Munia instance to register a dedicated client Ed25519 identity
//! (`relay-client.key`, `role = "client"`), pair with an approved remote Munia Host
//! via Koel Cloud (`PairingService/Request` / `PairingService/Get`), verify the
//! transport path (`Request::Locators` over `koel-relay`, LAN, or Tailscale), and
//! forward 16 kHz mono PCM WAV chunks for speech recognition (or text for translation).

use std::{
    fs,
    io::{self, Write},
    net::{IpAddr, SocketAddr},
    path::{Path, PathBuf},
    sync::OnceLock,
    time::{Duration, Instant},
};

use anyhow::{anyhow, bail, ensure, Context, Result};
use base64::{engine::general_purpose::STANDARD, Engine};
use futures_util::{stream, StreamExt};
use koel_connect::{
    EndpointAddr, EndpointId, Error as RelayError, Node, Path as NetworkPath, RelayUrl, SecretKey,
    Session, Transport,
};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tauri::{Emitter, Manager};
use tokio::sync::Mutex;

use crate::{
    credentials::{CredentialSecretReader, SystemCredentialVault},
    relay_models::{self, Capabilities, Failure, Reply, SearchReply, TextReply},
    relay_wav::{canonical_pcm, read_identity, MAX_PCM_BYTES, SAMPLE_RATE, WAV_HEADER_BYTES},
    storage::{ConfigManager, SpeechPreset},
    stt::{vocabulary::Term, whisper_compat::WhisperCompatProvider},
    timing::UploadProbe,
};

pub(crate) mod hosted;
use hosted::{Code as HostedCode, HostedError, HostedTransport};

#[async_trait::async_trait]
trait HostTransport: Send {
    async fn send_wav(&mut self, payload: &[u8]) -> Result<Vec<u8>>;
}

#[async_trait::async_trait]
impl HostTransport for Session {
    async fn send_wav(&mut self, payload: &[u8]) -> Result<Vec<u8>> {
        self.request(payload)
            .await
            .map_err(|err| map_relay_error(err, None))
    }
}

pub const DEFAULT_RELAY_URL: &str = env!("MUNIA_RELAY_URL");
pub(crate) const GOOGLE_API_ORIGIN: &str = env!("MUNIA_API_URL");
const CLIENT_SETTINGS_FILE: &str = "relay-client.json";
pub(crate) const CLIENT_IDENTITY_FILE: &str = "relay-client.key";
const LOCATORS_REQUEST: &[u8] = br#"{"v":1,"kind":"locators"}"#;

static DATA_DIR: OnceLock<PathBuf> = OnceLock::new();

pub fn set_data_dir(dir: PathBuf) {
    let _ = DATA_DIR.set(dir);
}

pub fn data_dir() -> Result<PathBuf> {
    DATA_DIR
        .get()
        .cloned()
        .context("Relay client data directory is not initialized")
}

pub(crate) fn client_platform() -> &'static str {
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

fn is_tailscale_ip(ip: IpAddr) -> bool {
    matches!(ip, IpAddr::V4(v4) if v4.octets()[0] == 100 && (64..128).contains(&v4.octets()[1]))
}

#[derive(Clone, Copy, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub enum ClientPath {
    Lan,
    Tailscale,
    Relay,
}

impl ClientPath {
    pub fn label(self) -> &'static str {
        match self {
            Self::Relay => "Connected via Koelony relay",
            Self::Lan => "Same Wi-Fi",
            Self::Tailscale => "Tailscale",
        }
    }

    pub fn presence_value(self) -> &'static str {
        match self {
            Self::Relay => "relay",
            Self::Lan => "lan",
            Self::Tailscale => "tailscale",
        }
    }
}

#[derive(Clone, Debug, Default, Deserialize, Serialize, PartialEq, Eq)]
#[serde(default, deny_unknown_fields)]
pub struct ClientSettings {
    pub api_origin: Option<String>,
    pub relay_url: Option<String>,
    pub device_name: Option<String>,
    pub registered_endpoint: Option<EndpointId>,
    pub pending_pairing_id: Option<String>,
    pub pending_host_id: Option<EndpointId>,
    pub pending_host_name: Option<String>,
    pub decision: Option<String>,
    pub approved_host_id: Option<EndpointId>,
    pub approved_host_name: Option<String>,
    pub force_relay: bool,
    pub direct_locators: Vec<SocketAddr>,
    pub last_path: Option<ClientPath>,
    pub last_tested_at: Option<i64>,
    manual: Option<ManualRoute>,
}

pub(crate) const LOCAL_RELAY: &str = "lan";

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq)]
struct ManualRoute {
    host: EndpointId,
    locators: Vec<SocketAddr>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ManualPairingCode {
    version: u8,
    transport: String,
    locator: SocketAddr,
    #[serde(default)]
    extra_locators: Vec<SocketAddr>,
    host_endpoint_id: String,
    pairing_token: Option<String>,
    host_name: Option<String>,
}

impl ClientSettings {
    pub fn load(path: &Path) -> Result<Self> {
        let bytes = match fs::read(path) {
            Ok(bytes) => bytes,
            Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(Self::default()),
            Err(error) => return Err(error.into()),
        };
        Ok(serde_json::from_slice(&bytes)?)
    }

    pub fn save(&self, path: &Path) -> Result<()> {
        let parent = path.parent().context("client settings directory")?;
        fs::create_dir_all(parent)?;
        let mut file = tempfile::NamedTempFile::new_in(parent)?;
        serde_json::to_writer_pretty(&mut file, self)?;
        file.as_file().sync_all()?;
        file.persist(path)?;
        Ok(())
    }

    pub fn effective_relay_url(&self) -> String {
        self.relay_url
            .as_deref()
            .map(str::trim)
            .filter(|value| !value.is_empty())
            .unwrap_or(DEFAULT_RELAY_URL)
            .trim_end_matches('/')
            .to_string()
    }
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RelayClientStatus {
    pub client_endpoint_id: String,
    pub registered: bool,
    pub device_name: Option<String>,
    pub relay_url: String,
    pub pending_pairing_id: Option<String>,
    pub pending_host_id: Option<String>,
    pub pending_host_name: Option<String>,
    pub decision: Option<String>,
    pub approved_host_id: Option<String>,
    pub approved_host_name: Option<String>,
    pub force_relay: bool,
    pub last_path: Option<ClientPath>,
    pub last_path_label: Option<String>,
    pub using_for_speech: bool,
    pub speech_verified: bool,
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TestConnectionResult {
    pub connected: bool,
    pub path: ClientPath,
    pub path_label: String,
    pub latency_ms: u32,
    pub host_endpoint_id: String,
    pub discovered_locators: Vec<SocketAddr>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct LocatorReply {
    version: u8,
    #[allow(dead_code)]
    transport: String,
    locator: SocketAddr,
    #[serde(default)]
    extra_locators: Vec<SocketAddr>,
    host_endpoint_id: String,
}

pub struct RelayClient {
    data_dir: PathBuf,
    settings_file: PathBuf,
    state: Mutex<ClientSettings>,
}

impl RelayClient {
    pub fn new(data_dir: PathBuf) -> Self {
        let settings_file = data_dir.join(CLIENT_SETTINGS_FILE);
        let settings = ClientSettings::load(&settings_file).unwrap_or_else(|_| {
            tracing::warn!("Could not read saved Relay client settings; using defaults");
            ClientSettings::default()
        });
        Self {
            data_dir,
            settings_file,
            state: Mutex::new(settings),
        }
    }

    fn status_from(
        &self,
        settings: &ClientSettings,
        config: &crate::storage::AppConfig,
    ) -> Result<RelayClientStatus> {
        let key = account_key(&self.data_dir)?;
        let client_id = key.public();
        let active = config.active_speech_preset();
        let using_for_speech =
            active.is_relay() && active.base_url != LOCAL_RELAY && !active.is_cloud_host();
        let speech_verified = using_for_speech
            && active.verified_at.is_some()
            && settings
                .approved_host_id
                .is_some_and(|host| host.to_string() == active.model);
        Ok(RelayClientStatus {
            client_endpoint_id: client_id.to_string(),
            registered: settings.registered_endpoint == Some(client_id),
            device_name: settings.device_name.clone(),
            relay_url: settings.effective_relay_url(),
            pending_pairing_id: settings.pending_pairing_id.clone(),
            pending_host_id: settings.pending_host_id.map(|id| id.to_string()),
            pending_host_name: settings.pending_host_name.clone(),
            decision: settings.decision.clone(),
            approved_host_id: settings.approved_host_id.map(|id| id.to_string()),
            approved_host_name: settings.approved_host_name.clone(),
            force_relay: settings.force_relay,
            last_path: settings.last_path,
            last_path_label: settings.last_path.map(|path| path.label().to_string()),
            using_for_speech,
            speech_verified,
        })
    }

    pub(crate) async fn remember_account_device(
        &self,
        endpoint: EndpointId,
        api: String,
        relay: String,
        name: String,
    ) -> Result<()> {
        let mut settings = self.state.lock().await;
        settings.api_origin = Some(api);
        settings.relay_url = Some(relay);
        settings.registered_endpoint = Some(endpoint);
        settings.device_name = Some(name);
        settings.save(&self.settings_file)
    }

    pub(crate) async fn account_relay_url(&self) -> String {
        self.state.lock().await.effective_relay_url()
    }

    pub(crate) async fn clear_account_route(&self) -> Result<()> {
        let mut route = CLOUD_ROUTE.lock().await;
        close_cloud_route(&mut route).await;
        *CLOUD_BACKOFF.lock().unwrap_or_else(|e| e.into_inner()) = OfflineBackoff::default();
        drop(route);
        let mut settings = self.state.lock().await;
        settings.pending_host_id = None;
        settings.pending_pairing_id = None;
        settings.approved_host_id = None;
        settings.approved_host_name = None;
        settings.direct_locators.clear();
        settings.last_path = None;
        settings.last_tested_at = None;
        settings.save(&self.settings_file)
    }

    pub(crate) async fn legacy_registered_device(&self) -> Option<(EndpointId, String)> {
        let settings = self.state.lock().await;
        Some((settings.registered_endpoint?, settings.device_name.clone()?))
    }

    /// Called when the desktop registers as a Host or signs out of Koel Cloud.
    /// Keeps `relay-client.key` on disk intact, while clearing the active client session binding
    /// (and pairing state on sign-out) because one Koel Cloud session binds one EndpointId.
    pub(crate) async fn on_host_account_change(&self, signed_out: bool) -> Result<()> {
        if signed_out {
            let mut route = CLOUD_ROUTE.lock().await;
            close_cloud_route(&mut route).await;
            *CLOUD_BACKOFF.lock().unwrap_or_else(|e| e.into_inner()) = OfflineBackoff::default();
        }
        let mut settings = self.state.lock().await;
        let mut changed = false;
        if settings.registered_endpoint.take().is_some() {
            changed = true;
        }
        if signed_out {
            settings.api_origin = None;
            settings.pending_pairing_id = None;
            settings.pending_host_id = None;
            settings.pending_host_name = None;
            settings.decision = None;
            settings.approved_host_id = None;
            settings.approved_host_name = None;
            settings.direct_locators.clear();
            settings.last_path = None;
            settings.last_tested_at = None;
            changed = true;
        }
        if changed {
            settings.save(&self.settings_file)?;
        }
        Ok(())
    }
}

pub fn init(app: &tauri::AppHandle, data_dir: PathBuf) {
    set_data_dir(data_dir.clone());
    app.manage(RelayClient::new(data_dir));
    start_keepalive(app.clone());
}

pub fn parse_endpoint_id(value: &str) -> Result<EndpointId> {
    let trimmed = value.trim().to_ascii_lowercase();
    ensure!(
        trimmed.len() == 64 && trimmed.bytes().all(|b| b.is_ascii_hexdigit()),
        "Enter a valid 64-character public Endpoint ID"
    );
    trimmed
        .parse()
        .map_err(|_| anyhow!("Enter a valid public Endpoint ID"))
}

pub fn validate_relay_url(raw: &str) -> Result<RelayUrl> {
    let trimmed = raw.trim();
    let parsed = url::Url::parse(trimmed).context("Invalid relay URL")?;
    ensure!(
        parsed.scheme() == "https"
            && parsed.host().is_some()
            && parsed.username().is_empty()
            && parsed.password().is_none()
            && parsed.query().is_none()
            && parsed.fragment().is_none()
            && matches!(parsed.path(), "" | "/"),
        "Relay URL must use HTTPS without credentials, path, query, or fragment"
    );
    #[cfg(not(feature = "relay-dev"))]
    ensure!(
        parsed.origin().ascii_serialization() == DEFAULT_RELAY_URL
            || (cfg!(test) && parsed.host_str() == Some("127.0.0.1")),
        "Unexpected Koelony Cloud relay origin"
    );
    trimmed.parse().context("Invalid relay URL")
}

pub fn load_or_create_identity(path: &Path) -> Result<SecretKey> {
    match fs::symlink_metadata(path) {
        Ok(_) => return read_identity(path),
        Err(error) if error.kind() == io::ErrorKind::NotFound => {}
        Err(error) => return Err(error.into()),
    }
    let parent = path.parent().context("client identity directory")?;
    fs::create_dir_all(parent)?;
    let key = SecretKey::generate();
    let mut file = tempfile::NamedTempFile::new_in(parent)?;
    file.write_all(&key.to_bytes())?;
    file.as_file().sync_all()?;
    match file.persist_noclobber(path) {
        Ok(_) => Ok(key),
        Err(error) if error.error.kind() == io::ErrorKind::AlreadyExists => read_identity(path),
        Err(error) => Err(error.into()),
    }
}

pub(crate) const ACCOUNT_IDENTITY_FILE: &str = "relay-account.key";

fn account_key(data_dir: &Path) -> Result<SecretKey> {
    let path = data_dir.join(ACCOUNT_IDENTITY_FILE);
    if path.try_exists()? {
        read_identity(&path)
    } else {
        load_or_create_identity(&data_dir.join(CLIENT_IDENTITY_FILE))
    }
}

fn map_relay_error(error: RelayError, relay_url: Option<&str>) -> anyhow::Error {
    match error {
        RelayError::Unauthorized => {
            anyhow::Error::new(error).context("The host has not approved this client yet")
        }
        RelayError::Busy => {
            anyhow::Error::new(error).context("The host is busy with another session")
        }
        RelayError::Timeout => anyhow::Error::new(error).context(match relay_url {
            Some(url) => format!("Could not reach the paired host via {url} (timed out)"),
            None => "Could not reach the paired host (timed out)".into(),
        }),
        RelayError::TooLarge => anyhow!("Audio chunk exceeded the 1 MiB relay limit"),
        RelayError::HandlerFailed => anyhow!("The paired host could not process the request"),
        other => anyhow!(other),
    }
}

struct AccountRpcClient {
    origin: String,
    http: reqwest::Client,
    token: String,
}

impl AccountRpcClient {
    async fn from_vault(api: &str) -> Result<Self> {
        let origin = parse_api_origin(api)?;
        let token = load_account_token(&origin).await?;
        Self::with_token(origin, token)
    }

    fn with_token(origin: String, token: String) -> Result<Self> {
        let http = crate::http_client::account(&origin)?;
        Ok(Self {
            origin,
            http,
            token,
        })
    }

    async fn rpc(&self, method: &'static str, body: Value) -> Result<Value> {
        use crate::relay_account_http as budget;
        budget::before_request(&self.origin, Some(&self.token))?;
        let request = self
            .http
            .post(format!("{}/koel.cloud.v1.{}", self.origin, method))
            .header("Connect-Protocol-Version", "1")
            .bearer_auth(&self.token)
            .json(&body);
        let response = budget::send(method, request).await?;
        budget::after_response(&self.origin, Some(&self.token), &response).await?;
        if method == "PairingService/Get"
            && matches!(response.status().as_u16(), 400 | 403 | 404 | 412)
        {
            bail!("Select an available host");
        }
        let response = response.error_for_status()?;
        ensure!(
            response.status().is_success(),
            "Unexpected account service redirect"
        );
        Ok(response.json().await?)
    }

    async fn register_client(&self, key: &SecretKey, name: &str) -> Result<()> {
        let endpoint = key.public().to_string();
        let challenge_resp = self
            .rpc("DeviceService/Challenge", json!({ "endpoint": endpoint }))
            .await?;
        let challenge = challenge_resp["challenge"]
            .as_str()
            .context("Missing registration challenge")?;
        let signature = STANDARD.encode(key.sign(challenge.as_bytes()).to_bytes());
        self.rpc(
            "DeviceService/Register",
            json!({
                "endpoint": endpoint,
                "challenge": challenge,
                "signature": signature,
                "name": name,
                "platform": client_platform(),
                "role": "client",
            }),
        )
        .await?;
        Ok(())
    }

    async fn request_pairing(&self, host: EndpointId) -> Result<String> {
        let resp = self
            .rpc(
                "PairingService/SelectHost",
                json!({ "host": host.to_string() }),
            )
            .await?;
        resp["id"]
            .as_str()
            .map(str::to_owned)
            .context("Missing pairing request ID")
    }

    async fn get_pairing(&self, id: &str) -> Result<(String, Option<EndpointId>)> {
        let resp = self.rpc("PairingService/Get", json!({ "id": id })).await?;
        let request = &resp["request"];
        let status = request["status"]
            .as_str()
            .context("Missing pairing request status")?
            .to_string();
        let host = request["host"]
            .as_str()
            .map(parse_endpoint_id)
            .transpose()?;
        Ok((status, host))
    }
}

async fn load_account_token(origin: &str) -> Result<String> {
    let provider = origin.to_owned();
    let token = crate::credentials::relay_credential(move || {
        SystemCredentialVault.get_secret("account-dev", &provider)
    })
    .await?
    .filter(|value| !value.is_empty())
    .ok_or_else(|| crate::relay_account_http::missing_session(origin))?;
    crate::relay_account_http::check_session(origin, &token)?;
    Ok(token)
}

pub(crate) fn parse_api_origin(api: &str) -> Result<String> {
    let url = url::Url::parse(api.trim()).context("Invalid API origin")?;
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
    let origin = url.origin().ascii_serialization();
    #[cfg(not(feature = "relay-dev"))]
    ensure!(
        origin == GOOGLE_API_ORIGIN
            || (cfg!(test) && matches!(url.host_str(), Some("localhost" | "127.0.0.1"))),
        "Unexpected Koelony Cloud API origin"
    );
    Ok(origin)
}

async fn bind_relay_node(data_dir: &Path, key: SecretKey, url: RelayUrl) -> Result<Node> {
    #[cfg(feature = "relay-dev")]
    {
        let ca_path = data_dir.join("relay-ca.der");
        match fs::read(&ca_path) {
            Ok(ca) => {
                return Node::bind_dev_relay(key, url.clone(), ca)
                    .await
                    .map_err(|err| map_relay_error(err, Some(&url.to_string())));
            }
            Err(err) if err.kind() == io::ErrorKind::NotFound => {}
            Err(err) => return Err(err).context("Could not read configured relay CA"),
        }
    }
    #[cfg(not(feature = "relay-dev"))]
    let _ = data_dir;
    Node::bind(key, Transport::RelayOnly { url: url.clone() })
        .await
        .map_err(|err| map_relay_error(err, Some(&url.to_string())))
}

fn is_usable_direct_locator(addr: &SocketAddr) -> bool {
    !addr.ip().is_unspecified() && !addr.ip().is_multicast() && addr.port() != 0
}

type RoutedSession = (Node, Session, ClientPath);

fn admission_refused(error: &anyhow::Error) -> bool {
    matches!(
        error.downcast_ref::<RelayError>(),
        Some(RelayError::Unauthorized)
    )
}

// Cancelling a competing handshake must close its endpoint even if admission has started.
struct ConnectingNode(Option<Node>);

impl Drop for ConnectingNode {
    fn drop(&mut self) {
        if let Some(node) = self.0.take() {
            tokio::spawn(node.close());
        }
    }
}

async fn admit_route(node: Node, peer: EndpointAddr) -> Result<(Node, Session), RelayError> {
    let mut pending = ConnectingNode(Some(node));
    let session = pending
        .0
        .as_ref()
        .expect("pending node")
        .connect(peer)
        .await?;
    Ok((pending.0.take().expect("admitted node"), session))
}

async fn connect_direct(
    key: &SecretKey,
    host: EndpointId,
    locators: &[SocketAddr],
) -> Result<RoutedSession> {
    // A host can advertise Wi-Fi from a different network and a reachable tailnet address.
    // Give each its own socket so the winning path can be reported accurately.
    let mut attempts = stream::iter(locators.iter().copied().filter(is_usable_direct_locator))
        .map(|locator| async move {
            let bind: SocketAddr = if locator.is_ipv4() {
                ([0; 4], 0).into()
            } else {
                ([0u16; 8], 0).into()
            };
            let node = Node::bind(key.clone(), Transport::Lan { bind }).await?;
            let (node, session) =
                admit_route(node, EndpointAddr::new(host).with_ip_addr(locator)).await?;
            let path = if is_tailscale_ip(locator.ip()) {
                ClientPath::Tailscale
            } else {
                ClientPath::Lan
            };
            Ok((node, session, path))
        })
        .buffer_unordered(2);
    let mut last = anyhow!("No direct host address is configured");
    while let Some(result) = attempts.next().await {
        match result {
            Ok(session) => return Ok(session),
            Err(error @ RelayError::Unauthorized) => return Err(map_relay_error(error, None)),
            Err(error) => last = map_relay_error(error, None),
        }
    }
    Err(last)
}

async fn connect_via_relay(
    data_dir: &Path,
    key: SecretKey,
    host: EndpointId,
    raw_relay: &str,
) -> Result<RoutedSession> {
    let url = validate_relay_url(raw_relay)?;
    let node = bind_relay_node(data_dir, key, url.clone()).await?;
    let (node, session) = admit_route(node, EndpointAddr::new(host).with_relay_url(url))
        .await
        .map_err(|error| map_relay_error(error, Some(raw_relay)))?;
    if session.selected_path() != Some(NetworkPath::Relay) {
        let path = session.selected_path();
        drop(session);
        node.close().await;
        bail!("Expected relay transport path, got {path:?}");
    }
    Ok((node, session, ClientPath::Relay))
}

/// Prefer direct transport. Start a relay attempt after a short head start, while slow
/// direct handshakes continue. Each session retries the advertised direct routes.
pub async fn connect_session(
    data_dir: &Path,
    key: SecretKey,
    host: EndpointId,
    relay_url: Option<&str>,
    direct_locators: &[SocketAddr],
    force_relay: bool,
) -> Result<RoutedSession> {
    let relay_url = relay_url.map(str::trim).filter(|url| !url.is_empty());
    if force_relay || direct_locators.is_empty() {
        return connect_via_relay(
            data_dir,
            key,
            host,
            relay_url.context("No relay URL is configured")?,
        )
        .await;
    }
    let direct = connect_direct(&key, host, direct_locators);
    let Some(url) = relay_url else {
        return direct.await;
    };
    prefer_direct(direct, connect_via_relay(data_dir, key.clone(), host, url)).await
}

async fn prefer_direct<T>(
    direct: impl std::future::Future<Output = Result<T>>,
    relay: impl std::future::Future<Output = Result<T>>,
) -> Result<T> {
    tokio::pin!(direct, relay);
    if let Ok(result) = tokio::time::timeout(Duration::from_secs(3), &mut direct).await {
        return match result {
            Err(error) if !admission_refused(&error) => relay.await,
            other => other,
        };
    }
    let first = tokio::select! {
        biased;
        result = &mut direct => (result, true),
        result = &mut relay => (result, false),
    };
    match first {
        (Err(error), direct_finished) if !admission_refused(&error) => {
            if direct_finished {
                relay.await
            } else {
                direct.await
            }
        }
        (result, _) => result,
    }
}

/// Sends `Request::Locators` over an already-admitted session, verifies the Host Endpoint ID,
/// and returns discovered direct locators + RTT latency.
pub async fn probe_session(
    session: &mut Session,
    expected_host: EndpointId,
    path: ClientPath,
) -> Result<TestConnectionResult> {
    let started = Instant::now();
    let reply = session
        .request(LOCATORS_REQUEST)
        .await
        .map_err(|err| map_relay_error(err, None))?;
    let latency_ms = started.elapsed().as_millis().min(u128::from(u32::MAX)) as u32;
    let parsed: LocatorReply =
        serde_json::from_slice(&reply).context("Invalid locator reply from Relay host")?;
    ensure!(parsed.version == 1, "Unsupported locator reply version");
    let replied_host = parse_endpoint_id(&parsed.host_endpoint_id)?;
    ensure!(
        replied_host == expected_host,
        "Host Endpoint ID mismatch in locator reply"
    );
    let mut discovered_locators = Vec::new();
    for addr in std::iter::once(parsed.locator).chain(parsed.extra_locators) {
        if is_usable_direct_locator(&addr) && !discovered_locators.contains(&addr) {
            discovered_locators.push(addr);
        }
    }
    Ok(TestConnectionResult {
        connected: true,
        path,
        path_label: path.label().to_string(),
        latency_ms,
        host_endpoint_id: expected_host.to_string(),
        discovered_locators,
    })
}

/// Splits 16-bit LE mono 16 kHz PCM into canonical chunks of at most 30 seconds (`MAX_PCM_BYTES`).
pub fn split_pcm_chunks(pcm: &[u8]) -> Vec<&[u8]> {
    let even_len = pcm.len() & !1;
    if even_len == 0 {
        return Vec::new();
    }
    pcm[..even_len].chunks(MAX_PCM_BYTES).collect()
}

fn is_cjk_char(ch: char) -> bool {
    matches!(
        ch as u32,
        0x3000..=0x303F
            | 0x3400..=0x4DBF
            | 0x4E00..=0x9FFF
            | 0xF900..=0xFAFF
            | 0xFF00..=0xFFEF
    )
}

/// Joins chunk transcripts cleanly, avoiding spurious spaces between adjacent CJK characters.
pub fn join_transcript_chunks(chunks: &[String]) -> String {
    let mut out = String::new();
    for piece in chunks {
        let trimmed = piece.trim();
        if trimmed.is_empty() {
            continue;
        }
        if let (Some(prev_last), Some(next_first)) = (out.chars().last(), trimmed.chars().next()) {
            if !(is_cjk_char(prev_last) && is_cjk_char(next_first)) {
                out.push(' ');
            }
        }
        out.push_str(trimmed);
    }
    out
}

/// Sends canonical 16 kHz mono PCM16 WAV chunks over an admitted session and returns the
/// combined UTF-8 transcript.
/// A paired session whose recordings carry the dictionary.
struct WithWords<'a> {
    session: &'a mut Session,
    words: &'a [Term],
}

#[async_trait::async_trait]
impl HostTransport for WithWords<'_> {
    async fn send_wav(&mut self, payload: &[u8]) -> Result<Vec<u8>> {
        let request = crate::relay_wav::with_dictionary(payload.to_vec(), self.words);
        self.session.send_wav(&request).await
    }
}

/// Whether each paired host took dictionary words with the audio when it was last asked.
static SPEECH_DICTIONARY: std::sync::Mutex<Vec<(EndpointId, Instant, bool)>> =
    std::sync::Mutex::new(Vec::new());
const SPEECH_DICTIONARY_FOR: Duration = Duration::from_secs(5 * 60);

fn note_speech_dictionary(host: EndpointId, supported: bool) {
    let mut hosts = SPEECH_DICTIONARY.lock().unwrap_or_else(|e| e.into_inner());
    hosts.retain(|(known, checked, _)| *known != host && checked.elapsed() < SPEECH_DICTIONARY_FOR);
    hosts.push((host, Instant::now(), supported));
}

/// A failed check sends the recording without the words instead of failing it.
async fn takes_speech_dictionary(session: &mut Session, host: EndpointId) -> bool {
    let known = SPEECH_DICTIONARY
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .iter()
        .find(|(known, checked, _)| *known == host && checked.elapsed() < SPEECH_DICTIONARY_FOR)
        .map(|(_, _, supported)| *supported);
    if let Some(supported) = known {
        return supported;
    }
    let supported = match session_capabilities(session).await {
        Ok(models) => models.speech_dictionary,
        Err(error) if error == UPDATE_HOST => false,
        Err(_) => return false,
    };
    note_speech_dictionary(host, supported);
    supported
}

async fn session_capabilities(session: &mut Session) -> Result<Capabilities, String> {
    decode_model_reply(
        tokio::time::timeout(
            CAPABILITIES_TIMEOUT,
            session.request(br#"{"v":1,"kind":"capabilities"}"#),
        )
        .await,
    )
}

pub async fn transcribe_pcm_on_session(
    session: &mut Session,
    pcm: &[u8],
    probe: Option<&UploadProbe>,
) -> Result<Option<String>> {
    transcribe_pcm(session, pcm, probe).await
}

async fn transcribe_pcm(
    transport: &mut impl HostTransport,
    pcm: &[u8],
    probe: Option<&UploadProbe>,
) -> Result<Option<String>> {
    let chunks = split_pcm_chunks(pcm);
    if chunks.is_empty() {
        return Ok(None);
    }
    if let Some(probe) = probe {
        let total_wav_bytes = chunks
            .iter()
            .map(|part| part.len() + WAV_HEADER_BYTES)
            .sum();
        probe.mark_started(total_wav_bytes);
    }

    // Keep only the current WAV alongside the recording, even for a full ten-minute take.
    let mut pieces = Vec::with_capacity(chunks.len());
    for chunk in chunks {
        let wav = WhisperCompatProvider::build_wav(chunk, SAMPLE_RATE);
        ensure!(
            canonical_pcm(&wav).is_some(),
            "Generated WAV did not satisfy canonical 16 kHz mono PCM16 format"
        );
        let reply = transport.send_wav(&wav).await?;
        let text =
            String::from_utf8(reply).context("Relay host returned non-UTF-8 transcript bytes")?;
        let trimmed = text.trim();
        if !trimmed.is_empty() {
            pieces.push(trimmed.to_string());
        }
    }

    if let Some(probe) = probe {
        probe.mark_finished();
    }
    let combined = join_transcript_chunks(&pieces);
    Ok((!combined.is_empty()).then_some(combined))
}

/// Sends a `Request::Translate` payload over an admitted session and returns the translated text.
pub async fn translate_on_session(
    session: &mut Session,
    text: &str,
    target: &str,
) -> Result<String> {
    let trimmed = text.trim();
    ensure!(!trimmed.is_empty(), "Translation text must not be empty");
    let payload = serde_json::to_vec(&json!({
        "v": 1,
        "kind": "translate",
        "text": trimmed,
        "target": target.trim(),
    }))?;
    let reply = session
        .request(&payload)
        .await
        .map_err(|err| map_relay_error(err, None))?;
    String::from_utf8(reply).context("Relay host returned non-UTF-8 translation bytes")
}

/// High-level helper used by `stt::relay::RelaySttProvider` to transcribe captured PCM via the
/// configured Relay host preset.
pub async fn transcribe_pcm_for_preset(
    data_dir_override: Option<&Path>,
    host_id: EndpointId,
    relay_url: &str,
    pcm: &[u8],
    words: &[Term],
    probe: Option<&UploadProbe>,
) -> Result<Option<String>> {
    let dir = match data_dir_override {
        Some(path) => path.to_path_buf(),
        None => data_dir()?,
    };
    let settings = ClientSettings::load(&dir.join(CLIENT_SETTINGS_FILE)).unwrap_or_default();
    let started = Instant::now();
    let mut lease = lease_route(&dir, host_id, relay_url, &settings, DialMode::Interactive).await?;
    let path = lease.route().2;
    let session = &mut lease.route().1;
    let result = if !words.is_empty() && takes_speech_dictionary(session, host_id).await {
        transcribe_pcm(&mut WithWords { session, words }, pcm, probe).await
    } else {
        transcribe_pcm_on_session(session, pcm, probe).await
    };
    lease.finish().await;

    let elapsed_ms = started.elapsed().as_millis();
    match &result {
        Ok(text) => {
            tracing::info!(
                path = path.presence_value(),
                elapsed_ms,
                transcript_bytes = text.as_ref().map_or(0, String::len),
                "Relay client speech request completed"
            );
        }
        Err(_) => {
            tracing::warn!(
                path = path.presence_value(),
                elapsed_ms,
                "Relay client speech request failed"
            );
        }
    }
    result
}

/// Tests connectivity for a `SpeechPreset` of kind `SpeechProviderKind::Relay`.
pub async fn test_preset_connection(preset: &SpeechPreset) -> Result<TestConnectionResult> {
    ensure!(preset.is_relay(), "Not a Relay speech preset");
    let host_id = parse_endpoint_id(&preset.model)?;
    let dir = data_dir()?;
    let settings = ClientSettings::load(&dir.join(CLIENT_SETTINGS_FILE)).unwrap_or_default();
    let mut lease = lease_route(
        &dir,
        host_id,
        &preset.base_url,
        &settings,
        DialMode::Interactive,
    )
    .await?;
    let path = lease.route().2;
    let result = probe_session(&mut lease.route().1, host_id, path).await;
    lease.finish().await;
    result
}

#[cfg(test)]
async fn connect_saved_preset(
    dir: &Path,
    host: EndpointId,
    url: &str,
    settings: &ClientSettings,
) -> Result<RoutedSession> {
    let rpc = if url == LOCAL_RELAY {
        None
    } else {
        ensure!(
            settings.approved_host_id == Some(host),
            "Sign in and select this host again"
        );
        let origin = settings
            .api_origin
            .as_deref()
            .ok_or(crate::relay_account_http::SessionExpired)?;
        Some(AccountRpcClient::from_vault(origin).await?)
    };
    connect_saved_preset_with_policy(
        dir,
        host,
        url,
        settings,
        DialMode::Interactive,
        rpc.as_ref(),
    )
    .await
}

async fn connect_saved_preset_with_policy(
    dir: &Path,
    host: EndpointId,
    url: &str,
    settings: &ClientSettings,
    mode: DialMode,
    rpc: Option<&AccountRpcClient>,
) -> Result<RoutedSession> {
    if url == LOCAL_RELAY {
        return connect_manual(dir, host, settings).await;
    }
    ensure!(
        settings.approved_host_id == Some(host),
        "Sign in and select this host again"
    );
    let effective = settings.effective_relay_url();
    let url = if url.trim().is_empty() {
        &effective
    } else {
        url.trim()
    };
    validate_relay_url(url)?;
    let key = account_key(dir)?;
    let open = || {
        connect_session(
            dir,
            key.clone(),
            host,
            Some(url),
            &settings.direct_locators,
            settings.force_relay,
        )
    };
    let first = open().await;
    let Some(rpc) = rpc
        .filter(|_| mode != DialMode::Background && first.as_ref().is_err_and(admission_refused))
    else {
        return first;
    };
    let saved = ClientSettings::load(&dir.join(CLIENT_SETTINGS_FILE))?;
    ensure!(
        saved.approved_host_id == Some(host)
            && saved.api_origin.as_deref() == Some(rpc.origin.as_str()),
        "The selected host changed"
    );
    wait_for_host_refresh(rpc, host, mode == DialMode::Selecting).await?;
    open().await
}

async fn wait_for_host_refresh(
    rpc: &AccountRpcClient,
    host: EndpointId,
    selecting: bool,
) -> Result<()> {
    // Selection validation and the host's refresh can take place at the same time.
    // Never open again until both the minimum interval and validation have completed.
    let retry_at = tokio::time::Instant::now() + Duration::from_secs(if selecting { 2 } else { 1 });
    let (status, selected) = rpc.get_pairing("").await?;
    ensure!(
        status == "approved" && selected == Some(host),
        "Select an available host"
    );
    tokio::time::sleep_until(retry_at).await;
    Ok(())
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum DialMode {
    Background,
    Interactive,
    Selecting,
}

#[derive(Clone, PartialEq, Eq)]
struct CloudTarget {
    directory: PathBuf,
    host: EndpointId,
    origin: String,
    url: String,
}

#[derive(Default)]
struct OfflineBackoff {
    target: Option<CloudTarget>,
    failures: usize,
    next: Option<tokio::time::Instant>,
}

impl OfflineBackoff {
    fn wait(
        &mut self,
        target: &CloudTarget,
        now: tokio::time::Instant,
        mode: DialMode,
    ) -> Option<Duration> {
        if self.target.as_ref() != Some(target) {
            *self = Self {
                target: Some(target.clone()),
                ..Self::default()
            };
        }
        if mode != DialMode::Background {
            return None;
        }
        self.next
            .and_then(|next| next.checked_duration_since(now))
            .filter(|wait| !wait.is_zero())
    }

    fn failed(&mut self, now: tokio::time::Instant) -> Duration {
        const RETRY_SECS: [u64; 5] = [60, 120, 240, 480, 900];
        let wait = Duration::from_secs(RETRY_SECS[self.failures]);
        self.failures = (self.failures + 1).min(RETRY_SECS.len() - 1);
        self.next = Some(now + wait);
        wait
    }
}

#[derive(Debug)]
struct HostOffline(Duration);

impl std::fmt::Display for HostOffline {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("Host device offline")
    }
}

impl std::error::Error for HostOffline {}

static CLOUD_BACKOFF: std::sync::Mutex<OfflineBackoff> = std::sync::Mutex::new(OfflineBackoff {
    target: None,
    failures: 0,
    next: None,
});

fn host_unreachable(error: &anyhow::Error) -> bool {
    matches!(
        error.downcast_ref::<RelayError>(),
        Some(RelayError::Timeout | RelayError::Transport(_) | RelayError::SessionClosed)
    )
}

#[cfg(test)]
mod offline_backoff_tests {
    use super::*;

    #[test]
    fn an_offline_host_backs_off_while_interactive_dials_and_target_changes_bypass_it() {
        let host = CloudTarget {
            directory: "fixture".into(),
            host: SecretKey::generate().public(),
            origin: "https://account.example.test".into(),
            url: "https://relay.example.test".into(),
        };
        let mut backoff = OfflineBackoff::default();
        let start = tokio::time::Instant::now();
        let mut dials = Vec::new();
        for seconds in (0..3600).step_by(5) {
            let now = start + Duration::from_secs(seconds);
            if backoff.wait(&host, now, DialMode::Background).is_none() {
                dials.push(seconds);
                backoff.failed(now);
            }
        }
        assert_eq!(dials, [0, 60, 180, 420, 900, 1800, 2700]);
        let now = start + Duration::from_secs(2900);
        assert_eq!(
            backoff.wait(&host, now, DialMode::Background),
            Some(Duration::from_secs(700))
        );
        assert_eq!(backoff.wait(&host, now, DialMode::Interactive), None);
        let second = CloudTarget {
            host: SecretKey::generate().public(),
            ..host
        };
        assert_eq!(backoff.wait(&second, now, DialMode::Background), None);
    }
}

struct CloudRoute {
    target: CloudTarget,
    token: String,
    route: RoutedSession,
}

static CLOUD_ROUTE: tokio::sync::Mutex<Option<CloudRoute>> = tokio::sync::Mutex::const_new(None);
const KEEPALIVE: &[u8] = br#"{"v":1,"kind":"keepalive"}"#;

async fn close_cloud_route(slot: &mut Option<CloudRoute>) {
    if let Some(route) = slot.take() {
        drop(route.route.1);
        route.route.0.close().await;
    }
}

fn start_keepalive(app: tauri::AppHandle) {
    tauri::async_runtime::spawn(async move {
        loop {
            tokio::time::sleep(Duration::from_secs(180)).await;
            let mut slot = CLOUD_ROUTE.lock().await;
            let Some(route) = slot.as_mut() else { continue };
            let live = route.route.1.is_open()
                && crate::relay_account_http::check_session(&route.target.origin, &route.token)
                    .is_ok();
            if live {
                // Older hosts return HandlerFailed for this frame without closing the stream.
                let reply =
                    tokio::time::timeout(Duration::from_secs(5), route.route.1.request(KEEPALIVE))
                        .await;
                if matches!(reply, Ok(Ok(_) | Err(RelayError::HandlerFailed))) {
                    continue;
                }
            }
            close_cloud_route(&mut slot).await;
            drop(slot);
            let _ = app.emit("relay-model-health-changed", ());
        }
    });
}

enum RouteLease {
    Cloud(tokio::sync::MutexGuard<'static, Option<CloudRoute>>),
    Local(RoutedSession),
}
impl RouteLease {
    fn route(&mut self) -> &mut RoutedSession {
        match self {
            Self::Cloud(slot) => &mut slot.as_mut().expect("leased cloud stream").route,
            Self::Local(route) => route,
        }
    }
    async fn finish(self) {
        if let Self::Local((node, session, _)) = self {
            drop(session);
            node.close().await;
        }
    }
}

async fn lease_route(
    dir: &Path,
    host: EndpointId,
    url: &str,
    settings: &ClientSettings,
    mode: DialMode,
) -> Result<RouteLease> {
    if url == LOCAL_RELAY {
        return Ok(RouteLease::Local(
            connect_manual(dir, host, settings).await?,
        ));
    }
    ensure!(
        settings.approved_host_id == Some(host),
        "Sign in and select this host again"
    );
    let origin = settings
        .api_origin
        .as_deref()
        .ok_or(crate::relay_account_http::SessionExpired)?;
    let target = CloudTarget {
        directory: dir.into(),
        host,
        origin: origin.into(),
        url: url.into(),
    };
    let mut slot = CLOUD_ROUTE.lock().await;
    if slot.as_ref().is_some_and(|cached| {
        cached.target == target
            && cached.route.1.is_open()
            && crate::relay_account_http::check_session(origin, &cached.token).is_ok()
    }) {
        return Ok(RouteLease::Cloud(slot));
    }
    if let Some(wait) = CLOUD_BACKOFF
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .wait(&target, tokio::time::Instant::now(), mode)
    {
        return Err(HostOffline(wait).into());
    }
    close_cloud_route(&mut slot).await;
    let rpc = AccountRpcClient::from_vault(origin).await?;
    let route =
        match connect_saved_preset_with_policy(dir, host, url, settings, mode, Some(&rpc)).await {
            Ok(route) => route,
            Err(error) if host_unreachable(&error) => {
                let wait = CLOUD_BACKOFF
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .failed(tokio::time::Instant::now());
                return Err(HostOffline(wait).into());
            }
            Err(error) => return Err(error),
        };
    *CLOUD_BACKOFF.lock().unwrap_or_else(|e| e.into_inner()) = OfflineBackoff::default();
    *slot = Some(CloudRoute {
        target,
        token: rpc.token,
        route,
    });
    Ok(RouteLease::Cloud(slot))
}

pub(crate) const UPDATE_HOST: &str = "Update Munia on the host to use its AI or Search.";
pub(crate) const HOST_BUSY: &str = "The host is busy. Try again.";
const MODEL_UNAVAILABLE: &str = "Couldn't reach the host's models. Try again.";
pub(crate) const CAPABILITIES_TIMEOUT: Duration = Duration::from_secs(5);

fn encode_model_request(payload: &Value) -> Result<Vec<u8>> {
    let payload = serde_json::to_vec(&payload).map_err(|_| anyhow!(MODEL_UNAVAILABLE))?;
    if payload.len() > relay_models::JSON_BYTES {
        return Err(anyhow!("The request is too large for a paired device."));
    }
    Ok(payload)
}

async fn model_route(preset: &SpeechPreset, mode: DialMode) -> Result<RouteLease> {
    let dir = data_dir().map_err(|_| anyhow!(MODEL_UNAVAILABLE))?;
    let host_id = parse_endpoint_id(&preset.model).map_err(|_| anyhow!(MODEL_UNAVAILABLE))?;
    let settings = ClientSettings::load(&dir.join(CLIENT_SETTINGS_FILE))
        .map_err(|_| anyhow!(MODEL_UNAVAILABLE))?;
    lease_route(&dir, host_id, &preset.base_url, &settings, mode)
        .await
        .map_err(|error| {
            if error.is::<HostOffline>() {
                error
            } else {
                anyhow!(MODEL_UNAVAILABLE)
            }
        })
}

async fn model_request<T: serde::de::DeserializeOwned>(
    preset: &SpeechPreset,
    payload: Value,
    timeout: Duration,
    mode: DialMode,
) -> Result<T> {
    let payload = encode_model_request(&payload)?;
    let mut lease = model_route(preset, mode).await?;
    let response = tokio::time::timeout(timeout, lease.route().1.request(&payload)).await;
    lease.finish().await;
    decode_model_reply(response).map_err(|error| anyhow!(error))
}

pub(crate) fn decode_model_reply<T: serde::de::DeserializeOwned>(
    response: Result<Result<Vec<u8>, RelayError>, tokio::time::error::Elapsed>,
) -> Result<T, String> {
    let response = match response {
        Ok(Ok(response)) => response,
        Ok(Err(RelayError::HandlerFailed)) => return Err(UPDATE_HOST.into()),
        Err(_) => return Err("The host took too long to respond.".into()),
        _ => return Err(MODEL_UNAVAILABLE.into()),
    };
    decode_model_bytes(&response)
}

fn decode_model_bytes<T: serde::de::DeserializeOwned>(response: &[u8]) -> Result<T, String> {
    if response.len() > relay_models::JSON_BYTES {
        return Err(MODEL_UNAVAILABLE.into());
    }
    match serde_json::from_slice::<Reply<T>>(response).map_err(|_| MODEL_UNAVAILABLE)? {
        Reply::Success(value) => Ok(value),
        Reply::Failure { error } => Err(match error {
            Failure::InvalidRequest => "The host rejected this request.",
            Failure::NotConfigured => "This model isn't set up on the host.",
            Failure::Busy => HOST_BUSY,
            Failure::Timeout => "The host took too long to respond.",
            Failure::Failed => "The host couldn't complete the model request.",
        }
        .into()),
    }
}

fn validate_chat(messages: &[Value]) -> Result<(), String> {
    let checked: Vec<relay_models::Message> =
        serde_json::from_value(Value::Array(messages.to_vec()))
            .map_err(|_| "This request cannot run on a paired device.")?;
    if !relay_models::valid_messages(&checked) {
        return Err("This request is too large for a paired device.".into());
    }
    Ok(())
}

pub(crate) async fn chat_for_preset(
    preset: &SpeechPreset,
    messages: Vec<Value>,
) -> Result<String, String> {
    if preset.is_cloud_host() {
        return Err(HostedError::from(HostedCode::KindNotAvailable).to_string());
    }
    validate_chat(&messages)?;
    let reply: TextReply = model_request(
        preset,
        json!({ "v": 1, "kind": "chat", "messages": messages }),
        relay_models::CHAT_TIMEOUT + Duration::from_secs(3),
        DialMode::Interactive,
    )
    .await
    .map_err(|error| error.to_string())?;
    if reply.text.trim().is_empty() || reply.text.len() > relay_models::TEXT_BYTES {
        return Err(MODEL_UNAVAILABLE.into());
    }
    Ok(reply.text)
}

// Dedicated v1 requests are for plain speech. Edits, cursor context and custom
// instructions still need the richer chat prompt built by the originating device.
fn plain_model_request(req: &crate::llm::PolishRequest) -> bool {
    use crate::voice_intent::VoiceIntentKind;
    matches!(
        req.voice_intent.kind,
        VoiceIntentKind::DictateInsert | VoiceIntentKind::TranslateInsert
    ) && req.selected_text.is_none()
        && req.text_before_cursor.is_none()
        && req.text_after_cursor.is_none()
        && req.polish_custom_prompt.trim().is_empty()
        && req.active_scene_prompt.trim().is_empty()
        && req.mapped_scene_prompt.trim().is_empty()
        && req.raw_text.len() <= relay_models::TEXT_BYTES
        && (!req.translate_enabled
            || crate::storage::normalize_translation_code(&req.target_lang).is_some())
}

fn paired_request(
    req: &crate::llm::PolishRequest,
    sizes: &[(usize, usize)],
    host: &Capabilities,
) -> Result<Value> {
    let mut dictionary = host
        .dictionary
        .then(|| relay_models::dictionary::Dictionary::bounded(req, sizes));
    if host.dictionary && plain_model_request(req) {
        if !host.pronunciations {
            dictionary = dictionary.map(|words| words.without_pronunciations());
        }
        let spoken = crate::llm::spoken_text(&req.raw_text);
        return Ok(if req.translate_enabled {
            json!({"v":1,"kind":"translate","text":spoken,"target":req.target_lang,"dictionary":dictionary})
        } else {
            json!({"v":1,"kind":"polish","text":spoken,"dictionary":dictionary})
        });
    }
    let mut request = req.clone();
    (request.dictionary, request.correction_rules) = dictionary.unwrap_or_default().into_parts();
    let messages = crate::llm::openai::polish_messages(&request);
    validate_chat(&messages).map_err(|message| anyhow!(message))?;
    Ok(json!({"v":1,"kind":"chat","messages":messages}))
}

pub(crate) async fn paired_polish_on_session(
    session: &mut Session,
    req: &crate::llm::PolishRequest,
    sizes: &[(usize, usize)],
) -> Result<String> {
    // Probe on the very same authenticated stream as the request. A previous host's
    // capabilities (or a stale UI cache) cannot grant permission to send spellings.
    let host = match session_capabilities(session).await {
        Ok(models) => models,
        Err(e) if e == UPDATE_HOST => Capabilities::default(),
        Err(e) => bail!(e),
    };
    let request = paired_request(req, sizes, &host)?;
    let bytes = encode_model_request(&request)?;
    let timeout = if request["kind"] == "polish" {
        relay_models::polish_timeout(req.raw_text.len())
    } else {
        relay_models::CHAT_TIMEOUT
    };
    let reply =
        tokio::time::timeout(timeout + Duration::from_secs(3), session.request(&bytes)).await;
    // Translate v1 returns raw UTF-8. Never paste a structured rejection as text.
    let text = if request["kind"] == "translate" {
        let raw = reply.ok().and_then(Result::ok).context(MODEL_UNAVAILABLE)?;
        ensure!(
            !matches!(
                serde_json::from_slice::<Reply<Value>>(&raw),
                Ok(Reply::Failure { .. })
            ),
            MODEL_UNAVAILABLE
        );
        String::from_utf8(raw).map_err(|_| anyhow!(MODEL_UNAVAILABLE))?
    } else {
        decode_model_reply::<TextReply>(reply)
            .map_err(|e| anyhow!(e))?
            .text
    };
    ensure!(
        !text.trim().is_empty() && text.len() <= relay_models::TEXT_BYTES,
        MODEL_UNAVAILABLE
    );
    Ok(text)
}

pub(crate) async fn polish_for_preset(
    preset: &SpeechPreset,
    req: &crate::llm::PolishRequest,
    sizes: &[(usize, usize)],
    cloud_take: Option<hosted::Take>,
) -> Result<crate::llm::PolishResponse, crate::error::AppError> {
    let text = if preset.is_cloud_host() {
        let mut take = match cloud_take {
            Some(take) => take,
            None => HostedTransport::signed_in()
                .await
                .map_err(crate::error::AppError::HostedInference)?,
        };
        take.process(req, sizes)
            .await
            .map_err(crate::error::AppError::HostedInference)?
    } else {
        if req.dictionary.is_empty() && req.correction_rules.is_empty() {
            chat_for_preset(preset, crate::llm::openai::polish_messages(req)).await
        } else {
            let mut lease = model_route(preset, DialMode::Interactive)
                .await
                .map_err(|e| crate::error::AppError::Config(e.to_string()))?;
            let result = paired_polish_on_session(&mut lease.route().1, req, sizes).await;
            lease.finish().await;
            result.map_err(|e| e.to_string())
        }
        .map_err(crate::error::AppError::Config)?
    };
    use crate::llm::prompt;
    let text = prompt::plain_spaces(&text);
    let has_selection = req
        .selected_text
        .as_ref()
        .is_some_and(|text| !text.trim().is_empty());
    let polished_text = if prompt::final_period_rule_applies(req.voice_intent.kind, has_selection) {
        prompt::clean_dictation_output(&text, &req.raw_text, req.context.family)
    } else {
        text
    };
    Ok(crate::llm::PolishResponse { polished_text })
}

pub(crate) async fn search_for_preset(
    preset: &SpeechPreset,
    query: &str,
    focus: crate::web_search::SearchFocus,
    language: Option<&str>,
) -> Result<crate::web_search::SearchOutcome, String> {
    if preset.is_cloud_host() {
        return Err(HostedError::from(HostedCode::KindNotAvailable).to_string());
    }
    if query.trim().is_empty() || query.len() > relay_models::QUERY_BYTES {
        return Err("This search query is too large for a paired device.".into());
    }
    let started = Instant::now();
    let reply: SearchReply = model_request(
        preset,
        json!({ "v": 1, "kind": "search", "query": query, "focus": relay_models::Focus::from(focus), "language": language }),
        relay_models::SEARCH_TIMEOUT + Duration::from_secs(3),
        DialMode::Interactive,
    ).await.map_err(|error| error.to_string())?;
    let results = reply
        .results
        .into_iter()
        .filter(|row| {
            crate::web_search::is_openable_link(&row.url)
                && row.url.len() <= 2048
                && row.title.chars().count() <= crate::web_search::MAX_TITLE_CHARS
                && row.snippet.chars().count() <= crate::web_search::MAX_SNIPPET_CHARS
        })
        .take(crate::web_search::MAX_RESULTS)
        .collect();
    Ok(crate::web_search::SearchOutcome {
        results,
        elapsed: started.elapsed(),
    })
}

#[derive(Serialize)]
pub(crate) struct CapabilitiesView {
    #[serde(flatten)]
    models: Capabilities,
    legacy: bool,
    #[serde(rename = "retryAfterSeconds", skip_serializing_if = "Option::is_none")]
    retry_after_seconds: Option<u64>,
}

pub(crate) async fn cloud_capabilities() -> Result<Capabilities, HostedError> {
    HostedTransport::signed_in().await?.models().await
}

#[tauri::command]
pub(crate) async fn relay_client_capabilities(
    config: tauri::State<'_, ConfigManager>,
    retry: Option<bool>,
) -> Result<CapabilitiesView, Value> {
    let cfg = config.load().await.map_err(|_| json!(MODEL_UNAVAILABLE))?;
    let preset = cfg.active_speech_preset();
    if !preset.is_relay() {
        return Err(MODEL_UNAVAILABLE.into());
    }
    if preset.is_cloud_host() {
        return cloud_capabilities()
            .await
            .map(|models| CapabilitiesView {
                models,
                legacy: false,
                retry_after_seconds: None,
            })
            .map_err(|error| json!(error));
    }
    // Old hosts still provide Speech and the original Translate request.
    match model_request(
        preset,
        json!({ "v": 1, "kind": "capabilities" }),
        CAPABILITIES_TIMEOUT,
        if retry.unwrap_or(false) {
            DialMode::Interactive
        } else {
            DialMode::Background
        },
    )
    .await
    {
        Err(error) if error.is::<HostOffline>() => {
            let wait = error
                .downcast_ref::<HostOffline>()
                .expect("offline backoff")
                .0;
            Ok(CapabilitiesView {
                models: Capabilities::default(),
                legacy: false,
                retry_after_seconds: Some(wait.as_secs() + u64::from(wait.subsec_nanos() != 0)),
            })
        }
        Err(error) if error.to_string() == UPDATE_HOST => Ok(CapabilitiesView {
            models: Capabilities {
                speech: Some("Speech".into()),
                ..Capabilities::default()
            },
            legacy: true,
            retry_after_seconds: None,
        }),
        result => result
            .map(|models| CapabilitiesView {
                models,
                legacy: false,
                retry_after_seconds: None,
            })
            .map_err(|error| json!(error.to_string())),
    }
}

pub(crate) async fn clear_account_speech_presets(
    app: &tauri::AppHandle,
    config: &ConfigManager,
) -> Result<()> {
    let mut cfg = config.load().await?;
    if remove_account_speech_presets(&mut cfg) {
        config.save(&cfg).await?;
        emit_speech_presets_patch(app, &cfg);
    }
    Ok(())
}

fn remove_account_speech_presets(cfg: &mut crate::storage::AppConfig) -> bool {
    let is_account_preset = |p: &SpeechPreset| p.is_relay() && p.base_url != LOCAL_RELAY;
    if !cfg.speech_presets.iter().any(is_account_preset) {
        return false;
    }
    if is_account_preset(cfg.active_speech_preset()) || !cfg.active_speech_preset().is_relay() {
        cfg.restore_speech_preset_after_relay();
    }
    cfg.speech_presets.retain(|p| !is_account_preset(p));
    true
}

async fn connect_manual(
    dir: &Path,
    host: EndpointId,
    settings: &ClientSettings,
) -> Result<(Node, Session, ClientPath)> {
    let route = settings
        .manual
        .as_ref()
        .filter(|route| route.host == host)
        .context("Pair with this device again")?;
    let key = load_or_create_identity(&dir.join(CLIENT_IDENTITY_FILE))?;
    connect_session(dir, key, host, None, &route.locators, false).await
}

async fn request_manual_pairing(
    node: &Node,
    host: EndpointId,
    locators: &[SocketAddr],
    token: &str,
    device_name: &str,
) -> Result<()> {
    for address in locators {
        let Ok(conn) = node
            .connect_pairing(EndpointAddr::new(host).with_ip_addr(*address))
            .await
        else {
            continue;
        };
        let (mut send, mut recv) = conn.open_bi().await?;
        let body = serde_json::to_vec(&json!({
            "token": token, "deviceName": device_name, "platform": client_platform(),
        }))?;
        send.write_all(&(body.len() as u32).to_be_bytes()).await?;
        send.write_all(&body).await?;
        send.finish()?;
        let frame =
            tokio::time::timeout(std::time::Duration::from_secs(65), recv.read_to_end(1024))
                .await??;
        let size: [u8; 4] = frame
            .get(..4)
            .context("Incomplete pairing reply")?
            .try_into()?;
        ensure!(
            u32::from_be_bytes(size) as usize == frame.len() - 4,
            "Incomplete pairing reply"
        );
        let reply: Value = serde_json::from_slice(&frame[4..])?;
        match reply["status"].as_str() {
            Some("approved") => {}
            Some("expired" | "invalid_token") => bail!("This pairing code expired or was stopped. Generate a new code on the other device."),
            Some("busy") => bail!("The other device is handling a pairing request. Wait a moment and try again."),
            _ => bail!("Pairing was not approved. Try a new code."),
        }
        return Ok(());
    }
    bail!("Could not reach this device over Wi-Fi or Tailscale")
}

#[tauri::command]
pub async fn relay_client_pair_local(
    app: tauri::AppHandle,
    client: tauri::State<'_, RelayClient>,
    config: tauri::State<'_, ConfigManager>,
    code: String,
    locator: Option<String>,
) -> Result<TestConnectionResult, String> {
    let action = async {
        ensure!(code.len() <= 1024, "Invalid pairing code");
        let key = load_or_create_identity(&client.data_dir.join(CLIENT_IDENTITY_FILE))?;
        let mut locator = locator;
        let offer: ManualPairingCode = if code.trim_start().starts_with('{') {
            serde_json::from_str(code.trim()).context("Invalid pairing code")?
        } else {
            let short =
                koel_connect::short_pairing::Code::parse(&code).context("Invalid pairing code")?;
            let address: SocketAddr = locator
                .take()
                .context("Enter the device IP and port")?
                .parse()
                .context("Invalid device address")?;
            ensure!(
                koel_connect::short_pairing::private_locator(address),
                "Pairing requires a Wi-Fi or Tailscale address"
            );
            let offer = koel_connect::short_pairing::resolve(&short, address, key.clone())
                .await
                .map_err(|_| {
                    anyhow!("Could not connect. Check the device address and current pairing code.")
                })?;
            ManualPairingCode {
                version: 2,
                transport: "lan".into(),
                locator: SocketAddr::new(address.ip(), offer.port),
                extra_locators: Vec::new(),
                host_endpoint_id: offer.host.to_string(),
                pairing_token: Some(
                    base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(offer.token),
                ),
                host_name: Some(offer.name),
            }
        };
        ensure!(
            matches!(offer.version, 1 | 2) && offer.transport == "lan",
            "Invalid pairing code"
        );
        let host = parse_endpoint_id(&offer.host_endpoint_id)?;
        let locators = if let Some(locator) = locator {
            vec![locator
                .parse()
                .context("Enter a valid IPv4 address and port")?]
        } else {
            let mut locators = vec![offer.locator];
            locators.extend(offer.extra_locators);
            locators
        };
        ensure!(locators.len() <= 8 && locators.iter().all(|address| {
            matches!(address.ip(), IpAddr::V4(ip) if ip.is_private() || is_tailscale_ip(IpAddr::V4(ip))) && address.port() != 0
        }), "Pairing requires a Wi-Fi or Tailscale address");
        if offer.version == 2 {
            let token = offer
                .pairing_token
                .as_deref()
                .filter(|token| token.len() == 22)
                .context("Invalid pairing code")?;
            let name = client
                .state
                .lock()
                .await
                .device_name
                .clone()
                .unwrap_or_else(|| "This device".into());
            let node = Node::bind(
                key.clone(),
                Transport::Lan {
                    bind: ([0, 0, 0, 0], 0).into(),
                },
            )
            .await?;
            let result = request_manual_pairing(&node, host, &locators, token, &name).await;
            node.close().await;
            result?;
        }
        let (node, mut session, path) =
            connect_session(&client.data_dir, key, host, None, &locators, false).await?;
        let result = probe_session(&mut session, host, path).await;
        drop(session);
        node.close().await;
        let result = result?;
        let mut cfg = config.load().await?;
        let mut settings = client.state.lock().await;
        settings.manual = Some(ManualRoute { host, locators });
        settings.save(&client.settings_file)?;
        let display_name = offer
            .host_name
            .filter(|name| !name.trim().is_empty())
            .unwrap_or_else(|| "Paired device".into());
        cfg.upsert_relay_speech_preset(
            &display_name,
            LOCAL_RELAY,
            &host.to_string(),
            Some(chrono::Utc::now().timestamp_millis() as u64),
        );
        config.save(&cfg).await?;
        emit_speech_presets_patch(&app, &cfg);
        Ok(result)
    };
    action
        .await
        .map_err(|error: anyhow::Error| error.to_string())
}

fn remove_cloud_host(cfg: &mut crate::storage::AppConfig) -> bool {
    if cfg.active_speech_preset().is_cloud_host() {
        cfg.restore_speech_preset_after_relay();
    }
    let before = cfg.speech_presets.len();
    cfg.speech_presets.retain(|preset| !preset.is_cloud_host());
    before != cfg.speech_presets.len()
}

pub(crate) async fn clear_cloud_host(app: &tauri::AppHandle, config: &ConfigManager) -> Result<()> {
    let mut cfg = config.load().await?;
    let selected = cfg.active_speech_preset().is_cloud_host();
    if !remove_cloud_host(&mut cfg) {
        return Ok(());
    }
    config.save(&cfg).await?;
    emit_speech_presets_patch(app, &cfg);
    if selected {
        let _ = app.emit("cloud-host-cleared", ());
    }
    Ok(())
}

#[tauri::command]
pub(crate) async fn clear_expired_cloud_host(
    app: tauri::AppHandle,
    config: tauri::State<'_, ConfigManager>,
) -> Result<(), String> {
    let _change = hosted::SESSION_CHANGE.write().await;
    clear_cloud_host(&app, &config)
        .await
        .map_err(|_| MODEL_UNAVAILABLE.into())
}

#[tauri::command]
pub(crate) async fn select_cloud_host(
    app: tauri::AppHandle,
    client: tauri::State<'_, RelayClient>,
    api: String,
    config: tauri::State<'_, ConfigManager>,
) -> Result<(), HostedError> {
    // A signed-in desktop can use Koel Cloud even without registering a paired device.
    let origin = parse_api_origin(&api).map_err(|_| HostedCode::InvalidRequest)?;
    {
        let mut settings = client.state.lock().await;
        if settings.api_origin.is_none() {
            settings.api_origin = Some(origin.clone());
            settings
                .save(&client.settings_file)
                .map_err(|_| HostedCode::Unavailable)?;
        }
        if settings.api_origin.as_deref() != Some(&origin) {
            return Err(HostedCode::Unauthenticated.into());
        }
    }
    let mut take = HostedTransport::signed_in().await?;
    let models = take.models().await?;
    if models.speech.is_none() || models.polish.is_none() {
        return Err(HostedCode::Unavailable.into());
    }
    let _change = hosted::SESSION_CHANGE
        .try_read()
        .map_err(|_| HostedCode::Unauthenticated)?;
    let mut cfg = config.load().await.map_err(|_| HostedCode::Unavailable)?;
    take.ensure_current()?;
    let now = chrono::Utc::now().timestamp_millis().max(1) as u64;
    cfg.upsert_relay_speech_preset(
        crate::storage::CLOUD_SERVICE_NAME,
        crate::storage::CLOUD_SPEECH_HOST,
        crate::storage::CLOUD_SPEECH_HOST,
        Some(now),
    );
    config
        .save(&cfg)
        .await
        .map_err(|_| HostedCode::Unavailable)?;
    emit_speech_presets_patch(&app, &cfg);
    Ok(())
}

fn emit_speech_presets_patch(app: &tauri::AppHandle, config: &crate::storage::AppConfig) {
    let _ = app.emit(
        "config:patch",
        json!({
            "speech_presets": config.speech_presets,
            "active_speech_preset_id": config.active_speech_preset_id,
        }),
    );
}

#[tauri::command]
pub async fn relay_client_status(
    client: tauri::State<'_, RelayClient>,
    config: tauri::State<'_, ConfigManager>,
) -> Result<RelayClientStatus, String> {
    let cfg = config.load().await.map_err(|e| e.to_string())?;
    let settings = client.state.lock().await;
    client
        .status_from(&settings, &cfg)
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn relay_client_register(
    app: tauri::AppHandle,
    client: tauri::State<'_, RelayClient>,
    relay_host: tauri::State<'_, crate::relay_host::RelayHost>,
    config: tauri::State<'_, ConfigManager>,
    api: String,
    name: String,
    relay: String,
) -> Result<RelayClientStatus, String> {
    let trimmed_name = name.trim();
    if trimmed_name.is_empty() || trimmed_name.len() > 80 {
        return Err("Enter a device name between 1 and 80 characters".to_string());
    }
    let validated_relay = validate_relay_url(&relay)
        .map_err(|e| e.to_string())?
        .to_string()
        .trim_end_matches('/')
        .to_string();
    let rpc = AccountRpcClient::from_vault(&api)
        .await
        .map_err(|e| e.to_string())?;
    let key = account_key(&client.data_dir).map_err(|e| e.to_string())?;

    if relay_host.is_hosting().await {
        return Err("Turn off hosting before choosing a host".into());
    }

    rpc.register_client(&key, trimmed_name)
        .await
        .map_err(|e| e.to_string())?;

    let cfg = config.load().await.map_err(|e| e.to_string())?;
    let mut settings = client.state.lock().await;
    settings.api_origin = Some(rpc.origin.clone());
    settings.relay_url = Some(validated_relay);
    settings.device_name = Some(trimmed_name.to_string());
    settings.registered_endpoint = Some(key.public());
    settings
        .save(&client.settings_file)
        .map_err(|e| e.to_string())?;
    let status = client
        .status_from(&settings, &cfg)
        .map_err(|e| e.to_string())?;
    drop(settings);
    let _ = app.emit("relay-pairing-changed", ());
    Ok(status)
}

#[tauri::command]
pub async fn relay_client_request_pairing(
    app: tauri::AppHandle,
    client: tauri::State<'_, RelayClient>,
    config: tauri::State<'_, ConfigManager>,
    relay: tauri::State<'_, crate::relay_host::RelayHost>,
    api: String,
    host_endpoint_id: String,
    host_name: String,
) -> Result<RelayClientStatus, String> {
    if relay.is_hosting().await {
        return Err("Turn off hosting before choosing a host".into());
    }
    let host_id = parse_endpoint_id(&host_endpoint_id).map_err(|e| e.to_string())?;
    let rpc = AccountRpcClient::from_vault(&api)
        .await
        .map_err(|e| e.to_string())?;
    let request_id = rpc
        .request_pairing(host_id)
        .await
        .map_err(|e| e.to_string())?;

    let cfg = config.load().await.map_err(|e| e.to_string())?;
    let mut settings = client.state.lock().await;
    settings.api_origin = Some(rpc.origin);
    let _ = request_id;
    if settings.approved_host_id != Some(host_id) {
        settings.last_path = None;
        settings.last_tested_at = None;
        settings.direct_locators.clear();
    }
    settings.pending_pairing_id = None;
    settings.pending_host_id = None;
    settings.pending_host_name = None;
    settings.approved_host_id = Some(host_id);
    settings.approved_host_name = Some(host_name);
    settings.decision = Some("approved".to_string());
    settings
        .save(&client.settings_file)
        .map_err(|e| e.to_string())?;
    let status = client
        .status_from(&settings, &cfg)
        .map_err(|e| e.to_string())?;
    drop(settings);
    let _ = app.emit("relay-pairing-changed", ());
    Ok(status)
}

#[tauri::command]
pub async fn relay_client_check_pairing(
    app: tauri::AppHandle,
    client: tauri::State<'_, RelayClient>,
    config: tauri::State<'_, ConfigManager>,
    api: String,
) -> Result<RelayClientStatus, String> {
    let pending_id = {
        let settings = client.state.lock().await;
        settings
            .pending_pairing_id
            .clone()
            .ok_or_else(|| "No pending pairing request".to_string())?
    };
    let rpc = AccountRpcClient::from_vault(&api)
        .await
        .map_err(|e| e.to_string())?;
    let (decision, host_from_reply) = rpc
        .get_pairing(&pending_id)
        .await
        .map_err(|e| e.to_string())?;

    let cfg = config.load().await.map_err(|e| e.to_string())?;
    let mut settings = client.state.lock().await;
    settings.decision = Some(decision.clone());
    if decision != "pending" {
        let host = host_from_reply.or(settings.pending_host_id);
        let host_name = settings.pending_host_name.clone();
        settings.pending_pairing_id = None;
        settings.pending_host_id = None;
        settings.pending_host_name = None;
        if decision == "approved" {
            if let Some(host_id) = host {
                if settings.approved_host_id != Some(host_id) {
                    settings.direct_locators.clear();
                    settings.last_path = None;
                    settings.last_tested_at = None;
                }
                settings.approved_host_id = Some(host_id);
                if host_name.is_some() {
                    settings.approved_host_name = host_name;
                }
            }
        }
    }
    settings
        .save(&client.settings_file)
        .map_err(|e| e.to_string())?;
    let status = client
        .status_from(&settings, &cfg)
        .map_err(|e| e.to_string())?;
    drop(settings);
    let _ = app.emit("relay-pairing-changed", ());
    Ok(status)
}

#[tauri::command]
pub async fn relay_client_set_force_relay(
    client: tauri::State<'_, RelayClient>,
    config: tauri::State<'_, ConfigManager>,
    force_relay: bool,
) -> Result<RelayClientStatus, String> {
    let cfg = config.load().await.map_err(|e| e.to_string())?;
    let mut settings = client.state.lock().await;
    settings.force_relay = force_relay;
    settings
        .save(&client.settings_file)
        .map_err(|e| e.to_string())?;
    client
        .status_from(&settings, &cfg)
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn relay_client_test_connection(
    app: tauri::AppHandle,
    client: tauri::State<'_, RelayClient>,
    config: tauri::State<'_, ConfigManager>,
    api: String,
    observe: Option<bool>,
) -> Result<TestConnectionResult, String> {
    let settings = client.state.lock().await.clone();
    let host_id = settings
        .approved_host_id
        .ok_or_else(|| "Choose a host first".to_string())?;
    let relay_url = settings.effective_relay_url();
    let host_name = settings
        .approved_host_name
        .clone()
        .unwrap_or_else(|| "Koelony Relay".into());
    let mut lease = lease_route(
        &client.data_dir,
        host_id,
        &relay_url,
        &settings,
        if observe.unwrap_or(false) {
            DialMode::Background
        } else {
            DialMode::Selecting
        },
    )
    .await
    .map_err(|e| e.to_string())?;
    let path = lease.route().2;
    let probe = probe_session(&mut lease.route().1, host_id, path).await;
    lease.finish().await;
    let result = probe.map_err(|e| e.to_string())?;

    if observe.unwrap_or(false) {
        return Ok(result);
    }

    let now_ms = chrono::Utc::now().timestamp_millis();
    {
        let mut settings = client.state.lock().await;
        if settings.approved_host_id != Some(host_id) {
            return Err("The selected host changed".into());
        }
        if !result.discovered_locators.is_empty() {
            settings.direct_locators = result.discovered_locators.clone();
        }
        settings.last_path = Some(result.path);
        settings.last_tested_at = Some(now_ms);
        settings
            .save(&client.settings_file)
            .map_err(|e| e.to_string())?;
    }

    let _ = api;

    let tested_preset = SpeechPreset::relay(&host_name, &relay_url, &host_id.to_string());
    crate::commands::config::record_speech_test_passed(&app, &config, &tested_preset).await;

    tracing::info!(
        path = result.path.presence_value(),
        latency_ms = result.latency_ms,
        locators = result.discovered_locators.len(),
        "Relay client connection test succeeded"
    );
    Ok(result)
}

#[tauri::command]
pub async fn relay_client_use_for_speech(
    app: tauri::AppHandle,
    client: tauri::State<'_, RelayClient>,
    config: tauri::State<'_, ConfigManager>,
    enabled: bool,
) -> Result<RelayClientStatus, String> {
    let settings_snapshot = client.state.lock().await.clone();
    let mut cfg = config.load().await.map_err(|e| e.to_string())?;

    if enabled {
        let host_id = settings_snapshot
            .approved_host_id
            .ok_or_else(|| "Pair with an approved Relay Host first".to_string())?;
        let host_name = settings_snapshot
            .approved_host_name
            .as_deref()
            .unwrap_or("Koelony Relay");
        let relay_url = settings_snapshot.effective_relay_url();
        let verified_at = settings_snapshot
            .last_tested_at
            .and_then(|ms| u64::try_from(ms).ok());
        cfg.upsert_relay_speech_preset(host_name, &relay_url, &host_id.to_string(), verified_at);
    } else if cfg.active_speech_preset().is_relay() {
        cfg.restore_speech_preset_after_relay();
    }

    config.save(&cfg).await.map_err(|e| e.to_string())?;
    emit_speech_presets_patch(&app, &cfg);

    let settings = client.state.lock().await;
    client
        .status_from(&settings, &cfg)
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn relay_client_clear(
    app: tauri::AppHandle,
    client: tauri::State<'_, RelayClient>,
    config: tauri::State<'_, ConfigManager>,
) -> Result<RelayClientStatus, String> {
    let mut cfg = config.load().await.map_err(|e| e.to_string())?;
    if cfg.active_speech_preset().is_relay() {
        cfg.restore_speech_preset_after_relay();
        config.save(&cfg).await.map_err(|e| e.to_string())?;
        emit_speech_presets_patch(&app, &cfg);
    }
    let mut settings = client.state.lock().await;
    settings.pending_pairing_id = None;
    settings.pending_host_id = None;
    settings.pending_host_name = None;
    settings.decision = None;
    settings.approved_host_id = None;
    settings.approved_host_name = None;
    settings.direct_locators.clear();
    settings.last_path = None;
    settings.last_tested_at = None;
    settings
        .save(&client.settings_file)
        .map_err(|e| e.to_string())?;
    let status = client
        .status_from(&settings, &cfg)
        .map_err(|e| e.to_string())?;
    drop(settings);
    let _ = app.emit("relay-pairing-changed", ());
    Ok(status)
}

#[cfg(test)]
mod tests {
    use std::{
        collections::HashSet,
        io::{BufRead, BufReader, Read},
        net::{Ipv4Addr, TcpListener},
        sync::Arc,
    };

    use koel_connect::HandlerError;

    use super::*;
    use crate::stt::{
        relay::{RelaySpeechConfig, RelaySttProvider},
        SttConfig, SttProvider,
    };

    #[cfg(any(feature = "cloud-production", feature = "cloud-staging"))]
    #[test]
    fn hosted_account_and_relay_reject_other_environments() {
        let suffix = if cfg!(feature = "cloud-staging") {
            "-staging"
        } else {
            ""
        };
        assert_eq!(
            GOOGLE_API_ORIGIN,
            format!("https://api{suffix}.koelony.com")
        );
        assert_eq!(
            DEFAULT_RELAY_URL,
            format!("https://relay{suffix}.koelony.com")
        );
        assert!(parse_api_origin(GOOGLE_API_ORIGIN).is_ok());
        assert!(parse_api_origin("https://api-dev.koelony.com").is_err());
        assert!(validate_relay_url("https://relay-dev.koelony.com").is_err());
    }

    #[test]
    fn signing_out_restores_the_saved_api_preset_across_host_switches() {
        use crate::storage::{AppConfig, BUILTIN_SPEECH_PRESET_ID};
        let mut cfg = AppConfig::default();
        let api = SpeechPreset::elevenlabs("my-api", "My API", "https://speech.invalid", "model");
        cfg.speech_presets.push(api);
        cfg.active_speech_preset_id = "my-api".into();
        cfg.upsert_relay_speech_preset("A", "https://relay.invalid", "a", None);
        cfg.upsert_relay_speech_preset("B", "https://relay.invalid", "b", None);
        let saved = serde_json::to_vec(&cfg).unwrap();
        assert!(remove_account_speech_presets(&mut cfg));
        assert_eq!(cfg.active_speech_preset_id, "my-api");
        assert!(!cfg.speech_presets.iter().any(SpeechPreset::is_relay));
        assert!(cfg.speech_preset_before_relay.is_none());

        let mut missing: AppConfig = serde_json::from_slice(&saved).unwrap();
        missing.speech_presets.retain(|p| p.id != "my-api");
        assert!(remove_account_speech_presets(&mut missing));
        assert_eq!(missing.active_speech_preset_id, BUILTIN_SPEECH_PRESET_ID);
    }

    #[tokio::test(start_paused = true)]
    async fn busy_relay_does_not_cancel_pending_direct_admission() {
        let direct = async {
            tokio::time::sleep(Duration::from_secs(4)).await;
            Ok("direct")
        };
        let relay = async { Err(map_relay_error(RelayError::Busy, None)) };
        assert_eq!(prefer_direct(direct, relay).await.unwrap(), "direct");
    }

    #[tokio::test(start_paused = true)]
    async fn slow_direct_remains_available_after_the_relay_starts() {
        let direct = async {
            tokio::time::sleep(Duration::from_secs(4)).await;
            Ok("tailnet")
        };
        let relay = async { Err(anyhow!("Relay unavailable")) };
        assert_eq!(prefer_direct(direct, relay).await.unwrap(), "tailnet");
    }

    /// Run alone with cargo test --lib --features relay-dev,relay-dev-logs
    /// admission_samples -- --ignored --nocapture.
    #[tokio::test]
    #[ignore = "wall clock samples"]
    async fn admission_samples() {
        use wiremock::{matchers::path, Mock, MockServer, ResponseTemplate};
        let server = MockServer::start().await;
        let host = SecretKey::generate().public();
        Mock::given(path("/koel.cloud.v1.PairingService/Get"))
            .respond_with(
                ResponseTemplate::new(200)
                    .set_body_json(json!({"request":{"status":"approved","host":host.to_string()}}))
                    .set_delay(Duration::from_millis(400)),
            )
            .expect(28)
            .mount(&server)
            .await;
        let rpc = AccountRpcClient::with_token(server.uri(), "fixture".into()).unwrap();
        for i in 0..14 {
            for selecting in [false, true] {
                let start = std::time::Instant::now();
                wait_for_host_refresh(&rpc, host, selecting).await.unwrap();
                let elapsed = start.elapsed().as_secs_f64() * 1000.;
                if i >= 2 {
                    println!("sample selecting-{selecting} {elapsed}");
                }
            }
        }
    }

    #[tokio::test]
    async fn a_different_host_stops_the_retry_before_the_minimum_interval() {
        use wiremock::{matchers::path, Mock, MockServer, ResponseTemplate};
        let server = MockServer::start().await;
        let host = SecretKey::generate().public();
        let changed = SecretKey::generate().public();
        Mock::given(path("/koel.cloud.v1.PairingService/Get"))
            .respond_with(
                ResponseTemplate::new(200).set_body_json(
                    json!({"request":{"status":"approved","host":changed.to_string()}}),
                ),
            )
            .expect(1)
            .mount(&server)
            .await;
        let rpc = AccountRpcClient::with_token(server.uri(), "fixture".into()).unwrap();
        let result = tokio::time::timeout(
            Duration::from_secs(1),
            wait_for_host_refresh(&rpc, host, true),
        )
        .await
        .unwrap();
        assert_eq!(result.unwrap_err().to_string(), "Select an available host");
    }

    #[tokio::test]
    async fn stale_account_preset_requires_a_new_host_selection() {
        let dir = tempfile::tempdir().unwrap();
        let result = connect_saved_preset(
            dir.path(),
            SecretKey::generate().public(),
            DEFAULT_RELAY_URL,
            &ClientSettings::default(),
        )
        .await;
        assert!(
            matches!(result, Err(error) if error.to_string().contains("select this host again"))
        );
        assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 0);
    }

    #[test]
    fn settings_round_trip_and_path_labels_match_contract() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join(CLIENT_SETTINGS_FILE);
        let host = SecretKey::generate().public();
        let client_ep = SecretKey::generate().public();
        let locator: SocketAddr = "127.0.0.1:42179".parse().unwrap();
        let settings = ClientSettings {
            api_origin: Some("https://api-dev.koelony.com".into()),
            relay_url: Some("https://relay-dev.koelony.com".into()),
            device_name: Some("Test Desktop".into()),
            registered_endpoint: Some(client_ep),
            pending_pairing_id: None,
            pending_host_id: None,
            pending_host_name: None,
            decision: Some("approved".into()),
            approved_host_id: Some(host),
            approved_host_name: Some("Workstation".into()),
            force_relay: true,
            direct_locators: vec![locator],
            last_path: Some(ClientPath::Relay),
            last_tested_at: Some(1_700_000_000_000),
            manual: None,
        };
        settings.save(&file).unwrap();
        let loaded = ClientSettings::load(&file).unwrap();
        assert_eq!(loaded, settings);
        assert_eq!(ClientPath::Relay.label(), "Connected via Koelony relay");
        assert_eq!(ClientPath::Lan.label(), "Same Wi-Fi");
        assert_eq!(ClientPath::Tailscale.label(), "Tailscale");
    }

    #[test]
    fn identity_creation_is_persistent_and_valid() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join(CLIENT_IDENTITY_FILE);
        let first = load_or_create_identity(&path).unwrap();
        let second = load_or_create_identity(&path).unwrap();
        assert_eq!(first.public(), second.public());
    }

    #[tokio::test]
    async fn ten_minute_take_sends_bounded_wavs_and_returns_one_transcript() {
        struct Counter(usize);
        #[async_trait::async_trait]
        impl HostTransport for Counter {
            async fn send_wav(&mut self, payload: &[u8]) -> Result<Vec<u8>> {
                assert_eq!(canonical_pcm(payload).unwrap().len(), MAX_PCM_BYTES);
                self.0 += 1;
                Ok(self.0.to_string().into_bytes())
            }
        }
        let seconds = crate::stt::capabilities::RECORDING_LIMIT_SECONDS as usize;
        let pcm = vec![0; seconds * SAMPLE_RATE as usize * 2];
        let mut transport = Counter(0);
        let probe = UploadProbe::default();
        let text = transcribe_pcm(&mut transport, &pcm, Some(&probe))
            .await
            .unwrap();
        let expected = (1..=20)
            .map(|n| n.to_string())
            .collect::<Vec<_>>()
            .join(" ");
        assert_eq!(text, Some(expected));
        assert_eq!(transport.0, 20);
        assert_eq!(
            probe.snapshot().wav_bytes,
            (pcm.len() + 20 * WAV_HEADER_BYTES) as u64
        );
    }

    #[test]
    fn split_and_join_pcm_chunks_respects_30s_limit_and_cjk_spacing() {
        assert!(split_pcm_chunks(&[]).is_empty());
        assert!(split_pcm_chunks(&[1]).is_empty());
        let two_chunks = vec![0u8; MAX_PCM_BYTES + 32_000];
        let parts = split_pcm_chunks(&two_chunks);
        assert_eq!(parts.len(), 2);
        assert_eq!(parts[0].len(), MAX_PCM_BYTES);
        assert_eq!(parts[1].len(), 32_000);

        assert_eq!(
            join_transcript_chunks(&["你好".into(), "世界".into()]),
            "你好世界"
        );
        assert_eq!(
            join_transcript_chunks(&["Hello".into(), "world".into()]),
            "Hello world"
        );
        assert_eq!(
            join_transcript_chunks(&["  ".into(), "Test".into(), "".into()]),
            "Test"
        );
    }

    #[test]
    fn tailscale_ip_classification() {
        assert!(is_tailscale_ip(IpAddr::V4(Ipv4Addr::new(100, 64, 0, 1))));
        assert!(is_tailscale_ip(IpAddr::V4(Ipv4Addr::new(
            100, 127, 255, 254
        ))));
        assert!(!is_tailscale_ip(IpAddr::V4(Ipv4Addr::new(
            100, 63, 255, 255
        ))));
        assert!(!is_tailscale_ip(IpAddr::V4(Ipv4Addr::new(192, 168, 1, 10))));
    }

    #[test]
    fn cloud_choice_preserves_other_hosts_and_leaves_no_route_across_accounts() {
        use crate::storage::{AppConfig, CLOUD_SERVICE_NAME, CLOUD_SPEECH_HOST};
        let mut cfg = AppConfig::new_install_default();
        let local = cfg.active_speech_preset_id.clone();
        assert!(!cfg.active_speech_preset().is_cloud_host());
        cfg.upsert_relay_speech_preset("Direct", "lan", &"a".repeat(64), Some(1));
        cfg.upsert_relay_speech_preset("Paired", DEFAULT_RELAY_URL, &"b".repeat(64), Some(1));
        let previous = cfg.speech_presets.clone();
        cfg.upsert_relay_speech_preset(
            CLOUD_SERVICE_NAME,
            CLOUD_SPEECH_HOST,
            CLOUD_SPEECH_HOST,
            Some(2),
        );
        cfg.normalize_values();
        assert!(cfg.active_speech_preset().is_cloud_host());
        assert!(cfg.speech_ready());
        assert!(remove_cloud_host(&mut cfg));
        assert_eq!(cfg.active_speech_preset_id, local);
        assert_eq!(cfg.speech_presets, previous);
        assert!(!remove_cloud_host(&mut cfg));
    }

    #[test]
    fn dictionary_is_capability_gated_and_preserves_personal_priority() {
        use crate::{llm::language_library::store::LibraryStore, storage::AppConfig};
        let dir = tempfile::tempdir().unwrap();
        let dictionary = serde_json::from_value(json!({"words":["PersonalWord"],
            "corrections":[{"from":"first","to":"PersonalCorrection"}]}))
        .unwrap();
        let mut req = crate::pipeline::relay_polish_request(
            &AppConfig::new_install_default(),
            &LibraryStore::new(dir.path().to_owned()),
            "My wurld, W-O-R-L-D, at six, sorry, at four",
            dictionary,
        );
        req.dictionary
            .extend((0..300).map(|i| Term::from(format!("{}-{i}", "詞".repeat(80)).as_str())));
        let sizes = [(1, 1), (300, 0)];
        let host = |dictionary, pronunciations| Capabilities {
            dictionary,
            pronunciations,
            ..Capabilities::default()
        };
        let old = paired_request(&req, &sizes, &host(false, false)).unwrap();
        assert_eq!(old["kind"], "chat");
        assert!(!old.to_string().contains("PersonalWord"));
        assert!(old.get("dictionary").is_none());
        for kind in ["polish", "translate"] {
            req.translate_enabled = kind == "translate";
            req.target_lang = "fr".into();
            let request = paired_request(&req, &sizes, &host(true, true)).unwrap();
            assert_eq!(request["kind"], kind);
            assert_eq!(request["text"], "My world at four");
            let dict = &request["dictionary"];
            assert_eq!(dict["words"][0], "PersonalWord");
            assert_eq!(dict["corrections"][0]["to"], "PersonalCorrection");
            assert!(dict.to_string().len() <= 8192);
            assert!(dict["words"].as_array().unwrap().len() < 40);
        }
        req.translate_enabled = false;
        req.dictionary.truncate(1);
        req.dictionary[0].pronunciation = Some("purse-nal".into());
        let request = paired_request(&req, &sizes, &host(true, true)).unwrap();
        assert_eq!(
            request["dictionary"]["pronunciations"],
            json!([{"word":"PersonalWord","pronunciation":"purse-nal"}])
        );
        // An older host rejects a dictionary field it does not know.
        let request = paired_request(&req, &sizes, &host(true, false)).unwrap();
        assert_eq!(request["dictionary"]["words"], json!(["PersonalWord"]));
        assert!(request["dictionary"].get("pronunciations").is_none());
        req.selected_text = Some("selected".into());
        let edit = paired_request(&req, &sizes, &host(true, true)).unwrap();
        assert_eq!(edit["kind"], "chat");
        assert!(edit.to_string().contains("PersonalCorrection"));
        assert!(edit.to_string().contains("selected"));
    }

    #[test]
    fn relay_url_validation_accepts_https_and_rejects_bad_urls() {
        assert!(validate_relay_url(DEFAULT_RELAY_URL).is_ok());
        assert!(
            validate_relay_url(&format!("{}/", DEFAULT_RELAY_URL.trim_end_matches('/'))).is_ok()
        );
        assert!(validate_relay_url("http://relay-dev.koelony.com").is_err());
        assert!(validate_relay_url("https://user:pass@relay-dev.koelony.com").is_err());
        assert!(validate_relay_url("https://relay-dev.koelony.com?x=1").is_err());
        assert!(validate_relay_url("https://relay-dev.koelony.com/sub").is_err());
    }

    fn serve_one_whisper_http_request(stub: &TcpListener, reply_text: &str) -> usize {
        let (mut stream, _) = stub.accept().unwrap();
        stream
            .set_read_timeout(Some(Duration::from_secs(10)))
            .unwrap();
        let mut reader = BufReader::new(&mut stream);
        let mut first_line = String::new();
        reader.read_line(&mut first_line).unwrap();
        assert!(first_line.starts_with("POST /v1/audio/transcriptions "));
        let mut content_length = 0usize;
        loop {
            let mut line = String::new();
            assert!(reader.read_line(&mut line).unwrap() > 0);
            if line == "\r\n" {
                break;
            }
            if let Some(value) = line.to_ascii_lowercase().strip_prefix("content-length:") {
                content_length = value.trim().parse().unwrap();
            }
        }
        let mut body = vec![0u8; content_length];
        reader.read_exact(&mut body).unwrap();
        let wav_start = body.windows(4).position(|w| w == b"RIFF").unwrap();
        let pcm_size =
            u32::from_le_bytes(body[wav_start + 40..wav_start + 44].try_into().unwrap()) as usize;
        let wav = &body[wav_start..wav_start + 44 + pcm_size];
        assert_eq!(canonical_pcm(wav).unwrap().len(), pcm_size);
        let answer = serde_json::json!({ "text": reply_text }).to_string();
        write!(
            stream,
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{answer}",
            answer.len()
        )
        .unwrap();
        pcm_size
    }

    #[tokio::test]
    async fn loopback_client_host_locators_speech_chunking_and_translate() {
        let dir = tempfile::tempdir().unwrap();
        let client_key = load_or_create_identity(&dir.path().join(CLIENT_IDENTITY_FILE)).unwrap();
        let client_id = client_key.public();

        let stub = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
        let stub_addr = stub.local_addr().unwrap();
        let stub_url = format!("http://{stub_addr}/v1/audio/transcriptions");

        let host_key = SecretKey::generate();
        let host_id = host_key.public();
        let probe_socket = std::net::UdpSocket::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
        let host_addr = probe_socket.local_addr().unwrap();
        drop(probe_socket);
        let host_node = Node::bind(host_key, Transport::Lan { bind: host_addr })
            .await
            .unwrap();
        let http = reqwest::Client::builder().no_proxy().build().unwrap();
        let stub_url = Arc::new(stub_url);

        let sent_words = Arc::new(std::sync::Mutex::new(Vec::new()));
        let host_words = sent_words.clone();
        let host = host_node.serve(HashSet::from([client_id]), move |_peer, payload| {
            let http = http.clone();
            let stub_url = Arc::clone(&stub_url);
            let words = host_words.clone();
            async move {
                if payload == LOCATORS_REQUEST {
                    return serde_json::to_vec(&json!({
                        "version": 1,
                        "transport": "lan",
                        "locator": host_addr,
                        "extraLocators": [],
                        "hostEndpointId": host_id.to_string(),
                    }))
                    .map_err(|_| HandlerError);
                }
                if payload.starts_with(b"RIFF") {
                    let (pcm, terms) =
                        crate::relay_wav::speech_request(&payload).ok_or(HandlerError)?;
                    words.lock().unwrap().push(terms);
                    let cfg = crate::stt::whisper_compat::WhisperCompatConfig {
                        provider_name: "Loopback Stub".into(),
                        endpoint: (*stub_url).clone(),
                        model: "test-model".into(),
                        verbose_json: false,
                        builtin_llama_server: false,
                    };
                    let mut provider = WhisperCompatProvider::with_client(cfg, http);
                    provider
                        .connect(&SttConfig::default())
                        .await
                        .map_err(|_| HandlerError)?;
                    provider.send_audio(pcm).await.map_err(|_| HandlerError)?;
                    let text = provider.disconnect().await.map_err(|_| HandlerError)?;
                    return Ok(text.unwrap_or_default().into_bytes());
                }
                let msg: Value = serde_json::from_slice(&payload).map_err(|_| HandlerError)?;
                if msg["kind"] == "capabilities" {
                    return Ok(br#"{"speech":"Speech","speech_dictionary":true}"#.to_vec());
                }
                if msg["kind"] == "translate" {
                    let text = msg["text"].as_str().ok_or(HandlerError)?;
                    let target = msg["target"].as_str().ok_or(HandlerError)?;
                    return Ok(format!("[{target}] {text}").into_bytes());
                }
                Err(HandlerError)
            }
        });

        crate::credentials::isolate_preview_credentials();
        let api_origin = "http://127.0.0.1:1";
        use crate::credentials::CredentialVault;
        SystemCredentialVault
            .set_secret("account-dev", api_origin, "loopback-fixture")
            .unwrap();
        let settings = ClientSettings {
            api_origin: Some(api_origin.into()),
            relay_url: Some(DEFAULT_RELAY_URL.into()),
            approved_host_id: Some(host_id),
            approved_host_name: Some("Loopback Host".into()),
            force_relay: false,
            direct_locators: vec![host_addr],
            ..ClientSettings::default()
        };
        settings
            .save(&dir.path().join(CLIENT_SETTINGS_FILE))
            .unwrap();

        // 1. Test connection (Request::Locators) + Request::Translate over loopback QUIC.
        let (node, mut session, path) = connect_session(
            dir.path(),
            client_key.clone(),
            host_id,
            None,
            &[host_addr],
            false,
        )
        .await
        .unwrap();
        assert_eq!(path, ClientPath::Lan);
        let probe = probe_session(&mut session, host_id, path).await.unwrap();
        assert!(probe.connected);
        assert_eq!(probe.path, ClientPath::Lan);
        assert_eq!(probe.path_label, "Same Wi-Fi");
        assert_eq!(probe.host_endpoint_id, host_id.to_string());
        assert_eq!(probe.discovered_locators, vec![host_addr]);

        let translated = translate_on_session(&mut session, "hello world", "zh-Hant-HK")
            .await
            .unwrap();
        assert_eq!(translated, "[zh-Hant-HK] hello world");
        drop(session);
        node.close().await;

        // 2. Real WAV audio transcription via RelaySttProvider (including >30s chunking).
        let stub_worker = std::thread::spawn(move || {
            let first_bytes = serve_one_whisper_http_request(&stub, "First chunk");
            let second_bytes = serve_one_whisper_http_request(&stub, "second chunk.");
            (first_bytes, second_bytes)
        });

        let mut pcm = crate::relay_wav::speech_fixture(30);
        pcm.extend(crate::relay_wav::speech_fixture(4));
        assert_eq!(pcm.len(), MAX_PCM_BYTES + SAMPLE_RATE as usize * 2 * 4);

        let upload_probe = UploadProbe::default();
        let mut stt = RelaySttProvider::with_data_dir(
            RelaySpeechConfig {
                provider_name: "Loopback Host".into(),
                target: crate::stt::relay::RelaySpeechTarget::Paired {
                    relay_url: DEFAULT_RELAY_URL.into(),
                    host_endpoint_id: host_id.to_string(),
                },
            },
            dir.path().to_path_buf(),
        );
        stt.set_upload_probe(upload_probe.clone());
        let claude = Term {
            word: "Claude".into(),
            pronunciation: Some("claw-ed".into()),
        };
        stt.connect(&SttConfig {
            vocabulary: vec![claude.clone()],
            ..SttConfig::default()
        })
        .await
        .unwrap();
        stt.send_audio(&pcm).await.unwrap();
        let transcript = stt.disconnect().await.unwrap();
        assert_eq!(transcript.as_deref(), Some("First chunk second chunk."));
        // Every piece of a long recording carries the words.
        assert_eq!(
            *sent_words.lock().unwrap(),
            [vec![claude.clone()], vec![claude]]
        );

        let (first_bytes, second_bytes) = stub_worker.join().unwrap();
        assert_eq!(first_bytes, MAX_PCM_BYTES);
        assert_eq!(second_bytes, SAMPLE_RATE as usize * 2 * 4);
        let marks = upload_probe.snapshot();
        assert!(marks.started_at.is_some());
        assert!(marks.finished_at.is_some());
        assert!(marks.wav_bytes > MAX_PCM_BYTES as u64);

        // 3. Unauthorized client is rejected with a clear error message.
        let unapproved = SecretKey::generate();
        let err = match connect_session(dir.path(), unapproved, host_id, None, &[host_addr], false)
            .await
        {
            Ok(_) => panic!("unapproved client should be rejected"),
            Err(err) => err,
        };
        assert!(
            err.to_string().contains("not approved"),
            "unexpected error: {err}"
        );

        close_cloud_route(&mut *CLOUD_ROUTE.lock().await).await;
        SystemCredentialVault
            .remove_secret("account-dev", api_origin)
            .unwrap();
        host.shutdown().await.unwrap();
    }

    /// Live E2E test harness for automated verification over a real Koel Relay server.
    ///
    /// Required environment variables:
    /// - `MUNIA_E2E_CLIENT_KEY`: path to 32-byte Ed25519 client identity file
    /// - `MUNIA_E2E_HOST_ID`: 64-hex remote Host Endpoint ID
    /// - `MUNIA_E2E_WAV_PATH`: path to canonical 16 kHz mono PCM16 WAV file
    /// Optional:
    /// - `MUNIA_E2E_RELAY_URL`: HTTPS relay URL (default `https://relay-dev.koelony.com`)
    /// - `MUNIA_E2E_CA_DER`: path to custom CA DER certificate (debug builds)
    #[tokio::test]
    #[ignore = "requires live Koel Relay and approved remote Host"]
    async fn live_relay_wav_transcription() -> Result<()> {
        let key_path = PathBuf::from(
            std::env::var("MUNIA_E2E_CLIENT_KEY").context("Set MUNIA_E2E_CLIENT_KEY")?,
        );
        let host_id = parse_endpoint_id(
            &std::env::var("MUNIA_E2E_HOST_ID").context("Set MUNIA_E2E_HOST_ID")?,
        )?;
        let relay_url = std::env::var("MUNIA_E2E_RELAY_URL")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| DEFAULT_RELAY_URL.to_string());
        let wav_path =
            PathBuf::from(std::env::var("MUNIA_E2E_WAV_PATH").context("Set MUNIA_E2E_WAV_PATH")?);

        let key = read_identity(&key_path)?;
        let wav_bytes = fs::read(&wav_path)
            .with_context(|| format!("Could not read WAV file {}", wav_path.display()))?;
        let pcm = canonical_pcm(&wav_bytes).ok_or_else(|| {
            anyhow!("Expected a canonical 16 kHz 16-bit mono PCM WAV (<= 30s per file)")
        })?;

        let temp_dir = tempfile::tempdir()?;
        if let Ok(ca_path) = std::env::var("MUNIA_E2E_CA_DER") {
            if !ca_path.trim().is_empty() {
                fs::copy(ca_path, temp_dir.path().join("relay-ca.der"))?;
            }
        }

        let (node, mut session, path) =
            connect_session(temp_dir.path(), key, host_id, Some(&relay_url), &[], true).await?;
        ensure!(path == ClientPath::Relay, "Expected relay transport path");

        let locators = probe_session(&mut session, host_id, path).await?;
        let started = Instant::now();
        let transcript = transcribe_pcm_on_session(&mut session, pcm, None)
            .await?
            .unwrap_or_default();
        let transcribe_ms = started.elapsed().as_millis();

        drop(session);
        node.close().await;

        println!(
            "E2E_RESULT path={} path_label={:?} locators_ms={} transcribe_ms={} wav_bytes={} transcript={:?}",
            locators.path.presence_value(),
            locators.path_label,
            locators.latency_ms,
            transcribe_ms,
            wav_bytes.len(),
            transcript,
        );
        ensure!(
            !transcript.trim().is_empty(),
            "Expected non-empty transcript from remote Relay Host"
        );
        Ok(())
    }
}
