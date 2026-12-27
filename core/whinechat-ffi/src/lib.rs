#![allow(clippy::too_many_arguments)]
//! UniFFI 0.29.5 facade exposing the shared WhineChat Rust core to Android.

use base64::Engine as _;
use k256::schnorr::SigningKey as SchnorrSigningKey;
use sha2::{Digest, Sha256};

uniffi::setup_scaffolding!();

#[derive(uniffi::Record, Clone, Debug)]
pub struct CoreDutyCycle {
    pub scan_interval_sec: i32,
    pub scan_window_ms: i32,
    pub advertise_interval_ms: i32,
    pub use_hardware_pending_intent: bool,
    pub allow_wifi_upgrade: bool,
    pub est_wakeups_per_hour: i32,
    pub est_battery_pct_per_day: f32,
}

#[derive(uniffi::Record, Clone, Debug)]
pub struct CoreIdentitySummary {
    pub ed25519_pubkey_hex: String,
    pub x25519_pubkey_hex: String,
    pub short_fingerprint: String,
}

#[derive(uniffi::Record, Clone, Debug)]
pub struct CoreDerivedIdentity {
    pub seed_hex: String,
    pub ed25519_pubkey_hex: String,
    pub x25519_pubkey_hex: String,
    pub nostr_pubkey_hex: String,
    pub short_fingerprint: String,
}

fn decode_seed_or_random(seed_hex: &str) -> [u8; 32] {
    let clean = seed_hex.trim();
    if clean.len() == 64 {
        let mut out = [0u8; 32];
        if hex::decode_to_slice(clean, &mut out).is_ok() {
            return out;
        }
    }
    whinechat_crypto::random_bytes::<32>()
}

fn derive_nostr_signing_key(seed: &[u8; 32]) -> Option<SchnorrSigningKey> {
    let mut h = Sha256::new();
    h.update(b"whinechat-nostr-v1:");
    h.update(seed);
    let mut digest: [u8; 32] = h.finalize().into();
    if digest.iter().all(|b| *b == 0) {
        digest[0] = 1;
    }
    SchnorrSigningKey::from_bytes(&digest).ok()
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
pub fn derive_identity_from_seed(seed_hex: String) -> CoreDerivedIdentity {
    let seed = decode_seed_or_random(&seed_hex);
    let kp = whinechat_crypto::IdentityKeypair::from_seed_bytes(&seed)
        .unwrap_or_else(|_| whinechat_crypto::IdentityKeypair::generate());
    let nostr_pubkey_hex = derive_nostr_signing_key(&seed)
        .map(|sk| hex::encode(sk.verifying_key().to_bytes()))
        .unwrap_or_default();
    CoreDerivedIdentity {
        seed_hex: hex::encode(seed),
        ed25519_pubkey_hex: hex::encode(kp.ed25519_public()),
        x25519_pubkey_hex: hex::encode(kp.x25519_public()),
        nostr_pubkey_hex,
        short_fingerprint: kp.short_fingerprint(),
    }
}

#[uniffi::export]
pub fn sign_nostr_event_json(
    seed_hex: String,
    created_at: i64,
    kind: i32,
    tags_json: String,
    content: String,
) -> String {
    let created_at = created_at.max(0) as u64;
    let kind = kind.max(0) as u32;
    let clean = seed_hex.trim();
    if clean.len() != 64 {
        return String::new();
    }
    let mut seed = [0u8; 32];
    if hex::decode_to_slice(clean, &mut seed).is_err() {
        return String::new();
    }
    let Some(sk) = derive_nostr_signing_key(&seed) else {
        return String::new();
    };
    let pubkey_hex = hex::encode(sk.verifying_key().to_bytes());
    let tags: Vec<Vec<String>> = serde_json::from_str(&tags_json).unwrap_or_default();

    let canonical_val = serde_json::json!([0, pubkey_hex, created_at, kind, tags, content]);
    let Ok(canonical) = serde_json::to_string(&canonical_val) else {
        return String::new();
    };
    let id_bytes: [u8; 32] = Sha256::digest(canonical.as_bytes()).into();
    let id_hex = hex::encode(id_bytes);
    let aux_rand = whinechat_crypto::random_bytes::<32>();
    let Ok(sig) = sk.sign_raw(&id_bytes, &aux_rand) else {
        return String::new();
    };
    let sig_hex = hex::encode(sig.to_bytes());

    let event = serde_json::json!({
        "id": id_hex,
        "pubkey": pubkey_hex,
        "created_at": created_at,
        "kind": kind,
        "tags": tags,
        "content": content,
        "sig": sig_hex,
    });
    serde_json::to_string(&event).unwrap_or_default()
}

#[uniffi::export]
pub fn derive_shared_secret_hex(my_seed_hex: String, peer_x25519_pubkey_hex: String) -> String {
    let mut seed = [0u8; 32];
    let mut peer_pub = [0u8; 32];
    if my_seed_hex.trim().len() != 64 || peer_x25519_pubkey_hex.trim().len() != 64 {
        return String::new();
    }
    if hex::decode_to_slice(my_seed_hex.trim(), &mut seed).is_err()
        || hex::decode_to_slice(peer_x25519_pubkey_hex.trim(), &mut peer_pub).is_err()
    {
        return String::new();
    }
    let Ok(kp) = whinechat_crypto::IdentityKeypair::from_seed_bytes(&seed) else {
        return String::new();
    };
    let dh = kp.diffie_hellman(&peer_pub);
    let mut key = [0u8; 32];
    if whinechat_crypto::hkdf_sha256(b"whinechat-box-v1", &dh, b"aead-key", &mut key).is_err() {
        return String::new();
    }
    hex::encode(key)
}

#[uniffi::export]
pub fn encrypt_box_base64(key_hex: String, plaintext: String, aad: String) -> String {
    if key_hex.trim().len() != 64 {
        return String::new();
    }
    let mut key = [0u8; 32];
    if hex::decode_to_slice(key_hex.trim(), &mut key).is_err() {
        return String::new();
    }
    let padded = whinechat_crypto::pad_envelope(plaintext.as_bytes());
    let nonce = whinechat_crypto::random_bytes::<12>();
    let Ok(packet) = whinechat_crypto::aead_encrypt(&key, &nonce, aad.as_bytes(), &padded, None) else {
        return String::new();
    };
    base64::engine::general_purpose::STANDARD.encode(packet)
}

#[uniffi::export]
pub fn decrypt_box_base64(key_hex: String, encoded: String, aad: String) -> String {
    if key_hex.trim().len() != 64 {
        return String::new();
    }
    let mut key = [0u8; 32];
    if hex::decode_to_slice(key_hex.trim(), &mut key).is_err() {
        return String::new();
    }
    let Ok(packet) = base64::engine::general_purpose::STANDARD.decode(encoded.trim()) else {
        return String::new();
    };
    let Ok(padded) = whinechat_crypto::aead_decrypt(&key, aad.as_bytes(), &packet) else {
        return String::new();
    };
    let Ok(plain) = whinechat_crypto::unpad_envelope(&padded) else {
        return String::new();
    };
    String::from_utf8(plain).unwrap_or_default()
}

#[uniffi::export]
pub fn generate_recovery_phrase() -> String {
    whinechat_crypto::generate_recovery_mnemonic().unwrap_or_default()
}

#[uniffi::export]
pub fn generate_totp_secret_base32() -> String {
    let bytes = whinechat_crypto::random_bytes::<20>();
    base32::encode(base32::Alphabet::Rfc4648 { padding: false }, &bytes)
}

#[uniffi::export]
pub fn derive_rendezvous_topic_hex(tag: String, geohash_cell: Option<String>, epoch_day: i64) -> String {
    let topic = whinechat_protocol::derive_rendezvous_topic(&tag, geohash_cell.as_deref(), epoch_day.max(0) as u64);
    hex::encode(topic)
}

#[uniffi::export]
pub fn normalize_tag_core(raw: String) -> String {
    whinechat_protocol::normalize_tag(&raw)
}

#[uniffi::export]
pub fn build_ble_beacon_hex(epoch_key_hex: String, epoch_slot: i64, caps: i32, hop_hint: i32) -> String {
    let mut key = [0u8; 32];
    if let Ok(decoded) = hex::decode(epoch_key_hex) {
        let len = decoded.len().min(32);
        key[..len].copy_from_slice(&decoded[..len]);
    }
    hex::encode(whinechat_mesh::build_rotating_beacon(
        &key,
        epoch_slot.max(0) as u64,
        caps.clamp(0, 255) as u8,
        hop_hint.clamp(0, 255) as u8,
    ))
}

#[uniffi::export]
pub fn compute_mesh_duty_cycle(
    mode_index: i32,
    screen_on: bool,
    charging: bool,
    on_unmetered_wifi: bool,
    battery_pct: i32,
    battery_saver: bool,
    moving_recently: bool,
    neighbor_count: i32,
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
        battery_pct: battery_pct.clamp(0, 100) as u8,
        battery_saver,
        low_battery_off_threshold: 10,
        moving_recently,
        neighbor_count: neighbor_count.clamp(0, 65535) as u16,
        device_class_throttled: false,
    };
    let plan = whinechat_mesh::compute_duty_cycle(mode, &state);
    CoreDutyCycle {
        scan_interval_sec: plan.scan_interval_sec as i32,
        scan_window_ms: plan.scan_window_ms as i32,
        advertise_interval_ms: plan.advertise_interval_ms as i32,
        use_hardware_pending_intent: plan.use_hardware_pending_intent,
        allow_wifi_upgrade: plan.allow_wifi_upgrade,
        est_wakeups_per_hour: plan.est_wakeups_per_hour as i32,
        est_battery_pct_per_day: plan.est_battery_pct_per_day,
    }
}

