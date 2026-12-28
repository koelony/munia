//! Plan `ask-web-search`: which links in a search answer lead to a page.
//!
//! Google links its results to its own redirect, `/url?q=<page>`. SearXNG unwraps that, but since
//! December 2026 `q` is often a token only Google can read, and SearXNG then returns the
//! redirect itself, without a host: `http:///url?q=CAES…`. Such a link opens nothing and names
//! no site, so its result is left out. A redirect that still holds the page's address gives way
//! to that page.

use url::{Host, Url};

/// How many redirects may be wrapped in each other.
const MAX_REDIRECTS: usize = 3;

/// Endings of names that exist only on this computer or its network.
const LOCAL_ENDINGS: [&str; 5] = ["localhost", "local", "internal", "lan", "arpa"];

/// A link that may be shown as a source: http(s), with a host, without a login in it.
pub fn web_link(link: &str) -> Option<Url> {
    openable_link(link).filter(|url| url.username().is_empty() && url.password().is_none())
}

/// An http(s) link with a host.
pub fn openable_link(link: &str) -> Option<Url> {
    http_url(link).filter(|_| path_without_host(link).is_none())
}

/// The link of a search result as a source: unchanged, or the page a Google redirect leads to.
/// `None` when that is not known, or is not a page on the web.
pub fn source_link(link: &str) -> Option<String> {
    let Some(mut redirect) = google_redirect(link) else {
        return web_link(link).map(|_| link.to_string());
    };
    for _ in 0..MAX_REDIRECTS {
        let target = redirect_target(&redirect)?;
        match google_redirect(target.as_str()) {
            Some(next) => redirect = next,
            None => return Some(target.into()),
        }
    }
    None
}

fn http_url(link: &str) -> Option<Url> {
    Url::parse(link)
        .ok()
        .filter(|url| matches!(url.scheme(), "http" | "https"))
}

/// The path of an http(s) link that leaves its host out. `Url`, like a browser, takes the first
/// part of that path for the host: `http:///url?q=x` becomes `http://url/?q=x`.
fn path_without_host(link: &str) -> Option<&str> {
    let (_, rest) = link.split_once(':')?;
    let path = rest.trim_start_matches(['/', '\\']);
    let has_host = rest.starts_with("//") && rest.len() - path.len() == 2;
    (!has_host).then_some(path)
}

/// Google's redirect, with Google's host when the link leaves it out.
fn google_redirect(link: &str) -> Option<Url> {
    let mut url = http_url(link)?;
    if let Some(path) = path_without_host(link) {
        url = http_url(&format!("https://www.google.com/{path}"))?;
    }
    (url.path() == "/url" && is_google(url.host_str()?)).then_some(url)
}

/// `google.com`, `www.google.com.hk`, `google.co.uk`, …
fn is_google(host: &str) -> bool {
    host.strip_prefix("www.")
        .unwrap_or(host)
        .strip_prefix("google.")
        .is_some_and(|ending| {
            ending.split('.').count() <= 2 && ending.split('.').all(|part| part.len() <= 3)
        })
}

/// The page in a redirect's `url` or `q`. `q` can also hold search words, or a token.
fn redirect_target(redirect: &Url) -> Option<Url> {
    ["url", "q"].into_iter().find_map(|name| {
        redirect
            .query_pairs()
            .filter(|(key, _)| key == name)
            .find_map(|(_, value)| web_link(&value).filter(is_public_site))
    })
}

/// The redirect hides where it leads, so the page must be on a named site on the internet: not on
/// this computer or its network, and not at a bare IP address (`Url` also reads `http://2130706433`
/// and `http://0x7f.1` as one).
fn is_public_site(url: &Url) -> bool {
    let Some(Host::Domain(host)) = url.host() else {
        return false;
    };
    host.trim_end_matches('.')
        .rsplit_once('.')
        .is_some_and(|(_, ending)| !LOCAL_ENDINGS.contains(&ending))
}

#[cfg(test)]
mod tests {
    use super::*;

    const PAGE: &str = "https://example.com/a?b=1&c=2";
    /// `PAGE`, percent-encoded as a parameter.
    const ENCODED: &str = "https%3A%2F%2Fexample.com%2Fa%3Fb%3D1%26c%3D2";

