//! Real RFC 9420 MLS (Messaging Layer Security) group encryption powered by
//! `openmls 0.10.0` with `openmls_rust_crypto` (TreeKEM O(log N) forward
//! secrecy & post-compromise security) plus a deterministic serverless commit
//! tie-breaker for partitioned P2P meshes.

use base64::Engine as _;
use openmls::prelude::*;
use openmls_basic_credential::SignatureKeyPair;
use openmls_rust_crypto::OpenMlsRustCrypto;
use parking_lot::Mutex;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::sync::OnceLock;
use tls_codec::{Deserialize as _, Serialize as _};
use whinechat_crypto::blake3_hash;

const MLS_CIPHERSUITE: Ciphersuite =
    Ciphersuite::MLS_128_DHKEMX25519_CHACHA20POLY1305_SHA256_Ed25519;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MlsAddResult {
    pub commit_b64: String,
    pub welcome_b64: String,
    pub epoch: u64,
    pub member_leaf_index: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MlsCommitResult {
    pub commit_b64: String,
    pub epoch: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MlsProcessedMessage {
    pub kind: String,
    pub plaintext: String,
    pub sender_hex: String,
    pub epoch: u64,
}

struct IdentityContext {
    provider: OpenMlsRustCrypto,
    signer: SignatureKeyPair,
    credential_with_key: CredentialWithKey,
    groups: HashMap<String, MlsGroup>,
}

struct MlsEngine {
    identities: HashMap<String, IdentityContext>,
}

impl MlsEngine {
    fn new() -> Self {
        Self {
            identities: HashMap::new(),
        }
    }

    fn ensure_identity(&mut self, seed_hex: &str, display_name: &str) -> Result<&mut IdentityContext, String> {
        let key = seed_hex.trim().to_lowercase();
        if !self.identities.contains_key(&key) {
            let provider = OpenMlsRustCrypto::default();
            let id_label = format!("{display_name}:{}", &key[..key.len().min(12)]);
            let credential = BasicCredential::new(id_label.into_bytes());
            let signer = SignatureKeyPair::new(MLS_CIPHERSUITE.signature_algorithm())
                .map_err(|e| format!("mls signer keypair failed: {e:?}"))?;
            signer
                .store(provider.storage())
                .map_err(|e| format!("mls signer store failed: {e:?}"))?;
            let credential_with_key = CredentialWithKey {
                credential: credential.into(),
                signature_key: signer.public().into(),
            };
            self.identities.insert(
                key.clone(),
                IdentityContext {
                    provider,
                    signer,
                    credential_with_key,
                    groups: HashMap::new(),
                },
            );
        }
        self.identities
            .get_mut(&key)
            .ok_or_else(|| "mls identity missing".to_string())
    }
}

fn engine() -> &'static Mutex<MlsEngine> {
    static ENGINE: OnceLock<Mutex<MlsEngine>> = OnceLock::new();
    ENGINE.get_or_init(|| Mutex::new(MlsEngine::new()))
}

/// Deterministic serverless commit tie-breaker: given two competing commits at
/// the same epoch in a partitioned P2P mesh, every node picks the commit whose
/// `BLAKE3(epoch_be || commit_bytes)` digest is lexicographically smaller.
/// Returns `true` if `commit_a` wins over `commit_b`.
pub fn select_winning_commit(epoch: u64, commit_a: &[u8], commit_b: &[u8]) -> bool {
    let mut a = Vec::with_capacity(8 + commit_a.len());
    a.extend_from_slice(&epoch.to_be_bytes());
    a.extend_from_slice(commit_a);
    let mut b = Vec::with_capacity(8 + commit_b.len());
    b.extend_from_slice(&epoch.to_be_bytes());
    b.extend_from_slice(commit_b);
    blake3_hash(&a) <= blake3_hash(&b)
}

/// Generates and stores a fresh TLS-serialized MLS `KeyPackage` (base64) for an identity.
pub fn mls_generate_key_package(seed_hex: &str, display_name: &str) -> Result<String, String> {
    let mut guard = engine().lock();
    let ctx = guard.ensure_identity(seed_hex, display_name)?;
    let bundle = KeyPackage::builder()
        .build(
            MLS_CIPHERSUITE,
            &ctx.provider,
            &ctx.signer,
            ctx.credential_with_key.clone(),
        )
        .map_err(|e| format!("mls key package build failed: {e:?}"))?;
    let bytes = bundle
        .key_package()
        .tls_serialize_detached()
        .map_err(|e| format!("mls key package serialize failed: {e:?}"))?;
    Ok(base64::engine::general_purpose::STANDARD.encode(bytes))
}

/// Creates a new RFC 9420 MLS group with embedded ratchet-tree extension for
/// serverless peer joining. Returns the initial epoch (`0`).
pub fn mls_create_group(seed_hex: &str, display_name: &str, group_id: &str) -> Result<u64, String> {
    let mut guard = engine().lock();
    let ctx = guard.ensure_identity(seed_hex, display_name)?;
    let cfg = MlsGroupCreateConfig::builder()
        .ciphersuite(MLS_CIPHERSUITE)
        .use_ratchet_tree_extension(true)
        .build();
    let gid = GroupId::from_slice(group_id.as_bytes());
    let group = MlsGroup::new_with_group_id(
        &ctx.provider,
        &ctx.signer,
        &cfg,
        gid,
        ctx.credential_with_key.clone(),
    )
    .map_err(|e| format!("mls create group failed: {e:?}"))?;
    let epoch = group.epoch().as_u64();
    ctx.groups.insert(group_id.to_string(), group);
    Ok(epoch)
}

/// Adds a member using their base64-encoded MLS `KeyPackage`. Commits and merges
/// immediately, returning `(commit_b64, welcome_b64, new_epoch, leaf_index)`.
pub fn mls_add_member(
    seed_hex: &str,
    group_id: &str,
    member_key_package_b64: &str,
) -> Result<MlsAddResult, String> {
    let kp_bytes = base64::engine::general_purpose::STANDARD
        .decode(member_key_package_b64.trim())
        .map_err(|e| format!("invalid key package base64: {e}"))?;
    let kp_in = KeyPackageIn::tls_deserialize_exact(&kp_bytes)
        .map_err(|e| format!("invalid key package TLS: {e:?}"))?;

    let mut guard = engine().lock();
    let ctx = guard
        .identities
        .get_mut(&seed_hex.trim().to_lowercase())
        .ok_or_else(|| "mls identity not initialized".to_string())?;
    let kp = kp_in
        .validate(ctx.provider.crypto(), ProtocolVersion::Mls10)
        .map_err(|e| format!("invalid key package signature: {e:?}"))?;

    let group = ctx
        .groups
        .get_mut(group_id)
        .ok_or_else(|| "mls group not found".to_string())?;

    let (commit_out, welcome_out, _group_info) = group
        .add_members(&ctx.provider, &ctx.signer, &[kp])
        .map_err(|e| format!("mls add_members failed: {e:?}"))?;
    group
        .merge_pending_commit(&ctx.provider)
        .map_err(|e| format!("mls merge_pending_commit failed: {e:?}"))?;

    let member_leaf_index = group
        .members()
        .map(|m| m.index.u32())
        .max()
        .unwrap_or(0);
    let commit_bytes = commit_out
        .to_bytes()
        .map_err(|e| format!("mls commit encode failed: {e:?}"))?;
    let welcome_bytes = welcome_out
        .to_bytes()
        .map_err(|e| format!("mls welcome encode failed: {e:?}"))?;

    Ok(MlsAddResult {
        commit_b64: base64::engine::general_purpose::STANDARD.encode(commit_bytes),
        welcome_b64: base64::engine::general_purpose::STANDARD.encode(welcome_bytes),
        epoch: group.epoch().as_u64(),
        member_leaf_index,
    })
}

/// Joins an existing MLS group from a base64-encoded `Welcome` message.
pub fn mls_join_from_welcome(
    seed_hex: &str,
    group_id: &str,
    welcome_b64: &str,
) -> Result<u64, String> {
    let raw = base64::engine::general_purpose::STANDARD
        .decode(welcome_b64.trim())
        .map_err(|e| format!("invalid welcome base64: {e}"))?;
    let msg_in = MlsMessageIn::tls_deserialize_exact(&raw)
        .map_err(|e| format!("invalid welcome TLS: {e:?}"))?;
    let welcome = match msg_in.extract() {
        MlsMessageBodyIn::Welcome(w) => w,
        _ => return Err("message is not an MLS Welcome".to_string()),
    };

    let mut guard = engine().lock();
    let ctx = guard.ensure_identity(seed_hex, "Peer")?;
    let join_cfg = MlsGroupJoinConfig::builder()
        .use_ratchet_tree_extension(true)
        .build();
    let staged = StagedWelcome::new_from_welcome(&ctx.provider, &join_cfg, welcome, None)
        .map_err(|e| format!("mls staged welcome failed: {e:?}"))?;
    let group = staged
        .into_group(&ctx.provider)
        .map_err(|e| format!("mls into_group failed: {e:?}"))?;
    let epoch = group.epoch().as_u64();
    ctx.groups.insert(group_id.to_string(), group);
    Ok(epoch)
}

/// Removes a member by leaf index and advances the TreeKEM epoch for forward
/// secrecy and post-compromise security.
pub fn mls_remove_member(
    seed_hex: &str,
    group_id: &str,
    member_leaf_index: u32,
) -> Result<MlsCommitResult, String> {
    let mut guard = engine().lock();
    let ctx = guard
        .identities
        .get_mut(&seed_hex.trim().to_lowercase())
        .ok_or_else(|| "mls identity not initialized".to_string())?;
    let group = ctx
        .groups
        .get_mut(group_id)
        .ok_or_else(|| "mls group not found".to_string())?;

    let leaf = LeafNodeIndex::new(member_leaf_index);
    let (commit_out, _welcome_opt, _info_opt) = group
        .remove_members(&ctx.provider, &ctx.signer, &[leaf])
        .map_err(|e| format!("mls remove_members failed: {e:?}"))?;
    group
        .merge_pending_commit(&ctx.provider)
        .map_err(|e| format!("mls merge remove commit failed: {e:?}"))?;
    let commit_bytes = commit_out
        .to_bytes()
        .map_err(|e| format!("mls commit encode failed: {e:?}"))?;

    Ok(MlsCommitResult {
        commit_b64: base64::engine::general_purpose::STANDARD.encode(commit_bytes),
        epoch: group.epoch().as_u64(),
    })
}

/// Encrypts a UTF-8 application message inside the MLS group.
pub fn mls_encrypt_application(
    seed_hex: &str,
    group_id: &str,
    plaintext: &str,
) -> Result<String, String> {
    let mut guard = engine().lock();
    let ctx = guard
        .identities
        .get_mut(&seed_hex.trim().to_lowercase())
        .ok_or_else(|| "mls identity not initialized".to_string())?;
    let group = ctx
        .groups
        .get_mut(group_id)
        .ok_or_else(|| "mls group not found".to_string())?;
    let msg_out = group
        .create_message(&ctx.provider, &ctx.signer, plaintext.as_bytes())
        .map_err(|e| format!("mls create_message failed: {e:?}"))?;
    let bytes = msg_out
        .to_bytes()
        .map_err(|e| format!("mls message encode failed: {e:?}"))?;
    Ok(base64::engine::general_purpose::STANDARD.encode(bytes))
}

/// Processes an incoming base64 MLS `ApplicationMessage` or `Commit` message.
/// Commits are automatically staged and merged to advance the epoch.
pub fn mls_process_message(
    seed_hex: &str,
    group_id: &str,
    message_b64: &str,
) -> Result<MlsProcessedMessage, String> {
    let raw = base64::engine::general_purpose::STANDARD
        .decode(message_b64.trim())
        .map_err(|e| format!("invalid mls message base64: {e}"))?;
    let msg_in = MlsMessageIn::tls_deserialize_exact(&raw)
        .map_err(|e| format!("invalid mls message TLS: {e:?}"))?;
    let proto_msg = msg_in
        .try_into_protocol_message()
        .map_err(|e| format!("not a protocol message: {e:?}"))?;

    let mut guard = engine().lock();
    let ctx = guard
        .identities
        .get_mut(&seed_hex.trim().to_lowercase())
        .ok_or_else(|| "mls identity not initialized".to_string())?;
    let group = ctx
        .groups
        .get_mut(group_id)
        .ok_or_else(|| "mls group not found".to_string())?;

    let processed = group
        .process_message(&ctx.provider, proto_msg)
        .map_err(|e| format!("mls process_message failed: {e:?}"))?;

    let sender_hex = match processed.sender() {
        Sender::Member(idx) => format!("leaf:{}", idx.u32()),
        other => format!("{other:?}"),
    };

    match processed.into_content() {
        ProcessedMessageContent::ApplicationMessage(app) => {
            let text = String::from_utf8(app.into_bytes())
                .map_err(|e| format!("invalid utf8 plaintext: {e}"))?;
            Ok(MlsProcessedMessage {
                kind: "application".to_string(),
                plaintext: text,
                sender_hex,
                epoch: group.epoch().as_u64(),
            })
        }
        ProcessedMessageContent::StagedCommitMessage(staged) => {
            group
                .merge_staged_commit(&ctx.provider, *staged)
                .map_err(|e| format!("mls merge_staged_commit failed: {e:?}"))?;
            Ok(MlsProcessedMessage {
                kind: "commit".to_string(),
                plaintext: String::new(),
                sender_hex,
                epoch: group.epoch().as_u64(),
            })
        }
        ProcessedMessageContent::ProposalMessage(prop) => {
            group
                .store_pending_proposal(ctx.provider.storage(), *prop)
                .map_err(|e| format!("mls store proposal failed: {e:?}"))?;
            Ok(MlsProcessedMessage {
                kind: "proposal".to_string(),
                plaintext: String::new(),
                sender_hex,
                epoch: group.epoch().as_u64(),
            })
        }
        _ => Ok(MlsProcessedMessage {
            kind: "other".to_string(),
            plaintext: String::new(),
            sender_hex,
            epoch: group.epoch().as_u64(),
        }),
    }
}

/// Exports a signed `GroupInfo` (with embedded ratchet tree) as base64 so new
/// members can join offline via RFC 9420 external commit with zero prior
/// `KeyPackage` exchange.
pub fn mls_export_group_info(seed_hex: &str, group_id: &str) -> Result<String, String> {
    let guard = engine().lock();
    let ctx = guard
        .identities
        .get(&seed_hex.trim().to_lowercase())
        .ok_or_else(|| "mls identity not initialized".to_string())?;
    let group = ctx
        .groups
        .get(group_id)
        .ok_or_else(|| "mls group not found".to_string())?;
    let msg_out = group
        .export_group_info(ctx.provider.crypto(), &ctx.signer, true)
        .map_err(|e| format!("mls export_group_info failed: {e:?}"))?;
    let bytes = msg_out
        .to_bytes()
        .map_err(|e| format!("mls group_info encode failed: {e:?}"))?;
    Ok(base64::engine::general_purpose::STANDARD.encode(bytes))
}

/// Joins an existing MLS group in one step via an RFC 9420 external commit
/// using a base64-encoded `GroupInfo` (no prior `KeyPackage` exchange needed).
pub fn mls_join_external(
    seed_hex: &str,
    display_name: &str,
    group_id: &str,
    group_info_b64: &str,
) -> Result<MlsCommitResult, String> {
    let raw = base64::engine::general_purpose::STANDARD
        .decode(group_info_b64.trim())
        .map_err(|e| format!("invalid group_info base64: {e}"))?;
    let msg_in = MlsMessageIn::tls_deserialize_exact(&raw)
        .map_err(|e| format!("invalid group_info TLS: {e:?}"))?;
    let vgi = match msg_in.extract() {
        MlsMessageBodyIn::GroupInfo(gi) => gi,
        _ => return Err("message is not an MLS GroupInfo".to_string()),
    };

    let mut guard = engine().lock();
    let ctx = guard.ensure_identity(seed_hex, display_name)?;
    let join_cfg = MlsGroupJoinConfig::builder()
        .use_ratchet_tree_extension(true)
        .build();
    #[allow(deprecated)]
    let (group, commit_out, _new_gi) = MlsGroup::join_by_external_commit(
        &ctx.provider,
        &ctx.signer,
        None,
        vgi,
        &join_cfg,
        None,
        None,
        b"",
        ctx.credential_with_key.clone(),
    )
    .map_err(|e| format!("mls external join failed: {e:?}"))?;
    let epoch = group.epoch().as_u64();
    let commit_bytes = commit_out
        .to_bytes()
        .map_err(|e| format!("mls external commit encode failed: {e:?}"))?;
    ctx.groups.insert(group_id.to_string(), group);
    Ok(MlsCommitResult {
        commit_b64: base64::engine::general_purpose::STANDARD.encode(commit_bytes),
        epoch,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn openmls_group_add_chat_remove_and_tiebreak() {
        let alice = "a1".repeat(32);
        let bob = "b2".repeat(32);
        let carol = "c3".repeat(32);
        let gid = "mls-unit-test-room";

        let bob_kp = mls_generate_key_package(&bob, "Bob").unwrap();
        let carol_kp = mls_generate_key_package(&carol, "Carol").unwrap();
        assert_eq!(mls_create_group(&alice, "Alice", gid).unwrap(), 0);

        let add_bob = mls_add_member(&alice, gid, &bob_kp).unwrap();
        assert_eq!(mls_join_from_welcome(&bob, gid, &add_bob.welcome_b64).unwrap(), add_bob.epoch);

        let add_carol = mls_add_member(&alice, gid, &carol_kp).unwrap();
        // Bob merges commit adding Carol; Carol joins from Welcome.
        let bob_commit = mls_process_message(&bob, gid, &add_carol.commit_b64).unwrap();
        assert_eq!(bob_commit.kind, "commit");
        assert_eq!(mls_join_from_welcome(&carol, gid, &add_carol.welcome_b64).unwrap(), add_carol.epoch);

        // All 3 exchange encrypted MLS ApplicationMessage before removal.
        let msg1 = mls_encrypt_application(&alice, gid, "welcome team").unwrap();
        assert_eq!(mls_process_message(&bob, gid, &msg1).unwrap().plaintext, "welcome team");
        assert_eq!(mls_process_message(&carol, gid, &msg1).unwrap().plaintext, "welcome team");

        // Remove Carol -> epoch advances and Carol can no longer decrypt post-removal traffic.
        let rm = mls_remove_member(&alice, gid, add_carol.member_leaf_index).unwrap();
        let bob_rm = mls_process_message(&bob, gid, &rm.commit_b64).unwrap();
        assert_eq!(bob_rm.epoch, rm.epoch);

        let msg2 = mls_encrypt_application(&alice, gid, "after carol left").unwrap();
        assert_eq!(mls_process_message(&bob, gid, &msg2).unwrap().plaintext, "after carol left");
        assert!(mls_process_message(&carol, gid, &msg2).is_err());

        // Serverless commit tie-breaker is symmetric and deterministic.
        let c1 = b"commit-alpha";
        let c2 = b"commit-beta";
        assert_ne!(
            select_winning_commit(rm.epoch, c1, c2),
            select_winning_commit(rm.epoch, c2, c1)
        );

        // External commit join: Dave joins with zero prior KeyPackage exchange.
        let dave = "d4".repeat(32);
        let gi = mls_export_group_info(&alice, gid).unwrap();
        let dave_join = mls_join_external(&dave, "Dave", gid, &gi).unwrap();
        let alice_merged = mls_process_message(&alice, gid, &dave_join.commit_b64).unwrap();
        assert_eq!(alice_merged.kind, "commit");
        let msg3 = mls_encrypt_application(&dave, gid, "joined externally").unwrap();
        assert_eq!(mls_process_message(&alice, gid, &msg3).unwrap().plaintext, "joined externally");
    }
}
