package com.whinechat.data

import com.whinechat.model.TagCategory
import com.whinechat.model.TagItem
import com.whinechat.model.TagSuggestion
import com.whinechat.model.VisibilityLevel
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.text.Normalizer
import java.util.Locale
import java.util.UUID
import kotlin.math.min

@Serializable
data class DictionaryTag(
    val name: String,
    val category: String,
    val keywords: List<String> = emptyList(),
    val related: List<String> = emptyList(),
)

/**
 * Pure Kotlin multi-script tag normalization, deduplication, keyword/fuzzy
 * free-text matching, swipe-card deck generation, and local co-occurrence
 * suggestions. Runs 100% offline with zero LLM or network calls.
 */
class TagEngine(dictionaryEntries: List<DictionaryTag>) {
    private val entries: List<DictionaryTag> = dictionaryEntries
    private val byCanonical: Map<String, DictionaryTag> = dictionaryEntries.associateBy { normalizeKey(it.name) }

    fun normalizeKey(raw: String): String {
        val nfkc = Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
        // Strip combining marks only for Latin/extended Latin while keeping CJK/Arabic/Cyrillic intact.
        val stripped = Normalizer.normalize(nfkc, Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        return stripped
            .replace(Regex("[^\\p{L}\\p{N}\\s-]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun detectScript(raw: String): String {
        for (ch in raw) {
            val block = Character.UnicodeScript.of(ch.code)
            when (block) {
                Character.UnicodeScript.HAN -> return "Han"
                Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> return "Japanese"
                Character.UnicodeScript.ARABIC -> return "Arabic"
                Character.UnicodeScript.CYRILLIC -> return "Cyrillic"
                Character.UnicodeScript.HANGUL -> return "Hangul"
                Character.UnicodeScript.DEVANAGARI -> return "Devanagari"
                Character.UnicodeScript.GREEK -> return "Greek"
                Character.UnicodeScript.HEBREW -> return "Hebrew"
                else -> Unit
            }
        }
        return "Latin"
    }

    fun createTag(
        raw: String,
        category: TagCategory = inferCategory(raw),
        visibility: VisibilityLevel = VisibilityLevel.PUBLIC,
        source: String = "manual",
    ): TagItem? {
        val clean = raw.trim().replace(Regex("\\s+"), " ")
        val canonical = normalizeKey(clean)
        if (canonical.isEmpty()) return null
        return TagItem(
            id = UUID.randomUUID().toString(),
            displayName = clean.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() },
            canonicalKey = canonical,
            category = category,
            visibility = visibility,
            scriptHint = detectScript(clean),
            source = source,
        )
    }

    fun deduplicate(tags: List<TagItem>): List<TagItem> {
        val seen = LinkedHashMap<String, TagItem>()
        for (tag in tags) {
            val key = normalizeKey(tag.displayName)
            if (key.isNotEmpty() && !seen.containsKey(key)) {
                seen[key] = tag.copy(canonicalKey = key)
            }
        }
        return seen.values.toList()
    }

    fun inferCategory(raw: String): TagCategory {
        val key = normalizeKey(raw)
        val exact = byCanonical[key] ?: entries.firstOrNull { entry ->
            entry.keywords.any { normalizeKey(it) == key }
        }
        return exact?.let { runCatching { TagCategory.valueOf(it.category) }.getOrNull() } ?: TagCategory.GENERAL
    }

    fun suggestFromFreeText(
        text: String,
        existingKeys: Set<String> = emptySet(),
        maxResults: Int = 12,
    ): List<TagSuggestion> {
        val normText = normalizeKey(text)
        if (normText.isBlank()) return emptyList()
        val tokens = normText.split(" ").filter { it.length >= 2 }
        val scored = mutableListOf<TagSuggestion>()

        for (entry in entries) {
            val entryKey = normalizeKey(entry.name)
            if (entryKey in existingKeys) continue
            var bestScore = 0f
            var reason = ""

            if (normText.contains(entryKey)) {
                bestScore = 1.0f
                reason = "Matches \"${entry.name}\""
            } else {
                for (kw in entry.keywords) {
                    val normKw = normalizeKey(kw)
                    if (normKw.length >= 2 && normText.contains(normKw)) {
                        bestScore = maxOf(bestScore, 0.9f)
                        reason = "Matched keyword \"$kw\""
                        break
                    }
                    if (normKw.length >= 4) {
                        for (tok in tokens) {
                            if (tok.length >= 4 && levenshtein(tok, normKw) <= 1) {
                                bestScore = maxOf(bestScore, 0.72f)
                                reason = "Close match to \"$kw\""
                            }
                        }
                    }
                }
            }

            if (bestScore > 0f) {
                val cat = runCatching { TagCategory.valueOf(entry.category) }.getOrDefault(TagCategory.GENERAL)
                scored += TagSuggestion(
                    displayName = entry.name,
                    canonicalKey = entryKey,
                    category = cat,
                    reason = reason,
                    score = bestScore,
                    scriptHint = detectScript(entry.name),
                )
            }
        }
        return scored.sortedByDescending { it.score }.take(maxResults)
    }

    fun relatedTags(
        currentTags: List<TagItem>,
        gossipCooccurrence: Map<String, Map<String, Float>> = emptyMap(),
        maxResults: Int = 10,
    ): List<TagSuggestion> {
        val existing = currentTags.map { normalizeKey(it.displayName) }.toSet()
        val weights = mutableMapOf<String, Pair<Float, String>>()

        for (tag in currentTags) {
            val key = normalizeKey(tag.displayName)
            val entry = byCanonical[key]
            entry?.related?.forEach { rel ->
                val relKey = normalizeKey(rel)
                if (relKey !in existing) {
                    val prev = weights[relKey]?.first ?: 0f
                    weights[relKey] = (prev + 1.0f) to "Often paired with ${tag.displayName}"
                }
            }
            gossipCooccurrence[key]?.forEach { (peerTag, w) ->
                val peerKey = normalizeKey(peerTag)
                if (peerKey !in existing) {
                    val prev = weights[peerKey]?.first ?: 0f
                    weights[peerKey] = (prev + w) to "Popular alongside ${tag.displayName}"
                }
            }
        }

        return weights.entries
            .sortedByDescending { it.value.first }
            .take(maxResults)
            .map { (k, pair) ->
                val display = byCanonical[k]?.name ?: k.replaceFirstChar { it.titlecase(Locale.ROOT) }
                TagSuggestion(
                    displayName = display,
                    canonicalKey = k,
                    category = inferCategory(display),
                    reason = pair.second,
                    score = pair.first,
                    scriptHint = detectScript(display),
                )
            }
    }

    fun swipeDeck(
        existingKeys: Set<String>,
        rejectedKeys: Set<String>,
        limit: Int = 16,
    ): List<TagSuggestion> {
        return entries.mapNotNull { entry ->
            val key = normalizeKey(entry.name)
            if (key in existingKeys || key in rejectedKeys) return@mapNotNull null
            TagSuggestion(
                displayName = entry.name,
                canonicalKey = key,
                category = runCatching { TagCategory.valueOf(entry.category) }.getOrDefault(TagCategory.GENERAL),
                reason = "Popular interest",
                score = 0.5f,
                scriptHint = detectScript(entry.name),
            )
        }.take(limit)
    }

    internal fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            curr.copyInto(prev)
        }
        return prev[b.length]
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun fromJson(rawJson: String): TagEngine {
            val parsed = json.decodeFromString<List<DictionaryTag>>(rawJson)
            return TagEngine(parsed)
        }
    }
}
