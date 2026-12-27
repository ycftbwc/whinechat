package com.whinechat.network

import com.whinechat.model.InstanceEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.SecureRandom

data class DhtProbeResult(
    val working: Boolean,
    val latencyMs: Int,
    val compactPeersFound: Int,
    val note: String,
)

/**
 * Real BitTorrent Mainline DHT BEP-5 UDP client supporting `ping`, `get_peers`,
 * and `announce_peer` keyed on epoch-rotating 20-byte rendezvous info_hashes.
 */
object Bep5DhtClient {
    private val nodeId: ByteArray = ByteArray(20).also { SecureRandom().nextBytes(it) }

    fun encodePing(tx: ByteArray = byteArrayOf('a'.code.toByte(), 'a'.code.toByte())): ByteArray =
        ByteArrayOutputStream(64).apply {
            write("d1:ad2:id20:".toByteArray(Charsets.ISO_8859_1))
            write(nodeId)
            write("e1:q4:ping1:t${tx.size}:".toByteArray(Charsets.ISO_8859_1))
            write(tx)
            write("1:y1:qe".toByteArray(Charsets.ISO_8859_1))
        }.toByteArray()

    fun encodeGetPeers(infoHash20: ByteArray, tx: ByteArray = byteArrayOf('g'.code.toByte(), 'p'.code.toByte())): ByteArray {
        val ih = infoHash20.copyOf(20)
        return ByteArrayOutputStream(96).apply {
            write("d1:ad2:id20:".toByteArray(Charsets.ISO_8859_1))
            write(nodeId)
            write("9:info_hash20:".toByteArray(Charsets.ISO_8859_1))
            write(ih)
            write("e1:q9:get_peers1:t${tx.size}:".toByteArray(Charsets.ISO_8859_1))
            write(tx)
            write("1:y1:qe".toByteArray(Charsets.ISO_8859_1))
        }.toByteArray()
    }

    fun encodeAnnouncePeer(
        infoHash20: ByteArray,
        port: Int,
        token: ByteArray,
        tx: ByteArray = byteArrayOf('a'.code.toByte(), 'p'.code.toByte()),
    ): ByteArray {
        val ih = infoHash20.copyOf(20)
        return ByteArrayOutputStream(128).apply {
            write("d1:ad2:id20:".toByteArray(Charsets.ISO_8859_1))
            write(nodeId)
            write("12:implied_porti0e9:info_hash20:".toByteArray(Charsets.ISO_8859_1))
            write(ih)
            write("4:porti${port.coerceIn(1, 65535)}e5:token${token.size}:".toByteArray(Charsets.ISO_8859_1))
            write(token)
            write("e1:q13:announce_peer1:t${tx.size}:".toByteArray(Charsets.ISO_8859_1))
            write(tx)
            write("1:y1:qe".toByteArray(Charsets.ISO_8859_1))
        }.toByteArray()
    }

    suspend fun probeAndQueryTopic(
        instances: List<InstanceEntry>,
        topicHex: String,
        listenPort: Int = 4001,
        onDiscoveredRouter: (String) -> Unit = {},
        onDiscoveredPeerEndpoint: (String, Int) -> Unit = { _, _ -> },
    ): DhtProbeResult = withContext(Dispatchers.IO) {
        val routers = instances
            .filter { it.enabled && it.kind == "mainline_dht" }
            .take(3)
            .mapNotNull { parseHostPort(it.address) }
        if (routers.isEmpty()) return@withContext DhtProbeResult(false, 0, 0, "No DHT routers")

        val ih = hexTo20Bytes(topicHex)
        val pingPkt = encodePing()
        val getPeersPkt = encodeGetPeers(ih)
        var bestRtt = 0
        var peerCount = 0
        var anyOk = false

        for ((host, port) in routers) {
            runCatching {
                val addr = InetAddress.getByName(host)
                val startNs = System.nanoTime()
                DatagramSocket().use { sock ->
                    sock.soTimeout = 2_000
                    sock.send(DatagramPacket(pingPkt, pingPkt.size, addr, port))
                    val buf = ByteArray(1024)
                    val resp = DatagramPacket(buf, buf.size)
                    sock.receive(resp)
                    if (resp.length > 0 && buf[0] == 'd'.code.toByte()) {
                        val rtt = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
                        anyOk = true
                        if (bestRtt == 0 || rtt < bestRtt) bestRtt = rtt
                        sock.send(DatagramPacket(getPeersPkt, getPeersPkt.size, addr, port))
                        val gResp = DatagramPacket(buf, buf.size)
                        runCatching {
                            sock.receive(gResp)
                            val rawBytes = buf.copyOfRange(0, gResp.length)
                            val peers = parseCompactValues(rawBytes)
                            peerCount += peers.size
                            peers.take(16).forEach { (h, p) -> onDiscoveredPeerEndpoint(h, p) }
                            parseCompactNodes(rawBytes).take(8).forEach(onDiscoveredRouter)
                            parseToken(rawBytes)?.let { token ->
                                val annPkt = encodeAnnouncePeer(ih, listenPort, token)
                                runCatching { sock.send(DatagramPacket(annPkt, annPkt.size, addr, port)) }
                            }
                        }
                    }
                }
            }
            if (anyOk && peerCount > 0) break
        }
        if (anyOk) {
            DhtProbeResult(true, bestRtt, peerCount, "OK · $peerCount hits")
        } else {
            DhtProbeResult(false, 0, 0, "Unreachable")
        }
    }

