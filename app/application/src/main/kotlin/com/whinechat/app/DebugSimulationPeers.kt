package com.whinechat.app

import com.whinechat.model.MatchExplanation
import com.whinechat.model.PeerSummary

/**
 * Sample constellation peers compiled strictly for debug builds so developers
 * and CI screenshot suites can inspect graph/list rendering. Release builds
 * ALWAYS return an empty list (honest cold-start requirement).
 */
object DebugSimulationPeers {
    fun samplePeers(myTags: List<String>): List<PeerSummary> {
        if (!BuildConfig.DEBUG) return emptyList()
        val mine = myTags.map { it.lowercase() }.toSet()
        fun make(
            id: String,
            name: String,
            fp: String,
            tags: List<String>,
            area: String,
            hops: Int,
            nearby: Boolean,
        ): PeerSummary {
            val shared = tags.filter { it.lowercase() in mine || mine.isEmpty() }.take(4)
            return PeerSummary(
                publicKeyHex = id.repeat(32).take(64),
                displayName = name,
                shortFingerprint = fp,
                tags = tags,
                coarseLocationLabel = area,
                geohashCell = area.lowercase().take(4),
                hopCount = hops,
                isNearbyRadio = nearby,
                matchExplanation = MatchExplanation(
                    sharedTags = if (mine.isEmpty()) tags.take(2) else shared,
                    coarseDistanceLabel = if (nearby) "Nearby ($hops hop)" else area,
                    score = shared.size.toFloat() + if (nearby) 1.5f else 0.5f,
                ),
                isSimulatedDebug = true,
            )
        }
        return listOf(
            make("a1", "Maya (sample)", "Q9L1", listOf("Coffee", "Cycling", "Jazz", "Photography"), "North Quarter", 1, true),
            make("b2", "Sam (sample)", "K4P2", listOf("Cycling", "Open source", "Amateur radio"), "Harbor", 2, true),
            make("c3", "Sora (sample)", "M8T4", listOf("Japanese", "City pop", "Anime", "Coffee"), "West Hill", 3, false),
            make("d4", "Tariq (sample)", "R2V7", listOf("Chess", "Sci-fi", "Poetry", "Tea"), "Riverbank", 2, false),
            make("e5", "Elena (sample)", "N6W3", listOf("Indie rock", "Vinyl", "Photography"), "Old Town", 1, true),
        )
    }
}
