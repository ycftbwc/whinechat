#![allow(deprecated)]
//! Core cryptographic primitives for WhineChat.
//!
//! All algorithms come from vetted RustCrypto/dalek/BLAKE3 crates with zero
//! custom cryptographic constructions. AEAD cipher selection detects hardware
//! AES extensions at runtime (AES-256-GCM when hardware AES is available,
//! ChaCha20-Poly1305 software fallback otherwise).

use aes_gcm::{
    aead::{Aead, KeyInit, Payload},
    Aes256Gcm, Nonce as AesNonce,
};
use argon2::Argon2;
use bip39::Mnemonic;
use chacha20poly1305::{ChaCha20Poly1305, XChaCha20Poly1305};
use ed25519_dalek::{Signature, Signer, SigningKey, Verifier, VerifyingKey};
use hkdf::Hkdf;
use hmac::{Hmac, Mac};
use rand::rngs::OsRng;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use sha2::Sha256;
use subtle::ConstantTimeEq;
use thiserror::Error;
use totp_rs::{Algorithm, Secret, TOTP};
use x25519_dalek::{PublicKey as X25519PublicKey, StaticSecret as X25519Secret};
use zeroize::{Zeroize, ZeroizeOnDrop};

#[cfg(any(target_arch = "x86", target_arch = "x86_64"))]
cpufeatures::new!(cpuid_aes, "aes");

#[cfg(target_arch = "aarch64")]
cpufeatures::new!(cpuid_aes, "aes");

pub const CIPHER_AES_256_GCM: u8 = 0x01;
pub const CIPHER_CHACHA20_POLY1305: u8 = 0x02;

pub const PAD_BUCKETS: [usize; 6] = [256, 512, 1024, 2048, 4096, 16384];

/// Serde helper for 64-byte Ed25519 signatures (serde only derives arrays up to 32).
pub mod serde_sig64 {
    use serde::{Deserialize, Deserializer, Serializer};

    pub fn serialize<S>(sig: &[u8; 64], s: S) -> Result<S::Ok, S::Error>
    where
        S: Serializer,
    {
        s.serialize_bytes(sig)
    }

    pub fn deserialize<'de, D>(d: D) -> Result<[u8; 64], D::Error>
    where
        D: Deserializer<'de>,
    {
        let bytes: Vec<u8> = Vec::deserialize(d)?;
        if bytes.len() != 64 {
            return Err(serde::de::Error::invalid_length(bytes.len(), &"64 bytes"));
        }
        let mut out = [0u8; 64];
        out.copy_from_slice(&bytes);
        Ok(out)
    }
}

#[derive(Debug, Error)]
pub enum CryptoError {
    #[error("aead encryption failed")]
    EncryptFailed,
    #[error("aead decryption failed")]
    DecryptFailed,
    #[error("invalid key length")]
    InvalidKeyLength,
    #[error("invalid signature")]
    InvalidSignature,
    #[error("invalid padding envelope")]
    InvalidPadding,
    #[error("unsupported cipher id: {0}")]
    UnsupportedCipher(u8),
    #[error("kdf failed")]
    KdfFailed,
    #[error("bip39 error: {0}")]
    Mnemonic(String),
    #[error("totp error: {0}")]
    Totp(String),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum AeadChoice {
    Aes256Gcm,
    ChaCha20Poly1305,
}

impl AeadChoice {
    pub fn id(self) -> u8 {
        match self {
            AeadChoice::Aes256Gcm => CIPHER_AES_256_GCM,
            AeadChoice::ChaCha20Poly1305 => CIPHER_CHACHA20_POLY1305,
        }
    }

