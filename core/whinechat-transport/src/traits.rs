use async_trait::async_trait;
use serde::{Deserialize, Serialize};
use thiserror::Error;

#[derive(Debug, Error)]
pub enum TransportError {
    #[error("unreachable: {0}")]
    Unreachable(String),
    #[error("dns failure: {0}")]
    DnsFailure(String),
    #[error("tls reset or sni block: {0}")]
    TlsReset(String),
    #[error("timeout")]
    Timeout,
    #[error("throttled or rate limited")]
    RateLimited,
    #[error("payload too large")]
    PayloadTooLarge,
    #[error("io error: {0}")]
    Io(String),
    #[error("unavailable on this platform: {0}")]
    Unavailable(String),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub enum TransportId {
    DirectTcp,
    DirectQuic,
    MdnsLan,
    BleMesh,
    BleCodedPhy,
    WifiAware,
    WifiDirect,
    UsbLan,
    Libp2pOverlay,
    MainlineDht,
    BtTracker,
    NostrWss,
    WebSocketTls,
    WebRtcStun,
    WebTransportHttp3,
    HttpsLongPoll,
    MqttTls,
    NtfyPubSub,
    DohDot,
    DnsTunnel,
    TorPt,
    I2pSam,
    Yggdrasil,
    LoraMeshtastic,
    OobQr,
    OobNfc,
    OobAudio,
    OobFile,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum FingerprintRisk {
    VeryLow,
    Low,
    Medium,
    High,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CostEstimate {
    pub battery_score: u8,
    pub data_overhead_pct: u16,
    pub latency_ms_est: u32,
    pub requires_internet: bool,
    pub helper_mobile_allowed: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TransportHealth {
    pub working: bool,
    pub last_rtt_ms: u32,
    pub success_rate: f32,
    pub last_error: String,
    pub stage: u8,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TransportFrame {
    pub topic: [u8; 32],
    pub payload: Vec<u8>,
    pub hop_limit: u8,
    pub via_transport: TransportId,
}

/// Every transport sits behind this single pluggable interface so modules can
/// be added, disabled, rotated, or swapped without modifying upper layers.
#[async_trait]
pub trait Transport: Send + Sync {
    fn id(&self) -> TransportId;
    fn display_name(&self) -> &'static str;
    fn escalation_stage(&self) -> u8;
    fn cost_estimate(&self) -> CostEstimate;
    fn fingerprint_risk(&self) -> FingerprintRisk;

    async fn connect(&self) -> Result<(), TransportError>;
    async fn send(&self, frame: &TransportFrame) -> Result<(), TransportError>;
    async fn recv(&self, topic: &[u8; 32]) -> Result<Vec<TransportFrame>, TransportError>;
    async fn probe_health(&self) -> TransportHealth;
}
