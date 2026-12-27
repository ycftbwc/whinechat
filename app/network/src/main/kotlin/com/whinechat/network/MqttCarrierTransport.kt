package com.whinechat.network

import com.whinechat.model.InstanceEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class MqttEndpoint(
    val host: String,
    val port: Int,
    val useTls: Boolean,
)

/**
 * Pure-Kotlin anonymous MQTT 3.1.1 carrier supporting both TLS (`tls://`,
 * `ssl://`, `mqtts://`, port `8883` with proper SNI) and plain TCP (`tcp://`,
 * `mqtt://`, port `1883`) for bundled brokers.
 */
object MqttCarrierTransport {
    const val MAX_PUBLISH_BYTES = 16 * 1024
    private const val BROKER_COOLDOWN_MS = 300_000L
    private val failedBrokerUntil = ConcurrentHashMap<String, Long>()

    internal fun brokerKey(ep: MqttEndpoint): String = "${ep.host}:${ep.port}"

    internal fun isBrokerCooledDown(ep: MqttEndpoint, nowMs: Long = System.currentTimeMillis()): Boolean =
        (failedBrokerUntil[brokerKey(ep)] ?: 0L) > nowMs

    internal fun orderedBrokers(
        instances: List<InstanceEntry>,
        nowMs: Long = System.currentTimeMillis(),
    ): List<MqttEndpoint> {
        val all = instances
            .filter { it.enabled && it.kind == "mqtt" }
            .mapNotNull { parseEndpoint(it.address) }
            .distinctBy { brokerKey(it) }
        val healthy = all.filterNot { isBrokerCooledDown(it, nowMs) }
        return if (healthy.isNotEmpty()) healthy else all
    }

    fun parseEndpoint(raw: String): MqttEndpoint? {
        val lower = raw.trim().lowercase()
        val useTls = lower.startsWith("tls://") || lower.startsWith("ssl://") || lower.startsWith("mqtts://")
        val stripped = raw.trim()
            .removePrefix("tls://")
            .removePrefix("TLS://")
            .removePrefix("ssl://")
            .removePrefix("mqtts://")
            .removePrefix("tcp://")
            .removePrefix("mqtt://")
            .substringBefore('/')
        val idx = stripped.lastIndexOf(':')
        val host = if (idx > 0) stripped.substring(0, idx).trim() else stripped.trim()
        val defaultPort = if (useTls) 8883 else 1883
        val port = if (idx > 0) stripped.substring(idx + 1).toIntOrNull() ?: defaultPort else defaultPort
        val effectiveTls = useTls || port == 8883
        return if (host.isNotBlank() && port in 1..65535) MqttEndpoint(host, port, effectiveTls) else null
    }

    fun encodeConnect(clientId: String, keepAliveSec: Int = 60): ByteArray {
        val vh = byteArrayOf(0x00, 0x04, 'M'.code.toByte(), 'Q'.code.toByte(), 'T'.code.toByte(), 'T'.code.toByte(), 0x04, 0x02)
        val cidBytes = clientId.toByteArray(Charsets.UTF_8)
        val payload = ByteArrayOutputStream().apply {
            write((cidBytes.size ushr 8) and 0xFF)
            write(cidBytes.size and 0xFF)
            write(cidBytes)
        }.toByteArray()
        val remLen = vh.size + 2 + payload.size
        return ByteArrayOutputStream().apply {
            write(0x10)
            writeVarInt(remLen)
            write(vh)
            write((keepAliveSec ushr 8) and 0xFF)
            write(keepAliveSec and 0xFF)
            write(payload)
        }.toByteArray()
    }

    fun encodeSubscribe(packetId: Int, topic: String): ByteArray {
        val tb = topic.toByteArray(Charsets.UTF_8)
        val remLen = 2 + 2 + tb.size + 1
        return ByteArrayOutputStream().apply {
            write(0x82)
            writeVarInt(remLen)
            write((packetId ushr 8) and 0xFF)
            write(packetId and 0xFF)
            write((tb.size ushr 8) and 0xFF)
            write(tb.size and 0xFF)
            write(tb)
            write(0x00) // QoS 0
        }.toByteArray()
    }

    fun encodePublish(topic: String, body: ByteArray, retain: Boolean = true): ByteArray {
        val tb = topic.toByteArray(Charsets.UTF_8)
        val remLen = 2 + tb.size + body.size
        return ByteArrayOutputStream().apply {
            write(if (retain) 0x31 else 0x30) // PUBLISH QoS 0 (+ RETAIN)
            writeVarInt(remLen)
            write((tb.size ushr 8) and 0xFF)
            write(tb.size and 0xFF)
            write(tb)
            write(body)
        }.toByteArray()
    }

