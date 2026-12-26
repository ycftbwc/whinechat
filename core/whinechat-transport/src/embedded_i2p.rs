//! Embedded pure-Rust I2P router powered directly by `emissary-core 0.4.0`
//! with an inline Tokio runtime adapter (avoiding `emissary-util`, which pulls
//! `reqwest/default-tls` -> `openssl-sys` and breaks Android NDK builds).
//! Exposes a local SAMv3 bridge on `127.0.0.1:7656`.

use emissary_core::router::Router;
use emissary_core::runtime::{
    AsyncRead, AsyncWrite, Counter, Gauge, Histogram, Instant as InstantT, JoinSet, MetricType,
    MetricsHandle, Runtime as RuntimeT, TcpListener, TcpStream, UdpSocket,
};
use emissary_core::{Config, Ntcp2Config, SamConfig};
use flate2::write::{GzDecoder, GzEncoder};
use flate2::Compression;
use futures::{AsyncRead as _, AsyncWrite as _, Stream};
use parking_lot::Mutex;
use rand10::{CryptoRng, RngExt};
use socket2::{Domain, Protocol, Socket, Type};
use std::fs;
use std::future::Future;
use std::io::Write;
use std::net::SocketAddr;
use std::path::Path;
use std::pin::{pin, Pin};
use std::sync::{Arc, OnceLock};
use std::task::{Context, Poll, Waker};
use std::time::{Duration, SystemTime};
use tokio::io::ReadBuf;
use tokio::sync::oneshot;
use tokio::time::{Instant, Sleep};
use tokio::{net, task};
use tokio_util::compat::{Compat, TokioAsyncReadCompatExt, TokioAsyncWriteCompatExt};
use whinechat_crypto::random_bytes;

#[derive(Default, Clone)]
pub struct TokioRuntime;

pub struct InlineTcpStream(Compat<net::TcpStream>);

impl InlineTcpStream {
    fn new(stream: net::TcpStream) -> Self {
        let s = TokioAsyncReadCompatExt::compat(stream).into_inner();
        Self(TokioAsyncWriteCompatExt::compat_write(s))
    }
}

impl AsyncRead for InlineTcpStream {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut [u8],
    ) -> Poll<emissary_core::Result<usize>> {
        match futures::ready!(pin!(&mut self.0).poll_read(cx, buf)) {
            Ok(n) => Poll::Ready(Ok(n)),
            Err(e) => Poll::Ready(Err(emissary_core::Error::Custom(e.to_string()))),
        }
    }
}

impl AsyncWrite for InlineTcpStream {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<emissary_core::Result<usize>> {
        match futures::ready!(pin!(&mut self.0).poll_write(cx, buf)) {
            Ok(n) => Poll::Ready(Ok(n)),
            Err(e) => Poll::Ready(Err(emissary_core::Error::Custom(e.to_string()))),
        }
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<emissary_core::Result<()>> {
        match futures::ready!(pin!(&mut self.0).poll_flush(cx)) {
            Ok(()) => Poll::Ready(Ok(())),
            Err(e) => Poll::Ready(Err(emissary_core::Error::Custom(e.to_string()))),
        }
    }

