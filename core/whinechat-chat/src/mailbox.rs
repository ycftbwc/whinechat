//! Multi-mailbox replication, TTL tracking, pre-expiry re-replication, and
//! signed recipient delivery acknowledgments.

use crate::erasure::{decode_shards, encode_shards, ErasureError};
use crate::outbox::DeliveryState;
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use whinechat_crypto::{verify_ed25519, IdentityKeypair};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeliveryAck {
    pub message_id: [u8; 32],
    pub recipient_pubkey: [u8; 32],
    pub is_read_receipt: bool,
    pub ack_epoch_sec: u64,
    #[serde(with = "whinechat_crypto::serde_sig64")]
    pub signature: [u8; 64],
}

impl DeliveryAck {
    pub fn sign(recipient: &IdentityKeypair, message_id: [u8; 32], is_read_receipt: bool, ack_epoch_sec: u64) -> Self {
        let recipient_pubkey = recipient.ed25519_public();
        let bytes = ack_signing_bytes(&message_id, &recipient_pubkey, is_read_receipt, ack_epoch_sec);
        let signature = recipient.sign(&bytes);
        Self {
            message_id,
            recipient_pubkey,
            is_read_receipt,
            ack_epoch_sec,
            signature,
        }
    }

    pub fn verify(&self, expected_recipient: &[u8; 32]) -> bool {
        if &self.recipient_pubkey != expected_recipient {
            return false;
        }
        let bytes = ack_signing_bytes(&self.message_id, &self.recipient_pubkey, self.is_read_receipt, self.ack_epoch_sec);
        verify_ed25519(expected_recipient, &bytes, &self.signature).is_ok()
    }
}

fn ack_signing_bytes(id: &[u8; 32], recipient: &[u8; 32], read: bool, ts: u64) -> Vec<u8> {
    let mut out = Vec::with_capacity(73);
    out.extend_from_slice(b"whinechat-ack-v1");
    out.extend_from_slice(id);
    out.extend_from_slice(recipient);
    out.push(if read { 1 } else { 0 });
    out.extend_from_slice(&ts.to_le_bytes());
    out
}

#[derive(Debug, Clone)]
pub struct StoredShard {
    pub mailbox_id: String,
    pub message_id: [u8; 32],
    pub index: usize,
    pub is_recovery: bool,
    pub data_shards: usize,
    pub recovery_shards: usize,
    pub shard_len: usize,
    pub original_len: usize,
    pub payload: Vec<u8>,
    pub expires_epoch_sec: u64,
}

/// Models replication across multiple independent anonymous mailboxes (Nostr
/// relays, Full Nodes, personal mailbox nodes, MQTT/ntfy carriers) with churn
/// resilience via Reed-Solomon erasure coding.
#[derive(Default)]
pub struct MailboxCluster {
    shards: HashMap<String, Vec<StoredShard>>,
    offline_mailboxes: HashSet<String>,
}

impl MailboxCluster {
    pub fn set_mailbox_online(&mut self, mailbox_id: &str, online: bool) {
        if online {
            self.offline_mailboxes.remove(mailbox_id);
        } else {
            self.offline_mailboxes.insert(mailbox_id.to_string());
        }
    }

    pub fn replicate_erasure_coded(
        &mut self,
        mailbox_ids: &[String],
        message_id: [u8; 32],
        sealed_payload: &[u8],
        data_shards: usize,
        recovery_shards: usize,
        expires_epoch_sec: u64,
    ) -> Result<usize, ErasureError> {
        let encoded = encode_shards(sealed_payload, data_shards, recovery_shards)?;
        let mut stored = 0usize;
        for (slot, (idx, is_rec, bytes)) in encoded.shards.into_iter().enumerate() {
            if let Some(mbx) = mailbox_ids.get(slot % mailbox_ids.len()) {
                if self.offline_mailboxes.contains(mbx) {
                    continue;
                }
                self.shards.entry(mbx.clone()).or_default().push(StoredShard {
                    mailbox_id: mbx.clone(),
                    message_id,
                    index: idx,
                    is_recovery: is_rec,
                    data_shards: encoded.data_shards,
                    recovery_shards: encoded.recovery_shards,
                    shard_len: encoded.shard_len,
                    original_len: encoded.original_len,
                    payload: bytes,
                    expires_epoch_sec,
                });
                stored += 1;
            }
        }
        Ok(stored)
    }

    pub fn fetch_and_reconstruct(&self, message_id: &[u8; 32], now_sec: u64) -> Result<Vec<u8>, ErasureError> {
        let mut collected = Vec::new();
        let mut meta: Option<(usize, usize, usize, usize)> = None;
        for (mbx, list) in &self.shards {
            if self.offline_mailboxes.contains(mbx) {
                continue;
            }
            for s in list {
                if &s.message_id == message_id && s.expires_epoch_sec > now_sec {
                    meta = Some((s.data_shards, s.recovery_shards, s.shard_len, s.original_len));
                    collected.push((s.index, s.is_recovery, s.payload.clone()));
                }
            }
        }
        let (k, m, slen, olen) = meta.ok_or(ErasureError::InsufficientShards)?;
        decode_shards(k, m, slen, olen, &collected)
    }

    pub fn needs_rereplication(expires_epoch_sec: u64, now_sec: u64, threshold_sec: u64) -> bool {
        expires_epoch_sec.saturating_sub(now_sec) <= threshold_sec
    }

    pub fn apply_delivery_ack(ack: &DeliveryAck, expected_recipient: &[u8; 32]) -> Option<DeliveryState> {
        if !ack.verify(expected_recipient) {
            return None;
        }
        Some(if ack.is_read_receipt {
            DeliveryState::Read
        } else {
            DeliveryState::Delivered
        })
    }
}
