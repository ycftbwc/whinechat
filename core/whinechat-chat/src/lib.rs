pub mod erasure;
pub mod group;
pub mod mailbox;
pub mod mls;
pub mod outbox;
pub mod ratchet;

pub use erasure::{decode_shards, encode_shards, scalar_xor_encode, scalar_xor_recover_one, ErasureError, ShardSet};
pub use group::{GroupCryptoState, GroupMessage};
pub use mailbox::{DeliveryAck, MailboxCluster, StoredShard};
pub use mls::{
    mls_add_member, mls_create_group, mls_encrypt_application, mls_export_group_info,
    mls_generate_key_package, mls_join_external, mls_join_from_welcome, mls_process_message,
    mls_remove_member, select_winning_commit, MlsAddResult, MlsCommitResult, MlsProcessedMessage,
};
pub use outbox::{DeliveryState, OutboxEntry, OutboxError, PersistentOutbox};
pub use ratchet::{open_sender_envelope, seal_sender_envelope, DoubleRatchetSession, RatchetError, RatchetHeader, RatchetMessage};

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::BTreeSet;
    use whinechat_crypto::IdentityKeypair;
    use x25519_dalek::{PublicKey, StaticSecret};

    #[test]
    fn double_ratchet_handles_out_of_order_and_sealed_sender() {
        let shared = [0x33u8; 32];
        let bob_sk_bytes = [0x44u8; 32];
        let bob_pub = PublicKey::from(&StaticSecret::from(bob_sk_bytes)).to_bytes();

        let mut alice = DoubleRatchetSession::init_alice(shared, bob_pub).unwrap();
        let mut bob = DoubleRatchetSession::init_bob(shared, bob_sk_bytes);

        let m1 = alice.encrypt(b"first message", b"conv-1").unwrap();
        let m2 = alice.encrypt(b"second message", b"conv-1").unwrap();

        // Deliver out of order (m2 before m1).
        assert_eq!(bob.decrypt(&m2, b"conv-1").unwrap(), b"second message");
        assert_eq!(bob.decrypt(&m1, b"conv-1").unwrap(), b"first message");

        // Reply rotates DH ratchet (post-compromise security).
        let reply = bob.encrypt(b"hello back", b"conv-1").unwrap();
        assert_eq!(alice.decrypt(&reply, b"conv-1").unwrap(), b"hello back");

        // Sealed sender hides identity key from intermediate carrier.
        let mbx_key = [0x77u8; 32];
        let sender_pk = [0x88u8; 32];
        let sealed = seal_sender_envelope(&mbx_key, &sender_pk, &m1).unwrap();
        let (opened_pk, opened_msg) = open_sender_envelope(&mbx_key, &sealed).unwrap();
        assert_eq!(opened_pk, sender_pk);
        assert_eq!(opened_msg.header.msg_num, m1.header.msg_num);
    }

    #[test]
    fn group_rekey_blocks_removed_member_from_future_messages() {
        let alice = [1u8; 32];
        let bob = [2u8; 32];
        let carol = [3u8; 32];
        let mut members = BTreeSet::new();
        members.insert(alice);
        members.insert(bob);
        members.insert(carol);

        let mut grp = GroupCryptoState::create("cyclists", members);
        let old_key = grp.current_epoch_key();
        let msg1 = grp.encrypt(alice, b"before removal").unwrap();
        assert_eq!(GroupCryptoState::decrypt_with_epoch_key(&old_key, &msg1).unwrap(), b"before removal");

        grp.remove_member_and_rekey(&carol);
        let msg2 = grp.encrypt(alice, b"after removal").unwrap();
        assert!(GroupCryptoState::decrypt_with_epoch_key(&old_key, &msg2).is_err());
        assert_eq!(
            GroupCryptoState::decrypt_with_epoch_key(&grp.current_epoch_key(), &msg2).unwrap(),
            b"after removal"
        );
    }

    #[test]
    fn mailbox_cluster_survives_churn_and_verifies_signed_ack() {
        let bob_keys = IdentityKeypair::generate();
        let mailboxes = vec![
            "mbx-1".to_string(),
            "mbx-2".to_string(),
            "mbx-3".to_string(),
            "mbx-4".to_string(),
            "mbx-5".to_string(),
        ];
        let mut cluster = MailboxCluster::default();
        let msg_id = [5u8; 32];
        let payload = b"encrypted offline envelope carried across mailboxes".to_vec();
        assert_eq!(
            cluster
                .replicate_erasure_coded(&mailboxes, msg_id, &payload, 3, 2, 10_000)
                .unwrap(),
            5
        );
        // Take 2 mailboxes completely offline (churn).
        cluster.set_mailbox_online("mbx-1", false);
        cluster.set_mailbox_online("mbx-4", false);
        assert_eq!(cluster.fetch_and_reconstruct(&msg_id, 500).unwrap(), payload);

        let ack = DeliveryAck::sign(&bob_keys, msg_id, false, 600);
        assert_eq!(
            MailboxCluster::apply_delivery_ack(&ack, &bob_keys.ed25519_public()),
            Some(DeliveryState::Delivered)
        );
        let bogus = [9u8; 32];
        assert_eq!(MailboxCluster::apply_delivery_ack(&ack, &bogus), None);
    }

    #[test]
    fn scalar_xor_fallback_recovers_missing_shard() {
        let payload = b"fallback recovery check".to_vec();
        let (_, xor_shards) = scalar_xor_encode(&payload, 3);
        let mut damaged: Vec<Option<Vec<u8>>> = xor_shards.into_iter().map(Some).collect();
        damaged[1] = None;
        assert_eq!(scalar_xor_recover_one(&damaged, 3, payload.len()).unwrap(), payload);
    }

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
    fn ratchet_message_json_is_compact_and_accepts_legacy_byte_arrays() {
        let shared = [0x55u8; 32];
        let bob_sk_bytes = [0x66u8; 32];
        let bob_pub = PublicKey::from(&StaticSecret::from(bob_sk_bytes)).to_bytes();

        let mut alice = DoubleRatchetSession::init_alice(shared, bob_pub).unwrap();
        let mut bob_compact = DoubleRatchetSession::init_bob(shared, bob_sk_bytes);
        let mut bob_legacy = DoubleRatchetSession::init_bob(shared, bob_sk_bytes);

        let body = format!("lora-protobuf-chunked-{}", "Z".repeat(260));
        let msg = alice.encrypt(body.as_bytes(), b"conv-compact").unwrap();

        let compact_json = serde_json::to_string(&msg).unwrap();
        assert!(
            compact_json.len() < 950,
            "expected compact RatchetMessage JSON < 950 B, got {}",
            compact_json.len()
        );
        let decoded_compact: RatchetMessage = serde_json::from_str(&compact_json).unwrap();
        assert_eq!(
            bob_compact.decrypt(&decoded_compact, b"conv-compact").unwrap(),
            body.as_bytes()
        );

        let legacy_json = serde_json::json!({
            "header": {
                "dh_pub": msg.header.dh_pub.to_vec(),
                "prev_chain_len": msg.header.prev_chain_len,
                "msg_num": msg.header.msg_num,
            },
            "nonce": msg.nonce.to_vec(),
            "ciphertext": msg.ciphertext,
        })
        .to_string();
        assert!(legacy_json.len() > compact_json.len());
        let decoded_legacy: RatchetMessage = serde_json::from_str(&legacy_json).unwrap();
        assert_eq!(
            bob_legacy.decrypt(&decoded_legacy, b"conv-compact").unwrap(),
            body.as_bytes()
        );
    }
}
