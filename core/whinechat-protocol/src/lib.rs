//! Transport-independent wire records, CRDTs, Negentropy reconciliation,
//! epoch-rotating rendezvous topics, private pairwise mailboxes, signed
//! contact cards, visibility encryption, signed instance lists, and updates.

use ciborium::{from_reader, into_writer};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};
use thiserror::Error;
use whinechat_crypto::{
    aead_decrypt, aead_encrypt, blake3_hash, hkdf_sha256, random_bytes, verify_ed25519,
    verify_pow_nonce, IdentityKeypair,
};

#[derive(Debug, Error)]
pub enum ProtocolError {
    #[error("cbor encode/decode failed: {0}")]
    Cbor(String),
    #[error("compression failed: {0}")]
    Compression(String),
    #[error("invalid signature")]
    InvalidSignature,
    #[error("invalid proof of work")]
    InvalidPow,
    #[error("crypto error: {0}")]
    Crypto(#[from] whinechat_crypto::CryptoError),
    #[error("unauthorized signer")]
    UnauthorizedSigner,
    #[error("expired record")]
    Expired,
    #[error("negentropy error: {0}")]
    Negentropy(String),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum Visibility {
    Public,
    NearbyOnly,
    FriendsOnly,
    Private,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum RecordKind {
    Profile,
    TagSet,
    DeviceRevocation,
    CooccurrenceStats,
    InstanceList,
    UpdateManifest,
    NodeAnnouncement,
}

/// Content-addressed, signed, transport-independent record.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SignedRecord {
    pub kind: RecordKind,
    pub author_pubkey: [u8; 32],
    pub lamport_ts: u64,
    pub created_epoch_sec: u64,
    pub ttl_sec: u64,
    pub pow_nonce: u64,
    pub payload: Vec<u8>,
    #[serde(with = "whinechat_crypto::serde_sig64")]
    pub signature: [u8; 64],
}

impl SignedRecord {
    pub fn sign_new(
        keys: &IdentityKeypair,
        kind: RecordKind,
        lamport_ts: u64,
        created_epoch_sec: u64,
        ttl_sec: u64,
        payload: Vec<u8>,
        pow_bits: u8,
    ) -> Self {
        let author_pubkey = keys.ed25519_public();
        let body = signing_bytes(&kind, &author_pubkey, lamport_ts, created_epoch_sec, ttl_sec, &payload);
        let pow_nonce = if pow_bits > 0 {
            whinechat_crypto::compute_pow_nonce(&body, pow_bits)
        } else {
            0
        };
        let mut full = body;
        full.extend_from_slice(&pow_nonce.to_le_bytes());
        let signature = keys.sign(&full);
        Self {
            kind,
            author_pubkey,
            lamport_ts,
            created_epoch_sec,
            ttl_sec,
            pow_nonce,
            payload,
            signature,
        }
    }

    pub fn verify(&self, min_pow_bits: u8, now_epoch_sec: u64) -> Result<(), ProtocolError> {
        if self.ttl_sec > 0 && now_epoch_sec > self.created_epoch_sec.saturating_add(self.ttl_sec) {
            return Err(ProtocolError::Expired);
        }
        let body = signing_bytes(
            &self.kind,
            &self.author_pubkey,
            self.lamport_ts,
            self.created_epoch_sec,
            self.ttl_sec,
            &self.payload,
        );
        if min_pow_bits > 0 && !verify_pow_nonce(&body, self.pow_nonce, min_pow_bits) {
            return Err(ProtocolError::InvalidPow);
        }
        let mut full = body;
        full.extend_from_slice(&self.pow_nonce.to_le_bytes());
        verify_ed25519(&self.author_pubkey, &full, &self.signature)
            .map_err(|_| ProtocolError::InvalidSignature)
    }

    pub fn content_id(&self) -> [u8; 32] {
        let bytes = encode_cbor(self).unwrap_or_default();
        blake3_hash(&bytes)
    }
}

fn signing_bytes(
    kind: &RecordKind,
    author: &[u8; 32],
    lamport: u64,
    created: u64,
    ttl: u64,
    payload: &[u8],
) -> Vec<u8> {
    let mut out = Vec::with_capacity(64 + payload.len());
    out.extend_from_slice(b"whinechat-rec-v1");
    out.extend_from_slice(&encode_cbor(kind).unwrap_or_default());
    out.extend_from_slice(author);
    out.extend_from_slice(&lamport.to_le_bytes());
    out.extend_from_slice(&created.to_le_bytes());
    out.extend_from_slice(&ttl.to_le_bytes());
    out.extend_from_slice(payload);
    out
}

pub fn encode_cbor<T: Serialize>(value: &T) -> Result<Vec<u8>, ProtocolError> {
    let mut buf = Vec::new();
    into_writer(value, &mut buf).map_err(|e| ProtocolError::Cbor(e.to_string()))?;
    Ok(buf)
}

pub fn decode_cbor<T: for<'de> Deserialize<'de>>(bytes: &[u8]) -> Result<T, ProtocolError> {
    from_reader(bytes).map_err(|e| ProtocolError::Cbor(e.to_string()))
}

/// CRIME-safe compression: strictly for public, non-secret bulk records only.
pub fn compress_public_record(bytes: &[u8]) -> Result<Vec<u8>, ProtocolError> {
    zstd::encode_all(bytes, 3).map_err(|e| ProtocolError::Compression(e.to_string()))
}

pub fn decompress_public_record(bytes: &[u8]) -> Result<Vec<u8>, ProtocolError> {
    zstd::decode_all(bytes).map_err(|e| ProtocolError::Compression(e.to_string()))
}

/// Multi-script tag canonicalizer aligned with Kotlin TagEngine.
pub fn normalize_tag(raw: &str) -> String {
    raw.trim()
        .to_lowercase()
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
}

/// LWW-Register CRDT keyed by `(lamport_ts, author_pubkey)`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct LwwRegister<T> {
    pub value: T,
    pub lamport_ts: u64,
    pub author: [u8; 32],
}

impl<T> LwwRegister<T> {
    pub fn merge(&mut self, incoming: LwwRegister<T>) {
        if (incoming.lamport_ts, incoming.author) > (self.lamport_ts, self.author) {
            *self = incoming;
        }
    }
}

/// LWW-Element-Set CRDT for offline tag and member convergence.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct LwwElementSet {
    pub adds: BTreeMap<String, u64>,
    pub removes: BTreeMap<String, u64>,
}

