//! Pure-Rust WebRTC DataChannel transport powered by `str0m 0.26.0` (sans-I/O
//! ICE + DTLS + SCTP using pure-Rust `rust-crypto` — zero C `libwebrtc` or
//! OpenSSL).

use parking_lot::Mutex;
use std::collections::{HashMap, VecDeque};
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::{Arc, OnceLock};
use std::time::Instant;
use str0m::channel::ChannelId;
use str0m::change::SdpAnswer;
use str0m::change::SdpOffer;
use str0m::net::{Protocol, Receive};
use str0m::{Candidate, Event, Input, Output, Rtc};
use tokio::net::UdpSocket;
use tokio::sync::mpsc;

enum PeerCmd {
    ApplyAnswer(String),
    AddCandidate(String),
    SendText(String),
    Close,
}

struct PeerHandle {
    tx: mpsc::UnboundedSender<PeerCmd>,
    connected: bool,
    channel_open: bool,
}

#[derive(Default)]
struct WebRtcState {
    peers: HashMap<String, PeerHandle>,
    inbox: VecDeque<(String, String)>, // (peer_id, text)
}

fn state() -> &'static Arc<Mutex<WebRtcState>> {
    static STATE: OnceLock<Arc<Mutex<WebRtcState>>> = OnceLock::new();
    STATE.get_or_init(|| Arc::new(Mutex::new(WebRtcState::default())))
}

fn shared_rt() -> &'static tokio::runtime::Runtime {
    static RT: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
    RT.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .thread_name("wc-str0m-rtc")
            .build()
            .expect("str0m tokio runtime")
    })
}

fn bind_udp(advertised_ip: Option<&str>) -> Result<(UdpSocket, SocketAddr), String> {
    let bind_ip = match advertised_ip {
        Some("127.0.0.1") => IpAddr::V4(Ipv4Addr::LOCALHOST),
        _ => IpAddr::V4(Ipv4Addr::UNSPECIFIED),
    };
    let std_sock = std::net::UdpSocket::bind(SocketAddr::new(bind_ip, 0))
        .map_err(|e| format!("webrtc udp bind failed: {e}"))?;
    std_sock
        .set_nonblocking(true)
        .map_err(|e| format!("webrtc set_nonblocking failed: {e}"))?;
    let local_port = std_sock.local_addr().map(|a| a.port()).unwrap_or(0);
    let cand_ip = advertised_ip
        .and_then(|s| s.parse::<IpAddr>().ok())
        .unwrap_or(IpAddr::V4(Ipv4Addr::LOCALHOST));
    let cand_addr = SocketAddr::new(cand_ip, local_port);
    let sock = UdpSocket::from_std(std_sock).map_err(|e| format!("webrtc tokio udp: {e}"))?;
    Ok((sock, cand_addr))
}

