package com.whinechat.network

import com.whinechat.model.PeerSummary

/**
 * Computes anonymized local tag co-occurrence scores from real discovered peers
 * (never hardcoded quick picks) to suggest related interests dynamically.
 */
object CooccurrenceTracker {
    fun suggestRelated(
        myTags: List<String>,
        peers: List<PeerSummary>,
        limit: Int = 6,
    ): List<String> {
        if (myTags.isEmpty() || peers.isEmpty()) return emptyList()
        val mine = myTags.map { it.trim().lowercase() }.toSet()
        val counts = mutableMapOf<String, Pair<String, Int>>()
        for (peer in peers) {
            val peerLower = peer.tags.map { it.trim().lowercase() }.toSet()
            val overlap = peerLower.count { it in mine }
            if (overlap == 0) continue
            for (tag in peer.tags) {
                val clean = tag.trim()
                val key = clean.lowercase()
                if (key.isEmpty() || key in mine) continue
                val prev = counts[key]
                counts[key] = (prev?.first ?: clean) to ((prev?.second ?: 0) + overlap)
            }
        }
        return counts.values
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
    }
}