    pub fn from_id(id: u8) -> Result<Self, CryptoError> {
        match id {
            CIPHER_AES_256_GCM => Ok(AeadChoice::Aes256Gcm),
            CIPHER_CHACHA20_POLY1305 => Ok(AeadChoice::ChaCha20Poly1305),
            other => Err(CryptoError::UnsupportedCipher(other)),
        }
    }
}

/// Detects hardware AES instruction availability at runtime.
pub fn hardware_aes_available() -> bool {
    #[cfg(any(target_arch = "x86", target_arch = "x86_64", target_arch = "aarch64"))]
    {
        cpuid_aes::get()
    }
    #[cfg(not(any(target_arch = "x86", target_arch = "x86_64", target_arch = "aarch64")))]
    {
        false
    }
}

/// Selects AES-256-GCM when hardware AES is present, else ChaCha20-Poly1305.
pub fn preferred_aead() -> AeadChoice {
    if hardware_aes_available() {
        AeadChoice::Aes256Gcm
    } else {
        AeadChoice::ChaCha20Poly1305
    }
}

/// Wire format: `[cipher_id (1B)] [nonce (12B)] [ciphertext+tag]`.
pub fn aead_encrypt(
    key: &[u8; 32],
    nonce: &[u8; 12],
    aad: &[u8],
    plaintext: &[u8],
    force_choice: Option<AeadChoice>,
) -> Result<Vec<u8>, CryptoError> {
    let choice = force_choice.unwrap_or_else(preferred_aead);
    let payload = Payload {
        msg: plaintext,
        aad,
    };
    let ct = match choice {
        AeadChoice::Aes256Gcm => {
            let cipher = Aes256Gcm::new(key.into());
            cipher
                .encrypt(AesNonce::from_slice(nonce), payload)
                .map_err(|_| CryptoError::EncryptFailed)?
        }
        AeadChoice::ChaCha20Poly1305 => {
            let cipher = ChaCha20Poly1305::new(key.into());
            cipher
                .encrypt(chacha20poly1305::Nonce::from_slice(nonce), payload)
                .map_err(|_| CryptoError::EncryptFailed)?
        }
    };
    let mut out = Vec::with_capacity(13 + ct.len());
    out.push(choice.id());
    out.extend_from_slice(nonce);
    out.extend_from_slice(&ct);
    Ok(out)
}

pub fn aead_decrypt(key: &[u8; 32], aad: &[u8], packet: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if packet.len() < 13 + 16 {
        return Err(CryptoError::DecryptFailed);
    }
    let choice = AeadChoice::from_id(packet[0])?;
    let nonce = &packet[1..13];
    let ct = &packet[13..];
    let payload = Payload { msg: ct, aad };
    match choice {
        AeadChoice::Aes256Gcm => {
            let cipher = Aes256Gcm::new(key.into());
            cipher
                .decrypt(AesNonce::from_slice(nonce), payload)
                .map_err(|_| CryptoError::DecryptFailed)
        }
        AeadChoice::ChaCha20Poly1305 => {
            let cipher = ChaCha20Poly1305::new(key.into());
            cipher
                .decrypt(chacha20poly1305::Nonce::from_slice(nonce), payload)
                .map_err(|_| CryptoError::DecryptFailed)
        }
    }
}

/// Sealed-sender helper using XChaCha20-Poly1305 random 24-byte nonce.
pub fn xchacha_seal(key: &[u8; 32], aad: &[u8], plaintext: &[u8]) -> Result<Vec<u8>, CryptoError> {
    let mut nonce = [0u8; 24];
    OsRng.fill_bytes(&mut nonce);
    let cipher = XChaCha20Poly1305::new(key.into());
    let ct = cipher
        .encrypt(
            chacha20poly1305::XNonce::from_slice(&nonce),
            Payload {
                msg: plaintext,
                aad,
            },
        )
        .map_err(|_| CryptoError::EncryptFailed)?;
    let mut out = Vec::with_capacity(24 + ct.len());
    out.extend_from_slice(&nonce);
    out.extend_from_slice(&ct);
    Ok(out)
}

pub fn xchacha_open(key: &[u8; 32], aad: &[u8], packet: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if packet.len() < 24 + 16 {
        return Err(CryptoError::DecryptFailed);
    }
    let cipher = XChaCha20Poly1305::new(key.into());
    cipher
        .decrypt(
            chacha20poly1305::XNonce::from_slice(&packet[..24]),
            Payload {
                msg: &packet[24..],
                aad,
            },
        )
        .map_err(|_| CryptoError::DecryptFailed)
}

/// BLAKE3 hash (uses AVX2/NEON runtime SIMD dispatch in release builds).
pub fn blake3_hash(data: &[u8]) -> [u8; 32] {
    *blake3::hash(data).as_bytes()
}

pub fn blake3_keyed(key: &[u8; 32], data: &[u8]) -> [u8; 32] {
    *blake3::keyed_hash(key, data).as_bytes()
}

pub fn hkdf_sha256(salt: &[u8], ikm: &[u8], info: &[u8], out: &mut [u8]) -> Result<(), CryptoError> {
    let hk = Hkdf::<Sha256>::new(Some(salt), ikm);
    hk.expand(info, out).map_err(|_| CryptoError::KdfFailed)
}

pub fn hmac_sha256(key: &[u8], data: &[u8]) -> [u8; 32] {
    let mut mac = <Hmac<Sha256> as Mac>::new_from_slice(key).expect("HMAC accepts any key size");
    mac.update(data);
    let res = mac.finalize().into_bytes();
    let mut out = [0u8; 32];
    out.copy_from_slice(&res);
    out
}

pub fn argon2id_derive(password: &[u8], salt: &[u8; 16]) -> Result<[u8; 32], CryptoError> {
    let mut out = [0u8; 32];
    Argon2::default()
        .hash_password_into(password, salt, &mut out)
        .map_err(|_| CryptoError::KdfFailed)?;
    Ok(out)
}

pub fn random_bytes<const N: usize>() -> [u8; N] {
    let mut b = [0u8; N];
    OsRng.fill_bytes(&mut b);
    b
}

pub fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    a.ct_eq(b).into()
}

