package com.whinechat.network

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.whinechat.data.OutboxDao
import com.whinechat.data.OutboxEntity
import com.whinechat.model.ChatMessage
import com.whinechat.model.DeliveryState
import com.whinechat.model.ForcedTransportMode
import com.whinechat.model.IdentityProfile
import com.whinechat.model.InstanceEntry
import com.whinechat.model.LiveActivityEvent
import com.whinechat.model.MeshMode
import com.whinechat.model.NetworkSnapshot
import com.whinechat.model.NodeTier
import com.whinechat.model.PeerSummary
import com.whinechat.model.ReachabilityClass
import com.whinechat.model.TransportStatusItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private data class SendFanoutResult(
    val lanSent: Boolean,
    val rtcSent: Boolean,
    val lpSent: Boolean,
    val rnsSent: Boolean,
    val loraSent: Boolean,
    val relaySent: Boolean,
    val ntfySent: Boolean,
    val nodeSent: Boolean,
)

private data class QueuedOutboxItem(
    val msgId: String,
    val threadId: String,
    val targetKeyOrGroupId: String,
    val isGroup: Boolean,
    val topic: String,
    val envelopeJson: String,
    var attempts: Int = 0,
    var nextRetryEpochSec: Long = 0L,
    val expiresEpochSec: Long = (System.currentTimeMillis() / 1000L) + 7 * 86_400L,
)

/**
 * Full Android + Rust-FFI engine with crash-hardened radio startup, Room
 * SQLCipher outbox persistence, auto-initiated Double Ratchet + Sealed Sender,
 * rotating private mailbox topics, Reed-Solomon sharding, Negentropy delta
 * sync, health-scored Rust InstancePool, NIP-65 relay growth, real DNS/TLS/TCP
 * blocking escalation, TLS MQTT, BEP-5 DHT, BT trackers, I2P SAM, Yggdrasil,
 * USB LoRa detection, BLE GATT <-> internet multi-hop bridging, linked-device
 * CRDT sync, and paired-node health + dial-back verification.
 */
