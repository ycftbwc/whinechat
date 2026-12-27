package com.whinechat.network

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Splits oversized encrypted envelopes into deduplicated, MTU-safe JSON chunk
 * frames for constrained carriers (BLE GATT 480 B, Reticulum 420 B, LoRa 210 B)
 * and reassembles them out-of-order with duplicate suppression and TTL pruning.
 */
object EnvelopeChunker {
    fun chunk(envelopeJson: String, msgId: String, maxChunkBytes: Int): List<ByteArray> {
        val raw = envelopeJson.toByteArray(Charsets.UTF_8)
        if (raw.size <= maxChunkBytes) return listOf(raw)
        val orig = msgId.filter { it.isLetterOrDigit() || it == '-' }.take(8).ifBlank { "msg" }
        // Overhead for {"type":"chunk","id":"12345678-c99","orig":"12345678","i":99,"n":99,"d":""} is ~84 B.
        val maxB64Chars = (maxChunkBytes - 88).coerceAtLeast(32)
        val rawSliceBytes = ((maxB64Chars / 4) * 3).coerceAtLeast(16)
        val slices = raw.toList().chunked(rawSliceBytes).map { it.toByteArray() }
        val total = slices.size
        if (total > MAX_CHUNKS) return emptyList()
        return slices.mapIndexed { idx, slice ->
            val b64 = Base64.getEncoder().encodeToString(slice)
            buildJsonObject {
                put("type", "chunk")
                put("id", "$orig-c$idx")
                put("orig", orig)
                put("i", idx)
                put("n", total)
                put("d", b64)
            }.toString().toByteArray(Charsets.UTF_8)
        }
    }

    private data class PendingEntry(
        val total: Int,
        val createdAtMs: Long,
        val parts: ConcurrentHashMap<Int, ByteArray> = ConcurrentHashMap(),
    )

    class Reassembler(
        private val maxPending: Int = 64,
        private val ttlMs: Long = 300_000L,
    ) {
        private val pending = ConcurrentHashMap<String, PendingEntry>()

        fun acceptChunk(obj: JsonObject, nowMs: Long = System.currentTimeMillis()): String? {
            prune(nowMs)
            val orig = obj["orig"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return null
            val idx = obj["i"]?.jsonPrimitive?.intOrNull ?: return null
            val total = obj["n"]?.jsonPrimitive?.intOrNull ?: return null
            val b64 = obj["d"]?.jsonPrimitive?.content ?: return null
            if (total !in 1..MAX_CHUNKS || idx !in 0 until total) return null
            val bytes = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: return null

            val entry = pending.getOrPut(orig) { PendingEntry(total, nowMs) }
            if (entry.total != total) return null
            entry.parts.putIfAbsent(idx, bytes)
            if (entry.parts.size < total) return null

            pending.remove(orig)
            val totalLen = (0 until total).sumOf { entry.parts[it]?.size ?: return null }
            val out = ByteArray(totalLen)
            var offset = 0
            for (i in 0 until total) {
                val part = entry.parts[i] ?: return null
                System.arraycopy(part, 0, out, offset, part.size)
                offset += part.size
            }
            return String(out, Charsets.UTF_8)
        }

        private fun prune(nowMs: Long) {
            pending.entries.removeIf { nowMs - it.value.createdAtMs > ttlMs }
            if (pending.size >= maxPending) {
                val oldest = pending.entries.minByOrNull { it.value.createdAtMs }?.key
                if (oldest != null) pending.remove(oldest)
            }
        }
    }

    const val MAX_CHUNKS = 128
}