/// Pads plaintext into fixed size buckets (`[u32_le length][payload][random]`)
/// to reduce packet-size correlation across public relays.
pub fn pad_envelope(plaintext: &[u8]) -> Vec<u8> {
    let needed = 4 + plaintext.len();
    let target = PAD_BUCKETS
        .iter()
        .copied()
        .find(|b| *b >= needed)
        .unwrap_or_else(|| needed.div_ceil(4096) * 4096);
    let mut out = vec![0u8; target];
    out[..4].copy_from_slice(&(plaintext.len() as u32).to_le_bytes());
    out[4..4 + plaintext.len()].copy_from_slice(plaintext);
    if target > needed {
        OsRng.fill_bytes(&mut out[needed..]);
    }
    out
}

pub fn unpad_envelope(padded: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if padded.len() < 4 {
        return Err(CryptoError::InvalidPadding);
    }
    let len = u32::from_le_bytes([padded[0], padded[1], padded[2], padded[3]]) as usize;
    if 4 + len > padded.len() {
        return Err(CryptoError::InvalidPadding);
    }
    Ok(padded[4..4 + len].to_vec())
}

/// Lightweight BLAKE3 proof-of-work stamp for anti-spam on public topics.
pub fn compute_pow_nonce(payload: &[u8], leading_zero_bits: u8) -> u64 {
    let mut nonce: u64 = 0;
    loop {
        let mut h = blake3::Hasher::new();
        h.update(payload);
        h.update(&nonce.to_le_bytes());
        let digest = h.finalize();
        if count_leading_zero_bits(digest.as_bytes()) >= leading_zero_bits {
            return nonce;
        }
        nonce = nonce.wrapping_add(1);
    }
}

pub fn verify_pow_nonce(payload: &[u8], nonce: u64, leading_zero_bits: u8) -> bool {
    let mut h = blake3::Hasher::new();
    h.update(payload);
    h.update(&nonce.to_le_bytes());
    count_leading_zero_bits(h.finalize().as_bytes()) >= leading_zero_bits
}

