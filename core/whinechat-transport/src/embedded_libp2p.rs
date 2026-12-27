//! Embedded `libp2p 0.57.1` overlay manager for Android & desktop callers.
//! Runs TCP, QUIC, WebSocket, Noise, Yamux, Identify, Ping, Kademlia DHT,
//! Gossipsub, Circuit Relay v2, AutoNAT, DCUtR, and mDNS inside a shared
//! background Tokio runtime.

use crate::libp2p_overlay::{build_overlay_swarm, OverlayConfig, WhineChatBehaviourEvent};
use futures::StreamExt;
use libp2p::gossipsub::IdentTopic;
use libp2p::swarm::SwarmEvent;
use libp2p::Multiaddr;
use parking_lot::Mutex;
use std::collections::{HashSet, VecDeque};
use std::sync::{Arc, OnceLock};
use std::time::Duration;
use tokio::sync::mpsc;

const DEFAULT_MESH_TOPIC: &str = "whinechat/v1/mesh";
const MAX_EVENT_QUEUE: usize = 256;

enum SwarmCmd {
    Publish { topic: String, payload: String },
    KadPut { key: String, value: Vec<u8> },
    KadGet { key: String },
    KadProvide { key: String },
    KadFindProviders { key: String },
    RendezvousDiscover { namespace: String },
    Stop,
}

#[derive(Default)]
struct Libp2pState {
    running: bool,
    peer_id: String,
    connected_peers: HashSet<String>,
    autonat_status: String,
    listen_addrs: Vec<String>,
    events: VecDeque<String>,
    cmd_tx: Option<mpsc::UnboundedSender<SwarmCmd>>,
}

fn state() -> &'static Arc<Mutex<Libp2pState>> {
    static STATE: OnceLock<Arc<Mutex<Libp2pState>>> = OnceLock::new();
    STATE.get_or_init(|| {
        Arc::new(Mutex::new(Libp2pState {
            autonat_status: "unknown".to_string(),
            ..Default::default()
        }))
    })
}

fn shared_rt() -> &'static tokio::runtime::Runtime {
    static RT: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
    RT.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .thread_name("wc-libp2p")
            .build()
            .expect("libp2p tokio runtime")
    })
}

fn push_event(st: &Arc<Mutex<Libp2pState>>, item: String) {
    let mut g = st.lock();
    if g.events.len() >= MAX_EVENT_QUEUE {
        g.events.pop_front();
    }
    g.events.push_back(item);
}