    fun encodePingReq(): ByteArray = byteArrayOf(0xC0.toByte(), 0x00)

    private fun openConnectedSocket(ep: MqttEndpoint, timeoutMs: Int = 4_000): Socket {
        val raw = Socket()
        raw.connect(InetSocketAddress(ep.host, ep.port), timeoutMs)
        raw.soTimeout = timeoutMs
        if (!ep.useTls) return raw
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val ssl = sslFactory.createSocket(raw, ep.host, ep.port, true) as SSLSocket
        val params = ssl.sslParameters
        params.serverNames = listOf(SNIHostName(ep.host))
        ssl.sslParameters = params
        ssl.soTimeout = timeoutMs
        ssl.startHandshake()
        return ssl
    }

    suspend fun publishOnce(
        instances: List<InstanceEntry>,
        topic: String,
        payloadJson: String,
        messageId: String = "",
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val body = payloadJson.toByteArray(Charsets.UTF_8)
        if (body.size > MAX_PUBLISH_BYTES) return@withContext false to "Payload exceeds MQTT cap"
        val brokers = orderedBrokers(instances)
        if (brokers.isEmpty()) return@withContext false to "No MQTT brokers enabled"

        val clientId = "wc-${(System.nanoTime() and 0xFFFFFF).toString(16)}"
        val suffix = messageId.filter { it.isLetterOrDigit() || it == '-' }.take(12)
            .ifBlank { payloadJson.hashCode().toUInt().toString(16) }
        val fullTopic = "whinechat/v1/$topic/$suffix"
        for (ep in brokers.take(2)) {
            val ok = runCatching {
                openConnectedSocket(ep).use { s ->
                    val out = s.getOutputStream()
                    val inp = s.getInputStream()
                    out.write(encodeConnect(clientId))
                    out.flush()
                    val connAck = readExact(inp, 4)
                    if (connAck == null || connAck[0] != 0x20.toByte() || connAck[3] != 0x00.toByte()) {
                        return@runCatching false
                    }
                    out.write(encodePublish(fullTopic, body, retain = true))
                    out.write(encodePingReq())
                    out.flush()
                    true
                }
            }.getOrDefault(false)
            if (ok) {
                failedBrokerUntil.remove(brokerKey(ep))
                return@withContext true to "${if (ep.useTls) "tls://" else ""}${ep.host}:${ep.port}"
            } else {
                failedBrokerUntil[brokerKey(ep)] = System.currentTimeMillis() + BROKER_COOLDOWN_MS
            }
        }
        false to "MQTT brokers unreachable"
    }

    suspend fun subscribeAndPollOnce(
        instances: List<InstanceEntry>,
        topics: List<String>,
        timeoutMs: Int = 2_000,
    ): List<String> = withContext(Dispatchers.IO) {
        if (topics.isEmpty()) return@withContext emptyList()
        val ep = orderedBrokers(instances).firstOrNull() ?: return@withContext emptyList()
        val collected = LinkedHashSet<String>()
        val connected = runCatching {
            openConnectedSocket(ep, timeoutMs = 3_500).use { s ->
                s.soTimeout = timeoutMs
                val out = s.getOutputStream()
                val inp = s.getInputStream()
                out.write(encodeConnect("wc-sub-${(System.nanoTime() and 0xFFFFFF).toString(16)}"))
                out.flush()
                val connAck = readExact(inp, 4)
                if (connAck == null || connAck[0] != 0x20.toByte() || connAck[3] != 0x00.toByte()) return@runCatching false
                topics.take(6).forEachIndexed { idx, t ->
                    out.write(encodeSubscribe(idx + 1, "whinechat/v1/$t/#"))
                }
                out.flush()
                val deadline = System.currentTimeMillis() + timeoutMs
                var framesRead = 0
                while (System.currentTimeMillis() < deadline && framesRead < 32) {
                    val header = inp.read()
                    if (header < 0) break
                    val remLen = readVarInt(inp) ?: break
                    val frame = readExact(inp, remLen) ?: break
                    framesRead += 1
                    val pktType = header and 0xF0
                    if (pktType == 0x90 || pktType == 0xD0) continue // Skip SUBACK / PINGRESP.
                    if (pktType == 0x30 && frame.size >= 2) {
                        val tLen = ((frame[0].toInt() and 0xFF) shl 8) or (frame[1].toInt() and 0xFF)
                        val bodyStart = 2 + tLen
                        if (bodyStart < frame.size) {
                            val text = String(frame, bodyStart, frame.size - bodyStart, Charsets.UTF_8)
                            if (text.startsWith("{")) collected += text
                        }
                    }
                }
                true
            }
        }.getOrDefault(false)
        if (connected) {
            failedBrokerUntil.remove(brokerKey(ep))
        } else {
            failedBrokerUntil[brokerKey(ep)] = System.currentTimeMillis() + BROKER_COOLDOWN_MS
        }
        collected.toList()
    }