    /** Parses BEP-5 compact `6:valuesl6:<ip4><port2>...e` entries into `(host, port)`. */
    fun parseCompactValues(bencode: ByteArray): List<Pair<String, Int>> {
        val marker = "6:valuesl".toByteArray(Charsets.ISO_8859_1)
        val idx = indexOfSubarray(bencode, marker)
        if (idx < 0) return emptyList()
        var pos = idx + marker.size
        val out = mutableListOf<Pair<String, Int>>()
        while (pos < bencode.size && bencode[pos] != 'e'.code.toByte()) {
            var len = 0
            while (pos < bencode.size && bencode[pos] in '0'.code.toByte()..'9'.code.toByte()) {
                len = len * 10 + (bencode[pos] - '0'.code.toByte())
                pos += 1
            }
            if (pos >= bencode.size || bencode[pos] != ':'.code.toByte() || len <= 0) break
            pos += 1
            if (pos + len > bencode.size) break
            if (len == 6) {
                val ip = (0 until 4).joinToString(".") { (bencode[pos + it].toInt() and 0xFF).toString() }
                val port = ((bencode[pos + 4].toInt() and 0xFF) shl 8) or (bencode[pos + 5].toInt() and 0xFF)
                if (port in 1..65535 && !ip.startsWith("0.")) out += ip to port
            }
            pos += len
        }
        return out
    }

    /** Extracts BEP-5 `5:token<len>:<bytes>` from a `get_peers` response for `announce_peer`. */
    fun parseToken(bencode: ByteArray): ByteArray? {
        val marker = "5:token".toByteArray(Charsets.ISO_8859_1)
        val idx = indexOfSubarray(bencode, marker)
        if (idx < 0) return null
        var pos = idx + marker.size
        var len = 0
        while (pos < bencode.size && bencode[pos] in '0'.code.toByte()..'9'.code.toByte()) {
            len = len * 10 + (bencode[pos] - '0'.code.toByte())
            pos += 1
        }
        if (pos >= bencode.size || bencode[pos] != ':'.code.toByte() || len <= 0 || len > 128) return null
        pos += 1
        if (pos + len > bencode.size) return null
        return bencode.copyOfRange(pos, pos + len)
    }

    /** Parses BEP-5 compact `5:nodes<len>:<26*N bytes>` entries into `"ip:port"` strings. */
    fun parseCompactNodes(bencode: ByteArray): List<String> {
        val marker = "5:nodes".toByteArray(Charsets.ISO_8859_1)
        val idx = indexOfSubarray(bencode, marker)
        if (idx < 0) return emptyList()
        var pos = idx + marker.size
        var len = 0
        while (pos < bencode.size && bencode[pos] in '0'.code.toByte()..'9'.code.toByte()) {
            len = len * 10 + (bencode[pos] - '0'.code.toByte())
            pos += 1
        }
        if (pos >= bencode.size || bencode[pos] != ':'.code.toByte() || len <= 0) return emptyList()
        pos += 1
        val end = (pos + len).coerceAtMost(bencode.size)
        val out = mutableListOf<String>()
        while (pos + 26 <= end) {
            val ip = (0 until 4).joinToString(".") { (bencode[pos + 20 + it].toInt() and 0xFF).toString() }
            val port = ((bencode[pos + 24].toInt() and 0xFF) shl 8) or (bencode[pos + 25].toInt() and 0xFF)
            if (port in 1..65535 && !ip.startsWith("0.")) {
                out += "$ip:$port"
            }
            pos += 26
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

    private fun parseHostPort(raw: String): Pair<String, Int>? {
        val idx = raw.lastIndexOf(':')
        if (idx <= 0) return null
        val host = raw.substring(0, idx).trim()
        val port = raw.substring(idx + 1).toIntOrNull() ?: return null
        return if (host.isNotBlank() && port in 1..65535) host to port else null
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
}