/// Starts the embedded libp2p overlay swarm on `listen_port` (`0` = ephemeral),
/// subscribes to `whinechat/v1/mesh`, and dials any valid `bootstrap_addrs`.
pub fn libp2p_start(
    listen_port: u16,
    dht_server_mode: bool,
    bootstrap_addrs: Vec<String>,
) -> Result<String, String> {
    crate::ensure_rustls_ring_provider();
    let st = Arc::clone(state());
    {
        let g = st.lock();
        if g.running && !g.peer_id.is_empty() {
            return Ok(g.peer_id.clone());
        }
    }

    let (ready_tx, ready_rx) = std::sync::mpsc::sync_channel::<Result<String, String>>(1);
    let (cmd_tx, mut cmd_rx) = mpsc::unbounded_channel::<SwarmCmd>();
    let st_task = Arc::clone(&st);

    shared_rt().spawn(async move {
        let cfg = OverlayConfig {
            agent_version: format!("whinechat-android/{}", env!("CARGO_PKG_VERSION")),
            idle_timeout_sec: 45,
            dht_server_mode,
        };
        let mut swarm = match build_overlay_swarm(&cfg).await {
            Ok(s) => s,
            Err(e) => {
                let _ = ready_tx.send(Err(e));
                return;
            }
        };

        let peer_id = swarm.local_peer_id().to_string();
        let tcp_addr: Multiaddr = format!("/ip4/0.0.0.0/tcp/{listen_port}")
            .parse()
            .expect("valid tcp multiaddr");
        let quic_addr: Multiaddr = format!("/ip4/0.0.0.0/udp/{listen_port}/quic-v1")
            .parse()
            .expect("valid quic multiaddr");
        let _ = swarm.listen_on(tcp_addr);
        let _ = swarm.listen_on(quic_addr);

        let default_topic = IdentTopic::new(DEFAULT_MESH_TOPIC);
        let _ = swarm.behaviour_mut().gossipsub.subscribe(&default_topic);

        let mut added_bootstrap = false;
        for raw in bootstrap_addrs {
            if let Ok(mut ma) = raw.trim().parse::<Multiaddr>() {
                if let Some(libp2p::multiaddr::Protocol::P2p(pid)) = ma.pop() {
                    swarm.behaviour_mut().kad.add_address(&pid, ma.clone());
                    let _ = swarm.dial(ma);
                    added_bootstrap = true;
                }
            }
        }
        if added_bootstrap {
            let _ = swarm.behaviour_mut().kad.bootstrap();
        }

        {
            let mut g = st_task.lock();
            g.running = true;
            g.peer_id = peer_id.clone();
            g.connected_peers.clear();
            g.listen_addrs.clear();
            g.autonat_status = "probing".to_string();
            g.cmd_tx = Some(cmd_tx);
        }
        let _ = ready_tx.send(Ok(peer_id));

        loop {
            tokio::select! {
                cmd = cmd_rx.recv() => {
                    match cmd {
                        Some(SwarmCmd::Publish { topic, payload }) => {
                            let t = IdentTopic::new(if topic.trim().is_empty() { DEFAULT_MESH_TOPIC } else { topic.trim() });
                            let _ = swarm.behaviour_mut().gossipsub.subscribe(&t);
                            let _ = swarm.behaviour_mut().gossipsub.publish(t, payload.into_bytes());
                        }
                        Some(SwarmCmd::KadPut { key, value }) => {
                            let record = libp2p::kad::Record {
                                key: libp2p::kad::RecordKey::new(&key),
                                value,
                                publisher: None,
                                expires: None,
                            };
                            let _ = swarm.behaviour_mut().kad.put_record(record, libp2p::kad::Quorum::One);
                        }
                        Some(SwarmCmd::KadGet { key }) => {
                            let _ = swarm.behaviour_mut().kad.get_record(libp2p::kad::RecordKey::new(&key));
                        }
                        Some(SwarmCmd::KadProvide { key }) => {
                            let _ = swarm.behaviour_mut().kad.start_providing(libp2p::kad::RecordKey::new(&key));
                        }
                        Some(SwarmCmd::KadFindProviders { key }) => {
                            let _ = swarm.behaviour_mut().kad.get_providers(libp2p::kad::RecordKey::new(&key));
                        }
                        Some(SwarmCmd::RendezvousDiscover { namespace }) => {
                            if let Ok(ns) = libp2p::rendezvous::Namespace::new(namespace) {
                                let connected: Vec<libp2p::PeerId> = st_task
                                    .lock()
                                    .connected_peers
                                    .iter()
                                    .filter_map(|s| s.parse::<libp2p::PeerId>().ok())
                                    .take(3)
                                    .collect();
                                for pid in connected {
                                    swarm.behaviour_mut().rendezvous.discover(
                                        Some(ns.clone()),
                                        None,
                                        Some(20),
                                        pid,
                                    );
                                    let _ = swarm.behaviour_mut().rendezvous.register(
                                        ns.clone(),
                                        pid,
                                        None,
                                    );
                                }
                            }
                        }
                        Some(SwarmCmd::Stop) | None => break,
                    }
                }
                event = swarm.select_next_some() => {
                    match event {
                        SwarmEvent::NewListenAddr { address, .. } => {
                            let mut g = st_task.lock();
                            if g.listen_addrs.len() < 12 {
                                g.listen_addrs.push(address.to_string());
                            }
                        }
                        SwarmEvent::ConnectionEstablished { peer_id, .. } => {
                            st_task.lock().connected_peers.insert(peer_id.to_string());
                        }
                        SwarmEvent::ConnectionClosed { peer_id, num_established, .. } => {
                            if num_established == 0 {
                                st_task.lock().connected_peers.remove(&peer_id.to_string());
                            }
                        }
                        SwarmEvent::Behaviour(ev) => match ev {
                            WhineChatBehaviourEvent::Gossipsub(libp2p::gossipsub::Event::Message { message, .. }) => {
                                if let Ok(text) = String::from_utf8(message.data) {
                                    push_event(&st_task, text);
                                }
                            }
                            WhineChatBehaviourEvent::Identify(libp2p::identify::Event::Received { peer_id, info, .. }) => {
                                st_task.lock().connected_peers.insert(peer_id.to_string());
                                for addr in info.listen_addrs.into_iter().take(4) {
                                    swarm.behaviour_mut().kad.add_address(&peer_id, addr.clone());
                                    let ma_str = addr.to_string();
                                    if ma_str.starts_with("/ip4/") || ma_str.starts_with("/ip6/") || ma_str.starts_with("/dns") {
                                        push_event(
                                            &st_task,
                                            serde_json::json!({
                                                "type": "learned_instance",
                                                "kind": "libp2p",
                                                "address": format!("{ma_str}/p2p/{peer_id}"),
                                            })
                                            .to_string(),
                                        );
                                    }
                                }
                            }
                            WhineChatBehaviourEvent::Kad(libp2p::kad::Event::OutboundQueryProgressed {
                                result: libp2p::kad::QueryResult::GetRecord(Ok(libp2p::kad::GetRecordOk::FoundRecord(pr))),
                                ..
                            }) => {
                                if let Ok(text) = String::from_utf8(pr.record.value) {
                                    push_event(
                                        &st_task,
                                        serde_json::json!({
                                            "type": "kad_record",
                                            "key": String::from_utf8_lossy(pr.record.key.as_ref()),
                                            "value": text,
                                        })
                                        .to_string(),
                                    );
                                }
                            }
                            WhineChatBehaviourEvent::Kad(libp2p::kad::Event::OutboundQueryProgressed {
                                result: libp2p::kad::QueryResult::GetProviders(Ok(libp2p::kad::GetProvidersOk::FoundProviders { providers, .. })),
                                ..
                            }) => {
                                let self_pid = *swarm.local_peer_id();
                                for pid in providers {
                                    if pid == self_pid {
                                        continue;
                                    }
                                    let already = st_task.lock().connected_peers.contains(&pid.to_string());
                                    if !already {
                                        let _ = swarm.dial(pid);
                                    }
                                    push_event(
                                        &st_task,
                                        serde_json::json!({
                                            "type": "discovered_peer",
                                            "via": "libp2p_kad",
                                            "peer_id": pid.to_string(),
                                        })
                                        .to_string(),
                                    );
                                }
                            }
                            WhineChatBehaviourEvent::Rendezvous(libp2p::rendezvous::client::Event::Discovered { registrations, .. }) => {
                                let self_pid = *swarm.local_peer_id();
                                for reg in registrations {
                                    let rec = reg.record;
                                    let pid = rec.peer_id();
                                    if pid == self_pid {
                                        continue;
                                    }
                                    for addr in rec.addresses() {
                                        swarm.behaviour_mut().kad.add_address(&pid, addr.clone());
                                        let _ = swarm.dial(addr.clone());
                                        let ma_str = addr.to_string();
                                        if ma_str.starts_with("/ip4/") || ma_str.starts_with("/ip6/") || ma_str.starts_with("/dns") {
                                            push_event(
                                                &st_task,
                                                serde_json::json!({
                                                    "type": "learned_instance",
                                                    "kind": "libp2p",
                                                    "address": format!("{ma_str}/p2p/{pid}"),
                                                })
                                                .to_string(),
                                            );
                                        }
                                    }
                                    push_event(
                                        &st_task,
                                        serde_json::json!({
                                            "type": "discovered_peer",
                                            "via": "libp2p_rendezvous",
                                            "peer_id": pid.to_string(),
                                        })
                                        .to_string(),
                                    );
                                }
                            }
                            WhineChatBehaviourEvent::Mdns(libp2p::mdns::Event::Discovered(list)) => {
                                for (pid, addr) in list {
                                    swarm.behaviour_mut().kad.add_address(&pid, addr.clone());
                                    st_task.lock().connected_peers.insert(pid.to_string());
                                    push_event(
                                        &st_task,
                                        serde_json::json!({
                                            "type": "learned_instance",
                                            "kind": "libp2p",
                                            "address": format!("{addr}/p2p/{pid}"),
                                        })
                                        .to_string(),
                                    );
                                }
                            }
                            WhineChatBehaviourEvent::Autonat(libp2p::autonat::Event::StatusChanged { new, .. }) => {
                                let label = match new {
                                    libp2p::autonat::NatStatus::Public(a) => format!("public:{a}"),
                                    libp2p::autonat::NatStatus::Private => "private".to_string(),
                                    libp2p::autonat::NatStatus::Unknown => "unknown".to_string(),
                                };
                                st_task.lock().autonat_status = label;
                            }
                            _ => {}
                        },
                        _ => {}
                    }
                }
            }
        }

        let mut g = st_task.lock();
        g.running = false;
        g.cmd_tx = None;
        g.connected_peers.clear();
        g.listen_addrs.clear();
    });

    ready_rx
        .recv_timeout(Duration::from_secs(10))
        .map_err(|_| "libp2p startup timed out".to_string())?
}

