package com.whinechat.network

import com.whinechat.model.InstanceEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

data class YggdrasilStatus(
    val hasLocalOverlay: Boolean,
    val reachablePublicPeers: Int,
    val note: String,
)

/**
 * Detects an active local Yggdrasil IPv6 overlay (`200::/7`) interface and
 * probes bundled public Yggdrasil peering endpoints from `instances.json`.
 */
object YggdrasilPeerAdapter {
    fun isYggdrasilIpv6(addr: ByteArray): Boolean {
        if (addr.size != 16) return false
        val first = addr[0].toInt() and 0xFF
        return (first and 0xFE) == 0x02 // 0200::/7
    }

    fun detectLocalOverlayAddress(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet6Address>()
            .firstOrNull { isYggdrasilIpv6(it.address) }
            ?.hostAddress
    }.getOrNull()

    suspend fun probePeers(instances: List<InstanceEntry>): YggdrasilStatus = withContext(Dispatchers.IO) {
        val local = detectLocalOverlayAddress()
        val candidates = instances.filter { it.enabled && it.kind == "yggdrasil" }.take(3)
        var okCount = 0
        for (c in candidates) {
            val rest = c.address.substringAfter("://").substringBefore('?')
            if (rest.startsWith("[")) continue
            val idx = rest.lastIndexOf(':')
            if (idx <= 0) continue
            val host = rest.substring(0, idx)
            val port = rest.substring(idx + 1).toIntOrNull() ?: continue
            val reachable = runCatching {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), 2_000)
                    true
                }
            }.getOrDefault(false)
            if (reachable) okCount += 1
        }
        val note = when {
            local != null -> "Overlay active ($local)"
            okCount > 0 -> "$okCount peer(s) reachable"
            else -> "Standby"
        }
        YggdrasilStatus(local != null, okCount, note)
    }
}
