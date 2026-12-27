//! BEP-14 Local Service Discovery (LSD) over UDP multicast `239.192.152.143:6771`
//! and BEP-11 Peer Exchange (PEX) compact 6-byte IPv4+port encoding/decoding.

use parking_lot::Mutex;
use std::collections::VecDeque;
use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4};
use std::sync::{Arc, OnceLock};
use tokio::net::UdpSocket;
use tokio::sync::mpsc;

pub const LSD_MULTICAST_V4: Ipv4Addr = Ipv4Addr::new(239, 192, 152, 143);
pub const LSD_PORT: u16 = 6771;
const MAX_DISCOVERED_QUEUE: usize = 64;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LsdAnnouncement {
    pub host: String,
    pub port: u16,
    pub infohash: String,
    pub cookie: String,
}

/// Encodes a standard BEP-14 `BT-SEARCH * HTTP/1.1` multicast announcement.
pub fn encode_lsd_announce(port: u16, infohash_hex: &str, cookie: &str) -> Vec<u8> {
    let ih = infohash_hex.trim().to_ascii_lowercase();
    let ih40 = if ih.len() >= 40 {
        &ih[..40]
    } else {
        ih.as_str()
    };
    format!(
        "BT-SEARCH * HTTP/1.1\r\nHost: 239.192.152.143:6771\r\nPort: {port}\r\nInfohash: {ih40}\r\ncookie: {cookie}\r\n\r\n"
    )
    .into_bytes()
}

/// Parses a BEP-14 `BT-SEARCH` message received from `sender_ip`.
pub fn parse_lsd_announce(raw: &[u8], sender_ip: &str) -> Option<LsdAnnouncement> {
    let text = std::str::from_utf8(raw).ok()?;
    if !text.starts_with("BT-SEARCH * HTTP/1.1") {
        return None;
    }
    let mut port: Option<u16> = None;
    let mut infohash: Option<String> = None;
    let mut cookie = String::new();
    for line in text.lines().skip(1) {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            break;
        }
        let Some((k, v)) = trimmed.split_once(':') else {
            continue;
        };
        match k.trim().to_ascii_lowercase().as_str() {
            "port" => port = v.trim().parse::<u16>().ok().filter(|p| *p > 0),
            "infohash" => {
                let h = v.trim().to_ascii_lowercase();
                if h.len() >= 16 && h.chars().all(|c| c.is_ascii_hexdigit()) {
                    infohash = Some(h);
                }
            }
            "cookie" => cookie = v.trim().to_string(),
            _ => {}
        }
    }
    Some(LsdAnnouncement {
        host: sender_ip.to_string(),
        port: port?,
        infohash: infohash?,
        cookie,
    })
}

/// Encodes IPv4 `host:port` endpoints into a BEP-11 compact PEX bencode dict:
/// `d5:added<N>:<6N bytes>7:dropped<M>:<6M bytes>e`.
pub fn pex_encode_compact(added: &[(Ipv4Addr, u16)], dropped: &[(Ipv4Addr, u16)]) -> Vec<u8> {
    let mut a_bytes = Vec::with_capacity(added.len() * 6);
    for (ip, port) in added {
        a_bytes.extend_from_slice(&ip.octets());
        a_bytes.extend_from_slice(&port.to_be_bytes());
    }
    let mut d_bytes = Vec::with_capacity(dropped.len() * 6);
    for (ip, port) in dropped {
        d_bytes.extend_from_slice(&ip.octets());
        d_bytes.extend_from_slice(&port.to_be_bytes());
    }
    let mut out = Vec::with_capacity(32 + a_bytes.len() + d_bytes.len());
    out.extend_from_slice(format!("d5:added{}:", a_bytes.len()).as_bytes());
    out.extend_from_slice(&a_bytes);
    out.extend_from_slice(format!("7:dropped{}:", d_bytes.len()).as_bytes());
    out.extend_from_slice(&d_bytes);
    out.push(b'e');
    out
}

fn read_bencode_bytes_after(data: &[u8], marker: &[u8]) -> Vec<u8> {
    let Some(pos) = data.windows(marker.len()).position(|w| w == marker) else {
        return Vec::new();
    };
    let mut i = pos + marker.len();
    let mut len: usize = 0;
    let mut saw_digit = false;
    while i < data.len() && data[i].is_ascii_digit() {
        len = len.saturating_mul(10).saturating_add((data[i] - b'0') as usize);
        saw_digit = true;
        i += 1;
    }
    if !saw_digit || i >= data.len() || data[i] != b':' {
        return Vec::new();
    }
    let start = i + 1;
    let end = start.saturating_add(len).min(data.len());
    data[start..end].to_vec()
}

