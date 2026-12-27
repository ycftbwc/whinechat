//! Pure-Rust Reticulum wire protocol & local UDP/TCP transport.
//! Implements HDLC framing (`0x7E`/`0x7D`/`0x20` byte stuffing), 16-byte
//! truncated SHA-256 destination hashes, compact packet headers (465B MTU),
//! and an async UDP + optional TCP backbone peer manager.

use parking_lot::Mutex;
use std::collections::VecDeque;
use std::net::SocketAddr;
use std::sync::{Arc, OnceLock};
use tokio::io::AsyncWriteExt;
use tokio::net::{TcpStream, UdpSocket};
use tokio::sync::mpsc;

pub const HDLC_FLAG: u8 = 0x7E;
pub const HDLC_ESC: u8 = 0x7D;
pub const HDLC_ESC_MASK: u8 = 0x20;
pub const RETICULUM_MAX_DATA_MTU: usize = 465;
pub const PACKET_TYPE_DATA: u8 = 0x00;
pub const PACKET_TYPE_ANNOUNCE: u8 = 0x01;

/// Derives a Reticulum-compatible 16-byte destination hash from app name,
/// aspect, and identity public key bytes (`SHA-256(name_hash || pubkey)[..16]`).
pub fn reticulum_destination_hash(app_name: &str, aspect: &str, pubkey: &[u8]) -> [u8; 16] {
    use sha2::{Digest, Sha256};
    let name_hash = Sha256::digest(format!("{app_name}.{aspect}").as_bytes());
    let mut h = Sha256::new();
    h.update(&name_hash[..10]);
    h.update(pubkey);
    let digest = h.finalize();
    let mut out = [0u8; 16];
    out.copy_from_slice(&digest[..16]);
    out
}

/// HDLC-encodes a frame with leading/trailing `0x7E` flags and byte stuffing.
pub fn hdlc_encode(frame: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(frame.len() + 8);
    out.push(HDLC_FLAG);
    for &b in frame {
        if b == HDLC_FLAG || b == HDLC_ESC {
            out.push(HDLC_ESC);
            out.push(b ^ HDLC_ESC_MASK);
        } else {
            out.push(b);
        }
    }
    out.push(HDLC_FLAG);
    out
}

/// Decodes the first complete HDLC frame found inside `stream`.
pub fn hdlc_decode(stream: &[u8]) -> Option<Vec<u8>> {
    let start = stream.iter().position(|&b| b == HDLC_FLAG)?;
    let mut out = Vec::new();
    let mut escaping = false;
    for &b in &stream[start + 1..] {
        if b == HDLC_FLAG {
            if !out.is_empty() {
                return Some(out);
            }
            continue;
        }
        if escaping {
            out.push(b ^ HDLC_ESC_MASK);
            escaping = false;
        } else if b == HDLC_ESC {
            escaping = true;
        } else {
            out.push(b);
        }
    }
    None
}

/// Encodes a Reticulum Header-1 DATA packet:
/// `[flags:1][hops:1][dest_hash:16][context:1][payload<=465]`.
pub fn encode_reticulum_packet(dest_hash: [u8; 16], hops: u8, payload: &[u8]) -> Vec<u8> {
    let capped = &payload[..payload.len().min(RETICULUM_MAX_DATA_MTU)];
    let mut out = Vec::with_capacity(19 + capped.len());
    out.push(0x00); // HEADER_1 | BROADCAST/SINGLE | DATA
    out.push(hops);
    out.extend_from_slice(&dest_hash);
    out.push(0x00); // CONTEXT_NONE
    out.extend_from_slice(capped);
    out
}

/// Encodes a Reticulum Header-1 ANNOUNCE packet (`flags = 0x01`).
pub fn encode_reticulum_announce(dest_hash: [u8; 16], hops: u8, app_data: &[u8]) -> Vec<u8> {
    let capped = &app_data[..app_data.len().min(RETICULUM_MAX_DATA_MTU)];
    let mut out = Vec::with_capacity(19 + capped.len());
    out.push(PACKET_TYPE_ANNOUNCE);
    out.push(hops);
    out.extend_from_slice(&dest_hash);
    out.push(0x00); // CONTEXT_NONE
    out.extend_from_slice(capped);
    out
}