impl LwwElementSet {
    pub fn add(&mut self, elem: &str, ts: u64) {
        let key = normalize_tag(elem);
        let entry = self.adds.entry(key).or_insert(0);
        if ts > *entry {
            *entry = ts;
        }
    }

    pub fn remove(&mut self, elem: &str, ts: u64) {
        let key = normalize_tag(elem);
        let entry = self.removes.entry(key).or_insert(0);
        if ts > *entry {
            *entry = ts;
        }
    }

    pub fn contains(&self, elem: &str) -> bool {
        let key = normalize_tag(elem);
        match (self.adds.get(&key), self.removes.get(&key)) {
            (Some(a), Some(r)) => a >= r,
            (Some(_), None) => true,
            _ => false,
        }
    }

    pub fn active_elements(&self) -> BTreeSet<String> {
        self.adds
            .keys()
            .filter(|k| self.contains(k))
            .cloned()
            .collect()
    }

    pub fn merge(&mut self, other: &LwwElementSet) {
        for (k, v) in &other.adds {
            let e = self.adds.entry(k.clone()).or_insert(0);
            if *v > *e {
                *e = *v;
            }
        }
        for (k, v) in &other.removes {
            let e = self.removes.entry(k.clone()).or_insert(0);
            if *v > *e {
                *e = *v;
            }
        }
    }
}

/// Signed append-only device revocation tombstone.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DeviceRevocation {
    pub revoked_device_pubkey: [u8; 32],
    pub reason: String,
    pub epoch_sec: u64,
    pub owner_pubkey: [u8; 32],
    #[serde(with = "whinechat_crypto::serde_sig64")]
    pub signature: [u8; 64],
}