fn decode_compact_v4_list(raw: &[u8]) -> Vec<(Ipv4Addr, u16)> {
    raw.as_chunks::<6>()
        .0
        .iter()
        .filter_map(|c| {
            let ip = Ipv4Addr::new(c[0], c[1], c[2], c[3]);
            let port = u16::from_be_bytes([c[4], c[5]]);
            if port > 0 && !ip.is_unspecified() {
                Some((ip, port))
            } else {
                None
            }
        })
        .collect()
}

/// Decodes a BEP-11 compact PEX bencode dict into `(added, dropped)`.
#[allow(clippy::type_complexity)]
pub fn pex_decode_compact(data: &[u8]) -> (Vec<(Ipv4Addr, u16)>, Vec<(Ipv4Addr, u16)>) {
    let added = decode_compact_v4_list(&read_bencode_bytes_after(data, b"5:added"));
    let dropped = decode_compact_v4_list(&read_bencode_bytes_after(data, b"7:dropped"));
    (added, dropped)
}

enum LsdCmd {
    Announce { infohash_hex: String, target: Option<SocketAddr> },
    Stop,
}

#[derive(Default)]
struct LsdState {
    running: bool,
    local_port: u16,
    cookie: String,
    discovered: VecDeque<LsdAnnouncement>,
    cmd_tx: Option<mpsc::UnboundedSender<LsdCmd>>,
}

fn state() -> &'static Arc<Mutex<LsdState>> {
    static STATE: OnceLock<Arc<Mutex<LsdState>>> = OnceLock::new();
    STATE.get_or_init(|| Arc::new(Mutex::new(LsdState::default())))
}

fn shared_rt() -> &'static tokio::runtime::Runtime {
    static RT: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
    RT.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(1)
            .enable_all()
            .thread_name("wc-lsd")
            .build()
            .expect("lsd tokio runtime")
    })
}

/// Starts BEP-14 multicast LSD listener on `bind_port` (use `LSD_PORT` in
/// production or `0` in tests), advertising our TCP `service_port`.
pub fn lsd_start_on_port(bind_port: u16, service_port: u16, cookie: &str) -> Result<u16, String> {
    lsd_stop();
    let st = Arc::clone(state());
    let (ready_tx, ready_rx) = std::sync::mpsc::sync_channel::<Result<u16, String>>(1);
    let (cmd_tx, mut cmd_rx) = mpsc::unbounded_channel::<LsdCmd>();
    let my_cookie = cookie.trim().to_string();
    let cookie_loop = my_cookie.clone();
    let st_task = Arc::clone(&st);

    shared_rt().spawn(async move {
        let std_sock = match socket2::Socket::new(
            socket2::Domain::IPV4,
            socket2::Type::DGRAM,
            Some(socket2::Protocol::UDP),
        ) {
            Ok(s) => s,
            Err(e) => {
                let _ = ready_tx.send(Err(format!("lsd socket failed: {e}")));
                return;
            }
        };
        let _ = std_sock.set_reuse_address(true);
        let _ = std_sock.set_nonblocking(true);
        let bind_addr = SocketAddrV4::new(Ipv4Addr::UNSPECIFIED, bind_port);
        if let Err(e) = std_sock.bind(&bind_addr.into()) {
            let _ = ready_tx.send(Err(format!("lsd bind failed: {e}")));
            return;
        }
        let sock = match UdpSocket::from_std(std_sock.into()) {
            Ok(s) => s,
            Err(e) => {
                let _ = ready_tx.send(Err(format!("lsd tokio udp failed: {e}")));
                return;
            }
        };
        if bind_port == LSD_PORT {
            let _ = sock.join_multicast_v4(LSD_MULTICAST_V4, Ipv4Addr::UNSPECIFIED);
            let _ = sock.set_multicast_loop_v4(false);
        }
        let actual_port = sock.local_addr().map(|a| a.port()).unwrap_or(bind_port);
        {
            let mut g = st_task.lock();
            g.running = true;
            g.local_port = service_port;
            g.cookie = cookie_loop.clone();
            g.cmd_tx = Some(cmd_tx);
        }
        let _ = ready_tx.send(Ok(actual_port));

        let mut buf = [0u8; 1024];
        loop {
            tokio::select! {
                recv = sock.recv_from(&mut buf) => {
                    if let Ok((n, from)) = recv {
                        if let Some(ann) = parse_lsd_announce(&buf[..n], &from.ip().to_string()) {
                            if !cookie_loop.is_empty() && ann.cookie == cookie_loop {
                                continue;
                            }
                            let mut g = st_task.lock();
                            if g.discovered.len() >= MAX_DISCOVERED_QUEUE {
                                g.discovered.pop_front();
                            }
                            g.discovered.push_back(ann);
                        }
                    }
                }
                cmd = cmd_rx.recv() => {
                    match cmd {
                        Some(LsdCmd::Announce { infohash_hex, target }) => {
                            let pkt = encode_lsd_announce(service_port, &infohash_hex, &cookie_loop);
                            let dest = target.unwrap_or_else(|| SocketAddr::V4(SocketAddrV4::new(LSD_MULTICAST_V4, LSD_PORT)));
                            let _ = sock.send_to(&pkt, dest).await;
                        }
                        Some(LsdCmd::Stop) | None => break,
                    }
                }
            }
        }
        let mut g = st_task.lock();
        g.running = false;
        g.cmd_tx = None;
    });

    ready_rx
        .recv_timeout(std::time::Duration::from_secs(3))
        .map_err(|_| "lsd startup timeout".to_string())?
}

