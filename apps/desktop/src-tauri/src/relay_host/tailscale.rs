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

#[cfg(any(not(target_os = "windows"), test))]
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

#[cfg(any(target_os = "macos", test))]
const MACOS_TAILSCALE_COMMANDS: &[&str] = &[
    "tailscale",
    "/Applications/Tailscale.app/Contents/MacOS/Tailscale",
];

#[cfg(any(target_os = "windows", test))]
const WINDOWS_TAILSCALE_COMMANDS: &[&str] = &[
    "tailscale",
    r"C:\Program Files\Tailscale\tailscale.exe",
    r"C:\Program Files (x86)\Tailscale\tailscale.exe",
];

fn tailscale_commands() -> &'static [&'static str] {
    #[cfg(target_os = "windows")]
    {
        WINDOWS_TAILSCALE_COMMANDS
    }
    #[cfg(target_os = "macos")]
    {
        MACOS_TAILSCALE_COMMANDS
    }
    #[cfg(not(any(target_os = "macos", target_os = "windows")))]
    {
        &["tailscale"]
    }
}

async fn output(command: &str, args: &[&str]) -> Option<Vec<u8>> {
    let mut std_cmd = std::process::Command::new(command);
    std_cmd.args(args);
    crate::platform::configure_background_command(&mut std_cmd);
    let mut cmd = tokio::process::Command::from(std_cmd);
    let result = tokio::time::timeout(Duration::from_secs(2), cmd.kill_on_drop(true).output())
        .await
        .ok()?
        .ok()?;
    result.status.success().then_some(result.stdout)
}

pub(super) async fn detect() -> Option<Tailnet> {
    for command in tailscale_commands() {
        if let Some(bytes) = output(command, &["status", "--json"]).await {
            if let Some(tailnet) = cli_status(&bytes) {
                return Some(tailnet);
            }
        }
    }
    #[cfg(not(target_os = "windows"))]
    {
        interface_status(&String::from_utf8_lossy(
            &output("/sbin/ifconfig", &["-a"]).await?,
        ))
    }
    #[cfg(target_os = "windows")]
    {
        None
    }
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

    #[test]
    fn tailscale_candidates_include_platform_install_paths() {
        assert_eq!(WINDOWS_TAILSCALE_COMMANDS[0], "tailscale");
        assert!(WINDOWS_TAILSCALE_COMMANDS.contains(&r"C:\Program Files\Tailscale\tailscale.exe"));
        assert!(
            WINDOWS_TAILSCALE_COMMANDS.contains(&r"C:\Program Files (x86)\Tailscale\tailscale.exe")
        );
        assert_eq!(MACOS_TAILSCALE_COMMANDS[0], "tailscale");
        assert!(MACOS_TAILSCALE_COMMANDS
            .contains(&"/Applications/Tailscale.app/Contents/MacOS/Tailscale"));
        let commands = tailscale_commands();
        assert_eq!(commands[0], "tailscale");
        #[cfg(target_os = "windows")]
        assert_eq!(commands, WINDOWS_TAILSCALE_COMMANDS);
        #[cfg(target_os = "macos")]
        assert_eq!(commands, MACOS_TAILSCALE_COMMANDS);
        #[cfg(not(any(target_os = "macos", target_os = "windows")))]
        assert_eq!(commands, &["tailscale"]);
    }

    #[test]
    fn cli_status_rejects_stopped_backend() {
        assert!(cli_status(br#"{"BackendState":"Stopped","Self":{"DNSName":"win.example.","TailscaleIPs":["100.64.0.10"]}}"#).is_none());
    }
}