impl DeviceRevocation {
    pub fn sign(owner: &IdentityKeypair, revoked_device_pubkey: [u8; 32], reason: &str, epoch_sec: u64) -> Self {
        let owner_pubkey = owner.ed25519_public();
        let mut msg = Vec::new();
        msg.extend_from_slice(b"whinechat-revoke-v1");
        msg.extend_from_slice(&owner_pubkey);
        msg.extend_from_slice(&revoked_device_pubkey);
        msg.extend_from_slice(&epoch_sec.to_le_bytes());
        msg.extend_from_slice(reason.as_bytes());
        let signature = owner.sign(&msg);
        Self {
            revoked_device_pubkey,
            reason: reason.to_string(),
            epoch_sec,
            owner_pubkey,
            signature,
        }
    }

    pub fn verify(&self) -> Result<(), ProtocolError> {
        let mut msg = Vec::new();
        msg.extend_from_slice(b"whinechat-revoke-v1");
        msg.extend_from_slice(&self.owner_pubkey);
        msg.extend_from_slice(&self.revoked_device_pubkey);
        msg.extend_from_slice(&self.epoch_sec.to_le_bytes());
        msg.extend_from_slice(self.reason.as_bytes());
        verify_ed25519(&self.owner_pubkey, &msg, &self.signature)
            .map_err(|_| ProtocolError::InvalidSignature)
    }
}

/// Signed contact card exchanged by QR, NFC, link, BLE, or overlay.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ContactCard {
    pub ed25519_pubkey: [u8; 32],
    pub x25519_pubkey: [u8; 32],
    pub prekey_x25519: [u8; 32],
    pub display_name: String,
    pub reachability_hints: Vec<String>,
    pub epoch_sec: u64,
    #[serde(with = "whinechat_crypto::serde_sig64")]
    pub signature: [u8; 64],
}

impl ContactCard {
    pub fn sign(
        keys: &IdentityKeypair,
        prekey_x25519: [u8; 32],
        display_name: &str,
        reachability_hints: Vec<String>,
        epoch_sec: u64,
    ) -> Self {
        let ed25519_pubkey = keys.ed25519_public();
        let x25519_pubkey = keys.x25519_public();
        let payload = card_bytes(&ed25519_pubkey, &x25519_pubkey, &prekey_x25519, display_name, &reachability_hints, epoch_sec);
        let signature = keys.sign(&payload);
        Self {
            ed25519_pubkey,
            x25519_pubkey,
            prekey_x25519,
            display_name: display_name.to_string(),
            reachability_hints,
            epoch_sec,
            signature,
        }
    }

    pub fn verify(&self) -> Result<(), ProtocolError> {
        let payload = card_bytes(
            &self.ed25519_pubkey,
            &self.x25519_pubkey,
            &self.prekey_x25519,
            &self.display_name,
            &self.reachability_hints,
            self.epoch_sec,
        );
        verify_ed25519(&self.ed25519_pubkey, &payload, &self.signature)
            .map_err(|_| ProtocolError::InvalidSignature)
    }
}

fn card_bytes(
    ed: &[u8; 32],
    x: &[u8; 32],
    pre: &[u8; 32],
    name: &str,
    hints: &[String],
    epoch: u64,
) -> Vec<u8> {
    let mut out = Vec::new();
    out.extend_from_slice(b"whinechat-card-v1");
    out.extend_from_slice(ed);
    out.extend_from_slice(x);
    out.extend_from_slice(pre);
    out.extend_from_slice(name.as_bytes());
    out.extend_from_slice(&epoch.to_le_bytes());
    for h in hints {
        out.extend_from_slice(h.as_bytes());
    }
    out
}

