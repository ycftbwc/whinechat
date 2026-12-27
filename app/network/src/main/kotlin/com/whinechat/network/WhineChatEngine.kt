package com.whinechat.network

import com.whinechat.model.ChatMessage
import com.whinechat.model.DeliveryState
import com.whinechat.model.ForcedTransportMode
import com.whinechat.model.IdentityProfile
import com.whinechat.model.InstanceEntry
import com.whinechat.model.MeshMode
import com.whinechat.model.NetworkSnapshot
import com.whinechat.model.NodeTier
import com.whinechat.model.PeerSummary
import com.whinechat.model.ReachabilityClass
import com.whinechat.model.TransportStatusItem
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID

data class IncomingEngineMessage(
    val threadId: String,
    val threadTitle: String,
    val isGroup: Boolean,
    val groupKeyHex: String?,
    val messageId: String,
    val senderKeyHex: String,
    val senderName: String,
    val body: String,
    val sequenceNumber: Long,
    val transportLabel: String,
    val createdAtEpochSec: Long,
)

data class DeliveryUpdate(
    val messageId: String,
    val state: DeliveryState,
    val mailboxCopies: Int,
    val transportLabel: String,
)

/**
 * Single seam between the Android UI/platform layer and the live P2P transports
 * + shared Rust core (`libwhinechat_ffi.so` via UniFFI).
 */
interface WhineChatEngine {
    val networkSnapshot: StateFlow<NetworkSnapshot>
    val discoveredPeers: StateFlow<List<PeerSummary>>
    val incomingMessages: SharedFlow<IncomingEngineMessage>
    val deliveryUpdates: SharedFlow<DeliveryUpdate>

    suspend fun start()
    suspend fun configureIdentity(seedHex: String, profile: IdentityProfile, publicTags: List<String>)
    suspend fun setRestrictedTags(friendsOnlyTags: List<String>) = Unit
    suspend fun subscribeGroupTopic(groupId: String, groupKeyHex: String)
    suspend fun createMlsGroup(groupId: String, memberPubKeys: List<String>): Boolean = false
    suspend fun removeMlsMemberAndRotate(groupId: String, leafIndex: Int): Boolean = false
    suspend fun startWebRtcSession(peerKeyHex: String): Boolean = false
    suspend fun registerPeerContact(
        peerKeyHex: String,
        x25519PubHex: String,
        displayName: String,
        lanHost: String? = null,
        lanPort: Int? = null,
    )
    suspend fun setMeshMode(mode: MeshMode)
    suspend fun requestFullNodeUpgrade(): Boolean
    suspend fun downgradeToHelper()
    suspend fun refreshReachability()
    suspend fun refreshPermissionsAndTransports()
    suspend fun enqueueMessage(
        threadId: String,
        senderKeyHex: String,
        senderName: String,
        body: String,
        sequenceNumber: Long,
    ): ChatMessage
    suspend fun sendEncryptedMessage(
        threadId: String,
        targetKeyOrGroupId: String,
        isGroup: Boolean,
        groupKeyHex: String?,
        senderKeyHex: String,
        senderName: String,
        body: String,
        sequenceNumber: Long,
        messageIdOverride: String? = null,
    ): ChatMessage
    suspend fun setMaxCensorshipResistance(enabled: Boolean)
    suspend fun setDailyDataCapMb(megabytes: Int)
    suspend fun setGhostMode(enabled: Boolean, passiveForward: Boolean)
    suspend fun setBlockedPeerKeys(keys: Set<String>) = Unit
    suspend fun setForcedTransport(mode: ForcedTransportMode) = Unit
    suspend fun triggerImmediateOutboxRetry(): Int = 0
    suspend fun syncNodeMailboxes(): Int = 0
    suspend fun importOfflineBundle(bundleText: String): Int = 0
    suspend fun broadcastRevocation(revokedPubKeyHex: String, reason: String): Boolean = false
    suspend fun playAcousticCard(): Boolean = false
    suspend fun listenAcousticCard(): String? = null
    suspend fun publishDeviceSync(syncJson: String): Boolean = false
    suspend fun pollPairedNodeHealth(): Map<String, Pair<Boolean, Int>> = emptyMap()
    suspend fun sendGroupRekey(groupId: String, newGroupKeyHex: String, memberPubKeys: List<String>): Boolean = false
    suspend fun pairNodeByCode(pairingCode: String): Result<String>
    suspend fun syncInstances(entries: List<InstanceEntry>)
    suspend fun exportSignedPeerBundle(): String
    fun startLocalApkServer(): String?
    fun stopLocalApkServer()
}

/**
 * Local-only offline implementation used in JVM unit/screenshot tests and as a
 * clean fallback when Android runtime services are absent.
 */
class LocalOfflineEngine : WhineChatEngine {
    private val _snapshot = MutableStateFlow(
        NetworkSnapshot(
            plainStatusSentence = "Working offline on your device. Ready for nearby peers or internet.",
            isOnline = false,
            meshMode = MeshMode.MESH_PLUS,
            nodeTier = NodeTier.HELPER,
            reachability = ReachabilityClass.UNKNOWN,
            transports = listOf(
                TransportStatusItem("direct_ip", "Direct TCP / LAN", 1, false, statusNote = "Idle"),
                TransportStatusItem("ble_mesh", "Bluetooth mesh", 1, false, statusNote = "Waiting for permission"),
                TransportStatusItem("mdns", "Local Wi-Fi (mDNS)", 1, false, statusNote = "Idle"),
                TransportStatusItem("nostr", "Public relays (Nostr)", 2, false, statusNote = "Offline"),
                TransportStatusItem("dht", "Internet overlay (DHT)", 2, false, statusNote = "Offline"),
                TransportStatusItem("stun", "STUN reachability", 1, false, statusNote = "Offline"),
            ),
        ),
    )
    override val networkSnapshot: StateFlow<NetworkSnapshot> = _snapshot.asStateFlow()

