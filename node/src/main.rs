//! WhineChat headless Always-on Full Node binary for Linux (x86_64 & ARM64/Pi).
//!
//! Runs under its own node-only keypair (never the user's personal identity
//! keys) with strict default caps, persistent SQLite WAL encrypted-blob mailbox,
//! newline-JSON TCP listener, `libp2p 0.57.1` overlay swarm, UPnP/NAT-PMP port
//! mapping, live STUN probing, Unicode QR pairing, and zero traffic-metadata
//! logs by default.

use anyhow::{bail, Context, Result};
use clap::{Parser, Subcommand};
use futures::StreamExt;
use qrcode::{render::unicode, QrCode};
use rusqlite::{params, Connection};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::fs;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream};
use whinechat_crypto::IdentityKeypair;
use whinechat_node_core::{
    classify_reachability, probe_stun_servers, try_natpmp_map, try_upnp_map, try_upnp_unmap,
    NodeCaps, NodeServiceController, NodeTier, ReachabilityClass, ReachabilityEvidence,
};
use whinechat_protocol::{ContactCard, UpdateManifest};
use whinechat_transport::{
    build_overlay_swarm, start_webtransport_server, OverlayConfig, WhineChatBehaviourEvent,
};

const BUNDLED_INSTANCES_JSON: &str = include_str!("../../core/data/instances.json");
const MAX_LINE_BYTES: usize = 256 * 1024;
const DEFAULT_TTL_SEC: u64 = 7 * 24 * 3600;

#[derive(Parser)]
#[command(name = "whinechat-node", version, about = "WhineChat headless Always-on Full Node")]
struct Cli {
    #[arg(long, default_value = "/var/lib/whinechat")]
    data_dir: PathBuf,
    #[arg(long, default_value = "/etc/whinechat/config.toml")]
    config: PathBuf,
    #[command(subcommand)]
    cmd: Commands,
}

