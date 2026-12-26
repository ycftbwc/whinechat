package com.whinechat.network

import com.whinechat.model.InstanceEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.TimeUnit

data class BootstrapProbeResult(
    val working: Boolean,
    val latencyMs: Int,
    val note: String,
)

/**
 * Lightweight real liveness probe for Mainline DHT (BEP-5 UDP ping) and
 * public `ntfy` HTTP endpoints from `instances.json`.
 */
object PublicBootstrapProber {
    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    suspend fun probeOverlay(instances: List<InstanceEntry>): BootstrapProbeResult = withContext(Dispatchers.IO) {
        val dht = instances.firstOrNull { it.enabled && it.kind == "mainline_dht" }
        val dhtOk = dht?.let { probeDhtPing(it.address) }
        val ntfy = instances.firstOrNull { it.enabled && it.kind == "ntfy" && it.address.startsWith("https://") }
        val ntfyOk = ntfy?.let { probeHttpsHead(it.address) }

        val parts = mutableListOf<String>()
        var working = false
        var bestRtt = 0
        if (dhtOk != null) {
            working = true
            bestRtt = dhtOk
            parts += "DHT ${dhtOk}ms"
        }
        if (ntfyOk != null) {
            working = true
            if (bestRtt == 0 || ntfyOk < bestRtt) bestRtt = ntfyOk
            parts += "ntfy ${ntfyOk}ms"
        }
        if (working) {
            BootstrapProbeResult(true, bestRtt, parts.joinToString(" · "))
        } else {
            BootstrapProbeResult(false, 0, "Unreachable")
        }
    }

    private fun probeDhtPing(hostPort: String): Int? = runCatching {
        val idx = hostPort.lastIndexOf(':')
        if (idx <= 0) return@runCatching null
        val host = hostPort.substring(0, idx)
        val port = hostPort.substring(idx + 1).toIntOrNull() ?: return@runCatching null
        val payload = "d1:ad2:id20:abcdefghij0123456789e1:q4:ping1:t2:aa1:y1:qe".toByteArray(Charsets.ISO_8859_1)
        val startNs = System.nanoTime()
        DatagramSocket().use { sock ->
            sock.soTimeout = 2_000
            sock.send(DatagramPacket(payload, payload.size, InetAddress.getByName(host), port))
            val buf = ByteArray(256)
            val resp = DatagramPacket(buf, buf.size)
            sock.receive(resp)
            if (resp.length > 0 && buf[0] == 'd'.code.toByte()) {
                ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
            } else {
                null
            }
        }
    }.getOrNull()

    private fun probeHttpsHead(url: String): Int? = runCatching {
        val req = Request.Builder().url(url).head().build()
        val startNs = System.nanoTime()
        http.newCall(req).execute().use { resp ->
            if (resp.code in 200..499) {
                ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
            } else {
                null
            }
        }
    }.getOrNull()
}
