pub mod erasure;
pub mod outbox;

pub use erasure::{decode_shards, encode_shards, scalar_xor_encode, scalar_xor_recover_one, ErasureError, ShardSet};
pub use outbox::{DeliveryState, OutboxEntry, OutboxError, PersistentOutbox};

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn outbox_persists_and_deduplicates() {
        let mut outbox = PersistentOutbox::open_in_memory().unwrap();
        let entry = OutboxEntry {
            message_id: [1u8; 32],
            conversation_id: "dm-test".into(),
            sequence_number: 1,
            mailbox_topic: [2u8; 32],
            sealed_payload: b"opaque-ciphertext".to_vec(),
            state: DeliveryState::Queued,
            attempts: 0,
            next_retry_epoch_sec: 10,
            expires_epoch_sec: 5000,
            mailbox_copies: 0,
            created_epoch_sec: 10,
        };
        outbox.enqueue(&entry).unwrap();
        assert_eq!(outbox.due_entries(20, 10).unwrap().len(), 1);
        outbox
            .update_state(&entry.message_id, DeliveryState::StoredInMailbox, 3, 1, 30)
            .unwrap();
        assert_eq!(outbox.get_state(&entry.message_id).unwrap(), DeliveryState::StoredInMailbox);
        assert!(outbox.record_incoming_once([9u8; 32], 100).unwrap());
        assert!(!outbox.record_incoming_once([9u8; 32], 101).unwrap());
    }

    #[test]
    fn erasure_recovers_missing_mailbox_shards_and_matches_scalar_fallback() {
        let payload = b"encrypted padded message surviving partial mailbox churn!".to_vec();
        let set = encode_shards(&payload, 3, 2).unwrap();
        // Drop two original shards; keep 1 original + 2 recovery shards.
        let surviving: Vec<_> = set
            .shards
            .iter()
            .filter(|(idx, is_rec, _)| *is_rec || *idx == 1)
            .cloned()
            .collect();
        let recovered = decode_shards(3, 2, set.shard_len, set.original_len, &surviving).unwrap();
        assert_eq!(recovered, payload);

        let (_, xor_shards) = scalar_xor_encode(&payload, 3);
        let mut damaged: Vec<Option<Vec<u8>>> = xor_shards.into_iter().map(Some).collect();
        damaged[0] = None;
        assert_eq!(scalar_xor_recover_one(&damaged, 3, payload.len()).unwrap(), payload);
    }
}
