package com.whinechat.network

import com.whinechat.model.InstanceEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.InputStreamReader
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

    private fun buildClient(doh: Boolean, tor: Boolean, readTimeoutMs: Long = 8_000L): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .apply {
            if (doh) dns(DohDnsResolver())
            if (tor) proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 9050)))
        }
        .build()

    @Volatile private var activeDoh: Boolean = useDoh
    @Volatile private var activeTor: Boolean = torSocks5Enabled
    @Volatile private var useEmbeddedTor: Boolean = false
    @Volatile internal var allowLoopbackHttpForTest: Boolean = false
    @Volatile private var client: OkHttpClient = buildClient(useDoh, torSocks5Enabled, 8_000L)
    @Volatile private var streamClient: OkHttpClient = buildClient(useDoh, torSocks5Enabled, 0L)
    @Volatile private var activeStreamCall: Call? = null
    private val rateLimitedUntil = ConcurrentHashMap<String, Long>()

    fun configureRouting(doh: Boolean, tor: Boolean, embeddedTor: Boolean = false) {
        useEmbeddedTor = embeddedTor
        if (doh != activeDoh || tor != activeTor) {
            activeDoh = doh
            activeTor = tor
            client = buildClient(doh, tor, 8_000L)
            streamClient = buildClient(doh, tor, 0L)
            restartStream()
        }
    }

    fun restartStream() {
        runCatching { activeStreamCall?.cancel() }
        activeStreamCall = null
    }

    /**
     * Persistent HTTPS JSON stream (like ntfy-android / SimpleX) subscribing to
     * multiple sanitized topics in a single connection for sub-second delivery.
     */
    suspend fun streamTopics(
        instancesProvider: () -> List<InstanceEntry>,
        topicsProvider: () -> List<String>,
        isStopped: () -> Boolean,
        onEnvelope: (String) -> Unit,
        onConnected: (String) -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        var backoffMs = 2_000L
        while (!isStopped()) {
            val urls = ntfyBaseUrls(instancesProvider())
            val topics = topicsProvider().map { sanitizeTopic(it) }.distinct().take(12)
            if (urls.isEmpty() || topics.isEmpty()) {
                delay(2_000L)
                continue
            }
            val base = urls.first()
            val streamUrl = "$base/${topics.joinToString(",")}/json?since=2m"
            try {
                val req = Request.Builder().url(streamUrl).get().build()
                val call = streamClient.newCall(req)
                activeStreamCall = call
                call.execute().use { resp ->
                    if (resp.code == 429) {
                        rateLimitedUntil[base] = System.currentTimeMillis() + 300_000L
                        return@use
                    }
                    if (!resp.isSuccessful) return@use
                    onConnected(base)
                    backoffMs = 2_000L
                    val reader = BufferedReader(InputStreamReader(resp.body.byteStream(), Charsets.UTF_8))
                    while (!isStopped()) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                        val evType = obj["event"]?.jsonPrimitive?.content
                        if (evType == "keepalive" || evType == "open") {
                            backoffMs = 2_000L
                            continue
                        }
                        if (evType == "message") {
                            val msg = obj["message"]?.jsonPrimitive?.content
                            if (!msg.isNullOrBlank() && msg.startsWith("{")) {
                                onEnvelope(msg)
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Transient stream drop or restartStream() cancel; reconnect below.
            } finally {
                activeStreamCall = null
            }
            if (!isStopped()) {
                delay(backoffMs)
                backoffMs = (backoffMs * 2L).coerceAtMost(15_000L)
            }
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
            .filter {
                it.enabled && it.kind == "ntfy" &&
                    (it.address.startsWith("https://") || (allowLoopbackHttpForTest && it.address.startsWith("http://127.0.0.1:")))
            }
            .map { it.address.trimEnd('/') }
            .distinct()
            .sortedWith(compareBy<String>({ if (it == "https://ntfy.sh") 0 else 1 }, { it }))
        val healthy = all.filter { (rateLimitedUntil[it] ?: 0L) <= nowMs }
        return if (healthy.isNotEmpty()) healthy else all
    }

    private fun sanitizeTopic(topic: String): String =
        "wc-" + topic.lowercase().filter { it.isLetterOrDigit() || it == '-' }.take(48)
}