class RustBackedEngine(
    private val context: Context? = null,
    private val fallback: LocalOfflineEngine = LocalOfflineEngine(),
) : WhineChatEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    private val _snapshot = MutableStateFlow(
        NetworkSnapshot(
            plainStatusSentence = "Starting local radios and network checks…",
            isOnline = false,
            meshMode = MeshMode.MESH_PLUS,
            nodeTier = NodeTier.HELPER,
            reachability = ReachabilityClass.UNKNOWN,
            dailyDataCapBytes = 1024L * 1024L * 1024L,
            transports = defaultTransportRows(),
        ),
    )
    override val networkSnapshot: StateFlow<NetworkSnapshot> =
        if (context != null) _snapshot.asStateFlow() else fallback.networkSnapshot

    private val _peers = MutableStateFlow<List<PeerSummary>>(emptyList())
    override val discoveredPeers: StateFlow<List<PeerSummary>> =
        if (context != null) _peers.asStateFlow() else fallback.discoveredPeers

    private val _incoming = MutableSharedFlow<IncomingEngineMessage>(extraBufferCapacity = 64)
    override val incomingMessages: SharedFlow<IncomingEngineMessage> =
        if (context != null) _incoming.asSharedFlow() else fallback.incomingMessages

    private val _delivery = MutableSharedFlow<DeliveryUpdate>(extraBufferCapacity = 64)
    override val deliveryUpdates: SharedFlow<DeliveryUpdate> =
        if (context != null) _delivery.asSharedFlow() else fallback.deliveryUpdates

    private val peerMap = ConcurrentHashMap<String, PeerSummary>()
    private val peerX25519 = ConcurrentHashMap<String, String>()
    private val peerLanEndpoints = ConcurrentHashMap<String, Pair<String, Int>>()
    private val peerMlsKeyPackages = ConcurrentHashMap<String, String>()
    private val mlsActiveGroups = ConcurrentHashMap.newKeySet<String>()
    private val mlsGroupMemberCounts = ConcurrentHashMap<String, Int>()
    private val mlsPendingCommits = ConcurrentHashMap<String, Pair<Long, String>>()
    private val pairedNodeEndpoints = ConcurrentHashMap<String, Pair<String, Int>>()
    private val groupKeys = ConcurrentHashMap<String, String>()
    private val ratchetSessions = ConcurrentHashMap<String, String>()
    private val lastHelloSentMs = ConcurrentHashMap<String, Long>()
    private val outboxQueue = ConcurrentHashMap<String, QueuedOutboxItem>()
    private val shardBuffer = ConcurrentHashMap<String, ConcurrentHashMap<Int, String>>()
    private val shardOrder = ArrayDeque<String>()
    private val chunkReassembler = EnvelopeChunker.Reassembler()
    private val seenMessageIds = ConcurrentHashMap.newKeySet<String>()
    private val seenOrder = ArrayDeque<String>()
    private val blockedPeerKeys = ConcurrentHashMap.newKeySet<String>()
    private val bundlePool = MeshBundlePool(maxPoolBytes = 64L * 1024L * 1024L, dailyBytesCap = 1024L * 1024L * 1024L)
    private val liveEvents = ArrayDeque<LiveActivityEvent>(24)
    private val bleBeaconCount = AtomicInteger(0)
    @Volatile private var localMlsKeyPackageB64: String = ""
    @Volatile private var localRestrictedTags: List<String> = emptyList()

    @Volatile var onRatchetSessionChanged: ((peerKeyHex: String, sessionJson: String) -> Unit)? = null
    @Volatile var onRevocationReceived: ((revokedPubHex: String, reason: String) -> Unit)? = null
    @Volatile var onUnifiedPushEndpointChanged: ((url: String) -> Unit)? = null
    @Volatile var onDiscoveredInstance: ((kind: String, address: String) -> Unit)? = null
    @Volatile var onDeviceSyncReceived: ((syncJson: String) -> Unit)? = null
    @Volatile var onGroupRekeyReceived: ((groupId: String, newKeyHex: String) -> Unit)? = null
    @Volatile var onNodeHealthUpdated: ((code: String, online: Boolean, rttMs: Int, blobs: Int) -> Unit)? = null
    @Volatile var onPeerContactLearned: ((ed: String, x: String, name: String, lanHost: String?, lanPort: Int?) -> Unit)? = null
    @Volatile var allowMobileFullNode: Boolean = false

    @Volatile private var outboxDao: OutboxDao? = null
    @Volatile private var localSeedHex: String = ""
    @Volatile private var localProfile: IdentityProfile? = null
    @Volatile private var localPublicTags: List<String> = emptyList()
    @Volatile private var activeInstances: List<InstanceEntry> = emptyList()
    @Volatile private var ghostModeActive: Boolean = false
    @Volatile private var maxResistanceEnabled: Boolean = false
    @Volatile private var movingRecently: Boolean = false
    @Volatile private var forcedTransport: ForcedTransportMode = ForcedTransportMode.AUTO
    @Volatile private var started: Boolean = false
    private val dnsFailures = AtomicInteger(0)
    private val tcpDrops = AtomicInteger(0)
    private val tlsResets = AtomicInteger(0)
    private val reachabilityInFlight = AtomicBoolean(false)
    private val lastReachabilityMs = AtomicLong(0L)
    private val lastPresencePublishMs = AtomicLong(0L)
    private val lastConnectedBridges = AtomicInteger(0)
    private val ntfyInitialPollDone = AtomicBoolean(false)
    @Volatile private var lastInstancesSignature: Int = 0

    private val bleAdapter by lazy { context?.let { BleMeshPresenceAdapter(it) } }
    private val gattChannel by lazy {
        context?.let { ctx ->
            BleGattMeshChannel(
                context = ctx,
                localHelloProvider = { buildLocalGattHello() },
                onIncomingBundle = { bytes, fromAddr -> handleIncomingGattBundle(bytes, fromAddr) },
            )
        }
    }
    private val wifiAdapter by lazy { context?.let { WifiAwareDirectAdapter(it) } }
    private val motionWatcher by lazy {
        context?.let { ctx ->
            MotionSensorWatcher(ctx) {
                movingRecently = true
                recomputeDutyCycleAndBattery()
            }
        }
    }
    private val apkServer by lazy { context?.let { LocalApkHttpServer(it, scope) } }
    private val ntfyTransport by lazy {
        NtfyMailboxTransport(
            onFailureSignal = { d, t, tcp -> recordFailureSignal(d, t, tcp) },
        )
    }

    private val directTcp: DirectTcpTransport by lazy {
        DirectTcpTransport(
            scope = scope,
            onPeerHello = { peer, host, port ->
                val xPub = peer.geohashCell ?: peer.publicKeyHex
                val cleanPeer = peer.copy(geohashCell = null)
                peerX25519[peer.publicKeyHex] = xPub
                peerLanEndpoints[peer.publicKeyHex] = host to port
                onPeerContactLearned?.invoke(peer.publicKeyHex, xPub, cleanPeer.displayName, host, port)
                recordDiscoveredPeer(cleanPeer)
                refreshMailboxSubscriptions()
                scope.launch {
                    val epKey = "$host:$port"
                    val now = System.currentTimeMillis()
                    val me = localProfile
                    if (me != null && now - (lastHelloSentMs[epKey] ?: 0L) >= 30_000L) {
                        lastHelloSentMs[epKey] = now
                        directTcp.sendHello(
                            host = host,
                            port = port,
                            ed25519Hex = me.publicKeyHex,
                            x25519Hex = me.x25519PublicKeyHex,
                            displayName = me.displayName,
                            shortFingerprint = me.shortFingerprint,
                            publicTags = localPublicTags,
                            mlsKeyPackageB64 = localMlsKeyPackageB64,
                        )
                    }
                    directTcp.reconcileNegentropy(host, port)
                    // Immediately flush any queued outbox items waiting for this peer over LAN.
                    outboxQueue.values
                        .filter { !it.isGroup && it.targetKeyOrGroupId == peer.publicKeyHex && it.envelopeJson.isNotBlank() }
                        .take(8)
                        .forEach { item ->
                            directTcp.sendEnvelope(host, port, item.envelopeJson)
                        }
                    val knownLan = peerLanEndpoints.values.filter { it.first != host || it.second != port }.take(16)
                    if (knownLan.isNotEmpty()) directTcp.sendPexPeers(host, port, knownLan)
                    shareInstanceGossipToLanPeer(host, port)
                }
            },
            onIncomingEnvelope = { envJson, remoteHost ->
                handleIncomingEnvelope(envJson, "Direct local ($remoteHost)")
            },
            onDeliveryAck = { msgId ->
                markDeliveredAndRemoveOutbox(msgId, "Direct local")
            },
            onStatusChanged = { working, listenAddr, note ->
                updateTransport("direct_ip", working, 0, note)
                _snapshot.update { it.copy(localListenAddress = listenAddr) }
                recomputePlainStatus()
            },
            localNegentropyItemsProvider = { buildNegentropyItemsJson() },
            onNegentropyDelta = { host, port, haveIds, _ ->
                scope.launch {
                    haveIds.take(10).forEach { idHex ->
                        outboxQueue.values.firstOrNull { sha256Hex(it.msgId) == idHex }?.let { item ->
                            directTcp.sendEnvelope(host, port, item.envelopeJson)
                        }
                    }
                }
            },
            onPeerMlsKeyPackage = { pub, kp -> peerMlsKeyPackages[pub] = kp },
            onPexPeersReceived = { peers ->
                val me = localProfile ?: return@DirectTcpTransport
                peers.take(12).forEach { (h, p) ->
                    if (h != directTcp.localLanIp || p != directTcp.listeningPort) {
                        scope.launch {
                            directTcp.sendHello(
                                host = h,
                                port = p,
                                ed25519Hex = me.publicKeyHex,
                                x25519Hex = me.x25519PublicKeyHex,
                                displayName = me.displayName,
                                shortFingerprint = me.shortFingerprint,
                                publicTags = localPublicTags,
                                mlsKeyPackageB64 = localMlsKeyPackageB64,
                            )
                        }
                    }
                }
            },
            onInstanceGossipReceived = { entriesJson -> ingestGossipedInstances(entriesJson) },
        )
    }

    private val mdnsBridge by lazy {
        context?.let { ctx ->
            MdnsLanBridge(
                context = ctx,
                onPeerResolved = { host, port ->
                    val me = localProfile
                    if (me != null) {
                        scope.launch {
                            directTcp.sendHello(
                                host = host,
                                port = port,
                                ed25519Hex = me.publicKeyHex,
                                x25519Hex = me.x25519PublicKeyHex,
                                displayName = me.displayName,
                                shortFingerprint = me.shortFingerprint,
                                publicTags = localPublicTags,
                                mlsKeyPackageB64 = localMlsKeyPackageB64,
                            )
                        }
                    }
                },
                onStatusChanged = { working, note ->
                    updateTransport("mdns", working, 0, note)
                    recomputePlainStatus()
                },
            )
        }
    }

    private val nostrTransport: NostrRelayTransport by lazy {
        NostrRelayTransport(
            onPeerDiscovered = { peer, xPub ->
                peerX25519[peer.publicKeyHex] = xPub
                val decryptedTags = peer.tags.flatMap { rawTag ->
                    if (rawTag.startsWith("__enc__:")) {
                        val parts = rawTag.split(':', limit = 3)
                        val senderX = parts.getOrNull(1).orEmpty()
                        val ctB64 = parts.getOrNull(2).orEmpty()
                        val shared = NativeCryptoBridge.deriveSharedSecretHex(localSeedHex, senderX)
                        if (shared.length == 64 && ctB64.isNotBlank()) {
                            NativeCryptoBridge.decryptRestrictedFieldBase64(2, shared, ctB64)
                                .split('|')
                                .filter { it.isNotBlank() }
                        } else {
                            emptyList()
                        }
                    } else {
                        listOf(rawTag)
                    }
                }
                recordDiscoveredPeer(peer.copy(tags = decryptedTags))
                refreshMailboxSubscriptions()
            },
            onIncomingCipherEnvelope = { envJson ->
                handleIncomingEnvelope(envJson, "Internet bridge")
            },
            onRelayAcceptedEvent = { _, msgIdHint ->
                if (!msgIdHint.isNullOrBlank()) {
                    _delivery.tryEmit(DeliveryUpdate(msgIdHint, DeliveryState.STORED_IN_MAILBOX, 1, "Internet bridge"))
                }
            },
            onStatusChanged = { connected, _, latencyMs, note ->
                val prev = lastConnectedBridges.getAndSet(connected)
                updateTransport("nostr", connected > 0, latencyMs, note)
                _snapshot.update { it.copy(internetBridgesKnown = connected) }
                if (connected > 0 && !ghostModeActive && forcedTransport != ForcedTransportMode.LOCAL_ONLY) {
                    dnsFailures.set(0)
                    tlsResets.set(0)
                    tcpDrops.set(0)
                    updateEscalation(allEgressDead = false)
                    val now = System.currentTimeMillis()
                    val prevPub = lastPresencePublishMs.get()
                    val shouldPublish = (prev == 0 || now - prevPub >= 60_000L)
                    val me = localProfile
                    if (shouldPublish && me != null && lastPresencePublishMs.compareAndSet(prevPub, now)) {
                        nostrTransport.publishPresence(
                            displayName = me.displayName,
                            fp = me.shortFingerprint,
                            ed25519Hex = me.publicKeyHex,
                            x25519Hex = me.x25519PublicKeyHex,
                            publicTags = localPublicTags,
                            mlsKeyPackageB64 = localMlsKeyPackageB64,
                            friendTagsEncMap = buildEncryptedFriendTagsMap(),
                        )
                    }
                }
                recomputePlainStatus()
            },
            onFailureSignal = { d, t, tcp -> recordFailureSignal(d, t, tcp) },
            onDiscoveredRelayUrl = { url -> onDiscoveredInstance?.invoke("nostr", url) },
            onPeerMlsKeyPackage = { pub, kp -> peerMlsKeyPackages[pub] = kp },
            onNegentropyMessage = { _, msgHex ->
                val localItems = buildNegentropyItemsJson()
                val deltaJson = NativeCryptoBridge.negentropyReconcileIdsJson(localItems, msgHex)
                runCatching {
                    val have = json.parseToJsonElement(deltaJson).jsonObject["have"]?.jsonArray.orEmpty()
                    have.take(8).forEach { el ->
                        val idHex = el.jsonPrimitive.content
                        outboxQueue.values.firstOrNull { sha256Hex(it.msgId) == idHex }?.let { item ->
                            nostrTransport.publishEncryptedEnvelope(item.topic, item.msgId, item.envelopeJson)
                        }
                    }
                }
            },
        )
    }

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    val isNativeActive: Boolean
        get() = NativeCryptoBridge.isNativeActive

    fun bindOutboxDao(dao: OutboxDao) {
        outboxDao = dao
        scope.launch {
            runCatching {
                dao.purgeExpired(System.currentTimeMillis() / 1000L)
                dao.getPending().forEach { e ->
                    if (e.envelopeJson.isBlank()) {
                        dao.delete(e.messageId)
                        return@forEach
                    }
                    outboxQueue[e.messageId] = QueuedOutboxItem(
                        msgId = e.messageId,
                        threadId = e.threadId,
                        targetKeyOrGroupId = e.targetKeyOrGroupId,
                        isGroup = e.isGroup,
                        topic = e.topic,
                        envelopeJson = e.envelopeJson,
                        attempts = e.attempts,
                        nextRetryEpochSec = e.nextRetryEpochSec,
                        expiresEpochSec = e.expiresEpochSec,
                    )
                }
                updateCounters()
            }
        }
    }

    fun loadPersistedRatchetSessions(sessions: Map<String, String>) {
        ratchetSessions.putAll(sessions)
    }

    fun loadPersistedPeerContacts(contacts: Map<String, String>) {
        contacts.forEach { (ed, raw) ->
            val parts = raw.split('|', limit = 4)
            val xPub = parts.getOrNull(0)?.takeIf { it.length == 64 } ?: return@forEach
            val name = parts.getOrNull(1).orEmpty().ifBlank { "Peer" }
            val lanHost = parts.getOrNull(2)?.takeIf { it.isNotBlank() }
            val lanPort = parts.getOrNull(3)?.toIntOrNull()?.takeIf { it in 1..65535 }
            peerX25519[ed] = xPub
            if (lanHost != null && lanPort != null) peerLanEndpoints[ed] = lanHost to lanPort
            recordDiscoveredPeer(
                PeerSummary(
                    publicKeyHex = ed,
                    displayName = name,
                    shortFingerprint = ed.take(4).uppercase(),
                    tags = emptyList(),
                    coarseLocationLabel = if (lanHost != null) "Local Wi-Fi ($lanHost)" else "Saved contact",
                    hopCount = if (lanHost != null) 1 else 3,
                    isNearbyRadio = lanHost != null,
                    isContact = true,
                    lastSeenEpochSec = System.currentTimeMillis() / 1000L,
                ),
            )
        }
        refreshMailboxSubscriptions()
    }

    internal fun getOutboxEnvelopeForTest(msgId: String): String? = outboxQueue[msgId]?.envelopeJson

    fun loadPairedNodes(nodes: Map<String, String>) {
        nodes.forEach { (code, endpoint) ->
            val idx = endpoint.lastIndexOf(':')
            if (idx > 0) {
                val host = endpoint.substring(0, idx)
                val port = endpoint.substring(idx + 1).toIntOrNull()
                if (host.isNotBlank() && port != null) {
                    pairedNodeEndpoints[code] = host to port
                }
            }
        }
    }

    override suspend fun start() {
        val ctx = context ?: run {
            fallback.start()
            return
        }
        if (started) return
        started = true

        runCatching {
            if (activeInstances.isEmpty()) {
                activeInstances = BundledInstancesLoader.loadFromAssets(ctx)
                syncInstancesToRustPool(activeInstances)
            }
        }
        val coreLabel = "Rust core ${NativeCryptoBridge.coreVersion()} · " +
            if (NativeCryptoBridge.hardwareAesEnabled()) "HW AES-256-GCM" else "ChaCha20-Poly1305"
        Log.i(
            "WhineChatCore",
            "core=${NativeCryptoBridge.coreVersion()} native=${NativeCryptoBridge.isNativeActive} hwAes=${NativeCryptoBridge.hardwareAesEnabled()}",
        )
        _snapshot.update {
            it.copy(
                coreInfo = coreLabel,
                codedPhySupported = runCatching { bleAdapter?.isCodedPhySupported == true }.getOrDefault(false),
                wifiAwareSupported = runCatching { wifiAdapter?.isWifiAwareSupported == true }.getOrDefault(false),
                gatewayIp = runCatching { NetworkGatewayHelper.detectGatewayIp(ctx) }.getOrDefault(""),
                missingPermissions = runCatching { missingConnectivityLabels(ctx) }.getOrDefault(emptyList()),
            )
        }

        // Every startup radio/service hook is isolated in runCatching so no OEM/OS restriction crashes launch.
        runCatching {
            OutboxRetryHook.onRetryTick = { triggerImmediateOutboxRetry() }
            OutboxRetryWorker.schedulePeriodic(ctx)
        }
        runCatching { directTcp.start(4001) }
        val listenPort = directTcp.listeningPort.takeIf { it > 0 } ?: 4001
        runCatching { mdnsBridge?.start(listenPort) }
        runCatching { startBleIfAllowed() }
        if (_snapshot.value.meshMode == MeshMode.MESH_PLUS) {
            runCatching { MeshPlusForegroundService.start(ctx, "Mesh Plus active") }
        }
        runCatching { motionWatcher?.arm() }
        runCatching { recomputeDutyCycleAndBattery() }
        runCatching { startWifiAwareAndDirect(ctx) }
        runCatching {
            val lora = LoraMeshtasticAdapter.detectUsbRadio(ctx)
            updateTransport("lora", lora.usbSerialAttached, 0, lora.note)
        }
        runCatching { startEmbeddedOverlaysAndPumps(ctx) }

        scope.launch {
            BleMatchBus.events.collect { event ->
                val count = bleBeaconCount.incrementAndGet()
                updateTransport("ble_mesh", true, 0, "Scanning · $count beacons")
                val dev = event.device
                if (dev != null && !ghostModeActive) {
                    val outgoing = bundlePool.drainForRelay(8)
                    val payloads = outgoing.map { it.payloadBytes }
                    runCatching {
                        gattChannel?.exchangeBurst(dev, payloads) { helloBytes, sentCount ->
                            if (helloBytes != null && helloBytes.isNotEmpty()) {
                                handleIncomingGattBundle(helloBytes, dev.address.orEmpty())
                            }
                            outgoing.take(sentCount).forEach { bundlePool.decrementHop(it.id) }
                            if (sentCount > 0) updateCounters()
                        }
                    }
                }
            }
        }
        scope.launch {
            UnifiedPushBus.endpoint.collect { url ->
                if (url.isNotBlank()) onUnifiedPushEndpointChanged?.invoke(url)
                _snapshot.update { it.copy(unifiedPushStatus = if (url.isNotBlank()) "Registered" else "Not registered") }
            }
        }
        scope.launch {
            UnifiedPushBus.status.collect { st ->
                _snapshot.update { it.copy(unifiedPushStatus = st) }
            }
        }
        scope.launch {
            UnifiedPushBus.wakeEvents.collect {
                pollInternetMailboxes()
                syncNodeMailboxes()
            }
        }

        runCatching { registerConnectivityWatcher(ctx) }

        scope.launch {
            runCatching { refreshReachability() }
            if (StunReachabilityProber.hasActiveInternet(ctx) && forcedTransport != ForcedTransportMode.LOCAL_ONLY) {
                runCatching { bridgeBlePoolToInternet() }
            }
        }
    }

    private suspend fun probeSecondaryTransports() {
        val day = System.currentTimeMillis() / 1000L / 86_400L
        val rndTopic = NativeCryptoBridge.deriveRendezvousTopicHex(localPublicTags.firstOrNull() ?: "whinechat", null, day)
        val listenPort = directTcp.listeningPort.takeIf { it > 0 } ?: 4001
        val helloDiscovered: (String, Int) -> Unit = { h, p ->
            val me = localProfile
            if (me != null && (h != directTcp.localLanIp || p != listenPort)) {
                scope.launch {
                    directTcp.sendHello(
                        host = h,
                        port = p,
                        ed25519Hex = me.publicKeyHex,
                        x25519Hex = me.x25519PublicKeyHex,
                        displayName = me.displayName,
                        shortFingerprint = me.shortFingerprint,
                        publicTags = localPublicTags,
                        mlsKeyPackageB64 = localMlsKeyPackageB64,
                    )
                }
            }
        }
        val dht = Bep5DhtClient.probeAndQueryTopic(
            instances = activeInstances,
            topicHex = rndTopic,
            listenPort = listenPort,
            onDiscoveredRouter = { routerAddr -> onDiscoveredInstance?.invoke("mainline_dht", routerAddr) },
            onDiscoveredPeerEndpoint = helloDiscovered,
        )
        updateTransport("dht", dht.working, dht.latencyMs, dht.note)

        val tr = BtTrackerRendezvous.probeTrackers(
            instances = activeInstances,
            infoHashHex = rndTopic,
            listenPort = listenPort,
            onDiscoveredPeerEndpoint = helloDiscovered,
            onWebRtcOfferReceived = { offerJson ->
                handleIncomingEnvelope(offerJson, "WebTorrent WSS")
            },
        )
        updateTransport("bt_tracker", tr.working, tr.latencyMs, tr.note)

        val ygg = YggdrasilPeerAdapter.probePeers(activeInstances)
        updateTransport("yggdrasil", ygg.hasLocalOverlay || ygg.reachablePublicPeers > 0, 0, ygg.note)

        val i2p = I2pSamTransport.probeLocalSam()
        if (i2p.routerPresent) {
            updateTransport("i2p", true, 0, i2p.note)
        } else if (maxResistanceEnabled || _snapshot.value.escalationStage >= 4) {
            context?.let { ctx ->
                NativeCryptoBridge.i2pStartEmbedded(File(ctx.filesDir, "i2p").absolutePath)
                updateTransport("i2p", true, 0, "Built-in I2P starting…")
            }
        } else {
            updateTransport("i2p", false, 0, i2p.note)
        }
        // Prune consistently failing endpoints from Rust health-weighted pool.
        NativeCryptoBridge.poolPruneDead(5)
    }

    private fun startEmbeddedOverlaysAndPumps(ctx: Context) {
        scope.launch {
            val bootstraps = activeInstances
                .filter { it.enabled && it.kind == "libp2p" }
                .map { it.address }
                .take(5)
            val bootJson = buildJsonArray { bootstraps.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }.toString()
            val pid = NativeCryptoBridge.libp2pStart(0, false, bootJson)
            if (pid.isNotBlank()) {
                updateTransport("libp2p", true, 0, "Active (${pid.take(10)}…)")
                val day = System.currentTimeMillis() / 1000L / 86_400L
                val tag = localPublicTags.firstOrNull() ?: "whinechat"
                val rt = NativeCryptoBridge.deriveRendezvousTopicHex(tag, null, day).take(16)
                NativeCryptoBridge.libp2pKadProvide("wc/tag/$rt")
                NativeCryptoBridge.libp2pKadFindProviders("wc/tag/$rt")
                NativeCryptoBridge.libp2pRendezvousDiscover("whinechat")
            } else {
                updateTransport("libp2p", false, 0, if (NativeCryptoBridge.isNativeActive) "Standby" else "Needs native core")
            }
            val rnsAddr = NativeCryptoBridge.reticulumStart(4242, "[]")
            if (rnsAddr.isNotBlank()) {
                updateTransport("reticulum", true, 0, "Listening ($rnsAddr)")
                localProfile?.let { me ->
                    val port = directTcp.listeningPort.takeIf { it > 0 } ?: 4001
                    NativeCryptoBridge.reticulumAnnounce(me.publicKeyHex.take(32), "$port:${me.displayName}")
                }
            } else {
                updateTransport("reticulum", false, 0, if (NativeCryptoBridge.isNativeActive) "Standby" else "Needs native core")
            }
            val listenPort = directTcp.listeningPort.takeIf { it > 0 } ?: 4001
            val cookie = localProfile?.publicKeyHex?.take(12).orEmpty().ifBlank { "whinechat" }
            val lsdPort = NativeCryptoBridge.lsdStart(listenPort, cookie)
            if (lsdPort > 0) {
                val day = System.currentTimeMillis() / 1000L / 86_400L
                val ih = NativeCryptoBridge.deriveRendezvousTopicHex(localPublicTags.firstOrNull() ?: "whinechat", null, day)
                NativeCryptoBridge.lsdAnnounceTopic(ih, "")
                updateTransport("lsd_pex", true, 0, "Active (multicast :$lsdPort)")
            } else {
                updateTransport("lsd_pex", false, 0, if (NativeCryptoBridge.isNativeActive) "Standby" else "Needs native core")
            }
            if (maxResistanceEnabled || forcedTransport == ForcedTransportMode.TOR_SOCKS5) {
                ensureEmbeddedPrivacyRouters(ctx)
            }
        }
        // 1) Fast local radio & overlay pump (500ms, never blocked by HTTP calls).
        scope.launch {
            while (started) {
                delay(500L)
                runCatching {
                    val lpEvents = NativeCryptoBridge.libp2pPollEvents()
                    if (lpEvents != "[]") {
                        json.parseToJsonElement(lpEvents).jsonArray.forEach { el ->
                            val msg = el.jsonPrimitive.content
                            if (msg.startsWith("{")) {
                                val evObj = runCatching { json.parseToJsonElement(msg).jsonObject }.getOrNull()
                                when (evObj?.get("type")?.jsonPrimitive?.content) {
                                    "learned_instance" -> {
                                        val kind = evObj["kind"]?.jsonPrimitive?.content.orEmpty()
                                        val addr = evObj["address"]?.jsonPrimitive?.content.orEmpty()
                                        if (kind.isNotBlank() && addr.isNotBlank()) {
                                            ingestGossipedInstances(
                                                buildJsonArray {
                                                    add(
                                                        buildJsonObject {
                                                            put("id", "$kind:${addr.take(48)}")
                                                            put("kind", kind)
                                                            put("address", addr)
                                                            put("operator", "libp2p")
                                                            put("enabled", true)
                                                            put("userAdded", false)
                                                        },
                                                    )
                                                }.toString(),
                                            )
                                        }
                                    }

                                    "kad_record" -> {
                                        val key = evObj["key"]?.jsonPrimitive?.content.orEmpty()
                                        val value = evObj["value"]?.jsonPrimitive?.content.orEmpty()
                                        if (key.startsWith("wc/mls/") && value.isNotBlank()) {
                                            val gid = key.removePrefix("wc/mls/")
                                            handleIncomingEnvelope(
                                                buildJsonObject {
                                                    put("type", "mls_group_info")
                                                    put("id", "kad-gi-$gid")
                                                    put("group_id", gid)
                                                    put("group_info", value)
                                                }.toString(),
                                                "Peer mesh overlay",
                                            )
                                        }
                                    }

                                    "discovered_peer" -> {
                                        val peerId = evObj["peer_id"]?.jsonPrimitive?.content.orEmpty()
                                        val via = evObj["via"]?.jsonPrimitive?.content ?: "libp2p"
                                        if (peerId.isNotBlank()) {
                                            recordDiscoveredPeer(
                                                PeerSummary(
                                                    publicKeyHex = sha256Hex("lp:$peerId"),
                                                    displayName = "Peer ${peerId.takeLast(6)}",
                                                    shortFingerprint = peerId.takeLast(4).uppercase(),
                                                    tags = emptyList(),
                                                    coarseLocationLabel = "Peer mesh overlay ($via)",
                                                    hopCount = 3,
                                                    isNearbyRadio = false,
                                                    lastSeenEpochSec = System.currentTimeMillis() / 1000L,
                                                ),
                                            )
                                        }
                                    }

                                    else -> handleIncomingEnvelope(msg, "Peer mesh overlay")
                                }
                            }
                        }
                    }
                    val lsdPeers = NativeCryptoBridge.lsdPollPeersJson()
                    if (lsdPeers != "[]") {
                        val me = localProfile
                        if (me != null) {
                            json.parseToJsonElement(lsdPeers).jsonArray.forEach { el ->
                                val h = el.jsonObject["host"]?.jsonPrimitive?.content.orEmpty()
                                val p = el.jsonObject["port"]?.jsonPrimitive?.intOrNull ?: 0
                                if (h.isNotBlank() && p in 1..65535 && (h != directTcp.localLanIp || p != directTcp.listeningPort)) {
                                    directTcp.sendHello(
                                        host = h,
                                        port = p,
                                        ed25519Hex = me.publicKeyHex,
                                        x25519Hex = me.x25519PublicKeyHex,
                                        displayName = me.displayName,
                                        shortFingerprint = me.shortFingerprint,
                                        publicTags = localPublicTags,
                                        mlsKeyPackageB64 = localMlsKeyPackageB64,
                                    )
                                }
                            }
                        }
                    }
                    val rtcMsgs = NativeCryptoBridge.webrtcPollMessagesJson()
                    if (rtcMsgs != "[]") {
                        json.parseToJsonElement(rtcMsgs).jsonArray.forEach { el ->
                            val text = el.jsonObject["text"]?.jsonPrimitive?.content.orEmpty()
                            if (text.startsWith("{")) handleIncomingEnvelope(text, "Direct peer stream")
                        }
                    }
                    val rnsMsgs = NativeCryptoBridge.reticulumPollJson()
                    if (rnsMsgs != "[]") {
                        json.parseToJsonElement(rnsMsgs).jsonArray.forEach { el ->
                            val pHex = el.jsonObject["payload_hex"]?.jsonPrimitive?.content.orEmpty()
                            val decoded = pHex.chunked(2).mapNotNull { it.toIntOrNull(16)?.toByte() }.toByteArray()
                            val text = String(decoded, Charsets.UTF_8)
                            if (text.startsWith("{")) {
                                val rObj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                                if (rObj?.get("type")?.jsonPrimitive?.content == "rns_announce") {
                                    val fromIp = rObj["from_ip"]?.jsonPrimitive?.content.orEmpty()
                                    val appData = rObj["app_data"]?.jsonPrimitive?.content.orEmpty()
                                    val port = appData.substringBefore(':').toIntOrNull() ?: 4001
                                    val me = localProfile
                                    if (me != null && fromIp.isNotBlank() && (fromIp != directTcp.localLanIp || port != directTcp.listeningPort)) {
                                        directTcp.sendHello(
                                            host = fromIp,
                                            port = port,
                                            ed25519Hex = me.publicKeyHex,
                                            x25519Hex = me.x25519PublicKeyHex,
                                            displayName = me.displayName,
                                            shortFingerprint = me.shortFingerprint,
                                            publicTags = localPublicTags,
                                            mlsKeyPackageB64 = localMlsKeyPackageB64,
                                        )
                                    }
                                } else {
                                    handleIncomingEnvelope(text, "Reticulum")
                                }
                            }
                        }
                    }
                    if (LoraMeshtasticAdapter.detectUsbRadio(ctx).hasPermission) {
                        val rxBytes = LoraMeshtasticAdapter.readViaUsbSerial(ctx, timeoutMs = 150)
                        if (rxBytes != null && rxBytes.isNotEmpty()) {
                            val text = String(rxBytes, Charsets.UTF_8).trim()
                            when {
                                text.startsWith("whinechat://") -> {
                                    val parsed = InviteCodec.parse(text)
                                    if (parsed is ParsedInvite.ContactCard) {
                                        registerPeerContact(
                                            parsed.ed25519Hex,
                                            parsed.x25519Hex,
                                            parsed.displayName,
                                            parsed.lanHost,
                                            parsed.lanPort,
                                        )
                                        updateTransport("lora", true, 0, "Discovered peer via USB LoRa")
                                    }
                                }

                                text.startsWith("{") -> {
                                    handleIncomingEnvelope(text, "LoRa radio")
                                    updateTransport("lora", true, 0, "Active (USB LoRa RX)")
                                }
                            }
                        }
                    }
                }
            }
        }
        // 2) Real-time persistent HTTPS JSON stream for ntfy (<300ms delivery).
        scope.launch {
            ntfyTransport.streamTopics(
                instancesProvider = { activeInstances },
                topicsProvider = {
                    if (forcedTransport == ForcedTransportMode.LOCAL_ONLY || !StunReachabilityProber.hasActiveInternet(ctx)) {
                        emptyList()
                    } else {
                        currentStreamInboxTopics()
                    }
                },
                isStopped = { !started },
                onEnvelope = { env -> handleIncomingEnvelope(env, "Encrypted dropbox") },
                onConnected = { base -> updateTransport("ntfy", true, 0, "Streaming ($base)") },
            )
        }
        // 3) Real-time persistent MQTT TLS 8883 subscriber loop (<300ms delivery).
        scope.launch {
            MqttCarrierTransport.runPersistentSubscriber(
                instancesProvider = { activeInstances },
                topicsProvider = {
                    if (forcedTransport == ForcedTransportMode.LOCAL_ONLY || !StunReachabilityProber.hasActiveInternet(ctx)) {
                        emptyList()
                    } else {
                        currentStreamInboxTopics()
                    }
                },
                isStopped = { !started },
                onEnvelope = { env -> handleIncomingEnvelope(env, "Message broker") },
                onStatus = { ok, note -> updateTransport("mqtt", ok, 0, note) },
            )
        }
        // 4) Periodic status monitor (5s), Nostr watchdog (15s), and discovery/sync pulse (30s).
        scope.launch {
            var tick = 0
            while (started) {
                delay(5_000L)
                tick += 1
                runCatching {
                    val torSt = json.parseToJsonElement(NativeCryptoBridge.torStatusJson()).jsonObject
                    val torStatus = torSt["status"]?.jsonPrimitive?.content.orEmpty()
                    if (torStatus == "bootstrapping" || torStatus == "ready") {
                        val pct = torSt["progress_pct"]?.jsonPrimitive?.intOrNull ?: 0
                        updateTransport("tor", torStatus == "ready", 0, if (torStatus == "ready") "Built-in Tor ready" else "Bootstrapping $pct%")
                    }
                    val i2pSt = json.parseToJsonElement(NativeCryptoBridge.i2pStatusJson()).jsonObject
                    val i2pStatus = i2pSt["status"]?.jsonPrimitive?.content.orEmpty()
                    if (i2pStatus == "starting" || i2pStatus == "running") {
                        updateTransport("i2p", i2pStatus == "running", 0, if (i2pStatus == "running") "Built-in I2P ready" else "Starting router…")
                    }
                    val rtcSt = json.parseToJsonElement(NativeCryptoBridge.webrtcStatusJson()).jsonObject
                    val openRtc = rtcSt["open_channels"]?.jsonPrimitive?.intOrNull ?: 0
                    if (openRtc > 0) updateTransport("webrtc", true, 0, "$openRtc direct channel(s)")
                    val lpSt = json.parseToJsonElement(NativeCryptoBridge.libp2pStatusJson()).jsonObject
                    if (lpSt["running"]?.jsonPrimitive?.content == "true") {
                        val lpPeers = lpSt["connected_peers"]?.jsonPrimitive?.intOrNull ?: 0
                        val lpNat = lpSt["autonat_status"]?.jsonPrimitive?.content.orEmpty()
                        updateTransport("libp2p", true, 0, "Overlay · $lpPeers peers ($lpNat)")
                    }
                    val rnsSt = json.parseToJsonElement(NativeCryptoBridge.reticulumStatusJson()).jsonObject
                    if (rnsSt["running"]?.jsonPrimitive?.content == "true") {
                        val rx = rnsSt["packets_rx"]?.jsonPrimitive?.intOrNull ?: 0
                        val tx = rnsSt["packets_tx"]?.jsonPrimitive?.intOrNull ?: 0
                        updateTransport("reticulum", true, 0, "Active · rx $rx / tx $tx")
                    }
                    if (tick % 3 == 0 && forcedTransport != ForcedTransportMode.LOCAL_ONLY && StunReachabilityProber.hasActiveInternet(ctx)) {
                        nostrTransport.ensureConnected()
                    }
                    if (tick % 6 == 0) {
                        if (!ghostModeActive) {
                            val day = System.currentTimeMillis() / 1000L / 86_400L
                            val tag = localPublicTags.firstOrNull() ?: "whinechat"
                            val ih = NativeCryptoBridge.deriveRendezvousTopicHex(tag, null, day)
                            NativeCryptoBridge.lsdAnnounceTopic(ih, "")
                            localProfile?.let { me ->
                                val port = directTcp.listeningPort.takeIf { it > 0 } ?: 4001
                                NativeCryptoBridge.reticulumAnnounce(me.publicKeyHex.take(32), "$port:${me.displayName}")
                            }
                            NativeCryptoBridge.libp2pRendezvousDiscover("whinechat")
                        }
                        if (forcedTransport != ForcedTransportMode.LOCAL_ONLY && StunReachabilityProber.hasActiveInternet(ctx)) {
                            pollInternetMailboxes()
                            syncNodeMailboxes()
                        }
                    }
                }
            }
        }
    }

    private fun currentStreamInboxTopics(): List<String> {
        val me = localProfile ?: return emptyList()
        return buildList {
            add("dm-${me.publicKeyHex.take(16)}")
            add(selfSyncTopic(me.publicKeyHex))
            groupKeys.keys.forEach { add("grp-$it") }
        }
    }

    private fun ensureEmbeddedPrivacyRouters(ctx: Context) {
        if (!isLocalTorReachable()) {
            NativeCryptoBridge.torStartEmbedded(File(ctx.filesDir, "tor").absolutePath)
            updateTransport("tor", false, 0, "Bootstrapping built-in Tor…")
            ntfyTransport.configureRouting(doh = true, tor = false, embeddedTor = true)
        } else {
            updateTransport("tor", true, 0, "Local Tor proxy (9050)")
        }
        scope.launch {
            if (!I2pSamTransport.probeLocalSam().routerPresent) {
                NativeCryptoBridge.i2pStartEmbedded(File(ctx.filesDir, "i2p").absolutePath)
                updateTransport("i2p", false, 0, "Starting built-in I2P…")
            }
        }
    }

    private fun sha256Hex(input: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }

    private fun buildNegentropyItemsJson(): String = buildJsonArray {
        outboxQueue.values.toList().take(200).forEach { item ->
            add(
                buildJsonObject {
                    put("ts", item.nextRetryEpochSec)
                    put("id", sha256Hex(item.msgId))
                },
            )
        }
    }.toString()

    private fun buildEncryptedFriendTagsMap(): Map<String, String> {
        if (localRestrictedTags.isEmpty() || localSeedHex.length != 64) return emptyMap()
        val joined = localRestrictedTags.take(12).joinToString("|")
        val out = mutableMapOf<String, String>()
        peerX25519.entries.take(16).forEach { (ed, xPub) ->
            val shared = NativeCryptoBridge.deriveSharedSecretHex(localSeedHex, xPub)
            if (shared.length == 64) {
                val enc = NativeCryptoBridge.encryptRestrictedFieldBase64(2, shared, joined)
                if (enc.isNotBlank()) out[ed] = enc
            }
        }
        return out
    }

    private fun startWifiAwareAndDirect(ctx: Context) {
        val wa = wifiAdapter ?: return
        val hasNearbyWifi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
        if (!hasNearbyWifi) {
            updateTransport("wifi_aware", false, 0, "Needs Nearby Wi-Fi permission")
            return
        }
        if (wa.isWifiAwareSupported) {
            wa.attachWifiAware { ok ->
                updateTransport("wifi_aware", ok, 0, if (ok) "Wi-Fi Aware ready" else "Standby")
            }
        } else if (wa.isWifiDirectSupported) {
            wa.discoverWifiDirectPeers(
                onGroupOwnerReady = { hostIp ->
                    val me = localProfile ?: return@discoverWifiDirectPeers
                    scope.launch {
                        directTcp.sendHello(hostIp, 4001, me.publicKeyHex, me.x25519PublicKeyHex, me.displayName, me.shortFingerprint, localPublicTags)
                    }
                },
                onResult = { ok ->
                    updateTransport("wifi_aware", ok, 0, if (ok) "Wi-Fi Direct ready" else "Standby")
                },
            )
        } else {
            val usb = wa.hasUsbTetherOrLanInterface()
            updateTransport("wifi_aware", usb, 0, if (usb) "USB/LAN tether active" else "Not supported")
        }
    }

    private fun recordFailureSignal(isDns: Boolean, isTls: Boolean, isTcp: Boolean) {
        if (nostrTransport.connectedCount() > 0) return
        if (isDns) dnsFailures.incrementAndGet()
        if (isTls) tlsResets.incrementAndGet()
        if (isTcp) tcpDrops.incrementAndGet()
        updateEscalation(allEgressDead = false)
        val stage = _snapshot.value.escalationStage
        if (stage >= 3 && forcedTransport == ForcedTransportMode.AUTO) {
            val torUp = isLocalTorReachable()
            nostrTransport.configureRouting(doh = true, tor = stage >= 4 && torUp)
            ntfyTransport.configureRouting(doh = true, tor = stage >= 4 && torUp, embeddedTor = stage >= 4 && !torUp)
            if (stage >= 4) context?.let { ensureEmbeddedPrivacyRouters(it) }
        }
    }

    private fun isLocalTorReachable(): Boolean = runCatching {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", 9050), 300)
            true
        }
    }.getOrDefault(false)

    private fun syncInstancesToRustPool(entries: List<InstanceEntry>) {
        val arr = buildJsonArray {
            entries.forEach { e ->
                add(
                    buildJsonObject {
                        put("id", e.id)
                        put("kind", e.kind)
                        put("address", e.address)
                        put("operator", e.operator)
                        put("enabled", e.enabled)
                        put("userAdded", e.userAdded)
                    },
                )
            }
        }.toString()
        NativeCryptoBridge.poolSyncInstancesJson(arr)
    }

    private suspend fun shareInstanceGossipToLanPeer(host: String, port: Int) {
        val exported = NativeCryptoBridge.poolExportGossipJson(3)
        if (exported == "[]" || exported.isBlank()) return
        val cbor = if (localSeedHex.length == 64) {
            val now = System.currentTimeMillis() / 1000L
            NativeCryptoBridge.encodeSignedCborRecordBase64(
                seedHex = localSeedHex,
                kindIndex = 0,
                lamportTs = now,
                createdEpochSec = now,
                ttlSec = 86_400L,
                payloadUtf8 = exported,
                powBits = 0,
                compressPublic = true,
            )
        } else {
            ""
        }
        directTcp.sendInstanceGossip(host, port, cbor, exported)
    }

    private fun ingestGossipedInstances(entriesJson: String) {
        val added = NativeCryptoBridge.poolIngestGossipJson(entriesJson, 400)
        if (added <= 0) return
        pushLiveEvent("Learned $added new network instance(s)", "instance")
        runCatching {
            json.parseToJsonElement(entriesJson).jsonArray.forEach { el ->
                val obj = el.jsonObject
                val kind = obj["kind"]?.jsonPrimitive?.content.orEmpty()
                val address = obj["address"]?.jsonPrimitive?.content.orEmpty()
                if (kind.isNotBlank() && address.isNotBlank()) {
                    onDiscoveredInstance?.invoke(kind, address)
                }
            }
        }
    }

    override suspend fun configureIdentity(seedHex: String, profile: IdentityProfile, publicTags: List<String>) {
        if (context == null) return
        localSeedHex = seedHex
        localProfile = profile
        localPublicTags = publicTags
        ghostModeActive = profile.ghostMode
        maxResistanceEnabled = profile.maxCensorshipResistance
        directTcp.ackSeedHex = seedHex
        directTcp.ackEd25519Hex = profile.publicKeyHex
        if (localMlsKeyPackageB64.isBlank() && seedHex.length == 64) {
            localMlsKeyPackageB64 = NativeCryptoBridge.mlsGenerateKeyPackage(seedHex, profile.displayName)
        }
        nostrTransport.configureIdentity(seedHex, profile.publicKeyHex)
        nostrTransport.addInboxTopic(selfSyncTopic(profile.publicKeyHex))
        ntfyTransport.restartStream()

        val day = System.currentTimeMillis() / 1000L / 86_400L
        val rndTopics = publicTags.take(6).map { tag ->
            NativeCryptoBridge.deriveRendezvousTopicHex(tag, profile.location.geohashCell.ifBlank { null }, day).take(16)
        }
        nostrTransport.setTagRendezvousTopics(rndTopics)
        rndTopics.take(2).forEach { rt ->
            NativeCryptoBridge.libp2pKadProvide("wc/tag/$rt")
            NativeCryptoBridge.libp2pKadFindProviders("wc/tag/$rt")
        }
        NativeCryptoBridge.libp2pRendezvousDiscover("whinechat")
        val listenPort = directTcp.listeningPort.takeIf { it > 0 } ?: 4001
        NativeCryptoBridge.reticulumAnnounce(profile.publicKeyHex.take(32), "$listenPort:${profile.displayName}")
        context?.let { ctx ->
            if (!ghostModeActive && LoraMeshtasticAdapter.detectUsbRadio(ctx).hasPermission) {
                val card = InviteCodec.encodeContactCard(
                    ed25519Hex = profile.publicKeyHex,
                    x25519Hex = profile.x25519PublicKeyHex,
                    displayName = profile.displayName,
                    lanHost = directTcp.localLanIp.ifBlank { null },
                    lanPort = directTcp.listeningPort.takeIf { it > 0 },
                )
                LoraMeshtasticAdapter.sendViaUsbSerial(ctx, card.toByteArray(Charsets.UTF_8))
            }
        }
        refreshMailboxSubscriptions()

        if (nostrTransport.connectedCount() > 0 && !ghostModeActive && forcedTransport != ForcedTransportMode.LOCAL_ONLY) {
            nostrTransport.publishPresence(
                displayName = profile.displayName,
                fp = profile.shortFingerprint,
                ed25519Hex = profile.publicKeyHex,
                x25519Hex = profile.x25519PublicKeyHex,
                publicTags = publicTags,
                mlsKeyPackageB64 = localMlsKeyPackageB64,
                friendTagsEncMap = buildEncryptedFriendTagsMap(),
            )
        }
        runCatching { startBleIfAllowed() }
        runCatching { recomputeDutyCycleAndBattery() }
    }

    override suspend fun setRestrictedTags(friendsOnlyTags: List<String>) {
        localRestrictedTags = friendsOnlyTags
    }

    override suspend fun createMlsGroup(groupId: String, memberPubKeys: List<String>): Boolean {
        val me = localProfile ?: return false
        if (localSeedHex.length != 64 || !NativeCryptoBridge.isNativeActive) return false
        val epoch = NativeCryptoBridge.mlsCreateGroup(localSeedHex, me.displayName, groupId)
        if (epoch < 0L) return false
        mlsActiveGroups.add(groupId)
        var memberCount = 1
        memberPubKeys.forEach { pk ->
            val kp = peerMlsKeyPackages[pk] ?: return@forEach
            val addedJson = NativeCryptoBridge.mlsAddMember(localSeedHex, groupId, kp)
            val obj = runCatching { json.parseToJsonElement(addedJson).jsonObject }.getOrNull() ?: return@forEach
            if (obj["ok"]?.jsonPrimitive?.content == "true") {
                memberCount += 1
                val welcome = obj["welcome_b64"]?.jsonPrimitive?.content.orEmpty()
                val commit = obj["commit_b64"]?.jsonPrimitive?.content.orEmpty()
                if (welcome.isNotBlank()) {
                    val wEnv = buildJsonObject {
                        put("type", "mls_welcome")
                        put("id", "mlsw-$groupId-${pk.take(8)}")
                        put("group_id", groupId)
                        put("welcome", welcome)
                    }.toString()
                    nostrTransport.publishEncryptedEnvelope("dm-${pk.take(16)}", "mlsw-$groupId", wEnv)
                }
                if (commit.isNotBlank()) {
                    val cEnv = buildJsonObject {
                        put("type", "mls_commit")
                        put("id", "mlsc-$groupId-${System.currentTimeMillis()}")
                        put("group_id", groupId)
                        put("epoch", obj["epoch"]?.jsonPrimitive?.longOrNull ?: 0L)
                        put("commit", commit)
                    }.toString()
                    nostrTransport.publishEncryptedEnvelope("grp-$groupId", "mlsc-$groupId", cEnv)
                }
            }
        }
        mlsGroupMemberCounts[groupId] = memberCount
        val groupInfoB64 = NativeCryptoBridge.mlsExportGroupInfo(localSeedHex, groupId)
        if (groupInfoB64.isNotBlank()) {
            NativeCryptoBridge.libp2pKadPut("wc/mls/$groupId", groupInfoB64)
            val giEnv = buildJsonObject {
                put("type", "mls_group_info")
                put("id", "mlsgi-$groupId-${System.currentTimeMillis()}")
                put("group_id", groupId)
                put("group_info", groupInfoB64)
            }.toString()
            nostrTransport.publishEncryptedEnvelope("grp-$groupId", "mlsgi-$groupId", giEnv)
        }
        return true
    }

    override suspend fun removeMlsMemberAndRotate(groupId: String, leafIndex: Int): Boolean {
        if (localSeedHex.length != 64 || groupId !in mlsActiveGroups) return false
        val rmJson = NativeCryptoBridge.mlsRemoveMember(localSeedHex, groupId, leafIndex)
        val obj = runCatching { json.parseToJsonElement(rmJson).jsonObject }.getOrNull() ?: return false
        if (obj["ok"]?.jsonPrimitive?.content != "true") return false
        val commit = obj["commit_b64"]?.jsonPrimitive?.content.orEmpty()
        if (commit.isNotBlank()) {
            val cEnv = buildJsonObject {
                put("type", "mls_commit")
                put("id", "mlsrm-$groupId-${System.currentTimeMillis()}")
                put("group_id", groupId)
                put("epoch", obj["epoch"]?.jsonPrimitive?.longOrNull ?: 0L)
                put("commit", commit)
            }.toString()
            nostrTransport.publishEncryptedEnvelope("grp-$groupId", "mlsrm-$groupId", cEnv)
        }
        return true
    }

    override suspend fun startWebRtcSession(peerKeyHex: String): Boolean {
        if (!NativeCryptoBridge.isNativeActive) return false
        val offer = NativeCryptoBridge.webrtcCreateOffer(peerKeyHex, directTcp.localLanIp)
        if (offer.isBlank()) return false
        val extAddr = _snapshot.value.externalAddress
        val candidate = if (extAddr.contains(':')) {
            val h = extAddr.substringBefore(':')
            val p = extAddr.substringAfter(':')
            "candidate:1 1 udp 1686052607 $h $p typ srflx"
        } else {
            ""
        }
        val env = buildJsonObject {
            put("type", "webrtc_offer")
            put("id", "rtco-${System.currentTimeMillis()}")
            put("from", localProfile?.publicKeyHex.orEmpty())
            put("sdp", offer)
            if (candidate.isNotBlank()) put("candidate", candidate)
        }.toString()
        val lan = peerLanEndpoints[peerKeyHex]
        val lanOk = if (lan != null) directTcp.sendEnvelope(lan.first, lan.second, env) else false
        val relayOk = forcedTransport != ForcedTransportMode.LOCAL_ONLY &&
            nostrTransport.publishEncryptedEnvelope("dm-${peerKeyHex.take(16)}", "rtco-${peerKeyHex.take(8)}", env)
        return lanOk || relayOk
    }

    private fun refreshMailboxSubscriptions() {
        if (localSeedHex.length != 64) return
        val hour = System.currentTimeMillis() / 1000L / 3600L
        peerX25519.values.toList().take(20).forEach { xPub ->
            val shared = NativeCryptoBridge.deriveSharedSecretHex(localSeedHex, xPub)
            if (shared.length == 64) {
                for (h in (hour - 1)..(hour + 1)) {
                    val t = NativeCryptoBridge.derivePrivateMailboxTopicHex(shared, h)
                    if (t.length >= 16) nostrTransport.addInboxTopic("mbx-${t.take(16)}")
                }
            }
        }
    }

    private fun selfSyncTopic(ed25519Hex: String): String = "sync-${ed25519Hex.take(16)}"

    private fun selfSyncKeyHex(): String {
        val d = MessageDigest.getInstance("SHA-256").digest("wc-self-sync-v1:$localSeedHex".toByteArray())
        return d.joinToString("") { "%02x".format(it) }
    }

    override suspend fun subscribeGroupTopic(groupId: String, groupKeyHex: String) {
        if (context == null) return
        groupKeys[groupId] = groupKeyHex
        nostrTransport.addInboxTopic("grp-$groupId")
        ntfyTransport.restartStream()
    }

    override suspend fun registerPeerContact(
        peerKeyHex: String,
        x25519PubHex: String,
        displayName: String,
        lanHost: String?,
        lanPort: Int?,
    ) {
        if (context == null) return
        peerX25519[peerKeyHex] = x25519PubHex
        if (!lanHost.isNullOrBlank() && lanPort != null) {
            peerLanEndpoints[peerKeyHex] = lanHost to lanPort
        }
        onPeerContactLearned?.invoke(peerKeyHex, x25519PubHex, displayName, lanHost, lanPort)
        refreshMailboxSubscriptions()
        if (!lanHost.isNullOrBlank() && lanPort != null) {
            val me = localProfile
            if (me != null) {
                scope.launch {
                    directTcp.sendHello(
                        host = lanHost,
                        port = lanPort,
                        ed25519Hex = me.publicKeyHex,
                        x25519Hex = me.x25519PublicKeyHex,
                        displayName = me.displayName,
                        shortFingerprint = me.shortFingerprint,
                        publicTags = localPublicTags,
                    )
                }
            }
        }
        recordDiscoveredPeer(
            PeerSummary(
                publicKeyHex = peerKeyHex,
                displayName = displayName,
                shortFingerprint = peerKeyHex.take(4).uppercase(),
                tags = emptyList(),
                coarseLocationLabel = if (!lanHost.isNullOrBlank()) "Local Wi-Fi ($lanHost)" else "Invite card",
                hopCount = if (!lanHost.isNullOrBlank()) 1 else 3,
                isNearbyRadio = !lanHost.isNullOrBlank(),
                isContact = true,
                lastSeenEpochSec = System.currentTimeMillis() / 1000L,
            ),
        )
    }

    override suspend fun refreshPermissionsAndTransports() {
        val ctx = context ?: return
        _snapshot.update { it.copy(missingPermissions = runCatching { missingConnectivityLabels(ctx) }.getOrDefault(emptyList())) }
        runCatching { startBleIfAllowed() }
        runCatching { startWifiAwareAndDirect(ctx) }
        val listenPort = directTcp.listeningPort.takeIf { it > 0 } ?: 4001
        if (listenPort > 0) runCatching { mdnsBridge?.start(listenPort) }
        runCatching { refreshReachability() }
    }

    private fun startBleIfAllowed() {
        val ble = bleAdapter ?: return
        if (_snapshot.value.meshMode == MeshMode.OFF || ghostModeActive) {
            ble.stop()
            gattChannel?.stopServer()
            updateTransport("ble_mesh", false, 0, if (ghostModeActive) "Paused (Ghost mode)" else "Paused (Off)")
            return
        }
        if (!ble.hasBlePermissions()) {
            updateTransport("ble_mesh", false, 0, "Needs Bluetooth permission")
            return
        }
        if (!ble.isBluetoothEnabled()) {
            updateTransport("ble_mesh", false, 0, "Bluetooth is turned off")
            return
        }
        val gattOk = gattChannel?.startServer() == true
        val scanOk = ble.startForegroundScan { _, _, _ ->
            val count = bleBeaconCount.incrementAndGet()
            updateTransport("ble_mesh", true, 0, "Scanning · $count beacons")
        }
        val slot = System.currentTimeMillis() / 1000L / 900L
        val beaconHex = NativeCryptoBridge.buildBleBeaconHex(localSeedHex.ifBlank { "00".repeat(32) }, slot)
        val beaconBytes = beaconHex.chunked(2).mapNotNull { it.toIntOrNull(16)?.toByte() }.toByteArray()
        val advOk = ble.advertiseRotatingBeacon(beaconBytes)
        ble.startBackgroundFilteredScan()
        val note = when {
            scanOk && advOk && gattOk -> "Active · scanning & sharing"
            scanOk && advOk -> "Scanning & advertising"
            scanOk -> "Scanning nearby"
            advOk -> "Advertising"
            else -> "Radio unavailable"
        }
        updateTransport("ble_mesh", scanOk || advOk, 0, note)
    }

    private fun buildLocalGattHello(): ByteArray {
        val me = localProfile ?: return ByteArray(0)
        return InviteCodec.encodeContactCard(
            ed25519Hex = me.publicKeyHex,
            x25519Hex = me.x25519PublicKeyHex,
            displayName = me.displayName,
            lanHost = directTcp.localLanIp.ifBlank { null },
            lanPort = directTcp.listeningPort.takeIf { it > 0 },
        ).toByteArray(Charsets.UTF_8)
    }

    private fun handleIncomingGattBundle(bytes: ByteArray, fromAddr: String) {
        val text = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull() ?: return
        when (val parsed = InviteCodec.parse(text)) {
            is ParsedInvite.ContactCard -> {
                peerX25519[parsed.ed25519Hex] = parsed.x25519Hex
                if (!parsed.lanHost.isNullOrBlank() && parsed.lanPort != null) {
                    peerLanEndpoints[parsed.ed25519Hex] = parsed.lanHost to parsed.lanPort
                }
                recordDiscoveredPeer(
                    PeerSummary(
                        publicKeyHex = parsed.ed25519Hex,
                        displayName = parsed.displayName,
                        shortFingerprint = parsed.ed25519Hex.take(4).uppercase(),
                        tags = emptyList(),
                        coarseLocationLabel = "Nearby Bluetooth ($fromAddr)",
                        hopCount = 1,
                        isNearbyRadio = true,
                        lastSeenEpochSec = System.currentTimeMillis() / 1000L,
                    ),
                )
            }

            else -> if (text.startsWith("{")) {
                handleIncomingEnvelope(text, "Nearby Bluetooth")
                bundlePool.addBundle("gatt-${text.hashCode()}", "mesh-relay", bytes, hopLimit = 2)
                updateCounters()
                scope.launch { bridgeBlePoolToInternet() }
            }
        }
    }

    private suspend fun bridgeBlePoolToInternet() {
        if (forcedTransport == ForcedTransportMode.LOCAL_ONLY || ghostModeActive) return
        val pending = bundlePool.drainForRelay(3)
        for (b in pending) {
            if (b.payloadBytes.size > 16_384) continue
            val text = String(b.payloadBytes, Charsets.UTF_8)
            if (!text.startsWith("{")) continue
            val sent = nostrTransport.publishEncryptedEnvelope(b.topic, b.id, text) ||
                ntfyTransport.publishBlob(activeInstances, b.topic, text).first
            if (sent) bundlePool.decrementHop(b.id)
        }
        updateCounters()
    }

    private fun recomputeDutyCycleAndBattery() {
        val ctx = context ?: return
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 } ?: 75
        val statusIntent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val charging = statusIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1).let {
            it == BatteryManager.BATTERY_STATUS_CHARGING || it == BatteryManager.BATTERY_STATUS_FULL
        }
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val screenOn = pm?.isInteractive ?: true
        val saver = pm?.isPowerSaveMode ?: false
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val unmeteredWifi = cm?.isActiveNetworkMetered == false
        val modeIdx = when (_snapshot.value.meshMode) {
            MeshMode.OFF -> 0
            MeshMode.MINIMAL -> 1
            MeshMode.DEFAULT -> 2
            MeshMode.MESH_PLUS -> 3
        }
        val plan = NativeCryptoBridge.computeMeshDutyCycle(
            modeIndex = modeIdx,
            screenOn = screenOn,
            charging = charging,
            onUnmeteredWifi = unmeteredWifi,
            batteryPct = pct,
            batterySaver = saver,
            movingRecently = movingRecently,
            neighborCount = _snapshot.value.nearbyPeers,
        )
        _snapshot.update { it.copy(meshBatteryEstimatePct = plan.estBatteryPctPerDay) }
        movingRecently = false
    }

    override suspend fun setMeshMode(mode: MeshMode) {
        val ctx = context ?: run {
            fallback.setMeshMode(mode)
            return
        }
        _snapshot.update { it.copy(meshMode = mode) }
        if (mode == MeshMode.MESH_PLUS) {
            runCatching { MeshPlusForegroundService.start(ctx, "Mesh Plus active") }
        } else if (_snapshot.value.nodeTier == NodeTier.HELPER) {
            runCatching { MeshPlusForegroundService.stop(ctx) }
        }
        runCatching { startBleIfAllowed() }
        runCatching { recomputeDutyCycleAndBattery() }
        recomputePlainStatus()
    }

    override suspend fun requestFullNodeUpgrade(): Boolean {
        val ctx = context ?: return fallback.requestFullNodeUpgrade()
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm?.isActiveNetworkMetered == true && !allowMobileFullNode) {
            return false
        }
        val eligible = _snapshot.value.reachability.canBeFullNode
        if (eligible) {
            val port = directTcp.listeningPort.takeIf { it > 0 } ?: 4001
            val ext = NativeCryptoBridge.tryUpnpMapBlocking(port, 3600)
            _snapshot.update {
                it.copy(
                    nodeTier = NodeTier.FULL_NODE,
                    externalAddress = ext.ifBlank { it.externalAddress },
                )
            }
            runCatching { MeshPlusForegroundService.start(ctx, "Full node active on Wi-Fi") }
            recomputePlainStatus()
        }
        return eligible
    }

    override suspend fun downgradeToHelper() {
        val ctx = context ?: run {
            fallback.downgradeToHelper()
            return
        }
        val port = directTcp.listeningPort.takeIf { it > 0 } ?: 4001
        NativeCryptoBridge.tryUpnpUnmapBlocking(port)
        _snapshot.update { it.copy(nodeTier = NodeTier.HELPER) }
        if (_snapshot.value.meshMode != MeshMode.MESH_PLUS) {
            runCatching { MeshPlusForegroundService.stop(ctx) }
        }
        recomputePlainStatus()
    }

    override suspend fun setForcedTransport(mode: ForcedTransportMode) {
        forcedTransport = mode
        val useDoh = mode == ForcedTransportMode.NTFY_DOH || maxResistanceEnabled
        val useTor = mode == ForcedTransportMode.TOR_SOCKS5
        val extTor = isLocalTorReachable()
        nostrTransport.configureRouting(doh = useDoh, tor = useTor && extTor)
        ntfyTransport.configureRouting(doh = useDoh, tor = useTor && extTor, embeddedTor = useTor && !extTor)
        _snapshot.update { it.copy(forcedTransport = mode) }
        if (useTor) {
            context?.let { ensureEmbeddedPrivacyRouters(it) }
        } else if (!maxResistanceEnabled) {
            NativeCryptoBridge.torStopEmbedded()
            NativeCryptoBridge.i2pStopEmbedded()
            updateTransport("tor", false, 0, "Standby (on-demand)")
        }
        if (mode == ForcedTransportMode.LOCAL_ONLY) {
            nostrTransport.stop()
            NativeCryptoBridge.libp2pStop()
            listOf("nostr", "ntfy", "mqtt", "dht", "bt_tracker", "yggdrasil", "libp2p").forEach {
                updateTransport(it, false, 0, "Paused (Local only)")
            }
        } else if (context != null && StunReachabilityProber.hasActiveInternet(context)) {
            nostrTransport.start(activeInstances)
            probeSecondaryTransports()
            pollInternetMailboxes()
        }
        recomputePlainStatus()
    }

    override suspend fun refreshReachability() {
        val ctx = context ?: run {
            fallback.refreshReachability()
            return
        }
        if (!reachabilityInFlight.compareAndSet(false, true)) return
        lastReachabilityMs.set(System.currentTimeMillis())
        try {
            if (activeInstances.isEmpty()) {
                activeInstances = BundledInstancesLoader.loadFromAssets(ctx)
                syncInstancesToRustPool(activeInstances)
            }
            _snapshot.update { it.copy(missingPermissions = runCatching { missingConnectivityLabels(ctx) }.getOrDefault(emptyList())) }
            val result = StunReachabilityProber.probe(ctx, activeInstances)

            // Attempt genuine dial-back checks via any paired nodes.
            var dialbackHits = 0
            val extHost = result.externalAddress.substringBefore(':')
            val myPort = directTcp.listeningPort.takeIf { it > 0 } ?: 4001
            if (extHost.isNotBlank() && pairedNodeEndpoints.isNotEmpty()) {
                pairedNodeEndpoints.values.take(2).forEach { (h, p) ->
                    if (directTcp.checkDialback(h, p, extHost, myPort)) dialbackHits += 1
                }
            }
            val finalReach = if (dialbackHits >= 2) ReachabilityClass.PUBLIC_IPV4 else result.reachability

            updateTransport("stun", result.working, result.medianLatencyMs, result.statusNote)
            if (result.working) {
                dnsFailures.set(0)
                tlsResets.set(0)
                tcpDrops.set(0)
            }
            _snapshot.update {
                it.copy(
                    isOnline = result.online,
                    reachability = finalReach,
                    externalAddress = result.externalAddress,
                    gatewayIp = result.gatewayIp,
                    plainStatusSentence = result.summary,
                )
            }
            // Automatically pause Android Full Node on cellular unless opted in.
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (_snapshot.value.nodeTier == NodeTier.FULL_NODE && cm?.isActiveNetworkMetered == true && !allowMobileFullNode) {
                downgradeToHelper()
            }

            if (result.online && forcedTransport != ForcedTransportMode.LOCAL_ONLY) {
                nostrTransport.updatePool(activeInstances)
                probeSecondaryTransports()
                pollInternetMailboxes()
                pollPairedNodeHealth()
                updateEscalation(allEgressDead = false)
            } else {
                nostrTransport.stop()
                val reason = if (forcedTransport == ForcedTransportMode.LOCAL_ONLY) "Paused (Local only)" else "Offline"
                listOf("nostr", "dht", "bt_tracker", "ntfy", "mqtt", "yggdrasil").forEach { updateTransport(it, false, 0, reason) }
                updateEscalation(allEgressDead = !result.online)
            }
            recomputePlainStatus()
        } finally {
            reachabilityInFlight.set(false)
        }
    }

    private fun updateEscalation(allEgressDead: Boolean) {
        val ctx = context ?: return
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val metered = cm?.isActiveNetworkMetered == true
        val esc = NativeCryptoBridge.classifyAndEscalate(
            dnsMismatch = dnsFailures.get(),
            tcpSynDrop = tcpDrops.get(),
            tlsRst = tlsResets.get(),
            udpDropTcpOk = 0,
            throughputCliff = false,
            allEgressDead = allEgressDead,
            isHelperMobile = metered && _snapshot.value.nodeTier == NodeTier.HELPER,
            activeOrChargingWifi = !metered,
            maxResistance = maxResistanceEnabled,
        )
        _snapshot.update {
            it.copy(escalationStage = esc.stage, blockingSummary = esc.blockingClass)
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
    ): ChatMessage {
        if (context == null) {
            return fallback.sendEncryptedMessage(
                threadId,
                targetKeyOrGroupId,
                isGroup,
                groupKeyHex,
                senderKeyHex,
                senderName,
                body,
                sequenceNumber,
                messageIdOverride,
            )
        }
        val msgId = messageIdOverride?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val nowSec = System.currentTimeMillis() / 1000L
        val hour = nowSec / 3600L
        val me = localProfile
        val sharedKey = if (isGroup && !groupKeyHex.isNullOrBlank()) {
            groupKeyHex
        } else {
            val peerX = peerX25519[targetKeyOrGroupId] ?: targetKeyOrGroupId
            NativeCryptoBridge.deriveSharedSecretHex(localSeedHex, peerX)
        }

        val dmTopic = if (isGroup) "grp-$targetKeyOrGroupId" else "dm-${targetKeyOrGroupId.take(16)}"
        val mbxTopic = if (!isGroup && sharedKey.length == 64) {
            NativeCryptoBridge.derivePrivateMailboxTopicHex(sharedKey, hour)
                .takeIf { it.length >= 16 }
                ?.let { "mbx-${it.take(16)}" }
        } else {
            null
        }
        val useMls = isGroup && targetKeyOrGroupId in mlsActiveGroups &&
            (mlsGroupMemberCounts[targetKeyOrGroupId] ?: 1) >= 2 && NativeCryptoBridge.isNativeActive
        val envelope = when {
            useMls -> {
                val mlsCt = NativeCryptoBridge.mlsEncryptMessage(localSeedHex, targetKeyOrGroupId, body)
                if (mlsCt.isNotBlank()) {
                    buildJsonObject {
                        put("type", "mls_msg")
                        put("id", msgId)
                        put("group_id", targetKeyOrGroupId)
                        put("sender", senderKeyHex)
                        put("senderName", senderName)
                        put("seq", sequenceNumber)
                        put("ts", nowSec)
                        put("mls", mlsCt)
                    }.toString()
                } else {
                    buildFallbackBoxEnvelope(msgId, threadId, true, targetKeyOrGroupId, sharedKey, senderKeyHex, me, senderName, body, sequenceNumber, nowSec)
                }
            }

            !isGroup && sharedKey.length == 64 && NativeCryptoBridge.isNativeActive -> {
                buildSealedV2Envelope(
                    msgId,
                    targetKeyOrGroupId,
                    sharedKey,
                    senderKeyHex,
                    me,
                    senderName,
                    body,
                    sequenceNumber,
                    nowSec,
                ).ifBlank {
                    buildFallbackBoxEnvelope(msgId, threadId, false, targetKeyOrGroupId, sharedKey, senderKeyHex, me, senderName, body, sequenceNumber, nowSec)
                }
            }

            else -> buildFallbackBoxEnvelope(msgId, threadId, isGroup, targetKeyOrGroupId, sharedKey, senderKeyHex, me, senderName, body, sequenceNumber, nowSec)
        }

        // Never enqueue blank envelopes (prevents stuck QUEUED messages when native core / key is missing).
        if (envelope.isBlank()) {
            return ChatMessage(
                id = msgId,
                threadId = threadId,
                senderKeyHex = senderKeyHex,
                senderName = senderName,
                body = body,
                sequenceNumber = sequenceNumber,
                isOutgoing = true,
                deliveryState = DeliveryState.FAILED,
                transportLabel = if (!NativeCryptoBridge.isNativeActive) "Needs native core" else "Missing encryption key",
                mailboxCopies = 0,
                createdAtEpochSec = nowSec,
            )
        }

        // Persist in Room SQLCipher outbox BEFORE any network I/O so messages survive crashes/reboots.
        val queuedItem = QueuedOutboxItem(msgId, threadId, targetKeyOrGroupId, isGroup, dmTopic, envelope, 0, nowSec + 15L)
        outboxQueue[msgId] = queuedItem
        runCatching {
            outboxDao?.upsert(
                OutboxEntity(
                    messageId = msgId,
                    threadId = threadId,
                    targetKeyOrGroupId = targetKeyOrGroupId,
                    isGroup = isGroup,
                    topic = dmTopic,
                    envelopeJson = envelope,
                    attempts = 0,
                    nextRetryEpochSec = nowSec + 15L,
                    expiresEpochSec = queuedItem.expiresEpochSec,
                    createdEpochSec = nowSec,
                ),
            )
        }

        var deliveryState = DeliveryState.QUEUED
        var label = "Outbox"
        var copies = 0
        val sendStartNs = System.nanoTime()

        if (isGroup) NativeCryptoBridge.libp2pKadGet("wc/mls/$targetKeyOrGroupId")
        val lan = if (!isGroup) peerLanEndpoints[targetKeyOrGroupId] else null

        val (lanSent, rtcSent, lpSent, rnsSent, loraSent, relaySent, ntfySent, nodeSent) = coroutineScope {
            val lanDef = async { if (lan != null) directTcp.sendEnvelope(lan.first, lan.second, envelope) else false }
            val rtcDef = async { if (!isGroup) NativeCryptoBridge.webrtcSendText(targetKeyOrGroupId, envelope) else false }
            val lpDef = async { NativeCryptoBridge.libp2pPublish("whinechat/v1/mesh", envelope) }
            val rnsDef = async {
                val rnsChunks = EnvelopeChunker.chunk(envelope, msgId, 420)
                rnsChunks.isNotEmpty() && rnsChunks.all { chunkBytes ->
                    val chunkHex = chunkBytes.joinToString("") { "%02x".format(it) }
                    NativeCryptoBridge.reticulumSendHex(dmTopic, chunkHex, "")
                }
            }
            val loraDef = async {
                if (LoraMeshtasticAdapter.detectUsbRadio(context).hasPermission) {
                    val loraChunks = EnvelopeChunker.chunk(envelope, msgId, 210)
                    loraChunks.isNotEmpty() && loraChunks.all { chunkBytes ->
                        LoraMeshtasticAdapter.sendViaUsbSerial(context, chunkBytes)
                    }
                } else {
                    false
                }
            }
            val relayDef = async {
                if (forcedTransport != ForcedTransportMode.LOCAL_ONLY && forcedTransport != ForcedTransportMode.NTFY_DOH) {
                    nostrTransport.publishEncryptedEnvelope(dmTopic, msgId, envelope, extraTopics = listOfNotNull(mbxTopic))
                } else {
                    false
                }
            }
            val ntfyDef = async {
                val shouldPublishNtfy = envelope.length <= 4096 ||
                    forcedTransport == ForcedTransportMode.NTFY_DOH ||
                    forcedTransport == ForcedTransportMode.TOR_SOCKS5
                if (forcedTransport != ForcedTransportMode.LOCAL_ONLY && shouldPublishNtfy) {
                    val (ok, base) = ntfyTransport.publishBlob(activeInstances, dmTopic, envelope)
                    updateTransport("ntfy", ok, 0, if (ok) "Active ($base)" else base)
                    ok
                } else {
                    false
                }
            }
            val nodeDef = async {
                if (forcedTransport != ForcedTransportMode.LOCAL_ONLY && pairedNodeEndpoints.isNotEmpty()) {
                    var okAny = false
                    pairedNodeEndpoints.values.forEach { (host, port) ->
                        val putReq = buildJsonObject {
                            put("op", "mailbox_put")
                            put("topic", dmTopic)
                            put("payload", envelope)
                            put("ttl_sec", 604_800)
                        }.toString()
                        val wtResp = NativeCryptoBridge.webtransportRpcBlocking("https://$host:${port + 2}", putReq)
                        if (wtResp.contains("\"ok\":true")) {
                            okAny = true
                            updateTransport("webtransport", true, 0, "Synced HTTP/3 node")
                        } else if (directTcp.putMailboxOnNode(host, port, dmTopic, envelope)) {
                            okAny = true
                        }
                    }
                    okAny
                } else {
                    false
                }
            }
            SendFanoutResult(
                lanDef.await(),
                rtcDef.await(),
                lpDef.await(),
                rnsDef.await(),
                loraDef.await(),
                relayDef.await(),
                ntfyDef.await(),
                nodeDef.await(),
            )
        }

        if (lanSent) copies += 1
        if (rtcSent) copies += 1
        if (lpSent) copies += 1
        if (rnsSent) copies += 1
        if (loraSent) {
            copies += 1
            updateTransport("lora", true, 0, "Sent via USB LoRa")
        }
        if (relaySent) copies += 1
        if (ntfySent) copies += 1
        if (nodeSent) copies += 1

        // Offload heavy replication (BLE bundle chunking, MQTT fallback, DNS TXT, RS(3,2) shards) so UI returns fast.
        scope.launch {
            runCatching {
                val bleChunks = EnvelopeChunker.chunk(envelope, msgId, 480)
                if (bleChunks.isNotEmpty()) {
                    bleChunks.forEachIndexed { idx, chunkBytes ->
                        bundlePool.addBundle("$msgId-b$idx", dmTopic, chunkBytes, hopLimit = 3)
                    }
                } else {
                    bundlePool.addBundle(msgId, dmTopic, envelope.toByteArray(Charsets.UTF_8), hopLimit = 3)
                }
                if (forcedTransport != ForcedTransportMode.LOCAL_ONLY) {
                    var mqttOk = false
                    if (!relaySent && !ntfySent && forcedTransport == ForcedTransportMode.AUTO) {
                        val (ok, broker) = MqttCarrierTransport.publishOnce(activeInstances, dmTopic, envelope, msgId)
                        mqttOk = ok
                        updateTransport("mqtt", ok, 0, if (ok) "Active ($broker)" else broker)
                        if (ok) {
                            _delivery.tryEmit(DeliveryUpdate(msgId, DeliveryState.HANDED_TO_NETWORK, copies + 1, "Message broker"))
                        }
                    }
                    if (!relaySent && !ntfySent && !mqttOk && !nodeSent && _snapshot.value.escalationStage >= 5) {
                        val dnsDomain = activeInstances.firstOrNull { it.enabled && it.kind == "dns_txt" }?.address?.trim().orEmpty()
                        if (dnsDomain.isNotBlank()) {
                            val pointer = "$msgId:${dmTopic.take(12)}".toByteArray(Charsets.UTF_8)
                            val dnsOk = DnsTxtTunnelTransport.sendSmallPointer(pointer, dnsDomain)
                            updateTransport("dns_txt", dnsOk, 0, if (dnsOk) "Emergency pointer sent" else "Resolver unreachable")
                        } else {
                            updateTransport("dns_txt", false, 0, "Needs configured DNS domain")
                        }
                    }
                    if (envelope.length > 512 && NativeCryptoBridge.isNativeActive) {
                        val rawB64 = Base64.getEncoder().encodeToString(envelope.toByteArray(Charsets.UTF_8))
                        val rsBundle = NativeCryptoBridge.erasureEncodeBase64(rawB64, 3, 2)
                        if (rsBundle != null && rsBundle.shardsJson != "[]") {
                            val shards = json.parseToJsonElement(rsBundle.shardsJson).jsonArray
                            shards.forEachIndexed { idx, shEl ->
                                val shardEnv = buildJsonObject {
                                    put("type", "rs_shard")
                                    put("id", "$msgId-s$idx")
                                    put("msg_id", msgId)
                                    put("slen", rsBundle.shardLen)
                                    put("olen", rsBundle.originalLen)
                                    put("shard", shEl.toString())
                                }.toString()
                                if (idx % 2 == 0) {
                                    ntfyTransport.publishBlob(activeInstances, dmTopic, shardEnv)
                                } else {
                                    MqttCarrierTransport.publishOnce(activeInstances, dmTopic, shardEnv, "$msgId-s$idx")
                                }
                            }
                        }
                    }
                }
                updateCounters()
            }
        }

        val elapsedMs = ((System.nanoTime() - sendStartNs) / 1_000_000L).toInt().coerceAtLeast(1)
        when {
            lanSent -> {
                deliveryState = DeliveryState.HANDED_TO_NETWORK
                label = "Direct local · ${elapsedMs}ms"
            }

            rtcSent -> {
                deliveryState = DeliveryState.HANDED_TO_NETWORK
                label = "Direct stream · ${elapsedMs}ms"
            }

            lpSent -> {
                deliveryState = DeliveryState.HANDED_TO_NETWORK
                label = "Peer overlay · ${elapsedMs}ms"
            }

            loraSent -> {
                deliveryState = DeliveryState.HANDED_TO_NETWORK
                label = "LoRa radio · ${elapsedMs}ms"
            }

            relaySent && ntfySent -> {
                deliveryState = DeliveryState.STORED_IN_MAILBOX
                label = "Bridge + Dropbox · ${elapsedMs}ms"
            }

            relaySent -> {
                deliveryState = DeliveryState.STORED_IN_MAILBOX
                label = if (forcedTransport == ForcedTransportMode.TOR_SOCKS5) "Internet (Tor) · ${elapsedMs}ms" else "Internet bridge · ${elapsedMs}ms"
            }

            ntfySent -> {
                deliveryState = DeliveryState.STORED_IN_MAILBOX
                label = if (forcedTransport == ForcedTransportMode.TOR_SOCKS5) "Dropbox (Tor) · ${elapsedMs}ms" else "Encrypted dropbox · ${elapsedMs}ms"
            }

            nodeSent -> {
                deliveryState = DeliveryState.STORED_IN_MAILBOX
                label = "Personal node · ${elapsedMs}ms"
            }

            else -> {
                tcpDrops.incrementAndGet()
                OutboxRetryWorker.enqueueImmediate(context)
            }
        }
        pushLiveEvent("Sent via $label", "message")
        updateCounters()

        return ChatMessage(
            id = msgId,
            threadId = threadId,
            senderKeyHex = senderKeyHex,
            senderName = senderName,
            body = body,
            sequenceNumber = sequenceNumber,
            isOutgoing = true,
            deliveryState = deliveryState,
            transportLabel = label,
            mailboxCopies = copies,
            createdAtEpochSec = nowSec,
        )
    }

    private fun buildSealedV2Envelope(
        msgId: String,
        targetKey: String,
        sharedKey: String,
        senderKeyHex: String,
        me: IdentityProfile?,
        senderName: String,
        body: String,
        sequenceNumber: Long,
        nowSec: Long,
    ): String {
        val peerX = peerX25519[targetKey] ?: targetKey
        val existingSess = ratchetSessions[targetKey]
            ?: NativeCryptoBridge.ratchetInitAliceJson(sharedKey, peerX)
        val step = if (existingSess.isNotBlank()) {
            NativeCryptoBridge.ratchetEncryptJson(existingSess, body, msgId)
        } else {
            null
        } ?: return ""
        if (step.payloadJson.isBlank()) return ""
        ratchetSessions[targetKey] = step.sessionJson
        onRatchetSessionChanged?.invoke(targetKey, step.sessionJson)

        val eph = NativeCryptoBridge.deriveIdentityFromSeed("") ?: return ""
        val outerKey = NativeCryptoBridge.deriveSharedSecretHex(eph.seedHex, peerX)
        if (outerKey.length != 64) return ""
        val innerJson = buildJsonObject {
            put("sender", senderKeyHex)
            put("senderX", me?.x25519PublicKeyHex.orEmpty())
            put("senderName", senderName)
            put("seq", sequenceNumber)
            put("ts", nowSec)
            put("ratchet", step.payloadJson)
        }.toString()
        val outerBlob = NativeCryptoBridge.encryptBoxBase64(outerKey, innerJson, msgId)
        if (outerBlob.isBlank()) return ""
        return buildJsonObject {
            put("type", "sealed_v2")
            put("id", msgId)
            put("eph", eph.x25519PubHex)
            put("blob", outerBlob)
        }.toString()
    }

    private fun buildFallbackBoxEnvelope(
        msgId: String,
        threadId: String,
        isGroup: Boolean,
        targetKeyOrGroupId: String,
        sharedKey: String,
        senderKeyHex: String,
        me: IdentityProfile?,
        senderName: String,
        body: String,
        sequenceNumber: Long,
        nowSec: Long,
    ): String {
        val ct = if (sharedKey.length == 64) NativeCryptoBridge.encryptBoxBase64(sharedKey, body, msgId) else ""
        if (ct.isBlank()) return ""
        return buildJsonObject {
            put("type", "msg")
            put("id", msgId)
            put("thread", threadId)
            put("group", isGroup)
            put("target", targetKeyOrGroupId)
            put("sender", senderKeyHex)
            put("senderX", me?.x25519PublicKeyHex.orEmpty())
            put("senderName", senderName)
            put("seq", sequenceNumber)
            put("ts", nowSec)
            put("ct", ct)
        }.toString()
    }

    private fun markDeliveredAndRemoveOutbox(msgId: String, transportLabel: String) {
        outboxQueue.remove(msgId)
        scope.launch { runCatching { outboxDao?.delete(msgId) } }
        _delivery.tryEmit(DeliveryUpdate(msgId, DeliveryState.DELIVERED, 1, transportLabel))
        pushLiveEvent("Delivered message via $transportLabel", "message")
        updateCounters()
    }

    override suspend fun triggerImmediateOutboxRetry(): Int {
        val now = System.currentTimeMillis() / 1000L
        var remaining = 0
        outboxQueue.values.toList().forEach { item ->
            if (item.envelopeJson.isBlank() || item.expiresEpochSec <= now) {
                outboxQueue.remove(item.msgId)
                runCatching { outboxDao?.delete(item.msgId) }
                return@forEach
            }
            if (item.nextRetryEpochSec > now) {
                remaining += 1
                return@forEach
            }
            val relayOk = forcedTransport != ForcedTransportMode.LOCAL_ONLY &&
                nostrTransport.publishEncryptedEnvelope(item.topic, item.msgId, item.envelopeJson)
            val ntfyOk = if (!relayOk && forcedTransport != ForcedTransportMode.LOCAL_ONLY) {
                ntfyTransport.publishBlob(activeInstances, item.topic, item.envelopeJson).first
            } else {
                false
            }
            val nodeOk = pairedNodeEndpoints.values.any { (h, p) ->
                directTcp.putMailboxOnNode(h, p, item.topic, item.envelopeJson)
            }
            if (relayOk || ntfyOk || nodeOk) {
                _delivery.tryEmit(
                    DeliveryUpdate(
                        item.msgId,
                        DeliveryState.STORED_IN_MAILBOX,
                        1,
                        when {
                            relayOk -> "Internet bridge"
                            ntfyOk -> "Encrypted dropbox"
                            else -> "Personal node"
                        },
                    ),
                )
            }
            item.attempts += 1
            val backoff = (15L shl item.attempts.coerceAtMost(6)).coerceAtMost(900L)
            item.nextRetryEpochSec = now + backoff + (0..7).random()
            runCatching { outboxDao?.updateRetry(item.msgId, item.attempts, item.nextRetryEpochSec) }
            remaining += 1
        }
        updateCounters()
        return remaining
    }

    private suspend fun pollInternetMailboxes() {
        val me = localProfile ?: return
        if (forcedTransport == ForcedTransportMode.LOCAL_ONLY) return
        val hour = System.currentTimeMillis() / 1000L / 3600L
        val topics = mutableListOf(
            "dm-${me.publicKeyHex.take(16)}",
            selfSyncTopic(me.publicKeyHex),
        )
        groupKeys.keys.forEach { topics.add("grp-$it") }
        peerX25519.values.take(6).forEach { xPub ->
            val shared = NativeCryptoBridge.deriveSharedSecretHex(localSeedHex, xPub)
            if (shared.length == 64) {
                val mbx = NativeCryptoBridge.derivePrivateMailboxTopicHex(shared, hour)
                if (mbx.length >= 16) topics.add("mbx-${mbx.take(16)}")
            }
        }
        var anyOk = false
        val localItems = buildNegentropyItemsJson()
        val negInitHex = NativeCryptoBridge.negentropyInitiateHex(localItems)
        if (negInitHex.isNotBlank()) {
            nostrTransport.sendNegentropySync("wc-neg-sync", "dm-${me.publicKeyHex.take(16)}", negInitHex)
        }
        val since = if (ntfyInitialPollDone.compareAndSet(false, true)) "all" else "10m"
        for (t in topics.take(12)) {
            val blobs = ntfyTransport.pollTopic(activeInstances, t, since = since)
            if (blobs.isNotEmpty()) {
                anyOk = true
                blobs.forEach { handleIncomingEnvelope(it, "Encrypted dropbox") }
            }
        }
        val mqttBlobs = MqttCarrierTransport.subscribeAndPollOnce(activeInstances, topics.take(4))
        if (mqttBlobs.isNotEmpty()) {
            anyOk = true
            mqttBlobs.forEach { handleIncomingEnvelope(it, "Message broker") }
        }
        updateTransport("ntfy", anyOk || activeInstances.any { it.kind == "ntfy" }, 0, if (anyOk) "Synced mailbox" else "Ready")
        updateTransport("mqtt", mqttBlobs.isNotEmpty(), 0, if (mqttBlobs.isNotEmpty()) "Synced TLS broker" else "Standby")
    }

    override suspend fun syncNodeMailboxes(): Int {
        val me = localProfile ?: return 0
        val topics = buildList {
            add("dm-${me.publicKeyHex.take(16)}")
            add(selfSyncTopic(me.publicKeyHex))
            groupKeys.keys.forEach { add("grp-$it") }
        }
        var received = 0
        pairedNodeEndpoints.values.forEach { (host, port) ->
            topics.forEach { t ->
                directTcp.fetchMailboxFromNode(host, port, t).forEach { env ->
                    handleIncomingEnvelope(env, "Personal node")
                    received += 1
                }
            }
        }
        return received
    }

    override suspend fun pollPairedNodeHealth(): Map<String, Pair<Boolean, Int>> {
        val out = mutableMapOf<String, Pair<Boolean, Int>>()
        pairedNodeEndpoints.forEach { (code, hp) ->
            val wtResp = NativeCryptoBridge.webtransportRpcBlocking("https://${hp.first}:${hp.second + 2}", """{"op":"ping"}""")
            if (wtResp.contains("\"ok\":true")) {
                updateTransport("webtransport", true, 0, "Node HTTP/3 ready")
            }
            NativeCryptoBridge.webtransportSendDatagramBlocking("https://${hp.first}:${hp.second + 2}", """{"op":"ping"}""")
            val (ok, rtt, blobs) = directTcp.pingNode(hp.first, hp.second)
            out[code] = ok to rtt
            onNodeHealthUpdated?.invoke(code, ok, rtt, blobs)
        }
        return out
    }

    override suspend fun publishDeviceSync(syncJson: String): Boolean {
        val me = localProfile ?: return false
        val key = selfSyncKeyHex()
        val ct = NativeCryptoBridge.encryptBoxBase64(key, syncJson, "device-sync")
        if (ct.isBlank()) return false
        val env = buildJsonObject {
            put("type", "device_sync")
            put("id", "sync-${System.currentTimeMillis()}")
            put("owner", me.publicKeyHex)
            put("ct", ct)
        }.toString()
        val topic = selfSyncTopic(me.publicKeyHex)
        val nostrOk = forcedTransport != ForcedTransportMode.LOCAL_ONLY &&
            nostrTransport.publishEncryptedEnvelope(topic, "sync-${System.currentTimeMillis()}", env)
        val ntfyOk = forcedTransport != ForcedTransportMode.LOCAL_ONLY &&
            ntfyTransport.publishBlob(activeInstances, topic, env).first
        return nostrOk || ntfyOk
    }

    override suspend fun sendGroupRekey(groupId: String, newGroupKeyHex: String, memberPubKeys: List<String>): Boolean {
        groupKeys[groupId] = newGroupKeyHex
        val me = localProfile ?: return false
        var sentAny = false
        for (pk in memberPubKeys) {
            val shared = peerX25519[pk]?.let { NativeCryptoBridge.deriveSharedSecretHex(localSeedHex, it) }.orEmpty()
            if (shared.length != 64) continue
            val ct = NativeCryptoBridge.encryptBoxBase64(shared, newGroupKeyHex, "rekey:$groupId")
            val env = buildJsonObject {
                put("type", "group_rekey")
                put("id", "rk-$groupId-${System.currentTimeMillis()}")
                put("group_id", groupId)
                put("sender", me.publicKeyHex)
                put("ct", ct)
            }.toString()
            if (nostrTransport.publishEncryptedEnvelope("dm-${pk.take(16)}", "rk-$groupId", env) ||
                ntfyTransport.publishBlob(activeInstances, "dm-${pk.take(16)}", env).first
            ) {
                sentAny = true
            }
        }
        return sentAny
    }

    override suspend fun importOfflineBundle(bundleText: String): Int {
        var count = 0
        bundleText.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
            when {
                line.startsWith("wccbor:") -> {
                    val b64 = line.removePrefix("wccbor:")
                    val body = NativeCryptoBridge.verifySignedCborRecordBase64(b64, minPowBits = 4, decompressPublic = true)
                    if (body.isNotBlank()) {
                        count += importOfflineBundle(body)
                    }
                }

                line.startsWith("{") -> {
                    handleIncomingEnvelope(line, "Offline bundle")
                    count += 1
                }

                line.startsWith("whinechat://") -> {
                    val parsed = InviteCodec.parse(line)
                    if (parsed is ParsedInvite.ContactCard) {
                        registerPeerContact(parsed.ed25519Hex, parsed.x25519Hex, parsed.displayName, parsed.lanHost, parsed.lanPort)
                        count += 1
                    }
                }
            }
        }
        return count
    }

    override suspend fun broadcastRevocation(revokedPubKeyHex: String, reason: String): Boolean {
        val me = localProfile ?: return false
        val msgHex = "revoke:$revokedPubKeyHex:$reason".toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
        val sig = NativeCryptoBridge.ed25519SignHex(localSeedHex, msgHex)
        val env = buildJsonObject {
            put("type", "revocation")
            put("id", "rev-${System.currentTimeMillis()}")
            put("owner", me.publicKeyHex)
            put("revoked", revokedPubKeyHex)
            put("reason", reason)
            put("sig", sig)
        }.toString()
        val nostrOk = forcedTransport != ForcedTransportMode.LOCAL_ONLY &&
            nostrTransport.publishEncryptedEnvelope("rev-${me.publicKeyHex.take(16)}", "rev-${System.currentTimeMillis()}", env)
        val ntfyOk = forcedTransport != ForcedTransportMode.LOCAL_ONLY &&
            ntfyTransport.publishBlob(activeInstances, "rev-${me.publicKeyHex.take(16)}", env).first
        return nostrOk || ntfyOk || sig.isNotBlank()
    }

    override suspend fun playAcousticCard(): Boolean {
        val me = localProfile ?: return false
        val shortCard = "WC:${me.publicKeyHex.take(16)}:${me.shortFingerprint}:${me.displayName.take(12)}"
        return AcousticFskModem.transmit(shortCard.toByteArray(Charsets.UTF_8))
    }

    override suspend fun listenAcousticCard(): String? {
        val bytes = AcousticFskModem.listenOnce(durationMs = 5_000) ?: return null
        return runCatching { String(bytes, Charsets.UTF_8) }.getOrNull()
    }

    private fun markSeenOnce(id: String): Boolean {
        synchronized(seenOrder) {
            if (!seenMessageIds.add(id)) return false
            seenOrder.addLast(id)
            while (seenOrder.size > 4096) {
                val oldest = seenOrder.removeFirstOrNull() ?: break
                seenMessageIds.remove(oldest)
            }
            return true
        }
    }

    internal fun handleIncomingEnvelope(envelopeJson: String, transportLabel: String) {
        val obj = runCatching { json.parseToJsonElement(envelopeJson).jsonObject }.getOrNull() ?: return
        val type = obj["type"]?.jsonPrimitive?.content ?: "msg"
        val msgId = obj["id"]?.jsonPrimitive?.content ?: return
        if (!markSeenOnce(msgId)) return
        val me = localProfile ?: return

        if (type == "sealed_v2") {
            handleSealedV2Envelope(obj, msgId, me, transportLabel)
            return
        }

        if (type == "chunk") {
            chunkReassembler.acceptChunk(obj)?.let { full ->
                handleIncomingEnvelope(full, "$transportLabel (chunked)")
            }
            return
        }

        if (type == "webrtc_offer") {
            val from = obj["from"]?.jsonPrimitive?.content.orEmpty()
            val sdp = obj["sdp"]?.jsonPrimitive?.content.orEmpty()
            val candidate = obj["candidate"]?.jsonPrimitive?.content.orEmpty()
            if (from.isNotBlank() && sdp.isNotBlank()) {
                val answer = NativeCryptoBridge.webrtcAcceptOffer(from, sdp, directTcp.localLanIp)
                if (candidate.isNotBlank()) NativeCryptoBridge.webrtcAddRemoteCandidate(from, candidate)
                if (answer.isNotBlank()) {
                    val ansEnv = buildJsonObject {
                        put("type", "webrtc_answer")
                        put("id", "rtca-${System.currentTimeMillis()}")
                        put("from", me.publicKeyHex)
                        put("sdp", answer)
                    }.toString()
                    scope.launch {
                        nostrTransport.publishEncryptedEnvelope("dm-${from.take(16)}", "rtca-${from.take(8)}", ansEnv)
                    }
                }
            }
            return
        }

        if (type == "webrtc_answer") {
            val from = obj["from"]?.jsonPrimitive?.content.orEmpty()
            val sdp = obj["sdp"]?.jsonPrimitive?.content.orEmpty()
            if (from.isNotBlank() && sdp.isNotBlank()) {
                NativeCryptoBridge.webrtcAcceptAnswer(from, sdp)
            }
            return
        }

        if (type == "mls_welcome") {
            val gid = obj["group_id"]?.jsonPrimitive?.content.orEmpty()
            val welcome = obj["welcome"]?.jsonPrimitive?.content.orEmpty()
            if (gid.isNotBlank() && welcome.isNotBlank() && localSeedHex.length == 64) {
                if (NativeCryptoBridge.mlsJoinWelcome(localSeedHex, gid, welcome) >= 0L) {
                    mlsActiveGroups.add(gid)
                }
            }
            return
        }

        if (type == "mls_group_info") {
            val gid = obj["group_id"]?.jsonPrimitive?.content.orEmpty()
            val gi = obj["group_info"]?.jsonPrimitive?.content.orEmpty()
            if (gid.isNotBlank() && gi.isNotBlank() && gid !in mlsActiveGroups && localSeedHex.length == 64) {
                val joinRes = NativeCryptoBridge.mlsJoinExternal(localSeedHex, me.displayName, gid, gi)
                val joinObj = runCatching { json.parseToJsonElement(joinRes).jsonObject }.getOrNull()
                if (joinObj?.get("ok")?.jsonPrimitive?.content == "true") {
                    mlsActiveGroups.add(gid)
                    val commit = joinObj["commit_b64"]?.jsonPrimitive?.content.orEmpty()
                    if (commit.isNotBlank()) {
                        val cEnv = buildJsonObject {
                            put("type", "mls_commit")
                            put("id", "mlsext-$gid-${System.currentTimeMillis()}")
                            put("group_id", gid)
                            put("epoch", joinObj["epoch"]?.jsonPrimitive?.longOrNull ?: 0L)
                            put("commit", commit)
                        }.toString()
                        scope.launch { nostrTransport.publishEncryptedEnvelope("grp-$gid", "mlsext-$gid", cEnv) }
                    }
                }
            }
            return
        }

        if (type == "mls_commit") {
            val gid = obj["group_id"]?.jsonPrimitive?.content.orEmpty()
            val epoch = obj["epoch"]?.jsonPrimitive?.longOrNull ?: 0L
            val commit = obj["commit"]?.jsonPrimitive?.content.orEmpty()
            if (gid.isNotBlank() && commit.isNotBlank() && localSeedHex.length == 64) {
                val prev = mlsPendingCommits[gid]
                val chosen = if (prev != null && prev.first == epoch) {
                    if (NativeCryptoBridge.mlsSelectWinningCommit(epoch, commit, prev.second)) commit else prev.second
                } else {
                    commit
                }
                mlsPendingCommits[gid] = epoch to chosen
                NativeCryptoBridge.mlsProcessMessage(localSeedHex, gid, chosen)
                mlsGroupMemberCounts[gid] = (mlsGroupMemberCounts[gid] ?: 1) + 1
            }
            return
        }

        if (type == "mls_msg") {
            val gid = obj["group_id"]?.jsonPrimitive?.content.orEmpty()
            val mlsBlob = obj["mls"]?.jsonPrimitive?.content.orEmpty()
            val senderKey = obj["sender"]?.jsonPrimitive?.content.orEmpty()
            val senderName = obj["senderName"]?.jsonPrimitive?.content ?: "Member"
            val seq = obj["seq"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis()
            val ts = obj["ts"]?.jsonPrimitive?.longOrNull ?: (System.currentTimeMillis() / 1000L)
            if (gid.isNotBlank() && mlsBlob.isNotBlank() && senderKey != me.publicKeyHex) {
                val resJson = NativeCryptoBridge.mlsProcessMessage(localSeedHex, gid, mlsBlob)
                val resObj = runCatching { json.parseToJsonElement(resJson).jsonObject }.getOrNull() ?: return
                val text = resObj["plaintext"]?.jsonPrimitive?.content.orEmpty()
                if (text.isNotBlank()) {
                    _incoming.tryEmit(
                        IncomingEngineMessage(
                            threadId = "grp-$gid",
                            threadTitle = gid,
                            isGroup = true,
                            groupKeyHex = groupKeys[gid],
                            messageId = msgId,
                            senderKeyHex = senderKey,
                            senderName = senderName,
                            body = text,
                            sequenceNumber = seq,
                            transportLabel = "$transportLabel (MLS)",
                            createdAtEpochSec = ts,
                        ),
                    )
                }
            }
            return
        }

        if (type == "rs_shard") {
            val origId = obj["msg_id"]?.jsonPrimitive?.content ?: return
            val sLen = obj["slen"]?.jsonPrimitive?.intOrNull ?: return
            val oLen = obj["olen"]?.jsonPrimitive?.intOrNull ?: return
            val shardStr = obj["shard"]?.jsonPrimitive?.content ?: return
            val shardObj = runCatching { json.parseToJsonElement(shardStr).jsonObject }.getOrNull() ?: return
            val shardIdx = shardObj["idx"]?.jsonPrimitive?.intOrNull ?: return
            val map = synchronized(shardOrder) {
                val existing = shardBuffer[origId]
                if (existing != null) {
                    existing
                } else {
                    while (shardOrder.size >= 64) {
                        val oldest = shardOrder.removeFirstOrNull() ?: break
                        shardBuffer.remove(oldest)
                    }
                    shardOrder.addLast(origId)
                    ConcurrentHashMap<Int, String>().also { shardBuffer[origId] = it }
                }
            }
            map.putIfAbsent(shardIdx, shardStr)
            if (map.size >= 3) {
                val restoredB64 = NativeCryptoBridge.erasureDecodeBase64(3, 2, sLen, oLen, "[${map.values.joinToString(",")}]")
                if (restoredB64.isNotBlank()) {
                    shardBuffer.remove(origId)
                    runCatching {
                        val raw = String(Base64.getDecoder().decode(restoredB64), Charsets.UTF_8)
                        handleIncomingEnvelope(raw, "$transportLabel (RS)")
                    }
                }
            }
            return
        }

        if (type == "sealed") {
            val hour = obj["hour"]?.jsonPrimitive?.longOrNull ?: (System.currentTimeMillis() / 1000L / 3600L)
            val blob = obj["blob"]?.jsonPrimitive?.content ?: return
            for ((senderEd, senderX) in peerX25519) {
                val shared = NativeCryptoBridge.deriveSharedSecretHex(localSeedHex, senderX)
                if (shared.length != 64) continue
                for (h in (hour - 1)..(hour + 1)) {
                    val mbxKey = NativeCryptoBridge.derivePrivateMailboxTopicHex(shared, h)
                    val opened = NativeCryptoBridge.openSenderEnvelopeBase64(mbxKey, blob) ?: continue
                    val text = decryptRatchetWithGlareRecovery(senderEd, shared, opened.ratchetMsgJson, msgId, me.publicKeyHex) ?: continue
                    val peerName = peerMap[senderEd]?.displayName ?: "Peer"
                    _incoming.tryEmit(
                        IncomingEngineMessage(
                            threadId = "dm-${senderEd.take(16)}",
                            threadTitle = "$peerName#${senderEd.take(4).uppercase()}",
                            isGroup = false,
                            groupKeyHex = null,
                            messageId = msgId,
                            senderKeyHex = senderEd,
                            senderName = peerName,
                            body = text,
                            sequenceNumber = System.currentTimeMillis(),
                            transportLabel = "$transportLabel (sealed)",
                            createdAtEpochSec = System.currentTimeMillis() / 1000L,
                        ),
                    )
                    emitSignedAck(me, senderEd, msgId)
                    return
                }
            }
            return
        }

        if (type == "device_sync") {
            val owner = obj["owner"]?.jsonPrimitive?.content.orEmpty()
            if (owner != me.publicKeyHex) return
            val ct = obj["ct"]?.jsonPrimitive?.content ?: return
            val plain = NativeCryptoBridge.decryptBoxBase64(selfSyncKeyHex(), ct, "device-sync")
            if (plain.isNotBlank()) onDeviceSyncReceived?.invoke(plain)
            return
        }

        if (type == "group_rekey") {
            val gid = obj["group_id"]?.jsonPrimitive?.content ?: return
            val sender = obj["sender"]?.jsonPrimitive?.content ?: return
            val ct = obj["ct"]?.jsonPrimitive?.content ?: return
            val senderX = peerX25519[sender] ?: return
            val shared = NativeCryptoBridge.deriveSharedSecretHex(localSeedHex, senderX)
            val newKey = NativeCryptoBridge.decryptBoxBase64(shared, ct, "rekey:$gid")
            if (newKey.length == 64) {
                groupKeys[gid] = newKey
                onGroupRekeyReceived?.invoke(gid, newKey)
            }
            return
        }

        if (type == "ack") {
            val ackId = obj["target_msg_id"]?.jsonPrimitive?.content ?: msgId
            val sender = obj["sender"]?.jsonPrimitive?.content.orEmpty()
            val sig = obj["sig"]?.jsonPrimitive?.content.orEmpty()
            val msgHex = "ack:$ackId".toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
            if (sender.length == 64 && sig.length == 128 &&
                (!NativeCryptoBridge.isNativeActive || NativeCryptoBridge.ed25519VerifyHex(sender, msgHex, sig))
            ) {
                markDeliveredAndRemoveOutbox(ackId, transportLabel)
            }
            return
        }

        if (type == "revocation") {
            val owner = obj["owner"]?.jsonPrimitive?.content.orEmpty()
            val revoked = obj["revoked"]?.jsonPrimitive?.content.orEmpty()
            val reason = obj["reason"]?.jsonPrimitive?.content.orEmpty()
            val sig = obj["sig"]?.jsonPrimitive?.content.orEmpty()
            val msgHex = "revoke:$revoked:$reason".toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
            if (owner.length == 64 && revoked.isNotBlank() &&
                (!NativeCryptoBridge.isNativeActive || NativeCryptoBridge.ed25519VerifyHex(owner, msgHex, sig))
            ) {
                onRevocationReceived?.invoke(revoked, reason)
            }
            return
        }

        val senderKey = obj["sender"]?.jsonPrimitive?.content ?: return
        if (senderKey == me.publicKeyHex || blockedPeerKeys.contains(senderKey)) return
        val senderX = obj["senderX"]?.jsonPrimitive?.content?.ifBlank { senderKey } ?: senderKey
        val senderName = obj["senderName"]?.jsonPrimitive?.content ?: "Peer"
        val isGroup = obj["group"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true
        val target = obj["target"]?.jsonPrimitive?.content.orEmpty()
        val ct = obj["ct"]?.jsonPrimitive?.content ?: return
        val ratchetMsg = obj["ratchet"]?.jsonPrimitive?.content.orEmpty()
        val seq = obj["seq"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis()
        val ts = obj["ts"]?.jsonPrimitive?.longOrNull ?: (System.currentTimeMillis() / 1000L)

        val body = if (ct == "dr" && ratchetMsg.isNotBlank()) {
            val shared = NativeCryptoBridge.deriveSharedSecretHex(localSeedHex, senderX)
            decryptRatchetWithGlareRecovery(senderKey, shared, ratchetMsg, msgId, me.publicKeyHex) ?: return
        } else {
            val keyHex = if (isGroup) {
                groupKeys[target].orEmpty()
            } else {
                peerX25519[senderKey] = senderX
                NativeCryptoBridge.deriveSharedSecretHex(localSeedHex, senderX)
            }
            if (keyHex.length != 64) return
            NativeCryptoBridge.decryptBoxBase64(keyHex, ct, msgId)
        }
        if (body.isBlank()) return

        val threadId = if (isGroup) "grp-$target" else "dm-${senderKey.take(16)}"
        _incoming.tryEmit(
            IncomingEngineMessage(
                threadId = threadId,
                threadTitle = if (isGroup) target else "$senderName#${senderKey.take(4).uppercase()}",
                isGroup = isGroup,
                groupKeyHex = if (isGroup) groupKeys[target] else null,
                messageId = msgId,
                senderKeyHex = senderKey,
                senderName = senderName,
                body = body,
                sequenceNumber = seq,
                transportLabel = transportLabel,
                createdAtEpochSec = ts,
            ),
        )
        emitSignedAck(me, senderKey, msgId)
    }

    private fun handleSealedV2Envelope(
        obj: kotlinx.serialization.json.JsonObject,
        msgId: String,
        me: IdentityProfile,
        transportLabel: String,
    ) {
        val ephPub = obj["eph"]?.jsonPrimitive?.content.orEmpty()
        val blob = obj["blob"]?.jsonPrimitive?.content.orEmpty()
        if (ephPub.length != 64 || blob.isBlank() || localSeedHex.length != 64) return
        val outerKey = NativeCryptoBridge.deriveSharedSecretHex(localSeedHex, ephPub)
        if (outerKey.length != 64) return
        val innerText = NativeCryptoBridge.decryptBoxBase64(outerKey, blob, msgId)
        if (innerText.isBlank()) return
        val inner = runCatching { json.parseToJsonElement(innerText).jsonObject }.getOrNull() ?: return
        val senderEd = inner["sender"]?.jsonPrimitive?.content.orEmpty()
        if (senderEd.length != 64 || senderEd == me.publicKeyHex || blockedPeerKeys.contains(senderEd)) return
        val senderX = inner["senderX"]?.jsonPrimitive?.content?.takeIf { it.length == 64 } ?: senderEd
        val senderName = inner["senderName"]?.jsonPrimitive?.content.orEmpty().ifBlank { "Peer" }
        val seq = inner["seq"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis()
        val ts = inner["ts"]?.jsonPrimitive?.longOrNull ?: (System.currentTimeMillis() / 1000L)
        val ratchetMsg = inner["ratchet"]?.jsonPrimitive?.content.orEmpty()
        if (ratchetMsg.isBlank()) return

        peerX25519[senderEd] = senderX
        val knownLan = peerLanEndpoints[senderEd]
        onPeerContactLearned?.invoke(senderEd, senderX, senderName, knownLan?.first, knownLan?.second)
        recordDiscoveredPeer(
            PeerSummary(
                publicKeyHex = senderEd,
                displayName = senderName,
                shortFingerprint = senderEd.take(4).uppercase(),
                tags = emptyList(),
                coarseLocationLabel = peerMap[senderEd]?.coarseLocationLabel ?: transportLabel,
                hopCount = if (transportLabel.contains("Direct local")) 1 else 3,
                isNearbyRadio = transportLabel.contains("Direct local"),
                isContact = true,
                lastSeenEpochSec = ts,
            ),
        )
        refreshMailboxSubscriptions()

        val shared = NativeCryptoBridge.deriveSharedSecretHex(localSeedHex, senderX)
        val plaintext = decryptRatchetWithGlareRecovery(senderEd, shared, ratchetMsg, msgId, me.publicKeyHex) ?: return
        _incoming.tryEmit(
            IncomingEngineMessage(
                threadId = "dm-${senderEd.take(16)}",
                threadTitle = "$senderName#${senderEd.take(4).uppercase()}",
                isGroup = false,
                groupKeyHex = null,
                messageId = msgId,
                senderKeyHex = senderEd,
                senderName = senderName,
                body = plaintext,
                sequenceNumber = seq,
                transportLabel = "$transportLabel (sealed)",
                createdAtEpochSec = ts,
            ),
        )
        emitSignedAck(me, senderEd, msgId)
    }

    private fun decryptRatchetWithGlareRecovery(
        senderEd: String,
        shared: String,
        ratchetMsg: String,
        msgId: String,
        myEd: String,
    ): String? {
        if (shared.length != 64 || ratchetMsg.isBlank()) return null
        val existingSess = ratchetSessions[senderEd]
        if (!existingSess.isNullOrBlank()) {
            val step = NativeCryptoBridge.ratchetDecryptJson(existingSess, ratchetMsg, msgId)
            if (step != null && step.plaintext.isNotBlank()) {
                ratchetSessions[senderEd] = step.sessionJson
                onRatchetSessionChanged?.invoke(senderEd, step.sessionJson)
                return step.plaintext
            }
        }
        val freshBob = NativeCryptoBridge.ratchetInitBobFromSeedJson(localSeedHex, shared)
        if (freshBob.isBlank()) return null
        val fallbackStep = NativeCryptoBridge.ratchetDecryptJson(freshBob, ratchetMsg, msgId) ?: return null
        if (fallbackStep.plaintext.isBlank()) return null
        // Deterministic glare tie-breaker: preserve lower-key peer's session chain so both sides converge.
        if (existingSess.isNullOrBlank() || senderEd < myEd) {
            ratchetSessions[senderEd] = fallbackStep.sessionJson
            onRatchetSessionChanged?.invoke(senderEd, fallbackStep.sessionJson)
        }
        return fallbackStep.plaintext
    }

    private fun emitSignedAck(me: IdentityProfile, senderKey: String, msgId: String) {
        scope.launch {
            val ackHex = "ack:$msgId".toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
            val sig = NativeCryptoBridge.ed25519SignHex(localSeedHex, ackHex)
            if (sig.isNotBlank()) {
                val ackEnv = buildJsonObject {
                    put("type", "ack")
                    put("id", "ack-$msgId")
                    put("target_msg_id", msgId)
                    put("sender", me.publicKeyHex)
                    put("sig", sig)
                }.toString()
                peerLanEndpoints[senderKey]?.let { (h, p) ->
                    directTcp.sendEnvelope(h, p, ackEnv)
                }
                val replyTopic = "dm-${senderKey.take(16)}"
                if (forcedTransport != ForcedTransportMode.LOCAL_ONLY) {
                    nostrTransport.publishEncryptedEnvelope(replyTopic, "ack-$msgId", ackEnv)
                    ntfyTransport.publishBlob(activeInstances, replyTopic, ackEnv)
                }
            }
        }
    }

    override suspend fun setMaxCensorshipResistance(enabled: Boolean) {
        if (context == null) {
            fallback.setMaxCensorshipResistance(enabled)
            return
        }
        maxResistanceEnabled = enabled
        val useDoh = enabled || forcedTransport == ForcedTransportMode.NTFY_DOH
        val useTor = forcedTransport == ForcedTransportMode.TOR_SOCKS5
        val extTor = isLocalTorReachable()
        nostrTransport.configureRouting(doh = useDoh, tor = useTor && extTor)
        ntfyTransport.configureRouting(doh = useDoh, tor = useTor && extTor, embeddedTor = (enabled || useTor) && !extTor)
        if (enabled || useTor) {
            context?.let { ensureEmbeddedPrivacyRouters(it) }
        } else {
            NativeCryptoBridge.torStopEmbedded()
            NativeCryptoBridge.i2pStopEmbedded()
        }
        updateEscalation(allEgressDead = !_snapshot.value.isOnline)
        recomputePlainStatus()
    }

    override suspend fun setDailyDataCapMb(megabytes: Int) {
        if (context == null) {
            fallback.setDailyDataCapMb(megabytes)
            return
        }
        val clean = megabytes.coerceAtLeast(0)
        val capBytes = clean.toLong() * 1024L * 1024L
        bundlePool.updateMaxPoolBytes(capBytes)
        _snapshot.update { it.copy(dailyDataCapBytes = capBytes) }
    }

    override suspend fun setGhostMode(enabled: Boolean, passiveForward: Boolean) {
        if (context == null) {
            fallback.setGhostMode(enabled, passiveForward)
            return
        }
        ghostModeActive = enabled
        runCatching { startBleIfAllowed() }
        recomputePlainStatus()
    }

    override suspend fun setBlockedPeerKeys(keys: Set<String>) {
        blockedPeerKeys.clear()
        blockedPeerKeys.addAll(keys)
    }

    override suspend fun pairNodeByCode(pairingCode: String): Result<String> {
        val parsed = InviteCodec.parse(pairingCode)
        return when (parsed) {
            is ParsedInvite.NodePairing -> {
                if (!parsed.host.isNullOrBlank()) {
                    val meId = localProfile?.publicKeyHex?.take(12) ?: "android-client"
                    val paired = directTcp.pairWithNode(parsed.host, parsed.port, parsed.code, meId)
                    pairedNodeEndpoints[parsed.code] = parsed.host to parsed.port
                    Result.success(
                        if (paired) "Paired and verified node at ${parsed.host}:${parsed.port}"
                        else "Saved node ${parsed.code} (waiting for ${parsed.host}:${parsed.port})",
                    )
                } else {
                    Result.success("Saved node ${parsed.code}. Append @host:port to connect directly.")
                }
            }

            else -> fallback.pairNodeByCode(pairingCode)
        }
    }

    override suspend fun syncInstances(entries: List<InstanceEntry>) {
        if (context == null) {
            fallback.syncInstances(entries)
            return
        }
        if (entries.isEmpty()) return
        val sig = entries.map { Triple(it.id, it.address, it.enabled) }.hashCode()
        if (sig == lastInstancesSignature) return
        lastInstancesSignature = sig
        activeInstances = entries
        syncInstancesToRustPool(entries)
        if (StunReachabilityProber.hasActiveInternet(context) && forcedTransport != ForcedTransportMode.LOCAL_ONLY) {
            nostrTransport.updatePool(activeInstances)
        }
    }

    override suspend fun exportSignedPeerBundle(): String {
        val me = localProfile ?: return fallback.exportSignedPeerBundle()
        val card = InviteCodec.encodeContactCard(
            ed25519Hex = me.publicKeyHex,
            x25519Hex = me.x25519PublicKeyHex,
            displayName = me.displayName,
            lanHost = directTcp.localLanIp.ifBlank { null },
            lanPort = directTcp.listeningPort.takeIf { it > 0 },
        )
        val cborLine = if (localSeedHex.length == 64) {
            val now = System.currentTimeMillis() / 1000L
            val b64 = NativeCryptoBridge.encodeSignedCborRecordBase64(
                seedHex = localSeedHex,
                kindIndex = 0,
                lamportTs = now,
                createdEpochSec = now,
                ttlSec = 86_400L * 7L,
                payloadUtf8 = card,
                powBits = 4,
                compressPublic = true,
            )
            if (b64.isNotBlank()) listOf("wccbor:$b64") else emptyList()
        } else {
            emptyList()
        }
        val carried = bundlePool.drainForRelay(10).map { String(it.payloadBytes, Charsets.UTF_8) }
        return (listOf(card) + cborLine + carried).joinToString("\n")
    }

    override fun startLocalApkServer(): String? = apkServer?.start()
    override fun stopLocalApkServer() {
        apkServer?.stop()
    }

    private fun registerConnectivityWatcher(ctx: Context) {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val now = System.currentTimeMillis()
                val newLanIp = DirectTcpTransport.findLocalLanIpv4()
                if (newLanIp.isNotBlank() && newLanIp != directTcp.localLanIp) {
                    scope.launch {
                        runCatching { directTcp.start(4001) }
                        val listenPort = directTcp.listeningPort.takeIf { it > 0 } ?: 4001
                        runCatching { mdnsBridge?.start(listenPort) }
                        val cookie = localProfile?.publicKeyHex?.take(12).orEmpty().ifBlank { "whinechat" }
                        runCatching { NativeCryptoBridge.lsdStart(listenPort, cookie) }
                    }
                }
                if (reachabilityInFlight.get() || now - lastReachabilityMs.get() < 5_000L) return
                scope.launch {
                    runCatching { refreshReachability() }
                    runCatching { triggerImmediateOutboxRetry() }
                    runCatching { syncNodeMailboxes() }
                }
            }

            override fun onLost(network: Network) {
                // Ignore loss of a secondary/VPN interface when another active internet network remains.
                if (StunReachabilityProber.hasActiveInternet(ctx)) return
                val now = System.currentTimeMillis()
                if (reachabilityInFlight.get() || now - lastReachabilityMs.get() < 5_000L) return
                scope.launch { runCatching { refreshReachability() } }
            }
        }
        networkCallback = cb
        runCatching { cm.registerNetworkCallback(NetworkRequest.Builder().build(), cb) }
    }

    private fun pushLiveEvent(summary: String, category: String) {
        val event = LiveActivityEvent(
            id = UUID.randomUUID().toString(),
            timestampEpochSec = System.currentTimeMillis() / 1000L,
            summary = summary,
            category = category,
        )
        val snapshotList = synchronized(liveEvents) {
            liveEvents.addFirst(event)
            while (liveEvents.size > 20) liveEvents.removeLast()
            liveEvents.toList()
        }
        _snapshot.update { it.copy(recentEvents = snapshotList) }
    }

    private fun recordDiscoveredPeer(peer: PeerSummary) {
        val isNew = !peerMap.containsKey(peer.publicKeyHex)
        peerMap[peer.publicKeyHex] = peer
        val list = peerMap.values.sortedByDescending { it.lastSeenEpochSec }
        _peers.value = list
        _snapshot.update { it.copy(nearbyPeers = list.count { p -> p.isNearbyRadio }) }
        if (isNew) {
            pushLiveEvent("Found ${peer.displayName} via ${peer.coarseLocationLabel ?: "mesh"}", "peer")
        }
        runCatching { recomputeDutyCycleAndBattery() }
    }

    private fun updateCounters() {
        _snapshot.update {
            it.copy(
                outboxPendingCount = outboxQueue.size,
                bundlePoolCount = bundlePool.currentCount(),
                bundlePoolBytes = bundlePool.currentPoolBytes(),
                messagesCarriedForOthers = bundlePool.totalCountCarried,
                helperBytesToday = bundlePool.totalBytesCarriedToday,
            )
        }
    }

    private fun updateTransport(id: String, working: Boolean, latencyMs: Int, note: String) {
        var transition: Pair<String, String>? = null
        _snapshot.update { cur ->
            val updated = cur.transports.map { t ->
                if (t.id == id) {
                    if (t.working != working) {
                        transition = if (working) {
                            "${t.displayName} online ($note)" to "transport"
                        } else {
                            "${t.displayName} offline" to "transport"
                        }
                    }
                    t.copy(working = working, latencyMs = latencyMs, statusNote = note)
                } else {
                    t
                }
            }
            cur.copy(transports = updated)
        }
        transition?.let { (msg, cat) -> pushLiveEvent(msg, cat) }
    }

    private fun recomputePlainStatus() {
        val snap = _snapshot.value
        val activeBridges = snap.internetBridgesKnown
        val lanUp = snap.transports.any { it.id == "direct_ip" && it.working }
        val bleUp = snap.transports.any { it.id == "ble_mesh" && it.working }
        val sentence = when {
            ghostModeActive -> "Ghost mode is on. Your phone is hidden from nearby discovery."
            forcedTransport == ForcedTransportMode.LOCAL_ONLY -> "Local-only mode active. Using Wi-Fi and Bluetooth only."
            forcedTransport == ForcedTransportMode.TOR_SOCKS5 -> "Routing internet traffic through local Tor privacy proxy."
            activeBridges > 0 && (lanUp || bleUp) -> "Online through $activeBridges bridges and active nearby."
            activeBridges > 0 -> "Online through $activeBridges public bridges."
            lanUp || bleUp -> "Nearby mesh active (${listOfNotNull("Wi-Fi".takeIf { lanUp }, "Bluetooth".takeIf { bleUp }).joinToString(" + ")}). No internet."
            else -> "Waiting for Wi-Fi, Bluetooth permission, or internet."
        }
        _snapshot.update { it.copy(plainStatusSentence = sentence) }
    }

    private fun missingConnectivityLabels(ctx: Context): List<String> {
        val missing = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val btMissing = listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT,
            ).any { ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED }
            if (btMissing) missing += "Bluetooth nearby"
        } else {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                missing += "Location (for Bluetooth on Android 11 and older)"
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED) {
                missing += "Nearby Wi-Fi"
            }
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                missing += "Notifications"
            }
        }
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            missing += "Camera (QR scan)"
        }
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing += "Microphone (audio share)"
        }
        return missing
    }

    // Plain human language labels on main Network screen; protocol names appear under Technical details.
    private fun defaultTransportRows(): List<TransportStatusItem> = listOf(
        TransportStatusItem("direct_ip", "Direct local network", 1, false, statusNote = "Starting…"),
        TransportStatusItem("mdns", "Local Wi-Fi discovery", 1, false, statusNote = "Starting…"),
        TransportStatusItem("lsd_pex", "Local discovery (LSD/PEX)", 1, false, statusNote = "Starting…"),
        TransportStatusItem("ble_mesh", "Nearby Bluetooth", 1, false, statusNote = "Checking permission…"),
        TransportStatusItem("wifi_aware", "Direct Wi-Fi link", 1, false, statusNote = "Checking…"),
        TransportStatusItem("nostr", "Public internet bridges", 2, false, statusNote = "Connecting…"),
        TransportStatusItem("libp2p", "Peer mesh overlay", 2, false, statusNote = "Starting…"),
        TransportStatusItem("webrtc", "Direct peer stream", 1, false, statusNote = "On demand"),
        TransportStatusItem("webtransport", "Fast node tunnel", 2, false, statusNote = "Standby"),
        TransportStatusItem("ntfy", "Encrypted dropboxes", 3, false, statusNote = "Ready"),
        TransportStatusItem("mqtt", "Open message brokers", 3, false, statusNote = "Standby"),
        TransportStatusItem("dht", "Open peer directory", 2, false, statusNote = "Checking…"),
        TransportStatusItem("bt_tracker", "Peer trackers", 2, false, statusNote = "Standby"),
        TransportStatusItem("reticulum", "Local radio/LAN mesh", 1, false, statusNote = "Starting…"),
        TransportStatusItem("yggdrasil", "Alternate mesh network", 5, false, statusNote = "Standby"),
        TransportStatusItem("tor", "Built-in privacy proxy", 4, false, statusNote = "On demand"),
        TransportStatusItem("i2p", "Built-in privacy router", 4, false, statusNote = "On demand"),
        TransportStatusItem("dns_txt", "Emergency lookup fallback", 5, false, statusNote = "Standby"),
        TransportStatusItem("lora", "Long-range radio (USB)", 5, false, statusNote = "No radio attached"),
        TransportStatusItem("stun", "Incoming connection check", 1, false, statusNote = "Checking…"),
    )
}