pub fn libp2p_publish(topic: &str, payload: &str) -> bool {
    let tx = state().lock().cmd_tx.clone();
    match tx {
        Some(sender) => sender
            .send(SwarmCmd::Publish {
                topic: topic.to_string(),
                payload: payload.to_string(),
            })
            .is_ok(),
        None => false,
    }
}

pub fn libp2p_kad_put(key: &str, value: &str) -> bool {
    let tx = state().lock().cmd_tx.clone();
    match tx {
        Some(sender) => sender
            .send(SwarmCmd::KadPut {
                key: key.to_string(),
                value: value.as_bytes().to_vec(),
            })
            .is_ok(),
        None => false,
    }
}

pub fn libp2p_kad_get(key: &str) -> bool {
    let tx = state().lock().cmd_tx.clone();
    match tx {
        Some(sender) => sender
            .send(SwarmCmd::KadGet {
                key: key.to_string(),
            })
            .is_ok(),
        None => false,
    }
}

pub fn libp2p_kad_provide(key: &str) -> bool {
    let tx = state().lock().cmd_tx.clone();
    match tx {
        Some(sender) => sender
            .send(SwarmCmd::KadProvide {
                key: key.to_string(),
            })
            .is_ok(),
        None => false,
    }
}

pub fn libp2p_kad_find_providers(key: &str) -> bool {
    let tx = state().lock().cmd_tx.clone();
    match tx {
        Some(sender) => sender
            .send(SwarmCmd::KadFindProviders {
                key: key.to_string(),
            })
            .is_ok(),
        None => false,
    }
}