fn count_leading_zero_bits(bytes: &[u8]) -> u8 {
    let mut total: u8 = 0;
    for b in bytes {
        if *b == 0 {
            total = total.saturating_add(8);
        } else {
            total = total.saturating_add(b.leading_zeros() as u8);
            break;
        }
    }
    total
}

/// Core local cryptographic identity (Ed25519 signing + X25519 key agreement).
#[derive(Zeroize, ZeroizeOnDrop)]
pub struct IdentityKeypair {
    ed25519_secret: [u8; 32],
    x25519_secret: [u8; 32],
}

impl IdentityKeypair {
    pub fn generate() -> Self {
        Self {
            ed25519_secret: random_bytes::<32>(),
            x25519_secret: random_bytes::<32>(),
        }
    }

    pub fn from_seed_bytes(seed: &[u8; 32]) -> Result<Self, CryptoError> {
        let mut ed = [0u8; 32];
        let mut x = [0u8; 32];
        hkdf_sha256(b"whinechat-id-v1", seed, b"ed25519", &mut ed)?;
        hkdf_sha256(b"whinechat-id-v1", seed, b"x25519", &mut x)?;
        Ok(Self {
            ed25519_secret: ed,
            x25519_secret: x,
        })
    }

    pub fn ed25519_public(&self) -> [u8; 32] {
        SigningKey::from_bytes(&self.ed25519_secret)
            .verifying_key()
            .to_bytes()
    }

    pub fn x25519_public(&self) -> [u8; 32] {
        let sk = X25519Secret::from(self.x25519_secret);
        X25519PublicKey::from(&sk).to_bytes()
    }

    pub fn short_fingerprint(&self) -> String {
        short_fingerprint_for_pubkey(&self.ed25519_public())
    }

    pub fn sign(&self, message: &[u8]) -> [u8; 64] {
        SigningKey::from_bytes(&self.ed25519_secret)
            .sign(message)
            .to_bytes()
    }

    pub fn diffie_hellman(&self, peer_x25519_pub: &[u8; 32]) -> [u8; 32] {
        let sk = X25519Secret::from(self.x25519_secret);
        let pk = X25519PublicKey::from(*peer_x25519_pub);
        sk.diffie_hellman(&pk).to_bytes()
    }

    pub fn export_secret_material(&self) -> [u8; 64] {
        let mut out = [0u8; 64];
        out[..32].copy_from_slice(&self.ed25519_secret);
        out[32..].copy_from_slice(&self.x25519_secret);
        out
    }
}

pub fn verify_ed25519(pubkey: &[u8; 32], message: &[u8], signature: &[u8; 64]) -> Result<(), CryptoError> {
    let vk = VerifyingKey::from_bytes(pubkey).map_err(|_| CryptoError::InvalidKeyLength)?;
    let sig = Signature::from_bytes(signature);
    vk.verify(message, &sig)
        .map_err(|_| CryptoError::InvalidSignature)
}

pub fn short_fingerprint_for_pubkey(pubkey: &[u8; 32]) -> String {
    const ALPHABET: &[u8] = b"ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    let digest = blake3_hash(pubkey);
    (0..6)
        .map(|i| ALPHABET[(digest[i] as usize) % ALPHABET.len()] as char)
        .collect()
}

pub fn generate_recovery_mnemonic() -> Result<String, CryptoError> {
    let entropy = random_bytes::<16>();
    let mnemonic = Mnemonic::from_entropy(&entropy).map_err(|e| CryptoError::Mnemonic(e.to_string()))?;
    Ok(mnemonic.to_string())
}

pub fn identity_from_mnemonic(phrase: &str) -> Result<IdentityKeypair, CryptoError> {
    let mnemonic = Mnemonic::parse_normalized(phrase).map_err(|e| CryptoError::Mnemonic(e.to_string()))?;
    let seed = mnemonic.to_seed("");
    let mut s32 = [0u8; 32];
    hkdf_sha256(b"whinechat-bip39-v1", &seed, b"root", &mut s32)?;
    IdentityKeypair::from_seed_bytes(&s32)
}

