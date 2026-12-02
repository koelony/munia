use super::*;
use crate::credentials::{CredentialSecretReader, CredentialVault};
use base64::{engine::general_purpose::STANDARD, Engine};
use serde_json::{json, Value};

pub(super) struct CloudHost {
    pub(super) host: Host,
    pub(super) clients: HashSet<EndpointId>,
    pub(super) origin: String,
}

struct Client {
    origin: String,
    http: reqwest::Client,
}

impl Client {
    fn new(api: &str) -> Result<Self> {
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
            http: reqwest::Client::builder()
                .timeout(Duration::from_secs(8))
                .redirect(reqwest::redirect::Policy::none())
                .build()?,
        })
    }
    async fn rpc(&self, method: &str, body: Value, authenticated: bool) -> Result<Value> {
        let url = format!("{}/koel.cloud.v1.{}", self.origin, method);
        let mut request = self.http.post(url).json(&body);
        if authenticated {
            let token = SystemCredentialVault
                .get_secret("account-dev", &self.origin)?
                .context("Sign in to Koelony")?;
            request = request.bearer_auth(token);
        }
        let response = request
            .send()
            .await
            .context("Account service unavailable")?;
        ensure!(
            response.status().is_success(),
            "Account service returned {}",
            response.status()
        );
        Ok(response.json().await?)
    }
}