pub fn libp2p_rendezvous_discover(namespace: &str) -> bool {
    let clean = namespace.trim();
    if clean.is_empty() {
        return false;
    }
    let tx = state().lock().cmd_tx.clone();
    match tx {
        Some(sender) => sender
            .send(SwarmCmd::RendezvousDiscover {
                namespace: clean.to_string(),
            })
            .is_ok(),
        None => false,
    }
}

pub fn libp2p_poll_events() -> Vec<String> {
    let mut g = state().lock();
    g.events.drain(..).collect()
}

pub fn libp2p_status_json() -> String {
    let g = state().lock();
    serde_json::json!({
        "running": g.running,
        "peer_id": g.peer_id,
        "connected_peers": g.connected_peers.len(),
        "autonat_status": g.autonat_status,
        "listen_addrs": g.listen_addrs,
    })
    .to_string()
}

pub fn libp2p_stop() {
    let tx = state().lock().cmd_tx.take();
    if let Some(sender) = tx {
        let _ = sender.send(SwarmCmd::Stop);
    }
    state().lock().running = false;
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn embedded_libp2p_starts_and_stops_cleanly() {
        let peer_id = libp2p_start(0, false, vec![]).expect("swarm starts on ephemeral port");
        assert!(!peer_id.is_empty());
        let status: serde_json::Value = serde_json::from_str(&libp2p_status_json()).unwrap();
        assert_eq!(status["running"], true);
        assert_eq!(status["peer_id"], peer_id);
        libp2p_stop();
    }

    #[tokio::test]
    async fn two_libp2p_swarms_deliver_gossipsub_message_on_localhost() {
        let mut a = build_overlay_swarm(&OverlayConfig::default())
            .await
            .expect("swarm A");
        let mut b = build_overlay_swarm(&OverlayConfig::default())
            .await
            .expect("swarm B");
        let topic = IdentTopic::new(DEFAULT_MESH_TOPIC);
        a.behaviour_mut().gossipsub.subscribe(&topic).expect("sub A");
        b.behaviour_mut().gossipsub.subscribe(&topic).expect("sub B");

        a.listen_on("/ip4/127.0.0.1/tcp/0".parse::<Multiaddr>().unwrap())
            .expect("listen A");
        b.listen_on("/ip4/127.0.0.1/tcp/0".parse::<Multiaddr>().unwrap())
            .expect("listen B");

        let mut a_addr: Option<Multiaddr> = None;
        let mut dialed = false;
        let mut b_subscribed = false;
        let mut delivered = false;
        let mut pub_tick = tokio::time::interval(Duration::from_millis(300));
        let deadline = tokio::time::Instant::now() + Duration::from_secs(10);

        while tokio::time::Instant::now() < deadline && !delivered {
            tokio::select! {
                ev_a = a.select_next_some() => {
                    match ev_a {
                        SwarmEvent::NewListenAddr { address, .. } if a_addr.is_none() => {
                            a_addr = Some(address);
                        }
                        SwarmEvent::Behaviour(WhineChatBehaviourEvent::Gossipsub(
                            libp2p::gossipsub::Event::Subscribed { .. }
                        )) => {
                            b_subscribed = true;
                        }
                        _ => {}
                    }
                }
                ev_b = b.select_next_some() => {
                    if let SwarmEvent::Behaviour(WhineChatBehaviourEvent::Gossipsub(
                        libp2p::gossipsub::Event::Message { message, .. }
                    )) = ev_b
                    {
                        if message.data == b"whinechat-libp2p-e2e-ok" {
                            delivered = true;
                        }
                    }
                }
                _ = pub_tick.tick() => {
                    if !dialed {
                        if let Some(addr) = a_addr.clone() {
                            let _ = b.dial(addr);
                            dialed = true;
                        }
                    }
                    if b_subscribed {
                        let _ = a.behaviour_mut().gossipsub.publish(
                            topic.clone(),
                            b"whinechat-libp2p-e2e-ok".to_vec(),
                        );
                    }
                }
            }
        }
        assert!(delivered, "libp2p Gossipsub message did not arrive between localhost swarms");
    }
}