pub fn generate_totp_secret_base32() -> String {
    Secret::generate_secret().to_encoded().to_string()
}

pub fn verify_totp_code(secret_base32: &str, code: &str) -> Result<bool, CryptoError> {
    let raw = Secret::Encoded(secret_base32.to_string())
        .to_bytes()
        .map_err(|e| CryptoError::Totp(e.to_string()))?;
    let totp = TOTP::new(
        Algorithm::SHA1,
        6,
        1,
        30,
        raw,
        Some("WhineChat".to_string()),
        "user".to_string(),
    )
    .map_err(|e| CryptoError::Totp(e.to_string()))?;
    totp.check_current(code)
        .map_err(|e| CryptoError::Totp(e.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn aead_roundtrip_both_hw_and_sw_paths() {
        let key = random_bytes::<32>();
        let nonce = random_bytes::<12>();
        let aad = b"whinechat-test-aad";
        let msg = b"hello mesh world";

        let aes_ct = aead_encrypt(&key, &nonce, aad, msg, Some(AeadChoice::Aes256Gcm)).unwrap();
        let cha_ct = aead_encrypt(&key, &nonce, aad, msg, Some(AeadChoice::ChaCha20Poly1305)).unwrap();

        assert_eq!(aes_ct[0], CIPHER_AES_256_GCM);
        assert_eq!(cha_ct[0], CIPHER_CHACHA20_POLY1305);
        assert_eq!(aead_decrypt(&key, aad, &aes_ct).unwrap(), msg);
        assert_eq!(aead_decrypt(&key, aad, &cha_ct).unwrap(), msg);
        assert!(aead_decrypt(&key, b"wrong-aad", &aes_ct).is_err());
    }

    #[test]
    fn padding_buckets_hide_exact_length() {
        let short = pad_envelope(b"hi");
        assert_eq!(short.len(), 256);
        assert_eq!(unpad_envelope(&short).unwrap(), b"hi");
        let med = pad_envelope(&vec![42u8; 300]);
        assert_eq!(med.len(), 512);
        assert_eq!(unpad_envelope(&med).unwrap().len(), 300);
        let mid = pad_envelope(&vec![42u8; 600]);
        assert_eq!(mid.len(), 1024);
        assert_eq!(unpad_envelope(&mid).unwrap().len(), 600);
        let larger = pad_envelope(&vec![42u8; 1200]);
        assert_eq!(larger.len(), 2048);
        assert_eq!(unpad_envelope(&larger).unwrap().len(), 1200);
    }

    #[test]
    fn ed25519_sign_and_x25519_dh() {
        let alice = IdentityKeypair::generate();
        let bob = IdentityKeypair::generate();
        let sig = alice.sign(b"record-v1");
        assert!(verify_ed25519(&alice.ed25519_public(), b"record-v1", &sig).is_ok());
        assert!(verify_ed25519(&alice.ed25519_public(), b"tampered", &sig).is_err());
        assert_eq!(
            alice.diffie_hellman(&bob.x25519_public()),
            bob.diffie_hellman(&alice.x25519_public())
        );
    }

    #[test]
    fn pow_nonce_verifies() {
        let payload = b"public-topic-record";
        let nonce = compute_pow_nonce(payload, 8);
        assert!(verify_pow_nonce(payload, nonce, 8));
    }

    #[test]
    fn bip39_recovery_is_deterministic() {
        let phrase = generate_recovery_mnemonic().unwrap();
        let a = identity_from_mnemonic(&phrase).unwrap();
        let b = identity_from_mnemonic(&phrase).unwrap();
        assert_eq!(a.ed25519_public(), b.ed25519_public());
        assert_eq!(a.short_fingerprint(), b.short_fingerprint());
    }
}
