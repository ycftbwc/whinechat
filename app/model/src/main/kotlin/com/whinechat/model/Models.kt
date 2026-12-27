package com.whinechat.model

import kotlinx.serialization.Serializable

@Serializable
enum class VisibilityLevel(val label: String) {
    PUBLIC("Public"),
    NEARBY_ONLY("Nearby only"),
    FRIENDS_ONLY("Friends only"),
    PRIVATE("Private"),
}

@Serializable
enum class TagCategory(val label: String) {
    MUSIC("Music"),
    HOBBIES("Hobbies"),
    GAMES("Games"),
    BOOKS("Books"),
    SHOWS("Shows"),
    LANGUAGES("Languages"),
    SKILLS("Skills"),
    CAUSES("Causes"),
    COMMUNITIES("Communities"),
    GENERAL("General"),
}

@Serializable
data class TagItem(
    val id: String,
    val displayName: String,
    val canonicalKey: String,
    val category: TagCategory = TagCategory.GENERAL,
    val visibility: VisibilityLevel = VisibilityLevel.PUBLIC,
    val scriptHint: String = "Latin",
    val source: String = "manual",
)

@Serializable
data class TagSuggestion(
    val displayName: String,
    val canonicalKey: String,
    val category: TagCategory,
    val reason: String,
    val score: Float = 1.0f,
    val scriptHint: String = "Latin",
)

@Serializable
data class PassiveSignalItem(
    val key: String,
    val title: String,
    val detectedValue: String,
    val explanation: String,
    val enabled: Boolean = false,
    val suggestedTag: String? = null,
)

@Serializable
data class LiveStatus(
    val kind: String = "listening",
    val text: String = "",
    val visibility: VisibilityLevel = VisibilityLevel.FRIENDS_ONLY,
    val updatedAtEpochSec: Long = 0L,
)

@Serializable
data class CoarseLocation(
    val label: String = "",
    val geohashCell: String = "",
    val visibility: VisibilityLevel = VisibilityLevel.PRIVATE,
    val isManual: Boolean = true,
)

@Serializable
data class IdentityProfile(
    val publicKeyHex: String,
    val x25519PublicKeyHex: String,
    val displayName: String,
    val shortFingerprint: String,
    val avatarSeed: Int = 0,
    val bio: String = "",
    val bioVisibility: VisibilityLevel = VisibilityLevel.PUBLIC,
    val liveStatus: LiveStatus = LiveStatus(),
    val location: CoarseLocation = CoarseLocation(),
    val ghostMode: Boolean = false,
    val ghostPassiveForward: Boolean = false,
    val neverFullNode: Boolean = false,
    val maxCensorshipResistance: Boolean = false,
    val readReceiptsEnabled: Boolean = false,
    val totpEnabled: Boolean = false,
    val appLockEnabled: Boolean = false,
) {
    val handle: String get() = "$displayName#$shortFingerprint"
}

@Serializable
data class MatchExplanation(
    val sharedTags: List<String>,
    val coarseDistanceLabel: String? = null,
    val score: Float = 0f,
) {
    fun summary(): String {
        if (sharedTags.isEmpty()) return coarseDistanceLabel ?: "Nearby peer"
        val shown = sharedTags.take(3).joinToString(", ")
        val extra = if (sharedTags.size > 3) " +${sharedTags.size - 3} more" else ""
        return "You both like $shown$extra"
    }
}

@Serializable
enum class DiscoveryMode(val label: String) {
    SHARED_INTERESTS("Shared interests"),
    NEAREST_WITH_TAG("Nearest with tag"),
    NEARBY_SHARED("Nearby shared"),
    TRENDING_TAGS("Trending"),
}

@Serializable
data class PeerSummary(
    val publicKeyHex: String,
    val displayName: String,
    val shortFingerprint: String,
    val tags: List<String>,
    val coarseLocationLabel: String? = null,
    val geohashCell: String? = null,
    val hopCount: Int = 1,
    val isNearbyRadio: Boolean = false,
    val isContact: Boolean = false,
    val matchExplanation: MatchExplanation = MatchExplanation(emptyList()),
    val liveStatusText: String? = null,
    val lastSeenEpochSec: Long = 0L,
    val isSimulatedDebug: Boolean = false,
) {
    val handle: String get() = "$displayName#$shortFingerprint"
}

@Serializable
data class ContactCardSummary(
    val publicKeyHex: String,
    val x25519PublicKeyHex: String,
    val displayName: String,
    val shortFingerprint: String,
    val prekeyPublicHex: String,
    val reachabilityHints: List<String>,
    val epoch: Long,
    val signatureHex: String,
)

@Serializable
enum class DeliveryState(val label: String, val detail: String) {
    QUEUED("Queued", "Saved on your device and waiting to send."),
    HANDED_TO_NETWORK("Handed to network", "Sent to peers or connections to carry forward."),
    STORED_IN_MAILBOX("Stored in mailbox", "Held by at least one mailbox until your contact returns."),
    DELIVERED("Delivered", "Confirmed by a signed receipt from your contact's device."),
    READ("Read", "Your contact opened this message."),
    FAILED("Needs retry", "No path accepted this message yet. It stays queued safely."),
}

@Serializable
data class ChatThread(
    val id: String,
    val peerOrGroupKeyHex: String,
    val title: String,
    val isGroup: Boolean = false,
    val isPendingRequest: Boolean = false,
    val requestReason: String = "",
    val memberCount: Int = 2,
    val lastMessagePreview: String = "",
    val lastMessageState: DeliveryState? = null,
    val lastActivityEpochSec: Long = 0L,
    val unreadCount: Int = 0,
    val personalMailboxNodeId: String? = null,
)

