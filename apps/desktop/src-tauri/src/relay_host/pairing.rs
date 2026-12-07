use std::{
    sync::{Arc, Mutex},
    time::Duration,
};

use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use koel_connect::{AcceptError, Connection, EndpointId, ProtocolHandler, SecretKey};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use tauri::{Emitter, Manager};
use tokio::{
    sync::{oneshot, Semaphore},
    time::{sleep_until, timeout, Instant},
};

pub(super) const CHANGED: &str = "relay-pairing-changed";
const TOKEN_TTL: Duration = Duration::from_secs(120);
const DECISION_TTL: Duration = Duration::from_secs(60);
const PROMPT_INTERVAL: Duration = Duration::from_secs(3);
const MAX_FRAME: usize = 1024;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Request {
    token: String,
    device_name: String,
    platform: String,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[cfg_attr(test, derive(Deserialize))]
#[serde(rename_all = "snake_case")]
enum Outcome {
    Approved,
    Denied,
    Expired,
    InvalidToken,
    Busy,
    Error,
}

#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Prompt {
    id: uuid::Uuid,
    device_name: String,
    fingerprint: String,
    code: String,
}

struct Token {
    value: [u8; 16],
    expires: Instant,
}

struct Pending {
    prompt: Prompt,
    peer: EndpointId,
    platform: String,
    expires: Instant,
    answer: oneshot::Sender<Outcome>,
}

#[derive(Default)]
struct State {
    token: Option<Token>,
    pending: Option<Pending>,
    last_request: Option<Instant>,
}

pub(super) struct Pairing {
    state: Mutex<State>,
    app: Option<tauri::AppHandle>,
    slots: Semaphore,
    pub host_name: String,
}

fn sanitize_host_name(raw: &str) -> Option<String> {
    let cleaned: String = raw
        .trim()
        .chars()
        .filter(|ch| !ch.is_control())
        .take(64)
        .collect();
    (!cleaned.is_empty()).then_some(cleaned)
}

fn detect_host_name() -> String {
    #[cfg(target_os = "macos")]
    let detected = std::process::Command::new("/usr/sbin/scutil")
        .args(["--get", "ComputerName"])
        .output()
        .ok()
        .filter(|output| output.status.success())
        .and_then(|output| sanitize_host_name(&String::from_utf8_lossy(&output.stdout)));

    #[cfg(target_os = "windows")]
    let detected = std::env::var("COMPUTERNAME")
        .ok()
        .and_then(|name| sanitize_host_name(&name));

    #[cfg(not(any(target_os = "macos", target_os = "windows")))]
    let detected = std::env::var("HOSTNAME")
        .ok()
        .and_then(|name| sanitize_host_name(&name))
        .or_else(|| {
            std::fs::read_to_string("/etc/hostname")
                .ok()
                .and_then(|name| sanitize_host_name(&name))
        });

    detected.unwrap_or_else(|| "Munia".to_string())
}

impl Pairing {
    pub fn new(app: Option<tauri::AppHandle>) -> Self {
        let host_name = detect_host_name();
        Self {
            state: Mutex::new(State::default()),
            app,
            slots: Semaphore::new(8),
            host_name,
        }
    }

    pub fn refresh(&self) {
        let mut value = [0; 16];
        value.copy_from_slice(&SecretKey::generate().to_bytes()[..16]);
        self.set_token(Some(Token {
            value,
            expires: Instant::now() + TOKEN_TTL,
        }));
    }

    pub fn clear(&self) {
        self.set_token(None);
    }

    fn set_token(&self, token: Option<Token>) {
        let mut state = self.state.lock().unwrap();
        state.token = token;
        if let Some(pending) = state.pending.take() {
            let _ = pending.answer.send(Outcome::Expired);
        }
        drop(state);
        self.notify(false);
    }

