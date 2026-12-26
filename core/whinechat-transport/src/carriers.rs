//! Additional M6 carrier codecs: pure-Rust MQTT 3.1.1 framing, RFC 8484 DoH
//! wire query builder, DNS TXT chunk codec, Tor PT bridge parsing, I2P SAM
//! greeting, LoRa Meshtastic packet framing, animated multi-frame QR chunker,
//! and FSK audio byte framing.

use serde::{Deserialize, Serialize};

/// Encodes a minimal anonymous MQTT 3.1.1 CONNECT packet (no username/password).
pub fn encode_mqtt_connect(client_id: &str, keepalive_sec: u16) -> Vec<u8> {
    let mut vh = Vec::new();
    // Protocol Name "MQTT" + level 4 (3.1.1) + clean session flag 0x02
    vh.extend_from_slice(&[0x00, 0x04, b'M', b'Q', b'T', b'T', 0x04, 0x02]);
    vh.extend_from_slice(&keepalive_sec.to_be_bytes());
    let mut payload = Vec::new();
    let cid = client_id.as_bytes();
    payload.extend_from_slice(&(cid.len() as u16).to_be_bytes());
    payload.extend_from_slice(cid);

    let rem_len = vh.len() + payload.len();
    let mut out = Vec::with_capacity(2 + rem_len);
    out.push(0x10); // CONNECT
    encode_mqtt_varint(rem_len, &mut out);
    out.extend_from_slice(&vh);
    out.extend_from_slice(&payload);
    out
}

/// Encodes an anonymous MQTT 3.1.1 QoS-0 PUBLISH packet.
pub fn encode_mqtt_publish(topic: &str, body: &[u8]) -> Vec<u8> {
    let tb = topic.as_bytes();
    let rem_len = 2 + tb.len() + body.len();
    let mut out = Vec::with_capacity(5 + rem_len);
    out.push(0x30); // PUBLISH QoS 0
    encode_mqtt_varint(rem_len, &mut out);
    out.extend_from_slice(&(tb.len() as u16).to_be_bytes());
    out.extend_from_slice(tb);
    out.extend_from_slice(body);
    out
}

fn encode_mqtt_varint(mut x: usize, out: &mut Vec<u8>) {
    loop {
        let mut encoded = (x % 128) as u8;
        x /= 128;
        if x > 0 {
            encoded |= 0x80;
        }
        out.push(encoded);
        if x == 0 {
            break;
        }
    }
}

/// Encodes a minimal DNS TXT query (RFC 1035 / RFC 8484 DoH wire body).
pub fn encode_dns_txt_query(tx_id: u16, domain: &str) -> Vec<u8> {
    let mut pkt = Vec::with_capacity(64);
    pkt.extend_from_slice(&tx_id.to_be_bytes());
    pkt.extend_from_slice(&[0x01, 0x00]); // RD=1
    pkt.extend_from_slice(&[0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00]); // QDCOUNT=1
    for label in domain.trim_end_matches('.').split('.') {
        let b = label.as_bytes();
        pkt.push(b.len().min(63) as u8);
        pkt.extend_from_slice(&b[..b.len().min(63)]);
    }
    pkt.push(0x00);
    pkt.extend_from_slice(&16u16.to_be_bytes()); // TXT
    pkt.extend_from_slice(&1u16.to_be_bytes()); // IN
    pkt
}

/// Splits small payloads into DNS-label-safe hex chunks for opt-in TXT fallback.
pub fn encode_dns_tunnel_labels(payload: &[u8], base_domain: &str) -> Vec<String> {
    let hex_str = hex::encode(payload);
    hex_str
        .as_bytes()
        .chunks(48)
        .enumerate()
        .map(|(idx, chunk)| format!("{idx}.{}.{}", std::str::from_utf8(chunk).unwrap_or(""), base_domain))
        .collect()
}

/// Tor pluggable-transport bridge entry parsed from official `pt_config.json` or user input.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TorBridgeLine {
    pub transport: String,
    pub raw_line: String,
    pub source: String,
}

impl TorBridgeLine {
    pub fn parse(line: &str, source: &str) -> Option<Self> {
        let clean = line.trim().strip_prefix("Bridge ").unwrap_or(line.trim());
        let transport = clean.split_whitespace().next()?.to_lowercase();
        if matches!(transport.as_str(), "obfs4" | "snowflake" | "webtunnel" | "meek_lite" | "vanilla") {
            Some(Self {
                transport,
                raw_line: clean.to_string(),
                source: source.to_string(),
            })
        } else {
            None
        }
    }
}

/// I2P SAM v3.1 session handshake greeting.
pub const I2P_SAM_HELLO: &str = "HELLO VERSION MIN=3.0 MAX=3.3\n";

/// Compact LoRa / Meshtastic private encrypted frame header (`0x57 0x43` magic).
pub fn wrap_lora_frame(channel_hash: u8, hop_limit: u8, payload: &[u8]) -> Vec<u8> {
    let max = payload.len().min(220); // Conservative LoRa MTU cap
    let mut out = Vec::with_capacity(4 + max);
    out.extend_from_slice(&[0x57, 0x43, channel_hash, hop_limit]);
    out.extend_from_slice(&payload[..max]);
    out
}

/// Splits larger contact/peer bundles into animated multi-frame QR chunks.
pub fn split_animated_qr_frames(data: &[u8], chunk_bytes: usize) -> Vec<String> {
    let size = chunk_bytes.max(32);
    let chunks: Vec<&[u8]> = data.chunks(size).collect();
    let total = chunks.len().max(1);
    chunks
        .into_iter()
        .enumerate()
        .map(|(i, c)| format!("WCQR:{}:{}:{}", i + 1, total, hex::encode(c)))
        .collect()
}

pub fn reassemble_animated_qr_frames(frames: &[String]) -> Option<Vec<u8>> {
    let mut parts: Vec<(usize, usize, Vec<u8>)> = Vec::new();
    for f in frames {
        let mut it = f.splitn(4, ':');
        if it.next()? != "WCQR" {
            return None;
        }
        let idx: usize = it.next()?.parse().ok()?;
        let total: usize = it.next()?.parse().ok()?;
        let bytes = hex::decode(it.next()?).ok()?;
        parts.push((idx, total, bytes));
    }
    let expected = parts.first()?.1;
    parts.sort_by_key(|(i, _, _)| *i);
    parts.dedup_by_key(|(i, _, _)| *i);
    if parts.len() != expected {
        return None;
    }
    Some(parts.into_iter().flat_map(|(_, _, b)| b).collect())
}

/// Maps bytes into ultrasonic/FSK symbol frequency indices (16-ary tones).
pub fn bytes_to_fsk_tones(bytes: &[u8], base_hz: u32, step_hz: u32) -> Vec<u32> {
    let mut tones = Vec::with_capacity(bytes.len() * 2);
    for &b in bytes {
        tones.push(base_hz + ((b >> 4) as u32) * step_hz);
        tones.push(base_hz + ((b & 0x0F) as u32) * step_hz);
    }
    tones
}
