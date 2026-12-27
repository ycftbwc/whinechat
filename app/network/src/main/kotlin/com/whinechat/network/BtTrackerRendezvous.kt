package com.whinechat.network

import com.whinechat.model.InstanceEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

data class TrackerProbeResult(
    val working: Boolean,
    val latencyMs: Int,
    val note: String,
)

/**
 * Full BitTorrent tracker rendezvous client supporting all 4 tracker protocols:
 * - `udp://` (BEP-15 connect + 98-byte announce + compact IPv4 peers)
 * - `http://` & `https://` (BEP-3/23/7 compact IPv4 `5:peers`, compact IPv6 `6:peers6`, and dict peer lists)
 * - `wss://` & `ws://` (WebTorrent JSON announce + WebRTC SDP offer/answer signaling)
 */
object BtTrackerRendezvous {
    private const val BEP15_MAGIC = 0x41727101980L
    private const val PEER_ID = "-WC0700-012345678901"
    private val json = Json { ignoreUnknownKeys = true }
    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    fun encodeUdpConnectRequest(txId: Int): ByteArray =
        ByteBuffer.allocate(16)
            .putLong(BEP15_MAGIC)
            .putInt(0) // action=connect
            .putInt(txId)
            .array()

    fun parseUdpConnectResponse(pkt: ByteArray, expectedTxId: Int): Long? {
        if (pkt.size < 16) return null
        val bb = ByteBuffer.wrap(pkt)
        val action = bb.int
        val tx = bb.int
        val connId = bb.long
        return if (action == 0 && tx == expectedTxId) connId else null
    }

    fun encodeUdpAnnounceRequest(
        connId: Long,
        txId: Int,
        infoHash20: ByteArray,
        listenPort: Int,
    ): ByteArray {
        val ih = infoHash20.copyOf(20)
        val peerId = PEER_ID.toByteArray(Charsets.ISO_8859_1)
        return ByteBuffer.allocate(98)
            .putLong(connId)
            .putInt(1) // action=announce
            .putInt(txId)
            .put(ih)
            .put(peerId)
            .putLong(0L) // downloaded
            .putLong(0L) // left
            .putLong(0L) // uploaded
            .putInt(0) // event=none
            .putInt(0) // ip=default
            .putInt(txId xor 0x5743) // key
            .putInt(-1) // num_want=-1 (default)
            .putShort(listenPort.coerceIn(1, 65535).toShort())
            .array()
    }

    fun parseUdpAnnouncePeers(pkt: ByteArray, expectedTxId: Int): List<Pair<String, Int>> {
        if (pkt.size < 20) return emptyList()
        val bb = ByteBuffer.wrap(pkt)
        val action = bb.int
        val tx = bb.int
        if (action != 1 || tx != expectedTxId) return emptyList()
        val out = mutableListOf<Pair<String, Int>>()
        var pos = 20
        while (pos + 6 <= pkt.size) {
            val ip = (0 until 4).joinToString(".") { (pkt[pos + it].toInt() and 0xFF).toString() }
            val port = ((pkt[pos + 4].toInt() and 0xFF) shl 8) or (pkt[pos + 5].toInt() and 0xFF)
            if (port in 1..65535 && !ip.startsWith("0.")) out += ip to port
            pos += 6
        }
        return out
    }

    fun parseHttpCompactPeers(body: ByteArray): List<Pair<String, Int>> {
        val raw = extractBencodeByteString(body, "5:peers") ?: return emptyList()
        val out = mutableListOf<Pair<String, Int>>()
        var pos = 0
        while (pos + 6 <= raw.size) {
            val ip = (0 until 4).joinToString(".") { (raw[pos + it].toInt() and 0xFF).toString() }
            val port = ((raw[pos + 4].toInt() and 0xFF) shl 8) or (raw[pos + 5].toInt() and 0xFF)
            if (port in 1..65535 && !ip.startsWith("0.")) out += ip to port
            pos += 6
        }
        return out
    }

