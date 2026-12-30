//! The browser can only ask the process that started this flow to show its main window.
//! No custom URL scheme, bundle lookup, account credentials or user profile in the page.
use super::{next_request, reject};
use base64::{engine::general_purpose::STANDARD, Engine};
use serde_json::Value;
use std::time::Duration;
use tokio::{
    io::AsyncWriteExt,
    net::{TcpListener, TcpStream},
    sync::oneshot,
    time::timeout,
};
use uuid::Uuid;

const OPEN_WINDOW: Duration = Duration::from_secs(120);
const LOGO: &[u8] = if cfg!(any(feature = "dev-build", feature = "cloud-staging")) {
    include_bytes!("../../../icons/dev/app-icon.svg")
} else {
    include_bytes!("../../../icons/app-icon.svg")
};

pub(super) struct Page {
    pub language: String,
    pub app: String,
    pub focus: Box<dyn Fn() + Send>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(in crate::relay_host) enum Plan {
    Free,
    Lite,
}

impl Plan {
    pub(in crate::relay_host) fn verified(user: &str, session: &Value) -> Option<Self> {
        if user.is_empty() || session["username"].as_str() != Some(user) {
            return None;
        }
        match session["plan"].as_str()? {
            "free" => Some(Self::Free),
            "lite" => Some(Self::Lite),
            _ => None,
        }
    }

    fn footer(self, api: &str, upgrade: &str) -> String {
        let name = match self {
            Self::Free => "Free",
            Self::Lite => "Lite",
        };
        let mut html = format!("<footer><span>Koelony Cloud · <strong>{name}</strong></span>");
        if self == Self::Free {
            // Use the account site paired with the compiled Google API, even in isolated builds.
            let origins: Value =
                serde_json::from_str(include_str!("../../../../cloud-origins.json")).unwrap();
            if let Some(site) = origins
                .as_object()
                .unwrap()
                .values()
                .find(|entry| entry["VITE_KOEL_API_URL"] == api)
                .and_then(|entry| entry["VITE_KOEL_APP_URL"].as_str())
                .filter(|site| site.starts_with("https://"))
            {
                html.push_str(&format!(
                    r#"<a href="{site}/account" rel="noreferrer noopener">{upgrade}</a>"#
                ));
            }
        }
        html.push_str("</footer>");
        html
    }
}

fn escape(text: &str) -> String {
    text.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
}

impl Page {
    fn render(&self, accepted: bool, nonce: &str, key: &str) -> (String, String) {
        let strings: Value = serde_json::from_str(include_str!("strings.json")).unwrap();
        let (lang, copy) = strings
            .as_object()
            .unwrap()
            .get_key_value(&self.language)
            .unwrap_or_else(|| strings.as_object().unwrap().get_key_value("en").unwrap());
        let text = |name: &str| escape(copy[name].as_str().unwrap());
        let birds: Value =
            serde_json::from_str(include_str!("../../../../src/brand/koel-art.json")).unwrap();
        let page = include_str!("return.html")
            .replace("{{bird}}", birds["flying"]["body"].as_str().unwrap())
            .replace("{{wing}}", birds["flying"]["wing"].as_str().unwrap())
            .replace("{{lang}}", lang)
            .replace("{{nonce}}", nonce)
            .replace("{{key}}", key)
            .replace("{{ttl_ms}}", &OPEN_WINDOW.as_millis().to_string())
            .replace("{{auto}}", if accepted { "true" } else { "false" })
            .replace(
                "{{title}}",
                &text(if accepted { "title" } else { "cancelled" }),
            )
            .replace("{{hint}}", &text(if accepted { "hint" } else { "retry" }))
            .replace("{{open}}", &text("open"))
            .replace("{{help}}", &text("help"))
            .replace("{{logo}}", &STANDARD.encode(LOGO))
            .replace("{{app}}", &escape(&self.app));
        (page, text("upgrade"))
    }