/// Derives an epoch-rotating public rendezvous topic for a tag and optional coarse geohash.
/// Low-entropy common tags remain guessable by observers probing the same topic; see ARCHITECTURE.md.
pub fn derive_rendezvous_topic(tag: &str, geohash_cell: Option<&str>, epoch_day: u64) -> [u8; 32] {
    let mut h = blake3::Hasher::new();
    h.update(b"whinechat/rendezvous/v1");
    h.update(&epoch_day.to_le_bytes());
    h.update(normalize_tag(tag).as_bytes());
    if let Some(cell) = geohash_cell {
        h.update(b"|geo:");
        h.update(cell.trim().to_lowercase().as_bytes());
    }
    *h.finalize().as_bytes()
}

/// Derives an unlinkable, epoch-rotating private mailbox topic for a contact pair.
pub fn derive_private_mailbox_topic(pair_shared_secret: &[u8; 32], epoch_hour: u64) -> Result<[u8; 32], ProtocolError> {
    let mut topic = [0u8; 32];
    let info = format!("whinechat/mailbox/v1/{epoch_hour}");
    hkdf_sha256(b"mailbox-salt-v1", pair_shared_secret, info.as_bytes(), &mut topic)?;
    Ok(topic)
}

/// Cryptographically enforces field visibility by encrypting non-public fields.
pub fn encrypt_restricted_field(
    visibility: Visibility,
    authorized_key: &[u8; 32],
    plaintext: &[u8],
) -> Result<Option<Vec<u8>>, ProtocolError> {
    match visibility {
        Visibility::Private => Ok(None),
        Visibility::Public => Ok(Some(plaintext.to_vec())),
        Visibility::NearbyOnly | Visibility::FriendsOnly => {
            let nonce = random_bytes::<12>();
            let aad = match visibility {
                Visibility::NearbyOnly => b"vis:nearby".as_slice(),
                Visibility::FriendsOnly => b"vis:friends".as_slice(),
                _ => unreachable!(),
            };
            let ct = aead_encrypt(authorized_key, &nonce, aad, plaintext, None)?;
            Ok(Some(ct))
        }
    }
}

pub fn decrypt_restricted_field(
    visibility: Visibility,
    authorized_key: &[u8; 32],
    ciphertext: &[u8],
) -> Result<Vec<u8>, ProtocolError> {
    match visibility {
        Visibility::Public => Ok(ciphertext.to_vec()),
        Visibility::Private => Err(ProtocolError::UnauthorizedSigner),
        Visibility::NearbyOnly => Ok(aead_decrypt(authorized_key, b"vis:nearby", ciphertext)?),
        Visibility::FriendsOnly => Ok(aead_decrypt(authorized_key, b"vis:friends", ciphertext)?),
    }
}

/// Signed instance list bundle verified against the pinned release Ed25519 key.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SignedInstanceBundle {
    pub schema_version: u32,
    pub epoch_sec: u64,
    pub payload_json: String,
    pub signer_pubkey: [u8; 32],
    #[serde(with = "whinechat_crypto::serde_sig64")]
    pub signature: [u8; 64],
}

impl SignedInstanceBundle {
    pub fn verify_against(&self, pinned_pubkey: &[u8; 32]) -> Result<(), ProtocolError> {
        if &self.signer_pubkey != pinned_pubkey {
            return Err(ProtocolError::UnauthorizedSigner);
        }
        let mut msg = Vec::new();
        msg.extend_from_slice(b"whinechat-instances-v1");
        msg.extend_from_slice(&self.schema_version.to_le_bytes());
        msg.extend_from_slice(&self.epoch_sec.to_le_bytes());
        msg.extend_from_slice(self.payload_json.as_bytes());
        verify_ed25519(pinned_pubkey, &msg, &self.signature)
            .map_err(|_| ProtocolError::InvalidSignature)
    }
}

/// Signed update manifest distributed over the P2P network.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UpdateManifest {
    pub version: String,
    pub target: String,
    pub sha256_hex: String,
    pub magnet_or_cid: String,
    pub released_epoch_sec: u64,
    pub signer_pubkey: [u8; 32],
    #[serde(with = "whinechat_crypto::serde_sig64")]
    pub signature: [u8; 64],
}