/// Decodes a Reticulum Header-1 packet into `(flags, dest_hash, hops, payload)`.
pub fn decode_reticulum_packet_with_flags(raw: &[u8]) -> Option<(u8, [u8; 16], u8, Vec<u8>)> {
    if raw.len() < 19 {
        return None;
    }
    let flags = raw[0];
    let hops = raw[1];
    let mut dest = [0u8; 16];
    dest.copy_from_slice(&raw[2..18]);
    let payload = raw[19..].to_vec();
    Some((flags, dest, hops, payload))
}

/// Decodes a Reticulum Header-1 packet into `(dest_hash, hops, payload)`.
pub fn decode_reticulum_packet(raw: &[u8]) -> Option<([u8; 16], u8, Vec<u8>)> {
    let (_flags, dest, hops, payload) = decode_reticulum_packet_with_flags(raw)?;
    Some((dest, hops, payload))
}

struct ReticulumCmd {
    dest_hash: [u8; 16],
    payload: Vec<u8>,
    target: Option<SocketAddr>,
}

enum ControlMsg {
    Send(ReticulumCmd),
    Announce { dest_hash: [u8; 16], app_data: Vec<u8>, target: Option<SocketAddr> },
    Stop,
}

#[derive(Default)]
struct ReticulumState {
    running: bool,
    bound_addr: String,
    tcp_peers_connected: usize,
    packets_rx: u64,
    packets_tx: u64,
    inbox: VecDeque<(String, String)>, // (dest_hex, payload_hex)
    cmd_tx: Option<mpsc::UnboundedSender<ControlMsg>>,
}

fn state() -> &'static Arc<Mutex<ReticulumState>> {
    static STATE: OnceLock<Arc<Mutex<ReticulumState>>> = OnceLock::new();
    STATE.get_or_init(|| Arc::new(Mutex::new(ReticulumState::default())))
}

fn shared_rt() -> &'static tokio::runtime::Runtime {
    static RT: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
    RT.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(1)
            .enable_all()
            .thread_name("wc-reticulum")
            .build()
            .expect("reticulum tokio runtime")
    })
}