    pub(super) fn start(
        self,
        listener: TcpListener,
        mut stream: TcpStream,
        accepted: bool,
    ) -> oneshot::Sender<Plan> {
        let (tx, rx) = oneshot::channel::<Plan>();
        let nonce = Uuid::new_v4().simple().to_string();
        let key = Uuid::new_v4().simple().to_string();
        let (body, upgrade) = self.render(accepted, &nonce, &key);
        // Stream the page immediately. A slow or failed exchange just omits the footer.
        // Closing the tab or a stalled browser must never hold up the code exchange.
        tokio::spawn(async move {
            let status = if accepted {
                "200 OK"
            } else {
                "400 Bad Request"
            };
            let page = format!(
                "HTTP/1.1 {status}\r\nContent-Type: text/html; charset=utf-8\r\n\
                 Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\n\
                 X-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\n\
                 Content-Security-Policy: default-src 'none'; base-uri 'none'; frame-ancestors 'none'; \
                 form-action 'none'; img-src data:; style-src 'nonce-{nonce}'; script-src 'nonce-{nonce}'; \
                 connect-src 'self'\r\nConnection: close\r\n\r\n{body}"
            );
            let _ = timeout(Duration::from_secs(15), async {
                stream.write_all(page.as_bytes()).await?;
                if let Ok(plan) = rx.await {
                    let footer = plan.footer(crate::relay_client::GOOGLE_API_ORIGIN, &upgrade);
                    stream.write_all(footer.as_bytes()).await?;
                }
                stream.write_all(b"</div></main></body></html>").await
            })
            .await;
        });
        tokio::spawn(async move {
            let _ = timeout(OPEN_WINDOW, async move {
                let Ok(addr) = listener.local_addr() else {
                    return;
                };
                let origin = format!("http://{addr}");
                while let Ok((mut stream, request)) = next_request(&listener).await {
                    if !request.is_open(&origin, &key) {
                        reject(&mut stream).await;
                        continue;
                    }
                    (self.focus)();
                    let _ = stream
                        .write_all(b"HTTP/1.1 204 No Content\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
                        .await;
                }
            })
            .await;
        });
        tx
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn plans_must_belong_to_the_new_session() {
        for session in [
            json!({"username":"previous","plan":"free"}),
            json!({"username":"current","plan":"Free"}),
            json!({"username":"current","plan":"trial"}),
            json!({"username":"current"}),
            json!({"plan":"free"}),
        ] {
            assert_eq!(Plan::verified("current", &session), None);
        }
        for (name, plan) in [("free", Plan::Free), ("lite", Plan::Lite)] {
            assert_eq!(
                Plan::verified("current", &json!({"username":"current","plan":name})),
                Some(plan)
            );
        }
    }

    #[test]
    fn only_free_has_an_upgrade_link_in_the_matching_environment() {
        for suffix in ["-dev", "-staging", ""] {
            let api = format!("https://api{suffix}.koelony.com");
            let free = Plan::Free.footer(&api, "Upgrade");
            assert!(free.contains(&format!(
                r#"href="https://app{suffix}.koelony.com/account""#
            )));
            let lite = Plan::Lite.footer(&api, "Upgrade");
            assert!(lite.contains("Lite"));
            assert!(!lite.contains("Upgrade") && !lite.contains("href="));
        }
        assert!(!Plan::Free
            .footer("http://localhost", "Upgrade")
            .contains("href="));
    }

    #[test]
    fn localized_pages_have_no_account_details_or_unconditional_upgrade() {
        for lang in ["en", "zh", "zh-Hant", "es", "fr", "de", "ja", "unknown"] {
            let page = Page {
                language: lang.into(),
                app: "Munia <Test>".into(),
                focus: Box::new(|| {}),
            };
            let (html, upgrade) = page.render(true, "nonce", "key");
            let expected = if lang == "unknown" { "en" } else { lang };
            assert!(html.contains(&format!(r#"lang="{expected}""#)));
            assert!(html.contains("Munia &lt;Test&gt;"));
            assert!(html.contains("prefers-reduced-motion"));
            assert!(!html.contains("{{") && !html.contains("href=\"https:"));
            assert!(!upgrade.is_empty() && !html.contains(&upgrade));
            let (error, _) = page.render(false, "nonce", "key");
            assert!(error.contains("if (false && !document.hidden)"));
        }
    }
}
