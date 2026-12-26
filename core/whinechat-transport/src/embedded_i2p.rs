//! Embedded pure-Rust I2P router powered by `emissary-core 0.4.0` and
//! `emissary-util 0.4.0` (Tokio runtime). Exposes a local SAMv3 bridge on
//! `127.0.0.1:7656` so Android & desktop clients can use I2P without installing
//! a separate I2Pd app.

use emissary_core::router::Router;
use emissary_core::{Config, Ntcp2Config, SamConfig};
use emissary_util::runtime::tokio::Runtime as TokioRuntime;
use parking_lot::Mutex;
use std::fs;
use std::path::Path;
use std::sync::{Arc, OnceLock};
use tokio::sync::oneshot;
use whinechat_crypto::random_bytes;

#[derive(Default)]
struct I2pState {
    status: String, // "stopped" | "starting" | "running" | "error"
    router_id: String,
    sam_port: u16,
    error: String,
    stop_tx: Option<oneshot::Sender<()>>,
}

fn state() -> &'static Arc<Mutex<I2pState>> {
    static STATE: OnceLock<Arc<Mutex<I2pState>>> = OnceLock::new();
    STATE.get_or_init(|| {
        Arc::new(Mutex::new(I2pState {
            status: "stopped".to_string(),
            sam_port: 7656,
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
            .thread_name("wc-emissary-i2p")
            .build()
            .expect("emissary tokio runtime")
    })
}

fn load_or_create_key(path: &Path) -> [u8; 32] {
    if let Ok(bytes) = fs::read(path) {
        if bytes.len() == 32 {
            let mut out = [0u8; 32];
            out.copy_from_slice(&bytes);
            return out;
        }
    }
    let k = random_bytes::<32>();
    if let Some(p) = path.parent() {
        let _ = fs::create_dir_all(p);
    }
    let _ = fs::write(path, k);
    k
}

/// Starts the embedded I2P router with writable `data_dir` and SAMv3 listener
/// on `127.0.0.1:<sam_tcp_port>` (default `7656`).
pub fn i2p_start_embedded_on_ports(data_dir: &str, sam_tcp_port: u16, sam_udp_port: u16) -> String {
    let st = Arc::clone(state());
    {
        let g = st.lock();
        if g.status == "starting" || g.status == "running" {
            return i2p_status_json();
        }
    }

    let base = Path::new(data_dir);
    let _ = fs::create_dir_all(base);
    let static_key = load_or_create_key(&base.join("static.key"));
    let signing_key = load_or_create_key(&base.join("signing.key"));
    let iv = random_bytes::<16>();

    let cfg = Config {
        allow_local: false,
        ntcp2: Some(Ntcp2Config {
            ipv4: true,
            ipv4_host: None,
            ipv6: false,
            ipv6_host: None,
            iv,
            key: static_key,
            port: 0,
            publish: false,
            ml_kem: None,
            disable_pq: false,
        }),
        samv3_config: Some(SamConfig {
            host: "127.0.0.1".to_string(),
            tcp_port: sam_tcp_port,
            udp_port: sam_udp_port,
        }),
        signing_key: Some(signing_key),
        static_key: Some(static_key),
        ..Default::default()
    };

    let (stop_tx, stop_rx) = oneshot::channel::<()>();
    {
        let mut g = st.lock();
        g.status = "starting".to_string();
        g.sam_port = sam_tcp_port;
        g.error.clear();
        g.stop_tx = Some(stop_tx);
    }

    let st_task = Arc::clone(&st);
    shared_rt().spawn(async move {
        match Router::<TokioRuntime>::new(cfg, None, None).await {
            Ok((mut router, _events, _router_info)) => {
                let rid = router.router_id().to_string();
                {
                    let mut g = st_task.lock();
                    g.status = "running".to_string();
                    g.router_id = rid;
                }
                tokio::select! {
                    _ = &mut router => {}
                    _ = stop_rx => {
                        router.shutdown();
                    }
                }
                let mut g = st_task.lock();
                g.status = "stopped".to_string();
                g.stop_tx = None;
            }
            Err(e) => {
                let mut g = st_task.lock();
                g.status = "error".to_string();
                g.error = format!("{e:?}");
                g.stop_tx = None;
            }
        }
    });

    i2p_status_json()
}

pub fn i2p_start_embedded(data_dir: &str) -> String {
    i2p_start_embedded_on_ports(data_dir, 7656, 7655)
}

pub fn i2p_stop_embedded() {
    let tx = state().lock().stop_tx.take();
    if let Some(s) = tx {
        let _ = s.send(());
    }
    let mut g = state().lock();
    g.status = "stopped".to_string();
    g.router_id.clear();
}

pub fn i2p_status_json() -> String {
    let g = state().lock();
    serde_json::json!({
        "status": g.status,
        "running": g.status == "running",
        "router_id": g.router_id,
        "sam_port": g.sam_port,
        "error": g.error,
    })
    .to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn emissary_i2p_starts_and_stops_cleanly() {
        let dir = std::env::temp_dir().join(format!("wc-i2p-test-{}", std::process::id()));
        let _ = i2p_start_embedded_on_ports(dir.to_str().unwrap(), 0, 0);
        tokio::time::sleep(std::time::Duration::from_millis(600)).await;
        let st: serde_json::Value = serde_json::from_str(&i2p_status_json()).unwrap();
        assert!(
            st["status"] == "running" || st["status"] == "starting",
            "unexpected i2p status: {st}"
        );
        i2p_stop_embedded();
        let _ = std::fs::remove_dir_all(dir);
    }
}