#[derive(uniffi::Record, Clone, Debug)]
pub struct CoreRatchetResult {
    pub session_json: String,
    pub payload_json: String,
    pub plaintext: String,
}

#[derive(uniffi::Record, Clone, Debug)]
pub struct CoreEscalationResult {
    pub stage: i32,
    pub blocking_class: String,
    pub plain_status: String,
}

#[uniffi::export]
pub fn verify_totp(secret_base32: String, code: String) -> bool {
    whinechat_crypto::verify_totp_code(&secret_base32, &code).unwrap_or(false)
}

#[uniffi::export]
pub fn argon2id_hash_hex(password: String, salt_hex: String) -> String {
    let clean = salt_hex.trim();
    if clean.len() != 32 {
        return String::new();
    }
    let mut salt = [0u8; 16];
    if hex::decode_to_slice(clean, &mut salt).is_err() {
        return String::new();
    }
    whinechat_crypto::argon2id_derive(password.as_bytes(), &salt)
        .map(hex::encode)
        .unwrap_or_default()
}

#[uniffi::export]
pub fn ed25519_sign_hex(seed_hex: String, message_hex: String) -> String {
    let mut seed = [0u8; 32];
    if seed_hex.trim().len() != 64 || hex::decode_to_slice(seed_hex.trim(), &mut seed).is_err() {
        return String::new();
    }
    let Ok(msg) = hex::decode(message_hex.trim()) else {
        return String::new();
    };
    let Ok(kp) = whinechat_crypto::IdentityKeypair::from_seed_bytes(&seed) else {
        return String::new();
    };
    hex::encode(kp.sign(&msg))
}

#[uniffi::export]
pub fn ed25519_verify_hex(pubkey_hex: String, message_hex: String, signature_hex: String) -> bool {
    let mut pk = [0u8; 32];
    let mut sig = [0u8; 64];
    if pubkey_hex.trim().len() != 64 || signature_hex.trim().len() != 128 {
        return false;
    }
    if hex::decode_to_slice(pubkey_hex.trim(), &mut pk).is_err()
        || hex::decode_to_slice(signature_hex.trim(), &mut sig).is_err()
    {
        return false;
    }
    let Ok(msg) = hex::decode(message_hex.trim()) else {
        return false;
    };
    whinechat_crypto::verify_ed25519(&pk, &msg, &sig).is_ok()
}

#[uniffi::export]
pub fn ratchet_init_alice_json(shared_secret_hex: String, bob_dh_pub_hex: String) -> String {
    let mut shared = [0u8; 32];
    let mut bob_pub = [0u8; 32];
    if hex::decode_to_slice(shared_secret_hex.trim(), &mut shared).is_err()
        || hex::decode_to_slice(bob_dh_pub_hex.trim(), &mut bob_pub).is_err()
    {
        return String::new();
    }
    whinechat_chat::DoubleRatchetSession::init_alice(shared, bob_pub)
        .and_then(|s| s.to_json())
        .unwrap_or_default()
}

#[uniffi::export]
pub fn ratchet_init_bob_json(shared_secret_hex: String, bob_dh_secret_hex: String) -> String {
    let mut shared = [0u8; 32];
    let mut bob_sec = [0u8; 32];
    if hex::decode_to_slice(shared_secret_hex.trim(), &mut shared).is_err()
        || hex::decode_to_slice(bob_dh_secret_hex.trim(), &mut bob_sec).is_err()
    {
        return String::new();
    }
    whinechat_chat::DoubleRatchetSession::init_bob(shared, bob_sec)
        .to_json()
        .unwrap_or_default()
}

#[uniffi::export]
pub fn ratchet_encrypt_json(session_json: String, plaintext: String, aad: String) -> CoreRatchetResult {
    let Ok(mut session) = whinechat_chat::DoubleRatchetSession::from_json(&session_json) else {
        return CoreRatchetResult {
            session_json: String::new(),
            payload_json: String::new(),
            plaintext: String::new(),
        };
    };
    let Ok(msg) = session.encrypt(plaintext.as_bytes(), aad.as_bytes()) else {
        return CoreRatchetResult {
            session_json,
            payload_json: String::new(),
            plaintext: String::new(),
        };
    };
    CoreRatchetResult {
        session_json: session.to_json().unwrap_or_default(),
        payload_json: serde_json::to_string(&msg).unwrap_or_default(),
        plaintext: String::new(),
    }
}

#[uniffi::export]
pub fn ratchet_decrypt_json(session_json: String, message_json: String, aad: String) -> CoreRatchetResult {
    let Ok(mut session) = whinechat_chat::DoubleRatchetSession::from_json(&session_json) else {
        return CoreRatchetResult {
            session_json: String::new(),
            payload_json: String::new(),
            plaintext: String::new(),
        };
    };
    let Ok(msg) = serde_json::from_str::<whinechat_chat::RatchetMessage>(&message_json) else {
        return CoreRatchetResult {
            session_json,
            payload_json: String::new(),
            plaintext: String::new(),
        };
    };
    let Ok(plain) = session.decrypt(&msg, aad.as_bytes()) else {
        return CoreRatchetResult {
            session_json,
            payload_json: String::new(),
            plaintext: String::new(),
        };
    };
    CoreRatchetResult {
        session_json: session.to_json().unwrap_or_default(),
        payload_json: String::new(),
        plaintext: String::from_utf8(plain).unwrap_or_default(),
    }
}