    fun parseHttpCompactPeersV6(body: ByteArray): List<Pair<String, Int>> {
        val raw = extractBencodeByteString(body, "6:peers6") ?: return emptyList()
        val out = mutableListOf<Pair<String, Int>>()
        var pos = 0
        while (pos + 18 <= raw.size) {
            val addrBytes = raw.copyOfRange(pos, pos + 16)
            val port = ((raw[pos + 16].toInt() and 0xFF) shl 8) or (raw[pos + 17].toInt() and 0xFF)
            val ip = runCatching { Inet6Address.getByAddress(addrBytes).hostAddress }.getOrNull()
            if (!ip.isNullOrBlank() && port in 1..65535 && ip != "::") {
                out += "[$ip]" to port
            }
            pos += 18
        }
        return out
    }

    fun parseHttpDictPeers(body: ByteArray): List<Pair<String, Int>> {
        val text = String(body, Charsets.ISO_8859_1)
        val idx = text.indexOf("5:peersl")
        if (idx < 0) return emptyList()
        val section = text.substring(idx + 8)
        val out = mutableListOf<Pair<String, Int>>()
        val ipRegex = Regex("""2:ip(\d+):""")
        val portRegex = Regex("""4:porti(\d+)e""")
        var cursor = 0
        while (cursor < section.length) {
            val dictStart = section.indexOf('d', cursor)
            if (dictStart < 0) break
            val dictEnd = section.indexOf('e', dictStart)
            if (dictEnd < 0) break
            val chunk = section.substring(dictStart, dictEnd + 1)
            val ipMatch = ipRegex.find(chunk)
            val portMatch = portRegex.find(chunk)
            if (ipMatch != null && portMatch != null) {
                val ipLen = ipMatch.groupValues[1].toIntOrNull() ?: 0
                val ipStart = ipMatch.range.last + 1
                if (ipLen in 2..45 && ipStart + ipLen <= chunk.length) {
                    val ip = chunk.substring(ipStart, ipStart + ipLen)
                    val port = portMatch.groupValues[1].toIntOrNull() ?: 0
                    if (port in 1..65535) out += ip to port
                }
            }
            cursor = dictEnd + 1
            if (cursor < section.length && section[cursor] == 'e') break
        }
        return out
    }

    fun buildWebTorrentAnnounceJson(
        infoHashHex: String,
        peerId: String = PEER_ID,
        sdpOffer: String? = null,
    ): String {
        val ihBytes = hexTo20Bytes(infoHashHex)
        val ihLatin1 = String(ihBytes, Charsets.ISO_8859_1)
        return buildJsonObject {
            put("action", "announce")
            put("info_hash", ihLatin1)
            put("peer_id", peerId)
            put("numwant", 8)
            put("event", "started")
            if (!sdpOffer.isNullOrBlank()) {
                put(
                    "offers",
                    buildJsonArray {
                        addJsonObject {
                            put("offer_id", "wc-${System.currentTimeMillis() and 0xFFFF}")
                            put("offer", buildJsonObject { put("type", "offer"); put("sdp", sdpOffer) })
                        }
                    },
                )
            }
        }.toString()
    }

