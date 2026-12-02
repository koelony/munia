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
    rpc(
        "PairingService/Approve",
        json!({"id":req["id"]}),
        &host_token,
    )
    .await?;
    ensure!(
        rpc("PairingService/Get", json!({"id":req["id"]}), &client_token).await?["request"]
            ["status"]
            == "approved",
        "Expected approval"
    );
    eprintln!("registration and pairing {:?}", start.elapsed());
    let ca = fs::read(std::env::var("MUNIA_TEST_CA_DER")?)?;
    let url: koel_connect::RelayUrl = "https://127.0.0.1:8443/".parse()?;
    let stub = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))?;
    let host = stub_host(
        dir.path(),
        key,
        url.clone(),
        ca.clone(),
        client_id,
        stub.local_addr()?,
    )
    .await?;
    let relay = RelayHost::new(dir.path().into(), None);
    let mut rt = relay.runtime.lock().await;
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
    rt.cloud = Some(account::CloudHost {
        host,
        clients: HashSet::from([client_id]),
        origin: "http://127.0.0.1:8787".into(),
    });
    let directory = rpc("DeviceService/List", json!({}), &host_token).await;
    ensure!(!account::renew(&mut rt, directory).await);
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
async fn stub_host(
    dir: &std::path::Path,
    key: SecretKey,
    url: koel_connect::RelayUrl,
    ca: Vec<u8>,
    client_id: EndpointId,
    stub_addr: std::net::SocketAddr,
) -> Result<Host> {
    ensure!(stub_addr.ip().is_loopback(), "Loopback stub required");
    let stub_url = format!("http://{stub_addr}/v1");
    let preset = SpeechPreset::server("relay-local-test", "Local stub", &stub_url, "test-only");
    let ai = AiPreset::server("relay-ai-test", "AI stub", &stub_url, "test-chat");
    let config = AppConfig {
        polish_enabled: true,
        active_ai_preset_id: ai.id.clone(),
        ai_presets: vec![ai],
        active_speech_preset_id: preset.id.clone(),
        speech_presets: vec![preset.clone()],
        ..AppConfig::default()
    };
    let relay = RelayHost::new(dir.into(), None);
    let mut rt = relay.runtime.lock().await;
    rt.settings.bind = Some("10.0.0.1:40123".parse()?);
    rt.settings.speech_preset_id = Some(preset.id);
    let node = Node::bind_dev_relay(key, url.clone(), ca.clone()).await?;
    let host = bind_host(
        dir,
        &rt.settings,
        false,
        rt.tailscale.subscribe(),
        &config,
        Arc::new(RwLock::new(HashSet::from([client_id]))),
        rt.pairing.clone(),
        Some(node),
    )
    .await?;
    Ok(host)
}

/// The fixture operator copies the chosen pending request ID into the approval file.
#[tokio::test]
#[ignore = "interactive Android walkthrough against disposable local services"]
async fn interactive_cloud_host() -> Result<()> {
    let dir = tempfile::tempdir()?;
    let key = load_or_create_identity(&dir.path().join("relay-host.key"))?;
    let token = enroll(&key, "host").await?;
    let decision = std::path::PathBuf::from(std::env::var("MUNIA_TEST_APPROVAL_FILE")?);
    let ca = fs::read(std::env::var("MUNIA_TEST_CA_DER")?)?;
    let stub = std::env::var("MUNIA_TEST_STUB_ADDR")?.parse()?;
    let relay = RelayHost::new(dir.path().into(), None);
    let mut rt = relay.runtime.lock().await;
    let deadline = Instant::now() + Duration::from_secs(1800);
    while Instant::now() < deadline {
        if rt.cloud.is_none() {
            let pending = rpc("PairingService/ListPending", json!({}), &token).await?;
            if let Some(request) = pending["requests"].as_array().and_then(|r| r.first()) {
                eprintln!(
                    "pending request {} client {}",
                    request["id"], request["client"]
                );
                if fs::read_to_string(&decision).ok().as_deref().map(str::trim)
                    == request["id"].as_str()
                {
                    let client = parse_endpoint_id(
                        request["client"].as_str().context("Expected endpoint")?,
                    )?;
                    let host = stub_host(
                        dir.path(),
                        key.clone(),
                        "https://127.0.0.1:8443/".parse()?,
                        ca.clone(),
                        client,
                        stub,
                    )
                    .await?;
                    rpc(
                        "PairingService/Approve",
                        json!({"id":request["id"]}),
                        &token,
                    )
                    .await?;
                    rt.cloud = Some(account::CloudHost {
                        host,
                        clients: HashSet::from([client]),
                        origin: "http://127.0.0.1:8787".into(),
                    });
                    eprintln!("approved and serving");
                }
            }
        } else {
            let directory = rpc("DeviceService/List", json!({}), &token).await;
            if !account::renew(&mut rt, directory).await {
                eprintln!("revoked; host closed");
                return Ok(());
            }
        }
        tokio::time::sleep(Duration::from_secs(2)).await;
    }
    anyhow::bail!("Walkthrough expired")
}