impl UpdateManifest {
    pub fn verify_against(&self, pinned_pubkey: &[u8; 32]) -> Result<(), ProtocolError> {
        if &self.signer_pubkey != pinned_pubkey {
            return Err(ProtocolError::UnauthorizedSigner);
        }
        let mut msg = Vec::new();
        msg.extend_from_slice(b"whinechat-update-v1");
        msg.extend_from_slice(self.version.as_bytes());
        msg.extend_from_slice(self.target.as_bytes());
        msg.extend_from_slice(self.sha256_hex.as_bytes());
        msg.extend_from_slice(self.magnet_or_cid.as_bytes());
        msg.extend_from_slice(&self.released_epoch_sec.to_le_bytes());
        verify_ed25519(pinned_pubkey, &msg, &self.signature)
            .map_err(|_| ProtocolError::InvalidSignature)
    }
}

/// Compact set-reconciliation digest helper for short BLE/Wi-Fi encounters.
pub fn compute_set_fingerprint(ids: &[[u8; 32]]) -> [u8; 32] {
    let mut sorted = ids.to_vec();
    sorted.sort();
    let mut h = blake3::Hasher::new();
    h.update(b"whinechat-set-fp-v1");
    for id in sorted {
        h.update(&id);
    }
    *h.finalize().as_bytes()
}

pub fn encode_geohash_coarse(lat: f64, lon: f64) -> String {
    // Precision 4 = ~39 km x 19 km cell (never exact coordinates).
    let coord = geohash::Coord { x: lon, y: lat };
    geohash::encode(coord, 4).unwrap_or_default()
}

fn build_negentropy_storage(
    records: &[(u64, [u8; 32])],
) -> Result<negentropy::NegentropyStorageVector, ProtocolError> {
    let mut storage = negentropy::NegentropyStorageVector::new();
    for (ts, id) in records {
        let neg_id = negentropy::Id::from_slice(id)
            .map_err(|e| ProtocolError::Negentropy(format!("{e:?}")))?;
        storage
            .insert(*ts, neg_id)
            .map_err(|e| ProtocolError::Negentropy(format!("{e:?}")))?;
    }
    storage
        .seal()
        .map_err(|e| ProtocolError::Negentropy(format!("{e:?}")))?;
    Ok(storage)
}

/// Initiates a Negentropy (`0.5.3`) prefix-range set reconciliation exchange.
pub fn negentropy_initiate(records: &[(u64, [u8; 32])]) -> Result<Vec<u8>, ProtocolError> {
    let storage = build_negentropy_storage(records)?;
    let mut session = negentropy::Negentropy::borrowed(&storage, 0)
        .map_err(|e| ProtocolError::Negentropy(format!("{e:?}")))?;
    session
        .initiate()
        .map_err(|e| ProtocolError::Negentropy(format!("{e:?}")))
}

/// Responds to an initiator's Negentropy reconciliation query (server/peer side).
pub fn negentropy_respond(records: &[(u64, [u8; 32])], query: &[u8]) -> Result<Vec<u8>, ProtocolError> {
    let storage = build_negentropy_storage(records)?;
    let mut session = negentropy::Negentropy::borrowed(&storage, 0)
        .map_err(|e| ProtocolError::Negentropy(format!("{e:?}")))?;
    session
        .reconcile(query)
        .map_err(|e| ProtocolError::Negentropy(format!("{e:?}")))
}

/// Symmetric reconciliation delta `(have_ids, need_ids)`.
pub type NegentropyDelta = (Vec<[u8; 32]>, Vec<[u8; 32]>);

