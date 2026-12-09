//! Speech requests to the Munia Host on KoelRelay's `koel-connect/1` ALPN.
//!
//! **Mirrors koel-relay rev 2ac02de737c4923cbc05629ab1b30d5b3ada1a51** (`src/protocol.rs`,
//! `Node::connect`, `Session::request`), wire version 1: ALPN `koel-connect/1`; one bidirectional
//! stream; each frame is a 6-byte header `[version=1, kind, u32 big-endian length]` then the
//! payload; Hello(1, empty) -> Ready(2, empty) admission; Request(3) -> Result(4) or
//! HandlerFailed(5); payloads at most 1 MiB; a refused client sees application close code 1
//! (DENIED) or 2 (BUSY). `tests::wire_contract` pins these bytes. If koel-relay changes its wire
//! format or gains a transport-config hook, update or drop this module.
//!
//! It exists because koel-relay builds its QUIC transport config internally, and Munia needs to
//! turn off UDP segmentation offload: on the Android emulator, multi-datagram GSO batches never
//! reach the Mac and requests larger than one packet stall until the request timeout.

use std::{net::SocketAddr, time::Duration};

use iroh::{
    Endpoint, EndpointAddr, RelayMode, SecretKey,
    endpoint::{
        Connection, ConnectionError, PortmapperConfig, QuicTransportConfig, RecvStream, SendStream,
        presets,
    },
};
use tokio::time::timeout;

use crate::Failure;

pub const ALPN: &[u8] = b"koel-connect/1";
pub const MAX_PAYLOAD_BYTES: usize = 1024 * 1024;
const VERSION: u8 = 1;
const HELLO: u8 = 1;
const READY: u8 = 2;
const REQUEST: u8 = 3;
const RESULT: u8 = 4;
const HANDLER_FAILED: u8 = 5;
const DENIED: u32 = 1;
const BUSY: u32 = 2;
const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
/// The Mac may queue behind another request and run slow speech models: 240 s per request.
const REQUEST_TIMEOUT: Duration = Duration::from_secs(240);

/// Transport tuning shared by the speech and pairing endpoints.
pub fn transport_config() -> QuicTransportConfig {
    transport_builder().build()
}

fn transport_builder() -> iroh::endpoint::QuicTransportConfigBuilder {
    QuicTransportConfig::builder()
        .max_concurrent_bidi_streams(1u32.into())
        .max_concurrent_uni_streams(0u32.into())
        .enable_segmentation_offload(false)
}

#[cfg(feature = "cloud-dev")]
pub fn cloud_transport_config() -> QuicTransportConfig {
    transport_builder().keep_alive_interval(Duration::from_secs(15)).build()
}

/// Binds a direct-LAN endpoint like koel-relay's `Transport::Lan` node, with [transport_config].
pub async fn bind(key: SecretKey) -> Result<Endpoint, Failure> {
    bind_direct(key, transport_config()).await
}

async fn bind_direct(key: SecretKey, config: QuicTransportConfig) -> Result<Endpoint, Failure> {
    let bind: SocketAddr = SocketAddr::from(([0, 0, 0, 0], 0));
    Endpoint::builder(presets::Minimal)
        .secret_key(key)
        .transport_config(config)
        .clear_address_lookup()
        .portmapper_config(PortmapperConfig::Disabled)
        .clear_ip_transports()
        .relay_mode(RelayMode::Disabled)
        .bind_addr(bind)
        .map_err(|error| Failure::new("network", error))?
        .bind()
        .await
        .map_err(|error| Failure::new("network", error))
}

pub struct Session {
    conn: Connection,
    send: SendStream,
    recv: RecvStream,
    pub(crate) last_upload: Option<Duration>,
}

impl Drop for Session {
    fn drop(&mut self) {
        self.conn.close(0u32.into(), b"session closed");
    }
}

/// The 6-byte frame header for `kind` with a `len`-byte payload.
fn header(kind: u8, len: usize) -> [u8; 6] {
    let mut header = [VERSION, kind, 0, 0, 0, 0];
    header[2..].copy_from_slice(&(len as u32).to_be_bytes());
    header
}