    fn poll_close(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<emissary_core::Result<()>> {
        match futures::ready!(pin!(&mut self.0).poll_close(cx)) {
            Ok(()) => Poll::Ready(Ok(())),
            Err(e) => Poll::Ready(Err(emissary_core::Error::Custom(e.to_string()))),
        }
    }
}

impl TcpStream for InlineTcpStream {
    async fn connect(address: SocketAddr) -> Option<Self> {
        let res = tokio::time::timeout(Duration::from_secs(10), net::TcpStream::connect(address)).await;
        match res {
            Ok(Ok(stream)) => {
                stream.set_nodelay(true).ok()?;
                Some(Self::new(stream))
            }
            _ => None,
        }
    }
}

pub struct InlineTcpListener(net::TcpListener);

impl TcpListener<InlineTcpStream> for InlineTcpListener {
    async fn bind(address: SocketAddr) -> Option<Self> {
        let socket = match address {
            SocketAddr::V4(_) => Socket::new(Domain::IPV4, Type::STREAM, Some(Protocol::TCP)).ok()?,
            SocketAddr::V6(_) => {
                let s = Socket::new(Domain::IPV6, Type::STREAM, Some(Protocol::TCP)).ok()?;
                s.set_only_v6(true).ok()?;
                s
            }
        };
        socket.set_reuse_address(true).ok()?;
        socket.set_nonblocking(true).ok()?;
        socket.bind(&address.into()).ok()?;
        socket.listen(128).ok()?;
        net::TcpListener::from_std(std::net::TcpListener::from(socket))
            .ok()
            .map(Self)
    }

    fn poll_accept(&mut self, cx: &mut Context<'_>) -> Poll<Option<(InlineTcpStream, SocketAddr)>> {
        loop {
            match futures::ready!(self.0.poll_accept(cx)) {
                Err(_) => return Poll::Ready(None),
                Ok((stream, addr)) => {
                    if stream.set_nodelay(true).is_ok() {
                        return Poll::Ready(Some((InlineTcpStream::new(stream), addr)));
                    }
                }
            }
        }
    }

    fn local_address(&self) -> Option<SocketAddr> {
        self.0.local_addr().ok()
    }
}

#[derive(Clone)]
pub struct InlineUdpSocket {
    socket: Arc<net::UdpSocket>,
    mtu: usize,
}

impl UdpSocket for InlineUdpSocket {
    fn bind(address: SocketAddr) -> impl Future<Output = Option<Self>> {
        Self::bind_with_mtu(address, 1500)
    }

    fn bind_with_mtu(address: SocketAddr, mtu: usize) -> impl Future<Output = Option<Self>> {
        async move {
            let socket = match address {
                SocketAddr::V4(_) => Socket::new(Domain::IPV4, Type::DGRAM, Some(Protocol::UDP)).ok()?,
                SocketAddr::V6(_) => {
                    let s = Socket::new(Domain::IPV6, Type::DGRAM, Some(Protocol::UDP)).ok()?;
                    s.set_only_v6(true).ok()?;
                    s
                }
            };
            socket.set_nonblocking(true).ok()?;
            socket.bind(&address.into()).ok()?;
            Some(Self {
                socket: Arc::new(net::UdpSocket::from_std(std::net::UdpSocket::from(socket)).ok()?),
                mtu,
            })
        }
    }

    fn send_to(&mut self, buf: &[u8], target: SocketAddr) -> impl Future<Output = Option<usize>> {
        async move { self.socket.send_to(buf, target).await.ok() }
    }

    fn recv_from(&mut self, buf: &mut [u8]) -> impl Future<Output = Option<(usize, SocketAddr)>> {
        async move { self.socket.recv_from(buf).await.ok() }
    }

    fn poll_send_to(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
        target: SocketAddr,
    ) -> Poll<Option<usize>> {
        Poll::Ready(futures::ready!(self.socket.poll_send_to(cx, buf, target)).ok())
    }

    fn poll_recv_from(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut [u8],
    ) -> Poll<Option<(usize, SocketAddr)>> {
        let mut rbuf = ReadBuf::new(buf);
        match futures::ready!(self.socket.poll_recv_from(cx, &mut rbuf)) {
            Err(_) => Poll::Ready(None),
            Ok(from) => Poll::Ready(Some((rbuf.filled().len(), from))),
        }
    }

    fn local_address(&self) -> Option<SocketAddr> {
        self.socket.local_addr().ok()
    }

    fn mtu(&self) -> usize {
        self.mtu
    }
}

pub struct InlineJoinSet<T>(task::JoinSet<T>, Option<Waker>);

impl<T: Send + 'static> JoinSet<T> for InlineJoinSet<T> {
    fn is_empty(&self) -> bool {
        self.0.is_empty()
    }