#[uniffi::export]
#[allow(clippy::field_reassign_with_default)]
pub fn classify_and_escalate(
    dns_mismatch: i32,
    tcp_syn_drop: i32,
    tls_rst: i32,
    udp_drop_tcp_ok: i32,
    throughput_cliff: bool,
    all_egress_dead: bool,
    is_helper_mobile: bool,
    active_or_charging_wifi: bool,
    max_resistance: bool,
) -> CoreEscalationResult {
    let sig = whinechat_transport::FailureSignals {
        dns_mismatch_or_nx: dns_mismatch.max(0) as u32,
        tcp_syn_drop: tcp_syn_drop.max(0) as u32,
        tls_rst_after_client_hello: tls_rst.max(0) as u32,
        udp_drop_tcp_ok: udp_drop_tcp_ok.max(0) as u32,
        throughput_cliff,
        all_egress_dead,
    };
    let mut ctrl = whinechat_transport::EscalationController::default();
    ctrl.max_resistance_mode = max_resistance;
    let stage = ctrl.update(&sig, is_helper_mobile, active_or_charging_wifi) as i32;
    let class = format!("{:?}", ctrl.last_blocking);
    let plain = ctrl.plain_status_sentence().to_string();
    CoreEscalationResult {
        stage,
        blocking_class: class,
        plain_status: plain,
    }
}

#[uniffi::export]
pub fn split_qr_frames(data_hex: String, chunk_bytes: i32) -> Vec<String> {
    let Ok(bytes) = hex::decode(data_hex.trim()) else {
        return vec![];
    };
    whinechat_transport::split_animated_qr_frames(&bytes, chunk_bytes.max(1) as usize)
}

#[uniffi::export]
pub fn reassemble_qr_frames(frames: Vec<String>) -> String {
    whinechat_transport::reassemble_animated_qr_frames(&frames)
        .map(hex::encode)
        .unwrap_or_default()
}

#[uniffi::export]
pub fn encode_fsk_tones(data_hex: String, base_hz: i32, step_hz: i32) -> Vec<i32> {
    let Ok(bytes) = hex::decode(data_hex.trim()) else {
        return vec![];
    };
    whinechat_transport::bytes_to_fsk_tones(&bytes, base_hz.max(100) as u32, step_hz.max(10) as u32)
        .into_iter()
        .map(|f| f as i32)
        .collect()
}

#[uniffi::export]
pub fn verify_update_manifest_json(manifest_json: String, pinned_pubkey_hex: String) -> bool {
    let mut pk = [0u8; 32];
    if pinned_pubkey_hex.trim().len() != 64 || hex::decode_to_slice(pinned_pubkey_hex.trim(), &mut pk).is_err() {
        return false;
    }
    let Ok(manifest) = serde_json::from_str::<whinechat_protocol::UpdateManifest>(&manifest_json) else {
        return false;
    };
    manifest.verify_against(&pk).is_ok()
}

#[uniffi::export]
pub fn verify_instance_bundle_json(bundle_json: String, pinned_pubkey_hex: String) -> bool {
    let mut pk = [0u8; 32];
    if pinned_pubkey_hex.trim().len() != 64 || hex::decode_to_slice(pinned_pubkey_hex.trim(), &mut pk).is_err() {
        return false;
    }
    let Ok(bundle) = serde_json::from_str::<whinechat_protocol::SignedInstanceBundle>(&bundle_json) else {
        return false;
    };
    bundle.verify_against(&pk).is_ok()
}

#[uniffi::export]
pub fn try_upnp_map_blocking(local_port: i32, lease_sec: i32) -> String {
    let Ok(rt) = tokio::runtime::Builder::new_current_thread().enable_all().build() else {
        return String::new();
    };
    let port = local_port.clamp(1, 65535) as u16;
    let lease = lease_sec.max(60) as u32;
    rt.block_on(whinechat_node_core::try_upnp_map(port, lease))
        .map(|ip| ip.to_string())
        .unwrap_or_default()
}

#[uniffi::export]
pub fn try_upnp_unmap_blocking(local_port: i32) -> bool {
    let Ok(rt) = tokio::runtime::Builder::new_current_thread().enable_all().build() else {
        return false;
    };
    let port = local_port.clamp(1, 65535) as u16;
    rt.block_on(whinechat_node_core::try_upnp_unmap(port)).is_ok()
}

#[derive(uniffi::Record, Clone, Debug)]
pub struct CoreSealedEnvelope {
    pub sender_pubkey_hex: String,
    pub ratchet_msg_json: String,
}

#[derive(uniffi::Record, Clone, Debug)]
pub struct CoreErasureBundle {
    pub shard_len: i32,
    pub original_len: i32,
    pub shards_json: String,
}

fn instance_pool() -> &'static parking_lot::Mutex<whinechat_transport::InstancePool> {
    static POOL: std::sync::OnceLock<parking_lot::Mutex<whinechat_transport::InstancePool>> =
        std::sync::OnceLock::new();
    POOL.get_or_init(|| parking_lot::Mutex::new(whinechat_transport::InstancePool::default()))
}

#[uniffi::export]
pub fn ratchet_init_bob_from_seed_json(my_seed_hex: String, shared_secret_hex: String) -> String {
    let mut seed = [0u8; 32];
    let mut shared = [0u8; 32];
    if hex::decode_to_slice(my_seed_hex.trim(), &mut seed).is_err()
        || hex::decode_to_slice(shared_secret_hex.trim(), &mut shared).is_err()
    {
        return String::new();
    }
    let Ok(kp) = whinechat_crypto::IdentityKeypair::from_seed_bytes(&seed) else {
        return String::new();
    };
    let mat = kp.export_secret_material();
    let mut x_sec = [0u8; 32];
    x_sec.copy_from_slice(&mat[32..64]);
    whinechat_chat::DoubleRatchetSession::init_bob(shared, x_sec)
        .to_json()
        .unwrap_or_default()
}

#[uniffi::export]
pub fn seal_sender_envelope_base64(
    recipient_mailbox_key_hex: String,
    sender_pubkey_hex: String,
    ratchet_msg_json: String,
) -> String {
    let mut mbx = [0u8; 32];
    let mut sender = [0u8; 32];
    if hex::decode_to_slice(recipient_mailbox_key_hex.trim(), &mut mbx).is_err()
        || hex::decode_to_slice(sender_pubkey_hex.trim(), &mut sender).is_err()
    {
        return String::new();
    }
    let Ok(inner) = serde_json::from_str::<whinechat_chat::RatchetMessage>(&ratchet_msg_json) else {
        return String::new();
    };
    whinechat_chat::seal_sender_envelope(&mbx, &sender, &inner)
        .map(|b| base64::engine::general_purpose::STANDARD.encode(b))
        .unwrap_or_default()
}

#[uniffi::export]
pub fn open_sender_envelope_base64(
    recipient_mailbox_key_hex: String,
    sealed_b64: String,
) -> CoreSealedEnvelope {
    let empty = CoreSealedEnvelope {
        sender_pubkey_hex: String::new(),
        ratchet_msg_json: String::new(),
    };
    let mut mbx = [0u8; 32];
    if hex::decode_to_slice(recipient_mailbox_key_hex.trim(), &mut mbx).is_err() {
        return empty;
    }
    let Ok(raw) = base64::engine::general_purpose::STANDARD.decode(sealed_b64.trim()) else {
        return empty;
    };
    let Ok((sender, inner)) = whinechat_chat::open_sender_envelope(&mbx, &raw) else {
        return empty;
    };
    CoreSealedEnvelope {
        sender_pubkey_hex: hex::encode(sender),
        ratchet_msg_json: serde_json::to_string(&inner).unwrap_or_default(),
    }
}

#[uniffi::export]
pub fn derive_private_mailbox_topic_hex(shared_secret_hex: String, epoch_hour: i64) -> String {
    let mut secret = [0u8; 32];
    if hex::decode_to_slice(shared_secret_hex.trim(), &mut secret).is_err() {
        return String::new();
    }
    whinechat_protocol::derive_private_mailbox_topic(&secret, epoch_hour.max(0) as u64)
        .map(hex::encode)
        .unwrap_or_default()
}

