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
}
