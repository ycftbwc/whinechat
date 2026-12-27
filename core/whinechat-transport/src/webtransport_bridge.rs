//! HTTP/3 WebTransport server and client powered by `wtransport 0.7.2`
//! (`quinn` + `rustls` + `ring` — zero OpenSSL / aws-lc-rs).

use crate::ensure_rustls_ring_provider;
use std::sync::Arc;
use tokio::io::{AsyncBufReadExt, BufReader};
use tokio::task::JoinHandle;
use wtransport::{ClientConfig, Endpoint, Identity, ServerConfig};

const MAX_RPC_LINE: usize = 256 * 1024;

/// Starts a self-signed WebTransport (HTTP/3 over QUIC) RPC server on `port`
/// (`0` = ephemeral). Payloads are already E2E-encrypted and Ed25519-signed at
/// the WhineChat protocol layer.
pub async fn start_webtransport_server(
    port: u16,
    handler: Arc<dyn Fn(String) -> String + Send + Sync>,
) -> Result<(u16, JoinHandle<()>), String> {
    ensure_rustls_ring_provider();
    let identity = Identity::self_signed(["localhost", "whinechat.node"])
        .map_err(|e| format!("webtransport identity error: {e}"))?;
    let cfg = ServerConfig::builder()
        .with_bind_default(port)
        .with_identity(identity)
        .build();
    let server = Endpoint::server(cfg).map_err(|e| format!("webtransport bind error: {e}"))?;
    let bound_port = server
        .local_addr()
        .map_err(|e| format!("webtransport local_addr error: {e}"))?
        .port();

    let handle = tokio::spawn(async move {
        loop {
            let incoming = server.accept().await;
            let h = Arc::clone(&handler);
            tokio::spawn(async move {
                let Ok(req) = incoming.await else {
                    return;
                };
                let Ok(conn) = req.accept().await else {
                    return;
                };
                let dg_conn = conn.clone();
                let dg_h = Arc::clone(&h);
                tokio::spawn(async move {
                    while let Ok(dgram) = dg_conn.receive_datagram().await {
                        if let Ok(text) = std::str::from_utf8(dgram.payload().as_ref()) {
                            let reply = dg_h(text.trim().to_string());
                            let _ = dg_conn.send_datagram(reply.as_bytes());
                        }
                    }
                });
                while let Ok((mut send, recv)) = conn.accept_bi().await {
                    let h_inner = Arc::clone(&h);
                    tokio::spawn(async move {
                        let mut reader = BufReader::new(recv);
                        let mut line = String::new();
                        if reader.read_line(&mut line).await.is_err() || line.len() > MAX_RPC_LINE {
                            return;
                        }
                        let mut resp = h_inner(line.trim().to_string());
                        resp.push('\n');
                        let _ = send.write_all(resp.as_bytes()).await;
                        let _ = send.finish().await;
                    });
                }
            });
        }
    });

    Ok((bound_port, handle))
}

/// Sends a single newline-delimited JSON RPC request over WebTransport HTTP/3
/// and returns the response line. Uses `with_no_cert_validation()` because
/// WhineChat authenticates peers with Ed25519 keys inside the E2E envelope.
pub async fn send_webtransport_rpc(url: &str, request_json: &str) -> Result<String, String> {
    ensure_rustls_ring_provider();
    let cfg = ClientConfig::builder()
        .with_bind_default()
        .with_no_cert_validation()
        .build();
    let client = Endpoint::client(cfg).map_err(|e| format!("webtransport client init: {e}"))?;
    let conn = client
        .connect(url)
        .await
        .map_err(|e| format!("webtransport connect failed: {e}"))?;
    let (mut send, recv) = conn
        .open_bi()
        .await
        .map_err(|e| format!("webtransport open_bi failed: {e}"))?
        .await
        .map_err(|e| format!("webtransport open_bi await failed: {e}"))?;
    let mut payload = request_json.trim().to_string();
    payload.push('\n');
    send.write_all(payload.as_bytes())
        .await
        .map_err(|e| format!("webtransport write failed: {e}"))?;
    send.finish()
        .await
        .map_err(|e| format!("webtransport finish failed: {e}"))?;

    let mut reader = BufReader::new(recv);
    let mut resp = String::new();
    reader
        .read_line(&mut resp)
        .await
        .map_err(|e| format!("webtransport read failed: {e}"))?;
    Ok(resp.trim().to_string())
}

/// Sends a compact unreliable QUIC/HTTP3 datagram and awaits the reply datagram.
pub async fn send_webtransport_datagram(url: &str, payload: &str) -> Result<String, String> {
    ensure_rustls_ring_provider();
    let cfg = ClientConfig::builder()
        .with_bind_default()
        .with_no_cert_validation()
        .build();
    let client = Endpoint::client(cfg).map_err(|e| format!("webtransport client init: {e}"))?;
    let conn = client
        .connect(url)
        .await
        .map_err(|e| format!("webtransport connect failed: {e}"))?;
    conn.send_datagram(payload.as_bytes())
        .map_err(|e| format!("webtransport dgram send failed: {e}"))?;
    let reply = tokio::time::timeout(std::time::Duration::from_secs(3), conn.receive_datagram())
        .await
        .map_err(|_| "webtransport dgram timeout".to_string())?
        .map_err(|e| format!("webtransport dgram recv failed: {e}"))?;
    Ok(String::from_utf8_lossy(reply.payload().as_ref()).trim().to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn webtransport_rpc_roundtrip_on_localhost() {
        let handler: Arc<dyn Fn(String) -> String + Send + Sync> = Arc::new(|req| {
            if req.contains("\"ping\"") {
                r#"{"ok":true,"proto":"wt-h3"}"#.to_string()
            } else {
                r#"{"ok":false}"#.to_string()
            }
        });
        let (port, handle) = start_webtransport_server(0, handler).await.unwrap();
        let url = format!("https://127.0.0.1:{port}");
        let resp = send_webtransport_rpc(&url, r#"{"op":"ping"}"#).await.unwrap();
        assert!(resp.contains("\"wt-h3\""), "unexpected resp: {resp}");
        let dgram = send_webtransport_datagram(&url, r#"{"op":"ping"}"#).await.unwrap();
        assert!(dgram.contains("\"wt-h3\""), "unexpected dgram: {dgram}");
        handle.abort();
    }
}
