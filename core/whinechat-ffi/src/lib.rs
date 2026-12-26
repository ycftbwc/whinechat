#![allow(clippy::too_many_arguments)]
//! UniFFI 0.29.5 facade exposing the shared WhineChat Rust core to Android.

use base64::Engine as _;
use k256::schnorr::SigningKey as SchnorrSigningKey;
use sha2::{Digest, Sha256};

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
    created_at: u64,
    kind: u32,
    tags_json: String,
    content: String,
) -> String {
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
}
