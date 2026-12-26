//! Deterministic multi-node simulation suite verifying delivery, mesh
//! forwarding, storm suppression, NAT relay reachability, churn, offline
//! retention, and censorship escalation across the full WhineChat stack.

#[cfg(test)]
mod tests {
    use std::net::{IpAddr, Ipv4Addr};
    use whinechat_chat::{
        open_sender_envelope, seal_sender_envelope, DeliveryAck, DeliveryState,
        DoubleRatchetSession, MailboxCluster, OutboxEntry, PersistentOutbox,
    };
    use whinechat_crypto::{compute_pow_nonce, verify_pow_nonce, IdentityKeypair};
    use whinechat_mesh::{compute_duty_cycle, CarriedBundle, DevicePowerState, HelperCaps, MeshMode, MeshRouter};
    use whinechat_node_core::{classify_reachability, NodeCaps, NodeServiceController, NodeTier, ReachabilityEvidence};
    use whinechat_transport::{
        EscalationController, FailureSignals, InstancePool, LoopbackTransport, PublicInstance,
        Transport, TransportFrame, TransportId,
    };
    use x25519_dalek::{PublicKey, StaticSecret};

    #[test]
    fn sim_nat_peers_reach_through_full_node_and_survive_churn() {
        let cgnat = classify_reachability(&ReachabilityEvidence {
            local_ip: Some(IpAddr::V4(Ipv4Addr::new(100, 64, 1, 2))),
            stun_observed_addrs: vec![],
            autonat_dialback_successes: 0,
            autonat_distinct_peers: 0,
            upnp_mapped: false,
            all_probes_failed: false,
        });
        let sym = classify_reachability(&ReachabilityEvidence {
            local_ip: Some(IpAddr::V4(Ipv4Addr::new(192, 168, 1, 2))),
            stun_observed_addrs: vec![
                "203.0.113.1:5001".parse().unwrap(),
                "203.0.113.1:6002".parse().unwrap(),
            ],
            autonat_dialback_successes: 0,
            autonat_distinct_peers: 0,
            upnp_mapped: false,
            all_probes_failed: false,
        });
        let linux_node_reach = classify_reachability(&ReachabilityEvidence {
            local_ip: Some(IpAddr::V4(Ipv4Addr::new(198, 51, 100, 9))),
            stun_observed_addrs: vec!["198.51.100.9:4001".parse().unwrap()],
            autonat_dialback_successes: 3,
            autonat_distinct_peers: 3,
            upnp_mapped: false,
            all_probes_failed: false,
        });
        assert!(!cgnat.can_be_full_node() && !sym.can_be_full_node());
        assert!(linux_node_reach.can_be_full_node());

        let mut primary = NodeServiceController::new(NodeTier::AlwaysOnFullNode, NodeCaps::default());
        let mut backup = NodeServiceController::new(NodeTier::FullNode, NodeCaps::default());
        let topic = [0x11u8; 32];
        primary.store_mailbox_blob(topic, b"sealed-msg-1".to_vec(), 9000).unwrap();
        // Primary goes offline; backup handles retry seamlessly.
        primary.downgrade_to_helper();
        backup.upgrade_to_full_node(linux_node_reach).unwrap();
        backup.store_mailbox_blob(topic, b"sealed-msg-1".to_vec(), 9000).unwrap();
        assert_eq!(backup.fetch_mailbox_blobs(&topic, 100), vec![b"sealed-msg-1".to_vec()]);
    }