    private val _peers = MutableStateFlow<List<PeerSummary>>(emptyList())
    override val discoveredPeers: StateFlow<List<PeerSummary>> = _peers.asStateFlow()

    private val _incoming = MutableSharedFlow<IncomingEngineMessage>(extraBufferCapacity = 32)
    override val incomingMessages: SharedFlow<IncomingEngineMessage> = _incoming.asSharedFlow()

    private val _delivery = MutableSharedFlow<DeliveryUpdate>(extraBufferCapacity = 32)
    override val deliveryUpdates: SharedFlow<DeliveryUpdate> = _delivery.asSharedFlow()

    override suspend fun start() = Unit
    override suspend fun configureIdentity(seedHex: String, profile: IdentityProfile, publicTags: List<String>) = Unit
    override suspend fun subscribeGroupTopic(groupId: String, groupKeyHex: String) = Unit
    override suspend fun registerPeerContact(
        peerKeyHex: String,
        x25519PubHex: String,
        displayName: String,
        lanHost: String?,
        lanPort: Int?,
    ) = Unit

    override suspend fun setMeshMode(mode: MeshMode) {
        _snapshot.update { current ->
            val sentence = when (mode) {
                MeshMode.OFF -> "Mesh sharing is turned off. Your phone stays quiet nearby."
                MeshMode.MINIMAL -> "Light nearby presence is on to save battery."
                MeshMode.DEFAULT -> "Helping nearby phones connect quietly in the background."
                MeshMode.MESH_PLUS -> "Mesh Plus is active for faster nearby discovery."
            }
            current.copy(meshMode = mode, plainStatusSentence = sentence)
        }
    }

    override suspend fun requestFullNodeUpgrade(): Boolean {
        val eligible = _snapshot.value.reachability.canBeFullNode
        if (eligible) {
            _snapshot.update {
                it.copy(
                    nodeTier = NodeTier.FULL_NODE,
                    plainStatusSentence = "Running as a full node on Wi-Fi.",
                )
            }
        }
        return eligible
    }

    override suspend fun downgradeToHelper() {
        _snapshot.update {
            it.copy(
                nodeTier = NodeTier.HELPER,
                plainStatusSentence = "Switched back to low-power Helper mode.",
            )
        }
    }

    override suspend fun refreshReachability() {
        _snapshot.update {
            it.copy(
                reachability = ReachabilityClass.UNKNOWN,
                plainStatusSentence = "No internet right now — Bluetooth & local Wi-Fi mesh stay ready.",
            )
        }
    }

    override suspend fun refreshPermissionsAndTransports() = Unit

    override suspend fun enqueueMessage(
        threadId: String,
        senderKeyHex: String,
        senderName: String,
        body: String,
        sequenceNumber: Long,
    ): ChatMessage = ChatMessage(
        id = UUID.randomUUID().toString(),
        threadId = threadId,
        senderKeyHex = senderKeyHex,
        senderName = senderName,
        body = body,
        sequenceNumber = sequenceNumber,
        isOutgoing = true,
        deliveryState = DeliveryState.QUEUED,
        transportLabel = "Outbox",
        mailboxCopies = 0,
        createdAtEpochSec = System.currentTimeMillis() / 1000L,
    )

    override suspend fun sendEncryptedMessage(
        threadId: String,
        targetKeyOrGroupId: String,
        isGroup: Boolean,
        groupKeyHex: String?,
        senderKeyHex: String,
        senderName: String,
        body: String,
        sequenceNumber: Long,
        messageIdOverride: String?,
    ): ChatMessage = enqueueMessage(threadId, senderKeyHex, senderName, body, sequenceNumber).let { msg ->
        val cleanOverride = messageIdOverride?.takeIf { it.isNotBlank() }
        if (cleanOverride != null) msg.copy(id = cleanOverride) else msg
    }

    override suspend fun setMaxCensorshipResistance(enabled: Boolean) {
        _snapshot.update {
            it.copy(
                escalationStage = if (enabled) 4 else 1,
                plainStatusSentence = if (enabled) {
                    "Maximum protection is on. Using safer paths whenever available."
                } else {
                    "Picking the fastest low-power paths first."
                },
            )
        }
    }

    override suspend fun setDailyDataCapMb(megabytes: Int) {
        val clean = megabytes.coerceAtLeast(0)
        _snapshot.update { it.copy(dailyDataCapBytes = clean.toLong() * 1024L * 1024L) }
    }

    override suspend fun setGhostMode(enabled: Boolean, passiveForward: Boolean) {
        _snapshot.update {
            it.copy(
                meshMode = if (enabled && !passiveForward) MeshMode.OFF else it.meshMode,
                plainStatusSentence = if (enabled) {
                    "Ghost mode is on. Your phone is hidden from nearby discovery."
                } else {
                    "Helping nearby phones connect quietly in the background."
                },
            )
        }
    }

    override suspend fun pairNodeByCode(pairingCode: String): Result<String> {
        val clean = pairingCode.trim()
        return if (clean.length >= 6) {
            Result.success("Paired locally (pending connection verification)")
        } else {
            Result.failure(IllegalArgumentException("Enter the full pairing code shown by your node."))
        }
    }

    override suspend fun syncInstances(entries: List<InstanceEntry>) = Unit

    override suspend fun exportSignedPeerBundle(): String = "whinechat-peer-bundle-v1:offline"

    override fun startLocalApkServer(): String? = null
    override fun stopLocalApkServer() = Unit
}