fn spawn_peer_pump(
    peer_id: String,
    mut rtc: Rtc,
    sock: UdpSocket,
    initial_channel: Option<ChannelId>,
    mut pending_offer: Option<str0m::change::SdpPendingOffer>,
    cmd_rx: mpsc::UnboundedReceiver<PeerCmd>,
) {
    let st = Arc::clone(state());
    shared_rt().spawn(async move {
        let mut cmd_rx = cmd_rx;
        let mut chan_id: Option<ChannelId> = initial_channel;
        let mut buf = vec![0u8; 2048];
        let mut pending_tx: VecDeque<String> = VecDeque::new();

        loop {
            let timeout_at = loop {
                match rtc.poll_output() {
                    Ok(Output::Timeout(t)) => break t,
                    Ok(Output::Transmit(tx)) => {
                        let _ = sock.send_to(&tx.contents, tx.destination).await;
                    }
                    Ok(Output::Event(ev)) => match ev {
                        Event::Connected => {
                            if let Some(p) = st.lock().peers.get_mut(&peer_id) {
                                p.connected = true;
                            }
                        }
                        Event::ChannelOpen(cid, _label) => {
                            chan_id = Some(cid);
                            if let Some(p) = st.lock().peers.get_mut(&peer_id) {
                                p.channel_open = true;
                            }
                            while let Some(msg) = pending_tx.pop_front() {
                                if let Some(mut ch) = rtc.channel(cid) {
                                    let _ = ch.write(false, msg.as_bytes());
                                }
                            }
                        }
                        Event::ChannelData(data) => {
                            if let Ok(text) = String::from_utf8(data.data) {
                                let mut g = st.lock();
                                if g.inbox.len() >= 128 {
                                    g.inbox.pop_front();
                                }
                                g.inbox.push_back((peer_id.clone(), text));
                            }
                        }
                        Event::ChannelClose(_) => {
                            if let Some(p) = st.lock().peers.get_mut(&peer_id) {
                                p.channel_open = false;
                            }
                        }
                        _ => {}
                    },
                    Err(_) => {
                        st.lock().peers.remove(&peer_id);
                        return;
                    }
                }
            };

            let now = Instant::now();
            let wait = timeout_at.saturating_duration_since(now);
            tokio::select! {
                _ = tokio::time::sleep(wait) => {
                    let _ = rtc.handle_input(Input::Timeout(Instant::now()));
                }
                recv = sock.recv_from(&mut buf) => {
                    if let Ok((n, src)) = recv {
                        if let Ok(dst) = sock.local_addr() {
                            if let Ok(contents) = buf[..n].try_into() {
                                let _ = rtc.handle_input(Input::Receive(
                                    Instant::now(),
                                    Receive {
                                        proto: Protocol::Udp,
                                        source: src,
                                        destination: dst,
                                        contents,
                                    },
                                ));
                            }
                        }
                    }
                }
                cmd = cmd_rx.recv() => {
                    match cmd {
                        Some(PeerCmd::ApplyAnswer(sdp)) => {
                            if let (Some(pending), Ok(answer)) = (pending_offer.take(), SdpAnswer::from_sdp_string(&sdp)) {
                                let _ = rtc.sdp_api().accept_answer(pending, answer);
                            }
                        }
                        Some(PeerCmd::AddCandidate(cand_sdp)) => {
                            if let Ok(cand) = Candidate::from_sdp_string(cand_sdp.trim()) {
                                rtc.add_remote_candidate(cand);
                            }
                        }
                        Some(PeerCmd::SendText(text)) => {
                            if let Some(cid) = chan_id {
                                let open = st.lock().peers.get(&peer_id).map(|p| p.channel_open).unwrap_or(false);
                                if open {
                                    if let Some(mut ch) = rtc.channel(cid) {
                                        let _ = ch.write(false, text.as_bytes());
                                    }
                                } else {
                                    pending_tx.push_back(text);
                                }
                            } else {
                                pending_tx.push_back(text);
                            }
                        }
                        Some(PeerCmd::Close) | None => break,
                    }
                }
            }
            if !rtc.is_alive() {
                break;
            }
        }
        st.lock().peers.remove(&peer_id);
    });
}

/// Creates a WebRTC SDP offer and starts the local UDP session pump.
pub fn webrtc_create_offer(peer_id: &str, advertised_ip: Option<&str>) -> Result<String, String> {
    let _guard = shared_rt().enter();
    let (sock, cand_addr) = bind_udp(advertised_ip)?;
    let mut rtc = Rtc::new(Instant::now());
    let candidate = Candidate::host(cand_addr, "udp")
        .map_err(|e| format!("webrtc candidate error: {e}"))?;
    rtc.add_local_candidate(candidate);

    let mut changes = rtc.sdp_api();
    let cid = changes.add_channel("whinechat".to_string());
    let (offer, pending) = changes
        .apply()
        .ok_or_else(|| "webrtc offer produced no SDP".to_string())?;
    let offer_sdp = offer.to_sdp_string();

    let (tx, rx) = mpsc::unbounded_channel();
    state().lock().peers.insert(
        peer_id.to_string(),
        PeerHandle {
            tx,
            connected: false,
            channel_open: false,
        },
    );
    spawn_peer_pump(peer_id.to_string(), rtc, sock, Some(cid), Some(pending), rx);
    Ok(offer_sdp)
}