/// Validates a received header against the kinds expected next; returns the kind and length.
fn parse_header(header: [u8; 6], expected: &[u8]) -> Result<(u8, usize), Failure> {
    let [version, kind, a, b, c, d] = header;
    let len = u32::from_be_bytes([a, b, c, d]) as usize;
    let limit = if kind == RESULT { MAX_PAYLOAD_BYTES } else { 0 };
    if version != VERSION || !expected.contains(&kind) || len > limit {
        return Err(Failure::new("protocol", "unexpected frame"));
    }
    Ok((kind, len))
}

async fn write(send: &mut SendStream, kind: u8, data: &[u8]) -> Result<(), Failure> {
    send.write_all(&header(kind, data.len())).await.map_err(|error| Failure::new("network", error))?;
    send.write_all(data).await.map_err(|error| Failure::new("network", error))
}

async fn read(recv: &mut RecvStream, expected: &[u8]) -> Result<(u8, Vec<u8>), Failure> {
    let mut raw = [0u8; 6];
    recv.read_exact(&mut raw).await.map_err(|error| Failure::new("network", error))?;
    let (kind, len) = parse_header(raw, expected)?;
    let mut data = vec![0u8; len];
    recv.read_exact(&mut data).await.map_err(|error| Failure::new("network", error))?;
    Ok((kind, data))
}

/// Connects, authenticates the pinned Host by its key and waits for admission.
pub async fn connect(endpoint: &Endpoint, peer: EndpointAddr, observe: bool) -> Result<Session, Failure> {
    #[cfg(all(feature = "cloud-dev", target_os = "android"))]
    let started = tokio::time::Instant::now();
    let conn = timeout(CONNECT_TIMEOUT, endpoint.connect(peer, ALPN))
        .await
        .map_err(|_| Failure::new("timeout", "connect timed out"))?
        .map_err(|error| Failure::new("unreachable", error))?;
    #[cfg(all(feature = "cloud-dev", target_os = "android"))]
    if observe {
        watch_paths(&conn, started);
    }
    #[cfg(not(all(feature = "cloud-dev", target_os = "android")))]
    let _ = observe;
    let admitted = timeout(CONNECT_TIMEOUT, async {
        let (mut send, mut recv) = conn.open_bi().await.map_err(|error| Failure::new("network", error))?;
        write(&mut send, HELLO, &[]).await?;
        read(&mut recv, &[READY]).await?;
        Ok::<_, Failure>((send, recv))
    })
    .await
    .map_err(|_| Failure::new("timeout", "admission timed out"))
    .and_then(|result| result);
    match admitted {
        Ok((send, recv)) => Ok(Session { conn, send, recv, last_upload: None }),
        Err(failure) => {
            let refused = match conn.close_reason() {
                Some(ConnectionError::ApplicationClosed(close)) if close.error_code == DENIED.into() => {
                    Some(Failure::new("not-approved", "the host has not paired with this client"))
                }
                Some(ConnectionError::ApplicationClosed(close)) if close.error_code == BUSY.into() => {
                    Some(Failure::new("busy", "the host is at its session limit"))
                }
                _ => None,
            };
            conn.close(3u32.into(), b"admission failed");
            Err(refused.unwrap_or(failure))
        }
    }
}

impl Session {
    pub(crate) fn is_open(&self) -> bool {
        self.conn.close_reason().is_none()
    }

    pub fn path(&self) -> &'static str {
        selected_path(&self.conn)
    }

    /// One request and its result, within [REQUEST_TIMEOUT].
    pub async fn request(&mut self, payload: &[u8]) -> Result<Vec<u8>, Failure> {
        self.last_upload = None;
        if payload.len() > MAX_PAYLOAD_BYTES {
            return Err(Failure::new("too-large", "request exceeds 1 MiB"));
        }
        let (kind, data) = timeout(REQUEST_TIMEOUT, async {
            let start = tokio::time::Instant::now();
            write(&mut self.send, REQUEST, payload).await?;
            self.last_upload = Some(start.elapsed());
            read(&mut self.recv, &[RESULT, HANDLER_FAILED]).await
        })
        .await
        .map_err(|_| Failure::new("timeout", "request timed out"))??;
        if kind == RESULT { Ok(data) } else { Err(Failure::new("host-failed", "host could not process the request")) }
    }
}