#[derive(Subcommand)]
enum Commands {
    /// Initialize a dedicated node-only keypair and default config.
    Init,
    /// Run the Always-on Full Node daemon.
    Run,
    /// Print reachability, caps, and node status in plain language.
    Status,
    /// Show an offline pairing code and Unicode QR for linking with the Android app.
    Pair,
    /// Verify a signed update manifest against the pinned project key.
    Update {
        #[arg(long)]
        manifest: PathBuf,
        #[arg(long)]
        pinned_pubkey_hex: String,
    },
    /// Export the node's signed contact/node card as JSON.
    ExportCard,
    /// Run local self-checks (directory, HW AES, TCP bind, STUN, UPnP).
    Doctor,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct NodeConfig {
    listen_port: u16,
    enable_upnp: bool,
    auto_update: bool,
    max_daily_relay_mb: u64,
    max_mailbox_mb: usize,
    max_active_circuits: usize,
    publish_as_public_bridge: bool,
    log_traffic_metadata: bool,
}

impl Default for NodeConfig {
    fn default() -> Self {
        Self {
            listen_port: 4001,
            enable_upnp: true,
            auto_update: false,
            max_daily_relay_mb: 1024,
            max_mailbox_mb: 128,
            max_active_circuits: 32,
            publish_as_public_bridge: false,
            log_traffic_metadata: false,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct StoredNodeIdentity {
    seed_hex: String,
    ed25519_pubkey_hex: String,
    x25519_pubkey_hex: String,
    short_fingerprint: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct RuntimeStatus {
    short_fingerprint: String,
    listen_port: u16,
    libp2p_port: u16,
    reachability: String,
    upnp_external_ip: Option<String>,
    natpmp_port: Option<u16>,
    stun_observed: Vec<String>,
    connected_peers: u64,
    autonat_dialbacks: u64,
    stored_blobs: u64,
    mailbox_bytes: u64,
    relayed_bytes_today: u64,
    paired_clients: u64,
    updated_epoch_sec: u64,
}

struct NodeDb {
    conn: Connection,
}

impl NodeDb {
    fn open(data_dir: &Path) -> Result<Self> {
        fs::create_dir_all(data_dir)?;
        let db_path = data_dir.join("mailbox.db");
        let conn = Connection::open(db_path).context("failed to open mailbox.db")?;
        conn.execute_batch(
            "PRAGMA journal_mode=WAL;
             PRAGMA synchronous=NORMAL;
             CREATE TABLE IF NOT EXISTS mailbox_blobs (
                 id INTEGER PRIMARY KEY AUTOINCREMENT,
                 topic TEXT NOT NULL,
                 payload TEXT NOT NULL,
                 size_bytes INTEGER NOT NULL,
                 created_sec INTEGER NOT NULL,
                 expires_sec INTEGER NOT NULL
             );
             CREATE INDEX IF NOT EXISTS idx_mailbox_topic ON mailbox_blobs(topic);
             CREATE TABLE IF NOT EXISTS paired_clients (
                 peer_id TEXT PRIMARY KEY,
                 paired_sec INTEGER NOT NULL
             );
             CREATE TABLE IF NOT EXISTS relay_stats (
                 day_bucket INTEGER PRIMARY KEY,
                 relayed_bytes INTEGER NOT NULL
             );",
        )?;
        Ok(Self { conn })
    }

    fn purge_expired(&self, now_sec: u64) -> Result<usize> {
        let count = self.conn.execute(
            "DELETE FROM mailbox_blobs WHERE expires_sec <= ?1",
            params![now_sec as i64],
        )?;
        Ok(count)
    }

    fn mailbox_totals(&self, now_sec: u64) -> Result<(u64, u64)> {
        let _ = self.purge_expired(now_sec);
        let (count, bytes): (i64, i64) = self.conn.query_row(
            "SELECT COUNT(*), COALESCE(SUM(size_bytes), 0) FROM mailbox_blobs",
            [],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?;
        Ok((count.max(0) as u64, bytes.max(0) as u64))
    }

    fn relayed_today(&self, now_sec: u64) -> Result<u64> {
        let day = (now_sec / 86400) as i64;
        let bytes: i64 = self
            .conn
            .query_row(
                "SELECT COALESCE(relayed_bytes, 0) FROM relay_stats WHERE day_bucket = ?1",
                params![day],
                |r| r.get(0),
            )
            .unwrap_or(0);
        Ok(bytes.max(0) as u64)
    }

    fn add_relayed_today(&self, now_sec: u64, delta: u64) -> Result<u64> {
        let day = (now_sec / 86400) as i64;
        self.conn.execute(
            "INSERT INTO relay_stats(day_bucket, relayed_bytes) VALUES(?1, ?2)
             ON CONFLICT(day_bucket) DO UPDATE SET relayed_bytes = relayed_bytes + excluded.relayed_bytes",
            params![day, delta as i64],
        )?;
        self.relayed_today(now_sec)
    }

    fn put_blob(&self, topic: &str, payload: &str, ttl_sec: u64, max_bytes: usize, now_sec: u64) -> Result<(u64, u64)> {
        let _ = self.purge_expired(now_sec);
        let (_, cur_bytes) = self.mailbox_totals(now_sec)?;
        let size = payload.len() as u64;
        if cur_bytes.saturating_add(size) > max_bytes as u64 {
            bail!("mailbox cap exceeded");
        }
        let exp = now_sec.saturating_add(ttl_sec.clamp(60, 30 * 86400));
        self.conn.execute(
            "INSERT INTO mailbox_blobs(topic, payload, size_bytes, created_sec, expires_sec)
             VALUES(?1, ?2, ?3, ?4, ?5)",
            params![topic, payload, size as i64, now_sec as i64, exp as i64],
        )?;
        self.mailbox_totals(now_sec)
    }

    fn fetch_blobs(&self, topic: &str, since_sec: u64, now_sec: u64) -> Result<Vec<serde_json::Value>> {
        let _ = self.purge_expired(now_sec);
        let mut stmt = self.conn.prepare(
            "SELECT payload, created_sec FROM mailbox_blobs
             WHERE topic = ?1 AND created_sec >= ?2 AND expires_sec > ?3
             ORDER BY id ASC LIMIT 200",
        )?;
        let rows = stmt.query_map(params![topic, since_sec as i64, now_sec as i64], |r| {
            let payload: String = r.get(0)?;
            let created_sec: i64 = r.get(1)?;
            Ok(serde_json::json!({
                "payload": payload,
                "created_sec": created_sec,
            }))
        })?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row?);
        }
        Ok(out)
    }

    fn record_paired(&self, peer_id: &str, now_sec: u64) -> Result<()> {
        self.conn.execute(
            "INSERT INTO paired_clients(peer_id, paired_sec) VALUES(?1, ?2)
             ON CONFLICT(peer_id) DO UPDATE SET paired_sec = excluded.paired_sec",
            params![peer_id, now_sec as i64],
        )?;
        Ok(())
    }

    fn paired_count(&self) -> Result<u64> {
        let n: i64 = self
            .conn
            .query_row("SELECT COUNT(*) FROM paired_clients", [], |r| r.get(0))?;
        Ok(n.max(0) as u64)
    }
}

struct SharedNodeState {
    id: StoredNodeIdentity,
    cfg: NodeConfig,
    data_dir: PathBuf,
    db: Mutex<NodeDb>,
    ctrl: Mutex<NodeServiceController>,
    rate_buckets: Mutex<HashMap<String, (u64, u64)>>,
    reachability: Mutex<ReachabilityClass>,
    upnp_ext_ip: Mutex<Option<String>>,
    natpmp_port: Mutex<Option<u16>>,
    stun_observed: Mutex<Vec<String>>,
    seen_peers: Mutex<HashSet<String>>,
    autonat_peers: Mutex<HashSet<String>>,
    libp2p_port: u16,
}

fn now_epoch_sec() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

fn detect_local_ipv4() -> Option<Ipv4Addr> {
    let ifaces = if_addrs::get_if_addrs().ok()?;
    for iface in ifaces {
        if iface.is_loopback() {
            continue;
        }
        if let IpAddr::V4(v4) = iface.ip() {
            if !v4.is_link_local() {
                return Some(v4);
            }
        }
    }
    None
}

fn default_gateway_guess(local_ip: Option<Ipv4Addr>) -> Option<Ipv4Addr> {
    let ip = local_ip?;
    let o = ip.octets();
    if o[0] == 10 || (o[0] == 172 && (16..=31).contains(&o[1])) || (o[0] == 192 && o[1] == 168) {
        Some(Ipv4Addr::new(o[0], o[1], o[2], 1))
    } else {
        None
    }
}

fn bundled_instances_by_kind(kind: &str, limit: usize) -> Vec<String> {
    let Ok(val) = serde_json::from_str::<serde_json::Value>(BUNDLED_INSTANCES_JSON) else {
        return vec![];
    };
    val.get("instances")
        .and_then(|v| v.as_array())
        .map(|arr| {
            arr.iter()
                .filter(|item| item.get("kind").and_then(|k| k.as_str()) == Some(kind))
                .filter_map(|item| item.get("address").and_then(|a| a.as_str()).map(ToString::to_string))
                .take(limit)
                .collect()
        })
        .unwrap_or_default()
}

fn bundled_stun_servers(limit: usize) -> Vec<String> {
    bundled_instances_by_kind("stun", limit)
}

async fn run_dialback_check(host: &str, port: u16) -> bool {
    let target = format!("{host}:{port}");
    matches!(
        tokio::time::timeout(Duration::from_secs(2), TcpStream::connect(&target)).await,
        Ok(Ok(_))
    )
}

async fn sync_ntfy_bridge(state: Arc<SharedNodeState>) {
    let urls = bundled_instances_by_kind("ntfy", 2);
    if urls.is_empty() {
        return;
    }
    let client = match reqwest::Client::builder().timeout(Duration::from_secs(5)).build() {
        Ok(c) => c,
        Err(_) => return,
    };
    let topic = format!("wc-node-{}", state.id.short_fingerprint.to_lowercase());
    let now = now_epoch_sec();
    for base in urls {
        let url = format!("{}/{}/json?poll=1&since=all", base.trim_end_matches('/'), topic);
        if let Ok(resp) = client.get(&url).send().await {
            if let Ok(body) = resp.text().await {
                for line in body.lines().filter(|l| !l.trim().is_empty()) {
                    if let Ok(v) = serde_json::from_str::<serde_json::Value>(line) {
                        if let Some(msg) = v.get("message").and_then(|m| m.as_str()) {
                            if msg.starts_with('{') {
                                if let Ok(db) = state.db.lock() {
                                    let _ = db.put_blob(
                                        &topic,
                                        msg,
                                        DEFAULT_TTL_SEC,
                                        state.cfg.max_mailbox_mb * 1024 * 1024,
                                        now,
                                    );
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

fn load_or_create_node_identity(dir: &Path) -> Result<(StoredNodeIdentity, IdentityKeypair)> {
    fs::create_dir_all(dir)?;
    let path = dir.join("node_identity.json");
    if path.exists() {
        let raw = fs::read_to_string(&path)?;
        let stored: StoredNodeIdentity = serde_json::from_str(&raw)?;
        let mut seed = [0u8; 32];
        hex::decode_to_slice(&stored.seed_hex, &mut seed)?;
        let kp = IdentityKeypair::from_seed_bytes(&seed)?;
        return Ok((stored, kp));
    }
    let seed = whinechat_crypto::random_bytes::<32>();
    let kp = IdentityKeypair::from_seed_bytes(&seed)?;
    let stored = StoredNodeIdentity {
        seed_hex: hex::encode(seed),
        ed25519_pubkey_hex: hex::encode(kp.ed25519_public()),
        x25519_pubkey_hex: hex::encode(kp.x25519_public()),
        short_fingerprint: kp.short_fingerprint(),
    };
    fs::write(&path, serde_json::to_string_pretty(&stored)?)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(&path, fs::Permissions::from_mode(0o600));
    }
    Ok((stored, kp))
}

fn load_config(path: &Path) -> NodeConfig {
    fs::read_to_string(path)
        .ok()
        .and_then(|s| toml::from_str(&s).ok())
        .unwrap_or_default()
}

fn write_runtime_status(state: &SharedNodeState) {
    let now = now_epoch_sec();
    let (blobs, mailbox_bytes, relayed_today, paired_clients) = {
        let Ok(db) = state.db.lock() else {
            return;
        };
        let (b, m) = db.mailbox_totals(now).unwrap_or((0, 0));
        let r = db.relayed_today(now).unwrap_or(0);
        let p = db.paired_count().unwrap_or(0);
        (b, m, r, p)
    };
    let status = RuntimeStatus {
        short_fingerprint: state.id.short_fingerprint.clone(),
        listen_port: state.cfg.listen_port,
        libp2p_port: state.libp2p_port,
        reachability: format!("{:?}", *state.reachability.lock().unwrap_or_else(|e| e.into_inner())),
        upnp_external_ip: state.upnp_ext_ip.lock().unwrap_or_else(|e| e.into_inner()).clone(),
        natpmp_port: *state.natpmp_port.lock().unwrap_or_else(|e| e.into_inner()),
        stun_observed: state.stun_observed.lock().unwrap_or_else(|e| e.into_inner()).clone(),
        connected_peers: state.seen_peers.lock().map(|s| s.len() as u64).unwrap_or(0),
        autonat_dialbacks: state.autonat_peers.lock().map(|s| s.len() as u64).unwrap_or(0),
        stored_blobs: blobs,
        mailbox_bytes,
        relayed_bytes_today: relayed_today,
        paired_clients,
        updated_epoch_sec: now,
    };
    let path = state.data_dir.join("runtime_status.json");
    if let Ok(json) = serde_json::to_string_pretty(&status) {
        let _ = fs::write(path, json);
    }
}

fn check_peer_rate(state: &SharedNodeState, bucket_key: &str, bytes: u64, now_sec: u64) -> bool {
    let minute = now_sec / 60;
    let limit = 2 * 1024 * 1024u64;
    let Ok(mut map) = state.rate_buckets.lock() else {
        return false;
    };
    let entry = map.entry(bucket_key.to_string()).or_insert((minute, 0));
    if entry.0 != minute {
        *entry = (minute, 0);
    }
    if entry.1.saturating_add(bytes) > limit {
        return false;
    }
    entry.1 = entry.1.saturating_add(bytes);
    true
}

fn handle_request_json(state: &SharedNodeState, line: &str, peer_bucket: &str) -> serde_json::Value {
    let now = now_epoch_sec();
    let Ok(req) = serde_json::from_str::<serde_json::Value>(line) else {
        return serde_json::json!({ "ok": false, "error": "invalid_json" });
    };
    let op = req.get("op").and_then(|v| v.as_str()).unwrap_or("");
    let node_label = format!("WC-{}", state.id.short_fingerprint);

    match op {
        "ping" => {
            let (blobs, mailbox_bytes, relayed_today) = {
                let Ok(db) = state.db.lock() else {
                    return serde_json::json!({ "ok": false, "error": "db_busy" });
                };
                let (b, m) = db.mailbox_totals(now).unwrap_or((0, 0));
                let r = db.relayed_today(now).unwrap_or(0);
                (b, m, r)
            };
            let circuits = state.ctrl.lock().map(|c| c.active_circuits).unwrap_or(0);
            serde_json::json!({
                "ok": true,
                "node": node_label,
                "version": env!("CARGO_PKG_VERSION"),
                "blobs": blobs,
                "mailbox_bytes": mailbox_bytes,
                "relayed_bytes_today": relayed_today,
                "circuits": circuits,
            })
        }
        "hello" => {
            serde_json::json!({
                "ok": true,
                "node": node_label,
                "ed25519_pubkey": state.id.ed25519_pubkey_hex,
                "x25519_pubkey": state.id.x25519_pubkey_hex,
                "listen_port": state.cfg.listen_port,
            })
        }
        "pair_verify" => {
            let expected = format!("WC-{}-{}", state.id.short_fingerprint, state.cfg.listen_port);
            let provided = req.get("code").and_then(|v| v.as_str()).unwrap_or("").trim();
            let base = provided.split('@').next().unwrap_or("");
            if base != expected {
                return serde_json::json!({ "ok": false, "error": "pairing_code_mismatch" });
            }
            let peer_id = req
                .get("client_peer_id")
                .and_then(|v| v.as_str())
                .unwrap_or("unknown");
            if let Ok(db) = state.db.lock() {
                let _ = db.record_paired(peer_id, now);
            }
            write_runtime_status(state);
            serde_json::json!({
                "ok": true,
                "paired": true,
                "node": node_label,
                "node_pubkey": state.id.ed25519_pubkey_hex,
                "x25519_pubkey": state.id.x25519_pubkey_hex,
            })
        }
        "mailbox_put" => {
            let topic = req.get("topic").and_then(|v| v.as_str()).unwrap_or("").trim();
            let payload = req.get("payload").and_then(|v| v.as_str()).unwrap_or("");
            let ttl_sec = req
                .get("ttl_sec")
                .and_then(|v| v.as_u64())
                .unwrap_or(DEFAULT_TTL_SEC);
            if topic.is_empty() || payload.is_empty() {
                return serde_json::json!({ "ok": false, "error": "missing_topic_or_payload" });
            }
            let size = payload.len() as u64;
            if !check_peer_rate(state, peer_bucket, size, now) {
                return serde_json::json!({ "ok": false, "error": "rate_limit" });
            }
            let max_mailbox_bytes = state.cfg.max_mailbox_mb * 1024 * 1024;
            let max_daily_relay = if state.cfg.max_daily_relay_mb == 0 {
                u64::MAX
            } else {
                state.cfg.max_daily_relay_mb.saturating_mul(1024 * 1024)
            };
            let res = {
                let Ok(db) = state.db.lock() else {
                    return serde_json::json!({ "ok": false, "error": "db_busy" });
                };
                if db.relayed_today(now).unwrap_or(0).saturating_add(size) > max_daily_relay {
                    Err(anyhow::anyhow!("daily_relay_cap_exceeded"))
                } else {
                    let stored = db.put_blob(topic, payload, ttl_sec, max_mailbox_bytes, now);
                    if stored.is_ok() {
                        let _ = db.add_relayed_today(now, size);
                    }
                    stored
                }
            };
            match res {
                Ok((blobs, _)) => {
                    write_runtime_status(state);
                    serde_json::json!({ "ok": true, "stored_bytes": size, "blobs": blobs })
                }
                Err(e) => serde_json::json!({ "ok": false, "error": e.to_string() }),
            }
        }
        "mailbox_fetch" => {
            let topic = req.get("topic").and_then(|v| v.as_str()).unwrap_or("").trim();
            let since_sec = req.get("since_sec").and_then(|v| v.as_u64()).unwrap_or(0);
            if topic.is_empty() {
                return serde_json::json!({ "ok": false, "error": "missing_topic" });
            }
            let res = {
                let Ok(db) = state.db.lock() else {
                    return serde_json::json!({ "ok": false, "error": "db_busy" });
                };
                db.fetch_blobs(topic, since_sec, now)
            };
            match res {
                Ok(blobs) => serde_json::json!({ "ok": true, "blobs": blobs }),
                Err(e) => serde_json::json!({ "ok": false, "error": e.to_string() }),
            }
        }
        "relay" => {
            let target = req.get("target").and_then(|v| v.as_str()).unwrap_or("").trim();
            let payload = req.get("payload").and_then(|v| v.as_str()).unwrap_or("");
            if target.is_empty() || payload.is_empty() {
                return serde_json::json!({ "ok": false, "error": "missing_target_or_payload" });
            }
            let size = payload.len() as u64;
            if !check_peer_rate(state, peer_bucket, size, now) {
                return serde_json::json!({ "ok": false, "error": "rate_limit" });
            }
            let relay_topic = format!("relay:{target}");
            let max_mailbox_bytes = state.cfg.max_mailbox_mb * 1024 * 1024;
            let max_daily_relay = if state.cfg.max_daily_relay_mb == 0 {
                u64::MAX
            } else {
                state.cfg.max_daily_relay_mb.saturating_mul(1024 * 1024)
            };
            let res = {
                let Ok(db) = state.db.lock() else {
                    return serde_json::json!({ "ok": false, "error": "db_busy" });
                };
                if db.relayed_today(now).unwrap_or(0).saturating_add(size) > max_daily_relay {
                    Err(anyhow::anyhow!("daily_relay_cap_exceeded"))
                } else {
                    let stored = db.put_blob(&relay_topic, payload, 3600, max_mailbox_bytes, now);
                    if stored.is_ok() {
                        let _ = db.add_relayed_today(now, size);
                    }
                    stored
                }
            };
            match res {
                Ok(_) => {
                    write_runtime_status(state);
                    serde_json::json!({ "ok": true, "relayed_bytes": size })
                }
                Err(e) => serde_json::json!({ "ok": false, "error": e.to_string() }),
            }
        }
        _ => serde_json::json!({ "ok": false, "error": "unknown_op" }),
    }
}

async fn handle_client(stream: TcpStream, state: Arc<SharedNodeState>) {
    // Use an ephemeral hashed bucket key so peer IPs are never logged or stored.
    let peer_bucket = stream
        .peer_addr()
        .map(|a| hex::encode(&whinechat_crypto::blake3_hash(a.ip().to_string().as_bytes())[..8]))
        .unwrap_or_else(|_| "anon".to_string());
    let (rd, mut wr) = stream.into_split();
    let mut reader = BufReader::new(rd);
    let mut line = String::new();
    loop {
        line.clear();
        let Ok(n) = reader.read_line(&mut line).await else {
            break;
        };
        if n == 0 {
            break;
        }
        if line.len() > MAX_LINE_BYTES {
            let err = b"{\"ok\":false,\"error\":\"line_too_large\"}\n";
            let _ = wr.write_all(err).await;
            break;
        }
        let trimmed = line.trim();
        let resp = if let Ok(req) = serde_json::from_str::<serde_json::Value>(trimmed) {
            if req.get("op").and_then(|v| v.as_str()) == Some("check_dialback") {
                let host = req.get("host").and_then(|v| v.as_str()).unwrap_or("").trim();
                let port = req.get("port").and_then(|v| v.as_u64()).unwrap_or(4001) as u16;
                let reachable = !host.is_empty() && port > 0 && run_dialback_check(host, port).await;
                serde_json::json!({
                    "ok": true,
                    "reachable": reachable,
                    "checker": format!("WC-{}", state.id.short_fingerprint),
                })
            } else {
                handle_request_json(&state, trimmed, &peer_bucket)
            }
        } else {
            handle_request_json(&state, trimmed, &peer_bucket)
        };
        let Ok(mut out) = serde_json::to_vec(&resp) else {
            break;
        };
        out.push(b'\n');
        if wr.write_all(&out).await.is_err() {
            break;
        }
    }
}

async fn wait_for_shutdown() {
    #[cfg(unix)]
    {
        use tokio::signal::unix::{signal, SignalKind};
        if let Ok(mut term) = signal(SignalKind::terminate()) {
            tokio::select! {
                _ = tokio::signal::ctrl_c() => {}
                _ = term.recv() => {}
            }
            return;
        }
    }
    let _ = tokio::signal::ctrl_c().await;
}

#[tokio::main]
async fn main() -> Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(tracing_subscriber::EnvFilter::from_default_env().add_directive("info".parse()?))
        .init();

    let cli = Cli::parse();
    let cfg = load_config(&cli.config);

    match cli.cmd {
        Commands::Init => {
            let (id, _) = load_or_create_node_identity(&cli.data_dir)?;
            let _ = NodeDb::open(&cli.data_dir)?;
            println!("Initialized WhineChat node key: Node#{}", id.short_fingerprint);
            println!("Note: This key is node-only and never stores your personal identity.");
            if !cli.config.exists() {
                if let Some(parent) = cli.config.parent() {
                    let _ = fs::create_dir_all(parent);
                }
                let _ = fs::write(&cli.config, toml::to_string_pretty(&NodeConfig::default())?);
            }
        }
        Commands::Status => {
            let (id, _) = load_or_create_node_identity(&cli.data_dir)?;
            let status_path = cli.data_dir.join("runtime_status.json");
            if let Ok(raw) = fs::read_to_string(&status_path) {
                if let Ok(st) = serde_json::from_str::<RuntimeStatus>(&raw) {
                    println!("Node: Node#{} (Always-on Full Node)", st.short_fingerprint);
                    println!("Listen port: {} (libp2p: {}, UPnP: {})", st.listen_port, st.libp2p_port, cfg.enable_upnp);
                    println!("Reachability: {}", st.reachability);
                    if let Some(ip) = st.upnp_external_ip {
                        println!("UPnP external IP: {ip}");
                    }
                    if let Some(p) = st.natpmp_port {
                        println!("NAT-PMP mapped port: {p}");
                    }
                    println!(
                        "Peers seen: {} | AutoNAT confirmations: {} | Mailbox: {} blobs ({} bytes) | Relayed today: {} bytes | Paired clients: {}",
                        st.connected_peers, st.autonat_dialbacks, st.stored_blobs, st.mailbox_bytes, st.relayed_bytes_today, st.paired_clients
                    );
                    println!(
                        "Caps: {} MB/day relay, {} MB mailbox, {} circuits",
                        cfg.max_daily_relay_mb, cfg.max_mailbox_mb, cfg.max_active_circuits
                    );
                    println!(
                        "Traffic-metadata logging: {}",
                        if cfg.log_traffic_metadata { "on" } else { "off (default)" }
                    );
                    return Ok(());
                }
            }
            let local_ip = detect_local_ipv4();
            let stun_addrs = probe_stun_servers(&bundled_stun_servers(4)).await;
            let ev = ReachabilityEvidence {
                local_ip: local_ip.map(IpAddr::V4),
                stun_observed_addrs: stun_addrs.clone(),
                autonat_dialback_successes: 0,
                autonat_distinct_peers: 0,
                upnp_mapped: false,
                all_probes_failed: stun_addrs.is_empty(),
            };
            let reach = classify_reachability(&ev);
            println!("Node: Node#{} (Always-on Full Node)", id.short_fingerprint);
            println!("Listen port: {} (UPnP: {})", cfg.listen_port, cfg.enable_upnp);
            println!("Reachability: {:?} (observed {} STUN endpoints)", reach, stun_addrs.len());
            println!(
                "Caps: {} MB/day relay, {} MB mailbox, {} circuits",
                cfg.max_daily_relay_mb, cfg.max_mailbox_mb, cfg.max_active_circuits
            );
            println!(
                "Traffic-metadata logging: {}",
                if cfg.log_traffic_metadata { "on" } else { "off (default)" }
            );
        }
        Commands::Pair => {
            let (id, _) = load_or_create_node_identity(&cli.data_dir)?;
            let ip_hint = detect_local_ipv4()
                .map(|ip| format!("@{ip}"))
                .unwrap_or_default();
            let code = format!("WC-{}-{}{}", id.short_fingerprint, cfg.listen_port, ip_hint);
            println!("Offline pairing code: {code}");
            println!("Node public key: {}", id.ed25519_pubkey_hex);
            if let Ok(qr) = QrCode::new(code.as_bytes()) {
                let rendered = qr.render::<unicode::Dense1x2>().quiet_zone(true).build();
                println!("\n{rendered}");
            }
            println!("Scan this QR or enter the code under Settings -> Linked devices and nodes.");
        }
        Commands::ExportCard => {
            let (id, kp) = load_or_create_node_identity(&cli.data_dir)?;
            let mut hints = vec![format!("port:{}", cfg.listen_port)];
            if let Some(ip) = detect_local_ipv4() {
                hints.push(format!("tcp://{ip}:{}", cfg.listen_port));
            }
            let card = ContactCard::sign(
                &kp,
                kp.x25519_public(),
                &format!("Node#{}", id.short_fingerprint),
                hints,
                now_epoch_sec(),
            );
            println!("{}", serde_json::to_string_pretty(&card)?);
        }
        Commands::Update {
            manifest,
            pinned_pubkey_hex,
        } => {
            let raw = fs::read_to_string(&manifest).context("failed to read manifest")?;
            let m: UpdateManifest = serde_json::from_str(&raw)?;
            let mut pk = [0u8; 32];
            hex::decode_to_slice(pinned_pubkey_hex.trim(), &mut pk)?;
            m.verify_against(&pk)?;
            println!(
                "Update manifest verified for {} ({}) -> SHA256 {}",
                m.version, m.target, m.sha256_hex
            );
            if !cfg.auto_update {
                println!("Auto-update is disabled. Install manually after verifying checksums.");
            }
        }
        Commands::Doctor => {
            let (id, _) = load_or_create_node_identity(&cli.data_dir)?;
            let db = NodeDb::open(&cli.data_dir)?;
            let (blobs, bytes) = db.mailbox_totals(now_epoch_sec())?;
            println!("OK: Node#{}", id.short_fingerprint);
            println!("OK: Hardware AES available = {}", whinechat_crypto::hardware_aes_available());
            println!("OK: Data dir writable = {} ({} blobs, {} bytes)", cli.data_dir.display(), blobs, bytes);
            let bind_addr = SocketAddr::from(([0, 0, 0, 0], cfg.listen_port));
            match TcpListener::bind(bind_addr).await {
                Ok(l) => {
                    drop(l);
                    println!("OK: TCP port {} is available", cfg.listen_port);
                }
                Err(e) => println!("WARN: TCP port {} bind check failed ({e})", cfg.listen_port),
            }
            let stuns = probe_stun_servers(&bundled_stun_servers(4)).await;
            println!("INFO: STUN endpoints reachable = {}/4", stuns.len());
            if cfg.enable_upnp {
                match try_upnp_map(cfg.listen_port, 300).await {
                    Ok(ip) => println!("OK: UPnP external IP = {ip}"),
                    Err(e) => println!("WARN: UPnP unavailable ({e})"),
                }
            }
        }
        Commands::Run => {
            if cfg.log_traffic_metadata {
                bail!("Traffic metadata logging is discouraged and disabled by default.");
            }
            let (id, _) = load_or_create_node_identity(&cli.data_dir)?;
            let db = NodeDb::open(&cli.data_dir)?;
            let ctrl = NodeServiceController::new(
                NodeTier::AlwaysOnFullNode,
                NodeCaps {
                    max_daily_relay_bytes: cfg.max_daily_relay_mb * 1024 * 1024,
                    max_active_circuits: cfg.max_active_circuits,
                    max_mailbox_bytes: cfg.max_mailbox_mb * 1024 * 1024,
                    per_peer_rate_bytes_per_min: 2 * 1024 * 1024,
                    allow_mobile_data: false,
                    publish_as_public_bridge: cfg.publish_as_public_bridge,
                },
            );
            let libp2p_port = if cfg.listen_port == u16::MAX {
                cfg.listen_port - 1
            } else {
                cfg.listen_port + 1
            };
            let state = Arc::new(SharedNodeState {
                id: id.clone(),
                cfg: cfg.clone(),
                data_dir: cli.data_dir.clone(),
                db: Mutex::new(db),
                ctrl: Mutex::new(ctrl),
                rate_buckets: Mutex::new(HashMap::new()),
                reachability: Mutex::new(ReachabilityClass::Unknown),
                upnp_ext_ip: Mutex::new(None),
                natpmp_port: Mutex::new(None),
                stun_observed: Mutex::new(vec![]),
                seen_peers: Mutex::new(HashSet::new()),
                autonat_peers: Mutex::new(HashSet::new()),
                libp2p_port,
            });

            let local_ip = detect_local_ipv4();
            let mut upnp_mapped = false;
            if cfg.enable_upnp {
                match try_upnp_map(cfg.listen_port, 3600).await {
                    Ok(ext) => {
                        upnp_mapped = true;
                        if let Ok(mut g) = state.upnp_ext_ip.lock() {
                            *g = Some(ext.to_string());
                        }
                        tracing::info!("UPnP mapped port {} on external IP", cfg.listen_port);
                    }
                    Err(e) => {
                        tracing::warn!("UPnP unavailable ({e}); attempting NAT-PMP fallback");
                        if let Some(gw) = default_gateway_guess(local_ip) {
                            match try_natpmp_map(gw, cfg.listen_port, 3600).await {
                                Ok((ext_port, _)) => {
                                    upnp_mapped = true;
                                    if let Ok(mut g) = state.natpmp_port.lock() {
                                        *g = Some(ext_port);
                                    }
                                    tracing::info!("NAT-PMP mapped port {}", ext_port);
                                }
                                Err(ne) => tracing::warn!("NAT-PMP unavailable ({ne})"),
                            }
                        }
                    }
                }
            }

            let stun_addrs = probe_stun_servers(&bundled_stun_servers(6)).await;
            let reach = classify_reachability(&ReachabilityEvidence {
                local_ip: local_ip.map(IpAddr::V4),
                stun_observed_addrs: stun_addrs.clone(),
                autonat_dialback_successes: 0,
                autonat_distinct_peers: 0,
                upnp_mapped,
                all_probes_failed: stun_addrs.is_empty() && !upnp_mapped,
            });
            if let Ok(mut r) = state.reachability.lock() {
                *r = reach;
            }
            if let Ok(mut s) = state.stun_observed.lock() {
                *s = stun_addrs.iter().map(ToString::to_string).collect();
            }

            let tcp_bind = SocketAddr::from(([0, 0, 0, 0], cfg.listen_port));
            let listener = TcpListener::bind(tcp_bind)
                .await
                .with_context(|| format!("failed to bind TCP listener on {tcp_bind}"))?;

            let wt_port = cfg.listen_port.saturating_add(2);
            let wt_state = Arc::clone(&state);
            let wt_handler: Arc<dyn Fn(String) -> String + Send + Sync> = Arc::new(move |line| {
                let resp = handle_request_json(&wt_state, &line, "webtransport");
                serde_json::to_string(&resp).unwrap_or_else(|_| r#"{"ok":false}"#.to_string())
            });
            let wt_handle = match start_webtransport_server(wt_port, wt_handler).await {
                Ok((p, h)) => {
                    tracing::info!("WebTransport HTTP/3 RPC listening on UDP {p}");
                    Some(h)
                }
                Err(e) => {
                    tracing::warn!("WebTransport listener unavailable ({e}); continuing with TCP/libp2p");
                    None
                }
            };

            let mut swarm_opt = match build_overlay_swarm(&OverlayConfig {
                agent_version: format!("whinechat-node/{}", env!("CARGO_PKG_VERSION")),
                idle_timeout_sec: 45,
                dht_server_mode: true,
            })
            .await
            {
                Ok(mut s) => {
                    if let Ok(addr) = format!("/ip4/0.0.0.0/tcp/{libp2p_port}").parse() {
                        let _ = s.listen_on(addr);
                    }
                    if let Ok(addr) = format!("/ip4/0.0.0.0/udp/{libp2p_port}/quic-v1").parse() {
                        let _ = s.listen_on(addr);
                    }
                    // Bootstrap Kademlia from bundled libp2p multiaddrs in instances.json.
                    for raw in bundled_instances_by_kind("libp2p", 5) {
                        if let Ok(mut ma) = raw.parse::<libp2p::Multiaddr>() {
                            if let Some(libp2p::multiaddr::Protocol::P2p(pid)) = ma.pop() {
                                s.behaviour_mut().kad.add_address(&pid, ma);
                            }
                        }
                    }
                    let _ = s.behaviour_mut().kad.bootstrap();
                    tracing::info!("libp2p overlay swarm started on port {}", libp2p_port);
                    Some(s)
                }
                Err(e) => {
                    tracing::warn!("libp2p swarm init failed ({e}); continuing with TCP mailbox daemon");
                    None
                }
            };

            write_runtime_status(&state);
            tracing::info!(
                "WhineChat node {} listening on TCP {} (libp2p {})",
                id.short_fingerprint,
                cfg.listen_port,
                libp2p_port
            );

            let mut tick = tokio::time::interval(Duration::from_secs(30));
            let shutdown = wait_for_shutdown();
            tokio::pin!(shutdown);

            loop {
                if let Some(swarm) = swarm_opt.as_mut() {
                    tokio::select! {
                        accepted = listener.accept() => {
                            if let Ok((stream, _)) = accepted {
                                let st = Arc::clone(&state);
                                tokio::spawn(async move { handle_client(stream, st).await });
                            }
                        }
                        event = swarm.select_next_some() => {
                            if let libp2p::swarm::SwarmEvent::Behaviour(ev) = event {
                                match ev {
                                    WhineChatBehaviourEvent::Identify(libp2p::identify::Event::Received { peer_id, .. }) => {
                                        if let Ok(mut sp) = state.seen_peers.lock() {
                                            sp.insert(peer_id.to_string());
                                        }
                                    }
                                    WhineChatBehaviourEvent::Mdns(libp2p::mdns::Event::Discovered(list)) => {
                                        if let Ok(mut sp) = state.seen_peers.lock() {
                                            for (pid, addr) in list {
                                                sp.insert(pid.to_string());
                                                swarm.behaviour_mut().kad.add_address(&pid, addr);
                                            }
                                        }
                                    }
                                    WhineChatBehaviourEvent::Autonat(libp2p::autonat::Event::OutboundProbe(libp2p::autonat::OutboundProbeEvent::Response { peer, .. })) => {
                                        if let Ok(mut ap) = state.autonat_peers.lock() {
                                            ap.insert(peer.to_string());
                                        }
                                    }
                                    WhineChatBehaviourEvent::Autonat(libp2p::autonat::Event::StatusChanged { new, .. }) => {
                                        if matches!(new, libp2p::autonat::NatStatus::Public(_)) {
                                            if let Ok(mut r) = state.reachability.lock() {
                                                *r = ReachabilityClass::PublicIpv4;
                                            }
                                        }
                                    }
                                    _ => {}
                                }
                            }
                        }
                        _ = tick.tick() => {
                            write_runtime_status(&state);
                            if cfg.publish_as_public_bridge {
                                let st = Arc::clone(&state);
                                tokio::spawn(async move { sync_ntfy_bridge(st).await });
                            }
                        }
                        _ = &mut shutdown => {
                            break;
                        }
                    }
                } else {
                    tokio::select! {
                        accepted = listener.accept() => {
                            if let Ok((stream, _)) = accepted {
                                let st = Arc::clone(&state);
                                tokio::spawn(async move { handle_client(stream, st).await });
                            }
                        }
                        _ = tick.tick() => {
                            write_runtime_status(&state);
                        }
                        _ = &mut shutdown => {
                            break;
                        }
                    }
                }
            }

            if let Some(h) = wt_handle {
                h.abort();
            }
            if cfg.enable_upnp && upnp_mapped {
                let _ = try_upnp_unmap(cfg.listen_port).await;
            }
            write_runtime_status(&state);
            tracing::info!("Shutting down cleanly.");
        }
    }

    Ok(())
}