    #[test]
    fn a_redirect_gives_way_to_the_page_in_it() {
        for (name, link) in [
            ("no host", format!("http:///url?q={ENCODED}&sa=U&ved=x")),
            ("one slash", format!("http:/url?q={ENCODED}")),
            (
                "Google's host",
                format!("https://www.google.com/url?q={ENCODED}"),
            ),
            (
                "a country's Google",
                format!("https://www.google.com.hk/url?q={ENCODED}"),
            ),
            ("no www", format!("http://google.co.uk/url?q={ENCODED}")),
            (
                "url, next to the search words",
                format!("https://www.google.com/url?sa=t&q=some+words&url={ENCODED}"),
            ),
            (
                "url, next to a token",
                format!("http:///url?opi=1&q=CAESmadeUpToken&url={ENCODED}"),
            ),
            (
                "only one of two is a page",
                format!("http:///url?q=CAESmadeUpToken&q={ENCODED}"),
            ),
            (
                "a redirect in a redirect",
                format!(
                    "http:///url?q=https%3A%2F%2Fwww.google.com%2Furl%3Fq%3D{}",
                    ENCODED.replace('%', "%25")
                ),
            ),
        ] {
            assert_eq!(source_link(&link).as_deref(), Some(PAGE), "{name}: {link}");
        }
        assert_eq!(
            source_link("http:///url?q=https%3A%2F%2Fzh.example.org%2F%E9%A6%99%E6%B8%AF")
                .as_deref(),
            Some("https://zh.example.org/%E9%A6%99%E6%B8%AF")
        );
    }

    #[test]
    fn a_redirect_without_a_page_is_left_out() {
        for target in [
            // What Google sends since December 2026: only Google knows the page.
            "CAESmadeUpToken",
            "",
            "some+words",
            "example.com%2Fa",
            "%2Furl%3Fq%3Dx",
            // Encoded twice, cut off, or without a host.
            "https%253A%252F%252Fexample.com",
            "https%3A%2F%2F",
            "https%3",
            "http%3A%2F%2F%2Furl%3Fq%3Dhttps%3A%2F%2Fexample.com",
            // Not a web page.
            "javascript%3Aalert(1)",
            "file%3A%2F%2F%2Fetc%2Fpasswd",
            "data%3Atext%2Fhtml%2Cx",
            "ftp%3A%2F%2Fexample.com%2Fa",
            "https%3A%2F%2Fuser%3Apass%40example.com%2F",
            // This computer and its network.
            "http%3A%2F%2Flocalhost%3A8080%2F",
            "http%3A%2F%2Flocalhost.%2F",
            "http%3A%2F%2Fapp.LOCALHOST%2F",
            "http%3A%2F%2Fprinter.local%2F",
            "http%3A%2F%2Fprinter.local.%2F",
            "http%3A%2F%2Frouter%2F",
            "http%3A%2F%2F127.0.0.1%2F",
            "http%3A%2F%2F2130706433%2F",
            "http%3A%2F%2F0x7f.1%2F",
            "http%3A%2F%2F10.0.0.1%2F",
            "http%3A%2F%2F192.168.1.1%2F",
            "http%3A%2F%2F169.254.169.254%2F",
            "http%3A%2F%2F%5B%3A%3A1%5D%2F",
            "http%3A%2F%2F%5Bfd00%3A%3A1%5D%2F",
        ] {
            for start in ["http:///url?opi=1&q=", "https://www.google.com/url?url="] {
                let link = format!("{start}{target}&sa=U");
                assert_eq!(source_link(&link), None, "{link}");
            }
        }
        for link in [
            "http:///url",
            "http:///url?",
            "https://www.google.com/url?sa=U",
        ] {
            assert_eq!(source_link(link), None, "{link}");
        }
    }

    /// Redirects wrapped in each other end after a few, however long the link is.
    #[test]
    fn endless_redirects_are_left_out() {
        let nested =
            |times| "https://www.google.com/url?url=".repeat(times) + "https://example.com/";
        assert_eq!(
            source_link(&nested(MAX_REDIRECTS)).as_deref(),
            Some("https://example.com/")
        );
        assert_eq!(source_link(&nested(MAX_REDIRECTS + 1)), None);
        assert_eq!(source_link(&nested(20_000)), None);
    }

    /// Everything else keeps its link as the search engine wrote it.
    #[test]
    fn other_links_are_unchanged_or_left_out() {
        for link in [
            "https://example.com/a?b=1",
            "https://example.com/url?q=https%3A%2F%2Fexample.org%2F",
            "https://google.example.com/url?q=https%3A%2F%2Fexample.org%2F",
            "https://www.google.com/maps?q=https%3A%2F%2Fexample.org%2F",
            "https://zh.example.org/香港",
            "HTTPS://Example.com",
            // Your own SearXNG can also search pages on your network.
            "http://192.168.1.5/wiki",
            "http://wiki/page",
        ] {
            assert_eq!(source_link(link).as_deref(), Some(link));
            assert!(openable_link(link).is_some(), "{link}");
        }
        for link in [
            "http:///go/v1/token",
            "http:///",
            "http://",
            "http:example.com",
            "/url?q=https%3A%2F%2Fexample.com",
            "javascript:/url?q=https%3A%2F%2Fexample.com",
            "file:///url?q=https%3A%2F%2Fexample.com",
            "",
        ] {
            assert_eq!(source_link(link), None, "{link}");
            assert!(openable_link(link).is_none(), "{link}");
        }
        assert_eq!(source_link("https://user:pass@example.com/"), None);
    }
}
