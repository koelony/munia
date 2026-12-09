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
        rt.model_config = Some((config.clone(), Checks::new(&config, None)));
        drop(rt);
        account::approve(
            &relay,
            &client,
            host_id,
            client_id,
            req["id"].as_str().context("Missing pairing ID")?,
        )
        .await?;
        account::reconcile(&relay, &client).await?;
        ensure!(relay.runtime.lock().await.cloud.is_some());
        relay.runtime.lock().await.stop("test").await?;
    }
    ensure!(
        rpc("PairingService/Get", json!({"id":req["id"]}), &client_token).await?["request"]
            ["status"]
            == "approved",
        "Expected approval"
    );
    eprintln!("registration and pairing {:?}", start.elapsed());
    let relay = RelayHost::new(dir.path().into(), None);
    relay.runtime.lock().await.model_config = Some((config.clone(), Checks::new(&config, None)));
    account::reconcile(&relay, &client).await?;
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
    account::reconcile(&relay, &client).await?;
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
        rt.settings.account = Some(test_registration(key.public()));
        rt.settings.save(&relay.settings_file)?;
    }
    rt.model_config = Some((config.clone(), Checks::new(&config, None)));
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
            relay.runtime.lock().await.stop("test").await?;
            fs::remove_file(dir.join("stop"))?;
            return Ok(());
        }
        account::reconcile(&relay, &client).await?;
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
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use wiremock::matchers::{method, path};
    use wiremock::{Mock, MockServer, ResponseTemplate};

    crate::credentials::isolate_preview_credentials();
    let dir = tempfile::tempdir()?;
    let authority = MockServer::start().await;
    Mock::given(method("POST"))
        .and(path("/koel.cloud.v1.PairingService/AuthorizeClient"))
        .respond_with(ResponseTemplate::new(200).set_body_json(json!({})))
        .expect(1)
        .mount(&authority)
        .await;
    let provider = tokio::net::TcpListener::bind("127.0.0.1:0").await?;
    let mut access = account::Client::new(&authority.uri())?;
    access.token = Some("local-fixture-token".into());
    let access = access.with_authorization_cache();
    let mut config = stub_config(provider.local_addr()?)?;
    config.ai_presets[0].verified_at = Some(1);
    let (entered, started) = tokio::sync::oneshot::channel();
    let (complete, release) = tokio::sync::oneshot::channel();
    let provider_task = tokio::spawn(async move {
        let (mut io, _) = provider.accept().await?;
        let mut request = [0; 8192];
        ensure!(io.read(&mut request).await? > 0, "Missing polish request");
        let _ = entered.send(());
        let _ = release.await;
        let body = r#"{"choices":[{"message":{"content":"Fixture text"}}]}"#;
        let response = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: {}\r\n\r\n{body}", body.len()
        );
        io.write_all(response.as_bytes()).await?;
        anyhow::Ok(())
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
        Checks::new(&config, None),
        Arc::new(pairing::Pairing::new(None)),
        tokio::sync::watch::channel(None).0,
        Some(host_node),
        Some(access),
    )
    .await?;
    let mut session = client.connect(host.addr().clone()).await?;
    assert_eq!(session.selected_path(), Some(NetworkPath::Direct));
    for _ in 0..2 {
        let locators: Value =
            serde_json::from_slice(&session.request(br#"{"v":1,"kind":"locators"}"#).await?)?;
        assert_eq!(locators["locator"], "192.168.4.10:49152");
    }
    let request = tokio::spawn(async move {
        session
            .request(br#"{"v":1,"kind":"polish","text":"Fixture text"}"#)
            .await
    });
    tokio::time::timeout(Duration::from_secs(5), started).await??;
    assert_eq!(authority.received_requests().await.unwrap().len(), 1);
    host.replace_clients(&HashSet::new());
    let _ = complete.send(());
    assert!(tokio::time::timeout(Duration::from_secs(5), request)
        .await??
        .is_err());
    assert!(client.connect(host.addr().clone()).await.is_err());
    host.shutdown().await?;
    client.close().await;
    let _ = provider_task.await;
    Ok(())
}

#[tokio::test]
async fn loopback_cloud_speech_and_polish_share_a_warm_session() -> Result<()> {
    use wiremock::matchers::{method, path};
    use wiremock::{Mock, MockServer, ResponseTemplate};

    crate::credentials::isolate_preview_credentials();
    let dir = tempfile::tempdir()?;
    let provider = MockServer::start().await;
    let authority = MockServer::start().await;
    let auth_path = "/koel.cloud.v1.PairingService/AuthorizeClient";
    Mock::given(method("POST"))
        .and(path(auth_path))
        .respond_with(ResponseTemplate::new(200).set_body_json(json!({})))
        .mount(&authority)
        .await;
    Mock::given(method("POST"))
        .and(path("/v1/audio/transcriptions"))
        .respond_with(ResponseTemplate::new(200).set_body_json(json!({"text": "Fixture speech"})))
        .expect(4)
        .mount(&provider)
        .await;
    Mock::given(method("POST"))
        .and(path("/v1/chat/completions"))
        .respond_with(ResponseTemplate::new(200).set_body_json(json!({
            "choices": [{"message": {"content": "Fixture speech."}}]
        })))
        .expect(4)
        .mount(&provider)
        .await;

    let mut config = stub_config(*provider.address())?;
    config.speech_presets[0].verified_at = Some(1);
    config.ai_presets[0].verified_at = Some(1);
    let mut access = account::Client::new(&authority.uri())?;
    access.token = Some("loopback-fixture".into());
    let transport = Transport::Lan {
        bind: "127.0.0.1:0".parse()?,
    };
    let key = SecretKey::generate();
    let node = Node::bind(key, transport.clone()).await?;
    let mut pcm = vec![0; SAMPLE_RATE as usize * 2];
    pcm.extend(crate::stt::silence::pcm_tone(0.3, 2.0, SAMPLE_RATE));
    pcm.extend(vec![0; SAMPLE_RATE as usize * 2]);
    let speech = WhisperCompatProvider::build_wav(&pcm, SAMPLE_RATE);
    let polish = br#"{"v":1,"kind":"polish","text":"Fixture speech"}"#;
    for warm in [false, true] {
        let access = if warm {
            access.with_authorization_cache()
        } else {
            access.clone()
        };
        let host = bind_host(
            dir.path(),
            &Settings {
                bind: Some("192.168.4.10:49152".parse()?),
                ..Settings::default()
            },
            false,
            tokio::sync::watch::channel(None).1,
            &config,
            Arc::new(RwLock::new(HashSet::from([node.addr().id]))),
            Arc::new(ModelBudget::new()),
            Checks::new(&config, None),
            Arc::new(pairing::Pairing::new(None)),
            tokio::sync::watch::channel(None).0,
            Some(Node::bind(SecretKey::generate(), transport.clone()).await?),
            Some(access),
        )
        .await?;
        let mut session = None;
        let before = authority.received_requests().await.unwrap().len();
        if warm {
            let started = Instant::now();
            let mut admitted = node.connect(host.addr().clone()).await?;
            admitted.request(br#"{"v":1,"kind":"locators"}"#).await?;
            eprintln!("loopback warm-up: {:?}", started.elapsed());
            session = Some(admitted);
        }
        for (kind, payload) in [("speech", speech.as_slice()), ("polish", polish)].repeat(2) {
            let started = Instant::now();
            if session.is_none() {
                session = Some(node.connect(host.addr().clone()).await?);
            }
            let admitted = session.as_mut().unwrap();
            assert_eq!(admitted.selected_path(), Some(NetworkPath::Direct));
            let answer = admitted.request(payload).await?;
            let elapsed = started.elapsed();
            if kind == "speech" {
                assert_eq!(answer, b"Fixture speech");
            } else {
                let answer: Value = serde_json::from_slice(&answer)?;
                assert_eq!(answer["text"], "Fixture speech");
            }
            eprintln!("loopback warm={warm} {kind}: {elapsed:?}");
            if !warm {
                session = None;
            }
        }
        let calls = authority.received_requests().await.unwrap().len() - before;
        assert_eq!(calls, if warm { 1 } else { 8 });
        drop(session);
        host.shutdown().await?;
    }
    node.close().await;
    Ok(())
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Grant {
    Allowed,
    Revoked,
    RevokeDuringProbe,
}

struct CapabilityExchange {
    elapsed: Duration,
    account_calls: usize,
    wire: Option<Value>,
    decoded: std::result::Result<Capabilities, String>,
}

async fn account_capability_exchange(
    delays_ms: [u64; 2],
    grant: Grant,
) -> Result<CapabilityExchange> {
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
    use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt};

    crate::credentials::isolate_preview_credentials();
    let dir = tempfile::tempdir()?;
    let authority = tokio::net::TcpListener::bind("127.0.0.1:0").await?;
    let mut access = account::Client::new(&format!("http://{}", authority.local_addr()?))?;
    access.token = Some("capabilities-fixture-token".into());
    let mut config = stub_config(authority.local_addr()?)?;
    config.ai_presets[0].verified_at = None;
    config.speech_presets[0].verified_at = Some(1);

    let revoked = Arc::new(AtomicBool::new(grant == Grant::Revoked));
    let granted_once = Arc::new(AtomicBool::new(false));
    let account_calls = Arc::new(AtomicUsize::new(0));
    let authority_task = tokio::spawn({
        let revoked = revoked.clone();
        let granted_once = granted_once.clone();
        let account_calls = account_calls.clone();
        async move {
            for delay in delays_ms {
                let (socket, _) = authority.accept().await?;
                let mut request = tokio::io::BufReader::new(socket);
                let mut line = String::new();
                request.read_line(&mut line).await?;
                assert_eq!(
                    line,
                    "POST /koel.cloud.v1.PairingService/AuthorizeClient HTTP/1.1\r\n"
                );
                let mut length = 0;
                loop {
                    line.clear();
                    ensure!(
                        request.read_line(&mut line).await? > 0,
                        "incomplete account request"
                    );
                    if line == "\r\n" {
                        break;
                    }
                    if let Some(value) = line.to_ascii_lowercase().strip_prefix("content-length:") {
                        length = value.trim().parse()?;
                    }
                }
                request.read_exact(&mut vec![0; length]).await?;
                account_calls.fetch_add(1, Ordering::SeqCst);
                tokio::time::sleep(Duration::from_millis(delay)).await;
                let granted = !revoked.load(Ordering::SeqCst);
                let status = if granted { "200 OK" } else { "403 Forbidden" };
                request.get_mut().write_all(format!(
                    "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: 2\r\n\r\n{{}}"
                ).as_bytes()).await?;
                if granted {
                    granted_once.store(true, Ordering::SeqCst);
                }
            }
            anyhow::Ok(())
        }
    });

    let attempts = AtomicUsize::new(0);
    let mut checks = Checks::new(&config, None);
    Arc::get_mut(&mut checks).unwrap().speech = relay_health::hanging_check(move || {
        if attempts.fetch_add(1, Ordering::SeqCst) == 1 && grant == Grant::RevokeDuringProbe {
            assert!(granted_once.load(Ordering::SeqCst));
            revoked.store(true, Ordering::SeqCst);
        }
    });
    let transport = Transport::Lan {
        bind: "127.0.0.1:0".parse()?,
    };
    let node = Node::bind(SecretKey::generate(), transport.clone()).await?;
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
        checks,
        Arc::new(pairing::Pairing::new(None)),
        tokio::sync::watch::channel(None).0,
        Some(node),
        Some(access),
    )
    .await?;
    let mut session = client.connect(host.addr().clone()).await?;
    let start = Instant::now();
    let response = tokio::time::timeout(
        crate::relay_client::CAPABILITIES_TIMEOUT,
        session.request(br#"{"v":1,"kind":"capabilities"}"#),
    )
    .await;
    let elapsed = start.elapsed();
    let wire = response
        .as_ref()
        .ok()
        .and_then(|reply| reply.as_ref().ok())
        .map(|bytes| serde_json::from_slice(bytes))
        .transpose()?;
    let decoded = crate::relay_client::decode_model_reply(response);
    let account_calls = account_calls.load(Ordering::SeqCst);
    drop(session);
    client.close().await;
    host.shutdown().await?;
    if authority_task.is_finished() {
        authority_task.await??;
    } else {
        authority_task.abort();
    }
    Ok(CapabilityExchange {
        elapsed,
        account_calls,
        wire,
        decoded,
    })
}

#[tokio::test]
async fn account_capabilities_reports_down_with_two_slow_grant_checks() -> Result<()> {
    let exchange = account_capability_exchange([700, 700], Grant::Allowed).await?;
    assert_eq!(exchange.account_calls, 2);
    assert!(
        exchange.elapsed < Duration::from_millis(3500),
        "{:?}",
        exchange.elapsed
    );
    let models = exchange.decoded.map_err(|error| anyhow!(error))?;
    assert_eq!(models.health.speech, relay_health::Health::Down);
    Ok(())
}

#[tokio::test]
async fn account_capabilities_delays_never_signal_a_legacy_host() -> Result<()> {
    let slow_first = account_capability_exchange([3200, 0], Grant::Allowed).await?;
    assert_eq!(slow_first.account_calls, 2);
    let models = slow_first.decoded.map_err(|error| anyhow!(error))?;
    assert_eq!(models.health.speech, relay_health::Health::Down);

    let slow_final = account_capability_exchange([0, 3400], Grant::Allowed).await?;
    assert_eq!(slow_final.account_calls, 2);
    assert!(slow_final.wire.is_none());
    assert_eq!(
        slow_final.decoded.unwrap_err(),
        "The host took too long to respond."
    );

    let account_timeout = account_capability_exchange([4300, 0], Grant::Allowed).await?;
    assert_eq!(account_timeout.account_calls, 1);
    assert_eq!(account_timeout.wire, Some(json!({"error":"failed"})));
    assert_eq!(
        account_timeout.decoded.unwrap_err(),
        "The host couldn't complete the model request."
    );
    Ok(())
}

#[tokio::test]
async fn account_capabilities_disclose_no_models_to_revoked_peers() -> Result<()> {
    for (grant, expected_calls) in [(Grant::Revoked, 1), (Grant::RevokeDuringProbe, 2)] {
        let exchange = account_capability_exchange([0, 0], grant).await?;
        assert_eq!(exchange.account_calls, expected_calls);
        assert_eq!(exchange.wire, Some(json!({"error":"failed"})));
        assert!(exchange.decoded.is_err());
    }
    Ok(())
}
