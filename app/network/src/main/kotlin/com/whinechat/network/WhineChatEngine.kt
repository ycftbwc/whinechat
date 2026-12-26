package com.whinechat.network

import com.whinechat.model.ChatMessage
import com.whinechat.model.DeliveryState
import com.whinechat.model.InstanceEntry
import com.whinechat.model.MeshMode
import com.whinechat.model.NetworkSnapshot
import com.whinechat.model.NodeTier
import com.whinechat.model.PeerSummary
import com.whinechat.model.ReachabilityClass
import com.whinechat.model.TransportStatusItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID

/**
 * Single seam between the Android UI/platform layer and the shared Rust P2P
 * core (backed by UniFFI in M3+). Runs cleanly offline before native init.
 */
interface WhineChatEngine {
    val networkSnapshot: StateFlow<NetworkSnapshot>
    val discoveredPeers: StateFlow<List<PeerSummary>>

    suspend fun start()
    suspend fun setMeshMode(mode: MeshMode)
    suspend fun requestFullNodeUpgrade(): Boolean
    suspend fun downgradeToHelper()
    suspend fun refreshReachability()
    suspend fun enqueueMessage(
        threadId: String,
        senderKeyHex: String,
        senderName: String,
        body: String,
        sequenceNumber: Long,
    ): ChatMessage
    suspend fun setMaxCensorshipResistance(enabled: Boolean)
    suspend fun setDailyDataCapMb(megabytes: Int)
    suspend fun setGhostMode(enabled: Boolean, passiveForward: Boolean)
    suspend fun pairNodeByCode(pairingCode: String): Result<String>
    suspend fun syncInstances(entries: List<InstanceEntry>)
    suspend fun exportSignedPeerBundle(): String
}

/**
 * Local-only offline implementation used during M1/M2 and as a graceful
 * fallback when the native core cannot load on an unsupported environment.
 */
class LocalOfflineEngine : WhineChatEngine {
    private val _snapshot = MutableStateFlow(
        NetworkSnapshot(
            plainStatusSentence = "Working offline on your device. Ready for nearby peers or internet.",
            isOnline = false,
            meshMode = MeshMode.DEFAULT,
            nodeTier = NodeTier.HELPER,
            reachability = ReachabilityClass.UNKNOWN,
            transports = listOf(
                TransportStatusItem("direct_ip", "Direct TCP / QUIC", 1, false, statusNote = "Idle"),
                TransportStatusItem("ble_mesh", "Bluetooth mesh", 1, false, statusNote = "Waiting for permission"),
                TransportStatusItem("mdns", "Local Wi-Fi (mDNS)", 1, false, statusNote = "No local peers"),
                TransportStatusItem("libp2p", "Internet overlay", 2, false, statusNote = "Offline"),
                TransportStatusItem("nostr", "Public relays", 2, false, statusNote = "Offline"),
            ),
        ),
    )
    override val networkSnapshot: StateFlow<NetworkSnapshot> = _snapshot.asStateFlow()

    private val _peers = MutableStateFlow<List<PeerSummary>>(emptyList())
    override val discoveredPeers: StateFlow<List<PeerSummary>> = _peers.asStateFlow()

    override suspend fun start() = Unit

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
                plainStatusSentence = "Reachability checks need an active internet connection.",
            )
        }
    }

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
        _snapshot.update { it.copy(dailyDataCapBytes = megabytes.coerceAtLeast(1) * 1024L * 1024L) }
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
}
