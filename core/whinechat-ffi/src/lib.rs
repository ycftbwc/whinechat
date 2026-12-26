#![allow(clippy::too_many_arguments)]
//! UniFFI 0.29.5 facade exposing the shared WhineChat Rust core to Android.

uniffi::setup_scaffolding!();

#[derive(uniffi::Record, Clone, Debug)]
pub struct CoreDutyCycle {
    pub scan_interval_sec: u32,
    pub scan_window_ms: u32,
    pub advertise_interval_ms: u32,
    pub use_hardware_pending_intent: bool,
    pub allow_wifi_upgrade: bool,
    pub est_wakeups_per_hour: u32,
    pub est_battery_pct_per_day: f32,
}

#[derive(uniffi::Record, Clone, Debug)]
pub struct CoreIdentitySummary {
    pub ed25519_pubkey_hex: String,
    pub x25519_pubkey_hex: String,
    pub short_fingerprint: String,
}

#[uniffi::export]
pub fn core_version() -> String {
    env!("CARGO_PKG_VERSION").to_string()
}

#[uniffi::export]
pub fn hardware_aes_enabled() -> bool {
    whinechat_crypto::hardware_aes_available()
}

#[uniffi::export]
pub fn generate_identity_summary() -> CoreIdentitySummary {
    let kp = whinechat_crypto::IdentityKeypair::generate();
    CoreIdentitySummary {
        ed25519_pubkey_hex: hex::encode(kp.ed25519_public()),
        x25519_pubkey_hex: hex::encode(kp.x25519_public()),
        short_fingerprint: kp.short_fingerprint(),
    }
}

#[uniffi::export]
pub fn generate_recovery_phrase() -> String {
    whinechat_crypto::generate_recovery_mnemonic().unwrap_or_default()
}

#[uniffi::export]
pub fn derive_rendezvous_topic_hex(tag: String, geohash_cell: Option<String>, epoch_day: u64) -> String {
    let topic = whinechat_protocol::derive_rendezvous_topic(&tag, geohash_cell.as_deref(), epoch_day);
    hex::encode(topic)
}

#[uniffi::export]
pub fn normalize_tag_core(raw: String) -> String {
    whinechat_protocol::normalize_tag(&raw)
}

#[uniffi::export]
pub fn build_ble_beacon_hex(epoch_key_hex: String, epoch_slot: u64, caps: u8, hop_hint: u8) -> String {
    let mut key = [0u8; 32];
    if let Ok(decoded) = hex::decode(epoch_key_hex) {
        let len = decoded.len().min(32);
        key[..len].copy_from_slice(&decoded[..len]);
    }
    hex::encode(whinechat_mesh::build_rotating_beacon(&key, epoch_slot, caps, hop_hint))
}

#[uniffi::export]
pub fn compute_mesh_duty_cycle(
    mode_index: u8,
    screen_on: bool,
    charging: bool,
    on_unmetered_wifi: bool,
    battery_pct: u8,
    battery_saver: bool,
    moving_recently: bool,
    neighbor_count: u16,
) -> CoreDutyCycle {
    let mode = match mode_index {
        0 => whinechat_mesh::MeshMode::Off,
        1 => whinechat_mesh::MeshMode::Minimal,
        3 => whinechat_mesh::MeshMode::MeshPlus,
        _ => whinechat_mesh::MeshMode::Default,
    };
    let state = whinechat_mesh::DevicePowerState {
        screen_on,
        charging,
        on_unmetered_wifi,
        battery_pct,
        battery_saver,
        low_battery_off_threshold: 10,
        moving_recently,
        neighbor_count,
        device_class_throttled: false,
    };
    let plan = whinechat_mesh::compute_duty_cycle(mode, &state);
    CoreDutyCycle {
        scan_interval_sec: plan.scan_interval_sec,
        scan_window_ms: plan.scan_window_ms,
        advertise_interval_ms: plan.advertise_interval_ms,
        use_hardware_pending_intent: plan.use_hardware_pending_intent,
        allow_wifi_upgrade: plan.allow_wifi_upgrade,
        est_wakeups_per_hour: plan.est_wakeups_per_hour,
        est_battery_pct_per_day: plan.est_battery_pct_per_day,
    }
}

#[uniffi::export]
pub fn verify_totp(secret_base32: String, code: String) -> bool {
    whinechat_crypto::verify_totp_code(&secret_base32, &code).unwrap_or(false)
}