/// Starts the pure-Rust Reticulum UDP interface on `udp_port` (`0` = ephemeral)
/// and optionally dials HDLC TCP backbone peers (`host:port`).
pub fn reticulum_start(udp_port: u16, tcp_peers: Vec<String>) -> Result<String, String> {
    let st = Arc::clone(state());
    reticulum_stop();

    let (ready_tx, ready_rx) = std::sync::mpsc::sync_channel::<Result<String, String>>(1);
    let (cmd_tx, mut cmd_rx) = mpsc::unbounded_channel::<ControlMsg>();
    let st_task = Arc::clone(&st);

    shared_rt().spawn(async move {
        let bind_addr = format!("0.0.0.0:{udp_port}");
        let sock = match UdpSocket::bind(&bind_addr).await {
            Ok(s) => s,
            Err(e) => {
                let _ = ready_tx.send(Err(format!("reticulum bind failed: {e}")));
                return;
            }
        };
        let _ = sock.set_broadcast(true);
        let local_addr = sock.local_addr().map(|a| a.to_string()).unwrap_or(bind_addr);

        let mut tcp_writers = Vec::new();
        for peer in tcp_peers.into_iter().take(4) {
            let trimmed = peer.trim().to_string();
            if trimmed.is_empty() {
                continue;
            }
            if let Ok(Ok(stream)) = tokio::time::timeout(
                std::time::Duration::from_secs(2),
                TcpStream::connect(&trimmed),
            )
            .await
            {
                tcp_writers.push(stream);
            }
        }

        {
            let mut g = st_task.lock();
            g.running = true;
            g.bound_addr = local_addr.clone();
            g.tcp_peers_connected = tcp_writers.len();
            g.cmd_tx = Some(cmd_tx);
        }
        let _ = ready_tx.send(Ok(local_addr));

        let mut buf = [0u8; 1024];
        loop {
            tokio::select! {
                recv = sock.recv_from(&mut buf) => {
                    if let Ok((n, from)) = recv {
                        if let Some((flags, dest, _hops, payload)) = decode_reticulum_packet_with_flags(&buf[..n]) {
                            let mut g = st_task.lock();
                            g.packets_rx += 1;
                            if g.inbox.len() >= 128 {
                                g.inbox.pop_front();
                            }
                            if (flags & 0x03) == PACKET_TYPE_ANNOUNCE {
                                let app_data = String::from_utf8_lossy(&payload).to_string();
                                let ann_json = serde_json::json!({
                                    "type": "rns_announce",
                                    "dest": hex::encode(dest),
                                    "from_ip": from.ip().to_string(),
                                    "app_data": app_data,
                                })
                                .to_string();
                                g.inbox.push_back((hex::encode(dest), hex::encode(ann_json.as_bytes())));
                            } else {
                                g.inbox.push_back((hex::encode(dest), hex::encode(payload)));
                            }
                        }
                    }
                }
                cmd = cmd_rx.recv() => {
                    match cmd {
                        Some(ControlMsg::Send(c)) => {
                            let pkt = encode_reticulum_packet(c.dest_hash, 0, &c.payload);
                            if let Some(target) = c.target {
                                let _ = sock.send_to(&pkt, target).await;
                            } else {
                                let bcast: SocketAddr = "255.255.255.255:4242".parse().unwrap();
                                let _ = sock.send_to(&pkt, bcast).await;
                            }
                            let framed = hdlc_encode(&pkt);
                            for w in tcp_writers.iter_mut() {
                                let _ = w.write_all(&framed).await;
                            }
                            st_task.lock().packets_tx += 1;
                        }
                        Some(ControlMsg::Announce { dest_hash, app_data, target }) => {
                            let pkt = encode_reticulum_announce(dest_hash, 0, &app_data);
                            if let Some(t) = target {
                                let _ = sock.send_to(&pkt, t).await;
                            } else {
                                let bcast: SocketAddr = "255.255.255.255:4242".parse().unwrap();
                                let _ = sock.send_to(&pkt, bcast).await;
                            }
                            let framed = hdlc_encode(&pkt);
                            for w in tcp_writers.iter_mut() {
                                let _ = w.write_all(&framed).await;
                            }
                            st_task.lock().packets_tx += 1;
                        }
                        Some(ControlMsg::Stop) | None => break,
                    }
                }
            }
        }

        let mut g = st_task.lock();
        g.running = false;
        g.cmd_tx = None;
        g.tcp_peers_connected = 0;
    });

    ready_rx
        .recv_timeout(std::time::Duration::from_secs(5))
        .map_err(|_| "reticulum startup timeout".to_string())?
}

pub fn reticulum_send(dest_hex: &str, payload: &[u8], target_addr: Option<&str>) -> bool {
    let mut dest = [0u8; 16];
    let clean = dest_hex.trim();
    if clean.len() >= 32 {
        let _ = hex::decode_to_slice(&clean[..32], &mut dest);
    } else {
        dest = reticulum_destination_hash("whinechat", "mesh", clean.as_bytes());
    }
    let target = target_addr.and_then(|s| s.parse::<SocketAddr>().ok());
    let tx = state().lock().cmd_tx.clone();
    match tx {
        Some(sender) => sender
            .send(ControlMsg::Send(ReticulumCmd {
                dest_hash: dest,
                payload: payload.to_vec(),
                target,
            }))
            .is_ok(),
        None => false,
    }
}

pub fn reticulum_announce(dest_hex: &str, app_data: &str) -> bool {
    let mut dest = [0u8; 16];
    let clean = dest_hex.trim();
    if clean.len() >= 32 {
        let _ = hex::decode_to_slice(&clean[..32], &mut dest);
    } else {
        dest = reticulum_destination_hash("whinechat", "mesh", clean.as_bytes());
    }
    let tx = state().lock().cmd_tx.clone();
    match tx {
        Some(sender) => sender
            .send(ControlMsg::Announce {
                dest_hash: dest,
                app_data: app_data.as_bytes().to_vec(),
                target: None,
            })
            .is_ok(),
        None => false,
    }
}