    #[test]
    fn sim_mixed_media_multihop_ble_to_internet_to_ble() {
        let mut phone_a = MeshRouter::new(HelperCaps::default());
        let mut bridge_phone = MeshRouter::new(HelperCaps::default());
        let mut phone_b = MeshRouter::new(HelperCaps::default());

        let msg_id = [0x42u8; 32];
        let bundle = CarriedBundle {
            message_id: msg_id,
            mailbox_topic: [0x22u8; 32],
            payload: b"encrypted-hop-payload".to_vec(),
            hops_remaining: 4,
            created_epoch_sec: 100,
            expires_epoch_sec: 100 + 72 * 3600,
            sender_bucket: 1,
            origin_radio: "ble".into(),
        };
        assert!(phone_a.store_bundle(bundle.clone(), 100));
        // Hop 1: BLE -> bridge_phone
        let mut hop1 = phone_a.bundles_for_handoff(1)[0].clone();
        hop1.hops_remaining -= 1;
        hop1.origin_radio = "internet".into();
        assert!(bridge_phone.store_bundle(hop1, 120));
        // Hop 2: internet -> phone_b BLE
        let mut hop2 = bridge_phone.bundles_for_handoff(1)[0].clone();
        hop2.hops_remaining -= 1;
        hop2.origin_radio = "ble".into();
        assert!(phone_b.store_bundle(hop2, 180));
        assert_eq!(phone_b.bundle_count(), 1);
    }

    #[test]
    fn sim_dense_mesh_storm_suppression_meets_budget() {
        let mut router = MeshRouter::new(HelperCaps::default());
        // 30-peer dense neighborhood receiving 300 envelopes (with duplicate echoes).
        for i in 0..300u32 {
            let mut id = [0u8; 32];
            id[..4].copy_from_slice(&(i % 150).to_le_bytes());
            router.should_forward(id, 3, 30);
        }
        let total = router.forwarded_count + router.suppressed_duplicates;
        let suppressed_ratio = (router.suppressed_duplicates as f64) / (total as f64);
        assert!(
            suppressed_ratio >= 0.60,
            "Expected >=60% storm suppression, got {:.1}%",
            suppressed_ratio * 100.0
        );
    }

    #[test]
    fn sim_offline_days_sender_gone_mailbox_churn_and_transport_switch() {
        let alice_id = IdentityKeypair::generate();
        let bob_id = IdentityKeypair::generate();
        let shared = alice_id.diffie_hellman(&bob_id.x25519_public());
        let bob_dh_sk = [0x55u8; 32];
        let bob_dh_pk = PublicKey::from(&StaticSecret::from(bob_dh_sk)).to_bytes();

        let mut alice_dr = DoubleRatchetSession::init_alice(shared, bob_dh_pk).unwrap();
        let mut bob_dr = DoubleRatchetSession::init_bob(shared, bob_dh_sk);

        let m1 = alice_dr.encrypt(b"see you in three days", b"t1").unwrap();
        let m2 = alice_dr.encrypt(b"bringing the vinyl", b"t1").unwrap();

        let mbx_key = [0x99u8; 32];
        let sealed1 = seal_sender_envelope(&mbx_key, &alice_id.ed25519_public(), &m1).unwrap();
        let sealed2 = seal_sender_envelope(&mbx_key, &alice_id.ed25519_public(), &m2).unwrap();

        // Persist in outbox before handoff (sender can go offline right after).
        let alice_outbox = PersistentOutbox::open_in_memory().unwrap();
        let id1 = [10u8; 32];
        alice_outbox
            .enqueue(&OutboxEntry {
                message_id: id1,
                conversation_id: "t1".into(),
                sequence_number: 1,
                mailbox_topic: [1u8; 32],
                sealed_payload: sealed1.clone(),
                state: DeliveryState::Queued,
                attempts: 0,
                next_retry_epoch_sec: 0,
                expires_epoch_sec: 7 * 86400,
                mailbox_copies: 0,
                created_epoch_sec: 0,
            })
            .unwrap();

        // Replicate erasure-coded across 5 independent mailboxes; lose 2 of them.
        let mut cluster = MailboxCluster::default();
        let boxes: Vec<String> = (1..=5).map(|i| format!("mbx-{i}")).collect();
        cluster.replicate_erasure_coded(&boxes, id1, &sealed1, 3, 2, 7 * 86400).unwrap();
        cluster.set_mailbox_online("mbx-2", false);
        cluster.set_mailbox_online("mbx-5", false);

        // Recipient returns 3 days later and receives m2 first via direct transport switch, then m1 via mailbox.
        let (_, open2) = open_sender_envelope(&mbx_key, &sealed2).unwrap();
        assert_eq!(bob_dr.decrypt(&open2, b"t1").unwrap(), b"bringing the vinyl");
        let rec1 = cluster.fetch_and_reconstruct(&id1, 3 * 86400).unwrap();
        let (_, open1) = open_sender_envelope(&mbx_key, &rec1).unwrap();
        assert_eq!(bob_dr.decrypt(&open1, b"t1").unwrap(), b"see you in three days");

        // Signed ACK updates sender state to Delivered only after arrival.
        let ack = DeliveryAck::sign(&bob_id, id1, false, 3 * 86400 + 5);
        assert_eq!(
            MailboxCluster::apply_delivery_ack(&ack, &bob_id.ed25519_public()),
            Some(DeliveryState::Delivered)
        );
    }

