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
import androidx.core.content.ContextCompat
import com.whinechat.data.OutboxDao
import com.whinechat.data.OutboxEntity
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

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
            meshMode = MeshMode.DEFAULT,
            nodeTier = NodeTier.HELPER,
            reachability = ReachabilityClass.UNKNOWN,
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
    private val pairedNodeEndpoints = ConcurrentHashMap<String, Pair<String, Int>>()
    private val groupKeys = ConcurrentHashMap<String, String>()
    private val ratchetSessions = ConcurrentHashMap<String, String>()
    private val outboxQueue = ConcurrentHashMap<String, QueuedOutboxItem>()
    private val shardBuffer = ConcurrentHashMap<String, MutableList<String>>()
    private val seenMessageIds = ConcurrentHashMap.newKeySet<String>()
    private val bundlePool = MeshBundlePool(maxPoolBytes = 5L * 1024L * 1024L)
    private val bleBeaconCount = AtomicInteger(0)

    @Volatile var onRatchetSessionChanged: ((peerKeyHex: String, sessionJson: String) -> Unit)? = null
    @Volatile var onRevocationReceived: ((revokedPubHex: String, reason: String) -> Unit)? = null
    @Volatile var onUnifiedPushEndpointChanged: ((url: String) -> Unit)? = null
    @Volatile var onDiscoveredInstance: ((kind: String, address: String) -> Unit)? = null
    @Volatile var onDeviceSyncReceived: ((syncJson: String) -> Unit)? = null
    @Volatile var onGroupRekeyReceived: ((groupId: String, newKeyHex: String) -> Unit)? = null
    @Volatile var onNodeHealthUpdated: ((code: String, online: Boolean, rttMs: Int, blobs: Int) -> Unit)? = null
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

    private val directTcp by lazy {
        DirectTcpTransport(
            scope = scope,
            onPeerHello = { peer, host, port ->
                val xPub = peer.geohashCell ?: peer.publicKeyHex
                val cleanPeer = peer.copy(geohashCell = null)
                peerX25519[peer.publicKeyHex] = xPub
                peerLanEndpoints[peer.publicKeyHex] = host to port
                recordDiscoveredPeer(cleanPeer)
                refreshMailboxSubscriptions()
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
                recordDiscoveredPeer(peer)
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
                updateTransport("nostr", connected > 0, latencyMs, note)
                _snapshot.update { it.copy(internetBridgesKnown = connected) }
                if (connected > 0 && !ghostModeActive && forcedTransport != ForcedTransportMode.LOCAL_ONLY) {
                    val me = localProfile
                    if (me != null) {
                        nostrTransport.publishPresence(
                            displayName = me.displayName,
                            fp = me.shortFingerprint,
                            ed25519Hex = me.publicKeyHex,
                            x25519Hex = me.x25519PublicKeyHex,
                            publicTags = localPublicTags,
                        )
                    }
                }
                recomputePlainStatus()
            },
            onFailureSignal = { d, t, tcp -> recordFailureSignal(d, t, tcp) },
            onDiscoveredRelayUrl = { url -> onDiscoveredInstance?.invoke("nostr", url) },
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
        runCatching { motionWatcher?.arm() }
        runCatching { recomputeDutyCycleAndBattery() }
        runCatching { startWifiAwareAndDirect(ctx) }
        runCatching {
            val lora = LoraMeshtasticAdapter.detectUsbRadio(ctx)
            updateTransport("lora", lora.usbSerialAttached, 0, lora.note)
        }

        scope.launch {
            BleMatchBus.events.collect { event ->
                val count = bleBeaconCount.incrementAndGet()
                updateTransport("ble_mesh", true, 0, "Scanning · $count beacons")
                val dev = event.device
                if (dev != null && !ghostModeActive) {
                    val outgoing = bundlePool.drainForRelay(1).firstOrNull()?.payloadBytes ?: ByteArray(0)
                    runCatching {
                        gattChannel?.exchangeBurst(dev, outgoing) { helloBytes ->
                            if (helloBytes != null && helloBytes.isNotEmpty()) {
                                handleIncomingGattBundle(helloBytes, dev.address.orEmpty())
                            }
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
                runCatching { nostrTransport.start(activeInstances) }
                runCatching { probeSecondaryTransports() }
                runCatching { pollInternetMailboxes() }
                runCatching { pollPairedNodeHealth() }
                runCatching { bridgeBlePoolToInternet() }
                runCatching { updateEscalation(allEgressDead = false) }
                recomputePlainStatus()
            } else {
                updateEscalation(allEgressDead = !StunReachabilityProber.hasActiveInternet(ctx))
            }
        }
    }

    private suspend fun probeSecondaryTransports() {
        val day = System.currentTimeMillis() / 1000L / 86_400L
        val rndTopic = NativeCryptoBridge.deriveRendezvousTopicHex(localPublicTags.firstOrNull() ?: "whinechat", null, day)
        val dht = Bep5DhtClient.probeAndQueryTopic(activeInstances, rndTopic)
        updateTransport("dht", dht.working, dht.latencyMs, dht.note)

        val tr = BtTrackerRendezvous.probeTrackers(activeInstances, rndTopic)
        updateTransport("bt_tracker", tr.working, tr.latencyMs, tr.note)

        val ygg = YggdrasilPeerAdapter.probePeers(activeInstances)
        updateTransport("yggdrasil", ygg.hasLocalOverlay || ygg.reachablePublicPeers > 0, 0, ygg.note)

        val i2p = I2pSamTransport.probeLocalSam()
        updateTransport("i2p", i2p.routerPresent, 0, i2p.note)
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
        if (isDns) dnsFailures.incrementAndGet()
        if (isTls) tlsResets.incrementAndGet()
        if (isTcp) tcpDrops.incrementAndGet()
        updateEscalation(allEgressDead = false)
        val stage = _snapshot.value.escalationStage
        if (stage >= 3 && forcedTransport == ForcedTransportMode.AUTO) {
            val torUp = isLocalTorReachable()
            nostrTransport.configureRouting(doh = true, tor = stage >= 4 && torUp)
            ntfyTransport.configureRouting(doh = true, tor = stage >= 4 && torUp)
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

    override suspend fun configureIdentity(seedHex: String, profile: IdentityProfile, publicTags: List<String>) {
        if (context == null) return
        localSeedHex = seedHex
        localProfile = profile
        localPublicTags = publicTags
        ghostModeActive = profile.ghostMode
        maxResistanceEnabled = profile.maxCensorshipResistance
        directTcp.ackSeedHex = seedHex
        directTcp.ackEd25519Hex = profile.publicKeyHex
        nostrTransport.configureIdentity(seedHex, profile.publicKeyHex)
        nostrTransport.addInboxTopic(selfSyncTopic(profile.publicKeyHex))

        val day = System.currentTimeMillis() / 1000L / 86_400L
        val rndTopics = publicTags.take(6).map { tag ->
            NativeCryptoBridge.deriveRendezvousTopicHex(tag, profile.location.geohashCell.ifBlank { null }, day).take(16)
        }
        nostrTransport.setTagRendezvousTopics(rndTopics)
        refreshMailboxSubscriptions()

        if (nostrTransport.connectedCount() > 0 && !ghostModeActive && forcedTransport != ForcedTransportMode.LOCAL_ONLY) {
            nostrTransport.publishPresence(
                displayName = profile.displayName,
                fp = profile.shortFingerprint,
                ed25519Hex = profile.publicKeyHex,
                x25519Hex = profile.x25519PublicKeyHex,
                publicTags = publicTags,
            )
        }
        runCatching { startBleIfAllowed() }
        runCatching { recomputeDutyCycleAndBattery() }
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
        refreshMailboxSubscriptions()
        if (!lanHost.isNullOrBlank() && lanPort != null) {
            peerLanEndpoints[peerKeyHex] = lanHost to lanPort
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
                hopCount = 1,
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
        nostrTransport.configureRouting(doh = useDoh, tor = useTor)
        ntfyTransport.configureRouting(doh = useDoh, tor = useTor)
        _snapshot.update { it.copy(forcedTransport = mode) }
        if (mode == ForcedTransportMode.LOCAL_ONLY) {
            nostrTransport.stop()
            listOf("nostr", "ntfy", "mqtt", "dht", "bt_tracker", "yggdrasil").forEach {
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
            if (nostrTransport.connectedCount() == 0) nostrTransport.start(activeInstances)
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
            )
        }
        val msgId = UUID.randomUUID().toString()
        val nowSec = System.currentTimeMillis() / 1000L
        val hour = nowSec / 3600L
        val me = localProfile
        val sharedKey = if (isGroup && !groupKeyHex.isNullOrBlank()) {
            groupKeyHex
        } else {
            val peerX = peerX25519[targetKeyOrGroupId] ?: targetKeyOrGroupId
            NativeCryptoBridge.deriveSharedSecretHex(localSeedHex, peerX)
        }

        // Auto-initiate Double Ratchet + Sealed Sender for 1:1 messages when native Rust core is active.
        var topic = if (isGroup) "grp-$targetKeyOrGroupId" else "dm-${targetKeyOrGroupId.take(16)}"
        val envelope: String
        if (!isGroup && sharedKey.length == 64 && NativeCryptoBridge.isNativeActive) {
            val peerX = peerX25519[targetKeyOrGroupId] ?: targetKeyOrGroupId
            val existingSess = ratchetSessions[targetKeyOrGroupId]
                ?: NativeCryptoBridge.ratchetInitAliceJson(sharedKey, peerX)
            val step = if (existingSess.isNotBlank()) {
                NativeCryptoBridge.ratchetEncryptJson(existingSess, body, msgId)
            } else {
                null
            }
            if (step != null && step.payloadJson.isNotBlank()) {
                ratchetSessions[targetKeyOrGroupId] = step.sessionJson
                onRatchetSessionChanged?.invoke(targetKeyOrGroupId, step.sessionJson)
                val mbxKey = NativeCryptoBridge.derivePrivateMailboxTopicHex(sharedKey, hour)
                if (mbxKey.length == 64) topic = "mbx-${mbxKey.take(16)}"
                val sealedB64 = NativeCryptoBridge.sealSenderEnvelopeBase64(mbxKey, senderKeyHex, step.payloadJson)
                envelope = if (sealedB64.isNotBlank()) {
                    buildJsonObject {
                        put("type", "sealed")
                        put("id", msgId)
                        put("hour", hour)
                        put("blob", sealedB64)
                    }.toString()
                } else {
                    buildJsonObject {
                        put("type", "msg")
                        put("id", msgId)
                        put("thread", threadId)
                        put("group", false)
                        put("target", targetKeyOrGroupId)
                        put("sender", senderKeyHex)
                        put("senderX", me?.x25519PublicKeyHex.orEmpty())
                        put("senderName", senderName)
                        put("seq", sequenceNumber)
                        put("ts", nowSec)
                        put("ct", "dr")
                        put("ratchet", step.payloadJson)
                    }.toString()
                }
            } else {
                envelope = buildFallbackBoxEnvelope(msgId, threadId, isGroup, targetKeyOrGroupId, sharedKey, senderKeyHex, me, senderName, body, sequenceNumber, nowSec)
            }
        } else {
            envelope = buildFallbackBoxEnvelope(msgId, threadId, isGroup, targetKeyOrGroupId, sharedKey, senderKeyHex, me, senderName, body, sequenceNumber, nowSec)
        }

        // Persist in Room SQLCipher outbox BEFORE any network I/O so messages survive crashes/reboots.
        val queuedItem = QueuedOutboxItem(msgId, threadId, targetKeyOrGroupId, isGroup, topic, envelope, 0, nowSec + 15L)
        outboxQueue[msgId] = queuedItem
        runCatching {
            outboxDao?.upsert(
                OutboxEntity(
                    messageId = msgId,
                    threadId = threadId,
                    targetKeyOrGroupId = targetKeyOrGroupId,
                    isGroup = isGroup,
                    topic = topic,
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

        if (envelope.isNotBlank()) {
            val lan = if (!isGroup) peerLanEndpoints[targetKeyOrGroupId] else null
            val lanSent = if (lan != null) directTcp.sendEnvelope(lan.first, lan.second, envelope) else false
            if (lanSent) copies += 1

            bundlePool.addBundle(msgId, topic, envelope.toByteArray(Charsets.UTF_8), hopLimit = 3)

            var relaySent = false
            var ntfySent = false
            var mqttSent = false
            var nodeSent = false

            if (forcedTransport != ForcedTransportMode.LOCAL_ONLY) {
                // Use Reed-Solomon (3, 2) sharding across independent carriers for larger payloads when native core is active.
                val rawB64 = Base64.getEncoder().encodeToString(envelope.toByteArray(Charsets.UTF_8))
                val rsBundle = if (envelope.length > 512 && NativeCryptoBridge.isNativeActive) {
                    NativeCryptoBridge.erasureEncodeBase64(rawB64, 3, 2)
                } else {
                    null
                }

                if (forcedTransport != ForcedTransportMode.NTFY_DOH) {
                    relaySent = nostrTransport.publishEncryptedEnvelope(topic, msgId, envelope)
                    if (relaySent) copies += 1
                }
                if (forcedTransport == ForcedTransportMode.NTFY_DOH || forcedTransport == ForcedTransportMode.TOR_SOCKS5 || !relaySent || rsBundle != null) {
                    val (ok, base) = ntfyTransport.publishBlob(activeInstances, topic, envelope)
                    ntfySent = ok
                    updateTransport("ntfy", ok, 0, if (ok) "Active ($base)" else base)
                    if (ok) copies += 1
                }
                if (!relaySent && !ntfySent && forcedTransport == ForcedTransportMode.AUTO) {
                    val (ok, broker) = MqttCarrierTransport.publishOnce(activeInstances, topic, envelope)
                    mqttSent = ok
                    updateTransport("mqtt", ok, 0, if (ok) "Active ($broker)" else broker)
                    if (ok) copies += 1
                }
                pairedNodeEndpoints.values.forEach { (host, port) ->
                    if (directTcp.putMailboxOnNode(host, port, topic, envelope)) {
                        nodeSent = true
                        copies += 1
                    }
                }
                if (rsBundle != null && rsBundle.shardsJson != "[]") {
                    runCatching {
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
                                ntfyTransport.publishBlob(activeInstances, topic, shardEnv)
                            } else {
                                MqttCarrierTransport.publishOnce(activeInstances, topic, shardEnv)
                            }
                        }
                    }
                }
            }

            when {
                lanSent -> {
                    deliveryState = DeliveryState.HANDED_TO_NETWORK
                    label = "Direct local"
                }

                relaySent -> {
                    deliveryState = DeliveryState.STORED_IN_MAILBOX
                    label = if (forcedTransport == ForcedTransportMode.TOR_SOCKS5) "Internet (Tor)" else "Internet bridge"
                }

                ntfySent -> {
                    deliveryState = DeliveryState.STORED_IN_MAILBOX
                    label = if (forcedTransport == ForcedTransportMode.TOR_SOCKS5) "Dropbox (Tor)" else "Encrypted dropbox"
                }

                nodeSent -> {
                    deliveryState = DeliveryState.STORED_IN_MAILBOX
                    label = "Personal node"
                }

                mqttSent -> {
                    deliveryState = DeliveryState.HANDED_TO_NETWORK
                    label = "Message broker"
                }

                else -> {
                    tcpDrops.incrementAndGet()
                    OutboxRetryWorker.enqueueImmediate(context)
                }
            }
            updateCounters()
        }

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
        updateCounters()
    }

    override suspend fun triggerImmediateOutboxRetry(): Int {
        val now = System.currentTimeMillis() / 1000L
        var remaining = 0
        outboxQueue.values.toList().forEach { item ->
            if (item.expiresEpochSec <= now) {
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
        for (t in topics.take(12)) {
            val blobs = ntfyTransport.pollTopic(activeInstances, t)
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

    private fun handleIncomingEnvelope(envelopeJson: String, transportLabel: String) {
        val obj = runCatching { json.parseToJsonElement(envelopeJson).jsonObject }.getOrNull() ?: return
        val type = obj["type"]?.jsonPrimitive?.content ?: "msg"
        val msgId = obj["id"]?.jsonPrimitive?.content ?: return
        if (!seenMessageIds.add(msgId)) return
        val me = localProfile ?: return

        if (type == "rs_shard") {
            val origId = obj["msg_id"]?.jsonPrimitive?.content ?: return
            val sLen = obj["slen"]?.jsonPrimitive?.intOrNull ?: return
            val oLen = obj["olen"]?.jsonPrimitive?.intOrNull ?: return
            val shardStr = obj["shard"]?.jsonPrimitive?.content ?: return
            val list = shardBuffer.getOrPut(origId) { java.util.Collections.synchronizedList(mutableListOf()) }
            list.add(shardStr)
            if (list.size >= 3) {
                val restoredB64 = NativeCryptoBridge.erasureDecodeBase64(3, 2, sLen, oLen, "[${list.joinToString(",")}]")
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
                    val sess = ratchetSessions[senderEd]
                        ?: NativeCryptoBridge.ratchetInitBobFromSeedJson(localSeedHex, shared)
                    val step = NativeCryptoBridge.ratchetDecryptJson(sess, opened.ratchetMsgJson, msgId) ?: continue
                    if (step.plaintext.isBlank()) continue
                    ratchetSessions[senderEd] = step.sessionJson
                    onRatchetSessionChanged?.invoke(senderEd, step.sessionJson)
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
                            body = step.plaintext,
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
        if (senderKey == me.publicKeyHex) return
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
            val sess = ratchetSessions[senderKey]
                ?: NativeCryptoBridge.ratchetInitBobFromSeedJson(localSeedHex, shared)
            val step = NativeCryptoBridge.ratchetDecryptJson(sess, ratchetMsg, msgId) ?: return
            if (step.plaintext.isBlank()) return
            ratchetSessions[senderKey] = step.sessionJson
            onRatchetSessionChanged?.invoke(senderKey, step.sessionJson)
            step.plaintext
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
        nostrTransport.configureRouting(doh = useDoh, tor = useTor)
        ntfyTransport.configureRouting(doh = useDoh, tor = useTor)
        updateEscalation(allEgressDead = !_snapshot.value.isOnline)
        recomputePlainStatus()
    }

    override suspend fun setDailyDataCapMb(megabytes: Int) {
        if (context == null) {
            fallback.setDailyDataCapMb(megabytes)
            return
        }
        _snapshot.update { it.copy(dailyDataCapBytes = megabytes.coerceAtLeast(1) * 1024L * 1024L) }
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
        if (entries.isNotEmpty()) {
            activeInstances = entries
            syncInstancesToRustPool(entries)
            if (StunReachabilityProber.hasActiveInternet(context) && forcedTransport != ForcedTransportMode.LOCAL_ONLY) {
                nostrTransport.start(activeInstances)
            }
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
        val carried = bundlePool.drainForRelay(10).map { String(it.payloadBytes, Charsets.UTF_8) }
        return (listOf(card) + carried).joinToString("\n")
    }

    override fun startLocalApkServer(): String? = apkServer?.start()
    override fun stopLocalApkServer() {
        apkServer?.stop()
    }

    private fun registerConnectivityWatcher(ctx: Context) {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                scope.launch {
                    runCatching { refreshReachability() }
                    runCatching { triggerImmediateOutboxRetry() }
                    runCatching { syncNodeMailboxes() }
                }
            }

            override fun onLost(network: Network) {
                scope.launch { runCatching { refreshReachability() } }
            }
        }
        networkCallback = cb
        runCatching { cm.registerNetworkCallback(NetworkRequest.Builder().build(), cb) }
    }

    private fun recordDiscoveredPeer(peer: PeerSummary) {
        peerMap[peer.publicKeyHex] = peer
        val list = peerMap.values.sortedByDescending { it.lastSeenEpochSec }
        _peers.value = list
        _snapshot.update { it.copy(nearbyPeers = list.count { p -> p.isNearbyRadio }) }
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
        _snapshot.update { cur ->
            val updated = cur.transports.map { t ->
                if (t.id == id) t.copy(working = working, latencyMs = latencyMs, statusNote = note) else t
            }
            cur.copy(transports = updated)
        }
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
        TransportStatusItem("ble_mesh", "Nearby Bluetooth", 1, false, statusNote = "Checking permission…"),
        TransportStatusItem("wifi_aware", "Direct Wi-Fi link", 1, false, statusNote = "Checking…"),
        TransportStatusItem("nostr", "Public internet bridges", 2, false, statusNote = "Connecting…"),
        TransportStatusItem("ntfy", "Encrypted dropboxes", 3, false, statusNote = "Ready"),
        TransportStatusItem("mqtt", "Open message brokers", 3, false, statusNote = "Standby"),
        TransportStatusItem("dht", "Open peer directory", 2, false, statusNote = "Checking…"),
        TransportStatusItem("bt_tracker", "Peer trackers", 2, false, statusNote = "Standby"),
        TransportStatusItem("yggdrasil", "Alternate mesh network", 5, false, statusNote = "Standby"),
        TransportStatusItem("i2p", "Privacy router (optional)", 4, false, statusNote = "Standby"),
        TransportStatusItem("lora", "Long-range radio (USB)", 5, false, statusNote = "No radio attached"),
        TransportStatusItem("stun", "Incoming connection check", 1, false, statusNote = "Checking…"),
    )
}