#[uniffi::export]
pub fn erasure_encode_base64(
    payload_b64: String,
    data_shards: i32,
    recovery_shards: i32,
) -> CoreErasureBundle {
    let empty = CoreErasureBundle {
        shard_len: 0,
        original_len: 0,
        shards_json: "[]".to_string(),
    };
    let Ok(payload) = base64::engine::general_purpose::STANDARD.decode(payload_b64.trim()) else {
        return empty;
    };
    let Ok(set) = whinechat_chat::encode_shards(
        &payload,
        data_shards.clamp(1, 16) as usize,
        recovery_shards.clamp(1, 16) as usize,
    ) else {
        return empty;
    };
    let items: Vec<serde_json::Value> = set
        .shards
        .into_iter()
        .map(|(idx, is_rec, bytes)| {
            serde_json::json!({
                "idx": idx,
                "rec": is_rec,
                "data": base64::engine::general_purpose::STANDARD.encode(bytes),
            })
        })
        .collect();
    CoreErasureBundle {
        shard_len: set.shard_len as i32,
        original_len: set.original_len as i32,
        shards_json: serde_json::to_string(&items).unwrap_or_else(|_| "[]".to_string()),
    }
}

#[uniffi::export]
pub fn erasure_decode_base64(
    data_shards: i32,
    recovery_shards: i32,
    shard_len: i32,
    original_len: i32,
    shards_json: String,
) -> String {
    let Ok(items) = serde_json::from_str::<Vec<serde_json::Value>>(&shards_json) else {
        return String::new();
    };
    let mut avail = Vec::new();
    for item in items {
        let Some(idx) = item.get("idx").and_then(|v| v.as_u64()) else {
            continue;
        };
        let is_rec = item.get("rec").and_then(|v| v.as_bool()).unwrap_or(false);
        let Some(b64) = item.get("data").and_then(|v| v.as_str()) else {
            continue;
        };
        if let Ok(bytes) = base64::engine::general_purpose::STANDARD.decode(b64) {
            avail.push((idx as usize, is_rec, bytes));
        }
    }
    whinechat_chat::decode_shards(
        data_shards.clamp(1, 16) as usize,
        recovery_shards.clamp(1, 16) as usize,
        shard_len.max(2) as usize,
        original_len.max(0) as usize,
        &avail,
    )
    .map(|b| base64::engine::general_purpose::STANDARD.encode(b))
    .unwrap_or_default()
}

fn vis_from_index(idx: i32) -> whinechat_protocol::Visibility {
    match idx {
        0 => whinechat_protocol::Visibility::Public,
        1 => whinechat_protocol::Visibility::NearbyOnly,
        2 => whinechat_protocol::Visibility::FriendsOnly,
        _ => whinechat_protocol::Visibility::Private,
    }
}

#[uniffi::export]
pub fn encrypt_restricted_field_base64(
    visibility_index: i32,
    authorized_key_hex: String,
    plaintext: String,
) -> String {
    let mut key = [0u8; 32];
    if hex::decode_to_slice(authorized_key_hex.trim(), &mut key).is_err() {
        return String::new();
    }
    whinechat_protocol::encrypt_restricted_field(
        vis_from_index(visibility_index),
        &key,
        plaintext.as_bytes(),
    )
    .ok()
    .flatten()
    .map(|b| base64::engine::general_purpose::STANDARD.encode(b))
    .unwrap_or_default()
}

#[uniffi::export]
pub fn decrypt_restricted_field_base64(
    visibility_index: i32,
    authorized_key_hex: String,
    ciphertext_b64: String,
) -> String {
    let mut key = [0u8; 32];
    if hex::decode_to_slice(authorized_key_hex.trim(), &mut key).is_err() {
        return String::new();
    }
    let Ok(ct) = base64::engine::general_purpose::STANDARD.decode(ciphertext_b64.trim()) else {
        return String::new();
    };
    whinechat_protocol::decrypt_restricted_field(vis_from_index(visibility_index), &key, &ct)
        .ok()
        .and_then(|b| String::from_utf8(b).ok())
        .unwrap_or_default()
}

fn kind_from_index(idx: i32) -> whinechat_protocol::RecordKind {
    match idx {
        0 => whinechat_protocol::RecordKind::Profile,
        1 => whinechat_protocol::RecordKind::TagSet,
        2 => whinechat_protocol::RecordKind::DeviceRevocation,
        3 => whinechat_protocol::RecordKind::CooccurrenceStats,
        4 => whinechat_protocol::RecordKind::InstanceList,
        5 => whinechat_protocol::RecordKind::UpdateManifest,
        _ => whinechat_protocol::RecordKind::NodeAnnouncement,
    }
}

#[uniffi::export]
pub fn encode_signed_cbor_record_base64(
    seed_hex: String,
    kind_index: i32,
    lamport_ts: i64,
    created_epoch_sec: i64,
    ttl_sec: i64,
    payload_utf8: String,
    pow_bits: i32,
    compress_public: bool,
) -> String {
    let mut seed = [0u8; 32];
    if hex::decode_to_slice(seed_hex.trim(), &mut seed).is_err() {
        return String::new();
    }
    let Ok(kp) = whinechat_crypto::IdentityKeypair::from_seed_bytes(&seed) else {
        return String::new();
    };
    let payload_bytes = if compress_public {
        whinechat_protocol::compress_public_record(payload_utf8.as_bytes()).unwrap_or_default()
    } else {
        payload_utf8.into_bytes()
    };
    let rec = whinechat_protocol::SignedRecord::sign_new(
        &kp,
        kind_from_index(kind_index),
        lamport_ts.max(0) as u64,
        created_epoch_sec.max(0) as u64,
        ttl_sec.max(0) as u64,
        payload_bytes,
        pow_bits.clamp(0, 16) as u8,
    );
    whinechat_protocol::encode_cbor(&rec)
        .map(|b| base64::engine::general_purpose::STANDARD.encode(b))
        .unwrap_or_default()
}

#[uniffi::export]
pub fn verify_signed_cbor_record_base64(
    encoded_b64: String,
    min_pow_bits: i32,
    now_epoch_sec: i64,
    decompress_public: bool,
) -> String {
    let Ok(raw) = base64::engine::general_purpose::STANDARD.decode(encoded_b64.trim()) else {
        return String::new();
    };
    let Ok(rec) = whinechat_protocol::decode_cbor::<whinechat_protocol::SignedRecord>(&raw) else {
        return String::new();
    };
    if rec.verify(min_pow_bits.clamp(0, 16) as u8, now_epoch_sec.max(0) as u64).is_err() {
        return String::new();
    }
    let body = if decompress_public {
        whinechat_protocol::decompress_public_record(&rec.payload).unwrap_or_default()
    } else {
        rec.payload
    };
    String::from_utf8(body).unwrap_or_default()
}

fn parse_negentropy_items(items_json: &str) -> Vec<(u64, [u8; 32])> {
    let Ok(arr) = serde_json::from_str::<Vec<serde_json::Value>>(items_json) else {
        return vec![];
    };
    let mut out = Vec::new();
    for item in arr {
        let ts = item.get("ts").and_then(|v| v.as_u64()).unwrap_or(0);
        let Some(id_hex) = item.get("id").and_then(|v| v.as_str()) else {
            continue;
        };
        let mut id = [0u8; 32];
        if hex::decode_to_slice(id_hex.trim(), &mut id).is_ok() {
            out.push((ts, id));
        }
    }
    out
}

#[uniffi::export]
pub fn negentropy_initiate_hex(items_json: String) -> String {
    let items = parse_negentropy_items(&items_json);
    whinechat_protocol::negentropy_initiate(&items)
        .map(hex::encode)
        .unwrap_or_default()
}

#[uniffi::export]
pub fn negentropy_respond_hex(items_json: String, query_hex: String) -> String {
    let items = parse_negentropy_items(&items_json);
    let Ok(query) = hex::decode(query_hex.trim()) else {
        return String::new();
    };
    whinechat_protocol::negentropy_respond(&items, &query)
        .map(hex::encode)
        .unwrap_or_default()
}

