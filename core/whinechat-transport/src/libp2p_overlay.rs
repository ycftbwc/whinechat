#![allow(unreachable_code)]
//! Real `libp2p 0.57.1` overlay Swarm builder combining TCP, QUIC, WebSocket,
//! Noise, Yamux, Identify, Ping, Kademlia DHT, Gossipsub, Circuit Relay v2,
//! AutoNAT, DCUtR hole punching, and mDNS local discovery.

use libp2p::{
    autonat, dcutr, gossipsub, identify, kad, mdns, noise, ping, relay, rendezvous,
    swarm::NetworkBehaviour,
    tcp, yamux, PeerId, Swarm, SwarmBuilder,
};
use std::time::Duration;

#[derive(NetworkBehaviour)]
pub struct WhineChatBehaviour {
    pub identify: identify::Behaviour,
    pub ping: ping::Behaviour,
    pub kad: kad::Behaviour<kad::store::MemoryStore>,
    pub gossipsub: gossipsub::Behaviour,
    pub relay_client: relay::client::Behaviour,
    pub autonat: autonat::Behaviour,
    pub dcutr: dcutr::Behaviour,
    pub mdns: mdns::tokio::Behaviour,
    pub rendezvous: rendezvous::client::Behaviour,
}

#[derive(Debug, Clone)]
pub struct OverlayConfig {
    pub agent_version: String,
    pub idle_timeout_sec: u64,
    pub dht_server_mode: bool,
}

impl Default for OverlayConfig {
    fn default() -> Self {
        Self {
            agent_version: "whinechat/0.3.0".to_string(),
            idle_timeout_sec: 45,
            dht_server_mode: false,
        }
    }
}

/// Builds a configured `libp2p::Swarm` ready for direct TCP/QUIC/WebSocket
/// connections, NAT traversal (AutoNAT + DCUtR + Relay v2), Kademlia DHT
/// rendezvous (client mode for Helpers, server mode opt-in for Full Nodes),
/// Gossipsub record propagation, and LAN mDNS discovery.
pub async fn build_overlay_swarm(cfg: &OverlayConfig) -> Result<Swarm<WhineChatBehaviour>, String> {
    let agent = cfg.agent_version.clone();
    let idle = Duration::from_secs(cfg.idle_timeout_sec);
    let server_mode = cfg.dht_server_mode;

    let base = SwarmBuilder::with_new_identity()
        .with_tokio()
        .with_tcp(
            tcp::Config::default().nodelay(true),
            noise::Config::new,
            yamux::Config::default,
        )
        .map_err(|e| e.to_string())?
        .with_quic();

    // Android lacks /etc/resolv.conf; both `.with_dns()` and `.with_websocket()`
    // invoke `libp2p_dns::tokio::Transport::system()` -> `ndk_context::android_context()`
    // panic (SIGABRT when panic=abort). Use explicit Quad9 DNS and skip libp2p's
    // websocket wrapper on Android (Nostr handles TLS WebSockets natively).
    macro_rules! finish_overlay {
        ($relay_phase:expr) => {
            $relay_phase
                .with_relay_client(noise::Config::new, yamux::Config::default)
                .map_err(|e| e.to_string())?
                .with_behaviour(move |key, relay_client| {
                    let peer_id: PeerId = key.public().to_peer_id();
                    let id_cfg = identify::Config::new("/whinechat/id/1.0.0".to_string(), key.public())
                        .with_agent_version(agent.clone());
                    let mut kad_store = kad::Behaviour::new(peer_id, kad::store::MemoryStore::new(peer_id));
                    if server_mode {
                        kad_store.set_mode(Some(kad::Mode::Server));
                    } else {
                        kad_store.set_mode(Some(kad::Mode::Client));
                    }
                    let gs_cfg = gossipsub::ConfigBuilder::default()
                        .heartbeat_interval(Duration::from_secs(5))
                        .validation_mode(gossipsub::ValidationMode::Strict)
                        .build()
                        .map_err(|e| Box::<dyn std::error::Error + Send + Sync>::from(e.to_string()))?;
                    let gossipsub = gossipsub::Behaviour::new(
                        gossipsub::MessageAuthenticity::Signed(key.clone()),
                        gs_cfg,
                    )
                    .map_err(|e| Box::<dyn std::error::Error + Send + Sync>::from(e.to_string()))?;
                    let mdns = mdns::tokio::Behaviour::new(mdns::Config::default(), peer_id)?;

                    Ok(WhineChatBehaviour {
                        identify: identify::Behaviour::new(id_cfg),
                        ping: ping::Behaviour::new(ping::Config::default()),
                        kad: kad_store,
                        gossipsub,
                        relay_client,
                        autonat: autonat::Behaviour::new(peer_id, autonat::Config::default()),
                        dcutr: dcutr::Behaviour::new(peer_id),
                        mdns,
                        rendezvous: rendezvous::client::Behaviour::new(key.clone()),
                    })
                })
                .map_err(|e| e.to_string())?
                .with_swarm_config(|c| c.with_idle_connection_timeout(idle))
                .build()
        };
    }

    #[cfg(target_os = "android")]
    let swarm = finish_overlay!(base.with_dns_config(
        libp2p::dns::ResolverConfig::udp_and_tcp(&hickory_resolver::config::QUAD9),
        libp2p::dns::ResolverOpts::default(),
    ));

    #[cfg(not(target_os = "android"))]
    let swarm = finish_overlay!(base
        .with_dns()
        .map_err(|e| e.to_string())?
        .with_websocket(noise::Config::new, yamux::Config::default)
        .await
        .map_err(|e| e.to_string())?);

    Ok(swarm)
}
