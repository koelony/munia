//! Keep reqwest's automatic proxy settings for remote services. Its macOS
//! system matcher does not read the proxy exceptions list.
use reqwest::{Client, ClientBuilder};
use std::{sync::OnceLock, time::Duration};
use url::{Host, Url};

fn is_loopback(address: &str) -> bool {
    let Ok(url) = Url::parse(address) else {
        return false;
    };
    match url.host() {
        Some(Host::Ipv4(ip)) => ip.is_loopback(),
        Some(Host::Ipv6(ip)) => ip.is_loopback(),
        Some(Host::Domain(name)) => name
            .strip_suffix('.')
            .unwrap_or(name)
            .eq_ignore_ascii_case("localhost"),
        None => false,
    }
}

#[cfg(feature = "cloud-integration")]
pub(crate) fn scoped(builder: ClientBuilder, address: &str) -> ClientBuilder {
    if is_loopback(address) {
        builder.no_proxy()
    } else {
        builder
    }
}

/// Share connections, never credentials. Each RPC sets its own authorization
/// header, and reqwest keys its connection pool by destination.
#[cfg(feature = "cloud-integration")]
pub(crate) fn account(address: &str) -> reqwest::Result<Client> {
    static LOCAL: OnceLock<Client> = OnceLock::new();
    static NETWORK: OnceLock<Client> = OnceLock::new();
    let pool = if is_loopback(address) {
        &LOCAL
    } else {
        &NETWORK
    };
    if let Some(client) = pool.get() {
        return Ok(client.clone());
    }
    let client = scoped(
        Client::builder()
            .connect_timeout(Duration::from_secs(8))
            .timeout(Duration::from_secs(15))
            .redirect(reqwest::redirect::Policy::none()),
        address,
    )
    .build()?;
    Ok(pool.get_or_init(|| client).clone())
}

const HTTP_POOL_IDLE_TIMEOUT_SECS: u64 = 10 * 60;
const HTTP_TCP_KEEPALIVE_SECS: u64 = 60;

pub(crate) fn shared_builder() -> ClientBuilder {
    Client::builder()
        .pool_max_idle_per_host(2)
        .pool_idle_timeout(Duration::from_secs(HTTP_POOL_IDLE_TIMEOUT_SECS))
        .tcp_keepalive(Duration::from_secs(HTTP_TCP_KEEPALIVE_SECS))
        .timeout(Duration::from_secs(30))
}

fn shared_loopback() -> &'static Client {
    static LOOPBACK: OnceLock<Client> = OnceLock::new();
    LOOPBACK.get_or_init(|| {
        shared_builder()
            .no_proxy()
            .redirect(reqwest::redirect::Policy::custom(|attempt| {
                if !is_loopback(attempt.url().as_str()) {
                    // A redirect cannot switch to the proxy-aware pool.
                    attempt.stop()
                } else if attempt.previous().len() >= 10 {
                    attempt.error("too many redirects")
                } else {
                    attempt.follow()
                }
            }))
            .build()
            .expect("Failed to create loopback HTTP client")
    })
}

pub(crate) fn for_url<'a>(network: &'a Client, address: &str) -> &'a Client {
    if is_loopback(address) {
        shared_loopback()
    } else {
        network
    }
}

/// Long-lived pools with the same options for both kinds of destination, for
/// callers that use different HTTP timeouts or redirect policies.
#[derive(Clone)]
pub(crate) struct Clients {
    network: Client,
    loopback: Client,
}

impl Clients {
    #[cfg(any(feature = "cloud-integration", test))]
    pub(crate) fn build(builder: impl Fn() -> ClientBuilder) -> reqwest::Result<Self> {
        Ok(Self {
            network: builder().build()?,
            loopback: builder().no_proxy().build()?,
        })
    }

    pub(crate) fn with_network(network: Client) -> Self {
        Self {
            network,
            loopback: shared_loopback().clone(),
        }
    }

    #[cfg(any(feature = "cloud-integration", test))]
    pub(crate) fn network(&self) -> &Client {
        &self.network
    }

    pub(crate) fn for_url(&self, address: &str) -> &Client {
        if is_loopback(address) {
            &self.loopback
        } else {
            &self.network
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use wiremock::{
        matchers::{method, path},
        Mock, MockServer, ResponseTemplate,
    };

    #[test]
    fn shared_http_pool_survives_normal_gaps_between_dictations() {
        const {
            assert!(HTTP_POOL_IDLE_TIMEOUT_SECS >= 10 * 60);
            assert!(HTTP_TCP_KEEPALIVE_SECS <= HTTP_POOL_IDLE_TIMEOUT_SECS);
        }
        let _client = shared_builder().build().unwrap();
    }

    #[test]
    fn only_loopback_hosts_bypass_the_proxy() {
        for url in [
            "http://127.0.0.1:8000/v1",
            "http://127.42.0.9",
            "http://[::1]:8000",
            "https://LOCALHOST.",
        ] {
            assert!(is_loopback(url), "{url}");
        }
        for url in [
            "http://127.0.0.1.example.test",
            "http://localhost.example.test",
            "http://localhost@server.example.test",
            "http://[::2]",
            "http://192.168.1.1",
        ] {
            assert!(!is_loopback(url), "{url}");
        }
    }

    #[tokio::test]
    async fn loopback_bypasses_the_proxy_even_when_the_service_is_down() {
        let service = MockServer::start().await;
        Mock::given(method("GET"))
            .and(path("/v1/models"))
            .respond_with(ResponseTemplate::new(200))
            .expect(1)
            .mount(&service)
            .await;
        let proxy = MockServer::start().await;
        Mock::given(method("GET"))
            .respond_with(ResponseTemplate::new(502))
            .mount(&proxy)
            .await;
        let clients =
            Clients::build(|| Client::builder().proxy(reqwest::Proxy::all(proxy.uri()).unwrap()))
                .unwrap();

        let local = format!("{}/v1/models", service.uri());
        // Reproduce the regression using the proxy-capable pool without routing.
        assert_eq!(
            clients.network().get(&local).send().await.unwrap().status(),
            502
        );
        let direct = clients.for_url(&local);
        assert_eq!(direct.get(&local).send().await.unwrap().status(), 200);
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let stopped = format!("http://{}/v1/models", listener.local_addr().unwrap());
        drop(listener);
        assert!(clients
            .for_url(&stopped)
            .get(&stopped)
            .send()
            .await
            .unwrap_err()
            .is_connect());

        let remote = "http://models.example.test/v1/models";
        assert_eq!(
            clients
                .for_url(remote)
                .get(remote)
                .send()
                .await
                .unwrap()
                .status(),
            502
        );
        assert_eq!(proxy.received_requests().await.unwrap().len(), 2);
    }
}
