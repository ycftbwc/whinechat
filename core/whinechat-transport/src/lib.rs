pub mod carriers;
#[cfg(feature = "embedded-i2p")]
pub mod embedded_i2p;
pub mod embedded_libp2p;
#[cfg(feature = "embedded-tor")]
pub mod embedded_tor;
pub mod escalation;
pub mod libp2p_overlay;
pub mod pex_lsd;
pub mod pool;
pub mod reticulum;
pub mod traits;
pub mod transports;
#[cfg(feature = "webrtc")]
pub mod webrtc_dc;
#[cfg(feature = "webtransport")]
pub mod webtransport_bridge;

/// Installs the pure-Rust `ring` CryptoProvider as the process-wide `rustls`
/// default once so `wtransport` / `arti-client` / `tokio-rustls` never panic.
#[allow(deprecated)]
pub fn ensure_rustls_ring_provider() {
    static INIT: std::sync::Once = std::sync::Once::new();
    INIT.call_once(|| {
        let _ = rustls::crypto::ring::default_provider().install_default();
    });
}

pub use carriers::{
    bytes_to_fsk_tones, encode_dns_txt_query, encode_dns_tunnel_labels, encode_mqtt_connect,
    encode_mqtt_publish, reassemble_animated_qr_frames, split_animated_qr_frames, wrap_lora_frame,
    TorBridgeLine, I2P_SAM_HELLO,
};
#[cfg(feature = "embedded-i2p")]
pub use embedded_i2p::{i2p_start_embedded, i2p_status_json, i2p_stop_embedded};
pub use embedded_libp2p::{
    libp2p_kad_find_providers, libp2p_kad_get, libp2p_kad_provide, libp2p_kad_put,
    libp2p_poll_events, libp2p_publish, libp2p_rendezvous_discover, libp2p_start,
    libp2p_status_json, libp2p_stop,
};
#[cfg(feature = "embedded-tor")]
pub use embedded_tor::{
    tor_http_request_blocking, tor_start_embedded, tor_status_json, tor_stop_embedded,
};
pub use escalation::{classify_blocking, BlockingClass, EscalationController, FailureSignals};
pub use libp2p_overlay::{build_overlay_swarm, OverlayConfig, WhineChatBehaviour, WhineChatBehaviourEvent};
pub use pex_lsd::{
    encode_lsd_announce, encode_lsd_announce_v6, lsd_announce_topic, lsd_poll_peers_json,
    lsd_start, lsd_stop, parse_lsd_announce, pex_decode_compact, pex_decode_compact_dual,
    pex_encode_compact, pex_encode_compact_dual, PexCompactDelta, LSD_MULTICAST_V6,
};
pub use pool::{InstancePool, PublicInstance};
pub use reticulum::{
    decode_reticulum_packet, decode_reticulum_packet_with_flags, encode_reticulum_announce,
    encode_reticulum_packet, hdlc_decode, hdlc_encode, reticulum_announce,
    reticulum_destination_hash, reticulum_poll_json, reticulum_send, reticulum_start,
    reticulum_status_json, reticulum_stop,
};
pub use traits::{
    CostEstimate, FingerprintRisk, Transport, TransportError, TransportFrame, TransportHealth,
    TransportId,
};
pub use transports::{
    build_stun_binding_request, encode_dht_ping, parse_stun_xor_mapped_v4, probe_stun_server,
    LoopbackTransport, NostrCarrierEvent, RadioBridgeConfig,
};
#[cfg(feature = "webrtc")]
pub use webrtc_dc::{
    webrtc_accept_answer, webrtc_accept_offer, webrtc_add_remote_candidate, webrtc_close,
    webrtc_create_offer, webrtc_poll_messages_json, webrtc_send_text, webrtc_status_json,
};
#[cfg(feature = "webtransport")]
pub use webtransport_bridge::{
    send_webtransport_datagram, send_webtransport_rpc, start_webtransport_server,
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
        pkt.extend_from_slice(&[203 ^ 0x21, 0x12, 113 ^ 0xA4, 5 ^ 0x42]);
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

    #[test]
    fn escalation_classifies_blocking_and_respects_helper_guard() {
        let mut ctrl = EscalationController::default();
        let sni = FailureSignals {
            tls_rst_after_client_hello: 3,
            ..Default::default()
        };
        assert_eq!(classify_blocking(&sni), BlockingClass::SniBlocking);
        assert_eq!(ctrl.update(&sni, false, true), 3);

        let shutdown = FailureSignals {
            all_egress_dead: true,
            ..Default::default()
        };
        assert_eq!(ctrl.update(&shutdown, true, false), 3);
        assert_eq!(ctrl.update(&shutdown, false, true), 5);
    }

    #[test]
    fn mqtt_doh_qr_and_tor_codecs_work() {
        assert_eq!(encode_mqtt_connect("wc-anon", 60)[0], 0x10);
        assert_eq!(encode_mqtt_publish("wc/t", b"hi")[0], 0x30);
        assert!(encode_dns_txt_query(7, "example.org").len() > 20);
        assert!(TorBridgeLine::parse("obfs4 192.0.2.1:443 ABC", "official").is_some());
        let data = b"animated-qr-contact-card-bundle-test-payload";
        let frames = split_animated_qr_frames(data, 16);
        assert_eq!(reassemble_animated_qr_frames(&frames).unwrap(), data);
    }
}
