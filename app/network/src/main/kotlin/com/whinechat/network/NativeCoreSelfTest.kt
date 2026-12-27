package com.whinechat.network

import android.content.Context
import android.util.Log
import com.whinechat.model.DeliveryState
import com.whinechat.model.ForcedTransportMode
import com.whinechat.model.IdentityProfile
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-device self-test invoked via `--ez run_self_test true` in emulator CI
 * and physical device verification. Executes 16 real end-to-end checks
 * against `libwhinechat_ffi.so` and [RustBackedEngine].
 */
object NativeCoreSelfTest {
    private const val TAG = "WhineChatSelfTest"
    private val json = Json { ignoreUnknownKeys = true }
    private val startedOnce = AtomicBoolean(false)

    @Suppress("TooGenericExceptionCaught")
    suspend fun runAll(context: Context): Boolean {
        if (!startedOnce.compareAndSet(false, true)) {
            Log.i(TAG, "Skipping duplicate NativeCoreSelfTest invocation")
            return true
        }
        val checks = cryptoChecks() + transportAndEngineChecks(context) + twoEngineMessagingChecks(context)
        var passed = 0
        for ((name, block) in checks) {
            try {
                Log.i(TAG, "START $name")
                block()
                passed += 1
                Log.i(TAG, "PASS $name")
            } catch (t: Throwable) {
                Log.e(TAG, "WHINECHAT_SELFTEST_FAIL: $name -> ${t.message}", t)
                return false
            }
        }
        Log.i(TAG, "WHINECHAT_SELFTEST_PASS ($passed/${checks.size} checks)")
        return true
    }

