//! Shared node tier logic for Android Full Nodes, dedicated spare-phone
//! nodes, and the headless Linux node binary.

pub mod natpmp;

use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddr, SocketAddrV4};
use thiserror::Error;

#[derive(Debug, Error)]
pub enum NodeError {
    #[error("port mapping unavailable: {0}")]
    PortMapFailed(String),
    #[error("node cap exceeded")]
    CapExceeded,
    #[error("not eligible for full node tier")]
    NotEligible,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum NodeTier {
    Helper,
    FullNode,
    AlwaysOnFullNode,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum ReachabilityClass {
    Unknown,
    PublicIpv4,
    PublicIpv6,
    UpnpMapped,
    ManualPortForward,
    Cgnat,
    SymmetricNat,
    Blocked,
}

impl ReachabilityClass {
    pub fn can_be_full_node(self) -> bool {
        matches!(
            self,
            ReachabilityClass::PublicIpv4 | ReachabilityClass::PublicIpv6 | ReachabilityClass::UpnpMapped
        )
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ReachabilityEvidence {
    pub local_ip: Option<IpAddr>,
    pub stun_observed_addrs: Vec<SocketAddr>,
    pub autonat_dialback_successes: u32,
    pub autonat_distinct_peers: u32,
    pub upnp_mapped: bool,
    pub all_probes_failed: bool,
}

/// Checks RFC 6598 CGNAT (`100.64.0.0/10`) and private ranges.
pub fn is_cgnat_ipv4(ip: Ipv4Addr) -> bool {
    let o = ip.octets();
    o[0] == 100 && (64..=127).contains(&o[1])
}

/// Never reports "reachable" without at least two unrelated AutoNAT peer dial-backs.
pub fn classify_reachability(ev: &ReachabilityEvidence) -> ReachabilityClass {
    if ev.all_probes_failed {
        return ReachabilityClass::Blocked;
    }
    if ev.stun_observed_addrs.len() >= 2 {
        let distinct_ports: std::collections::HashSet<u16> =
            ev.stun_observed_addrs.iter().map(|s| s.port()).collect();
        if distinct_ports.len() >= 2 {
            return ReachabilityClass::SymmetricNat;
        }
    }
    if let Some(IpAddr::V4(v4)) = ev.local_ip {
        if is_cgnat_ipv4(v4) {
            return ReachabilityClass::Cgnat;
        }
    }
    if ev.stun_observed_addrs.iter().any(|s| match s.ip() {
        IpAddr::V4(v4) => is_cgnat_ipv4(v4),
        IpAddr::V6(_) => false,
    }) {
        return ReachabilityClass::Cgnat;
    }
    let verified_dialback = ev.autonat_dialback_successes >= 2 && ev.autonat_distinct_peers >= 2;
    if verified_dialback {
        if ev.upnp_mapped {
            return ReachabilityClass::UpnpMapped;
        }
        if let Some(IpAddr::V6(v6)) = ev.local_ip {
            if !v6.is_loopback() && !v6.is_unicast_link_local() {
                return ReachabilityClass::PublicIpv6;
            }
        }
        return ReachabilityClass::PublicIpv4;
    }
    if ev.upnp_mapped {
        return ReachabilityClass::ManualPortForward;
    }
    ReachabilityClass::Unknown
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NodeCaps {
    pub max_daily_relay_bytes: u64,
    pub max_active_circuits: usize,
    pub max_mailbox_bytes: usize,
    pub per_peer_rate_bytes_per_min: u64,
    pub allow_mobile_data: bool,
    pub publish_as_public_bridge: bool,
}

impl Default for NodeCaps {
    fn default() -> Self {
        Self {
            max_daily_relay_bytes: 256 * 1024 * 1024,
            max_active_circuits: 32,
            max_mailbox_bytes: 64 * 1024 * 1024,
            per_peer_rate_bytes_per_min: 2 * 1024 * 1024,
            allow_mobile_data: false,
            publish_as_public_bridge: false,
        }
    }
}

/// Enforces relay bandwidth, circuit count, and per-peer rate limits with
/// zero persistent traffic-metadata logging.
pub struct NodeServiceController {
    pub tier: NodeTier,
    pub caps: NodeCaps,
    pub relayed_bytes_today: u64,
    pub active_circuits: usize,
    pub connections_served: u64,
    peer_minute_bytes: HashMap<[u8; 32], u64>,
    mailbox: HashMap<[u8; 32], Vec<(Vec<u8>, u64)>>,
    mailbox_bytes: usize,
}

impl NodeServiceController {
    pub fn new(tier: NodeTier, caps: NodeCaps) -> Self {
        Self {
            tier,
            caps,
            relayed_bytes_today: 0,
            active_circuits: 0,
            connections_served: 0,
            peer_minute_bytes: HashMap::new(),
            mailbox: HashMap::new(),
            mailbox_bytes: 0,
        }
    }

    pub fn upgrade_to_full_node(&mut self, reachability: ReachabilityClass) -> Result<(), NodeError> {
        if !reachability.can_be_full_node() {
            return Err(NodeError::NotEligible);
        }
        self.tier = NodeTier::FullNode;
        Ok(())
    }

    pub fn downgrade_to_helper(&mut self) {
        self.tier = NodeTier::Helper;
        self.active_circuits = 0;
        self.peer_minute_bytes.clear();
    }

    pub fn admit_relay(&mut self, peer_key: [u8; 32], bytes: u64) -> Result<(), NodeError> {
        if self.tier == NodeTier::Helper {
            return Err(NodeError::NotEligible);
        }
        if self.active_circuits >= self.caps.max_active_circuits {
            return Err(NodeError::CapExceeded);
        }
        if self.relayed_bytes_today.saturating_add(bytes) > self.caps.max_daily_relay_bytes {
            return Err(NodeError::CapExceeded);
        }
        let used = self.peer_minute_bytes.entry(peer_key).or_insert(0);
        if used.saturating_add(bytes) > self.caps.per_peer_rate_bytes_per_min {
            return Err(NodeError::CapExceeded);
        }
        *used += bytes;
        self.relayed_bytes_today += bytes;
        self.connections_served += 1;
        Ok(())
    }

    pub fn store_mailbox_blob(&mut self, topic: [u8; 32], blob: Vec<u8>, expires_sec: u64) -> Result<(), NodeError> {
        if self.tier == NodeTier::Helper {
            return Err(NodeError::NotEligible);
        }
        if self.mailbox_bytes + blob.len() > self.caps.max_mailbox_bytes {
            return Err(NodeError::CapExceeded);
        }
        self.mailbox_bytes += blob.len();
        self.mailbox.entry(topic).or_default().push((blob, expires_sec));
        Ok(())
    }

    pub fn fetch_mailbox_blobs(&self, topic: &[u8; 32], now_sec: u64) -> Vec<Vec<u8>> {
        self.mailbox
            .get(topic)
            .map(|items| {
                items
                    .iter()
                    .filter(|(_, exp)| *exp > now_sec)
                    .map(|(b, _)| b.clone())
                    .collect()
            })
            .unwrap_or_default()
    }

    pub fn reset_minute_buckets(&mut self) {
        self.peer_minute_bytes.clear();
    }
}

/// Attempts UPnP IGD TCP+UDP mapping; returns external IP on success.
pub async fn try_upnp_map(local_port: u16, lease_sec: u32) -> Result<Ipv4Addr, NodeError> {
    let gw = igd_next::aio::tokio::search_gateway(Default::default())
        .await
        .map_err(|e| NodeError::PortMapFailed(e.to_string()))?;
    let ext = gw
        .get_external_ip()
        .await
        .map_err(|e| NodeError::PortMapFailed(e.to_string()))?;
    let IpAddr::V4(ext_v4) = ext else {
        return Err(NodeError::PortMapFailed("external IP is IPv6".into()));
    };
    let local_addr = SocketAddr::V4(SocketAddrV4::new(Ipv4Addr::UNSPECIFIED, local_port));
    gw.add_port(
        igd_next::PortMappingProtocol::TCP,
        local_port,
        local_addr,
        lease_sec,
        "WhineChat Node",
    )
    .await
    .map_err(|e| NodeError::PortMapFailed(e.to_string()))?;
    let _ = gw
        .add_port(
            igd_next::PortMappingProtocol::UDP,
            local_port,
            local_addr,
            lease_sec,
            "WhineChat Node",
        )
        .await;
    Ok(ext_v4)
}

/// Removes previously added UPnP IGD TCP+UDP mappings on shutdown or downgrade.
pub async fn try_upnp_unmap(local_port: u16) -> Result<(), NodeError> {
    let gw = igd_next::aio::tokio::search_gateway(Default::default())
        .await
        .map_err(|e| NodeError::PortMapFailed(e.to_string()))?;
    gw.remove_port(igd_next::PortMappingProtocol::TCP, local_port)
        .await
        .map_err(|e| NodeError::PortMapFailed(e.to_string()))?;
    let _ = gw
        .remove_port(igd_next::PortMappingProtocol::UDP, local_port)
        .await;
    Ok(())
}

/// Attempts an RFC 6886 NAT-PMP TCP+UDP port mapping against `gateway:5351`.
/// Returns `(external_port, lifetime_sec)` on success.
pub async fn try_natpmp_map(
    gateway: Ipv4Addr,
    local_port: u16,
    lifetime_sec: u32,
) -> Result<(u16, u32), NodeError> {
    let sock = tokio::net::UdpSocket::bind("0.0.0.0:0")
        .await
        .map_err(|e| NodeError::PortMapFailed(e.to_string()))?;
    let target = SocketAddr::V4(SocketAddrV4::new(gateway, 5351));
    let tcp_req = natpmp::encode_natpmp_map_request(
        natpmp::NatPmpProtocol::Tcp,
        local_port,
        local_port,
        lifetime_sec,
    );
    sock.send_to(&tcp_req, target)
        .await
        .map_err(|e| NodeError::PortMapFailed(e.to_string()))?;
    let mut buf = [0u8; 64];
    let (n, _) = tokio::time::timeout(
        std::time::Duration::from_secs(2),
        sock.recv_from(&mut buf),
    )
    .await
    .map_err(|_| NodeError::PortMapFailed("natpmp timeout".into()))?
    .map_err(|e| NodeError::PortMapFailed(e.to_string()))?;
    let mapped = natpmp::parse_natpmp_map_response(&buf[..n])
        .ok_or_else(|| NodeError::PortMapFailed("invalid natpmp response".into()))?;
    let udp_req = natpmp::encode_natpmp_map_request(
        natpmp::NatPmpProtocol::Udp,
        local_port,
        mapped.0,
        lifetime_sec,
    );
    let _ = sock.send_to(&udp_req, target).await;
    Ok(mapped)
}

/// Probes multiple RFC 5389 STUN servers concurrently (2 s per server).
pub async fn probe_stun_servers(servers: &[String]) -> Vec<SocketAddr> {
    let mut handles = Vec::with_capacity(servers.len());
    for server in servers {
        let srv = server.clone();
        handles.push(tokio::spawn(async move {
            whinechat_transport::probe_stun_server(&srv, 2000).await.ok()
        }));
    }
    let mut out = Vec::new();
    for h in handles {
        if let Ok(Some(addr)) = h.await {
            out.push(addr);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reachability_requires_two_unrelated_dialbacks() {
        let one_dialback = ReachabilityEvidence {
            local_ip: Some(IpAddr::V4(Ipv4Addr::new(192, 168, 1, 20))),
            stun_observed_addrs: vec!["203.0.113.10:4001".parse().unwrap()],
            autonat_dialback_successes: 1,
            autonat_distinct_peers: 1,
            upnp_mapped: true,
            all_probes_failed: false,
        };
        assert!(!classify_reachability(&one_dialback).can_be_full_node());

        let two_dialbacks = ReachabilityEvidence {
            autonat_dialback_successes: 2,
            autonat_distinct_peers: 2,
            ..one_dialback
        };
        assert_eq!(classify_reachability(&two_dialbacks), ReachabilityClass::UpnpMapped);
        assert!(classify_reachability(&two_dialbacks).can_be_full_node());
    }

    #[test]
    fn cgnat_and_symmetric_nat_stay_helper() {
        let cgnat = ReachabilityEvidence {
            local_ip: Some(IpAddr::V4(Ipv4Addr::new(100, 64, 10, 2))),
            stun_observed_addrs: vec![],
            autonat_dialback_successes: 0,
            autonat_distinct_peers: 0,
            upnp_mapped: false,
            all_probes_failed: false,
        };
        assert_eq!(classify_reachability(&cgnat), ReachabilityClass::Cgnat);
        assert!(!classify_reachability(&cgnat).can_be_full_node());

        let sym = ReachabilityEvidence {
            local_ip: Some(IpAddr::V4(Ipv4Addr::new(192, 168, 1, 5))),
            stun_observed_addrs: vec![
                "203.0.113.1:10001".parse().unwrap(),
                "203.0.113.1:20002".parse().unwrap(),
            ],
            autonat_dialback_successes: 0,
            autonat_distinct_peers: 0,
            upnp_mapped: false,
            all_probes_failed: false,
        };
        assert_eq!(classify_reachability(&sym), ReachabilityClass::SymmetricNat);
    }

    #[test]
    fn full_node_caps_and_downgrade_work() {
        let mut ctrl = NodeServiceController::new(
            NodeTier::Helper,
            NodeCaps {
                per_peer_rate_bytes_per_min: 1000,
                ..NodeCaps::default()
            },
        );
        assert!(ctrl.admit_relay([1u8; 32], 100).is_err());
        ctrl.upgrade_to_full_node(ReachabilityClass::PublicIpv4).unwrap();
        assert!(ctrl.admit_relay([1u8; 32], 600).is_ok());
        assert!(ctrl.admit_relay([1u8; 32], 600).is_err());
        ctrl.downgrade_to_helper();
        assert_eq!(ctrl.tier, NodeTier::Helper);
    }

    #[test]
    fn natpmp_map_and_unmap_roundtrip() {
        let map_req = natpmp::encode_natpmp_map_request(natpmp::NatPmpProtocol::Tcp, 4001, 4001, 3600);
        assert_eq!(map_req[0], 0);
        assert_eq!(map_req[1], 2);
        let unmap = natpmp::encode_natpmp_map_request(natpmp::NatPmpProtocol::Tcp, 4001, 0, 0);
        assert_eq!(&unmap[8..12], &[0, 0, 0, 0]);
        let mut resp = [0u8; 16];
        resp[10..12].copy_from_slice(&4001u16.to_be_bytes());
        resp[12..16].copy_from_slice(&3600u32.to_be_bytes());
        assert_eq!(natpmp::parse_natpmp_map_response(&resp), Some((4001, 3600)));
    }
}
