package com.whinechat.network

import com.whinechat.model.InstanceEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Minimal pure-Kotlin anonymous MQTT 3.1.1 carrier (CONNECT, SUBSCRIBE,
 * QoS-0 PUBLISH, PINGREQ) over bundled public brokers under strict byte caps.
 */
object MqttCarrierTransport {
    const val MAX_PUBLISH_BYTES = 16 * 1024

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

    fun encodePublish(topic: String, body: ByteArray): ByteArray {
        val tb = topic.toByteArray(Charsets.UTF_8)
        val remLen = 2 + tb.size + body.size
        return ByteArrayOutputStream().apply {
            write(0x30) // PUBLISH QoS 0
            writeVarInt(remLen)
            write((tb.size ushr 8) and 0xFF)
            write(tb.size and 0xFF)
            write(tb)
            write(body)
        }.toByteArray()
    }

    fun encodePingReq(): ByteArray = byteArrayOf(0xC0.toByte(), 0x00)

    suspend fun publishOnce(
        instances: List<InstanceEntry>,
        topic: String,
        payloadJson: String,
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val body = payloadJson.toByteArray(Charsets.UTF_8)
        if (body.size > MAX_PUBLISH_BYTES) return@withContext false to "Payload exceeds MQTT cap"
        val brokers = instances
            .filter { it.enabled && it.kind == "mqtt" }
            .mapNotNull { parseHostPort(it.address) }
        if (brokers.isEmpty()) return@withContext false to "No MQTT brokers enabled"

        val clientId = "wc-${(System.nanoTime() and 0xFFFFFF).toString(16)}"
        val fullTopic = "whinechat/v1/$topic"
        for ((host, port) in brokers.take(2)) {
            val ok = runCatching {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), 4_000)
                    s.soTimeout = 4_000
                    val out = s.getOutputStream()
                    val inp = s.getInputStream()
                    out.write(encodeConnect(clientId))
                    out.flush()
                    val connAck = readExact(inp, 4)
                    if (connAck == null || connAck[0] != 0x20.toByte() || connAck[3] != 0x00.toByte()) {
                        return@runCatching false
                    }
                    out.write(encodePublish(fullTopic, body))
                    out.write(encodePingReq())
                    out.flush()
                    true
                }
            }.getOrDefault(false)
            if (ok) return@withContext true to "$host:$port"
        }
        false to "MQTT brokers unreachable"
    }

    private fun parseHostPort(raw: String): Pair<String, Int>? {
        val stripped = raw.trim().removePrefix("tcp://").removePrefix("mqtt://").substringBefore('/')
        val idx = stripped.lastIndexOf(':')
        val host = if (idx > 0) stripped.substring(0, idx) else stripped
        val port = if (idx > 0) stripped.substring(idx + 1).toIntOrNull() ?: 1883 else 1883
        return if (host.isNotBlank() && port in 1..65535) host to port else null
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
