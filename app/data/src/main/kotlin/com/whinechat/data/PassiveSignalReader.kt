package com.whinechat.data

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.whinechat.model.PassiveSignalItem
import java.util.Locale
import java.util.TimeZone

/**
 * Reads only permission-free signals Android exposes by default so users can
 * inspect every single one on the "Data we read" screen and toggle each on or
 * off. Nothing becomes a profile tag unless the user explicitly accepts it.
 */
class PassiveSignalReader(private val context: Context) {
    fun readPermissionFreeSignals(existingEnabled: Map<String, Boolean> = emptyMap()): List<PassiveSignalItem> {
        val locales = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val list = context.resources.configuration.locales
            (0 until list.size()).map { list[it] }
        } else {
            listOf(Locale.getDefault())
        }
        val primaryLocale = locales.firstOrNull() ?: Locale.getDefault()
        val langTag = primaryLocale.getDisplayLanguage(Locale.ENGLISH).ifBlank { primaryLocale.language }
        val countryName = primaryLocale.getDisplayCountry(Locale.ENGLISH).trim()
        val tz = TimeZone.getDefault().id
        val tzRegion = tz.substringBefore('/', missingDelimiterValue = tz)

        val items = mutableListOf(
            PassiveSignalItem(
                key = "language_primary",
                title = "System language",
                detectedValue = langTag,
                explanation = "Read from your phone's language list (no permission prompt).",
                enabled = existingEnabled["language_primary"] ?: false,
                suggestedTag = langTag,
            ),
            PassiveSignalItem(
                key = "timezone_region",
                title = "Time zone region",
                detectedValue = tzRegion,
                explanation = "Coarse region only, never your exact location.",
                enabled = existingEnabled["timezone_region"] ?: false,
                suggestedTag = tzRegion.takeIf { it.isNotBlank() },
            ),
        )
        if (countryName.isNotBlank()) {
            items += PassiveSignalItem(
                key = "country_region",
                title = "Device region",
                detectedValue = countryName,
                explanation = "Country from your locale settings (never GPS).",
                enabled = existingEnabled["country_region"] ?: false,
                suggestedTag = countryName,
            )
        }
        if (locales.size > 1) {
            val secondary = locales[1].getDisplayLanguage(Locale.ENGLISH)
            items += PassiveSignalItem(
                key = "language_secondary",
                title = "Second language",
                detectedValue = secondary,
                explanation = "Found in your device language preferences.",
                enabled = existingEnabled["language_secondary"] ?: false,
                suggestedTag = secondary,
            )
        }
        return items
    }

    /**
     * Optional opt-in category suggestion helper (never called automatically).
     * Requires user tap and never uploads installed app lists off-device.
     */
    fun suggestCategoriesFromInstalledApps(): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return emptyList()
        val pm = context.packageManager
        val counts = mutableMapOf<String, Int>()
        val packages = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
        }.getOrDefault(emptyList())

        for (app in packages) {
            val label = when (app.category) {
                ApplicationInfo.CATEGORY_AUDIO -> "Music"
                ApplicationInfo.CATEGORY_GAME -> "Indie games"
                ApplicationInfo.CATEGORY_IMAGE -> "Photography"
                ApplicationInfo.CATEGORY_NEWS -> "History"
                else -> null
            }
            if (label != null) counts[label] = (counts[label] ?: 0) + 1
        }
        return counts.entries.sortedByDescending { it.value }.take(4).map { it.key }
    }

    /**
     * Parses simple exported interest lists (JSON string array or newline text)
     * strictly on-device.
     */
    fun parseDataExportTags(rawText: String): List<String> {
        val cleaned = rawText.trim()
        if (cleaned.isEmpty()) return emptyList()
        if (cleaned.startsWith("[")) {
            val stripped = cleaned.removePrefix("[").removeSuffix("]")
            return stripped.split(',')
                .map { it.trim().trim('"', '\'') }
                .filter { it.length in 2..48 }
                .distinct()
                .take(40)
        }
        return cleaned.lines()
            .map { it.trim().trimStart('-', '*', '•').trim() }
            .filter { it.length in 2..48 }
            .distinct()
            .take(40)
    }
}
