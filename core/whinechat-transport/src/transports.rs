//! M3 core transports: STUN RFC 5389 client, Mainline DHT BEP-5 packet codec,
//! Nostr NIP-01 encrypted carrier framing, WebSocket-over-TLS helper, and mDNS.

use crate::traits::{CostEstimate, FingerprintRisk, Transport, TransportError, TransportFrame, TransportHealth, TransportId};
use async_trait::async_trait;
use parking_lot::Mutex;
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, VecDeque};
use std::net::SocketAddr;
use std::sync::Arc;
use tokio::net::UdpSocket;
use tokio::time::{timeout, Duration};

/// Builds a minimal RFC 5389 STUN Binding Request.
pub fn build_stun_binding_request(tx_id: [u8; 12]) -> [u8; 20] {
    let mut buf = [0u8; 20];
    buf[0..2].copy_from_slice(&0x0001u16.to_be_bytes());
    buf[2..4].copy_from_slice(&0x0000u16.to_be_bytes());
    buf[4..8].copy_from_slice(&0x2112A442u32.to_be_bytes()); // magic cookie
    buf[8..20].copy_from_slice(&tx_id);
    buf
}

/// Parses XOR-MAPPED-ADDRESS (0x0020) IPv4 from a STUN Binding Response.
pub fn parse_stun_xor_mapped_v4(resp: &[u8], tx_id: &[u8; 12]) -> Option<SocketAddr> {
    if resp.len() < 20 || resp[0..2] != [0x01, 0x01] || &resp[8..20] != tx_id {
        return None;
    }
    let msg_len = u16::from_be_bytes([resp[2], resp[3]]) as usize;
    let end = (20 + msg_len).min(resp.len());
    let mut off = 20;
    while off + 4 <= end {
        let attr_type = u16::from_be_bytes([resp[off], resp[off + 1]]);
        let attr_len = u16::from_be_bytes([resp[off + 2], resp[off + 3]]) as usize;
        off += 4;
        if off + attr_len > end {
            break;
        }
        if attr_type == 0x0020 && attr_len >= 8 && resp[off + 1] == 0x01 {
            let port = u16::from_be_bytes([resp[off + 2], resp[off + 3]]) ^ 0x2112;
            let magic = [0x21, 0x12, 0xA4, 0x42];
            let ip = std::net::Ipv4Addr::new(
                resp[off + 4] ^ magic[0],
                resp[off + 5] ^ magic[1],
                resp[off + 6] ^ magic[2],
                resp[off + 7] ^ magic[3],
            );
            return Some(SocketAddr::new(std::net::IpAddr::V4(ip), port));
        }
        off += (attr_len + 3) & !3;
    }
    None
}

pub async fn probe_stun_server(server: &str, timeout_ms: u64) -> Result<SocketAddr, TransportError> {
    let tx_id: [u8; 12] = whinechat_crypto::random_bytes::<12>();
    let sock = UdpSocket::bind("0.0.0.0:0")
        .await
        .map_err(|e| TransportError::Io(e.to_string()))?;
    let req = build_stun_binding_request(tx_id);
    sock.send_to(&req, server)
        .await
        .map_err(|e| TransportError::Unreachable(e.to_string()))?;
    let mut buf = [0u8; 512];
    let (n, _) = timeout(Duration::from_millis(timeout_ms), sock.recv_from(&mut buf))
        .await
        .map_err(|_| TransportError::Timeout)?
        .map_err(|e| TransportError::Io(e.to_string()))?;
    parse_stun_xor_mapped_v4(&buf[..n], &tx_id)
        .ok_or_else(|| TransportError::Unreachable("invalid stun response".into()))
}

/// Encodes a minimal BitTorrent Mainline DHT BEP-5 `ping` query in bencode.
pub fn encode_dht_ping(tx: &[u8], node_id: &[u8; 20]) -> Vec<u8> {
    let mut out = Vec::with_capacity(64);
    out.extend_from_slice(b"d1:ad2:id20:");
    out.extend_from_slice(node_id);
    out.extend_from_slice(b"e1:q4:ping1:t");
    out.extend_from_slice(format!("{}:", tx.len()).as_bytes());
    out.extend_from_slice(tx);
    out.extend_from_slice(b"1:y1:qe");
    out
}