/// Accepts a remote SDP offer, starts the local UDP pump, and returns the SDP answer.
pub fn webrtc_accept_offer(
    peer_id: &str,
    offer_sdp: &str,
    advertised_ip: Option<&str>,
) -> Result<String, String> {
    let _guard = shared_rt().enter();
    let (sock, cand_addr) = bind_udp(advertised_ip)?;
    let mut rtc = Rtc::new(Instant::now());
    let candidate = Candidate::host(cand_addr, "udp")
        .map_err(|e| format!("webrtc candidate error: {e}"))?;
    rtc.add_local_candidate(candidate);

    let offer = SdpOffer::from_sdp_string(offer_sdp)
        .map_err(|e| format!("invalid webrtc offer SDP: {e}"))?;
    let answer = rtc
        .sdp_api()
        .accept_offer(offer)
        .map_err(|e| format!("webrtc accept_offer failed: {e}"))?;
    let answer_sdp = answer.to_sdp_string();

    let (tx, rx) = mpsc::unbounded_channel();
    state().lock().peers.insert(
        peer_id.to_string(),
        PeerHandle {
            tx,
            connected: false,
            channel_open: false,
        },
    );
    spawn_peer_pump(peer_id.to_string(), rtc, sock, None, None, rx);
    Ok(answer_sdp)
}

pub fn webrtc_accept_answer(peer_id: &str, answer_sdp: &str) -> Result<(), String> {
    let tx = state()
        .lock()
        .peers
        .get(peer_id)
        .map(|p| p.tx.clone())
        .ok_or_else(|| "webrtc peer session not found".to_string())?;
    tx.send(PeerCmd::ApplyAnswer(answer_sdp.to_string()))
        .map_err(|_| "webrtc session closed".to_string())
}

/// Adds a trickle-ICE remote candidate SDP attribute line to an active session.
pub fn webrtc_add_remote_candidate(peer_id: &str, candidate_sdp: &str) -> Result<(), String> {
    let tx = state()
        .lock()
        .peers
        .get(peer_id)
        .map(|p| p.tx.clone())
        .ok_or_else(|| "webrtc peer session not found".to_string())?;
    tx.send(PeerCmd::AddCandidate(candidate_sdp.to_string()))
        .map_err(|_| "webrtc session closed".to_string())
}

pub fn webrtc_send_text(peer_id: &str, payload: &str) -> bool {
    let tx = state().lock().peers.get(peer_id).map(|p| p.tx.clone());
    match tx {
        Some(sender) => sender.send(PeerCmd::SendText(payload.to_string())).is_ok(),
        None => false,
    }
}

pub fn webrtc_poll_messages_json() -> String {
    let mut g = state().lock();
    let arr: Vec<serde_json::Value> = g
        .inbox
        .drain(..)
        .map(|(peer, text)| serde_json::json!({ "peer": peer, "text": text }))
        .collect();
    serde_json::to_string(&arr).unwrap_or_else(|_| "[]".to_string())
}

pub fn webrtc_status_json() -> String {
    let g = state().lock();
    let active = g.peers.len();
    let open = g.peers.values().filter(|p| p.channel_open).count();
    serde_json::json!({
        "active_sessions": active,
        "open_channels": open,
    })
    .to_string()
}

pub fn webrtc_close(peer_id: &str) {
    if let Some(p) = state().lock().peers.remove(peer_id) {
        let _ = p.tx.send(PeerCmd::Close);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn str0m_webrtc_datachannel_roundtrip_localhost() {
        let offer = webrtc_create_offer("peer-b", Some("127.0.0.1")).expect("offer");
        let answer = webrtc_accept_offer("peer-a", &offer, Some("127.0.0.1")).expect("answer");
        webrtc_accept_answer("peer-b", &answer).expect("accept answer");

        let mut opened = false;
        for _ in 0..80 {
            let st: serde_json::Value = serde_json::from_str(&webrtc_status_json()).unwrap();
            if st["open_channels"].as_u64().unwrap_or(0) >= 2 {
                opened = true;
                break;
            }
            std::thread::sleep(std::time::Duration::from_millis(50));
        }
        assert!(opened, "WebRTC data channel did not open on localhost");
        assert!(webrtc_send_text("peer-b", "hello-webrtc-str0m"));

        let mut received = String::new();
        for _ in 0..60 {
            let polled: serde_json::Value =
                serde_json::from_str(&webrtc_poll_messages_json()).unwrap();
            if let Some(arr) = polled.as_array() {
                if let Some(item) = arr.first() {
                    received = item["text"].as_str().unwrap_or("").to_string();
                    break;
                }
            }
            std::thread::sleep(std::time::Duration::from_millis(40));
        }
        assert_eq!(received, "hello-webrtc-str0m");
        webrtc_close("peer-a");
        webrtc_close("peer-b");
    }
}
