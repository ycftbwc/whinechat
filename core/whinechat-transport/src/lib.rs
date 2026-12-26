pub mod pool;
pub mod traits;
pub mod transports;

pub use pool::{InstancePool, PublicInstance};
pub use traits::{
    CostEstimate, FingerprintRisk, Transport, TransportError, TransportFrame, TransportHealth,
    TransportId,
};
pub use transports::{
    build_stun_binding_request, encode_dht_ping, parse_stun_xor_mapped_v4, probe_stun_server,
    LoopbackTransport, NostrCarrierEvent, RadioBridgeConfig,
};

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn instance_pool_scores_rotates_and_prunes() {
        let mut pool = InstancePool::new(vec![
            PublicInstance::new("a", "nostr", "wss://a.example", "op1", "DE"),
            PublicInstance::new("b", "nostr", "wss://b.example", "op2", "FR"),
            PublicInstance::new("c", "nostr", "wss://c.example", "op3", "JP"),
        ]);
        for _ in 0..5 {
            pool.record_outcome("a", false, 0, 0, 100);
        }
        pool.record_outcome("b", true, 90, 500, 100);
        pool.record_outcome("c", true, 120, 500, 100);
        let pruned = pool.prune_dead(5);
        assert_eq!(pruned, 1);
        assert_eq!(pool.len(), 2);
        let picks = pool.pick_subset("nostr", 2);
        assert_eq!(picks.len(), 2);
    }

    #[test]
    fn stun_xor_mapped_ipv4_roundtrip() {
        let tx = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12];
        let mut pkt = vec![0x01, 0x01, 0x00, 0x0c, 0x21, 0x12, 0xA4, 0x42];
        pkt.extend_from_slice(&tx);
        // Attr type 0x0020, len 8, reserved 0, family 1 (IPv4)
        pkt.extend_from_slice(&[0x00, 0x20, 0x00, 0x08, 0x00, 0x01]);
        // Port 4001 ^ 0x2112
        pkt.extend_from_slice(&(4001u16 ^ 0x2112).to_be_bytes());
        // IP 203.0.113.5 ^ magic
        pkt.extend_from_slice(&[203 ^ 0x21, 0 ^ 0x12, 113 ^ 0xA4, 5 ^ 0x42]);
        let parsed = parse_stun_xor_mapped_v4(&pkt, &tx).unwrap();
        assert_eq!(parsed.to_string(), "203.0.113.5:4001");
    }

    #[test]
    fn dht_ping_encodes_bencode() {
        let node = [0xaa; 20];
        let msg = encode_dht_ping(b"aa", &node);
        assert!(msg.starts_with(b"d1:ad2:id20:"));
        assert!(msg.ends_with(b"1:y1:qe"));
    }
}
