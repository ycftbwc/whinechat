//! Embedded pure-Rust Tor client powered by `arti-client 0.49.0` (`tokio` +
//! `rustls` + `static-sqlite`). Provides on-demand censored-network egress
//! without requiring the user to install Orbot.

use crate::ensure_rustls_ring_provider;
use arti_client::config::TorClientConfigBuilder;
use arti_client::{TorClient, TorClientConfig};
use parking_lot::Mutex;
use std::path::Path;
use std::sync::{Arc, OnceLock};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::task::JoinHandle;
use tokio_rustls::TlsConnector;
use tor_rtcompat::PreferredRuntime;

#[derive(Default)]
struct TorState {
    status: String, // "stopped" | "bootstrapping" | "ready" | "error"
    progress_pct: i32,
    error: String,
    client: Option<Arc<TorClient<PreferredRuntime>>>,
    task: Option<JoinHandle<()>>,
}

fn state() -> &'static Arc<Mutex<TorState>> {
    static STATE: OnceLock<Arc<Mutex<TorState>>> = OnceLock::new();
    STATE.get_or_init(|| {
        Arc::new(Mutex::new(TorState {
            status: "stopped".to_string(),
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
            .thread_name("wc-arti-tor")
            .build()
            .expect("arti tokio runtime")
    })
}

fn build_tor_config(data_dir: &str) -> Result<TorClientConfig, String> {
    let base = Path::new(data_dir);
    let state_dir = base.join("state");
    let cache_dir = base.join("cache");
    std::fs::create_dir_all(&state_dir).map_err(|e| format!("tor state dir error: {e}"))?;
    std::fs::create_dir_all(&cache_dir).map_err(|e| format!("tor cache dir error: {e}"))?;
    TorClientConfigBuilder::from_directories(&state_dir, &cache_dir)
        .build()
        .map_err(|e| format!("tor dir config error: {e}"))
}

/// Starts bootstrapping the embedded Arti Tor client into writable `data_dir`.
/// Returns immediately with the current status JSON while bootstrap runs in the
/// background.
pub fn tor_start_embedded(data_dir: &str) -> String {
    ensure_rustls_ring_provider();
    let st = Arc::clone(state());
    {
        let g = st.lock();
        if g.status == "bootstrapping" || g.status == "ready" {
            return tor_status_json();
        }
    }

    let cfg = match build_tor_config(data_dir) {
        Ok(c) => c,
        Err(e) => {
            let mut g = st.lock();
            g.status = "error".to_string();
            g.error = e;
            return tor_status_json();
        }
    };

    {
        let mut g = st.lock();
        g.status = "bootstrapping".to_string();
        g.progress_pct = 5;
        g.error.clear();
    }

    let st_task = Arc::clone(&st);
    let handle = shared_rt().spawn(async move {
        let client_res = TorClient::builder()
            .config(cfg)
            .create_unbootstrapped_async()
            .await;
        let client = match client_res {
            Ok(c) => c,
            Err(e) => {
                let mut g = st_task.lock();
                g.status = "error".to_string();
                g.error = format!("{e}");
                return;
            }
        };

        let prog_client = Arc::clone(&client);
        let prog_state = Arc::clone(&st_task);
        let prog_task = tokio::spawn(async move {
            loop {
                tokio::time::sleep(std::time::Duration::from_secs(1)).await;
                let bs = prog_client.bootstrap_status();
                let pct = (bs.as_frac() * 100.0).round().clamp(0.0, 100.0) as i32;
                let mut g = prog_state.lock();
                if g.status != "bootstrapping" {
                    break;
                }
                g.progress_pct = pct;
                if bs.ready_for_traffic() {
                    break;
                }
            }
        });

        match client.bootstrap().await {
            Ok(()) => {
                let mut g = st_task.lock();
                g.status = "ready".to_string();
                g.progress_pct = 100;
                g.client = Some(client);
                g.error.clear();
            }
            Err(e) => {
                let mut g = st_task.lock();
                g.status = "error".to_string();
                g.error = format!("{e}");
            }
        }
        prog_task.abort();
    });

    st.lock().task = Some(handle);
    tor_status_json()
}

pub fn tor_stop_embedded() {
    let mut g = state().lock();
    if let Some(t) = g.task.take() {
        t.abort();
    }
    g.client = None;
    g.status = "stopped".to_string();
    g.progress_pct = 0;
    g.error.clear();
}

pub fn tor_status_json() -> String {
    let g = state().lock();
    serde_json::json!({
        "status": g.status,
        "progress_pct": g.progress_pct,
        "ready": g.status == "ready" && g.client.is_some(),
        "error": g.error,
    })
    .to_string()
}

#[allow(deprecated)]
fn tls_client_config() -> Arc<rustls::ClientConfig> {
    let mut roots = rustls::RootCertStore::empty();
    roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    Arc::new(
        rustls::ClientConfig::builder_with_provider(Arc::new(
            rustls::crypto::ring::default_provider(),
        ))
        .with_safe_default_protocol_versions()
        .expect("tls versions")
        .with_root_certificates(roots)
        .with_no_client_auth(),
    )
}

/// Sends an HTTP/1.1 request over the active embedded Arti Tor circuit (with
/// optional rustls TLS termination inside the Tor stream).
pub fn tor_http_request_blocking(
    method: &str,
    url_str: &str,
    body: &str,
    content_type: &str,
) -> Result<String, String> {
    ensure_rustls_ring_provider();
    let client = state()
        .lock()
        .client
        .clone()
        .ok_or_else(|| "embedded tor not ready".to_string())?;
    let parsed = url::Url::parse(url_str).map_err(|e| format!("invalid url: {e}"))?;
    let use_tls = parsed.scheme() == "https";
    let host = parsed
        .host_str()
        .ok_or_else(|| "url missing host".to_string())?
        .to_string();
    let port = parsed.port_or_known_default().unwrap_or(if use_tls { 443 } else { 80 });
    let mut path = parsed.path().to_string();
    if path.is_empty() {
        path = "/".to_string();
    }
    if let Some(q) = parsed.query() {
        path.push('?');
        path.push_str(q);
    }

    let method = method.to_uppercase();
    let body_bytes = body.as_bytes().to_vec();
    let ct = content_type.to_string();

    shared_rt().block_on(async move {
        let mut req = format!(
            "{method} {path} HTTP/1.1\r\nHost: {host}\r\nUser-Agent: WhineChat/0.5\r\nConnection: close\r\n"
        );
        if !body_bytes.is_empty() {
            req.push_str(&format!(
                "Content-Type: {ct}\r\nContent-Length: {}\r\n",
                body_bytes.len()
            ));
        }
        req.push_str("\r\n");

        let stream = client
            .connect((host.as_str(), port))
            .await
            .map_err(|e| format!("tor connect failed: {e}"))?;

        let mut raw_resp = Vec::new();
        if use_tls {
            let server_name = rustls::pki_types::ServerName::try_from(host.clone())
                .map_err(|e| format!("invalid tls server name: {e}"))?;
            let connector = TlsConnector::from(tls_client_config());
            let mut tls = connector
                .connect(server_name, stream)
                .await
                .map_err(|e| format!("tor tls handshake failed: {e}"))?;
            tls.write_all(req.as_bytes())
                .await
                .map_err(|e| format!("tor write headers failed: {e}"))?;
            if !body_bytes.is_empty() {
                tls.write_all(&body_bytes)
                    .await
                    .map_err(|e| format!("tor write body failed: {e}"))?;
            }
            tls.flush().await.ok();
            tls.read_to_end(&mut raw_resp)
                .await
                .map_err(|e| format!("tor read failed: {e}"))?;
        } else {
            let mut s = stream;
            s.write_all(req.as_bytes())
                .await
                .map_err(|e| format!("tor write headers failed: {e}"))?;
            if !body_bytes.is_empty() {
                s.write_all(&body_bytes)
                    .await
                    .map_err(|e| format!("tor write body failed: {e}"))?;
            }
            s.flush().await.ok();
            s.read_to_end(&mut raw_resp)
                .await
                .map_err(|e| format!("tor read failed: {e}"))?;
        }

        let text = String::from_utf8_lossy(&raw_resp);
        if let Some((_hdr, resp_body)) = text.split_once("\r\n\r\n") {
            Ok(resp_body.to_string())
        } else {
            Ok(text.to_string())
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tor_config_builder_and_stop_lifecycle() {
        let dir = std::env::temp_dir().join(format!("wc-tor-test-{}", std::process::id()));
        let cfg = build_tor_config(dir.to_str().unwrap()).expect("tor config builds");
        let _ = cfg;
        tor_stop_embedded();
        let st: serde_json::Value = serde_json::from_str(&tor_status_json()).unwrap();
        assert_eq!(st["status"], "stopped");
        let _ = std::fs::remove_dir_all(dir);
    }
}
