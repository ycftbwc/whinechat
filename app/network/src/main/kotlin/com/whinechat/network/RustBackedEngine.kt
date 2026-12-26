package com.whinechat.network

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.os.Build
import androidx.core.content.ContextCompat
import com.whinechat.model.ChatMessage
import com.whinechat.model.DeliveryState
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Real Android + Rust-FFI engine orchestrating Direct TCP LAN, mDNS with
 * MulticastLock, BLE Mesh Presence, STUN UDP reachability, persistent Nostr
 * WSS relays (BIP-340 Schnorr signed via Rust `k256`), Mainline DHT / `ntfy`
 * bootstrap probes, and the ephemeral local APK HTTP server.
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
    private val groupKeys = ConcurrentHashMap<String, String>()
    private val seenMessageIds = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var localSeedHex: String = ""
    @Volatile private var localProfile: IdentityProfile? = null
    @Volatile private var localPublicTags: List<String> = emptyList()
    @Volatile private var activeInstances: List<InstanceEntry> = emptyList()
    @Volatile private var ghostModeActive: Boolean = false
    @Volatile private var started: Boolean = false
    @Volatile private var bleBeaconCount: Int = 0

    private val bleAdapter by lazy { context?.let { BleMeshPresenceAdapter(it) } }
    private val wifiAdapter by lazy { context?.let { WifiAwareDirectAdapter(it) } }
    private val apkServer by lazy { context?.let { LocalApkHttpServer(it, scope) } }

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
                _delivery.tryEmit(DeliveryUpdate(msgId, DeliveryState.DELIVERED, 0, "Direct LAN"))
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
                    _delivery.tryEmit(DeliveryUpdate(msgIdHint, DeliveryState.STORED_IN_MAILBOX, 1, "Nostr relay"))
                }
            },
            onStatusChanged = { connected, _, latencyMs, note ->
                updateTransport("nostr", connected > 0, latencyMs, note)
                _snapshot.update { it.copy(internetBridgesKnown = connected) }
                if (connected > 0 && !ghostModeActive) {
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

        // Start local LAN listener + mDNS immediately (works with zero internet).
        directTcp.start(4001)
        val listenPort = directTcp.listeningPort.takeIf { it > 0 } ?: 4001
        mdnsBridge?.start(listenPort)

        // Start BLE when permissions & radio are ready.
        startBleIfAllowed()

        // Watch connectivity changes so moving Wi-Fi/cellular/offline immediately updates transports.
        registerConnectivityWatcher(ctx)

        // Probe internet transports immediately.
        scope.launch {
            refreshReachability()
            if (StunReachabilityProber.hasActiveInternet(ctx)) {
                nostrTransport.start(activeInstances)
                val overlay = PublicBootstrapProber.probeOverlay(activeInstances)
                updateTransport("dht", overlay.working, overlay.latencyMs, overlay.note)
                recomputePlainStatus()
            }
        }
    }

    override suspend fun configureIdentity(seedHex: String, profile: IdentityProfile, publicTags: List<String>) {
        if (context == null) return
        localSeedHex = seedHex
        localProfile = profile
        localPublicTags = publicTags
        ghostModeActive = profile.ghostMode
        nostrTransport.configureIdentity(seedHex, profile.publicKeyHex)
        if (nostrTransport.connectedCount() > 0 && !ghostModeActive) {
            nostrTransport.publishPresence(
                displayName = profile.displayName,
                fp = profile.shortFingerprint,
                ed25519Hex = profile.publicKeyHex,
                x25519Hex = profile.x25519PublicKeyHex,
                publicTags = publicTags,
            )
        }
        startBleIfAllowed()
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
        val listenPort = directTcp.listeningPort.takeIf { it > 0 } ?: 4001
        if (listenPort > 0) mdnsBridge?.start(listenPort)
        refreshReachability()
    }

    private fun startBleIfAllowed() {
        val ble = bleAdapter ?: return
        if (_snapshot.value.meshMode == MeshMode.OFF || ghostModeActive) {
            ble.stop()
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
        val scanOk = ble.startForegroundScan { _, _ ->
            bleBeaconCount += 1
            updateTransport("ble_mesh", true, 0, "Scanning · $bleBeaconCount beacons")
        }
        val slot = System.currentTimeMillis() / 1000L / 900L
        val beaconHex = NativeCryptoBridge.buildBleBeaconHex(localSeedHex.ifBlank { "00".repeat(32) }, slot)
        val beaconBytes = beaconHex.chunked(2).mapNotNull { it.toIntOrNull(16)?.toByte() }.toByteArray()
        val advOk = ble.advertiseRotatingBeacon(beaconBytes)
        val note = when {
            scanOk && advOk -> "Scanning & advertising"
            scanOk -> "Scanning nearby"
            advOk -> "Advertising"
            else -> "Radio unavailable"
        }
        updateTransport("ble_mesh", scanOk || advOk, 0, note)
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
        recomputePlainStatus()
    }

    override suspend fun requestFullNodeUpgrade(): Boolean {
        val ctx = context ?: return fallback.requestFullNodeUpgrade()
        val eligible = _snapshot.value.reachability.canBeFullNode
        if (eligible) {
            _snapshot.update { it.copy(nodeTier = NodeTier.FULL_NODE) }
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
        _snapshot.update { it.copy(nodeTier = NodeTier.HELPER) }
        if (_snapshot.value.meshMode != MeshMode.MESH_PLUS) {
            runCatching { MeshPlusForegroundService.stop(ctx) }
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
        if (result.online) {
            if (nostrTransport.connectedCount() == 0) {
                nostrTransport.start(activeInstances)
            }
            val overlay = PublicBootstrapProber.probeOverlay(activeInstances)
            updateTransport("dht", overlay.working, overlay.latencyMs, overlay.note)
        } else {
            nostrTransport.stop()
            updateTransport("nostr", false, 0, "Offline")
            updateTransport("dht", false, 0, "Offline")
        }
        recomputePlainStatus()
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
        val ct = if (sharedKey.length == 64) {
            NativeCryptoBridge.encryptBoxBase64(sharedKey, body, msgId)
        } else {
            ""
        }

        val topic = if (isGroup) "grp-$targetKeyOrGroupId" else "dm-${targetKeyOrGroupId.take(16)}"
        var deliveryState = DeliveryState.QUEUED
        var label = "Outbox"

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
            }.toString()

            val lan = if (!isGroup) peerLanEndpoints[targetKeyOrGroupId] else null
            val lanSent = if (lan != null) directTcp.sendEnvelope(lan.first, lan.second, envelope) else false
            val relaySent = nostrTransport.publishEncryptedEnvelope(topic, msgId, envelope)

            when {
                lanSent -> {
                    deliveryState = DeliveryState.HANDED_TO_NETWORK
                    label = "Direct LAN"
                }

                relaySent -> {
                    deliveryState = DeliveryState.HANDED_TO_NETWORK
                    label = "Nostr relay"
                }
            }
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
            mailboxCopies = 0,
            createdAtEpochSec = nowSec,
        )
    }

    private fun handleIncomingEnvelope(envelopeJson: String, transportLabel: String) {
        val obj = runCatching { json.parseToJsonElement(envelopeJson).jsonObject }.getOrNull() ?: return
        val msgId = obj["id"]?.jsonPrimitive?.content ?: return
        if (!seenMessageIds.add(msgId)) return
        val senderKey = obj["sender"]?.jsonPrimitive?.content ?: return
        val me = localProfile ?: return
        if (senderKey == me.publicKeyHex) return
        val senderX = obj["senderX"]?.jsonPrimitive?.content?.ifBlank { senderKey } ?: senderKey
        val senderName = obj["senderName"]?.jsonPrimitive?.content ?: "Peer"
        val isGroup = obj["group"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true
        val target = obj["target"]?.jsonPrimitive?.content.orEmpty()
        val ct = obj["ct"]?.jsonPrimitive?.content ?: return
        val seq = obj["seq"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis()
        val ts = obj["ts"]?.jsonPrimitive?.longOrNull ?: (System.currentTimeMillis() / 1000L)

        val keyHex = if (isGroup) {
            groupKeys[target].orEmpty()
        } else {
            peerX25519[senderKey] = senderX
            NativeCryptoBridge.deriveSharedSecretHex(localSeedHex, senderX)
        }
        if (keyHex.length != 64) return
        val body = NativeCryptoBridge.decryptBoxBase64(keyHex, ct, msgId)
        if (body.isBlank()) return

        val threadId = if (isGroup) "grp-$target" else "dm-${senderKey.take(16)}"
        _incoming.tryEmit(
            IncomingEngineMessage(
                threadId = threadId,
                threadTitle = if (isGroup) target else "$senderName#${senderKey.take(4).uppercase()}",
                isGroup = isGroup,
                groupKeyHex = if (isGroup) keyHex else null,
                messageId = msgId,
                senderKeyHex = senderKey,
                senderName = senderName,
                body = body,
                sequenceNumber = seq,
                transportLabel = transportLabel,
                createdAtEpochSec = ts,
            ),
        )
    }

    override suspend fun setMaxCensorshipResistance(enabled: Boolean) {
        if (context == null) {
            fallback.setMaxCensorshipResistance(enabled)
            return
        }
        _snapshot.update { it.copy(escalationStage = if (enabled) 4 else 1) }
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
                    val reachable = runCatching {
                        java.net.Socket().use { s ->
                            s.connect(java.net.InetSocketAddress(parsed.host, parsed.port), 3_000)
                            true
                        }
                    }.getOrDefault(false)
                    Result.success(
                        if (reachable) "Paired and verified node at ${parsed.host}:${parsed.port}"
                        else "Saved node ${parsed.code} (not reachable yet at ${parsed.host}:${parsed.port})",
                    )
                } else {
                    Result.success("Saved node ${parsed.code}. Append @host:port to probe directly.")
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
            if (StunReachabilityProber.hasActiveInternet(context)) {
                nostrTransport.start(activeInstances)
            }
        }
    }

    override suspend fun exportSignedPeerBundle(): String {
        val me = localProfile ?: return fallback.exportSignedPeerBundle()
        return InviteCodec.encodeContactCard(
            ed25519Hex = me.publicKeyHex,
            x25519Hex = me.x25519PublicKeyHex,
            displayName = me.displayName,
            lanHost = directTcp.localLanIp.ifBlank { null },
            lanPort = directTcp.listeningPort.takeIf { it > 0 },
        )
    }

    override fun startLocalApkServer(): String? = apkServer?.start()
    override fun stopLocalApkServer() {
        apkServer?.stop()
    }

    private fun registerConnectivityWatcher(ctx: Context) {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                scope.launch { refreshReachability() }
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
        return missing
    }

    private fun defaultTransportRows(): List<TransportStatusItem> = listOf(
        TransportStatusItem("direct_ip", "Direct TCP / LAN", 1, false, statusNote = "Starting…"),
        TransportStatusItem("mdns", "Local Wi-Fi (mDNS)", 1, false, statusNote = "Starting…"),
        TransportStatusItem("ble_mesh", "Bluetooth mesh", 1, false, statusNote = "Checking permission…"),
        TransportStatusItem("nostr", "Public relays (Nostr)", 2, false, statusNote = "Connecting…"),
        TransportStatusItem("dht", "Internet overlay (DHT / ntfy)", 2, false, statusNote = "Checking…"),
        TransportStatusItem("stun", "STUN reachability", 1, false, statusNote = "Checking…"),
    )
}
