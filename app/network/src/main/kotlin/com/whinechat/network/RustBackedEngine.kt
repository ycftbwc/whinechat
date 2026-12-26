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
import com.whinechat.model.ChatMessage
import com.whinechat.model.DeliveryState
import com.whinechat.model.ForcedTransportMode
import com.whinechat.model.IdentityProfile
import com.whinechat.model.InstanceEntry
import com.whinechat.model.MatchExplanation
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
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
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
)

/**
 * Full Android + Rust-FFI engine orchestrating:
 * - Direct TCP LAN + Full Node mailbox RPC (`mailbox_put`/`mailbox_fetch`/`relay`/`pair_verify`)
 * - mDNS LAN discovery with MulticastLock
 * - BLE Mesh Presence (foreground + PendingIntent background) + BLE GATT burst exchange
 * - MotionSensorWatcher + BatteryManager -> Rust `compute_mesh_duty_cycle`
 * - Wi-Fi Aware / Wi-Fi Direct opportunistic local radio
 * - Persistent Nostr WSS relays (NIP-01 BIP-340 Schnorr signed via Rust `k256`)
 * - `ntfy` HTTPS mailbox carrier (with optional RFC 8484 DoH + Tor SOCKS5 `127.0.0.1:9050`)
 * - Anonymous MQTT 3.1.1 QoS-0 broker carrier
 * - Bounded 5 MB/day Store-Carry-Forward [MeshBundlePool]
 * - UnifiedPush wake-up integration + WorkManager [OutboxRetryWorker]
 * - Ed25519-signed DeliveryAcks, signed DeviceRevocations, Double Ratchet session hook
 * - 5-stage censorship escalation classifier + ForcedTransportMode pin
 * - UPnP IGD map/unmap on Full Node upgrade/downgrade
 * - Acoustic 16-ary FSK modem (last-resort offline card transfer)
 * - Ephemeral local APK HTTP server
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
    private val seenMessageIds = ConcurrentHashMap.newKeySet<String>()
    private val bundlePool = MeshBundlePool(maxPoolBytes = 5L * 1024L * 1024L)
    private val bleBeaconCount = AtomicInteger(0)

    @Volatile var onRatchetSessionChanged: ((peerKeyHex: String, sessionJson: String) -> Unit)? = null
    @Volatile var onRevocationReceived: ((revokedPubHex: String, reason: String) -> Unit)? = null
    @Volatile var onUnifiedPushEndpointChanged: ((url: String) -> Unit)? = null

    @Volatile private var localSeedHex: String = ""
    @Volatile private var localProfile: IdentityProfile? = null
    @Volatile private var localPublicTags: List<String> = emptyList()
    @Volatile private var activeInstances: List<InstanceEntry> = emptyList()
    @Volatile private var ghostModeActive: Boolean = false
    @Volatile private var maxResistanceEnabled: Boolean = false
    @Volatile private var movingRecently: Boolean = false
    @Volatile private var forcedTransport: ForcedTransportMode = ForcedTransportMode.AUTO
    @Volatile private var started: Boolean = false
    @Volatile private var dnsFailures: Int = 0
    @Volatile private var tcpDrops: Int = 0
    @Volatile private var tlsResets: Int = 0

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
    private val ntfyTransport = NtfyMailboxTransport()

    private val directTcp by lazy {
        DirectTcpTransport(
            scope = scope,
            onPeerHello = { peer, host, port ->
                val xPub = peer.geohashCell ?: peer.publicKeyHex
                val cleanPeer = peer.copy(geohashCell = null)
                peerX25519[peer.publicKeyHex] = xPub
                peerLanEndpoints[peer.publicKeyHex] = host to port
                recordDiscoveredPeer(cleanPeer)
            },
            onIncomingEnvelope = { envJson, remoteHost ->
                handleIncomingEnvelope(envJson, "LAN ($remoteHost)")
            },
            onDeliveryAck = { msgId ->
                outboxQueue.remove(msgId)
                _delivery.tryEmit(DeliveryUpdate(msgId, DeliveryState.DELIVERED, 0, "Direct LAN"))
                updateCounters()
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
            },
            onIncomingCipherEnvelope = { envJson ->
                handleIncomingEnvelope(envJson, "Nostr relay")
            },
            onRelayAcceptedEvent = { _, msgIdHint ->
                if (!msgIdHint.isNullOrBlank()) {
                    outboxQueue.remove(msgIdHint)
                    _delivery.tryEmit(DeliveryUpdate(msgIdHint, DeliveryState.STORED_IN_MAILBOX, 1, "Nostr relay"))
                    updateCounters()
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
        )
    }

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    val isNativeActive: Boolean
        get() = NativeCryptoBridge.isNativeActive

    fun coreVersionLabel(): String = NativeCryptoBridge.coreVersion()
    fun hardwareAesDetected(): Boolean = NativeCryptoBridge.hardwareAesEnabled()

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

        if (activeInstances.isEmpty()) {
            activeInstances = BundledInstancesLoader.loadFromAssets(ctx)
        }
        val coreLabel = "Rust core ${NativeCryptoBridge.coreVersion()} · " +
            if (NativeCryptoBridge.hardwareAesEnabled()) "HW AES-256-GCM" else "ChaCha20-Poly1305"
        _snapshot.update {
            it.copy(
                coreInfo = coreLabel,
                codedPhySupported = bleAdapter?.isCodedPhySupported == true,
                wifiAwareSupported = wifiAdapter?.isWifiAwareSupported == true,
                gatewayIp = NetworkGatewayHelper.detectGatewayIp(ctx),
                missingPermissions = missingConnectivityLabels(ctx),
            )
        }

        // Wire OutboxRetryWorker hook + schedule background drain.
        OutboxRetryHook.onRetryTick = { triggerImmediateOutboxRetry() }
        OutboxRetryWorker.schedulePeriodic(ctx)

        // Start local LAN listener + mDNS immediately (works with zero internet).
        directTcp.start(4001)
        val listenPort = directTcp.listeningPort.takeIf { it > 0 } ?: 4001
        mdnsBridge?.start(listenPort)

        // Start BLE + GATT server + significant-motion duty-cycle watcher + Wi-Fi Aware / Direct.
        startBleIfAllowed()
        motionWatcher?.arm()
        recomputeDutyCycleAndBattery()
        startWifiAwareAndDirect(ctx)

        // Observe BLE PendingIntent wakeups and UnifiedPush wakeups.
        scope.launch {
            BleMatchBus.events.collect { event ->
                val count = bleBeaconCount.incrementAndGet()
                updateTransport("ble_mesh", true, 0, "Scanning · $count beacons")
                val dev = event.device
                if (dev != null && !ghostModeActive) {
                    val outgoing = bundlePool.drainForRelay(1).firstOrNull()?.payloadBytes ?: ByteArray(0)
                    gattChannel?.exchangeBurst(dev, outgoing) { helloBytes ->
                        if (helloBytes != null && helloBytes.isNotEmpty()) {
                            handleIncomingGattBundle(helloBytes, dev.address.orEmpty())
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

        registerConnectivityWatcher(ctx)

        // Probe internet transports immediately.
        scope.launch {
            refreshReachability()
            if (StunReachabilityProber.hasActiveInternet(ctx) && forcedTransport != ForcedTransportMode.LOCAL_ONLY) {
                nostrTransport.start(activeInstances)
                val overlay = PublicBootstrapProber.probeOverlay(activeInstances)
                updateTransport("dht", overlay.working, overlay.latencyMs, overlay.note)
                pollInternetMailboxes()
                updateEscalation(allEgressDead = false)
                recomputePlainStatus()
            } else {
                updateEscalation(allEgressDead = !StunReachabilityProber.hasActiveInternet(ctx))
            }
        }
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
                updateTransport("wifi_aware", ok, 0, if (ok) "Wi-Fi Aware attached" else "Wi-Fi Aware idle")
            }
        } else if (wa.isWifiDirectSupported) {
            wa.discoverWifiDirectPeers { ok ->
                updateTransport("wifi_aware", ok, 0, if (ok) "Wi-Fi Direct ready" else "Wi-Fi Direct idle")
            }
        } else {
            updateTransport("wifi_aware", wa.hasUsbTetherOrLanInterface(), 0, if (wa.hasUsbTetherOrLanInterface()) "USB/LAN tether active" else "Not supported")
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
        nostrTransport.configureIdentity(seedHex, profile.publicKeyHex)
        if (nostrTransport.connectedCount() > 0 && !ghostModeActive && forcedTransport != ForcedTransportMode.LOCAL_ONLY) {
            nostrTransport.publishPresence(
                displayName = profile.displayName,
                fp = profile.shortFingerprint,
                ed25519Hex = profile.publicKeyHex,
                x25519Hex = profile.x25519PublicKeyHex,
                publicTags = publicTags,
            )
        }
        startBleIfAllowed()
        recomputeDutyCycleAndBattery()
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
                coarseLocationLabel = if (!lanHost.isNullOrBlank()) "LAN ($lanHost)" else "Invite card",
                hopCount = 1,
                isNearbyRadio = !lanHost.isNullOrBlank(),
                isContact = true,
                lastSeenEpochSec = System.currentTimeMillis() / 1000L,
            ),
        )
    }

    override suspend fun refreshPermissionsAndTransports() {
        val ctx = context ?: return
        _snapshot.update { it.copy(missingPermissions = missingConnectivityLabels(ctx)) }
        startBleIfAllowed()
        startWifiAwareAndDirect(ctx)
        val listenPort = directTcp.listeningPort.takeIf { it > 0 } ?: 4001
        if (listenPort > 0) mdnsBridge?.start(listenPort)
        refreshReachability()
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
            scanOk && advOk && gattOk -> "Scanning, advertising & GATT"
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
                        coarseLocationLabel = "BLE nearby ($fromAddr)",
                        hopCount = 1,
                        isNearbyRadio = true,
                        lastSeenEpochSec = System.currentTimeMillis() / 1000L,
                    ),
                )
            }

            else -> if (text.startsWith("{")) {
                handleIncomingEnvelope(text, "BLE GATT")
                bundlePool.addBundle(
                    id = "gatt-${text.hashCode()}",
                    topic = "mesh-relay",
                    payloadBytes = bytes,
                    hopLimit = 2,
                )
                updateCounters()
            }
        }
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
        startBleIfAllowed()
        recomputeDutyCycleAndBattery()
        recomputePlainStatus()
    }

    override suspend fun requestFullNodeUpgrade(): Boolean {
        val ctx = context ?: return fallback.requestFullNodeUpgrade()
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
            updateTransport("nostr", false, 0, "Paused (Local only)")
            updateTransport("ntfy", false, 0, "Paused (Local only)")
            updateTransport("mqtt", false, 0, "Paused (Local only)")
            updateTransport("dht", false, 0, "Paused (Local only)")
        } else if (context != null && StunReachabilityProber.hasActiveInternet(context)) {
            nostrTransport.start(activeInstances)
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
        }
        _snapshot.update { it.copy(missingPermissions = missingConnectivityLabels(ctx)) }
        val result = StunReachabilityProber.probe(ctx, activeInstances)
        updateTransport("stun", result.working, result.medianLatencyMs, result.statusNote)
        _snapshot.update {
            it.copy(
                isOnline = result.online,
                reachability = result.reachability,
                externalAddress = result.externalAddress,
                gatewayIp = result.gatewayIp,
                plainStatusSentence = result.summary,
            )
        }
        if (result.online && forcedTransport != ForcedTransportMode.LOCAL_ONLY) {
            if (nostrTransport.connectedCount() == 0) {
                nostrTransport.start(activeInstances)
            }
            val overlay = PublicBootstrapProber.probeOverlay(activeInstances)
            updateTransport("dht", overlay.working, overlay.latencyMs, overlay.note)
            pollInternetMailboxes()
            updateEscalation(allEgressDead = false)
        } else {
            nostrTransport.stop()
            updateTransport("nostr", false, 0, if (forcedTransport == ForcedTransportMode.LOCAL_ONLY) "Paused (Local only)" else "Offline")
            updateTransport("dht", false, 0, if (forcedTransport == ForcedTransportMode.LOCAL_ONLY) "Paused (Local only)" else "Offline")
            updateTransport("ntfy", false, 0, if (forcedTransport == ForcedTransportMode.LOCAL_ONLY) "Paused (Local only)" else "Offline")
            updateTransport("mqtt", false, 0, if (forcedTransport == ForcedTransportMode.LOCAL_ONLY) "Paused (Local only)" else "Offline")
            updateEscalation(allEgressDead = !result.online)
        }
        recomputePlainStatus()
    }

    private fun updateEscalation(allEgressDead: Boolean) {
        val ctx = context ?: return
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val metered = cm?.isActiveNetworkMetered == true
        val esc = NativeCryptoBridge.classifyAndEscalate(
            dnsMismatch = dnsFailures,
            tcpSynDrop = tcpDrops,
            tlsRst = tlsResets,
            udpDropTcpOk = 0,
            throughputCliff = false,
            allEgressDead = allEgressDead,
            isHelperMobile = metered && _snapshot.value.nodeTier == NodeTier.HELPER,
            activeOrChargingWifi = !metered,
            maxResistance = maxResistanceEnabled,
        )
        _snapshot.update {
            it.copy(
                escalationStage = esc.stage,
                blockingSummary = esc.blockingClass,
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
        val me = localProfile
        val sharedKey = if (isGroup && !groupKeyHex.isNullOrBlank()) {
            groupKeyHex
        } else {
            val peerX = peerX25519[targetKeyOrGroupId] ?: targetKeyOrGroupId
            NativeCryptoBridge.deriveSharedSecretHex(localSeedHex, peerX)
        }
        val existingRatchet = if (!isGroup) ratchetSessions[targetKeyOrGroupId] else null
        var ratchetPayload = ""
        val ct = if (existingRatchet != null) {
            val step = NativeCryptoBridge.ratchetEncryptJson(existingRatchet, body, msgId)
            if (step != null && step.payloadJson.isNotBlank()) {
                ratchetSessions[targetKeyOrGroupId] = step.sessionJson
                onRatchetSessionChanged?.invoke(targetKeyOrGroupId, step.sessionJson)
                ratchetPayload = step.payloadJson
                "dr"
            } else {
                ""
            }
        } else if (sharedKey.length == 64) {
            NativeCryptoBridge.encryptBoxBase64(sharedKey, body, msgId)
        } else {
            ""
        }

        val topic = if (isGroup) "grp-$targetKeyOrGroupId" else "dm-${targetKeyOrGroupId.take(16)}"
        var deliveryState = DeliveryState.QUEUED
        var label = "Outbox"
        var copies = 0

        if (ct.isNotBlank()) {
            val envelope = buildJsonObject {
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
                if (ratchetPayload.isNotBlank()) put("ratchet", ratchetPayload)
            }.toString()

            val lan = if (!isGroup) peerLanEndpoints[targetKeyOrGroupId] else null
            val lanSent = if (lan != null) directTcp.sendEnvelope(lan.first, lan.second, envelope) else false
            if (lanSent) copies += 1

            // Carry forward in bounded SCF pool so offline BLE encounters can relay.
            bundlePool.addBundle(msgId, topic, envelope.toByteArray(Charsets.UTF_8), hopLimit = 3)

            var relaySent = false
            var ntfySent = false
            var mqttSent = false
            var nodeSent = false

            if (forcedTransport != ForcedTransportMode.LOCAL_ONLY) {
                if (forcedTransport != ForcedTransportMode.NTFY_DOH) {
                    relaySent = nostrTransport.publishEncryptedEnvelope(topic, msgId, envelope)
                    if (relaySent) copies += 1
                }
                if (forcedTransport == ForcedTransportMode.NTFY_DOH || forcedTransport == ForcedTransportMode.TOR_SOCKS5 || !relaySent) {
                    val (ok, base) = ntfyTransport.publishBlob(activeInstances, topic, envelope)
                    ntfySent = ok
                    updateTransport("ntfy", ok, 0, if (ok) "Mailbox active ($base)" else base)
                    if (ok) copies += 1
                }
                if (!relaySent && !ntfySent && forcedTransport == ForcedTransportMode.AUTO) {
                    val (ok, broker) = MqttCarrierTransport.publishOnce(activeInstances, topic, envelope)
                    mqttSent = ok
                    updateTransport("mqtt", ok, 0, if (ok) "Published via $broker" else broker)
                    if (ok) copies += 1
                }
                pairedNodeEndpoints.values.forEach { (host, port) ->
                    if (directTcp.putMailboxOnNode(host, port, topic, envelope)) {
                        nodeSent = true
                        copies += 1
                    }
                }
            }

            when {
                lanSent -> {
                    deliveryState = DeliveryState.HANDED_TO_NETWORK
                    label = "Direct LAN"
                }

                relaySent -> {
                    deliveryState = DeliveryState.STORED_IN_MAILBOX
                    label = if (forcedTransport == ForcedTransportMode.TOR_SOCKS5) "Nostr (Tor)" else "Nostr relay"
                }

                ntfySent -> {
                    deliveryState = DeliveryState.STORED_IN_MAILBOX
                    label = if (forcedTransport == ForcedTransportMode.TOR_SOCKS5) "ntfy (Tor)" else "ntfy mailbox"
                }

                nodeSent -> {
                    deliveryState = DeliveryState.STORED_IN_MAILBOX
                    label = "Personal node"
                }

                mqttSent -> {
                    deliveryState = DeliveryState.HANDED_TO_NETWORK
                    label = "MQTT broker"
                }

                else -> {
                    outboxQueue[msgId] = QueuedOutboxItem(
                        msgId = msgId,
                        threadId = threadId,
                        targetKeyOrGroupId = targetKeyOrGroupId,
                        isGroup = isGroup,
                        topic = topic,
                        envelopeJson = envelope,
                        attempts = 1,
                        nextRetryEpochSec = nowSec + 15L,
                    )
                    tcpDrops += 1
                    context.let { OutboxRetryWorker.enqueueImmediate(it) }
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

    override suspend fun triggerImmediateOutboxRetry(): Int {
        val now = System.currentTimeMillis() / 1000L
        var remaining = 0
        outboxQueue.values.toList().forEach { item ->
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
                outboxQueue.remove(item.msgId)
                _delivery.tryEmit(
                    DeliveryUpdate(
                        item.msgId,
                        DeliveryState.STORED_IN_MAILBOX,
                        1,
                        when {
                            relayOk -> "Nostr relay"
                            ntfyOk -> "ntfy mailbox"
                            else -> "Personal node"
                        },
                    ),
                )
            } else {
                item.attempts += 1
                val backoff = (15L shl item.attempts.coerceAtMost(6)).coerceAtMost(900L)
                item.nextRetryEpochSec = now + backoff + (0..7).random()
                remaining += 1
            }
        }
        updateCounters()
        return remaining
    }

    private suspend fun pollInternetMailboxes() {
        val me = localProfile ?: return
        if (forcedTransport == ForcedTransportMode.LOCAL_ONLY) return
        val topics = buildList {
            add("dm-${me.publicKeyHex.take(16)}")
            groupKeys.keys.forEach { add("grp-$it") }
        }
        var anyOk = false
        for (t in topics) {
            val blobs = ntfyTransport.pollTopic(activeInstances, t)
            if (blobs.isNotEmpty()) {
                anyOk = true
                blobs.forEach { handleIncomingEnvelope(it, "ntfy mailbox") }
            }
        }
        updateTransport("ntfy", anyOk || activeInstances.any { it.kind == "ntfy" }, 0, if (anyOk) "Synced mailbox" else "Ready (ntfy)")
    }

    override suspend fun syncNodeMailboxes(): Int {
        val me = localProfile ?: return 0
        val topics = buildList {
            add("dm-${me.publicKeyHex.take(16)}")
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

    override suspend fun importOfflineBundle(bundleText: String): Int {
        var count = 0
        bundleText.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
            when {
                line.startsWith("{") -> {
                    handleIncomingEnvelope(line, "Offline .wcbundle")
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

        if (type == "ack") {
            val ackId = obj["target_msg_id"]?.jsonPrimitive?.content ?: msgId
            val sender = obj["sender"]?.jsonPrimitive?.content.orEmpty()
            val sig = obj["sig"]?.jsonPrimitive?.content.orEmpty()
            val msgHex = "ack:$ackId".toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
            if (sender.length == 64 && sig.length == 128 &&
                (!NativeCryptoBridge.isNativeActive || NativeCryptoBridge.ed25519VerifyHex(sender, msgHex, sig))
            ) {
                outboxQueue.remove(ackId)
                _delivery.tryEmit(DeliveryUpdate(ackId, DeliveryState.DELIVERED, 1, transportLabel))
                updateCounters()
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
        val me = localProfile ?: return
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
            val sess = ratchetSessions[senderKey] ?: return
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

        // Emit signed DeliveryAck back over Nostr / ntfy so sender gets cryptographic receipt.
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
        startBleIfAllowed()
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
                    refreshReachability()
                    triggerImmediateOutboxRetry()
                    syncNodeMailboxes()
                }
            }

            override fun onLost(network: Network) {
                scope.launch { refreshReachability() }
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
        recomputeDutyCycleAndBattery()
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
        val activeRelays = snap.internetBridgesKnown
        val lanUp = snap.transports.any { it.id == "direct_ip" && it.working }
        val bleUp = snap.transports.any { it.id == "ble_mesh" && it.working }
        val sentence = when {
            ghostModeActive -> "Ghost mode is on. Your phone is hidden from nearby discovery."
            forcedTransport == ForcedTransportMode.LOCAL_ONLY -> "Local-only mode active. Using Wi-Fi and Bluetooth only."
            forcedTransport == ForcedTransportMode.TOR_SOCKS5 -> "Routing internet traffic via local Tor SOCKS5 (127.0.0.1:9050)."
            activeRelays > 0 && (lanUp || bleUp) -> "Online via $activeRelays relays and active on local mesh."
            activeRelays > 0 -> "Online via $activeRelays public relays."
            lanUp || bleUp -> "Local mesh active (${listOfNotNull("Wi-Fi LAN".takeIf { lanUp }, "Bluetooth".takeIf { bleUp }).joinToString(" + ")}). No internet."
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
            missing += "Microphone (acoustic offline share)"
        }
        return missing
    }

    private fun defaultTransportRows(): List<TransportStatusItem> = listOf(
        TransportStatusItem("direct_ip", "Direct TCP / LAN", 1, false, statusNote = "Starting…"),
        TransportStatusItem("mdns", "Local Wi-Fi (mDNS)", 1, false, statusNote = "Starting…"),
        TransportStatusItem("ble_mesh", "Bluetooth mesh", 1, false, statusNote = "Checking permission…"),
        TransportStatusItem("wifi_aware", "Wi-Fi Aware / Direct", 1, false, statusNote = "Checking…"),
        TransportStatusItem("nostr", "Public relays (Nostr)", 2, false, statusNote = "Connecting…"),
        TransportStatusItem("ntfy", "HTTPS mailbox (ntfy)", 3, false, statusNote = "Ready"),
        TransportStatusItem("mqtt", "Public broker (MQTT)", 3, false, statusNote = "Standby"),
        TransportStatusItem("dht", "Internet overlay (DHT)", 2, false, statusNote = "Checking…"),
        TransportStatusItem("stun", "STUN reachability", 1, false, statusNote = "Checking…"),
    )
}
