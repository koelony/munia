//! Local integration fixture. All accounts, speech and translation backends are loopback fixtures.
use super::*;
use crate::storage::{AiPreset, SpeechPreset};
use base64::{engine::general_purpose::STANDARD, Engine};
use koel_connect::{EndpointAddr, Path as NetworkPath};
use serde_json::{json, Value};
use std::{
    net::{Ipv4Addr, TcpListener},
    time::Instant,
};

async fn rpc(method: &str, fields: Value, token: &str) -> Result<Value> {
    let mut req = reqwest::Client::new()
        .post(format!("http://127.0.0.1:8787/koel.cloud.v1.{method}"))
        .json(&fields);
    if !token.is_empty() {
        req = req.bearer_auth(token);
    }
    let res = req.send().await?;
    ensure!(res.status().is_success(), "{method}: {}", res.status());
    Ok(res.json().await?)
}

async fn enroll(key: &SecretKey, role: &str) -> Result<String> {
    let login=rpc("AuthService/SignInWithPassword",json!({"username":std::env::var("MUNIA_TEST_USER")?,"password":std::env::var("MUNIA_TEST_PASSWORD")?}),"").await?;
    let token = login["token"].as_str().context("Expected session")?;
    let id = key.public().to_string();
    let reply = rpc("DeviceService/Challenge", json!({"endpoint":id}), token).await?;
    let challenge = reply["challenge"].as_str().context("Expected challenge")?;
    rpc("DeviceService/Register",json!({"endpoint":id,"challenge":challenge,"signature":STANDARD.encode(key.sign(challenge.as_bytes()).to_bytes()),"role":role,"name":role,"platform":"test"}),token).await?;
    Ok(token.to_owned())
}

