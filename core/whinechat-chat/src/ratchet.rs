//! Signal-style Double Ratchet over vetted RustCrypto/dalek primitives
//! (`x25519-dalek`, `hkdf`, `hmac`, runtime AEAD AES-256-GCM / ChaCha20-Poly1305)
//! with bounded, zeroized skipped-message keys and sealed-sender wrapping.

use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use thiserror::Error;
use whinechat_crypto::{
    aead_decrypt, aead_encrypt, hkdf_sha256, hmac_sha256, pad_envelope, random_bytes,
    unpad_envelope, xchacha_open, xchacha_seal,
};
use x25519_dalek::{PublicKey, StaticSecret};
use zeroize::Zeroize;

const MAX_SKIP: usize = 64;
const MAX_SKIPPED_STORE: usize = 256;

#[derive(Debug, Error)]
pub enum RatchetError {
    #[error("crypto error: {0}")]
    Crypto(#[from] whinechat_crypto::CryptoError),
    #[error("too many skipped messages")]
    TooManySkipped,
    #[error("decrypt failed")]
    DecryptFailed,
    #[error("serialization failed")]
    CodecFailed,
}

mod serde_b64_bytes {
    use base64::engine::general_purpose::STANDARD as B64;
    use base64::Engine as _;
    use serde::{de, Deserializer, Serializer};
    use std::fmt;

    pub fn serialize<S>(bytes: &[u8], s: S) -> Result<S::Ok, S::Error>
    where
        S: Serializer,
    {
        s.serialize_str(&B64.encode(bytes))
    }

    pub fn deserialize<'de, D>(d: D) -> Result<Vec<u8>, D::Error>
    where
        D: Deserializer<'de>,
    {
        struct BytesOrB64Visitor;

        impl<'de> de::Visitor<'de> for BytesOrB64Visitor {
            type Value = Vec<u8>;

            fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
                f.write_str("a base64 string or byte array")
            }

            fn visit_str<E>(self, v: &str) -> Result<Self::Value, E>
            where
                E: de::Error,
            {
                B64.decode(v.trim()).map_err(de::Error::custom)
            }

            fn visit_bytes<E>(self, v: &[u8]) -> Result<Self::Value, E>
            where
                E: de::Error,
            {
                Ok(v.to_vec())
            }

            fn visit_seq<A>(self, mut seq: A) -> Result<Self::Value, A::Error>
            where
                A: de::SeqAccess<'de>,
            {
                let mut out = Vec::with_capacity(seq.size_hint().unwrap_or(0));
                while let Some(b) = seq.next_element::<u8>()? {
                    out.push(b);
                }
                Ok(out)
            }
        }

        d.deserialize_any(BytesOrB64Visitor)
    }
}

mod serde_b64_array {
    use super::serde_b64_bytes;
    use serde::{de, Deserializer, Serializer};

    pub fn serialize<S, const N: usize>(bytes: &[u8; N], s: S) -> Result<S::Ok, S::Error>
    where
        S: Serializer,
    {
        serde_b64_bytes::serialize(bytes.as_slice(), s)
    }