    fn len(&self) -> usize {
        self.0.len()
    }

    fn push<F>(&mut self, future: F)
    where
        F: Future<Output = T> + Send + 'static,
        F::Output: Send,
    {
        let _ = self.0.spawn(future);
        if let Some(w) = self.1.take() {
            w.wake_by_ref();
        }
    }
}

impl<T: Send + 'static> Stream for InlineJoinSet<T> {
    type Item = T;

    fn poll_next(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        match self.0.poll_join_next(cx) {
            Poll::Pending | Poll::Ready(None) => {
                self.1 = Some(cx.waker().clone());
                Poll::Pending
            }
            Poll::Ready(Some(Err(_))) => Poll::Ready(None),
            Poll::Ready(Some(Ok(v))) => Poll::Ready(Some(v)),
        }
    }
}

#[derive(Debug, Copy, Clone)]
pub struct InlineInstant(Instant);

impl InstantT for InlineInstant {
    fn elapsed(&self) -> Duration {
        self.0.elapsed()
    }
}

#[derive(Clone)]
struct NoopMetric;

impl Counter for NoopMetric {
    fn increment(&mut self, _: usize) {}
    fn increment_with_label(&mut self, _: usize, _: &str, _: &str) {}
}

impl Gauge for NoopMetric {
    fn increment(&mut self, _: usize) {}
    fn decrement(&mut self, _: usize) {}
}

impl Histogram for NoopMetric {
    fn record(&mut self, _: f64) {}
}

#[derive(Clone)]
pub struct NoopMetricsHandle;

impl MetricsHandle for NoopMetricsHandle {
    fn counter(&self, _: &'static str) -> impl Counter {
        NoopMetric
    }

    fn gauge(&self, _: &'static str) -> impl Gauge {
        NoopMetric
    }

    fn histogram(&self, _: &'static str) -> impl Histogram {
        NoopMetric
    }
}

impl RuntimeT for TokioRuntime {
    type TcpStream = InlineTcpStream;
    type UdpSocket = InlineUdpSocket;
    type TcpListener = InlineTcpListener;
    type JoinSet<T: Send + 'static> = InlineJoinSet<T>;
    type MetricsHandle = NoopMetricsHandle;
    type Instant = InlineInstant;
    type Timer = Pin<Box<Sleep>>;

    fn spawn<F>(future: F)
    where
        F: Future + Send + 'static,
        F::Output: Send,
    {
        tokio::spawn(future);
    }

    fn time_since_epoch() -> Duration {
        SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
    }

    fn now() -> Self::Instant {
        InlineInstant(Instant::now())
    }

    fn rng() -> impl CryptoRng + RngExt {
        rand10::rng()
    }

    fn join_set<T: Send + 'static>() -> Self::JoinSet<T> {
        InlineJoinSet(task::JoinSet::<T>::new(), None)
    }

    fn register_metrics(_: Vec<MetricType>, _: Option<u16>) -> Self::MetricsHandle {
        NoopMetricsHandle
    }

    fn timer(duration: Duration) -> Self::Timer {
        Box::pin(tokio::time::sleep(duration))
    }

    async fn delay(duration: Duration) {
        tokio::time::sleep(duration).await;
    }

    fn gzip_compress(bytes: impl AsRef<[u8]>) -> Option<Vec<u8>> {
        let mut e = GzEncoder::new(Vec::new(), Compression::default());
        e.write_all(bytes.as_ref()).ok()?;
        e.finish().ok()
    }

    fn gzip_decompress(bytes: impl AsRef<[u8]>) -> Option<Vec<u8>> {
        let mut e = GzDecoder::new(Vec::new());
        e.write_all(bytes.as_ref()).ok()?;
        e.finish().ok()
    }
}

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
