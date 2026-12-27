package com.whinechat.network

import com.whinechat.model.InstanceEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * HTTPS mailbox carrier over public `ntfy` instances from `instances.json`.
 * Rotates across available endpoints and supports optional RFC 8484 DoH and
 * local Tor SOCKS5 (`127.0.0.1:9050`) routing, plus failure classification hooks.
 */
class NtfyMailboxTransport(
    private val useDoh: Boolean = false,
    private val torSocks5Enabled: Boolean = false,
    private val onFailureSignal: (isDns: Boolean, isTls: Boolean, isTcp: Boolean) -> Unit = { _, _, _ -> },
) {
    private val json = Json { ignoreUnknownKeys = true }

    private fun buildClient(doh: Boolean, tor: Boolean): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .apply {
            if (doh) dns(DohDnsResolver())
            if (tor) proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 9050)))
        }
        .build()

    @Volatile private var activeDoh: Boolean = useDoh
    @Volatile private var activeTor: Boolean = torSocks5Enabled
    @Volatile private var useEmbeddedTor: Boolean = false
    @Volatile private var client: OkHttpClient = buildClient(useDoh, torSocks5Enabled)
    private val rateLimitedUntil = ConcurrentHashMap<String, Long>()

    fun configureRouting(doh: Boolean, tor: Boolean, embeddedTor: Boolean = false) {
        useEmbeddedTor = embeddedTor
        if (doh != activeDoh || tor != activeTor) {
            activeDoh = doh
            activeTor = tor
            client = buildClient(doh, tor)
        }
    }

    suspend fun publishBlob(
        instances: List<InstanceEntry>,
        topic: String,
        envelopeJson: String,
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val urls = ntfyBaseUrls(instances)
        if (urls.isEmpty()) return@withContext false to "No ntfy instances"
        val cleanTopic = sanitizeTopic(topic)
        val embeddedReady = useEmbeddedTor && runCatching {
            json.parseToJsonElement(NativeCryptoBridge.torStatusJson()).jsonObject["ready"]?.jsonPrimitive?.content == "true"
        }.getOrDefault(false)
        for (base in urls.take(4)) {
            if (embeddedReady) {
                val resp = NativeCryptoBridge.torHttpPostBlocking("$base/$cleanTopic", envelopeJson, "text/plain; charset=utf-8")
                if (resp.isNotBlank()) return@withContext true to "$base (Arti)"
            }
            val started = System.nanoTime()
            val ok = runCatching {
                val req = Request.Builder()
                    .url("$base/$cleanTopic")
                    .header("Cache", "yes")
                    .post(envelopeJson.toRequestBody("text/plain; charset=utf-8".toMediaType()))
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.code == 429) {
                        rateLimitedUntil[base] = System.currentTimeMillis() + 300_000L
                    }
                    resp.isSuccessful
                }
            }.onFailure { t ->
                onFailureSignal(t is UnknownHostException, t is SSLException, t !is UnknownHostException && t !is SSLException)
            }.getOrDefault(false)
            val latency = ((System.nanoTime() - started) / 1_000_000L).toInt().coerceAtLeast(1)
            instances.firstOrNull { it.address.trimEnd('/') == base }?.let { inst ->
                NativeCryptoBridge.poolRecordOutcome(inst.id, ok, latency, envelopeJson.length.toLong(), System.currentTimeMillis() / 1000L)
            }
            if (ok) return@withContext true to base
        }
        false to "All ntfy mirrors failed"
    }

    suspend fun pollTopic(
        instances: List<InstanceEntry>,
        topic: String,
        since: String = "10m",
    ): List<String> = withContext(Dispatchers.IO) {
        val urls = ntfyBaseUrls(instances)
        val cleanTopic = sanitizeTopic(topic)
        val out = LinkedHashSet<String>()
        val embeddedReady = useEmbeddedTor && runCatching {
            json.parseToJsonElement(NativeCryptoBridge.torStatusJson()).jsonObject["ready"]?.jsonPrimitive?.content == "true"
        }.getOrDefault(false)
        for (base in urls.take(2)) {
            val lines = if (embeddedReady) {
                NativeCryptoBridge.torHttpGetBlocking("$base/$cleanTopic/json?poll=1&since=$since").lines()
            } else {
                runCatching {
                    val req = Request.Builder()
                        .url("$base/$cleanTopic/json?poll=1&since=$since")
                        .get()
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (resp.code == 429) {
                            rateLimitedUntil[base] = System.currentTimeMillis() + 300_000L
                        }
                        if (!resp.isSuccessful) emptyList() else resp.body.string().lines()
                    }
                }.getOrDefault(emptyList())
            }
            for (line in lines) {
                if (line.isBlank()) continue
                val msg = runCatching {
                    json.parseToJsonElement(line).jsonObject["message"]?.jsonPrimitive?.content
                }.getOrNull()
                if (!msg.isNullOrBlank() && msg.startsWith("{")) {
                    out += msg
                }
            }
        }
        out.toList()
    }

    internal fun ntfyBaseUrls(instances: List<InstanceEntry>, nowMs: Long = System.currentTimeMillis()): List<String> {
        val all = instances
            .filter { it.enabled && it.kind == "ntfy" && it.address.startsWith("https://") }
            .map { it.address.trimEnd('/') }
            .distinct()
            .sortedWith(compareBy<String>({ if (it == "https://ntfy.sh") 0 else 1 }, { it }))
        val healthy = all.filter { (rateLimitedUntil[it] ?: 0L) <= nowMs }
        return if (healthy.isNotEmpty()) healthy else all
    }

    private fun sanitizeTopic(topic: String): String =
        "wc-" + topic.lowercase().filter { it.isLetterOrDigit() || it == '-' }.take(48)
}