    fun parseWebTorrentResponse(
        jsonText: String,
        onWebRtcOffer: (String) -> Unit = {},
        onPeerEndpoint: (String, Int) -> Unit = { _, _ -> },
    ): Boolean {
        val obj = runCatching { json.parseToJsonElement(jsonText).jsonObject }.getOrNull() ?: return false
        var handled = false
        obj["offer"]?.jsonObject?.get("sdp")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }?.let { sdp ->
            val from = obj["peer_id"]?.jsonPrimitive?.content.orEmpty().ifBlank { "webtorrent-peer" }
            val env = buildJsonObject {
                put("type", "webrtc_offer")
                put("id", "wt-${from.take(12)}-${System.currentTimeMillis()}")
                put("from", from)
                put("sdp", sdp)
            }.toString()
            onWebRtcOffer(env)
            handled = true
        }
        obj["answer"]?.jsonObject?.get("sdp")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }?.let { sdp ->
            val from = obj["peer_id"]?.jsonPrimitive?.content.orEmpty().ifBlank { "webtorrent-peer" }
            val env = buildJsonObject {
                put("type", "webrtc_answer")
                put("id", "wta-${from.take(12)}-${System.currentTimeMillis()}")
                put("from", from)
                put("sdp", sdp)
            }.toString()
            onWebRtcOffer(env)
            handled = true
        }
        obj["peers"]?.let { peersEl ->
            runCatching {
                peersEl.jsonArray.forEach { p ->
                    val po = p.jsonObject
                    val ip = po["ip"]?.jsonPrimitive?.content.orEmpty()
                    val port = po["port"]?.jsonPrimitive?.intOrNull ?: 0
                    if (ip.isNotBlank() && port in 1..65535) {
                        onPeerEndpoint(ip, port)
                        handled = true
                    }
                }
            }
        }
        return handled || obj.containsKey("interval") || obj.containsKey("complete")
    }

    private fun extractBencodeByteString(body: ByteArray, markerStr: String): ByteArray? {
        val marker = markerStr.toByteArray(Charsets.ISO_8859_1)
        val idx = indexOfSubarray(body, marker)
        if (idx < 0) return null
        var pos = idx + marker.size
        if (pos >= body.size || body[pos] !in '0'.code.toByte()..'9'.code.toByte()) return null
        var len = 0
        while (pos < body.size && body[pos] in '0'.code.toByte()..'9'.code.toByte()) {
            len = len * 10 + (body[pos] - '0'.code.toByte())
            pos += 1
        }
        if (pos >= body.size || body[pos] != ':'.code.toByte() || len <= 0) return null
        pos += 1
        val end = (pos + len).coerceAtMost(body.size)
        return body.copyOfRange(pos, end)
    }

    private fun indexOfSubarray(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun hexTo20Bytes(hex: String): ByteArray {
        val clean = hex.trim()
        val out = ByteArray(20)
        for (i in 0 until 20) {
            val pos = i * 2
            if (pos + 2 <= clean.length) {
                out[i] = clean.substring(pos, pos + 2).toIntOrNull(16)?.toByte() ?: 0
            }
        }
        return out
    }

    private fun pickDiverseTrackers(instances: List<InstanceEntry>): List<InstanceEntry> {
        val enabled = instances.filter { it.enabled && it.kind == "bt_tracker" }
        val byScheme = enabled.groupBy { it.address.trim().substringBefore("://").lowercase() }
        val picked = mutableListOf<InstanceEntry>()
        listOf("udp", "https", "http", "wss", "ws").forEach { scheme ->
            byScheme[scheme]?.firstOrNull()?.let { picked += it }
        }
        enabled.filter { it !in picked }.take((4 - picked.size).coerceAtLeast(0)).forEach { picked += it }
        return picked.take(4)
    }

    suspend fun probeTrackers(
        instances: List<InstanceEntry>,
        infoHashHex: String,
        listenPort: Int = 4001,
        onDiscoveredPeerEndpoint: (String, Int) -> Unit = { _, _ -> },
        onWebRtcOfferReceived: (String) -> Unit = {},
    ): TrackerProbeResult = withContext(Dispatchers.IO) {
        val list = pickDiverseTrackers(instances)
        if (list.isEmpty()) return@withContext TrackerProbeResult(false, 0, "No trackers enabled")

        val rng = SecureRandom()
        val ih = hexTo20Bytes(infoHashHex)
        val workingSchemes = mutableListOf<String>()
        var bestRtt = Int.MAX_VALUE
        val nowSec = System.currentTimeMillis() / 1000L

        for (tr in list) {
            val addr = tr.address.trim()
            val scheme = addr.substringBefore("://").lowercase()
            val rtt: Int? = when (scheme) {
                "udp" -> probeUdpTracker(addr, ih, listenPort, rng, onDiscoveredPeerEndpoint)
                "http", "https" -> probeHttpTracker(addr, infoHashHex, listenPort, onDiscoveredPeerEndpoint)
                "wss", "ws" -> probeWebTorrentTracker(addr, infoHashHex, onWebRtcOfferReceived, onDiscoveredPeerEndpoint)
                else -> null
            }
            if (rtt != null) {
                workingSchemes += scheme.uppercase()
                if (rtt < bestRtt) bestRtt = rtt
                NativeCryptoBridge.poolRecordOutcome(tr.id, true, rtt, 256L, nowSec)
            } else {
                NativeCryptoBridge.poolRecordOutcome(tr.id, false, 0, 0L, nowSec)
            }
        }

        if (workingSchemes.isNotEmpty()) {
            val labels = workingSchemes.distinct().joinToString("+")
            TrackerProbeResult(
                working = true,
                latencyMs = if (bestRtt == Int.MAX_VALUE) 0 else bestRtt,
                note = "${workingSchemes.size}/${list.size} trackers ($labels)",
            )
        } else {
            TrackerProbeResult(false, 0, "Trackers unreachable")
        }
    }

    private fun probeUdpTracker(
        addr: String,
        ih: ByteArray,
        listenPort: Int,
        rng: SecureRandom,
        onDiscoveredPeerEndpoint: (String, Int) -> Unit,
    ): Int? {
        val hp = addr.removePrefix("udp://").substringBefore('/')
        val idx = hp.lastIndexOf(':')
        if (idx <= 0) return null
        val host = hp.substring(0, idx)
        val port = hp.substring(idx + 1).toIntOrNull() ?: return null
        return runCatching {
            val tx = rng.nextInt()
            val req = encodeUdpConnectRequest(tx)
            val startNs = System.nanoTime()
            val inet = InetAddress.getByName(host)
            DatagramSocket().use { sock ->
                sock.soTimeout = 2_000
                sock.send(DatagramPacket(req, req.size, inet, port))
                val buf = ByteArray(1024)
                val resp = DatagramPacket(buf, buf.size)
                sock.receive(resp)
                val connId = parseUdpConnectResponse(buf.copyOfRange(0, resp.length), tx)
                    ?: return@runCatching null
                val rtt = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
                val annTx = rng.nextInt()
                val annPkt = encodeUdpAnnounceRequest(connId, annTx, ih, listenPort)
                runCatching {
                    sock.send(DatagramPacket(annPkt, annPkt.size, inet, port))
                    val aResp = DatagramPacket(buf, buf.size)
                    sock.receive(aResp)
                    parseUdpAnnouncePeers(buf.copyOfRange(0, aResp.length), annTx)
                        .take(16)
                        .forEach { (h, p) -> onDiscoveredPeerEndpoint(h, p) }
                }
                rtt
            }
        }.getOrNull()
    }

    private fun probeHttpTracker(
        addr: String,
        infoHashHex: String,
        listenPort: Int,
        onDiscoveredPeerEndpoint: (String, Int) -> Unit,
    ): Int? = runCatching {
        val ihParam = infoHashHex.take(40).chunked(2).joinToString("") { "%$it" }
        val sep = if ('?' in addr) "&" else "?"
        val url = "${addr}${sep}info_hash=$ihParam&peer_id=$PEER_ID&port=$listenPort&compact=1"
        val startNs = System.nanoTime()
        http.newCall(Request.Builder().url(url).get().build()).execute().use { r ->
            if (r.code !in 200..499) return@runCatching null
            val rtt = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
            r.body?.bytes()?.let { body ->
                val all = parseHttpCompactPeers(body) +
                    parseHttpCompactPeersV6(body) +
                    parseHttpDictPeers(body)
                all.distinct().take(16).forEach { (h, p) -> onDiscoveredPeerEndpoint(h, p) }
            }
            rtt
        }
    }.getOrNull()

    private suspend fun probeWebTorrentTracker(
        addr: String,
        infoHashHex: String,
        onWebRtcOfferReceived: (String) -> Unit,
        onDiscoveredPeerEndpoint: (String, Int) -> Unit,
    ): Int? {
        val done = CompletableDeferred<Int?>()
        val startNs = System.nanoTime()
        val ws = runCatching {
            http.newWebSocket(
                Request.Builder().url(addr).build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send(buildWebTorrentAnnounceJson(infoHashHex))
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        parseWebTorrentResponse(text, onWebRtcOfferReceived, onDiscoveredPeerEndpoint)
                        val rtt = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
                        done.complete(rtt)
                        webSocket.close(1000, "done")
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        done.complete(null)
                    }
                },
            )
        }.getOrNull() ?: return null
        val res = withTimeoutOrNull(2_500L) { done.await() }
        if (res == null) runCatching { ws.close(1000, "timeout") }
        return res
    }
}
