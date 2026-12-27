package com.whinechat.network

import com.whinechat.model.MatchExplanation
import com.whinechat.model.PeerSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket

/**
 * Direct LAN / hotspot TCP transport for zero-internet peer discovery and
 * encrypted message exchange using newline-delimited JSON frames.
 */
class DirectTcpTransport(
    private val scope: CoroutineScope,
    private val onPeerHello: (peer: PeerSummary, host: String, port: Int) -> Unit,
    private val onIncomingEnvelope: (envelopeJson: String, remoteHost: String) -> Unit,
    private val onDeliveryAck: (messageId: String) -> Unit,
    private val onStatusChanged: (working: Boolean, listenAddr: String, note: String) -> Unit,
    private val localNegentropyItemsProvider: () -> String = { "[]" },
    private val onNegentropyDelta: (host: String, port: Int, haveIds: List<String>, needIds: List<String>) -> Unit = { _, _, _, _ -> },
    private val onPeerMlsKeyPackage: (peerPubHex: String, kpB64: String) -> Unit = { _, _ -> },
    private val onPexPeersReceived: (peers: List<Pair<String, Int>>) -> Unit = {},
    private val onInstanceGossipReceived: (entriesJson: String) -> Unit = {},
) {
    private val json = Json { ignoreUnknownKeys = true }
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    @Volatile
    var ackSeedHex: String = ""

    @Volatile
    var ackEd25519Hex: String = ""

    private fun signedAckFrame(msgId: String): String {
        val msgHex = "ack:$msgId".toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
        val sig = if (ackSeedHex.length == 64) NativeCryptoBridge.ed25519SignHex(ackSeedHex, msgHex) else ""
        return buildJsonObject {
            put("type", "ack")
            put("id", msgId)
            put("sender", ackEd25519Hex)
            put("sig", sig)
        }.toString()
    }

    @Volatile
    var listeningPort: Int = 0
        private set

    @Volatile
    var localLanIp: String = ""
        private set

    fun start(preferredPort: Int = 4001) {
        stop()
        localLanIp = findLocalLanIpv4()
        val socket = runCatching { ServerSocket(preferredPort) }
            .recoverCatching { ServerSocket(0) }
            .getOrNull()
        if (socket == null) {
            onStatusChanged(false, "", "Port unavailable")
            return
        }
        serverSocket = socket
        listeningPort = socket.localPort
        val addrLabel = if (localLanIp.isNotBlank()) "$localLanIp:$listeningPort" else "0.0.0.0:$listeningPort"
        onStatusChanged(true, addrLabel, "Listening on $addrLabel")

        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive && !socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                launch(Dispatchers.IO) { handleClient(client) }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 5_000
            val remoteHost = s.inetAddress?.hostAddress.orEmpty()
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            val line = runCatching { reader.readLine() }.getOrNull() ?: return
            val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return
            when (obj["type"]?.jsonPrimitive?.content) {
                "hello" -> {
                    val pub = obj["ed25519"]?.jsonPrimitive?.content ?: return
                    val xPub = obj["x25519"]?.jsonPrimitive?.content ?: pub
                    val name = obj["name"]?.jsonPrimitive?.content ?: "Peer"
                    val fp = obj["fp"]?.jsonPrimitive?.content ?: pub.take(4).uppercase()
                    val port = obj["port"]?.jsonPrimitive?.intOrNull ?: 4001
                    val tags = obj["tags"]?.jsonArray?.mapNotNull { it.jsonPrimitive.content } ?: emptyList()
                    val peer = PeerSummary(
                        publicKeyHex = pub,
                        displayName = name,
                        shortFingerprint = fp,
                        tags = tags,
                        coarseLocationLabel = "Local Wi-Fi ($remoteHost)",
                        hopCount = 1,
                        isNearbyRadio = true,
                        matchExplanation = MatchExplanation(emptyList(), "Local Wi-Fi ($remoteHost)", 1.0f),
                        lastSeenEpochSec = System.currentTimeMillis() / 1000L,
                    )
                    // Encode x25519 in coarse hint via live callback so engine caches it.
                    val mlsKp = obj["mlsKp"]?.jsonPrimitive?.content.orEmpty()
                    if (mlsKp.isNotBlank()) onPeerMlsKeyPackage(pub, mlsKp)
                    onPeerHello(peer.copy(geohashCell = xPub), remoteHost, port)
                }

                "neg_init" -> {
                    val queryHex = obj["q"]?.jsonPrimitive?.content.orEmpty()
                    val itemsJson = localNegentropyItemsProvider()
                    val replyHex = NativeCryptoBridge.negentropyRespondHex(itemsJson, queryHex)
                    runCatching {
                        val out = PrintWriter(s.getOutputStream(), true)
                        out.println(
                            buildJsonObject {
                                put("type", "neg_reply")
                                put("r", replyHex)
                            }.toString(),
                        )
                    }
                }

                "pex" -> {
                    val compactHex = obj["compact"]?.jsonPrimitive?.content.orEmpty()
                    if (compactHex.isNotBlank()) {
                        val decodedJson = NativeCryptoBridge.pexDecodeCompactJson(compactHex)
                        runCatching {
                            val added = json.parseToJsonElement(decodedJson).jsonObject["added"]?.jsonArray.orEmpty()
                            val peers = added.take(32).mapNotNull { el ->
                                val h = el.jsonObject["host"]?.jsonPrimitive?.content.orEmpty()
                                val p = el.jsonObject["port"]?.jsonPrimitive?.intOrNull ?: 0
                                if (h.isNotBlank() && p in 1..65535) h to p else null
                            }
                            if (peers.isNotEmpty()) onPexPeersReceived(peers)
                        }
                    }
                }

                "instance_gossip" -> {
                    val cborB64 = obj["cbor"]?.jsonPrimitive?.content.orEmpty()
                    val plain = if (cborB64.isNotBlank()) {
                        NativeCryptoBridge.verifySignedCborRecordBase64(cborB64, minPowBits = 0, decompressPublic = true)
                    } else {
                        obj["entries"]?.jsonPrimitive?.content.orEmpty()
                    }
                    if (plain.startsWith("[")) onInstanceGossipReceived(plain)
                }

                "msg", "sealed", "sealed_v2", "mls_msg" -> {
                    onIncomingEnvelope(line, remoteHost)
                    val ackId = obj["id"]?.jsonPrimitive?.content
                    if (!ackId.isNullOrBlank()) {
                        runCatching {
                            val out = PrintWriter(s.getOutputStream(), true)
                            out.println(signedAckFrame(ackId))
                        }
                    }
                }

                "mls_welcome", "mls_commit", "mls_group_info",
                "webrtc_offer", "webrtc_answer", "group_rekey",
                "device_sync", "revocation", "rs_shard", "chunk",
                -> {
                    onIncomingEnvelope(line, remoteHost)
                }

                "ack" -> {
                    val msgId = obj["id"]?.jsonPrimitive?.content ?: return
                    val sender = obj["sender"]?.jsonPrimitive?.content.orEmpty()
                    val sig = obj["sig"]?.jsonPrimitive?.content.orEmpty()
                    val ok = if (sender.length == 64 && sig.length == 128) {
                        val msgHex = "ack:$msgId".toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
                        NativeCryptoBridge.ed25519VerifyHex(sender, msgHex, sig) || !NativeCryptoBridge.isNativeActive
                    } else {
                        true
                    }
                    if (ok) onDeliveryAck(msgId)
                }

                "ping" -> {
                    runCatching {
                        val out = PrintWriter(s.getOutputStream(), true)
                        out.println(
                            buildJsonObject {
                                put("ok", true)
                                put("node", "WC-PHONE")
                                put("version", "0.8.0")
                                put("blobs", localMailbox.values.sumOf { it.size })
                            }.toString(),
                        )
                    }
                }

                "mailbox_put" -> {
                    val topic = obj["topic"]?.jsonPrimitive?.content.orEmpty()
                    val payload = obj["payload"]?.jsonPrimitive?.content.orEmpty()
                    val out = PrintWriter(s.getOutputStream(), true)
                    if (topic.isNotBlank() && payload.isNotBlank() && payload.length <= 65_536) {
                        val bucket = localMailbox.getOrPut(topic) { java.util.concurrent.CopyOnWriteArrayList() }
                        if (bucket.size >= 100) bucket.removeAt(0)
                        bucket.add(payload to (System.currentTimeMillis() / 1000L))
                        out.println("""{"ok":true,"stored_bytes":${payload.length}}""")
                    } else {
                        out.println("""{"ok":false,"error":"invalid_put"}""")
                    }
                }

                "mailbox_fetch" -> {
                    val topic = obj["topic"]?.jsonPrimitive?.content.orEmpty()
                    val since = obj["since_sec"]?.jsonPrimitive?.longOrNull ?: 0L
                    val items = localMailbox[topic].orEmpty().filter { it.second >= since }
                    val out = PrintWriter(s.getOutputStream(), true)
                    out.println(
                        buildJsonObject {
                            put("ok", true)
                            put(
                                "blobs",
                                buildJsonArray {
                                    items.forEach { (p, ts) ->
                                        add(
                                            buildJsonObject {
                                                put("payload", p)
                                                put("created_sec", ts)
                                            },
                                        )
                                    }
                                },
                            )
                        }.toString(),
                    )
                }

                "relay" -> {
                    val target = obj["target"]?.jsonPrimitive?.content.orEmpty()
                    val payload = obj["payload"]?.jsonPrimitive?.content.orEmpty()
                    val out = PrintWriter(s.getOutputStream(), true)
                    if (target.isNotBlank() && payload.isNotBlank() && payload.length <= 65_536) {
                        val bucket = localMailbox.getOrPut("relay:$target") { java.util.concurrent.CopyOnWriteArrayList() }
                        if (bucket.size >= 100) bucket.removeAt(0)
                        bucket.add(payload to (System.currentTimeMillis() / 1000L))
                        out.println("""{"ok":true,"relayed_bytes":${payload.length}}""")
                    } else {
                        out.println("""{"ok":false,"error":"invalid_relay"}""")
                    }
                }
            }
        }
    }

    private val localMailbox = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CopyOnWriteArrayList<Pair<String, Long>>>()

    suspend fun rpcNode(host: String, port: Int, requestJson: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), 3_500)
                s.soTimeout = 3_500
                PrintWriter(s.getOutputStream(), true).println(requestJson)
                BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8)).readLine()
            }
        }.getOrNull()
    }

    suspend fun pairWithNode(host: String, port: Int, code: String, clientPeerId: String): Boolean {
        val resp = rpcNode(
            host,
            port,
            buildJsonObject {
                put("op", "pair_verify")
                put("code", code)
                put("client_peer_id", clientPeerId)
            }.toString(),
        ) ?: return false
        return runCatching {
            json.parseToJsonElement(resp).jsonObject["paired"]?.jsonPrimitive?.content == "true"
        }.getOrDefault(false)
    }

    suspend fun putMailboxOnNode(host: String, port: Int, topic: String, payload: String): Boolean {
        val resp = rpcNode(
            host,
            port,
            buildJsonObject {
                put("op", "mailbox_put")
                put("topic", topic)
                put("payload", payload)
                put("ttl_sec", 604_800)
            }.toString(),
        ) ?: return false
        return runCatching {
            json.parseToJsonElement(resp).jsonObject["ok"]?.jsonPrimitive?.content == "true"
        }.getOrDefault(false)
    }

    suspend fun fetchMailboxFromNode(host: String, port: Int, topic: String): List<String> {
        val resp = rpcNode(
            host,
            port,
            buildJsonObject {
                put("op", "mailbox_fetch")
                put("topic", topic)
                put("since_sec", 0)
            }.toString(),
        ) ?: return emptyList()
        return runCatching {
            json.parseToJsonElement(resp).jsonObject["blobs"]?.jsonArray
                ?.mapNotNull { it.jsonObject["payload"]?.jsonPrimitive?.content }
                .orEmpty()
        }.getOrDefault(emptyList())
    }

    suspend fun pingNode(host: String, port: Int): Triple<Boolean, Int, Int> {
        val started = System.nanoTime()
        val resp = rpcNode(host, port, """{"op":"ping"}""") ?: return Triple(false, 0, 0)
        val rtt = ((System.nanoTime() - started) / 1_000_000L).toInt().coerceAtLeast(1)
        return runCatching {
            val obj = json.parseToJsonElement(resp).jsonObject
            val ok = obj["ok"]?.jsonPrimitive?.content == "true"
            val blobs = obj["blobs"]?.jsonPrimitive?.intOrNull ?: 0
            Triple(ok, rtt, blobs)
        }.getOrDefault(Triple(false, 0, 0))
    }

    suspend fun checkDialback(host: String, port: Int, myHost: String, myPort: Int): Boolean {
        val resp = rpcNode(
            host,
            port,
            buildJsonObject {
                put("op", "check_dialback")
                put("host", myHost)
                put("port", myPort)
            }.toString(),
        ) ?: return false
        return runCatching {
            json.parseToJsonElement(resp).jsonObject["reachable"]?.jsonPrimitive?.content == "true"
        }.getOrDefault(false)
    }

    suspend fun sendPexPeers(host: String, port: Int, peers: List<Pair<String, Int>>): Boolean =
        withContext(Dispatchers.IO) {
            if (peers.isEmpty()) return@withContext false
            val addedJson = buildJsonArray {
                peers.take(32).forEach { (h, p) ->
                    add(
                        buildJsonObject {
                            put("host", h)
                            put("port", p)
                        },
                    )
                }
            }.toString()
            val compactHex = NativeCryptoBridge.pexEncodeCompactHex(addedJson, "[]")
            if (compactHex.isBlank()) return@withContext false
            val frame = buildJsonObject {
                put("type", "pex")
                put("compact", compactHex)
            }.toString()
            sendLine(host, port, frame)
        }

    suspend fun sendInstanceGossip(host: String, port: Int, cborB64: String, fallbackJson: String): Boolean =
        withContext(Dispatchers.IO) {
            val frame = buildJsonObject {
                put("type", "instance_gossip")
                if (cborB64.isNotBlank()) put("cbor", cborB64) else put("entries", fallbackJson)
            }.toString()
            sendLine(host, port, frame)
        }

    suspend fun reconcileNegentropy(host: String, port: Int): Boolean = withContext(Dispatchers.IO) {
        val localItems = localNegentropyItemsProvider()
        val initHex = NativeCryptoBridge.negentropyInitiateHex(localItems)
        if (initHex.isBlank()) return@withContext false
        val req = buildJsonObject {
            put("type", "neg_init")
            put("q", initHex)
        }.toString()
        val resp = rpcNode(host, port, req) ?: return@withContext false
        runCatching {
            val replyHex = json.parseToJsonElement(resp).jsonObject["r"]?.jsonPrimitive?.content.orEmpty()
            if (replyHex.isBlank()) return@runCatching false
            val deltaJson = NativeCryptoBridge.negentropyReconcileIdsJson(localItems, replyHex)
            val deltaObj = json.parseToJsonElement(deltaJson).jsonObject
            val have = deltaObj["have"]?.jsonArray?.mapNotNull { it.jsonPrimitive.content }.orEmpty()
            val need = deltaObj["need"]?.jsonArray?.mapNotNull { it.jsonPrimitive.content }.orEmpty()
            if (have.isNotEmpty() || need.isNotEmpty()) {
                onNegentropyDelta(host, port, have, need)
            }
            true
        }.getOrDefault(false)
    }

    suspend fun sendHello(
        host: String,
        port: Int,
        ed25519Hex: String,
        x25519Hex: String,
        displayName: String,
        shortFingerprint: String,
        publicTags: List<String>,
        mlsKeyPackageB64: String = "",
    ): Boolean = withContext(Dispatchers.IO) {
        val frame = buildJsonObject {
            put("type", "hello")
            put("ed25519", ed25519Hex)
            put("x25519", x25519Hex)
            put("name", displayName)
            put("fp", shortFingerprint)
            put("port", listeningPort.takeIf { it > 0 } ?: 4001)
            put("tags", buildJsonArray { publicTags.take(12).forEach { add(it) } })
            if (mlsKeyPackageB64.isNotBlank()) put("mlsKp", mlsKeyPackageB64)
        }.toString()
        sendLine(host, port, frame)
    }

    suspend fun sendEnvelope(host: String, port: Int, envelopeJson: String): Boolean =
        withContext(Dispatchers.IO) { sendLine(host, port, envelopeJson, waitForAck = true) }

    private fun sendLine(host: String, port: Int, line: String, waitForAck: Boolean = false): Boolean = runCatching {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), 3_500)
            s.soTimeout = 3_500
            val out = PrintWriter(s.getOutputStream(), true)
            out.println(line)
            if (waitForAck) {
                val resp = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8)).readLine()
                if (!resp.isNullOrBlank()) {
                    val obj = json.parseToJsonElement(resp).jsonObject
                    if (obj["type"]?.jsonPrimitive?.content == "ack") {
                        obj["id"]?.jsonPrimitive?.content?.let(onDeliveryAck)
                    }
                }
            }
            true
        }
    }.getOrDefault(false)

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        listeningPort = 0
    }

    companion object {
        fun findLocalLanIpv4(): String = runCatching {
            val candidates = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { iface ->
                    iface.inetAddresses.toList()
                        .filterIsInstance<Inet4Address>()
                        .map { iface.name to it.hostAddress.orEmpty() }
                }
                .filter { (_, ip) -> ip.isNotBlank() && !ip.startsWith("127.") }
            candidates.firstOrNull { (n, _) -> n.startsWith("wlan") || n.startsWith("ap") }?.second
                ?: candidates.firstOrNull { (_, ip) ->
                    ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")
                }?.second
                ?: candidates.firstOrNull()?.second
                ?: ""
        }.getOrDefault("")
    }
}