#[uniffi::export]
pub fn negentropy_reconcile_ids_json(items_json: String, reply_hex: String) -> String {
    let items = parse_negentropy_items(&items_json);
    let Ok(reply) = hex::decode(reply_hex.trim()) else {
        return r#"{"have":[],"need":[]}"#.to_string();
    };
    let Ok((have, need)) = whinechat_protocol::negentropy_finish_initiator(&items, &reply) else {
        return r#"{"have":[],"need":[]}"#.to_string();
    };
    let have_hex: Vec<String> = have.into_iter().map(hex::encode).collect();
    let need_hex: Vec<String> = need.into_iter().map(hex::encode).collect();
    serde_json::json!({ "have": have_hex, "need": need_hex }).to_string()
}

#[uniffi::export]
pub fn pool_sync_instances_json(instances_json: String) -> i32 {
    let Ok(arr) = serde_json::from_str::<Vec<serde_json::Value>>(&instances_json) else {
        return 0;
    };
    let mut pool = instance_pool().lock();
    for item in arr {
        let Some(id) = item.get("id").and_then(|v| v.as_str()) else {
            continue;
        };
        let Some(kind) = item.get("kind").and_then(|v| v.as_str()) else {
            continue;
        };
        let Some(address) = item.get("address").and_then(|v| v.as_str()) else {
            continue;
        };
        let operator = item.get("operator").and_then(|v| v.as_str()).unwrap_or("community");
        let country = item.get("country").and_then(|v| v.as_str()).unwrap_or("GLOBAL");
        let mut entry = whinechat_transport::PublicInstance::new(id, kind, address, operator, country);
        entry.enabled = item.get("enabled").and_then(|v| v.as_bool()).unwrap_or(true);
        entry.user_added = item.get("userAdded").and_then(|v| v.as_bool()).unwrap_or(false);
        pool.add_or_learn(entry);
    }
    pool.len() as i32
}

#[uniffi::export]
pub fn pool_record_outcome(id: String, ok: bool, latency_ms: i32, bytes: i64, now_sec: i64) {
    let mut pool = instance_pool().lock();
    pool.record_outcome(
        &id,
        ok,
        latency_ms.max(0) as u32,
        bytes.max(0) as u64,
        now_sec.max(0) as u64,
    );
}

#[uniffi::export]
pub fn pool_pick_subset_json(kind: String, count: i32) -> String {
    let pool = instance_pool().lock();
    let picks = pool.pick_subset(&kind, count.clamp(0, 32) as usize);
    let out: Vec<serde_json::Value> = picks
        .into_iter()
        .map(|p| {
            serde_json::json!({
                "id": p.id,
                "kind": p.kind,
                "address": p.address,
                "operator": p.operator,
                "score": p.success_ema,
                "latencyMs": p.avg_latency_ms as i32,
            })
        })
        .collect();
    serde_json::to_string(&out).unwrap_or_else(|_| "[]".to_string())
}

#[uniffi::export]
pub fn pool_prune_dead(max_failures: i32) -> i32 {
    let mut pool = instance_pool().lock();
    pool.prune_dead(max_failures.max(1) as u32) as i32
}

// ============================================================================
// v0.5.0: Real RFC 9420 MLS (openmls), embedded libp2p, Arti Tor, str0m WebRTC,
// wtransport HTTP/3, emissary I2P, and pure-Rust Reticulum.
// ============================================================================

#[uniffi::export]
pub fn mls_generate_key_package(seed_hex: String, display_name: String) -> String {
    whinechat_chat::mls_generate_key_package(&seed_hex, &display_name).unwrap_or_default()
}

#[uniffi::export]
pub fn mls_create_group(seed_hex: String, display_name: String, group_id: String) -> i64 {
    whinechat_chat::mls_create_group(&seed_hex, &display_name, &group_id)
        .map(|e| e as i64)
        .unwrap_or(-1)
}

#[uniffi::export]
pub fn mls_add_member(
    seed_hex: String,
    group_id: String,
    member_key_package_b64: String,
) -> String {
    match whinechat_chat::mls_add_member(&seed_hex, &group_id, &member_key_package_b64) {
        Ok(res) => serde_json::json!({
            "ok": true,
            "commit_b64": res.commit_b64,
            "welcome_b64": res.welcome_b64,
            "epoch": res.epoch as i64,
            "member_leaf_index": res.member_leaf_index as i32,
        })
        .to_string(),
        Err(e) => serde_json::json!({ "ok": false, "error": e }).to_string(),
    }
}

#[uniffi::export]
pub fn mls_join_welcome(seed_hex: String, group_id: String, welcome_b64: String) -> i64 {
    whinechat_chat::mls_join_from_welcome(&seed_hex, &group_id, &welcome_b64)
        .map(|e| e as i64)
        .unwrap_or(-1)
}

#[uniffi::export]
pub fn mls_remove_member(seed_hex: String, group_id: String, member_leaf_index: i32) -> String {
    if member_leaf_index < 0 {
        return r#"{"ok":false,"error":"invalid_leaf_index"}"#.to_string();
    }
    match whinechat_chat::mls_remove_member(&seed_hex, &group_id, member_leaf_index as u32) {
        Ok(res) => serde_json::json!({
            "ok": true,
            "commit_b64": res.commit_b64,
            "epoch": res.epoch as i64,
        })
        .to_string(),
        Err(e) => serde_json::json!({ "ok": false, "error": e }).to_string(),
    }
}

#[uniffi::export]
pub fn mls_encrypt_message(seed_hex: String, group_id: String, plaintext: String) -> String {
    whinechat_chat::mls_encrypt_application(&seed_hex, &group_id, &plaintext).unwrap_or_default()
}

#[uniffi::export]
pub fn mls_process_message(seed_hex: String, group_id: String, message_b64: String) -> String {
    match whinechat_chat::mls_process_message(&seed_hex, &group_id, &message_b64) {
        Ok(m) => serde_json::json!({
            "ok": true,
            "kind": m.kind,
            "plaintext": m.plaintext,
            "sender_hex": m.sender_hex,
            "epoch": m.epoch as i64,
        })
        .to_string(),
        Err(e) => serde_json::json!({ "ok": false, "error": e }).to_string(),
    }
}

#[uniffi::export]
pub fn mls_select_winning_commit(
    epoch: i64,
    commit_a_b64: String,
    commit_b_b64: String,
) -> bool {
    let a = base64::engine::general_purpose::STANDARD
        .decode(commit_a_b64.trim())
        .unwrap_or_default();
    let b = base64::engine::general_purpose::STANDARD
        .decode(commit_b_b64.trim())
        .unwrap_or_default();
    whinechat_chat::select_winning_commit(epoch.max(0) as u64, &a, &b)
}

#[uniffi::export]
pub fn libp2p_start(listen_port: i32, dht_server_mode: bool, bootstrap_json: String) -> String {
    let addrs: Vec<String> = serde_json::from_str(&bootstrap_json).unwrap_or_default();
    whinechat_transport::libp2p_start(listen_port.clamp(0, 65535) as u16, dht_server_mode, addrs)
        .unwrap_or_default()
}

#[uniffi::export]
pub fn libp2p_stop() {
    whinechat_transport::libp2p_stop();
}

#[uniffi::export]
pub fn libp2p_publish(topic: String, payload: String) -> bool {
    whinechat_transport::libp2p_publish(&topic, &payload)
}

#[uniffi::export]
pub fn libp2p_poll_events() -> String {
    serde_json::to_string(&whinechat_transport::libp2p_poll_events())
        .unwrap_or_else(|_| "[]".to_string())
}

#[uniffi::export]
pub fn libp2p_status_json() -> String {
    whinechat_transport::libp2p_status_json()
}

#[uniffi::export]
pub fn tor_start_embedded(data_dir: String) -> String {
    whinechat_transport::tor_start_embedded(&data_dir)
}