    pub fn current_token(&self) -> Option<([u8; 16], Instant)> {
        let state = self.state.lock().unwrap();
        let token = state
            .token
            .as_ref()
            .filter(|t| t.expires > Instant::now())?;
        Some((token.value, token.expires))
    }

    pub fn offer(&self) -> Option<(String, u64)> {
        let state = self.state.lock().unwrap();
        let token = state.token.as_ref()?;
        let remaining = token.expires.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return None;
        }
        Some((
            URL_SAFE_NO_PAD.encode(token.value),
            remaining.as_millis() as u64,
        ))
    }

    pub fn has_expired_offer(&self) -> bool {
        self.state
            .lock()
            .unwrap()
            .token
            .as_ref()
            .is_some_and(|token| token.expires <= Instant::now())
    }

    pub fn prompt(&self) -> Option<Prompt> {
        self.state
            .lock()
            .unwrap()
            .pending
            .as_ref()
            .filter(|pending| pending.expires > Instant::now())
            .map(|pending| pending.prompt.clone())
    }

    pub fn decide(
        &self,
        id: uuid::Uuid,
        allow: bool,
        approve: impl FnOnce(EndpointId, String, String) -> anyhow::Result<()>,
    ) -> anyhow::Result<()> {
        let mut state = self.state.lock().unwrap();
        if state
            .pending
            .as_ref()
            .is_none_or(|pending| pending.prompt.id != id)
        {
            anyhow::bail!("This connection request is no longer pending");
        }
        let pending = state.pending.take().unwrap();
        let result = if pending.expires <= Instant::now() || pending.answer.is_closed() {
            let _ = pending.answer.send(Outcome::Expired);
            anyhow::bail!("This connection request expired");
        } else if allow {
            match approve(pending.peer, pending.prompt.device_name, pending.platform) {
                Ok(()) => {
                    state.token = None;
                    let _ = pending.answer.send(Outcome::Approved);
                    Ok(())
                }
                Err(error) => {
                    let _ = pending.answer.send(Outcome::Error);
                    Err(error)
                }
            }
        } else {
            let _ = pending.answer.send(Outcome::Denied);
            Ok(())
        };
        drop(state);
        self.notify(false);
        result
    }

    fn begin(
        &self,
        host: EndpointId,
        peer: EndpointId,
        request: Request,
    ) -> Result<(uuid::Uuid, Instant, oneshot::Receiver<Outcome>), Outcome> {
        let token = URL_SAFE_NO_PAD
            .decode(request.token.as_bytes())
            .ok()
            .and_then(|bytes| <[u8; 16]>::try_from(bytes).ok())
            .filter(|bytes| URL_SAFE_NO_PAD.encode(bytes) == request.token)
            .ok_or(Outcome::InvalidToken)?;
        let device_name = request.device_name.trim();
        if device_name.is_empty()
            || device_name.chars().count() > 64
            || device_name.chars().any(|ch| {
                ch.is_control() || matches!(ch, '\u{202A}'..='\u{202E}' | '\u{2066}'..='\u{2069}')
            })
            || request.platform.is_empty()
            || request.platform.len() > 32
            || !request
                .platform
                .bytes()
                .all(|ch| ch.is_ascii_alphanumeric() || ch == b'-')
        {
            return Err(Outcome::Denied);
        }
        let now = Instant::now();
        let mut state = self.state.lock().unwrap();
        let current = state
            .token
            .as_ref()
            .filter(|current| bool::from(current.value.ct_eq(&token)))
            .ok_or(Outcome::InvalidToken)?;
        if current.expires <= now {
            return Err(Outcome::Expired);
        }
        let expires = (now + DECISION_TTL).min(current.expires);
        if state.pending.is_some()
            || state
                .last_request
                .is_some_and(|last| now - last < PROMPT_INTERVAL)
        {
            return Err(Outcome::Busy);
        }
        let id = uuid::Uuid::new_v4();
        let fingerprint = peer.to_string()[..12].to_string();
        let code = confirmation_code(host, peer, token);
        let (answer, receiver) = oneshot::channel();
        state.last_request = Some(now);
        state.pending = Some(Pending {
            prompt: Prompt {
                id,
                device_name: device_name.to_string(),
                fingerprint,
                code,
            },
            peer,
            platform: request.platform,
            expires,
            answer,
        });
        drop(state);
        self.notify(true);
        Ok((id, expires, receiver))
    }

    fn abandon(&self, id: uuid::Uuid) {
        let mut state = self.state.lock().unwrap();
        if state
            .pending
            .as_ref()
            .is_some_and(|pending| pending.prompt.id == id)
        {
            state.pending = None;
            drop(state);
            self.notify(false);
        }
    }

    fn notify(&self, focus: bool) {
        if let Some(app) = &self.app {
            if focus {
                if let Some(window) = app.get_webview_window("main") {
                    let _ = window.unminimize();
                    let _ = window.show();
                    let _ = window.set_focus();
                }
            }
            let _ = app.emit_to("main", CHANGED, ());
        }
    }
}

