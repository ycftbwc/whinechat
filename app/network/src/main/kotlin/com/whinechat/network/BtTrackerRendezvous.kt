package com.whinechat.network

import com.whinechat.model.InstanceEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.DatagramPacket
import java.net.DatagramSocket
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
 * BitTorrent public tracker rendezvous client (BEP-15 UDP `connect` + HTTP
 * scrape/announce) using bundled `ngosang/trackerslist` endpoints keyed on
 * truncated rendezvous topic hashes.
 */
object BtTrackerRendezvous {
    private const val BEP15_MAGIC = 0x41727101980L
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
        val peerId = "-WC0600-012345678901".toByteArray(Charsets.ISO_8859_1)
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
        val marker = "5:peers".toByteArray(Charsets.ISO_8859_1)
        val idx = indexOfSubarray(body, marker)
        if (idx < 0) return emptyList()
        var pos = idx + marker.size
        var len = 0
        while (pos < body.size && body[pos] in '0'.code.toByte()..'9'.code.toByte()) {
            len = len * 10 + (body[pos] - '0'.code.toByte())
            pos += 1
        }
        if (pos >= body.size || body[pos] != ':'.code.toByte() || len <= 0) return emptyList()
        pos += 1
        val end = (pos + len).coerceAtMost(body.size)
        val out = mutableListOf<Pair<String, Int>>()
        while (pos + 6 <= end) {
            val ip = (0 until 4).joinToString(".") { (body[pos + it].toInt() and 0xFF).toString() }
            val port = ((body[pos + 4].toInt() and 0xFF) shl 8) or (body[pos + 5].toInt() and 0xFF)
            if (port in 1..65535 && !ip.startsWith("0.")) out += ip to port
            pos += 6
        }
        return out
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

    suspend fun probeTrackers(
        instances: List<InstanceEntry>,
        infoHashHex: String,
        listenPort: Int = 4001,
        onDiscoveredPeerEndpoint: (String, Int) -> Unit = { _, _ -> },
    ): TrackerProbeResult =
        withContext(Dispatchers.IO) {
            val list = instances.filter { it.enabled && it.kind == "bt_tracker" }.take(4)
            if (list.isEmpty()) return@withContext TrackerProbeResult(false, 0, "No trackers enabled")

            val rng = SecureRandom()
            val ih = hexTo20Bytes(infoHashHex)
            for (tr in list) {
                val addr = tr.address.trim()
                if (addr.startsWith("udp://")) {
                    val hp = addr.removePrefix("udp://").substringBefore('/')
                    val idx = hp.lastIndexOf(':')
                    if (idx > 0) {
                        val host = hp.substring(0, idx)
                        val port = hp.substring(idx + 1).toIntOrNull() ?: continue
                        val res = runCatching {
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
                        if (res != null) return@withContext TrackerProbeResult(true, res, "UDP tracker")
                    }
                } else if (addr.startsWith("http://") || addr.startsWith("https://")) {
                    val res = runCatching {
                        val ihParam = infoHashHex.take(40).chunked(2).joinToString("") { "%$it" }
                        val sep = if ('?' in addr) "&" else "?"
                        val url = "${addr}${sep}info_hash=$ihParam&peer_id=-WC0600-012345678901&port=$listenPort&compact=1"
                        val startNs = System.nanoTime()
                        http.newCall(Request.Builder().url(url).get().build()).execute().use { r ->
                            if (r.code in 200..499) {
                                val rtt = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
                                r.body?.bytes()?.let { body ->
                                    parseHttpCompactPeers(body).take(16).forEach { (h, p) -> onDiscoveredPeerEndpoint(h, p) }
                                }
                                rtt
                            } else {
                                null
                            }
                        }
                    }.getOrNull()
                    if (res != null) return@withContext TrackerProbeResult(true, res, "HTTP tracker")
                }
            }
            TrackerProbeResult(false, 0, "Trackers unreachable")
        }
}