#[uniffi::export]
pub fn tor_stop_embedded() {
    whinechat_transport::tor_stop_embedded();
}

#[uniffi::export]
pub fn tor_status_json() -> String {
    whinechat_transport::tor_status_json()
}

#[uniffi::export]
pub fn tor_http_post_blocking(url: String, body: String, content_type: String) -> String {
    whinechat_transport::tor_http_request_blocking("POST", &url, &body, &content_type)
        .unwrap_or_default()
}

#[uniffi::export]
pub fn tor_http_get_blocking(url: String) -> String {
    whinechat_transport::tor_http_request_blocking("GET", &url, "", "text/plain")
        .unwrap_or_default()
}

#[uniffi::export]
pub fn webrtc_create_offer(peer_id: String, advertised_ip: String) -> String {
    let ip = (!advertised_ip.trim().is_empty()).then_some(advertised_ip.trim());
    whinechat_transport::webrtc_create_offer(&peer_id, ip).unwrap_or_default()
}

#[uniffi::export]
pub fn webrtc_accept_offer(peer_id: String, offer_sdp: String, advertised_ip: String) -> String {
    let ip = (!advertised_ip.trim().is_empty()).then_some(advertised_ip.trim());
    whinechat_transport::webrtc_accept_offer(&peer_id, &offer_sdp, ip).unwrap_or_default()
}

#[uniffi::export]
pub fn webrtc_accept_answer(peer_id: String, answer_sdp: String) -> bool {
    whinechat_transport::webrtc_accept_answer(&peer_id, &answer_sdp).is_ok()
}

#[uniffi::export]
pub fn webrtc_send_text(peer_id: String, payload: String) -> bool {
    whinechat_transport::webrtc_send_text(&peer_id, &payload)
}

#[uniffi::export]
pub fn webrtc_poll_messages_json() -> String {
    whinechat_transport::webrtc_poll_messages_json()
}

#[uniffi::export]
pub fn webrtc_status_json() -> String {
    whinechat_transport::webrtc_status_json()
}

#[uniffi::export]
pub fn webrtc_close(peer_id: String) {
    whinechat_transport::webrtc_close(&peer_id);
}

#[uniffi::export]
pub fn webtransport_rpc_blocking(url: String, request_json: String) -> String {
    let Ok(rt) = tokio::runtime::Builder::new_current_thread().enable_all().build() else {
        return String::new();
    };
    rt.block_on(whinechat_transport::send_webtransport_rpc(&url, &request_json))
        .unwrap_or_default()
}

#[uniffi::export]
pub fn i2p_start_embedded(data_dir: String) -> String {
    whinechat_transport::i2p_start_embedded(&data_dir)
}

#[uniffi::export]
pub fn i2p_stop_embedded() {
    whinechat_transport::i2p_stop_embedded();
}

#[uniffi::export]
pub fn i2p_status_json() -> String {
    whinechat_transport::i2p_status_json()
}

#[uniffi::export]
pub fn reticulum_start(udp_port: i32, tcp_peers_json: String) -> String {
    let peers: Vec<String> = serde_json::from_str(&tcp_peers_json).unwrap_or_default();
    whinechat_transport::reticulum_start(udp_port.clamp(0, 65535) as u16, peers).unwrap_or_default()
}

#[uniffi::export]
pub fn reticulum_stop() {
    whinechat_transport::reticulum_stop();
}

#[uniffi::export]
pub fn reticulum_send_hex(dest_hex: String, payload_hex: String, target_addr: String) -> bool {
    let payload = hex::decode(payload_hex.trim()).unwrap_or_default();
    let target = (!target_addr.trim().is_empty()).then_some(target_addr.trim());
    whinechat_transport::reticulum_send(&dest_hex, &payload, target)
}

#[uniffi::export]
pub fn reticulum_poll_json() -> String {
    whinechat_transport::reticulum_poll_json()
}

#[uniffi::export]
pub fn reticulum_status_json() -> String {
    whinechat_transport::reticulum_status_json()
}

// ============================================================================
// v0.6.0: BEP-14 LSD, BEP-11 PEX, universal instance gossip, OpenMLS external
// join, libp2p Kad put/get, WebTransport datagrams, and WebRTC trickle ICE.
// ============================================================================

#[uniffi::export]
pub fn lsd_start(service_port: i32, cookie: String) -> i32 {
    whinechat_transport::lsd_start(service_port.clamp(1, 65535) as u16, &cookie)
        .map(|p| p as i32)
        .unwrap_or(-1)
}

#[uniffi::export]
pub fn lsd_announce_topic(infohash_hex: String, target_addr: String) -> bool {
    let target = (!target_addr.trim().is_empty()).then_some(target_addr.trim());
    whinechat_transport::lsd_announce_topic(&infohash_hex, target)
}

#[uniffi::export]
pub fn lsd_poll_peers_json() -> String {
    whinechat_transport::lsd_poll_peers_json()
}

#[uniffi::export]
pub fn lsd_stop() {
    whinechat_transport::lsd_stop();
}

struct DualEndpoints {
    v4: Vec<(std::net::Ipv4Addr, u16)>,
    v6: Vec<(std::net::Ipv6Addr, u16)>,
}

fn parse_ip_port_delta(json_str: &str) -> DualEndpoints {
    let mut v4 = Vec::new();
    let mut v6 = Vec::new();
    let Ok(arr) = serde_json::from_str::<Vec<serde_json::Value>>(json_str) else {
        return DualEndpoints { v4, v6 };
    };
    for item in arr {
        let Some(host_raw) = item.get("host").and_then(|v| v.as_str()) else {
            continue;
        };
        let host = host_raw.trim().trim_start_matches('[').trim_end_matches(']');
        let Some(port) = item.get("port").and_then(|v| v.as_u64()).map(|p| p as u16) else {
            continue;
        };
        if port == 0 {
            continue;
        }
        if let Ok(ip4) = host.parse::<std::net::Ipv4Addr>() {
            v4.push((ip4, port));
        } else if let Ok(ip6) = host.parse::<std::net::Ipv6Addr>() {
            v6.push((ip6, port));
        }
    }
    DualEndpoints { v4, v6 }
}

#[uniffi::export]
pub fn pex_encode_compact_hex(added_json: String, dropped_json: String) -> String {
    let added = parse_ip_port_delta(&added_json);
    let dropped = parse_ip_port_delta(&dropped_json);
    let delta = whinechat_transport::PexCompactDelta {
        added_v4: added.v4,
        dropped_v4: dropped.v4,
        added_v6: added.v6,
        dropped_v6: dropped.v6,
    };
    hex::encode(whinechat_transport::pex_encode_compact_dual(&delta))
}

#[uniffi::export]
pub fn pex_decode_compact_json(encoded_hex: String) -> String {
    let Ok(raw) = hex::decode(encoded_hex.trim()) else {
        return r#"{"added":[],"dropped":[]}"#.to_string();
    };
    let delta = whinechat_transport::pex_decode_compact_dual(&raw);
    let mut added: Vec<serde_json::Value> = delta
        .added_v4
        .into_iter()
        .map(|(ip, port)| serde_json::json!({ "host": ip.to_string(), "port": port }))
        .collect();
    added.extend(
        delta
            .added_v6
            .into_iter()
            .map(|(ip, port)| serde_json::json!({ "host": ip.to_string(), "port": port })),
    );
    let mut dropped: Vec<serde_json::Value> = delta
        .dropped_v4
        .into_iter()
        .map(|(ip, port)| serde_json::json!({ "host": ip.to_string(), "port": port }))
        .collect();
    dropped.extend(
        delta
            .dropped_v6
            .into_iter()
            .map(|(ip, port)| serde_json::json!({ "host": ip.to_string(), "port": port })),
    );
    serde_json::json!({ "added": added, "dropped": dropped }).to_string()
}