    /**
     * Persistent TLS 8883 subscriber loop delivering incoming MQTT PUBLISH
     * envelopes immediately with keepalive PINGREQ frames.
     */
    suspend fun runPersistentSubscriber(
        instancesProvider: () -> List<InstanceEntry>,
        topicsProvider: () -> List<String>,
        isStopped: () -> Boolean,
        onEnvelope: (String) -> Unit,
        onStatus: (Boolean, String) -> Unit = { _, _ -> },
    ) = withContext(Dispatchers.IO) {
        var backoffMs = 2_000L
        while (!isStopped()) {
            val brokers = orderedBrokers(instancesProvider())
            val topics = topicsProvider().distinct().take(6)
            val ep = brokers.firstOrNull()
            if (ep == null || topics.isEmpty()) {
                delay(3_000L)
                continue
            }
            try {
                openConnectedSocket(ep, timeoutMs = 4_000).use { s ->
                    s.soTimeout = 45_000
                    val out = s.getOutputStream()
                    val inp = s.getInputStream()
                    out.write(encodeConnect("wc-live-${(System.nanoTime() and 0xFFFFFF).toString(16)}", keepAliveSec = 60))
                    out.flush()
                    val connAck = readExact(inp, 4)
                    if (connAck == null || connAck[0] != 0x20.toByte() || connAck[3] != 0x00.toByte()) {
                        failedBrokerUntil[brokerKey(ep)] = System.currentTimeMillis() + BROKER_COOLDOWN_MS
                        return@use
                    }
                    failedBrokerUntil.remove(brokerKey(ep))
                    topics.forEachIndexed { idx, t ->
                        out.write(encodeSubscribe(idx + 1, "whinechat/v1/$t/#"))
                    }
                    out.flush()
                    backoffMs = 2_000L
                    onStatus(true, "Live (${ep.host}:${ep.port})")
                    while (!isStopped()) {
                        val header = try {
                            inp.read()
                        } catch (_: SocketTimeoutException) {
                            out.write(encodePingReq())
                            out.flush()
                            continue
                        }
                        if (header < 0) break
                        val remLen = readVarInt(inp) ?: break
                        val frame = readExact(inp, remLen) ?: break
                        val pktType = header and 0xF0
                        if (pktType == 0x90 || pktType == 0xD0) continue
                        if (pktType == 0x30 && frame.size >= 2) {
                            val tLen = ((frame[0].toInt() and 0xFF) shl 8) or (frame[1].toInt() and 0xFF)
                            val bodyStart = 2 + tLen
                            if (bodyStart < frame.size) {
                                val text = String(frame, bodyStart, frame.size - bodyStart, Charsets.UTF_8)
                                if (text.startsWith("{")) onEnvelope(text)
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                failedBrokerUntil[brokerKey(ep)] = System.currentTimeMillis() + BROKER_COOLDOWN_MS
            }
            if (!isStopped()) {
                onStatus(false, "Reconnecting…")
                delay(backoffMs)
                backoffMs = (backoffMs * 2L).coerceAtMost(20_000L)
            }
        }
    }

    private fun readVarInt(inp: InputStream): Int? {
        var mult = 1
        var value = 0
        repeat(4) {
            val b = inp.read()
            if (b < 0) return null
            value += (b and 0x7F) * mult
            if ((b and 0x80) == 0) return value
            mult *= 128
        }
        return null
    }

    private fun readExact(inp: InputStream, count: Int): ByteArray? {
        val buf = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = inp.read(buf, off, count - off)
            if (n <= 0) return null
            off += n
        }
        return buf
    }

    private fun ByteArrayOutputStream.writeVarInt(value: Int) {
        var x = value
        do {
            var encoded = x % 128
            x /= 128
            if (x > 0) encoded = encoded or 0x80
            write(encoded)
        } while (x > 0)
    }
}