fn confirmation_code(host: EndpointId, peer: EndpointId, token: [u8; 16]) -> String {
    let mut digest = Sha256::new();
    digest.update(host.as_bytes());
    digest.update(peer.as_bytes());
    digest.update(token);
    let digest = digest.finalize();
    format!(
        "{:06}",
        u32::from_be_bytes(digest[..4].try_into().unwrap()) % 1_000_000
    )
}

pub(super) struct Router {
    pub host: EndpointId,
    pub pairing: Arc<Pairing>,
}

impl std::fmt::Debug for Router {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PairingRouter").finish_non_exhaustive()
    }
}

impl ProtocolHandler for Router {
    async fn accept(&self, conn: Connection) -> Result<(), AcceptError> {
        let Ok(_slot) = self.pairing.slots.try_acquire() else {
            return Ok(());
        };
        let request = timeout(Duration::from_secs(5), async {
            let (send, mut recv) = conn.accept_bi().await.ok()?;
            let frame = recv.read_to_end(MAX_FRAME + 4).await.ok()?;
            let size = u32::from_be_bytes(frame.get(..4)?.try_into().ok()?) as usize;
            if size == 0 || size > MAX_FRAME || frame.len() != size + 4 {
                return None;
            }
            let request = serde_json::from_slice::<Request>(&frame[4..]).ok()?;
            Some((send, request))
        })
        .await;
        let Ok(Some((mut send, request))) = request else {
            return Ok(());
        };
        let outcome = match self.pairing.begin(self.host, conn.remote_id(), request) {
            Err(outcome) => outcome,
            Ok((id, expires, receiver)) => {
                tokio::select! {
                    biased;
                    decision = receiver => decision.unwrap_or(Outcome::Expired),
                    _ = sleep_until(expires) => {
                        self.pairing.abandon(id);
                        Outcome::Expired
                    }
                    _ = conn.closed() => {
                        self.pairing.abandon(id);
                        return Ok(());
                    }
                }
            }
        };
        let _ = timeout(Duration::from_secs(5), async {
            let body = serde_json::to_vec(&serde_json::json!({ "status": outcome })).unwrap();
            send.write_all(&(body.len() as u32).to_be_bytes())
                .await
                .ok()?;
            send.write_all(&body).await.ok()?;
            send.finish().ok()?;
            let _ = send.stopped().await;
            Some(())
        })
        .await;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use std::{net::SocketAddr, sync::Arc};

    use koel_connect::{EndpointAddr, Error, Node, Transport};

    use super::*;
    use crate::relay_host::{RelayHost, Settings};

    async fn pair_request(node: &Node, target: EndpointAddr, token: &str) -> Outcome {
        let conn = node.connect_pairing(target).await.unwrap();
        let (mut send, mut recv) = conn.open_bi().await.unwrap();
        let body = serde_json::to_vec(&serde_json::json!({
            "token": token,
            "deviceName": "Synthetic Phone",
            "platform": "android"
        }))
        .unwrap();
        send.write_all(&(body.len() as u32).to_be_bytes())
            .await
            .unwrap();
        send.write_all(&body).await.unwrap();
        send.finish().unwrap();
        let frame = timeout(
            DECISION_TTL + Duration::from_secs(5),
            recv.read_to_end(MAX_FRAME),
        )
        .await
        .unwrap()
        .unwrap();
        assert_eq!(
            u32::from_be_bytes(frame[..4].try_into().unwrap()) as usize,
            frame.len() - 4
        );
        #[derive(Deserialize)]
        struct Reply {
            status: Outcome,
        }
        serde_json::from_slice::<Reply>(&frame[4..]).unwrap().status
    }

    #[tokio::test]
    async fn pairing_requires_mac_approval_and_updates_the_live_speech_admission() {
        let dir = tempfile::tempdir().unwrap();
        let relay = RelayHost::new(dir.path().to_path_buf(), None);
        let (pairing, admitted) = {
            let runtime = relay.runtime.lock().await;
            (runtime.pairing.clone(), runtime.admitted.clone())
        };
        let bind: SocketAddr = "127.0.0.1:0".parse().unwrap();
        let node = Node::bind(SecretKey::generate(), Transport::Lan { bind })
            .await
            .unwrap();
        let target = node.addr();
        let host = node
            .serve_with_pairing(
                admitted,
                Router {
                    host: target.id,
                    pairing: pairing.clone(),
                },
                |_, _| async { panic!("unexpected speech request") },
            )
            .unwrap();
        let key = SecretKey::generate();
        let peer = key.public();
        let phone = Arc::new(Node::bind(key, Transport::Lan { bind }).await.unwrap());

        assert!(matches!(
            phone.connect(target.clone()).await,
            Err(Error::Unauthorized)
        ));
        pairing.refresh();
        let (token, _) = pairing.offer().unwrap();
        assert_eq!(
            pair_request(&phone, target.clone(), "invalid").await,
            Outcome::InvalidToken
        );
        assert!(pairing.prompt().is_none());

        let phone_ref = phone.clone();
        let pairing_target = target.clone();
        let request_token = token.clone();
        let request =
            tokio::spawn(
                async move { pair_request(&phone_ref, pairing_target, &request_token).await },
            );
        let prompt = timeout(Duration::from_secs(5), async {
            loop {
                if let Some(prompt) = pairing.prompt() {
                    break prompt;
                }
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        })
        .await
        .unwrap();
        let raw_token: [u8; 16] = URL_SAFE_NO_PAD
            .decode(token.as_bytes())
            .unwrap()
            .try_into()
            .unwrap();
        assert_eq!(prompt.code, confirmation_code(target.id, peer, raw_token));
        assert_eq!(prompt.device_name, "Synthetic Phone");
        assert_eq!(
            pair_request(&phone, target.clone(), &token).await,
            Outcome::Busy
        );
        assert!(matches!(
            phone.connect(target.clone()).await,
            Err(Error::Unauthorized)
        ));

        {
            let mut runtime = relay.runtime.lock().await;
            pairing
                .decide(prompt.id, true, |peer, name, platform| {
                    relay.approve(&mut runtime, peer, Some((name, platform)))
                })
                .unwrap();
        }
        assert_eq!(request.await.unwrap(), Outcome::Approved);
        assert!(pairing.offer().is_none());
        let saved = Settings::load(&relay.settings_file).unwrap();
        assert!(saved.allowed_clients.contains(&peer));
        let metadata = &saved.device_metadata[&peer];
        assert_eq!(metadata.device_name.as_deref(), Some("Synthetic Phone"));
        assert_eq!(metadata.platform.as_deref(), Some("android"));
        assert!(metadata.approved_at > 0);
        assert_eq!(
            pair_request(&phone, target.clone(), &token).await,
            Outcome::InvalidToken
        );
        drop(phone.connect(target).await.unwrap());
        host.shutdown().await.unwrap();
    }

    #[tokio::test(start_paused = true)]
    async fn deny_preserves_token_refresh_expires_pending_and_approval_deadline_is_enforced() {
        let pairing = Pairing::new(None);
        let host = SecretKey::generate().public();
        let peer = SecretKey::generate().public();
        let request = |token| Request {
            token,
            device_name: "Synthetic Phone".into(),
            platform: "android".into(),
        };
        pairing.refresh();
        let (token, _) = pairing.offer().unwrap();
        let (id, _, wait) = pairing.begin(host, peer, request(token.clone())).unwrap();
        pairing
            .decide(id, false, |_, _, _| panic!("Deny must not approve"))
            .unwrap();
        assert_eq!(wait.await.unwrap(), Outcome::Denied);
        assert!(
            pairing.offer().unwrap().0 == token,
            "denial changed the offer"
        );
        tokio::time::advance(PROMPT_INTERVAL).await;

        let (_, _, wait) = pairing.begin(host, peer, request(token.clone())).unwrap();
        pairing.refresh();
        assert_eq!(wait.await.unwrap(), Outcome::Expired);
        assert_eq!(
            pairing.begin(host, peer, request(token)).unwrap_err(),
            Outcome::InvalidToken
        );
        tokio::time::advance(PROMPT_INTERVAL).await;

        let (new_token, _) = pairing.offer().unwrap();
        let (id, _, wait) = pairing
            .begin(host, peer, request(new_token.clone()))
            .unwrap();
        tokio::time::advance(DECISION_TTL).await;
        assert!(pairing
            .decide(id, true, |_, _, _| panic!(
                "Expired requests must not approve"
            ))
            .is_err());
        assert_eq!(wait.await.unwrap(), Outcome::Expired);
        tokio::time::advance(TOKEN_TTL).await;
        assert!(pairing.offer().is_none());
        assert_eq!(
            pairing.begin(host, peer, request(new_token)).unwrap_err(),
            Outcome::Expired
        );
    }

    #[test]
    fn stop_cancels_pending_and_invalidates_code() {
        let pairing = Pairing::new(None);
        let host = SecretKey::generate().public();
        let peer = SecretKey::generate().public();
        pairing.refresh();
        let (token, remaining) = pairing.offer().unwrap();
        assert!((119_000..=120_000).contains(&remaining));
        let request = || Request {
            token: token.clone(),
            device_name: "Fixture device".into(),
            platform: "desktop".into(),
        };
        let (id, _, mut pending) = pairing.begin(host, peer, request()).unwrap();
        pairing.clear();
        assert_eq!(pending.try_recv().unwrap(), Outcome::Expired);
        assert!(pairing.offer().is_none());
        assert!(!pairing.has_expired_offer());
        assert!(pairing
            .decide(id, true, |_, _, _| panic!("Stopped code cannot approve"))
            .is_err());
        assert_eq!(
            pairing.begin(host, peer, request()).unwrap_err(),
            Outcome::InvalidToken
        );
    }

    #[tokio::test(start_paused = true)]
    async fn offers_expire_after_two_minutes() {
        let pairing = Pairing::new(None);
        pairing.refresh();
        tokio::time::advance(Duration::from_secs(119)).await;
        assert!(!pairing.has_expired_offer());
        assert!(pairing.offer().is_some());
        tokio::time::advance(Duration::from_secs(1)).await;
        assert!(pairing.has_expired_offer());
        assert!(pairing.offer().is_none());
    }

    #[test]
    fn sanitize_host_name_strips_controls_and_truncates() {
        assert_eq!(
            sanitize_host_name("  Workstation\r\n\t01  ").as_deref(),
            Some("Workstation01")
        );
        assert_eq!(sanitize_host_name("   \n\t "), None);
        let long = "a".repeat(80);
        assert_eq!(sanitize_host_name(&long).unwrap().len(), 64);
    }
}
