//! Short-code lookup. The returned payload follows normal protocol-2 approval.
use std::{net::SocketAddr, time::Duration};

use crate::Failure;
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use iroh::{EndpointAddr, EndpointId, SecretKey};
use tokio::time::timeout;

fn invalid() -> Failure {
    Failure::new("invalid-pairing", "invalid device pairing details")
}

fn keys(input: &str) -> Result<(SecretKey, [u8; 32]), Failure> {
    if input.len() > 128 {
        return Err(invalid());
    }
    let code: Vec<_> = input
        .bytes()
        .filter(|c| *c != b'-' && !c.is_ascii_whitespace())
        .map(|c| c.to_ascii_uppercase())
        .collect();
    if code.len() != 12
        || !code
            .iter()
            .all(|c| b"0123456789ABCDEFGHJKMNPQRSTVWXYZ".contains(c))
    {
        return Err(invalid());
    }
    Ok((
        SecretKey::from_bytes(&blake3::derive_key(
            "Munia short pairing v1 host key",
            &code,
        )),
        blake3::derive_key("Munia short pairing v1 client proof", &code),
    ))
}

pub async fn resolve(input: &str, addr: SocketAddr, client: SecretKey) -> Result<String, Failure> {
    let SocketAddr::V4(addr) = addr else {
        return Err(invalid());
    };
    let [a, b, _, _] = addr.ip().octets();
    if addr.port() == 0 || !(addr.ip().is_private() || a == 100 && (64..128).contains(&b)) {
        return Err(invalid());
    }
    let (key, proof) = keys(input)?;
    let endpoint = crate::speech::bind(client).await?;
    let unreachable = || Failure::new("unreachable", "could not resolve device pairing details");
    let result = timeout(Duration::from_secs(6), async {
        let peer = EndpointAddr::new(key.public()).with_ip_addr(addr.into());
        let conn = endpoint
            .connect(peer, b"koel-relay/short-pair/1")
            .await
            .map_err(|_| unreachable())?;
        let (mut send, mut recv) = conn.open_bi().await.map_err(|_| unreachable())?;
        send.write_all(&proof).await.map_err(|_| unreachable())?;
        send.finish().map_err(|_| unreachable())?;
        let data = recv.read_to_end(306).await.map_err(|_| invalid())?;
        if data.len() < 51 {
            return Err(invalid());
        }
        let host = EndpointId::from_bytes(data[..32].try_into().map_err(|_| invalid())?)
            .map_err(|_| invalid())?;
        let port = u16::from_be_bytes([data[32], data[33]]);
        let name = std::str::from_utf8(&data[50..]).map_err(|_| invalid())?;
        if port == 0
            || name.trim().is_empty()
            || name.chars().count() > 64
            || name.chars().any(char::is_control)
        {
            return Err(invalid());
        }
        Ok(
            serde_json::json!({"version":2,"transport":"lan","hostEndpointId":host.to_string(),
            "locator":SocketAddr::new((*addr.ip()).into(),port).to_string(),"hostName":name,
            "pairingToken":URL_SAFE_NO_PAD.encode(&data[34..50])})
            .to_string(),
        )
    })
    .await
    .unwrap_or_else(|_| Err(unreachable()));
    endpoint.close().await;
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn interoperable_manual_code_vector() {
        let (key, proof) = keys(" 0123-4567 89ab ").ok().unwrap();
        assert_eq!(
            blake3::Hash::from_bytes(key.to_bytes()).to_hex().as_str(),
            "69b7744b2bddac1f416f7422099ea283bf9a8fc310de3c8a3682b0cbeacd163b"
        );
        assert_eq!(
            blake3::Hash::from_bytes(proof).to_hex().as_str(),
            "87fcdc816ff4237ffa03a2fe2e7ca46e8302bd125afe9c8430bfca5455e24575"
        );
        for bad in ["", "IOUL-4567-89AB", "0123-4567", "0123-4567-89AB!"] {
            assert!(keys(bad).is_err());
        }
    }
}
