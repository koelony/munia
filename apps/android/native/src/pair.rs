//! Request-to-connect pairing, protocol 2 (`koel-relay/pair/1`).
//!
//! The phone opens direct LAN QUIC to the pinned Host on the pairing ALPN with its persistent
//! Ed25519 key, sends one frame `{"token","deviceName","platform"}` and FIN, then waits up to 70 s
//! for one reply frame `{"status": ...}` and FIN. A frame is an unsigned 32-bit big-endian length
//! (1..=1024) followed by that many bytes of UTF-8 JSON. Kotlin builds the request and parses the
//! reply, so this module only moves bytes. The token is never logged.

use std::{net::SocketAddr, sync::Arc, time::Duration};

use iroh::{
    Endpoint, EndpointAddr, EndpointId, RelayMode, SecretKey,
    endpoint::{Connection, PortmapperConfig, RecvStream, presets},
};
use tokio::{sync::Notify, time::timeout};

use crate::Failure;

pub const ALPN: &[u8] = b"koel-relay/pair/1";
pub const MAX_FRAME: usize = 1024;
const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const REPLY_TIMEOUT: Duration = Duration::from_secs(70);

/// One pairing request in flight, owned by the Kotlin worker thread.
pub struct Pairing {
    runtime: tokio::runtime::Runtime,
    endpoint: Option<Endpoint>,
    conn: Option<Connection>,
    recv: Option<RecvStream>,
    cancel: Arc<Notify>,
}

impl Drop for Pairing {
    fn drop(&mut self) {
        drop(self.recv.take());
        if let Some(conn) = self.conn.take() {
            conn.close(0u32.into(), b"pairing finished");
        }
        if let Some(endpoint) = self.endpoint.take() {
            self.runtime.block_on(endpoint.close());
        }
    }
}

/// Encodes one pairing frame.
pub fn frame(payload: &[u8]) -> Result<Vec<u8>, Failure> {
    if payload.is_empty() || payload.len() > MAX_FRAME {
        return Err(Failure::new("protocol", "pairing frame length"));
    }
    let mut out = Vec::with_capacity(4 + payload.len());
    out.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    out.extend_from_slice(payload);
    Ok(out)
}

/// Validates a frame length prefix.
pub fn frame_len(prefix: [u8; 4]) -> Result<usize, Failure> {
    let len = u32::from_be_bytes(prefix) as usize;
    if len == 0 || len > MAX_FRAME {
        return Err(Failure::new("protocol", "pairing reply length"));
    }
    Ok(len)
}

async fn cancellable<T>(
    cancel: &Notify,
    work: impl Future<Output = Result<T, Failure>>,
) -> Result<T, Failure> {
    tokio::select! {
        result = work => result,
        _ = cancel.notified() => Err(Failure::new("cancelled", "pairing cancelled")),
    }
}

/// Connects on the pairing ALPN and sends the request frame with FIN.
pub fn open(
    cancel: Arc<Notify>,
    key: SecretKey,
    host: EndpointId,
    locator: SocketAddr,
    request: &[u8],
) -> Result<Pairing, Failure> {
    let request = frame(request)?;
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .map_err(|error| Failure::new("internal", error))?;
    let mut pairing = Pairing { runtime, endpoint: None, conn: None, recv: None, cancel };
    let bind = if locator.is_ipv4() { "0.0.0.0:0" } else { "[::]:0" };
    let endpoint = pairing
        .runtime
        .block_on(
            Endpoint::builder(presets::Minimal)
                .secret_key(key)
                .clear_address_lookup()
                .portmapper_config(PortmapperConfig::Disabled)
                .clear_ip_transports()
                .relay_mode(RelayMode::Disabled)
                .bind_addr(bind.parse::<SocketAddr>().expect("static bind address"))
                .map_err(|error| Failure::new("network", error))?
                .bind(),
        )
        .map_err(|error| Failure::new("network", error))?;
    pairing.endpoint = Some(endpoint.clone());
    let cancel = pairing.cancel.clone();
    let (conn, recv) = pairing.runtime.block_on(cancellable(&cancel, async {
        let peer = EndpointAddr::new(host).with_ip_addr(locator);
        let conn = timeout(CONNECT_TIMEOUT, endpoint.connect(peer, ALPN))
            .await
            .map_err(|_| Failure::new("timeout", "pairing connect timed out"))?
            .map_err(|error| Failure::new("unreachable", error))?;
        let (mut send, recv) = timeout(CONNECT_TIMEOUT, conn.open_bi())
            .await
            .map_err(|_| Failure::new("timeout", "pairing stream timed out"))?
            .map_err(|error| Failure::new("network", error))?;
        send.write_all(&request).await.map_err(|error| Failure::new("network", error))?;
        send.finish().map_err(|error| Failure::new("network", error))?;
        Ok((conn, recv))
    }))?;
    pairing.conn = Some(conn);
    pairing.recv = Some(recv);
    Ok(pairing)
}

/// Waits up to 70 s for the Host's single reply frame and its FIN.
pub fn await_reply(pairing: &mut Pairing) -> Result<Vec<u8>, Failure> {
    let cancel = pairing.cancel.clone();
    let recv = pairing.recv.as_mut().ok_or_else(|| Failure::new("closed", "no pairing stream"))?;
    pairing.runtime.block_on(cancellable(&cancel, async {
        timeout(REPLY_TIMEOUT, async {
            let mut prefix = [0u8; 4];
            recv.read_exact(&mut prefix).await.map_err(|error| Failure::new("protocol", error))?;
            let mut reply = vec![0u8; frame_len(prefix)?];
            recv.read_exact(&mut reply).await.map_err(|error| Failure::new("protocol", error))?;
            let rest = recv.read_to_end(0).await.map_err(|error| Failure::new("protocol", error))?;
            if !rest.is_empty() {
                return Err(Failure::new("protocol", "trailing pairing data"));
            }
            Ok(reply)
        })
        .await
        .map_err(|_| Failure::new("no-answer", "no pairing reply"))?
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn frames_are_length_prefixed_and_bounded() {
        assert_eq!(frame(b"{}").ok().unwrap(), vec![0, 0, 0, 2, b'{', b'}']);
        assert!(frame(b"").is_err());
        assert!(frame(&[b'a'; MAX_FRAME + 1]).is_err());
        assert_eq!(frame_len([0, 0, 4, 0]).ok(), Some(1024));
        assert!(frame_len([0, 0, 4, 1]).is_err());
        assert!(frame_len([0, 0, 0, 0]).is_err());
    }
}