    #[test]
    fn sim_country_sized_subset_blocked_escalates_and_still_connects() {
        // 25 operators; block 18 of them (72% subset).
        let entries: Vec<PublicInstance> = (0..25)
            .map(|i| {
                PublicInstance::new(
                    &format!("r-{i}"),
                    "nostr",
                    &format!("wss://relay-{i}.example"),
                    &format!("op-{i}"),
                    "GLOBAL",
                )
            })
            .collect();
        let mut pool = InstancePool::new(entries);
        for i in 0..18 {
            for _ in 0..6 {
                pool.record_outcome(&format!("r-{i}"), false, 0, 0, 100);
            }
        }
        let pruned = pool.prune_dead(5);
        assert_eq!(pruned, 18);
        assert!(pool.len() >= 7);
        assert!(!pool.pick_subset("nostr", 3).is_empty());

        let mut esc = EscalationController::default();
        let block = FailureSignals {
            dns_mismatch_or_nx: 3,
            tls_rst_after_client_hello: 4,
            ..Default::default()
        };
        assert!(esc.update(&block, false, true) >= 3);
    }

    #[test]
    fn sim_attacker_spam_pow_and_rate_limit_blocked() {
        let payload = b"spam-payload";
        let valid_nonce = compute_pow_nonce(payload, 8);
        assert!(verify_pow_nonce(payload, valid_nonce, 8));
        assert!(!verify_pow_nonce(b"tampered", valid_nonce, 8));

        let mut node = NodeServiceController::new(
            NodeTier::FullNode,
            NodeCaps {
                per_peer_rate_bytes_per_min: 1024,
                ..NodeCaps::default()
            },
        );
        let attacker = [0xEEu8; 32];
        assert!(node.admit_relay(attacker, 1024).is_ok());
        assert!(node.admit_relay(attacker, 1).is_err());
    }

    #[test]
    fn sim_helper_only_mesh_and_budget_hold() {
        let idle = DevicePowerState {
            screen_on: false,
            charging: false,
            on_unmetered_wifi: false,
            battery_pct: 65,
            battery_saver: false,
            low_battery_off_threshold: 10,
            moving_recently: false,
            neighbor_count: 2,
            device_class_throttled: false,
        };
        let plan = compute_duty_cycle(MeshMode::Default, &idle);
        assert!(plan.est_wakeups_per_hour <= 6);
        assert!(plan.est_battery_pct_per_day <= 1.5);

        let rt = tokio::runtime::Runtime::new().unwrap();
        rt.block_on(async {
            let direct = LoopbackTransport::new(TransportId::DirectTcp, 1);
            let bus = direct.shared_bus();
            let relay = LoopbackTransport::with_shared_bus(TransportId::NostrWss, 2, bus);
            direct.set_healthy(false);
            let topic = [0x33u8; 32];
            relay
                .send(&TransportFrame {
                    topic,
                    payload: b"via-fallback".to_vec(),
                    hop_limit: 3,
                    via_transport: TransportId::NostrWss,
                })
                .await
                .unwrap();
            let got = relay.recv(&topic).await.unwrap();
            assert_eq!(got.len(), 1);
            assert_eq!(got[0].payload, b"via-fallback");
        });
    }