pub fn reticulum_poll_json() -> String {
    let mut g = state().lock();
    let arr: Vec<serde_json::Value> = g
        .inbox
        .drain(..)
        .map(|(dest, payload)| serde_json::json!({ "dest": dest, "payload_hex": payload }))
        .collect();
    serde_json::to_string(&arr).unwrap_or_else(|_| "[]".to_string())
}

pub fn reticulum_status_json() -> String {
    let g = state().lock();
    serde_json::json!({
        "running": g.running,
        "bound_addr": g.bound_addr,
        "tcp_peers_connected": g.tcp_peers_connected,
        "packets_rx": g.packets_rx,
        "packets_tx": g.packets_tx,
    })
    .to_string()
}

pub fn reticulum_stop() {
    let tx = state().lock().cmd_tx.take();
    if let Some(sender) = tx {
        let _ = sender.send(ControlMsg::Stop);
    }
    state().lock().running = false;
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hdlc_roundtrips_special_bytes_and_packet_header() {
        let payload = vec![0x01, HDLC_FLAG, 0x42, HDLC_ESC, 0x99, HDLC_FLAG];
        let dest = reticulum_destination_hash("whinechat", "mesh", b"alice-pubkey");
        let pkt = encode_reticulum_packet(dest, 2, &payload);
        let framed = hdlc_encode(&pkt);
        assert_eq!(framed[0], HDLC_FLAG);
        assert_eq!(*framed.last().unwrap(), HDLC_FLAG);
        let unframed = hdlc_decode(&framed).unwrap();
        let (dec_dest, dec_hops, dec_payload) = decode_reticulum_packet(&unframed).unwrap();
        assert_eq!(dec_dest, dest);
        assert_eq!(dec_hops, 2);
        assert_eq!(dec_payload, payload);
    }

    #[tokio::test]
    async fn reticulum_udp_loopback_delivers_packet() {
        let receiver = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let recv_addr = receiver.local_addr().unwrap().to_string();
        let _bound = reticulum_start(0, vec![]).unwrap();
        let dest = hex::encode([0xABu8; 16]);
        assert!(reticulum_send(&dest, b"rns-hello", Some(&recv_addr)));

        let mut buf = [0u8; 512];
        let (n, _) = tokio::time::timeout(std::time::Duration::from_secs(2), receiver.recv_from(&mut buf))
            .await
            .unwrap()
            .unwrap();
        let (dec_dest, _hops, dec_payload) = decode_reticulum_packet(&buf[..n]).unwrap();
        assert_eq!(dec_dest, [0xABu8; 16]);
        assert_eq!(dec_payload, b"rns-hello");
        reticulum_stop();
    }

    #[tokio::test]
    async fn reticulum_announce_roundtrip_on_localhost() {
        let bound = reticulum_start(0, vec![]).unwrap();
        let dest = [0xCDu8; 16];
        let pkt = encode_reticulum_announce(dest, 1, b"4001:Alice");
        let (flags, dec_dest, dec_hops, app) = decode_reticulum_packet_with_flags(&pkt).unwrap();
        assert_eq!(flags & 0x03, PACKET_TYPE_ANNOUNCE);
        assert_eq!(dec_dest, dest);
        assert_eq!(dec_hops, 1);
        assert_eq!(app, b"4001:Alice");

        let sender = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        sender.send_to(&pkt, &bound).await.unwrap();
        tokio::time::sleep(std::time::Duration::from_millis(80)).await;
        let polled: Vec<serde_json::Value> = serde_json::from_str(&reticulum_poll_json()).unwrap();
        assert!(!polled.is_empty());
        let payload_bytes = hex::decode(polled[0]["payload_hex"].as_str().unwrap()).unwrap();
        let ann: serde_json::Value = serde_json::from_slice(&payload_bytes).unwrap();
        assert_eq!(ann["type"], "rns_announce");
        assert_eq!(ann["app_data"], "4001:Alice");
        reticulum_stop();
    }
}