    private fun cryptoChecks(): List<Pair<String, suspend () -> Unit>> = listOf(
            "01_native_active_version" to {
                check(NativeCryptoBridge.isNativeActive) { "NativeCryptoBridge.isNativeActive == false" }
                val ver = NativeCryptoBridge.coreVersion()
                check(ver == "0.8.0") { "Expected coreVersion 0.8.0, got $ver" }
            },
            "02_identity_dh_aead" to {
                val aliceSeed = "11".repeat(32)
                val bobSeed = "22".repeat(32)
                val alice = checkNotNull(NativeCryptoBridge.deriveIdentityFromSeed(aliceSeed)) { "deriveIdentity alice null" }
                val bob = checkNotNull(NativeCryptoBridge.deriveIdentityFromSeed(bobSeed)) { "deriveIdentity bob null" }
                val kAb = NativeCryptoBridge.deriveSharedSecretHex(alice.seedHex, bob.x25519PubHex)
                val kBa = NativeCryptoBridge.deriveSharedSecretHex(bob.seedHex, alice.x25519PubHex)
                check(kAb.length == 64 && kAb == kBa) { "DH shared secret mismatch" }
                val ct = NativeCryptoBridge.encryptBoxBase64(kAb, "whinechat-selftest", "aad-1")
                val pt = NativeCryptoBridge.decryptBoxBase64(kBa, ct, "aad-1")
                check(pt == "whinechat-selftest") { "AEAD roundtrip failed: $pt" }
            },
            "03_ratchet_and_sealed_sender" to {
                val bobSeed = "33".repeat(32)
                val bob = checkNotNull(NativeCryptoBridge.deriveIdentityFromSeed(bobSeed)) { "deriveIdentity bob null" }
                val shared = NativeCryptoBridge.deriveSharedSecretHex("44".repeat(32), bob.x25519PubHex)
                val aliceSess = NativeCryptoBridge.ratchetInitAliceJson(shared, bob.x25519PubHex)
                val bobSess = NativeCryptoBridge.ratchetInitBobFromSeedJson(bobSeed, shared)
                check(aliceSess.isNotBlank() && bobSess.isNotBlank()) { "Ratchet init blank" }
                val enc = checkNotNull(NativeCryptoBridge.ratchetEncryptJson(aliceSess, "hello-ratchet", "m1")) { "Ratchet encrypt null" }
                val sealed = NativeCryptoBridge.sealSenderEnvelopeBase64(shared, "aa".repeat(32), enc.payloadJson)
                check(sealed.isNotBlank()) { "Sealed sender blank" }
                val opened = checkNotNull(NativeCryptoBridge.openSenderEnvelopeBase64(shared, sealed)) { "Open sealed sender null" }
                val dec = checkNotNull(NativeCryptoBridge.ratchetDecryptJson(bobSess, opened.ratchetMsgJson, "m1")) { "Ratchet decrypt null" }
                check(dec.plaintext == "hello-ratchet") { "Ratchet plaintext mismatch: ${dec.plaintext}" }
            },
            "04_reed_solomon_3_2_drop2" to {
                val orig = "Reed-Solomon erasure coding selftest payload!".repeat(8).toByteArray(Charsets.UTF_8)
                val origB64 = Base64.getEncoder().encodeToString(orig)
                val enc = checkNotNull(NativeCryptoBridge.erasureEncodeBase64(origB64, 3, 2)) { "RS encode null" }
                val shards = json.parseToJsonElement(enc.shardsJson).jsonArray
                check(shards.size == 5) { "Expected 5 RS shards, got ${shards.size}" }
                val survived = "[${shards[0]},${shards[2]},${shards[4]}]"
                val recB64 = NativeCryptoBridge.erasureDecodeBase64(3, 2, enc.shardLen, enc.originalLen, survived)
                check(recB64 == origB64) { "RS decode mismatch" }
            },
            "05_openmls_full_lifecycle_and_external_join" to {
                val gid = "selftest-mls-${System.currentTimeMillis()}"
                val aSeed = "51".repeat(32)
                val bSeed = "52".repeat(32)
                val cSeed = "53".repeat(32)
                val dSeed = "54".repeat(32)
                val bKp = NativeCryptoBridge.mlsGenerateKeyPackage(bSeed, "Bob")
                val cKp = NativeCryptoBridge.mlsGenerateKeyPackage(cSeed, "Carol")
                check(bKp.isNotBlank() && cKp.isNotBlank()) { "MLS key packages blank" }
                check(NativeCryptoBridge.mlsCreateGroup(aSeed, "Alice", gid) >= 0L) { "MLS create failed" }
                val addB = json.parseToJsonElement(NativeCryptoBridge.mlsAddMember(aSeed, gid, bKp)).jsonObject
                check(addB["ok"]?.jsonPrimitive?.content == "true") { "MLS add Bob failed" }
                check(NativeCryptoBridge.mlsJoinWelcome(bSeed, gid, addB["welcome_b64"]!!.jsonPrimitive.content) >= 0L) { "Bob join failed" }
                val addC = json.parseToJsonElement(NativeCryptoBridge.mlsAddMember(aSeed, gid, cKp)).jsonObject
                check(addC["ok"]?.jsonPrimitive?.content == "true") { "MLS add Carol failed" }
                NativeCryptoBridge.mlsProcessMessage(bSeed, gid, addC["commit_b64"]!!.jsonPrimitive.content)
                check(NativeCryptoBridge.mlsJoinWelcome(cSeed, gid, addC["welcome_b64"]!!.jsonPrimitive.content) >= 0L) { "Carol join failed" }
                val ct = NativeCryptoBridge.mlsEncryptMessage(aSeed, gid, "hi-mls")
                val ptB = json.parseToJsonElement(NativeCryptoBridge.mlsProcessMessage(bSeed, gid, ct)).jsonObject["plaintext"]?.jsonPrimitive?.content
                check(ptB == "hi-mls") { "MLS decrypt Bob mismatch: $ptB" }
                val rmC = json.parseToJsonElement(NativeCryptoBridge.mlsRemoveMember(aSeed, gid, 2)).jsonObject
                check(rmC["ok"]?.jsonPrimitive?.content == "true") { "MLS remove Carol failed" }
                NativeCryptoBridge.mlsProcessMessage(bSeed, gid, rmC["commit_b64"]!!.jsonPrimitive.content)
                val gi = NativeCryptoBridge.mlsExportGroupInfo(aSeed, gid)
                check(gi.isNotBlank()) { "MLS exportGroupInfo blank" }
                val extJoin = json.parseToJsonElement(NativeCryptoBridge.mlsJoinExternal(dSeed, "Dave", gid, gi)).jsonObject
                check(extJoin["ok"]?.jsonPrimitive?.content == "true") { "MLS external join Dave failed: $extJoin" }
            },
            "06_negentropy_exact_delta" to {
                val aItems = """[{"ts":10,"id":"${"aa".repeat(32)}"},{"ts":20,"id":"${"bb".repeat(32)}"}]"""
                val bItems = """[{"ts":20,"id":"${"bb".repeat(32)}"},{"ts":30,"id":"${"cc".repeat(32)}"}]"""
                val init = NativeCryptoBridge.negentropyInitiateHex(aItems)
                val reply = NativeCryptoBridge.negentropyRespondHex(bItems, init)
                val delta = json.parseToJsonElement(NativeCryptoBridge.negentropyReconcileIdsJson(aItems, reply)).jsonObject
                val have = delta["have"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
                val need = delta["need"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
                check(have == listOf("aa".repeat(32)) && need == listOf("cc".repeat(32))) { "Negentropy delta mismatch: $delta" }
            },
        )

    private fun transportAndEngineChecks(context: Context): List<Pair<String, suspend () -> Unit>> = listOf(
            "07_cbor_sign_verify" to {
                val seed = "61".repeat(32)
                val now = System.currentTimeMillis() / 1000L
                val encoded = NativeCryptoBridge.encodeSignedCborRecordBase64(seed, 0, now, now, 3600L, "cbor-ok", 4, true)
                check(encoded.isNotBlank()) { "CBOR encode blank" }
                val verified = NativeCryptoBridge.verifySignedCborRecordBase64(encoded, 4, now, true)
                check(verified == "cbor-ok") { "CBOR verify mismatch: $verified" }
            },
            "08_libp2p_lifecycle" to {
                val pid = NativeCryptoBridge.libp2pStart(0, false, "[]")
                check(pid.isNotBlank()) { "libp2pStart returned blank peerId" }
                val status = NativeCryptoBridge.libp2pStatusJson()
                check(status.contains("\"running\":true")) { "libp2p not running: $status" }
                check(NativeCryptoBridge.libp2pKadProvide("wc/tag/selftest")) { "libp2pKadProvide failed" }
                check(NativeCryptoBridge.libp2pKadFindProviders("wc/tag/selftest")) { "libp2pKadFindProviders failed" }
                check(NativeCryptoBridge.libp2pRendezvousDiscover("whinechat")) { "libp2pRendezvousDiscover failed" }
                NativeCryptoBridge.libp2pStop()
            },
            "09_reticulum_lifecycle" to {
                val addr = NativeCryptoBridge.reticulumStart(0, "[]")
                check(addr.isNotBlank()) { "reticulumStart blank" }
                val status = NativeCryptoBridge.reticulumStatusJson()
                check(status.contains("\"running\":true")) { "reticulum not running: $status" }
                check(NativeCryptoBridge.reticulumAnnounce("aa".repeat(16), "4001:SelfTest")) { "reticulumAnnounce failed" }
                NativeCryptoBridge.reticulumStop()
            },
            "10_webrtc_offer_answer" to {
                val offer = NativeCryptoBridge.webrtcCreateOffer("selftest-peer", "127.0.0.1")
                val answer = NativeCryptoBridge.webrtcAcceptOffer("selftest-peer-b", offer, "127.0.0.1")
                check(offer.isNotBlank() && answer.isNotBlank()) { "WebRTC SDP blank" }
                val candOk = NativeCryptoBridge.webrtcAddRemoteCandidate("selftest-peer-b", "candidate:1 1 udp 1686052607 127.0.0.1 40000 typ host")
                check(candOk) { "WebRTC addRemoteCandidate failed" }
                NativeCryptoBridge.webrtcClose("selftest-peer")
                NativeCryptoBridge.webrtcClose("selftest-peer-b")
            },
            "11_lsd_pex_and_pool_gossip" to {
                val lsdPort = NativeCryptoBridge.lsdStart(4001, "selftest")
                check(lsdPort > 0) { "lsdStart failed: $lsdPort" }
                NativeCryptoBridge.lsdStop()
                val added = """[{"host":"192.168.1.42","port":4001}]"""
                val pexHex = NativeCryptoBridge.pexEncodeCompactHex(added, "[]")
                val dec = NativeCryptoBridge.pexDecodeCompactJson(pexHex)
                check(dec.contains("192.168.1.42") && dec.contains("4001")) { "PEX roundtrip failed: $dec" }
                val gossip = """[{"id":"st-n1","kind":"nostr","address":"wss://relay.selftest.invalid","operator":"st","enabled":true,"userAdded":false}]"""
                NativeCryptoBridge.poolIngestGossipJson(gossip, 400)
                val exported = NativeCryptoBridge.poolExportGossipJson(5)
                check(exported.isNotBlank() && exported.startsWith("[")) { "poolExportGossipJson failed: $exported" }
            },
            "12_engine_send_non_blank_envelope" to {
                val aliceSeed = "71".repeat(32)
                val bobSeed = "72".repeat(32)
                val aliceId = checkNotNull(NativeCryptoBridge.deriveIdentityFromSeed(aliceSeed))
                val bobId = checkNotNull(NativeCryptoBridge.deriveIdentityFromSeed(bobSeed))
                val engine = RustBackedEngine(context)
                val profile = IdentityProfile(
                    displayName = "SelfTest",
                    publicKeyHex = aliceId.ed25519PubHex,
                    x25519PublicKeyHex = aliceId.x25519PubHex,
                    shortFingerprint = aliceId.shortFingerprint,
                )
                engine.configureIdentity(aliceSeed, profile, listOf("selftest"))
                engine.registerPeerContact(bobId.ed25519PubHex, bobId.x25519PubHex, "Bob", null, null)
                val msg = engine.sendEncryptedMessage(
                    threadId = "dm-selftest",
                    targetKeyOrGroupId = bobId.ed25519PubHex,
                    isGroup = false,
                    groupKeyHex = null,
                    senderKeyHex = aliceId.ed25519PubHex,
                    senderName = "SelfTest",
                    body = "selftest message",
                    sequenceNumber = 1L,
                )
                check(msg.deliveryState != DeliveryState.FAILED) { "Engine returned FAILED: ${msg.transportLabel}" }
            },
        )

    private fun twoEngineMessagingChecks(context: Context): List<Pair<String, suspend () -> Unit>> = listOf(
        "13_two_engine_one_way_invite_and_reply" to {
            verifyOneWayInviteAndReply(context)
        },
        "14_simultaneous_glare_and_qr_group" to {
            verifyGlareAndQrGroup(context)
        },
        "15_reed_solomon_2_dropped_1_duplicate_recovery" to {
            verifyReedSolomonDelivery(context)
        },
        "16_chunked_lora_protobuf_to_bob" to {
            verifyChunkedLoraDelivery(context)
        },
    )

    private suspend fun buildEngineWithIdentity(context: Context, seedHex: String, name: String): Triple<RustBackedEngine, IdentityProfile, String> {
        val id = checkNotNull(NativeCryptoBridge.deriveIdentityFromSeed(seedHex))
        val eng = RustBackedEngine(context)
        val prof = IdentityProfile(
            displayName = name,
            publicKeyHex = id.ed25519PubHex,
            x25519PublicKeyHex = id.x25519PubHex,
            shortFingerprint = id.shortFingerprint,
        )
        eng.setForcedTransport(ForcedTransportMode.LOCAL_ONLY)
        eng.configureIdentity(id.seedHex, prof, listOf("selftest"))
        return Triple(eng, prof, id.seedHex)
    }

    private suspend fun verifyOneWayInviteAndReply(context: Context) = coroutineScope {
        val (alice, aProf, _) = buildEngineWithIdentity(context, "81".repeat(32), "Alice")
        val (bob, bProf, _) = buildEngineWithIdentity(context, "82".repeat(32), "Bob")
        // Only Alice adds Bob — Bob has zero prior knowledge of Alice.
        alice.registerPeerContact(bProf.publicKeyHex, bProf.x25519PublicKeyHex, "Bob", null, null)

        val bobGot = async { withTimeoutOrNull(3_000L) { bob.incomingMessages.first() } }
        val m1 = alice.sendEncryptedMessage("dm-b", bProf.publicKeyHex, false, null, aProf.publicKeyHex, "Alice", "hello bob one-way", 1L)
        val env1 = checkNotNull(alice.getOutboxEnvelopeForTest(m1.id)) { "env1 missing" }
        bob.handleIncomingEnvelope(env1, "Direct local")
        val inc1 = checkNotNull(bobGot.await()) { "Bob did not receive one-way sealed_v2" }
        check(inc1.body == "hello bob one-way") { "Expected 'hello bob one-way', got '${inc1.body}'" }

        val aliceGot = async { withTimeoutOrNull(3_000L) { alice.incomingMessages.first() } }
        val m2 = bob.sendEncryptedMessage("dm-a", aProf.publicKeyHex, false, null, bProf.publicKeyHex, "Bob", "hi back alice", 2L)
        val env2 = checkNotNull(bob.getOutboxEnvelopeForTest(m2.id)) { "env2 missing" }
        alice.handleIncomingEnvelope(env2, "Direct local")
        val inc2 = checkNotNull(aliceGot.await()) { "Alice did not receive Bob reply" }
        check(inc2.body == "hi back alice") { "Expected 'hi back alice', got '${inc2.body}'" }
    }

    private suspend fun verifyGlareAndQrGroup(context: Context) = coroutineScope {
        val (alice, aProf, _) = buildEngineWithIdentity(context, "91".repeat(32), "Alice")
        val (bob, bProf, _) = buildEngineWithIdentity(context, "92".repeat(32), "Bob")
        alice.registerPeerContact(bProf.publicKeyHex, bProf.x25519PublicKeyHex, "Bob", null, null)
        bob.registerPeerContact(aProf.publicKeyHex, aProf.x25519PublicKeyHex, "Alice", null, null)

        // Simultaneous first messages (ratchet glare).
        val aM1 = alice.sendEncryptedMessage("dm-b", bProf.publicKeyHex, false, null, aProf.publicKeyHex, "Alice", "glare-a1", 1L)
        val bM1 = bob.sendEncryptedMessage("dm-a", aProf.publicKeyHex, false, null, bProf.publicKeyHex, "Bob", "glare-b1", 1L)
        val bGot1 = async { withTimeoutOrNull(3_000L) { bob.incomingMessages.first() } }
        val aGot1 = async { withTimeoutOrNull(3_000L) { alice.incomingMessages.first() } }
        bob.handleIncomingEnvelope(checkNotNull(alice.getOutboxEnvelopeForTest(aM1.id)), "Direct local")
        alice.handleIncomingEnvelope(checkNotNull(bob.getOutboxEnvelopeForTest(bM1.id)), "Direct local")
        check(bGot1.await()?.body == "glare-a1") { "Bob failed glare-a1" }
        check(aGot1.await()?.body == "glare-b1") { "Alice failed glare-b1" }

        // Follow-up messages after glare resolution.
        val aM2 = alice.sendEncryptedMessage("dm-b", bProf.publicKeyHex, false, null, aProf.publicKeyHex, "Alice", "glare-a2", 2L)
        val bM2 = bob.sendEncryptedMessage("dm-a", aProf.publicKeyHex, false, null, bProf.publicKeyHex, "Bob", "glare-b2", 2L)
        val bGot2 = async { withTimeoutOrNull(3_000L) { bob.incomingMessages.first() } }
        val aGot2 = async { withTimeoutOrNull(3_000L) { alice.incomingMessages.first() } }
        bob.handleIncomingEnvelope(checkNotNull(alice.getOutboxEnvelopeForTest(aM2.id)), "Direct local")
        alice.handleIncomingEnvelope(checkNotNull(bob.getOutboxEnvelopeForTest(bM2.id)), "Direct local")
        check(bGot2.await()?.body == "glare-a2") { "Bob failed glare-a2" }
        check(aGot2.await()?.body == "glare-b2") { "Alice failed glare-b2" }

        // QR-invited group where creator has 0 MLS-added members falls back to groupKeyHex box.
        val gid = "qrgrp-${System.currentTimeMillis()}"
        val gKey = "ab".repeat(32)
        alice.createMlsGroup(gid, emptyList())
        alice.subscribeGroupTopic(gid, gKey)
        bob.subscribeGroupTopic(gid, gKey)
        val bGrp = async { withTimeoutOrNull(3_000L) { bob.incomingMessages.first() } }
        val gm = alice.sendEncryptedMessage("grp-$gid", gid, true, gKey, aProf.publicKeyHex, "Alice", "group hello", 3L)
        bob.handleIncomingEnvelope(checkNotNull(alice.getOutboxEnvelopeForTest(gm.id)), "Internet bridge")
        check(bGrp.await()?.body == "group hello") { "Bob failed to decrypt QR group message" }
    }

    private suspend fun verifyReedSolomonDelivery(context: Context) = coroutineScope {
        val (alice, aProf, _) = buildEngineWithIdentity(context, "a1".repeat(32), "Alice")
        val (bob, bProf, _) = buildEngineWithIdentity(context, "a2".repeat(32), "Bob")
        alice.registerPeerContact(bProf.publicKeyHex, bProf.x25519PublicKeyHex, "Bob", null, null)
        val m = alice.sendEncryptedMessage("dm-b", bProf.publicKeyHex, false, null, aProf.publicKeyHex, "Alice", "rs-recovery-ok", 1L)
        val env = checkNotNull(alice.getOutboxEnvelopeForTest(m.id))
        val rawB64 = Base64.getEncoder().encodeToString(env.toByteArray(Charsets.UTF_8))
        val rs = checkNotNull(NativeCryptoBridge.erasureEncodeBase64(rawB64, 3, 2))
        val shards = json.parseToJsonElement(rs.shardsJson).jsonArray
        check(shards.size == 5) { "Expected 5 RS shards" }
        val bobGot = async { withTimeoutOrNull(3_000L) { bob.incomingMessages.first() } }
        // Drop shards 1 and 3, duplicate shard 0.
        listOf(0, 0, 2, 4).forEachIndexed { sendIdx, shardIdx ->
            val shardVal = kotlinx.serialization.json.JsonPrimitive(shards[shardIdx].toString())
            val shardEnv = """{"type":"rs_shard","id":"rs-${m.id}-$sendIdx","msg_id":"${m.id}",""" +
                """"slen":${rs.shardLen},"olen":${rs.originalLen},"shard":$shardVal}"""
            bob.handleIncomingEnvelope(shardEnv, "Encrypted dropbox")
        }
        check(bobGot.await()?.body == "rs-recovery-ok") { "Bob failed RS(3,2) reconstruction with duplicate shard" }
    }

    private suspend fun verifyChunkedLoraDelivery(context: Context) = coroutineScope {
        val (alice, aProf, _) = buildEngineWithIdentity(context, "b1".repeat(32), "Alice")
        val (bob, bProf, _) = buildEngineWithIdentity(context, "b2".repeat(32), "Bob")
        alice.registerPeerContact(bProf.publicKeyHex, bProf.x25519PublicKeyHex, "Bob", null, null)
        val longBody = "lora-protobuf-chunked-" + "Z".repeat(260)
        val m = alice.sendEncryptedMessage("dm-b", bProf.publicKeyHex, false, null, aProf.publicKeyHex, "Alice", longBody, 1L)
        val env = checkNotNull(alice.getOutboxEnvelopeForTest(m.id))
        check(env.length <= 4096) { "sealed_v2 envelope (${env.length} B) exceeds 4096 B ntfy text limit" }
        val chunks = EnvelopeChunker.chunk(env, m.id, 210)
        check(chunks.size >= 3) { "Expected >= 3 LoRa chunks, got ${chunks.size} (envLen=${env.length})" }
        val bobGot = async { withTimeoutOrNull(3_000L) { bob.incomingMessages.first() } }
        chunks.reversed().forEach { raw ->
            val frame = LoraMeshtasticAdapter.encodeMeshtasticStreamFrame(LoraMeshtasticAdapter.buildToRadioProtobuf(raw, 0, 3))
            val proto = checkNotNull(LoraMeshtasticAdapter.decodeMeshtasticStreamFrame(frame))
            val inner = checkNotNull(LoraMeshtasticAdapter.parseFromRadioPayload(proto))
            bob.handleIncomingEnvelope(String(inner, Charsets.UTF_8), "LoRa radio")
        }
        check(bobGot.await()?.body == longBody) { "Bob failed chunked LoRa Protobuf reassembly" }
    }
}