#[tokio::test]
#[ignore = "requires disposable local Worker and TLS relay"]
async fn local_cloud_speech_and_translation() -> Result<()> {
    use std::io::{BufRead, BufReader, Read};
    let dir = tempfile::tempdir()?;
    let key = load_or_create_identity(&dir.path().join("relay-host.key"))?;
    let client_key = SecretKey::generate();
    let start = Instant::now();
    let host_token = enroll(&key, "host").await?;
    let client_token = enroll(&client_key, "client").await?;
    let client_id = client_key.public();
    let host_id = key.public();
    let req = rpc(
        "PairingService/Request",
        json!({"host":host_id.to_string()}),
        &client_token,
    )
    .await?;
    let pending = rpc("PairingService/ListPending", json!({}), &host_token).await?;
    ensure!(
        pending["requests"][0]["client"] == client_id.to_string(),
        "Expected phone"
    );
    let stub = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))?;
    let config = stub_config(stub.local_addr()?)?;
    let ca = fs::read(std::env::var("MUNIA_TEST_CA_DER")?)?;
    fs::write(dir.path().join("relay-ca.der"), &ca)?;
    let url: koel_connect::RelayUrl = "https://127.0.0.1:8443/".parse()?;
    let mut client = account::Client::new("http://127.0.0.1:8787")?;
    client.token = Some(host_token.clone());
    {
        let relay = RelayHost::new(dir.path().into(), None);
        let mut rt = relay.runtime.lock().await;
        rt.settings.account = Some(test_registration(host_id));
        rt.settings.enabled = Some(true);
        rt.settings.bind = Some("10.0.2.2:40123".parse()?);
        rt.settings.speech_preset_id = Some(config.active_speech_preset_id.clone());
        drop(rt);
        account::approve(
            &relay,
            &client,
            host_id,
            client_id,
            req["id"].as_str().context("Missing pairing ID")?,
        )
        .await?;
        account::reconcile(&relay, &config, &client).await?;
        ensure!(relay.runtime.lock().await.cloud.is_some());
        relay.runtime.lock().await.stop().await?;
    }
    ensure!(
        rpc("PairingService/Get", json!({"id":req["id"]}), &client_token).await?["request"]
            ["status"]
            == "approved",
        "Expected approval"
    );
    eprintln!("registration and pairing {:?}", start.elapsed());
    let relay = RelayHost::new(dir.path().into(), None);
    account::reconcile(&relay, &config, &client).await?;
    let node = Node::bind_dev_relay(client_key.clone(), url.clone(), ca.clone()).await?;
    let mut session = node
        .connect(EndpointAddr::new(host_id).with_relay_url(url.clone()))
        .await?;
    let responder = tokio::task::spawn_blocking(move || {
        super::tests::serve_speech_stub(&stub, Duration::ZERO);
        stub.set_nonblocking(false).unwrap();
        let (mut socket, _) = stub.accept().unwrap();
        let mut reader = BufReader::new(&mut socket);
        let mut headers = String::new();
        while !headers.ends_with("\r\n\r\n") {
            assert!(reader.read_line(&mut headers).unwrap() > 0);
        }
        assert!(headers.starts_with("POST /v1/chat/completions "));
        let length: usize = headers
            .to_lowercase()
            .lines()
            .find_map(|l| {
                l.strip_prefix("content-length: ")
                    .and_then(|s| s.parse().ok())
            })
            .unwrap();
        let mut bytes = vec![0; length];
        reader.read_exact(&mut bytes).unwrap();
        let reply = r#"{"choices":[{"message":{"content":"Bonjour"}}]}"#;
        write!(socket,"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",reply.len(),reply).unwrap();
    });
    let start = Instant::now();
    let result = session.request(&super::tests::synthetic_chunk(8)).await?;
    ensure!(result == b"Local speech chunk of 8 seconds.");
    eprintln!(
        "dictation {:?} {:?}",
        start.elapsed(),
        session.selected_path()
    );
    let start = Instant::now();
    let result = session
        .request(br#"{"v":1,"kind":"translate","text":"Good morning","target":"fr"}"#)
        .await?;
    ensure!(result == b"Bonjour");
    eprintln!(
        "translation {:?} {:?}",
        start.elapsed(),
        session.selected_path()
    );
    assert_eq!(session.selected_path(), Some(NetworkPath::Relay));
    responder.await?;
    rpc(
        "DeviceService/Revoke",
        json!({"endpoint":client_id.to_string()}),
        &host_token,
    )
    .await?;
    let start = Instant::now();
    account::reconcile(&relay, &config, &client).await?;
    ensure!(relay.runtime.lock().await.cloud.is_none());
    eprintln!("close after revocation observed {:?}", start.elapsed());
    ensure!(session
        .request(br#"{"v":1,"kind":"locators"}"#)
        .await
        .is_err());
    drop(session);
    drop(node);
    ensure!(Node::bind_dev_relay(client_key, url.clone(), ca.clone())
        .await
        .is_err());
    ensure!(Node::bind_dev_relay(SecretKey::generate(), url, ca)
        .await
        .is_err());
    Ok(())
}
fn stub_config(stub_addr: SocketAddr) -> Result<AppConfig> {
    ensure!(stub_addr.ip().is_loopback(), "Loopback stub required");
    let stub_url = format!("http://{stub_addr}/v1");
    let preset = SpeechPreset::server("relay-local-test", "Local stub", &stub_url, "test-only");
    let ai = AiPreset::server("relay-ai-test", "AI stub", &stub_url, "test-chat");
    Ok(AppConfig {
        polish_enabled: true,
        active_ai_preset_id: ai.id.clone(),
        ai_presets: vec![ai],
        active_speech_preset_id: preset.id.clone(),
        speech_presets: vec![preset.clone()],
        ..AppConfig::default()
    })
}

fn test_registration(host: EndpointId) -> account::Registration {
    account::Registration {
        host,
        name: "host".into(),
        origin: "http://127.0.0.1:8787".into(),
        username: std::env::var("MUNIA_TEST_USER").expect("fixture user"),
        relay_url: "https://127.0.0.1:8443".into(),
        grants: HashMap::new(),
        awaiting_validation: HashSet::new(),
        last_path: account::PresencePath::Unknown,
        checked_at: None,
        suspended: false,
    }
}

/// Restart with the same private fixture directory to exercise disk and Keychain restoration.
/// Create a file named stop to terminate the current host. The operator approves a specific request ID.
#[tokio::test]
#[ignore = "interactive Android walkthrough against disposable local services"]
async fn interactive_cloud_host() -> Result<()> {
    use crate::credentials::{CredentialSecretReader, CredentialVault};
    let dir = PathBuf::from(std::env::var("MUNIA_TEST_HOST_DIR")?);
    let vault_id = dir
        .file_name()
        .and_then(|s| s.to_str())
        .context("Missing fixture directory")?;
    let relay = RelayHost::new(dir.clone(), None);
    let key = load_or_create_identity(&dir.join("relay-host.key"))?;
    let config = stub_config(std::env::var("MUNIA_TEST_STUB_ADDR")?.parse()?)?;
    const NS: &str = "account-dev-restart-fixture";
    if std::env::var_os("MUNIA_TEST_REMOVE_SESSION").is_some() {
        SystemCredentialVault.remove_secret(NS, vault_id)?;
        return Ok(());
    }
    let mut client = account::Client::new("http://127.0.0.1:8787")?;
    let mut rt = relay.runtime.lock().await;
    if rt.settings.account.is_none() {
        fs::copy(
            std::env::var("MUNIA_TEST_CA_DER")?,
            dir.join("relay-ca.der"),
        )?;
        let token = enroll(&key, "host").await?;
        SystemCredentialVault.set_secret(NS, vault_id, &token)?;
        rt.settings.enabled = Some(true);
        rt.settings.bind = Some("10.0.2.2:40123".parse()?);
        rt.settings.speech_preset_id = Some(config.active_speech_preset_id.clone());
        rt.settings.account = Some(test_registration(key.public()));
        rt.settings.save(&relay.settings_file)?;
    }
    drop(rt);
    client.token = SystemCredentialVault.get_secret(NS, vault_id)?;
    let token = client
        .token
        .as_deref()
        .context("Expected stored fixture session")?;
    let deadline = Instant::now() + Duration::from_secs(1800);
    let mut previous = None;
    while Instant::now() < deadline {
        if dir.join("stop").exists() {
            relay.runtime.lock().await.stop().await?;
            fs::remove_file(dir.join("stop"))?;
            return Ok(());
        }
        account::reconcile(&relay, &config, &client).await?;
        let granted = relay.runtime.lock().await.cloud.is_some();
        if previous != Some(granted) {
            eprintln!("saved host serving relay = {granted}");
            previous = Some(granted);
        }
        let pending = rpc("PairingService/ListPending", json!({}), token)
            .await
            .ok();
        if let Some(request) = pending
            .as_ref()
            .and_then(|p| p["requests"].as_array())
            .and_then(|r| r.first())
        {
            let decision = dir.join("approve");
            if fs::read_to_string(&decision).ok().as_deref().map(str::trim)
                == request["id"].as_str()
            {
                account::approve(
                    &relay,
                    &client,
                    key.public(),
                    parse_endpoint_id(request["client"].as_str().context("Missing client")?)?,
                    request["id"].as_str().context("Missing request")?,
                )
                .await?;
                fs::remove_file(decision)?;
            } else {
                eprintln!("pending request {}", request["id"]);
            }
        }
        tokio::time::sleep(Duration::from_secs(1)).await;
    }
    anyhow::bail!("Walkthrough expired")
}

#[tokio::test]
async fn account_revocation_during_polish_discards_the_reply() -> Result<()> {
    use std::sync::atomic::{AtomicBool, Ordering};
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    crate::credentials::isolate_preview_credentials();
    let dir = tempfile::tempdir()?;
    let authority = tokio::net::TcpListener::bind("127.0.0.1:0").await?;
    let provider = tokio::net::TcpListener::bind("127.0.0.1:0").await?;
    let mut access = account::Client::new(&format!("http://{}", authority.local_addr()?))?;
    access.token = Some("local-fixture-token".into());
    let allowed = Arc::new(AtomicBool::new(true));
    let authority_task = tokio::spawn({
        let allowed = Arc::clone(&allowed);
        async move {
            while let Ok((mut io, _)) = authority.accept().await {
                let mut request = [0; 8192];
                let _ = io.read(&mut request).await;
                let status = if allowed.load(Ordering::SeqCst) {
                    "200 OK"
                } else {
                    "403 Forbidden"
                };
                let reply = format!(
                    "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: 2\r\n\r\n{{}}"
                );
                let _ = io.write_all(reply.as_bytes()).await;
            }
        }
    });
    let mut config = stub_config(provider.local_addr()?)?;
    config.ai_presets[0].verified_at = Some(1);
    let (entered, started) = tokio::sync::oneshot::channel();
    let (complete, release) = tokio::sync::oneshot::channel();
    let provider_task = tokio::spawn(async move {
        let (mut io, _) = provider.accept().await?;
        let mut request = [0; 8192];
        io.read(&mut request).await?;
        let _ = entered.send(());
        let _ = release.await;
        let body = r#"{"choices":[{"message":{"content":"Fixture text"}}]}"#;
        let response = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: {}\r\n\r\n{body}", body.len()
        );
        io.write_all(response.as_bytes()).await
    });

    let transport = Transport::Lan {
        bind: "127.0.0.1:0".parse()?,
    };
    let host_node = Node::bind(SecretKey::generate(), transport).await?;
    let client_key = SecretKey::generate();
    let approved = client_key.public();
    let client = Node::bind(
        client_key,
        Transport::Lan {
            bind: "127.0.0.1:0".parse()?,
        },
    )
    .await?;
    let host = bind_host(
        dir.path(),
        &Settings {
            bind: Some("192.168.4.10:49152".parse()?),
            ..Settings::default()
        },
        false,
        tokio::sync::watch::channel(None).1,
        &config,
        Arc::new(RwLock::new(HashSet::from([approved]))),
        Arc::new(relay_models::ModelBudget::new()),
        Arc::new(pairing::Pairing::new(None)),
        tokio::sync::watch::channel(None).0,
        Some(host_node),
        Some(access),
    )
    .await?;
    let mut session = client.connect(host.addr().clone()).await?;
    let request = tokio::spawn(async move {
        session
            .request(br#"{"v":1,"kind":"polish","text":"Fixture text"}"#)
            .await
    });
    tokio::time::timeout(Duration::from_secs(5), started).await??;
    allowed.store(false, Ordering::SeqCst);
    let _ = complete.send(());
    assert!(matches!(
        tokio::time::timeout(Duration::from_secs(5), request).await??,
        Err(koel_connect::Error::HandlerFailed),
    ));
    host.shutdown().await?;
    client.close().await;
    authority_task.abort();
    let _ = provider_task.await;
    Ok(())
}
