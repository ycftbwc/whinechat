package com.whinechat.data

import com.whinechat.model.TagCategory
import com.whinechat.model.VisibilityLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TagEngineTest {
    private val sampleDict = listOf(
        DictionaryTag("Indie rock", "MUSIC", listOf("indie", "rock", "guitar"), listOf("Vinyl", "Coffee")),
        DictionaryTag("Coffee", "HOBBIES", listOf("coffee", "espresso", "kahve", "コーヒー"), listOf("Reading")),
        DictionaryTag("Cycling", "HOBBIES", listOf("cycling", "bike", "bisiklet"), listOf("Night walks")),
        DictionaryTag("Japanese", "LANGUAGES", listOf("japanese", "日本語"), listOf("Anime")),
        DictionaryTag("Turkish", "LANGUAGES", listOf("turkish", "türkçe"), listOf("Coffee")),
        DictionaryTag("Chess", "GAMES", listOf("chess", "satranç", "шахматы"), listOf("Board games")),
    )

    private val engine = TagEngine(sampleDict)

    @Test
    fun normalizeStripsDiacriticsAndPreservesNonLatin() {
        assertEquals("turkce", engine.normalizeKey("Türkçe! "))
        assertEquals("日本語", engine.normalizeKey("  日本語  "))
        assertEquals("шахматы", engine.normalizeKey("Шахматы"))
        assertEquals("Han", engine.detectScript("日本語"))
        assertEquals("Japanese", engine.detectScript("シティポップ"))
        assertEquals("Cyrillic", engine.detectScript("Шахматы"))
        assertEquals("Arabic", engine.detectScript("قهوة"))
        assertEquals("Latin", engine.detectScript("Coffee"))
    }

    @Test
    fun deduplicateMergesCaseAndDiacriticVariants() {
        val a = engine.createTag("Türkçe", TagCategory.LANGUAGES, VisibilityLevel.PUBLIC)!!
        val b = engine.createTag("turkce", TagCategory.LANGUAGES, VisibilityLevel.PUBLIC)!!
        val deduped = engine.deduplicate(listOf(a, b))
        assertEquals(1, deduped.size)
        assertEquals("turkce", deduped.first().canonicalKey)
    }

    @Test
    fun freeTextSuggestsExactSynonymAndFuzzyMatches() {
        val suggestions = engine.suggestFromFreeText("I love drinking kahve, ridng my bisiklet and playing chesz")
        val keys = suggestions.map { it.canonicalKey }.toSet()
        assertTrue("coffee" in keys)
        assertTrue("cycling" in keys)
        assertTrue("chess" in keys)
    }

    @Test
    fun relatedTagsUsesLocalAndGossipCooccurrence() {
        val tag = engine.createTag("Indie rock")
        assertNotNull(tag)
        val rel = engine.relatedTags(
            currentTags = listOf(tag!!),
            gossipCooccurrence = mapOf("indie rock" to mapOf("Cassette tapes" to 2.5f)),
        )
        val keys = rel.map { it.canonicalKey }
        assertTrue("cassette tapes" in keys)
        assertTrue("vinyl" in keys)
        assertTrue("coffee" in keys)
    }
}
