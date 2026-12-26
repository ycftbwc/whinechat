//! Epoch-rekeyed group E2E encryption (Sender-Key model distributed over
//! pairwise Double Ratchet channels). Removing a member rotates the epoch key
//! immediately so future messages stay forward-secret. See DECISIONS.md ADR-006.

use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;
use whinechat_crypto::{aead_decrypt, aead_encrypt, hkdf_sha256, pad_envelope, random_bytes, unpad_envelope};
use whinechat_crypto::CryptoError;
use zeroize::Zeroize;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GroupMessage {
    pub group_id: String,
    pub epoch: u64,
    pub seq: u64,
    pub sender_pubkey: [u8; 32],
    pub nonce: [u8; 12],
    pub ciphertext: Vec<u8>,
}

pub struct GroupCryptoState {
    pub group_id: String,
    pub epoch: u64,
    pub members: BTreeSet<[u8; 32]>,
    epoch_key: [u8; 32],
    next_seq: u64,
}

impl Drop for GroupCryptoState {
    fn drop(&mut self) {
        self.epoch_key.zeroize();
    }
}

impl GroupCryptoState {
    pub fn create(group_id: &str, initial_members: BTreeSet<[u8; 32]>) -> Self {
        Self {
            group_id: group_id.to_string(),
            epoch: 1,
            members: initial_members,
            epoch_key: random_bytes::<32>(),
            next_seq: 1,
        }
    }

    pub fn current_epoch_key(&self) -> [u8; 32] {
        self.epoch_key
    }

    /// Removes a member and immediately rotates to a fresh independent epoch key.
    pub fn remove_member_and_rekey(&mut self, member_pubkey: &[u8; 32]) {
        self.members.remove(member_pubkey);
        self.epoch_key.zeroize();
        self.epoch += 1;
        self.epoch_key = random_bytes::<32>();
        self.next_seq = 1;
    }

    pub fn group_mailbox_topic(&self) -> Result<[u8; 32], CryptoError> {
        let mut topic = [0u8; 32];
        let info = format!("whinechat/group-mbx/{}/{}", self.group_id, self.epoch);
        hkdf_sha256(b"group-mbx-salt", &self.epoch_key, info.as_bytes(), &mut topic)?;
        Ok(topic)
    }

    pub fn encrypt(&mut self, sender_pubkey: [u8; 32], plaintext: &[u8]) -> Result<GroupMessage, CryptoError> {
        let nonce = random_bytes::<12>();
        let seq = self.next_seq;
        self.next_seq += 1;
        let aad = format!("grp:{}:{}:{}", self.group_id, self.epoch, seq);
        let padded = pad_envelope(plaintext);
        let ciphertext = aead_encrypt(&self.epoch_key, &nonce, aad.as_bytes(), &padded, None)?;
        Ok(GroupMessage {
            group_id: self.group_id.clone(),
            epoch: self.epoch,
            seq,
            sender_pubkey,
            nonce,
            ciphertext,
        })
    }

    pub fn decrypt_with_epoch_key(epoch_key: &[u8; 32], msg: &GroupMessage) -> Result<Vec<u8>, CryptoError> {
        let aad = format!("grp:{}:{}:{}", msg.group_id, msg.epoch, msg.seq);
        let padded = aead_decrypt(epoch_key, aad.as_bytes(), &msg.ciphertext)?;
        unpad_envelope(&padded)
    }
}