#[tauri::command]
pub async fn cloud_account(
    app: tauri::AppHandle,
    config: tauri::State<'_, ConfigManager>,
    relay: tauri::State<'_, RelayHost>,
    api: String,
    action: String,
    fields: Value,
) -> Result<Value, String> {
    run(&app, &config, &relay, &api, &action, fields)
        .await
        .map_err(|e| e.to_string())
}
async fn run(
    app: &tauri::AppHandle,
    manager: &ConfigManager,
    relay: &RelayHost,
    api: &str,
    action: &str,
    fields: Value,
) -> Result<Value> {
    let client = Client::new(api)?;
    match action {
        "signin" => {
            let response = client
                .rpc("AuthService/SignInWithPassword", fields, false)
                .await?;
            SystemCredentialVault.set_secret(
                "account-dev",
                &client.origin,
                response["token"].as_str().context("Missing session")?,
            )?;
        }
        "signout" => {
            let mut rt = relay.runtime.lock().await;
            if let Some(host) = rt.cloud.take() {
                host.host.shutdown().await?;
            }
            drop(rt);
            let result = client.rpc("AuthService/SignOut", json!({}), true).await;
            SystemCredentialVault.remove_secret("account-dev", &client.origin)?;
            result?;
        }
        "register" => {
            let path = relay
                .runtime
                .lock()
                .await
                .settings
                .identity
                .clone()
                .unwrap_or_else(|| relay.data_dir.join("relay-host.key"));
            let key = load_or_create_identity(&path)?;
            let endpoint = key.public().to_string();
            let response = client
                .rpc(
                    "DeviceService/Challenge",
                    json!({"endpoint":endpoint}),
                    true,
                )
                .await?;
            let challenge = response["challenge"]
                .as_str()
                .context("Missing challenge")?;
            client.rpc("DeviceService/Register",json!({"endpoint":endpoint,"challenge":challenge,"signature":STANDARD.encode(key.sign(challenge.as_bytes()).to_bytes()),"name":fields["name"],"platform":"macOS","role":"host"}),true).await?;
            client
                .rpc("DeviceService/Heartbeat", json!({"path":"unknown"}), true)
                .await?;
            return Ok(json!({"endpoint":endpoint}));
        }
        "approve" => {
            let pending = client
                .rpc("PairingService/ListPending", json!({}), true)
                .await?;
            let row = pending["requests"]
                .as_array()
                .and_then(|rows| rows.iter().find(|r| r["id"] == fields["id"]))
                .context("Request expired")?;
            let endpoint = parse_endpoint_id(row["client"].as_str().context("Missing client")?)?;
            let url = fields["relay"]
                .as_str()
                .context("Missing relay URL")?
                .parse()?;
            let config = manager.load().await?;
            let mut rt = relay.runtime.lock().await;
            ensure!(rt.host.is_some(), "Enable the local Relay host first");
            let path = rt
                .settings
                .identity
                .clone()
                .unwrap_or_else(|| relay.data_dir.join("relay-host.key"));
            let key = load_or_create_identity(&path)?;
            let ca = std::fs::read(relay.data_dir.join("relay-ca.der"))
                .context("Install the local relay CA in the development app data folder")?;
            let mut clients = HashSet::new();
            if let Some(previous) = rt.cloud.take() {
                if previous.origin == client.origin {
                    clients = previous.clients;
                }
                previous.host.shutdown().await?;
            }
            let devices = client.rpc("DeviceService/List", json!({}), true).await?;
            let rows = devices["devices"]
                .as_array()
                .context("Device directory unavailable")?;
            clients.retain(|id| {
                rows.iter()
                    .any(|d| d["endpoint"] == id.to_string() && d["revoked"] != true)
            });
            clients.insert(endpoint);
            let node = Node::bind_dev_relay(key, url, ca).await?;
            let host = bind_host(
                &relay.data_dir,
                &rt.settings,
                rt.tailnet().is_some(),
                rt.tailscale.subscribe(),
                &config,
                Arc::new(RwLock::new(clients.clone())),
                rt.pairing.clone(),
                Some(node),
            )
            .await?;
            if let Err(err) = client
                .rpc("PairingService/Approve", json!({"id":fields["id"]}), true)
                .await
            {
                host.shutdown().await?;
                return Err(err);
            }
            rt.cloud = Some(CloudHost {
                host,
                clients,
                origin: client.origin.clone(),
            });
            let app = app.clone();
            let api = client.origin.clone();
            let generation = fields["id"]
                .as_str()
                .context("Invalid request")?
                .to_string();
            rt.cloud_generation = Some(generation.clone());
            tauri::async_runtime::spawn(async move {
                let relay = app.state::<RelayHost>();
                loop {
                    tokio::time::sleep(Duration::from_secs(5)).await;
                    let mut rt = relay.runtime.lock().await;
                    if rt.cloud_generation.as_ref() != Some(&generation) {
                        break;
                    }
                    if rt.cloud.is_none() {
                        break;
                    }
                    let directory = async {
                        let c = Client::new(&api)?;
                        c.rpc("DeviceService/Heartbeat", json!({"path":"relay"}), true)
                            .await?;
                        c.rpc("DeviceService/List", json!({}), true).await
                    }
                    .await;
                    if !renew(&mut rt, directory).await {
                        break;
                    }
                }
            });
        }
        "session" | "list" | "pending" | "deny" | "revoke" => {
            let method = match action {
                "session" => "AuthService/GetSession",
                "list" => "DeviceService/List",
                "pending" => "PairingService/ListPending",
                "deny" => "PairingService/Deny",
                _ => "DeviceService/Revoke",
            };
            return client.rpc(method, fields, true).await;
        }
        _ => anyhow::bail!("Unknown account action"),
    }
    Ok(json!({}))
}

/// The local relay node is leased against the active account directory.
/// Shutting down its router also terminates existing QUIC sessions.
pub(super) async fn renew(rt: &mut Runtime, directory: Result<Value>) -> bool {
    let Some(cloud) = rt.cloud.as_ref() else {
        return false;
    };
    let valid = directory.ok().is_some_and(|v| {
        v["devices"].as_array().is_some_and(|rows| {
            cloud.clients.iter().all(|id| {
                rows.iter()
                    .any(|d| d["endpoint"] == id.to_string() && d["revoked"] != true)
            })
        })
    });
    if !valid {
        if let Some(cloud) = rt.cloud.take() {
            let _ = cloud.host.shutdown().await;
        }
    }
    valid
}
