package com.whinechat.network

import android.content.Context
import com.whinechat.model.InstanceEntry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Loads the CI-verified public instance bundle shipped in `assets/instances.json`.
 */
object BundledInstancesLoader {
    private val json = Json { ignoreUnknownKeys = true }

    fun loadFromAssets(context: Context): List<InstanceEntry> = runCatching {
        val raw = context.assets.open("instances.json").bufferedReader().use { it.readText() }
        parseJson(raw)
    }.getOrDefault(emptyList())

    fun parseJson(raw: String): List<InstanceEntry> = runCatching {
        val root = json.parseToJsonElement(raw).jsonObject
        val arr = root["instances"]?.jsonArray ?: return emptyList()
        arr.mapNotNull { el ->
            val obj = el.jsonObject
            val id = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val kind = obj["kind"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val address = obj["address"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val operator = obj["operator"]?.jsonPrimitive?.content ?: "Community"
            InstanceEntry(
                id = id,
                kind = kind,
                address = address,
                operator = operator,
                enabled = true,
                healthScore = 0.7f,
                latencyMs = 0,
                userAdded = false,
            )
        }
    }.getOrDefault(emptyList())
}
