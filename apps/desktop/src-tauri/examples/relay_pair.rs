//! Local pairing UI smoke client. Supply the QR JSON on stdin. Sends no audio.
use std::{
    io::Read,
    net::{Ipv4Addr, SocketAddr},
    time::Duration,
};

use anyhow::{anyhow, ensure, Result};
use koel_connect::{EndpointAddr, EndpointId, Node, SecretKey, Transport};
use serde::Deserialize;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Config {
    version: u8,
    transport: String,
    locator: SocketAddr,
    host_endpoint_id: EndpointId,
    pairing_token: String,
}

#[tokio::main]
async fn main() -> Result<()> {
    let bind: Ipv4Addr = std::env::args()
        .nth(1)
        .ok_or_else(|| anyhow!("Expected local Wi-Fi IP"))?
        .parse()?;
    let mut bytes = Vec::new();
    std::io::stdin().take(2048).read_to_end(&mut bytes)?;
    let config: Config =
        serde_json::from_slice(&bytes).map_err(|_| anyhow!("Invalid pairing configuration"))?;
    ensure!(
        config.version == 2 && config.transport == "lan" && config.locator.ip() == bind,
        "Expected this Mac’s LAN pairing configuration"
    );
    let node = Node::bind(
        SecretKey::generate(),
        Transport::Lan {
            bind: SocketAddr::from((bind, 0)),
        },
    )
    .await?;
    let target = EndpointAddr::new(config.host_endpoint_id).with_ip_addr(config.locator);
    let connection = node.connect_pairing(target).await?;
    let (mut send, mut recv) = connection.open_bi().await?;
    let request = serde_json::to_vec(&serde_json::json!({
        "token": config.pairing_token,
        "deviceName": "Synthetic Phone (local test)",
        "platform": "android"
    }))?;
    send.write_all(&(request.len() as u32).to_be_bytes())
        .await?;
    send.write_all(&request).await?;
    send.finish()?;
    println!("Synthetic request sent. Waiting for Mac consent.");
    let frame = tokio::time::timeout(Duration::from_secs(70), recv.read_to_end(1028)).await??;
    let body = frame.get(4..).ok_or_else(|| anyhow!("Invalid reply"))?;
    let len = u32::from_be_bytes(frame[..4].try_into()?) as usize;
    ensure!(len == body.len(), "Invalid reply length");
    let value: serde_json::Value =
        serde_json::from_slice(body).map_err(|_| anyhow!("Invalid reply"))?;
    let status = value["status"].as_str().unwrap_or_default();
    ensure!(
        [
            "approved",
            "denied",
            "expired",
            "invalid_token",
            "busy",
            "error"
        ]
        .contains(&status),
        "Unexpected pairing status"
    );
    println!("Pairing outcome: {status}");
    node.close().await;
    Ok(())
}