#[uniffi::export]
pub fn pool_export_gossip_json(max_per_kind: i32) -> String {
    let pool = instance_pool().lock();
    let list = pool.export_gossip_entries(max_per_kind.clamp(1, 20) as usize);
    serde_json::to_string(&list).unwrap_or_else(|_| "[]".to_string())
}

#[uniffi::export]
pub fn pool_ingest_gossip_json(entries_json: String, max_total: i32) -> i32 {
    let Ok(list) = serde_json::from_str::<Vec<whinechat_transport::PublicInstance>>(&entries_json)
    else {
        return 0;
    };
    let mut pool = instance_pool().lock();
    pool.ingest_gossip_entries(list, max_total.clamp(50, 1000) as usize) as i32
}

#[uniffi::export]
pub fn mls_export_group_info(seed_hex: String, group_id: String) -> String {
    whinechat_chat::mls_export_group_info(&seed_hex, &group_id).unwrap_or_default()
}

#[uniffi::export]
pub fn mls_join_external(
    seed_hex: String,
    display_name: String,
    group_id: String,
    group_info_b64: String,
) -> String {
    match whinechat_chat::mls_join_external(&seed_hex, &display_name, &group_id, &group_info_b64) {
        Ok(res) => serde_json::json!({
            "ok": true,
            "commit_b64": res.commit_b64,
            "epoch": res.epoch as i64,
        })
        .to_string(),
        Err(e) => serde_json::json!({ "ok": false, "error": e }).to_string(),
    }
}

#[uniffi::export]
pub fn libp2p_kad_put(key: String, value: String) -> bool {
    whinechat_transport::libp2p_kad_put(&key, &value)
}

#[uniffi::export]
pub fn libp2p_kad_get(key: String) -> bool {
    whinechat_transport::libp2p_kad_get(&key)
}

#[uniffi::export]
pub fn libp2p_kad_provide(key: String) -> bool {
    whinechat_transport::libp2p_kad_provide(&key)
}

#[uniffi::export]
pub fn libp2p_kad_find_providers(key: String) -> bool {
    whinechat_transport::libp2p_kad_find_providers(&key)
}

#[uniffi::export]
pub fn libp2p_rendezvous_discover(namespace: String) -> bool {
    whinechat_transport::libp2p_rendezvous_discover(&namespace)
}

#[uniffi::export]
pub fn reticulum_announce(dest_hex: String, app_data: String) -> bool {
    whinechat_transport::reticulum_announce(&dest_hex, &app_data)
}

#[uniffi::export]
pub fn webtransport_send_datagram_blocking(url: String, payload: String) -> String {
    let Ok(rt) = tokio::runtime::Builder::new_current_thread().enable_all().build() else {
        return String::new();
    };
    rt.block_on(whinechat_transport::send_webtransport_datagram(&url, &payload))
        .unwrap_or_default()
}

#[uniffi::export]
pub fn webrtc_add_remote_candidate(peer_id: String, candidate_sdp: String) -> bool {
    whinechat_transport::webrtc_add_remote_candidate(&peer_id, &candidate_sdp).is_ok()
}

#[cfg(test)]
mod tests {
    use super::*;
    use k256::schnorr::{Signature, VerifyingKey};

    #[test]
    fn nostr_event_nip01_signature_verifies() {
        let seed_hex = hex::encode([0x17u8; 32]);
        let ev_json = sign_nostr_event_json(
            seed_hex,
            1_700_000_000,
            30078,
            r#"[["d","whinechat-presence"],["t","whinechat"]]"#.to_string(),
            "hello \"nostr\"\nline2".to_string(),
        );
        let ev: serde_json::Value = serde_json::from_str(&ev_json).expect("valid json");
        let id_hex = ev["id"].as_str().unwrap();
        let pk_hex = ev["pubkey"].as_str().unwrap();
        let sig_hex = ev["sig"].as_str().unwrap();
        let id_bytes = hex::decode(id_hex).unwrap();
        let pk_bytes = hex::decode(pk_hex).unwrap();
        let sig_bytes = hex::decode(sig_hex).unwrap();

        let vk = VerifyingKey::from_bytes(&pk_bytes).expect("valid x-only pubkey");
        let sig = Signature::try_from(sig_bytes.as_slice()).expect("valid 64-byte sig");
        vk.verify_raw(&id_bytes, &sig).expect("BIP-340 signature must verify");
    }

    #[test]
    fn shared_box_dh_and_aead_roundtrip() {
        let alice = derive_identity_from_seed(hex::encode([0x11u8; 32]));
        let bob = derive_identity_from_seed(hex::encode([0x22u8; 32]));
        let key_ab = derive_shared_secret_hex(alice.seed_hex.clone(), bob.x25519_pubkey_hex.clone());
        let key_ba = derive_shared_secret_hex(bob.seed_hex.clone(), alice.x25519_pubkey_hex.clone());
        assert_eq!(key_ab, key_ba);
        assert_eq!(key_ab.len(), 64);

        let ct = encrypt_box_base64(key_ab.clone(), "secret mesh hello".into(), "msg-1".into());
        assert_eq!(decrypt_box_base64(key_ba, ct.clone(), "msg-1".into()), "secret mesh hello");
        assert_eq!(decrypt_box_base64(key_ab, ct, "wrong-aad".into()), "");
    }

    #[test]
    fn totp_secret_is_valid_32_char_base32() {
        let secret = generate_totp_secret_base32();
        assert_eq!(secret.len(), 32);
        assert!(secret.chars().all(|c| c.is_ascii_uppercase() || ('2'..='7').contains(&c)));
        // Calling verify_totp must not panic and must reject malformed code.
        assert!(!verify_totp(secret, "000000".into()));
    }

    #[test]
    fn argon2id_and_ed25519_ffi_helpers_work() {
        let salt = hex::encode([0x5au8; 16]);
        let h1 = argon2id_hash_hex("correct horse battery staple".into(), salt.clone());
        let h2 = argon2id_hash_hex("correct horse battery staple".into(), salt.clone());
        let h3 = argon2id_hash_hex("wrong password".into(), salt);
        assert_eq!(h1.len(), 64);
        assert_eq!(h1, h2);
        assert_ne!(h1, h3);

        let id = derive_identity_from_seed(hex::encode([0x33u8; 32]));
        let msg_hex = hex::encode(b"delivery-ack-v1");
        let sig = ed25519_sign_hex(id.seed_hex.clone(), msg_hex.clone());
        assert_eq!(sig.len(), 128);
        assert!(ed25519_verify_hex(id.ed25519_pubkey_hex.clone(), msg_hex.clone(), sig.clone()));
        assert!(!ed25519_verify_hex(id.ed25519_pubkey_hex, hex::encode(b"tampered"), sig));
    }

    #[test]
    fn ratchet_json_persistence_and_multi_turn_roundtrip() {
        let shared = hex::encode([0x42u8; 32]);
        let bob = derive_identity_from_seed(hex::encode([0x55u8; 32]));
        let bob_dh_sec = hex::encode([0x66u8; 32]);
        let bob_dh_pub = hex::encode(
            x25519_dalek::PublicKey::from(&x25519_dalek::StaticSecret::from([0x66u8; 32])).to_bytes(),
        );
        let alice_s0 = ratchet_init_alice_json(shared.clone(), bob_dh_pub);
        let bob_s0 = ratchet_init_bob_json(shared, bob_dh_sec);
        assert!(!alice_s0.is_empty() && !bob_s0.is_empty());
        assert!(!bob.short_fingerprint.is_empty());

        let enc1 = ratchet_encrypt_json(alice_s0, "hello 1".into(), "dm-1".into());
        let enc2 = ratchet_encrypt_json(enc1.session_json, "hello 2".into(), "dm-1".into());
        assert!(!enc1.payload_json.is_empty() && !enc2.payload_json.is_empty());

        let dec2 = ratchet_decrypt_json(bob_s0, enc2.payload_json, "dm-1".into());
        assert_eq!(dec2.plaintext, "hello 2");
        let dec1 = ratchet_decrypt_json(dec2.session_json, enc1.payload_json, "dm-1".into());
        assert_eq!(dec1.plaintext, "hello 1");

        let reply = ratchet_encrypt_json(dec1.session_json, "reply ok".into(), "dm-1".into());
        let dec_reply = ratchet_decrypt_json(enc2.session_json, reply.payload_json, "dm-1".into());
        assert_eq!(dec_reply.plaintext, "reply ok");
    }

