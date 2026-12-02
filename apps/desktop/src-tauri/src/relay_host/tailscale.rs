use serde::{Deserialize, Serialize};
use std::{net::Ipv4Addr, time::Duration};

#[derive(Clone, Debug, PartialEq, Serialize)]
pub(super) struct Tailnet {
    pub ip: Ipv4Addr,
    pub dns: Option<String>,
}

pub(super) fn cgnat(ip: Ipv4Addr) -> bool {
    let [a, b, _, _] = ip.octets();
    a == 100 && (64..128).contains(&b)
}

#[derive(Deserialize)]
struct CliStatus {
    #[serde(rename = "BackendState")]
    state: String,
    #[serde(rename = "Self")]
    node: CliNode,
}

#[derive(Deserialize)]
struct CliNode {
    #[serde(rename = "TailscaleIPs")]
    ips: Vec<std::net::IpAddr>,
    #[serde(rename = "DNSName")]
    dns: Option<String>,
}

fn cli_status(bytes: &[u8]) -> Option<Tailnet> {
    let status: CliStatus = serde_json::from_slice(bytes).ok()?;
    if status.state != "Running" {
        return None;
    }
    let ip = status
        .node
        .ips
        .into_iter()
        .find_map(|address| match address {
            std::net::IpAddr::V4(ip) if cgnat(ip) => Some(ip),
            _ => None,
        })?;
    Some(Tailnet {
        ip,
        dns: status
            .node
            .dns
            .map(|s| s.trim_end_matches('.').to_owned())
            .filter(|s| !s.is_empty()),
    })
}

fn interface_status(output: &str) -> Option<Tailnet> {
    let mut tunnel = false;
    for line in output.lines() {
        if !line.starts_with(char::is_whitespace) {
            tunnel = line.starts_with("utun") || line.starts_with("tailscale");
        } else if tunnel {
            let mut words = line.split_whitespace();
            if words.next() == Some("inet") {
                if let Some(ip) = words
                    .next()
                    .and_then(|s| s.parse().ok())
                    .filter(|ip| cgnat(*ip))
                {
                    return Some(Tailnet { ip, dns: None });
                }
            }
        }
    }
    None
}

async fn output(command: &str, args: &[&str]) -> Option<Vec<u8>> {
    let result = tokio::time::timeout(
        Duration::from_secs(2),
        tokio::process::Command::new(command)
            .args(args)
            .kill_on_drop(true)
            .output(),
    )
    .await
    .ok()?
    .ok()?;
    result.status.success().then_some(result.stdout)
}

pub(super) async fn detect() -> Option<Tailnet> {
    for command in [
        "tailscale",
        "/Applications/Tailscale.app/Contents/MacOS/Tailscale",
    ] {
        if let Some(bytes) = output(command, &["status", "--json"]).await {
            return cli_status(&bytes);
        }
    }
    interface_status(&String::from_utf8_lossy(
        &output("/sbin/ifconfig", &["-a"]).await?,
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn parses_running_self_and_tunnel_fallback() {
        let node = cli_status(br#"{"BackendState":"Running","Self":{"DNSName":"mac.example.","TailscaleIPs":["fd00::2","100.64.0.10"]}}"#).unwrap();
        assert_eq!(node.dns.as_deref(), Some("mac.example"));
        assert_eq!(
            interface_status("en0:\n inet 100.64.0.1\nutun1:\n inet 100.64.0.10")
                .unwrap()
                .ip,
            node.ip
        );
        for address in ["100.63.255.255", "100.128.0.0"] {
            assert!(!cgnat(address.parse().unwrap()));
        }
        assert!(cgnat("100.127.255.255".parse().unwrap()));
    }
}