pub fn lsd_start(service_port: u16, cookie: &str) -> Result<u16, String> {
    lsd_start_on_port(LSD_PORT, service_port, cookie)
}

pub fn lsd_announce_topic(infohash_hex: &str, target_addr: Option<&str>) -> bool {
    let target = target_addr.and_then(|s| s.parse::<SocketAddr>().ok());
    let tx = state().lock().cmd_tx.clone();
    match tx {
        Some(sender) => sender
            .send(LsdCmd::Announce {
                infohash_hex: infohash_hex.to_string(),
                target,
            })
            .is_ok(),
        None => false,
    }
}

pub fn lsd_poll_peers_json() -> String {
    let mut g = state().lock();
    let arr: Vec<serde_json::Value> = g
        .discovered
        .drain(..)
        .map(|a| {
            serde_json::json!({
                "host": a.host,
                "port": a.port,
                "infohash": a.infohash,
            })
        })
        .collect();
    serde_json::to_string(&arr).unwrap_or_else(|_| "[]".to_string())
}

pub fn lsd_stop() {
    let tx = state().lock().cmd_tx.take();
    if let Some(sender) = tx {
        let _ = sender.send(LsdCmd::Stop);
    }
    state().lock().running = false;
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bep14_lsd_encode_and_parse_roundtrip() {
        let ih = "ab".repeat(20);
        let raw = encode_lsd_announce(4001, &ih, "wc-cookie-1");
        let parsed = parse_lsd_announce(&raw, "192.168.1.25").expect("valid BT-SEARCH");
        assert_eq!(parsed.host, "192.168.1.25");
        assert_eq!(parsed.port, 4001);
        assert_eq!(parsed.infohash, ih);
        assert_eq!(parsed.cookie, "wc-cookie-1");
    }

    #[test]
    fn bep11_pex_compact_roundtrip() {
        let added = vec![
            (Ipv4Addr::new(192, 168, 1, 10), 4001),
            (Ipv4Addr::new(10, 0, 0, 5), 6881),
        ];
        let dropped = vec![(Ipv4Addr::new(172, 16, 0, 2), 4002)];
        let encoded = pex_encode_compact(&added, &dropped);
        let (dec_add, dec_drop) = pex_decode_compact(&encoded);
        assert_eq!(dec_add, added);
        assert_eq!(dec_drop, dropped);
    }

    #[test]
    fn lsd_udp_loopback_discovers_peer() {
        let port = lsd_start_on_port(0, 4009, "listener-cookie").expect("lsd bound");
        let ih = "cd".repeat(20);
        let raw = encode_lsd_announce(4010, &ih, "sender-cookie");
        let sender = std::net::UdpSocket::bind("127.0.0.1:0").unwrap();
        sender.send_to(&raw, format!("127.0.0.1:{port}")).unwrap();

        let mut found = false;
        for _ in 0..30 {
            let arr: serde_json::Value = serde_json::from_str(&lsd_poll_peers_json()).unwrap();
            if let Some(first) = arr.as_array().and_then(|a| a.first()) {
                assert_eq!(first["port"], 4010);
                assert_eq!(first["infohash"], ih);
                found = true;
                break;
            }
            std::thread::sleep(std::time::Duration::from_millis(30));
        }
        lsd_stop();
        assert!(found, "LSD listener did not capture loopback announce");
    }
}
