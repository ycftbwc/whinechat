//! WhineChat headless Always-on Full Node binary for Linux (x86_64 & ARM64/Pi).
//!
//! Runs under its own node-only keypair (never the user's personal identity
//! keys) with strict default caps and zero traffic-metadata logs by default.

use anyhow::{bail, Context, Result};
use clap::{Parser, Subcommand};
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};
use whinechat_crypto::IdentityKeypair;
use whinechat_node_core::{
    classify_reachability, try_upnp_map, NodeCaps, NodeServiceController, NodeTier,
    ReachabilityEvidence,
};
use whinechat_protocol::{ContactCard, UpdateManifest};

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
    /// Show an offline pairing code for linking with the Android app.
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
    /// Run basic local self-checks.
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
            max_daily_relay_mb: 512,
            max_mailbox_mb: 128,
            max_active_circuits: 32,
            publish_as_public_bridge: false,
            log_traffic_metadata: false,
        }
    }
}

#[derive(Debug, Serialize, Deserialize)]
struct StoredNodeIdentity {
    seed_hex: String,
    ed25519_pubkey_hex: String,
    x25519_pubkey_hex: String,
    short_fingerprint: String,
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
            let ev = ReachabilityEvidence {
                local_ip: None,
                stun_observed_addrs: vec![],
                autonat_dialback_successes: 0,
                autonat_distinct_peers: 0,
                upnp_mapped: false,
                all_probes_failed: false,
            };
            let reach = classify_reachability(&ev);
            println!("Node: Node#{} (Always-on Full Node)", id.short_fingerprint);
            println!("Listen port: {} (UPnP: {})", cfg.listen_port, cfg.enable_upnp);
            println!("Reachability: {:?} (run live peer probe when online)", reach);
            println!(
                "Caps: {} MB/day relay, {} MB mailbox, {} circuits",
                cfg.max_daily_relay_mb, cfg.max_mailbox_mb, cfg.max_active_circuits
            );
            println!("Traffic-metadata logging: {}", if cfg.log_traffic_metadata { "on" } else { "off (default)" });
        }
        Commands::Pair => {
            let (id, _) = load_or_create_node_identity(&cli.data_dir)?;
            let code = format!("WC-{}-{}", id.short_fingerprint, cfg.listen_port);
            println!("Offline pairing code: {code}");
            println!("Node public key: {}", id.ed25519_pubkey_hex);
            println!("Enter this code in the Android app under Settings -> Linked devices and nodes.");
        }
        Commands::ExportCard => {
            let (id, kp) = load_or_create_node_identity(&cli.data_dir)?;
            let card = ContactCard::sign(
                &kp,
                kp.x25519_public(),
                &format!("Node#{}", id.short_fingerprint),
                vec![format!("port:{}", cfg.listen_port)],
                std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)?
                    .as_secs(),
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
            println!("Update manifest verified for {} ({}) -> SHA256 {}", m.version, m.target, m.sha256_hex);
            if !cfg.auto_update {
                println!("Auto-update is disabled. Install manually after verifying checksums.");
            }
        }
        Commands::Doctor => {
            let (id, _) = load_or_create_node_identity(&cli.data_dir)?;
            println!("OK: Node#{}", id.short_fingerprint);
            println!("OK: Hardware AES available = {}", whinechat_crypto::hardware_aes_available());
            println!("OK: Data dir = {}", cli.data_dir.display());
            if cfg.enable_upnp {
                match try_upnp_map(cfg.listen_port, 300).await {
                    Ok(ip) => println!("OK: UPnP external IP = {ip}"),
                    Err(e) => println!("WARN: UPnP unavailable ({e})"),
                }
            }
        }
        Commands::Run => {
            let (id, _) = load_or_create_node_identity(&cli.data_dir)?;
            let _ctrl = NodeServiceController::new(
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
            if cfg.log_traffic_metadata {
                bail!("Traffic metadata logging is discouraged and disabled by default.");
            }
            if cfg.enable_upnp {
                match try_upnp_map(cfg.listen_port, 3600).await {
                    Ok(ext) => tracing::info!("UPnP mapped port {} on {}", cfg.listen_port, ext),
                    Err(e) => tracing::warn!("UPnP unavailable ({e}); continuing in listener/relay mode"),
                }
            }
            tracing::info!("WhineChat node {} listening on port {}", id.short_fingerprint, cfg.listen_port);
            tokio::signal::ctrl_c().await?;
            tracing::info!("Shutting down cleanly.");
        }
    }

    Ok(())
}