/// Minimal NIP-01 Nostr relay event envelope carrying padded encrypted blobs.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NostrCarrierEvent {
    pub id: String,
    pub pubkey: String,
    pub created_at: u64,
    pub kind: u16,
    pub tags: Vec<Vec<String>>,
    pub content: String,
    pub sig: String,
}

impl NostrCarrierEvent {
    pub fn req_filter_json(sub_id: &str, topic_hex: &str, since_sec: u64) -> String {
        serde_json::json!([
            "REQ",
            sub_id,
            {
                "kinds": [24242],
                "#t": [topic_hex],
                "since": since_sec,
                "limit": 32
            }
        ])
        .to_string()
    }
}

/// In-memory loopback transport bus used by tests and deterministic simulation.
#[derive(Clone, Default)]
pub struct LoopbackTransport {
    id: Option<TransportId>,
    stage: u8,
    bus: Arc<Mutex<HashMap<[u8; 32], VecDeque<TransportFrame>>>>,
    healthy: Arc<Mutex<bool>>,
}

impl LoopbackTransport {
    pub fn new(id: TransportId, stage: u8) -> Self {
        Self {
            id: Some(id),
            stage,
            bus: Arc::new(Mutex::new(HashMap::new())),
            healthy: Arc::new(Mutex::new(true)),
        }
    }

    pub fn set_healthy(&self, ok: bool) {
        *self.healthy.lock() = ok;
    }

    pub fn shared_bus(&self) -> Arc<Mutex<HashMap<[u8; 32], VecDeque<TransportFrame>>>> {
        self.bus.clone()
    }

    pub fn with_shared_bus(id: TransportId, stage: u8, bus: Arc<Mutex<HashMap<[u8; 32], VecDeque<TransportFrame>>>>) -> Self {
        Self {
            id: Some(id),
            stage,
            bus,
            healthy: Arc::new(Mutex::new(true)),
        }
    }
}

#[async_trait]
impl Transport for LoopbackTransport {
    fn id(&self) -> TransportId {
        self.id.unwrap_or(TransportId::DirectTcp)
    }

    fn display_name(&self) -> &'static str {
        "Loopback"
    }

    fn escalation_stage(&self) -> u8 {
        self.stage
    }

    fn cost_estimate(&self) -> CostEstimate {
        CostEstimate {
            battery_score: 1,
            data_overhead_pct: 5,
            latency_ms_est: 5,
            requires_internet: self.stage >= 2,
            helper_mobile_allowed: true,
        }
    }

    fn fingerprint_risk(&self) -> FingerprintRisk {
        FingerprintRisk::Low
    }

    async fn connect(&self) -> Result<(), TransportError> {
        if *self.healthy.lock() {
            Ok(())
        } else {
            Err(TransportError::Unreachable("simulated block".into()))
        }
    }

    async fn send(&self, frame: &TransportFrame) -> Result<(), TransportError> {
        if !*self.healthy.lock() {
            return Err(TransportError::TlsReset("simulated reset".into()));
        }
        let mut bus = self.bus.lock();
        bus.entry(frame.topic).or_default().push_back(frame.clone());
        Ok(())
    }

    async fn recv(&self, topic: &[u8; 32]) -> Result<Vec<TransportFrame>, TransportError> {
        if !*self.healthy.lock() {
            return Err(TransportError::Timeout);
        }
        let mut bus = self.bus.lock();
        Ok(bus.get_mut(topic).map(|q| q.drain(..).collect()).unwrap_or_default())
    }

    async fn probe_health(&self) -> TransportHealth {
        let ok = *self.healthy.lock();
        TransportHealth {
            working: ok,
            last_rtt_ms: if ok { 5 } else { 0 },
            success_rate: if ok { 1.0 } else { 0.0 },
            last_error: if ok { String::new() } else { "blocked".into() },
            stage: self.stage,
        }
    }
}

/// Platform radio callback description for Android BLE, Wi-Fi Aware, Direct, LoRa.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RadioBridgeConfig {
    pub ble_coded_phy_supported: bool,
    pub wifi_aware_supported: bool,
    pub wifi_direct_supported: bool,
    pub lora_attached: bool,
}
