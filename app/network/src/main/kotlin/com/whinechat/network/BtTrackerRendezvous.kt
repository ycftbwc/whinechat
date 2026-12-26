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

    suspend fun probeTrackers(instances: List<InstanceEntry>, infoHashHex: String): TrackerProbeResult =
        withContext(Dispatchers.IO) {
            val list = instances.filter { it.enabled && it.kind == "bt_tracker" }.take(4)
            if (list.isEmpty()) return@withContext TrackerProbeResult(false, 0, "No trackers enabled")

            val rng = SecureRandom()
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
                            DatagramSocket().use { sock ->
                                sock.soTimeout = 2_000
                                sock.send(DatagramPacket(req, req.size, InetAddress.getByName(host), port))
                                val buf = ByteArray(64)
                                val resp = DatagramPacket(buf, buf.size)
                                sock.receive(resp)
                                if (parseUdpConnectResponse(buf.copyOfRange(0, resp.length), tx) != null) {
                                    ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
                                } else {
                                    null
                                }
                            }
                        }.getOrNull()
                        if (res != null) return@withContext TrackerProbeResult(true, res, "UDP tracker (${res}ms)")
                    }
                } else if (addr.startsWith("http://") || addr.startsWith("https://")) {
                    val res = runCatching {
                        val ihParam = infoHashHex.take(40).chunked(2).joinToString("") { "%$it" }
                        val sep = if ('?' in addr) "&" else "?"
                        val url = "${addr}${sep}info_hash=$ihParam&peer_id=-WC0400-012345678901&port=4001&compact=1"
                        val startNs = System.nanoTime()
                        http.newCall(Request.Builder().url(url).get().build()).execute().use { r ->
                            if (r.code in 200..499) {
                                ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
                            } else {
                                null
                            }
                        }
                    }.getOrNull()
                    if (res != null) return@withContext TrackerProbeResult(true, res, "HTTP tracker (${res}ms)")
                }
            }
            TrackerProbeResult(false, 0, "Trackers unreachable")
        }
}
