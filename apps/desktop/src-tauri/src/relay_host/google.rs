mod page;

use anyhow::{ensure, Context, Result};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use page::Page;
pub(super) use page::Plan;
use sha2::{Digest, Sha256};
use std::time::Duration;
use tauri::Manager;
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::oneshot;
use tokio::time::timeout;
use url::Url;
use uuid::Uuid;

const CLIENT: &str = env!("MUNIA_GOOGLE_DESKTOP_CLIENT_ID");

// Ignore unrelated requests (including invalid state) without consuming the attempt.
// Only Google's response for this attempt can cancel it or show the return button.
fn callback(line: &str, state: &str) -> Option<Result<String>> {
    let path = line.strip_prefix("GET /?")?.strip_suffix(" HTTP/1.1")?;
    let url = Url::parse(&format!("http://127.0.0.1/?{path}")).ok()?;
    if url.fragment().is_some()
        || !url
            .query_pairs()
            .filter(|(k, _)| k == "state")
            .map(|(_, v)| v)
            .eq([state])
    {
        return None;
    }
    if url.query_pairs().any(|(k, _)| k == "error") {
        return Some(Err(anyhow::anyhow!("Google sign-in cancelled")));
    }
    let mut codes = url.query_pairs().filter(|(k, _)| k == "code");
    let code = codes
        .next()
        .filter(|(_, code)| !code.is_empty() && codes.next().is_none())
        .map(|(_, code)| code.into_owned());
    Some(code.context("Missing or ambiguous Google authorization code"))
}

struct Request(String);

impl Request {
    fn header_is(&self, name: &str, expected: &str) -> bool {
        self.0
            .lines()
            .skip(1)
            .filter_map(|line| line.split_once(':'))
            .filter(|(key, _)| key.eq_ignore_ascii_case(name))
            .map(|(_, value)| value.trim())
            .eq([expected])
    }

    fn is_open(&self, origin: &str, key: &str) -> bool {
        self.0.starts_with("POST /open HTTP/1.1\r\n")
            && self.header_is("Origin", origin)
            && self.header_is("X-Munia-Return", key)
    }
}

async fn reject(stream: &mut TcpStream) {
    let _ = stream.write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").await;
}

async fn read_request(stream: &mut TcpStream) -> Result<Request> {
    let mut reader = BufReader::new(stream.take(16384));
    let mut request = String::new();
    loop {
        let count = reader.read_line(&mut request).await?;
        ensure!(count > 0, "Incomplete request");
        if request.ends_with("\r\n\r\n") {
            return Ok(Request(request));
        }
    }
}

async fn next_request(listener: &TcpListener) -> Result<(TcpStream, Request)> {
    let host = listener.local_addr()?.to_string();
    loop {
        let (mut stream, _) = listener.accept().await?;
        // Browsers sometimes preconnect without sending anything. Bound both bytes and time.
        if let Ok(Ok(request)) = timeout(Duration::from_secs(1), read_request(&mut stream)).await {
            if request.header_is("Host", &host) {
                return Ok((stream, request));
            }
            reject(&mut stream).await;
        }
    }
}

pub(super) async fn authorize(
    app: &tauri::AppHandle,
    nonce: &str,
    for_deletion: bool,
) -> Result<(serde_json::Value, oneshot::Sender<Plan>)> {
    ensure!(!CLIENT.is_empty(), "Google sign-in is not configured");
    let language = app
        .state::<crate::storage::ConfigManager>()
        .load()
        .await
        .map(|config| config.ui_language)
        .unwrap_or_default();
    let app = app.clone();
    let page = Page {
        language,
        app: app
            .config()
            .product_name
            .clone()
            .unwrap_or_else(|| crate::APP_NAME.to_owned()),
        focus: Box::new(move || crate::restore_main_window(&app)),
    };
    authorize_in_browser(nonce, for_deletion, page, |url| {
        tauri_plugin_opener::open_url(url.as_str(), None::<&str>)?;
        Ok(())
    })
    .await
}