@Serializable
data class ChatMessage(
    val id: String,
    val threadId: String,
    val senderKeyHex: String,
    val senderName: String,
    val body: String,
    val sequenceNumber: Long,
    val isOutgoing: Boolean,
    val deliveryState: DeliveryState,
    val transportLabel: String = "",
    val mailboxCopies: Int = 0,
    val createdAtEpochSec: Long = 0L,
)

@Serializable
enum class MeshMode(val label: String, val batteryEstimate: String) {
    OFF("Off", "0% / day"),
    MINIMAL("Minimal", "< 0.4% / day"),
    DEFAULT("Default", "< 1.5% / day"),
    MESH_PLUS("Mesh Plus", "~3–6% / day"),
}

@Serializable
enum class NodeTier(val label: String) {
    HELPER("Helper"),
    FULL_NODE("Full node"),
    ALWAYS_ON_FULL_NODE("Always-on node"),
}

@Serializable
enum class ReachabilityClass(val plainSummary: String, val canBeFullNode: Boolean) {
    UNKNOWN("Checking how your connection behaves.", false),
    PUBLIC_IPV4("Your connection accepts incoming links directly. You can be a full node.", true),
    PUBLIC_IPV6("Your IPv6 connection accepts incoming links. You can be a full node.", true),
    UPNP_MAPPED("Your home router opened a port automatically. You can be a full node.", true),
    MANUAL_PORT_FORWARD("Your router needs a one-time manual port setting to be a full node.", false),
    CGNAT("Your carrier shares addresses, so you can help best as a Helper.", false),
    SYMMETRIC_NAT("Your network blocks incoming links, so you can help best as a Helper.", false),
    BLOCKED("Direct connections are blocked here. Switching to safer paths.", false),
}

@Serializable
data class TransportStatusItem(
    val id: String,
    val displayName: String,
    val stage: Int,
    val working: Boolean,
    val blockedReason: String = "",
    val latencyMs: Int = 0,
    val successRatePct: Int = 0,
    val statusNote: String = "Idle",
)

@Serializable
enum class ForcedTransportMode(val label: String) {
    AUTO("Auto"),
    LOCAL_ONLY("Local only"),
    NOSTR("Nostr"),
    NTFY_DOH("ntfy + DoH"),
    TOR_SOCKS5("Tor"),
}

@Serializable
data class LiveActivityEvent(
    val id: String,
    val timestampEpochSec: Long,
    val summary: String,
    val category: String = "peer",
)

@Serializable
data class NetworkSnapshot(
    val plainStatusSentence: String = "Ready locally. Waiting for nearby peers or internet.",
    val isOnline: Boolean = false,
    val meshMode: MeshMode = MeshMode.MESH_PLUS,
    val nodeTier: NodeTier = NodeTier.HELPER,
    val reachability: ReachabilityClass = ReachabilityClass.UNKNOWN,
    val forcedTransport: ForcedTransportMode = ForcedTransportMode.AUTO,
    val nearbyPeers: Int = 0,
    val maxHopsSeen: Int = 0,
    val internetBridgesKnown: Int = 0,
    val messagesCarriedForOthers: Int = 0,
    val recordsGossiped: Int = 0,
    val peersHelped: Int = 0,
    val helperBytesToday: Long = 0L,
    val relayedBytesToday: Long = 0L,
    val dailyDataCapBytes: Long = 1024L * 1024L * 1024L,
    val meshBatteryEstimatePct: Float = 0.0f,
    val escalationStage: Int = 1,
    val blockingSummary: String = "None detected",
    val codedPhySupported: Boolean = false,
    val wifiAwareSupported: Boolean = false,
    val gatewayIp: String = "",
    val suggestedPort: Int = 4001,
    val missingPermissions: List<String> = emptyList(),
    val externalAddress: String = "",
    val localListenAddress: String = "",
    val unifiedPushStatus: String = "Not registered",
    val outboxPendingCount: Int = 0,
    val bundlePoolCount: Int = 0,
    val bundlePoolBytes: Long = 0L,
    val coreInfo: String = "",
    val transports: List<TransportStatusItem> = emptyList(),
    val recentEvents: List<LiveActivityEvent> = emptyList(),
)

@Serializable
data class LinkedDevice(
    val deviceId: String,
    val name: String,
    val platform: String,
    val isCurrent: Boolean = false,
    val isNodeOnly: Boolean = false,
    val isOnline: Boolean = false,
    val isRevoked: Boolean = false,
    val lastSeenEpochSec: Long = 0L,
    val healthRttMs: Int = 0,
    val blobsHeld: Int = 0,
)

@Serializable
data class InstanceEntry(
    val id: String,
    val kind: String,
    val address: String,
    val operator: String = "Community",
    val enabled: Boolean = true,
    val healthScore: Float = 0.5f,
    val latencyMs: Int = 0,
    val userAdded: Boolean = false,
)

@Serializable
data class CommunityBlocklistEntry(
    val id: String,
    val name: String,
    val peerKeyHex: String,
    val reason: String,
    val isMutedOnly: Boolean = false,
    val source: String = "Local",
)

enum class UiLoadState {
    LOADING,
    LOADED,
    EMPTY,
    OFFLINE,
    ERROR,
}
