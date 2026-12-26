package com.whinechat.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.whinechat.model.InstanceEntry
import com.whinechat.model.ReachabilityClass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.SecureRandom

data class StunProbeResult(
    val online: Boolean,
    val working: Boolean,
    val reachability: ReachabilityClass,
    val externalAddress: String,
    val medianLatencyMs: Int,
    val gatewayIp: String,
    val statusNote: String,
    val summary: String,
)

/**
 * Real RFC 5389 UDP STUN reachability prober using live verified servers from
 * `instances.json` to detect public IPv4/IPv6, CGNAT, or symmetric NAT.
 */
object StunReachabilityProber {
    private val magicCookie = byteArrayOf(0x21, 0x12, 0xA4.toByte(), 0x42)

    fun hasActiveInternet(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(false)

    suspend fun probe(context: Context, instances: List<InstanceEntry>): StunProbeResult = withContext(Dispatchers.IO) {
        val gateway = NetworkGatewayHelper.detectGatewayIp(context)
        if (!hasActiveInternet(context)) {
            return@withContext StunProbeResult(
                online = false,
                working = false,
                reachability = ReachabilityClass.UNKNOWN,
                externalAddress = "",
                medianLatencyMs = 0,
                gatewayIp = gateway,
                statusNote = "Offline",
                summary = "No internet right now — Bluetooth & local Wi-Fi mesh stay ready.",
            )
        }

        val stunServers = instances
            .filter { it.enabled && it.kind == "stun" }
            .take(4)
            .mapNotNull { parseHostPort(it.address) }

        if (stunServers.isEmpty()) {
            return@withContext StunProbeResult(
                online = true,
                working = false,
                reachability = ReachabilityClass.UNKNOWN,
                externalAddress = "",
                medianLatencyMs = 0,
                gatewayIp = gateway,
                statusNote = "No STUN servers enabled",
                summary = "Online, but no STUN servers are enabled to test NAT.",
            )
        }

        val results = coroutineScope {
            stunServers.map { (host, port) ->
                async(Dispatchers.IO) { runSingleStunProbe(host, port) }
            }.awaitAll().filterNotNull()
        }

        if (results.isEmpty()) {
            return@withContext StunProbeResult(
                online = true,
                working = false,
                reachability = ReachabilityClass.BLOCKED,
                externalAddress = "",
                medianLatencyMs = 0,
                gatewayIp = gateway,
                statusNote = "UDP STUN blocked",
                summary = "Internet is active, but direct UDP probes were blocked. Relays remain usable.",
            )
        }

        val mappedIps = results.map { it.first.substringBefore(':') }.toSet()
        val mappedPorts = results.map { it.first.substringAfter(':') }.toSet()
        val latencies = results.map { it.second }.sorted()
        val medianRtt = latencies[latencies.size / 2]
        val ext = results.first().first
        val extIp = ext.substringBefore(':')
        val localIps = localIpv4Addresses()

        val reach = when {
            isCgnat(extIp) -> ReachabilityClass.CGNAT
            mappedPorts.size >= 2 || mappedIps.size >= 2 -> ReachabilityClass.SYMMETRIC_NAT
            extIp in localIps -> ReachabilityClass.PUBLIC_IPV4
            else -> ReachabilityClass.MANUAL_PORT_FORWARD
        }

        val summary = when (reach) {
            ReachabilityClass.PUBLIC_IPV4 -> "Connected directly ($ext · ${medianRtt}ms)."
            ReachabilityClass.CGNAT -> "Connected via carrier NAT ($ext · ${medianRtt}ms). Helper mode recommended."
            ReachabilityClass.SYMMETRIC_NAT -> "Connected behind strict NAT ($ext · ${medianRtt}ms). Relays handle delivery."
            else -> "Connected ($ext · ${medianRtt}ms). Forward port 4001 on your router to be a full node."
        }

        StunProbeResult(
            online = true,
            working = true,
            reachability = reach,
            externalAddress = ext,
            medianLatencyMs = medianRtt,
            gatewayIp = gateway,
            statusNote = "$ext (${medianRtt}ms)",
            summary = summary,
        )
    }

    private fun runSingleStunProbe(host: String, port: Int): Pair<String, Int>? = runCatching {
        val tx = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val req = ByteArray(20)
        req[0] = 0x00
        req[1] = 0x01 // Binding Request
        req[2] = 0x00
        req[3] = 0x00 // Length 0
        System.arraycopy(magicCookie, 0, req, 4, 4)
        System.arraycopy(tx, 0, req, 8, 12)

        val addr = InetAddress.getByName(host)
        val startNs = System.nanoTime()
        DatagramSocket().use { sock ->
            sock.soTimeout = 2_500
            sock.send(DatagramPacket(req, req.size, addr, port))
            val buf = ByteArray(512)
            val resp = DatagramPacket(buf, buf.size)
            sock.receive(resp)
            val rttMs = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
            val mapped = parseXorMappedIpv4(buf.copyOfRange(0, resp.length), tx) ?: return@runCatching null
            mapped to rttMs
        }
    }.getOrNull()

    /** Parses RFC 5389 XOR-MAPPED-ADDRESS (0x0020) IPv4 response. */
    fun parseXorMappedIpv4(pkt: ByteArray, txId: ByteArray): String? {
        if (pkt.size < 20 || txId.size != 12) return null
        if (pkt[0] != 0x01.toByte() || pkt[1] != 0x01.toByte()) return null
        for (i in 0 until 4) {
            if (pkt[4 + i] != magicCookie[i]) return null
        }
        for (i in 0 until 12) {
            if (pkt[8 + i] != txId[i]) return null
        }
        val msgLen = ((pkt[2].toInt() and 0xFF) shl 8) or (pkt[3].toInt() and 0xFF)
        var pos = 20
        val end = (20 + msgLen).coerceAtMost(pkt.size)
        while (pos + 4 <= end) {
            val attrType = ((pkt[pos].toInt() and 0xFF) shl 8) or (pkt[pos + 1].toInt() and 0xFF)
            val attrLen = ((pkt[pos + 2].toInt() and 0xFF) shl 8) or (pkt[pos + 3].toInt() and 0xFF)
            val vStart = pos + 4
            if (vStart + attrLen > pkt.size) break
            if (attrType == 0x0020 && attrLen >= 8 && (pkt[vStart + 1].toInt() and 0xFF) == 0x01) {
                val xPort = ((pkt[vStart + 2].toInt() and 0xFF) shl 8) or (pkt[vStart + 3].toInt() and 0xFF)
                val port = xPort xor 0x2112
                val ip = (0 until 4).joinToString(".") { i ->
                    ((pkt[vStart + 4 + i].toInt() and 0xFF) xor (magicCookie[i].toInt() and 0xFF)).toString()
                }
                return "$ip:$port"
            }
            pos = vStart + ((attrLen + 3) and 3.inv())
        }
        return null
    }

    private fun parseHostPort(addr: String): Pair<String, Int>? {
        val clean = addr.trim()
        val idx = clean.lastIndexOf(':')
        if (idx <= 0) return null
        val host = clean.substring(0, idx)
        val port = clean.substring(idx + 1).toIntOrNull() ?: return null
        return host to port
    }

    private fun isCgnat(ip: String): Boolean {
        val p = ip.split('.').mapNotNull { it.toIntOrNull() }
        return p.size == 4 && p[0] == 100 && p[1] in 64..127
    }

    private fun localIpv4Addresses(): Set<String> = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
            .toSet()
    }.getOrDefault(emptySet())
}