async fn authorize_in_browser(
    nonce: &str,
    for_deletion: bool,
    page: Page,
    launch: impl FnOnce(&Url) -> Result<()>,
) -> Result<(serde_json::Value, oneshot::Sender<Plan>)> {
    let listener = TcpListener::bind(("127.0.0.1", 0)).await?;
    let redirect = format!("http://{}/", listener.local_addr()?);
    let state = Uuid::new_v4().simple().to_string();
    let verifier = format!("{}{}", Uuid::new_v4().simple(), Uuid::new_v4().simple());
    let challenge = URL_SAFE_NO_PAD.encode(Sha256::digest(verifier.as_bytes()));
    let mut url = Url::parse("https://accounts.google.com/o/oauth2/v2/auth")?;
    url.query_pairs_mut().extend_pairs([
        ("client_id", CLIENT),
        ("redirect_uri", &redirect),
        ("response_type", "code"),
        ("scope", "openid email profile"),
        ("state", &state),
        ("nonce", nonce),
        ("code_challenge", &challenge),
        ("code_challenge_method", "S256"),
    ]);
    if for_deletion {
        url.query_pairs_mut()
            .append_pair("prompt", "select_account");
    }
    launch(&url)?;
    let (stream, result) = timeout(Duration::from_secs(300), async {
        loop {
            let (mut stream, request) = next_request(&listener).await?;
            if let Some(result) = callback(request.0.lines().next().unwrap_or_default(), &state) {
                return Ok::<_, anyhow::Error>((stream, result));
            }
            reject(&mut stream).await;
        }
    })
    .await
    .context("Google sign-in timed out")??;
    let plan = page.start(listener, stream, result.is_ok());
    let code = result?;
    Ok((
        serde_json::json!({"code":code,"nonce":nonce,"redirectUri":redirect,"codeVerifier":verifier}),
        plan,
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture() -> Page {
        Page {
            language: "en".into(),
            app: "Munia".into(),
            focus: Box::new(|| {}),
        }
    }

    #[tokio::test]
    #[ignore = "requires interactive Google consent against the selected Koel Cloud environment"]
    async fn live_google_session() -> Result<()> {
        let browser = std::env::var("MUNIA_TEST_BROWSER")?;
        ensure!(!CLIENT.is_empty(), "Missing desktop OAuth client");
        let api = format!(
            "{}/koel.cloud.v1.AuthService",
            crate::relay_client::GOOGLE_API_ORIGIN
        );
        let http = reqwest::Client::new();
        let nonce: serde_json::Value = http
            .post(format!("{api}/BeginGoogleSignIn"))
            .json(&serde_json::json!({}))
            .send()
            .await?
            .error_for_status()?
            .json()
            .await?;
        let (grant, _) = authorize_in_browser(
            nonce["nonce"].as_str().context("Missing nonce")?,
            false,
            fixture(),
            |url| {
                std::process::Command::new(browser)
                    .arg(url.as_str())
                    .spawn()?;
                Ok(())
            },
        )
        .await?;
        let session: serde_json::Value = http
            .post(format!("{api}/SignInWithGoogle"))
            .json(&grant)
            .send()
            .await?
            .error_for_status()?
            .json()
            .await?;
        let token = session["token"].as_str().context("Missing session")?;
        let identity: serde_json::Value = http
            .post(format!("{api}/GetSession"))
            .bearer_auth(token)
            .json(&serde_json::json!({}))
            .send()
            .await?
            .error_for_status()?
            .json()
            .await?;
        ensure!(
            identity["username"].is_string() && identity["username"] == session["username"],
            "Account mismatch"
        );

        http.post(format!("{api}/SignOut"))
            .bearer_auth(token)
            .json(&serde_json::json!({}))
            .send()
            .await?
            .error_for_status()?;
        Ok(())
    }
    #[test]
    fn desktop_client_matches_the_selected_api() {
        let expected = match crate::relay_client::GOOGLE_API_ORIGIN {
            "https://api-dev.koelony.com" => {
                "387296637240-t7npao8l5s3i9h7bm6v9ogli1m4up01t.apps.googleusercontent.com"
            }
            "https://api-staging.koelony.com" => {
                "387296637240-iqilu1q2ektgv815rhlo3kglrc4ff3c3.apps.googleusercontent.com"
            }
            "https://api.koelony.com" => option_env!("KOEL_GOOGLE_DESKTOP_CLIENT_ID_PRODUCTION")
                .unwrap_or_default()
                .trim(),
            _ => panic!("Unexpected Google API origin"),
        };
        assert_eq!(CLIENT, expected);
    }

    #[test]
    fn callback_requires_one_state_and_code_and_rejects_google_errors() {
        let check = |query: &str| callback(&format!("GET /?{query} HTTP/1.1"), "expected");
        assert_eq!(check("code=abc&state=expected").unwrap().unwrap(), "abc");
        for query in [
            "code=abc",
            "state=wrong&code=abc",
            "state=expected&state=expected&code=abc",
        ] {
            assert!(check(query).is_none());
        }
        for query in [
            "state=expected",
            "state=expected&code=",
            "state=expected&code=a&code=b",
            "state=expected&error=denied&code=abc",
        ] {
            assert!(check(query).unwrap().is_err());
        }
    }

    async fn request(addr: std::net::SocketAddr, req: &str) -> String {
        let mut stream = TcpStream::connect(addr).await.unwrap();
        stream.write_all(req.as_bytes()).await.unwrap();
        let mut resp = String::new();
        stream.read_to_string(&mut resp).await.unwrap();
        resp
    }

    #[tokio::test]
    async fn cancelled_page_has_no_plan_and_its_return_listener_expires() {
        let listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
        let addr = listener.local_addr().unwrap();
        let mut browser = TcpStream::connect(addr).await.unwrap();
        let (stream, _) = listener.accept().await.unwrap();
        drop(fixture().start(listener, stream, false));
        let mut html = String::new();
        browser.read_to_string(&mut html).await.unwrap();
        assert!(html.starts_with("HTTP/1.1 400"));
        assert!(!html.contains("<footer>") && !html.contains("Upgrade"));
        tokio::time::pause();
        tokio::time::advance(Duration::from_secs(121)).await;
        tokio::task::yield_now().await;
        assert!(TcpStream::connect(addr).await.is_err());
    }

    #[tokio::test]
    async fn only_the_callback_page_can_restore_the_initiating_window() {
        let (tx, rx) = oneshot::channel();
        let (focus, mut focused) = tokio::sync::mpsc::unbounded_channel();
        let mut page = fixture();
        page.focus = Box::new(move || focus.send(()).unwrap());
        let auth = tokio::spawn(async move {
            authorize_in_browser("test-nonce", false, page, move |url| {
                tx.send(url.clone()).unwrap();
                Ok(())
            })
            .await
        });
        let url = rx.await.unwrap();
        let param = |name: &str| {
            url.query_pairs()
                .find(|(k, _)| k == name)
                .unwrap()
                .1
                .into_owned()
        };
        assert_eq!(param("client_id"), CLIENT);
        assert_eq!(param("code_challenge_method"), "S256");
        let redirect = param("redirect_uri");
        let state = param("state");
        let addr = Url::parse(&redirect)
            .unwrap()
            .socket_addrs(|| None)
            .unwrap()[0];
        assert!(addr.ip().is_loopback());

        drop(TcpStream::connect(addr).await.unwrap());
        let callback = format!("GET /?code=auth-ok&state={state} HTTP/1.1\r\nHost: {addr}\r\n\r\n");
        for probe in [
            format!("GET /favicon.ico HTTP/1.1\r\nHost: {addr}\r\n\r\n"),
            callback.replace(&addr.to_string(), "example.org"),
            callback.replace(&state, "wrong"),
        ] {
            assert!(request(addr, &probe).await.starts_with("HTTP/1.1 404"));
        }

        let mut browser = TcpStream::connect(addr).await.unwrap();
        browser.write_all(callback.as_bytes()).await.unwrap();
        let (grant, page) = auth.await.unwrap().unwrap();
        assert_eq!(grant["code"], "auth-ok");
        assert_eq!(grant["nonce"], "test-nonce");
        assert_eq!(grant["redirectUri"], redirect);
        let verifier = grant["codeVerifier"].as_str().unwrap();
        assert_eq!(
            param("code_challenge"),
            URL_SAFE_NO_PAD.encode(Sha256::digest(verifier.as_bytes()))
        );
        let mut browser = BufReader::new(browser);
        let mut html = String::new();
        // The page is interactive before the native sign-in has a result.
        while !html.contains("button.hidden = false") {
            assert_ne!(browser.read_line(&mut html).await.unwrap(), 0);
        }
        assert!(html.starts_with("HTTP/1.1 200 OK"));
        for header in [
            "Cache-Control: no-store",
            "Referrer-Policy: no-referrer",
            "Content-Security-Policy: default-src 'none'",
            "frame-ancestors 'none'",
            "connect-src 'self'",
            "history.replaceState",
        ] {
            assert!(html.contains(header));
        }
        for secret in ["auth-ok", &state, verifier, "test-nonce", "Upgrade"] {
            assert!(!html.contains(secret));
        }
        let key = html
            .split("'X-Munia-Return': '")
            .nth(1)
            .unwrap()
            .split('\'')
            .next()
            .unwrap();
        let open = format!("POST /open HTTP/1.1\r\nHost: {addr}\r\nOrigin: http://{addr}\r\nX-Munia-Return: {key}\r\n\r\n");
        for bad in [
            open.replace("POST", "GET"),
            open.replace("http://", "https://"),
            open.replace(key, "wrong"),
            open.replace("Origin:", "Origin: null\r\nOrigin:"),
            open.replace("/open", "/open?extra=1"),
            callback,
        ] {
            assert!(request(addr, &bad).await.starts_with("HTTP/1.1 404"));
        }
        assert!(focused.try_recv().is_err());
        for _ in 0..2 {
            assert!(request(addr, &open).await.starts_with("HTTP/1.1 204"));
            focused.try_recv().unwrap();
        }
        page.send(Plan::Free).unwrap();
        browser.read_to_string(&mut html).await.unwrap();
        assert!(html.contains("Upgrade"));
        assert!(html.ends_with("</html>"));
    }
}
