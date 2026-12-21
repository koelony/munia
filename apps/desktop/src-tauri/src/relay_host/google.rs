use anyhow::{bail, ensure, Context, Result};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use sha2::{Digest, Sha256};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::TcpListener;
use url::Url;
use uuid::Uuid;

const CLIENT: &str = env!("MUNIA_GOOGLE_DESKTOP_CLIENT_ID");

fn callback(line: &str, state: &str) -> Result<String> {
    let mut fields = line.split_whitespace();
    ensure!(fields.next() == Some("GET"), "Invalid callback method");
    let path = fields.next().context("Missing callback")?;
    ensure!(path.starts_with("/?"), "Invalid callback path");
    let url = Url::parse(&format!("http://127.0.0.1{path}"))?;

    ensure!(
        url.query_pairs()
            .filter(|(k, _)| k == "state")
            .map(|(_, v)| v)
            .eq([state]),
        "Google sign-in state mismatch"
    );
    if url.query_pairs().any(|(k, _)| k == "error") {
        bail!("Google sign-in cancelled");
    }
    let code = url
        .query_pairs()
        .find(|(k, _)| k == "code")
        .context("Missing Google authorization code")?
        .1;
    ensure!(!code.is_empty(), "Missing Google authorization code");
    Ok(code.into_owned())
}

fn is_ignorable_probe(line: &str) -> bool {
    let mut fields = line.split_whitespace();
    let method = fields.next();
    let path = fields.next().unwrap_or_default();
    matches!(method, Some("GET" | "HEAD")) && !path.starts_with("/?") && path != "/"
}

async fn write_http_response(
    stream: &mut tokio::net::TcpStream,
    status: &str,
    body: &str,
) -> Result<()> {
    let response = format!(
        "HTTP/1.1 {status}\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    stream.write_all(response.as_bytes()).await?;
    let _ = stream.shutdown().await;
    Ok(())
}

pub(super) async fn authorize(nonce: &str) -> Result<serde_json::Value> {
    authorize_google(nonce, false).await
}

pub(super) async fn authorize_deletion(nonce: &str) -> Result<serde_json::Value> {
    authorize_google(nonce, true).await
}

async fn authorize_google(nonce: &str, for_deletion: bool) -> Result<serde_json::Value> {
    ensure!(!CLIENT.is_empty(), "Google sign-in is not configured");
    authorize_in_browser(nonce, for_deletion, |url| {
        tauri_plugin_opener::open_url(url.as_str(), None::<&str>)?;
        Ok(())
    })
    .await
}

async fn authorize_in_browser(
    nonce: &str,
    for_deletion: bool,
    launch: impl FnOnce(&Url) -> Result<()>,
) -> Result<serde_json::Value> {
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
    let code = tokio::time::timeout(std::time::Duration::from_secs(300), async {
        loop {
            let (mut stream, _) = listener.accept().await?;
            let mut line = String::new();
            let read = BufReader::new((&mut stream).take(8192))
                .read_line(&mut line)
                .await?;
            if read == 0 || line.trim().is_empty() {
                continue;
            }
            if is_ignorable_probe(&line) {
                let _ = write_http_response(&mut stream, "404 Not Found", "Not found.").await;
                continue;
            }
            let result = callback(&line, &state);
            let (status, body) = if result.is_ok() {
                ("200 OK", "Return to Munia to finish signing in.")
            } else {
                ("400 Bad Request", "Sign-in failed. Return to Munia.")
            };
            let _ = write_http_response(&mut stream, status, body).await;
            return result;
        }
    })
    .await
    .context("Google sign-in timed out")??;
    Ok(
        serde_json::json!({"code":code,"nonce":nonce,"redirectUri":redirect,"codeVerifier":verifier}),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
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
        let grant = authorize_in_browser(
            nonce["nonce"].as_str().context("Missing nonce")?,
            false,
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
    fn callback_requires_state_and_code() {
        assert_eq!(
            callback("GET /?code=abc&state=expected HTTP/1.1", "expected").unwrap(),
            "abc"
        );
        assert!(callback("GET /?code=abc&state=wrong HTTP/1.1", "expected").is_err());
        assert!(callback(
            "GET /?error=access_denied&state=expected HTTP/1.1",
            "expected"
        )
        .is_err());
    }

    #[tokio::test]
    async fn authorize_ignores_empty_preconnect_and_favicon_probes() {
        let (tx, rx) = tokio::sync::oneshot::channel::<(String, String)>();
        let auth_task = tokio::spawn(async move {
            authorize_in_browser("test-nonce", false, move |url| {
                assert!(url
                    .query_pairs()
                    .any(|(k, v)| k == "client_id" && v == CLIENT));
                let redirect = url
                    .query_pairs()
                    .find(|(k, _)| k == "redirect_uri")
                    .unwrap()
                    .1
                    .into_owned();
                let state = url
                    .query_pairs()
                    .find(|(k, _)| k == "state")
                    .unwrap()
                    .1
                    .into_owned();
                let _ = tx.send((redirect, state));
                Ok(())
            })
            .await
        });

        let (redirect, state) = rx.await.unwrap();
        let addr = Url::parse(&redirect)
            .unwrap()
            .socket_addrs(|| None)
            .unwrap()[0];

        // 1. Speculative empty preconnect (common in Chromium/Edge on Windows)
        let empty = tokio::net::TcpStream::connect(addr).await.unwrap();
        drop(empty);

        // 2. Browser favicon probe
        let mut favicon = tokio::net::TcpStream::connect(addr).await.unwrap();
        favicon
            .write_all(b"GET /favicon.ico HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
            .await
            .unwrap();
        let mut resp = String::new();
        favicon.read_to_string(&mut resp).await.unwrap();
        assert!(resp.starts_with("HTTP/1.1 404 Not Found"));

        // 3. Real OAuth callback
        let mut real = tokio::net::TcpStream::connect(addr).await.unwrap();
        let req = format!("GET /?code=auth-ok&state={state} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
        real.write_all(req.as_bytes()).await.unwrap();
        let mut ok_resp = String::new();
        real.read_to_string(&mut ok_resp).await.unwrap();
        assert!(ok_resp.starts_with("HTTP/1.1 200 OK"));

        let grant = auth_task.await.unwrap().unwrap();
        assert_eq!(grant["code"], "auth-ok");
        assert_eq!(grant["nonce"], "test-nonce");
    }
}