fn selected_path(conn: &Connection) -> &'static str {
    conn.paths().iter().find(|path| path.is_selected())
        .map_or("unknown", |path| path_kind(path.remote_addr()))
}

#[cfg(all(feature = "cloud-dev", target_os = "android"))]
fn watch_paths(conn: &Connection, started: tokio::time::Instant) {
    use futures_util::StreamExt;
    use iroh::endpoint::PathEvent;

    let mut events = conn.path_events();
    let conn = conn.clone();
    let mut previous = selected_path(&conn);
    log_cloud_path(format!(
        "Cloud session path={previous} elapsed_ms={}",
        started.elapsed().as_millis(),
    ));
    tokio::spawn(async move {
        while let Some(event) = events.next().await {
            let path = match event {
                PathEvent::Selected { remote_addr, .. } => path_kind(&remote_addr),
                PathEvent::Lagged { .. } => selected_path(&conn),
                _ => continue,
            };
            if previous != path {
                log_cloud_path(format!(
                    "Cloud path changed from={previous} to={path} elapsed_ms={}",
                    started.elapsed().as_millis(),
                ));
                previous = path;
            }
        }
    });
}

fn path_kind(addr: &iroh::TransportAddr) -> &'static str {
    match addr {
        iroh::TransportAddr::Ip(SocketAddr::V4(addr))
            if matches!(addr.ip().octets(), [100, 64..=127, _, _]) => "tailscale",
        iroh::TransportAddr::Ip(_) => "direct",
        iroh::TransportAddr::Relay(_) => "relay",
        _ => "unknown",
    }
}

#[cfg(all(feature = "cloud-dev", target_os = "android"))]
fn log_cloud_path(message: String) {
    #[cfg(feature = "diagnostics-log")]
    if crate::diagnostics::forward(&message) {
        return;
    }

    use std::ffi::{c_char, c_int, CString};

    #[link(name = "log")]
    unsafe extern "C" {
        fn __android_log_write(priority: c_int, tag: *const c_char, text: *const c_char) -> c_int;
    }

    if let Ok(message) = CString::new(message) {
        // SAFETY: both arguments point to NUL-terminated strings valid during the call.
        unsafe { __android_log_write(4, c"Munia".as_ptr(), message.as_ptr()) };
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Byte vectors from koel-relay 2ac02de `protocol.rs`; a change here is a wire break.
    #[test]
    fn wire_contract() {
        assert_eq!(ALPN, b"koel-connect/1");
        assert_eq!(header(HELLO, 0), [1, 1, 0, 0, 0, 0]);
        assert_eq!(header(READY, 0), [1, 2, 0, 0, 0, 0]);
        assert_eq!(header(REQUEST, 960_044), [1, 3, 0x00, 0x0e, 0xa6, 0x2c]);
        assert_eq!(header(RESULT, 5), [1, 4, 0, 0, 0, 5]);
        assert_eq!(header(HANDLER_FAILED, 0), [1, 5, 0, 0, 0, 0]);
        assert_eq!((DENIED, BUSY), (1, 2));
        assert_eq!(MAX_PAYLOAD_BYTES, 1024 * 1024);

        assert_eq!(parse_header([1, 2, 0, 0, 0, 0], &[READY]).ok(), Some((READY, 0)));
        assert_eq!(parse_header([1, 4, 0, 0, 0, 21], &[RESULT, HANDLER_FAILED]).ok(), Some((RESULT, 21)));
        assert_eq!(parse_header([1, 4, 0, 0x10, 0, 0], &[RESULT]).ok(), Some((RESULT, 1024 * 1024)));
        assert!(parse_header([1, 4, 0, 0x10, 0, 1], &[RESULT]).is_err(), "over 1 MiB");
        assert!(parse_header([2, 2, 0, 0, 0, 0], &[READY]).is_err(), "wrong version");
        assert!(parse_header([1, 2, 0, 0, 0, 1], &[READY]).is_err(), "Ready carries no payload");
        assert!(parse_header([1, 4, 0, 0, 0, 0], &[READY]).is_err(), "unexpected kind");
    }
}