    pub fn deserialize<'de, D, const N: usize>(d: D) -> Result<[u8; N], D::Error>
    where
        D: Deserializer<'de>,
    {
        let vec = serde_b64_bytes::deserialize(d)?;
        let len = vec.len();
        vec.try_into()
            .map_err(|_| de::Error::invalid_length(len, &"fixed byte array"))
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RatchetHeader {
    #[serde(with = "serde_b64_array")]
    pub dh_pub: [u8; 32],
    pub prev_chain_len: u32,
    pub msg_num: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RatchetMessage {
    pub header: RatchetHeader,
    #[serde(with = "serde_b64_array")]
    pub nonce: [u8; 12],
    #[serde(with = "serde_b64_bytes")]
    pub ciphertext: Vec<u8>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RatchetSessionSnapshot {
    pub dh_self_secret: [u8; 32],
    pub dh_self_pub: [u8; 32],
    pub dh_remote_pub: Option<[u8; 32]>,
    pub root_key: [u8; 32],
    pub send_chain_key: Option<[u8; 32]>,
    pub recv_chain_key: Option<[u8; 32]>,
    pub send_n: u32,
    pub recv_n: u32,
    pub prev_n: u32,
    pub skipped: Vec<([u8; 32], u32, [u8; 32])>,
}

pub struct DoubleRatchetSession {
    dh_self_secret: [u8; 32],
    dh_self_pub: [u8; 32],
    dh_remote_pub: Option<[u8; 32]>,
    root_key: [u8; 32],
    send_chain_key: Option<[u8; 32]>,
    recv_chain_key: Option<[u8; 32]>,
    send_n: u32,
    recv_n: u32,
    prev_n: u32,
    skipped: BTreeMap<([u8; 32], u32), [u8; 32]>,
}

impl Drop for DoubleRatchetSession {
    fn drop(&mut self) {
        self.dh_self_secret.zeroize();
        self.root_key.zeroize();
        if let Some(k) = self.send_chain_key.as_mut() {
            k.zeroize();
        }
        if let Some(k) = self.recv_chain_key.as_mut() {
            k.zeroize();
        }
        for v in self.skipped.values_mut() {
            v.zeroize();
        }
    }
}

impl DoubleRatchetSession {
    pub fn init_alice(shared_secret: [u8; 32], bob_dh_pub: [u8; 32]) -> Result<Self, RatchetError> {
        let dh_self_secret = random_bytes::<32>();
        let sk = StaticSecret::from(dh_self_secret);
        let dh_self_pub = PublicKey::from(&sk).to_bytes();
        let dh_out = sk.diffie_hellman(&PublicKey::from(bob_dh_pub)).to_bytes();
        let (root_key, send_ck) = kdf_rk(&shared_secret, &dh_out)?;
        Ok(Self {
            dh_self_secret,
            dh_self_pub,
            dh_remote_pub: Some(bob_dh_pub),
            root_key,
            send_chain_key: Some(send_ck),
            recv_chain_key: None,
            send_n: 0,
            recv_n: 0,
            prev_n: 0,
            skipped: BTreeMap::new(),
        })
    }

    pub fn to_json(&self) -> Result<String, RatchetError> {
        let skipped = self
            .skipped
            .iter()
            .map(|((dh, n), mk)| (*dh, *n, *mk))
            .collect();
        let snap = RatchetSessionSnapshot {
            dh_self_secret: self.dh_self_secret,
            dh_self_pub: self.dh_self_pub,
            dh_remote_pub: self.dh_remote_pub,
            root_key: self.root_key,
            send_chain_key: self.send_chain_key,
            recv_chain_key: self.recv_chain_key,
            send_n: self.send_n,
            recv_n: self.recv_n,
            prev_n: self.prev_n,
            skipped,
        };
        serde_json::to_string(&snap).map_err(|_| RatchetError::CodecFailed)
    }

    pub fn from_json(s: &str) -> Result<Self, RatchetError> {
        let snap: RatchetSessionSnapshot = serde_json::from_str(s).map_err(|_| RatchetError::CodecFailed)?;
        let mut skipped = BTreeMap::new();
        for (dh, n, mk) in snap.skipped {
            skipped.insert((dh, n), mk);
        }
        Ok(Self {
            dh_self_secret: snap.dh_self_secret,
            dh_self_pub: snap.dh_self_pub,
            dh_remote_pub: snap.dh_remote_pub,
            root_key: snap.root_key,
            send_chain_key: snap.send_chain_key,
            recv_chain_key: snap.recv_chain_key,
            send_n: snap.send_n,
            recv_n: snap.recv_n,
            prev_n: snap.prev_n,
            skipped,
        })
    }

    pub fn init_bob(shared_secret: [u8; 32], bob_dh_secret: [u8; 32]) -> Self {
        let sk = StaticSecret::from(bob_dh_secret);
        let dh_self_pub = PublicKey::from(&sk).to_bytes();
        Self {
            dh_self_secret: bob_dh_secret,
            dh_self_pub,
            dh_remote_pub: None,
            root_key: shared_secret,
            send_chain_key: None,
            recv_chain_key: None,
            send_n: 0,
            recv_n: 0,
            prev_n: 0,
            skipped: BTreeMap::new(),
        }
    }

    pub fn encrypt(&mut self, plaintext: &[u8], aad: &[u8]) -> Result<RatchetMessage, RatchetError> {
        let ck = self.send_chain_key.ok_or(RatchetError::DecryptFailed)?;
        let (next_ck, mk) = kdf_ck(&ck);
        self.send_chain_key = Some(next_ck);
        let header = RatchetHeader {
            dh_pub: self.dh_self_pub,
            prev_chain_len: self.prev_n,
            msg_num: self.send_n,
        };
        self.send_n += 1;
        let nonce = random_bytes::<12>();
        let mut full_aad = Vec::from(aad);
        full_aad.extend_from_slice(&header.dh_pub);
        full_aad.extend_from_slice(&header.msg_num.to_le_bytes());
        let padded = pad_envelope(plaintext);
        let ciphertext = aead_encrypt(&mk, &nonce, &full_aad, &padded, None)?;
        Ok(RatchetMessage {
            header,
            nonce,
            ciphertext,
        })
    }

    pub fn decrypt(&mut self, msg: &RatchetMessage, aad: &[u8]) -> Result<Vec<u8>, RatchetError> {
        let mut full_aad = Vec::from(aad);
        full_aad.extend_from_slice(&msg.header.dh_pub);
        full_aad.extend_from_slice(&msg.header.msg_num.to_le_bytes());

        if let Some(mut mk) = self.skipped.remove(&(msg.header.dh_pub, msg.header.msg_num)) {
            let padded = aead_decrypt(&mk, &full_aad, &msg.ciphertext).map_err(|_| RatchetError::DecryptFailed)?;
            mk.zeroize();
            return Ok(unpad_envelope(&padded)?);
        }

        if self.dh_remote_pub != Some(msg.header.dh_pub) {
            self.skip_message_keys(msg.header.prev_chain_len)?;
            self.dh_ratchet(&msg.header.dh_pub)?;
        }

        self.skip_message_keys(msg.header.msg_num)?;
        let ck = self.recv_chain_key.ok_or(RatchetError::DecryptFailed)?;
        let (next_ck, mut mk) = kdf_ck(&ck);
        self.recv_chain_key = Some(next_ck);
        self.recv_n += 1;
        let padded = aead_decrypt(&mk, &full_aad, &msg.ciphertext).map_err(|_| RatchetError::DecryptFailed)?;
        mk.zeroize();
        Ok(unpad_envelope(&padded)?)
    }

    fn skip_message_keys(&mut self, until: u32) -> Result<(), RatchetError> {
        if self.recv_n.saturating_add(MAX_SKIP as u32) < until {
            return Err(RatchetError::TooManySkipped);
        }
        if let Some(mut ck) = self.recv_chain_key {
            let remote = self.dh_remote_pub.ok_or(RatchetError::DecryptFailed)?;
            while self.recv_n < until {
                let (next_ck, mk) = kdf_ck(&ck);
                ck = next_ck;
                if self.skipped.len() >= MAX_SKIPPED_STORE {
                    if let Some(first_key) = self.skipped.keys().next().cloned() {
                        if let Some(mut old) = self.skipped.remove(&first_key) {
                            old.zeroize();
                        }
                    }
                }
                self.skipped.insert((remote, self.recv_n), mk);
                self.recv_n += 1;
            }
            self.recv_chain_key = Some(ck);
        }
        Ok(())
    }

    fn dh_ratchet(&mut self, new_remote_pub: &[u8; 32]) -> Result<(), RatchetError> {
        self.prev_n = self.send_n;
        self.send_n = 0;
        self.recv_n = 0;
        self.dh_remote_pub = Some(*new_remote_pub);

        let cur_sk = StaticSecret::from(self.dh_self_secret);
        let dh_recv = cur_sk.diffie_hellman(&PublicKey::from(*new_remote_pub)).to_bytes();
        let (rk1, recv_ck) = kdf_rk(&self.root_key, &dh_recv)?;
        self.root_key = rk1;
        self.recv_chain_key = Some(recv_ck);

        let next_secret = random_bytes::<32>();
        let next_sk = StaticSecret::from(next_secret);
        let next_pub = PublicKey::from(&next_sk).to_bytes();
        let dh_send = next_sk.diffie_hellman(&PublicKey::from(*new_remote_pub)).to_bytes();
        let (rk2, send_ck) = kdf_rk(&self.root_key, &dh_send)?;
        self.dh_self_secret.zeroize();
        self.dh_self_secret = next_secret;
        self.dh_self_pub = next_pub;
        self.root_key = rk2;
        self.send_chain_key = Some(send_ck);
        Ok(())
    }
}

fn kdf_rk(root_key: &[u8; 32], dh_out: &[u8; 32]) -> Result<([u8; 32], [u8; 32]), RatchetError> {
    let mut buf = [0u8; 64];
    hkdf_sha256(root_key, dh_out, b"whinechat-dr-rk-v1", &mut buf)?;
    let mut rk = [0u8; 32];
    let mut ck = [0u8; 32];
    rk.copy_from_slice(&buf[..32]);
    ck.copy_from_slice(&buf[32..64]);
    buf.zeroize();
    Ok((rk, ck))
}

fn kdf_ck(chain_key: &[u8; 32]) -> ([u8; 32], [u8; 32]) {
    let msg_key = hmac_sha256(chain_key, &[0x01]);
    let next_ck = hmac_sha256(chain_key, &[0x02]);
    (next_ck, msg_key)
}

/// Wraps an inner ratchet message inside a sealed-sender outer envelope so
/// relays and mailboxes never see the sender's identity public key.
pub fn seal_sender_envelope(
    recipient_mailbox_key: &[u8; 32],
    sender_pubkey: &[u8; 32],
    inner: &RatchetMessage,
) -> Result<Vec<u8>, RatchetError> {
    let inner_bytes = serde_json::to_vec(&(sender_pubkey, inner)).map_err(|_| RatchetError::CodecFailed)?;
    let padded = pad_envelope(&inner_bytes);
    Ok(xchacha_seal(recipient_mailbox_key, b"whinechat-sealed-sender-v1", &padded)?)
}

pub fn open_sender_envelope(
    recipient_mailbox_key: &[u8; 32],
    sealed: &[u8],
) -> Result<([u8; 32], RatchetMessage), RatchetError> {
    let padded = xchacha_open(recipient_mailbox_key, b"whinechat-sealed-sender-v1", sealed)?;
    let raw = unpad_envelope(&padded)?;
    serde_json::from_slice(&raw).map_err(|_| RatchetError::CodecFailed)
}