/// Finishes an initiator round, returning `(have_ids, need_ids)` identifying the
/// exact symmetric delta between both peers without transferring full sets.
pub fn negentropy_finish_initiator(
    records: &[(u64, [u8; 32])],
    reply: &[u8],
) -> Result<NegentropyDelta, ProtocolError> {
    let storage = build_negentropy_storage(records)?;
    let mut session = negentropy::Negentropy::borrowed(&storage, 0)
        .map_err(|e| ProtocolError::Negentropy(format!("{e:?}")))?;
    let _ = session
        .initiate()
        .map_err(|e| ProtocolError::Negentropy(format!("{e:?}")))?;
    let mut have = Vec::new();
    let mut need = Vec::new();
    let _ = session
        .reconcile_with_ids(reply, &mut have, &mut need)
        .map_err(|e| ProtocolError::Negentropy(format!("{e:?}")))?;
    let have_arr = have.into_iter().map(|id| *id.as_bytes()).collect();
    let need_arr = need.into_iter().map(|id| *id.as_bytes()).collect();
    Ok((have_arr, need_arr))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn signed_record_and_pow_verify() {
        let keys = IdentityKeypair::generate();
        let rec = SignedRecord::sign_new(&keys, RecordKind::Profile, 1, 1000, 3600, b"hi".to_vec(), 4);
        assert!(rec.verify(4, 1500).is_ok());
        assert!(rec.verify(4, 6000).is_err());
    }

    #[test]
    fn lww_element_set_converges_both_directions() {
        let mut a = LwwElementSet::default();
        let mut b = LwwElementSet::default();
        a.add("Coffee", 10);
        b.add("Coffee", 10);
        b.remove("coffee", 20);
        a.merge(&b);
        b.merge(&a);
        assert!(!a.contains("coffee"));
        assert!(!b.contains("coffee"));
        assert_eq!(a.active_elements(), b.active_elements());
    }

    #[test]
    fn rendezvous_and_private_mailbox_rotate_per_epoch() {
        let t1 = derive_rendezvous_topic("Coffee", Some("u33d"), 1);
        let t2 = derive_rendezvous_topic("coffee", Some("u33d"), 2);
        assert_ne!(t1, t2);

        let secret = [9u8; 32];
        let m1 = derive_private_mailbox_topic(&secret, 100).unwrap();
        let m2 = derive_private_mailbox_topic(&secret, 101).unwrap();
        assert_ne!(m1, m2);
    }

    #[test]
    fn visibility_encryption_drops_private_and_protects_friends() {
        let key = random_bytes::<32>();
        assert!(encrypt_restricted_field(Visibility::Private, &key, b"secret").unwrap().is_none());
        let enc = encrypt_restricted_field(Visibility::FriendsOnly, &key, b"vinyl").unwrap().unwrap();
        assert_ne!(enc, b"vinyl");
        assert_eq!(decrypt_restricted_field(Visibility::FriendsOnly, &key, &enc).unwrap(), b"vinyl");
    }

    #[test]
    fn revocation_and_contact_card_signatures_verify() {
        let owner = IdentityKeypair::generate();
        let dev = IdentityKeypair::generate();
        let rev = DeviceRevocation::sign(&owner, dev.ed25519_public(), "lost phone", 42);
        assert!(rev.verify().is_ok());

        let card = ContactCard::sign(&owner, dev.x25519_public(), "Deniz", vec!["wss://example".into()], 42);
        assert!(card.verify().is_ok());
    }

    #[test]
    fn public_compression_roundtrip() {
        let raw = vec![b'a'; 2048];
        let z = compress_public_record(&raw).unwrap();
        assert!(z.len() < raw.len());
        assert_eq!(decompress_public_record(&z).unwrap(), raw);
    }

    #[test]
    fn negentropy_finds_exact_symmetric_diff() {
        let shared = [0x11u8; 32];
        let only_a = [0x22u8; 32];
        let only_b = [0x33u8; 32];
        let set_a = vec![(100, shared), (200, only_a)];
        let set_b = vec![(100, shared), (300, only_b)];
        let init = negentropy_initiate(&set_a).unwrap();
        let reply = negentropy_respond(&set_b, &init).unwrap();
        let (have, need) = negentropy_finish_initiator(&set_a, &reply).unwrap();
        assert_eq!(have, vec![only_a]);
        assert_eq!(need, vec![only_b]);
    }
}