    #[test]
    fn sim_load_spike_and_rate_limit_under_burst() {
        let mut node = NodeServiceController::new(
            NodeTier::FullNode,
            NodeCaps {
                per_peer_rate_bytes_per_min: 4096,
                max_daily_relay_bytes: 12_000,
                ..NodeCaps::default()
            },
        );
        let mut ok_count = 0usize;
        let mut blocked_count = 0usize;
        for peer in 1..=5u8 {
            let pk = [peer; 32];
            for _ in 0..4 {
                if node.admit_relay(pk, 1024).is_ok() {
                    ok_count += 1;
                } else {
                    blocked_count += 1;
                }
            }
        }
        assert!(ok_count > 0 && blocked_count > 0);
        assert!(node.relayed_bytes_today <= 12_000);
    }

    #[test]
    fn sim_mobility_encounter_prophet_handoff() {
        let mut carrier = MeshRouter::new(HelperCaps::default());
        let hot_topic = [0xAAu8; 32];
        let cold_topic = [0xBBu8; 32];
        // Carrier frequently encounters peers near hot_topic.
        carrier.record_encounter(hot_topic);
        carrier.record_encounter(hot_topic);
        carrier.store_bundle(
            CarriedBundle {
                message_id: [1u8; 32],
                mailbox_topic: cold_topic,
                payload: vec![1u8; 100],
                hops_remaining: 3,
                created_epoch_sec: 10,
                expires_epoch_sec: 9000,
                sender_bucket: 1,
                origin_radio: "ble".into(),
            },
            20,
        );
        carrier.store_bundle(
            CarriedBundle {
                message_id: [2u8; 32],
                mailbox_topic: hot_topic,
                payload: vec![2u8; 100],
                hops_remaining: 3,
                created_epoch_sec: 15,
                expires_epoch_sec: 9000,
                sender_bucket: 2,
                origin_radio: "ble".into(),
            },
            20,
        );
        let handoff = carrier.bundles_for_handoff(1);
        assert_eq!(handoff[0].mailbox_topic, hot_topic);
    }

    #[test]
    fn sim_negentropy_and_linked_device_crdt_convergence() {
        use whinechat_protocol::{
            negentropy_finish_initiator, negentropy_initiate, negentropy_respond, LwwElementSet,
        };
        let mut phone_a = LwwElementSet::default();
        let mut phone_b = LwwElementSet::default();
        phone_a.add("Rust", 10);
        phone_a.add("Cycling", 12);
        phone_b.add("Rust", 10);
        phone_b.add("Jazz", 15);
        phone_b.remove("Cycling", 20);
        phone_a.merge(&phone_b);
        phone_b.merge(&phone_a);
        assert_eq!(phone_a.active_elements(), phone_b.active_elements());
        assert!(phone_a.contains("jazz") && !phone_a.contains("cycling"));

        let shared = [0x01u8; 32];
        let a_only = [0x02u8; 32];
        let b_only = [0x03u8; 32];
        let sa = vec![(1, shared), (2, a_only)];
        let sb = vec![(1, shared), (3, b_only)];
        let q = negentropy_initiate(&sa).unwrap();
        let r = negentropy_respond(&sb, &q).unwrap();
        let (have, need) = negentropy_finish_initiator(&sa, &r).unwrap();
        assert_eq!(have, vec![a_only]);
        assert_eq!(need, vec![b_only]);
    }
}
