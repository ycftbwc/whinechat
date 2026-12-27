package com.whinechat.network

import java.util.concurrent.ConcurrentHashMap

data class CarriedBundle(
    val id: String,
    val topic: String,
    val payloadBytes: ByteArray,
    val hopLimit: Int,
    val createdEpochSec: Long,
    val expiresEpochSec: Long,
)

/**
 * Bounded Store-Carry-Forward (SCF) pool for Helper phones. Supports custom
 * byte budgets or unlimited (`<= 0L`, capped only by a generous 512 MiB memory
 * safety guard), TTL expiration, hop decrementing, deduplication, and oldest-
 * first fair eviction.
 */
class MeshBundlePool(
    @Volatile var maxPoolBytes: Long = 5L * 1024L * 1024L,
) {
    private val unlimitedSafetyCeilingBytes = 512L * 1024L * 1024L
    private val bundles = ConcurrentHashMap<String, CarriedBundle>()
    @Volatile var totalBytesCarriedToday: Long = 0L
        private set
    @Volatile var totalCountCarried: Int = 0
        private set

    fun updateMaxPoolBytes(bytes: Long) {
        maxPoolBytes = bytes.coerceAtLeast(0L)
    }

    private fun effectiveMaxBytes(): Long =
        if (maxPoolBytes <= 0L) unlimitedSafetyCeilingBytes else maxPoolBytes

    @Synchronized
    fun addBundle(
        id: String,
        topic: String,
        payloadBytes: ByteArray,
        hopLimit: Int = 3,
        ttlSec: Long = 86_400L,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): Boolean {
        pruneExpired(nowSec)
        if (id.isBlank() || hopLimit <= 0 || payloadBytes.isEmpty()) return false
        if (bundles.containsKey(id)) return false
        val size = payloadBytes.size.toLong()
        val limit = effectiveMaxBytes()
        if (size > limit) return false

        while (currentPoolBytes() + size > limit) {
            val victim = bundles.values.minByOrNull { it.createdEpochSec } ?: break
            bundles.remove(victim.id)
        }
        bundles[id] = CarriedBundle(
            id = id,
            topic = topic,
            payloadBytes = payloadBytes,
            hopLimit = hopLimit,
            createdEpochSec = nowSec,
            expiresEpochSec = nowSec + ttlSec,
        )
        totalBytesCarriedToday += size
        totalCountCarried += 1
        return true
    }

    @Synchronized
    fun drainForRelay(maxCount: Int = 20, nowSec: Long = System.currentTimeMillis() / 1000L): List<CarriedBundle> {
        pruneExpired(nowSec)
        return bundles.values
            .filter { it.hopLimit > 0 }
            .sortedBy { it.createdEpochSec }
            .take(maxCount)
    }

    @Synchronized
    fun decrementHop(id: String) {
        val cur = bundles[id] ?: return
        if (cur.hopLimit <= 1) {
            bundles.remove(id)
        } else {
            bundles[id] = cur.copy(hopLimit = cur.hopLimit - 1)
        }
    }

    @Synchronized
    fun pruneExpired(nowSec: Long = System.currentTimeMillis() / 1000L): Int {
        val expired = bundles.entries.filter { it.value.expiresEpochSec <= nowSec }.map { it.key }
        expired.forEach { bundles.remove(it) }
        return expired.size
    }

    fun currentCount(): Int = bundles.size

    fun currentPoolBytes(): Long = bundles.values.sumOf { it.payloadBytes.size.toLong() }
}
