use anyhow::{bail, ensure, Context, Result};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use sha2::{Digest, Sha256};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::TcpListener;
use url::Url;
use uuid::Uuid;

const CLIENT: &str = "387296637240-t7npao8l5s3i9h7bm6v9ogli1m4up01t.apps.googleusercontent.com";

fn callback(line: &str, state: &str) -> Result<String> {
    let mut fields = line.split_whitespace();
    ensure!(fields.next() == Some("GET"), "Invalid callback method");
    let path = fields.next().context("Missing callback")?;
    ensure!(path.starts_with("/?"), "Invalid callback path");
    let url = Url::parse(&format!("http://127.0.0.1{path}"))?;
    let mut values = url.query_pairs();
    ensure!(
        values
            .clone()
            .filter(|(k, _)| k == "state")
            .map(|(_, v)| v)
            .eq([state]),
        "Google sign-in state mismatch"
    );
    if values.clone().any(|(k, _)| k == "error") {
        bail!("Google sign-in cancelled");
    }
    let code = values
        .find(|(k, _)| k == "code")
        .context("Missing Google authorization code")?
        .1;
    ensure!(!code.is_empty(), "Missing Google authorization code");
    Ok(code.into_owned())
}

pub(super) async fn authorize(nonce: &str) -> Result<serde_json::Value> {
    authorize_in_browser(nonce, |url| {
        tauri_plugin_opener::open_url(url.as_str(), None::<&str>)?;
        Ok(())
    })
    .await
}

async fn authorize_in_browser(
    nonce: &str,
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
    launch(&url)?;
    let code = tokio::time::timeout(std::time::Duration::from_secs(300), async {
        let (mut stream, _) = listener.accept().await?;
        let mut line = String::new();
        BufReader::new((&mut stream).take(8192))
            .read_line(&mut line)
            .await?;
        let result = callback(&line, &state);
        let response = if result.is_ok() {
            "200 OK\r\n\r\nReturn to Munia to finish signing in."
        } else {
            "400 Bad Request\r\n\r\nSign-in failed. Return to Munia."
        };
        stream
            .write_all(format!("HTTP/1.1 {response}").as_bytes())
            .await?;
        result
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
    #[ignore = "requires interactive Google consent against Koel Cloud dev"]
    async fn live_google_session() -> Result<()> {
        let browser = std::env::var("MUNIA_TEST_BROWSER")?;
        let api = "https://api-dev.koelony.com/koel.cloud.v1.AuthService";
        let http = reqwest::Client::new();
        let nonce: serde_json::Value = http
            .post(format!("{api}/BeginGoogleSignIn"))
            .json(&serde_json::json!({}))
            .send()
            .await?
            .error_for_status()?
            .json()
            .await?;
        let grant =
            authorize_in_browser(nonce["nonce"].as_str().context("Missing nonce")?, |url| {
                std::process::Command::new(browser)
                    .arg(url.as_str())
                    .spawn()?;
                Ok(())
            })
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
        println!("Verified account {}", identity["username"]);
        http.post(format!("{api}/SignOut"))
            .bearer_auth(token)
            .json(&serde_json::json!({}))
            .send()
            .await?
            .error_for_status()?;
        Ok(())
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
}