    #[test]
    fn escalation_qr_and_fsk_ffi_helpers_work() {
        let esc = classify_and_escalate(0, 0, 3, 0, false, false, false, true, false);
        assert_eq!(esc.stage, 3);
        assert_eq!(esc.blocking_class, "SniBlocking");
        assert!(!esc.plain_status.is_empty());

        let data_hex = hex::encode(b"whinechat-animated-qr-offline-bundle-payload-v030");
        let frames = split_qr_frames(data_hex.clone(), 16);
        assert!(frames.len() >= 2);
        assert_eq!(reassemble_qr_frames(frames), data_hex);

        let tones = encode_fsk_tones(hex::encode([0x1Au8, 0xF0u8]), 1800, 120);
        assert_eq!(tones, vec![1920, 3000, 3600, 1800]);
    }

    #[test]
    fn v040_sealed_sender_erasure_cbor_negentropy_and_pool_work() {
        let alice = derive_identity_from_seed(hex::encode([0x11u8; 32]));
        let bob = derive_identity_from_seed(hex::encode([0x22u8; 32]));
        let shared = derive_shared_secret_hex(alice.seed_hex.clone(), bob.x25519_pubkey_hex.clone());
        let alice_s = ratchet_init_alice_json(shared.clone(), bob.x25519_pubkey_hex.clone());
        let bob_s = ratchet_init_bob_from_seed_json(bob.seed_hex.clone(), shared.clone());
        assert!(!alice_s.is_empty() && !bob_s.is_empty());

        let enc = ratchet_encrypt_json(alice_s, "sealed-hello".into(), "dm-v04".into());
        let mbx_topic = derive_private_mailbox_topic_hex(shared.clone(), 480_000);
        assert_eq!(mbx_topic.len(), 64);

        let sealed = seal_sender_envelope_base64(
            mbx_topic.clone(),
            alice.ed25519_pubkey_hex.clone(),
            enc.payload_json.clone(),
        );
        let opened = open_sender_envelope_base64(mbx_topic, sealed);
        assert_eq!(opened.sender_pubkey_hex, alice.ed25519_pubkey_hex);
        let dec = ratchet_decrypt_json(bob_s, opened.ratchet_msg_json, "dm-v04".into());
        assert_eq!(dec.plaintext, "sealed-hello");

        let payload_b64 = base64::engine::general_purpose::STANDARD.encode(b"erasure-coded-ffi-payload-123456");
        let bundle = erasure_encode_base64(payload_b64.clone(), 3, 2);
        assert_eq!(erasure_decode_base64(3, 2, bundle.shard_len, bundle.original_len, bundle.shards_json), payload_b64);

        let vis_enc = encrypt_restricted_field_base64(2, shared.clone(), "friends-only-tag".into());
        assert_eq!(decrypt_restricted_field_base64(2, shared, vis_enc), "friends-only-tag");

        let cbor = encode_signed_cbor_record_base64(alice.seed_hex, 0, 1, 1000, 3600, "public profile".into(), 4, true);
        assert_eq!(verify_signed_cbor_record_base64(cbor, 4, 1500, true), "public profile");

        let id1 = hex::encode([0x10u8; 32]);
        let id2 = hex::encode([0x20u8; 32]);
        let id3 = hex::encode([0x30u8; 32]);
        let a_json = serde_json::json!([{"ts":1,"id":id1},{"ts":2,"id":id2}]).to_string();
        let b_json = serde_json::json!([{"ts":1,"id":id1},{"ts":3,"id":id3}]).to_string();
        let init_q = negentropy_initiate_hex(a_json.clone());
        let resp_q = negentropy_respond_hex(b_json, init_q);
        let diff: serde_json::Value = serde_json::from_str(&negentropy_reconcile_ids_json(a_json, resp_q)).unwrap();
        assert_eq!(diff["have"][0].as_str().unwrap(), id2);
        assert_eq!(diff["need"][0].as_str().unwrap(), id3);

        let count = pool_sync_instances_json(
            serde_json::json!([
                {"id":"r1","kind":"nostr","address":"wss://r1.example","operator":"op1","enabled":true},
                {"id":"r2","kind":"nostr","address":"wss://r2.example","operator":"op2","enabled":true}
            ])
            .to_string(),
        );
        assert!(count >= 2);
        pool_record_outcome("r1".into(), true, 40, 200, 1000);
        let picks: serde_json::Value = serde_json::from_str(&pool_pick_subset_json("nostr".into(), 2)).unwrap();
        assert!(!picks.as_array().unwrap().is_empty());
    }

    #[test]
    fn v050_ffi_mls_reticulum_and_libp2p_work() {
        let alice = "d1".repeat(32);
        let bob = "e2".repeat(32);
        let gid = "ffi-mls-test";
        let bob_kp = mls_generate_key_package(bob.clone(), "Bob".into());
        assert!(!bob_kp.is_empty());
        assert_eq!(mls_create_group(alice.clone(), "Alice".into(), gid.into()), 0);
        let added: serde_json::Value =
            serde_json::from_str(&mls_add_member(alice.clone(), gid.into(), bob_kp)).unwrap();
        assert_eq!(added["ok"], true);
        let welcome = added["welcome_b64"].as_str().unwrap().to_string();
        assert!(mls_join_welcome(bob.clone(), gid.into(), welcome) >= 0);
        let ct = mls_encrypt_message(alice.clone(), gid.into(), "ffi-mls-msg".into());
        let proc_res: serde_json::Value =
            serde_json::from_str(&mls_process_message(bob.clone(), gid.into(), ct)).unwrap();
        assert_eq!(proc_res["plaintext"], "ffi-mls-msg");
        let rm: serde_json::Value = serde_json::from_str(&mls_remove_member(
            alice,
            gid.into(),
            added["member_leaf_index"].as_i64().unwrap() as i32,
        ))
        .unwrap();
        assert_eq!(rm["ok"], true);
        let c_a = base64::engine::general_purpose::STANDARD.encode(b"a");
        let c_b = base64::engine::general_purpose::STANDARD.encode(b"b");
        assert_ne!(
            mls_select_winning_commit(1, c_a.clone(), c_b.clone()),
            mls_select_winning_commit(1, c_b, c_a)
        );

        let rns_addr = reticulum_start(0, "[]".into());
        assert!(!rns_addr.is_empty());
        reticulum_stop();

        let pid = libp2p_start(0, false, "[]".into());
        assert!(!pid.is_empty());
        libp2p_stop();
    }

    #[test]
    #[ignore]
    fn emit_live_nostr_e2e_event() {
        let seed = std::env::var("WC_E2E_SEED_HEX").unwrap_or_else(|_| "ab".repeat(32));
        let topic = std::env::var("WC_E2E_TOPIC").unwrap_or_else(|_| "wc-ci-e2e-default".to_string());
        let ts = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs() as i64)
            .unwrap_or(1_700_000_000);
        let tags = serde_json::json!([["d", format!("wc-ci-{topic}")], ["t", topic]]).to_string();
        let content = serde_json::json!({"type": "sealed_v2", "id": topic, "probe": "ok"}).to_string();
        let ev = sign_nostr_event_json(seed, ts, 30078, tags, content);
        assert!(!ev.is_empty(), "Rust BIP-340 Schnorr signer returned empty event");
        println!("NOSTR_E2E_EVENT:{ev}");
    }
}
