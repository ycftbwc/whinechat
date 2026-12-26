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
) {
    private val json = Json { ignoreUnknownKeys = true }
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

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
                    onPeerHello(peer.copy(geohashCell = xPub), remoteHost, port)
                }

                "msg" -> {
                    onIncomingEnvelope(line, remoteHost)
                    val ackId = obj["id"]?.jsonPrimitive?.content
                    if (!ackId.isNullOrBlank()) {
                        runCatching {
                            val out = PrintWriter(s.getOutputStream(), true)
                            out.println(
                                buildJsonObject {
                                    put("type", "ack")
                                    put("id", ackId)
                                }.toString(),
                            )
                        }
                    }
                }

                "ack" -> {
                    val msgId = obj["id"]?.jsonPrimitive?.content ?: return
                    onDeliveryAck(msgId)
                }
            }
        }
    }

    suspend fun sendHello(
        host: String,
        port: Int,
        ed25519Hex: String,
        x25519Hex: String,
        displayName: String,
        shortFingerprint: String,
        publicTags: List<String>,
    ): Boolean = withContext(Dispatchers.IO) {
        val frame = buildJsonObject {
            put("type", "hello")
            put("ed25519", ed25519Hex)
            put("x25519", x25519Hex)
            put("name", displayName)
            put("fp", shortFingerprint)
            put("port", listeningPort.takeIf { it > 0 } ?: 4001)
            put("tags", buildJsonArray { publicTags.take(12).forEach { add(it) } })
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
