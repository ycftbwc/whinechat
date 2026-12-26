package com.whinechat.network

import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Pure RFC 8484 DNS-over-HTTPS resolver (`application/dns-message`) backed by
 * Quad9 and Cloudflare DoH endpoints. Falls back cleanly to system DNS only if
 * all DoH resolvers fail or return empty answers.
 */
class DohDnsResolver(
    private val endpoints: List<String> = listOf(
        "https://dns.quad9.net/dns-query",
        "https://cloudflare-dns.com/dns-query",
    ),
) : Dns {
    // Bootstrap resolver uses literal IP fallback / system DNS for the DoH host itself.
    private val dohClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    override fun lookup(hostname: String): List<InetAddress> {
        val clean = hostname.trim()
        // Avoid recursion on the DoH hostnames themselves or raw IP literals.
        if (clean.isEmpty() || isLiteralIp(clean) || clean.endsWith("quad9.net") || clean.endsWith("cloudflare-dns.com")) {
            return Dns.SYSTEM.lookup(clean)
        }
        for (url in endpoints) {
            val found = queryEndpoint(url, clean, qtype = 1) + queryEndpoint(url, clean, qtype = 28)
            if (found.isNotEmpty()) return found
        }
        return runCatching { Dns.SYSTEM.lookup(clean) }
            .getOrElse { throw UnknownHostException("DoH and system DNS failed for $clean") }
    }

    private fun queryEndpoint(endpoint: String, hostname: String, qtype: Int): List<InetAddress> = runCatching {
        val wire = buildDnsQuery(hostname, qtype)
        val req = Request.Builder()
            .url(endpoint)
            .header("Accept", "application/dns-message")
            .post(wire.toRequestBody("application/dns-message".toMediaType()))
            .build()
        dohClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val bytes = resp.body.bytes()
            parseDnsResponse(bytes)
        }
    }.getOrDefault(emptyList())

    private fun isLiteralIp(s: String): Boolean =
        s.all { it.isDigit() || it == '.' } || ':' in s

    companion object {
        fun buildDnsQuery(hostname: String, qtype: Int = 1): ByteArray {
            val out = ByteArrayOutputStream(64)
            out.write(byteArrayOf(0x12, 0x34)) // transaction id
            out.write(byteArrayOf(0x01, 0x00)) // RD=1
            out.write(byteArrayOf(0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)) // QDCOUNT=1
            hostname.trimEnd('.').split('.').forEach { label ->
                val b = label.toByteArray(Charsets.US_ASCII)
                val len = b.size.coerceAtMost(63)
                out.write(len)
                out.write(b, 0, len)
            }
            out.write(0x00)
            out.write((qtype ushr 8) and 0xFF)
            out.write(qtype and 0xFF)
            out.write(byteArrayOf(0x00, 0x01)) // IN class
            return out.toByteArray()
        }

        fun parseDnsResponse(pkt: ByteArray): List<InetAddress> {
            if (pkt.size < 12) return emptyList()
            val qdCount = ((pkt[4].toInt() and 0xFF) shl 8) or (pkt[5].toInt() and 0xFF)
            val anCount = ((pkt[6].toInt() and 0xFF) shl 8) or (pkt[7].toInt() and 0xFF)
            var off = 12
            repeat(qdCount) {
                off = skipDnsName(pkt, off)
                if (off < 0 || off + 4 > pkt.size) return emptyList()
                off += 4
            }
            val addrs = mutableListOf<InetAddress>()
            repeat(anCount) {
                off = skipDnsName(pkt, off)
                if (off < 0 || off + 10 > pkt.size) return addrs
                val type = ((pkt[off].toInt() and 0xFF) shl 8) or (pkt[off + 1].toInt() and 0xFF)
                val rdLen = ((pkt[off + 8].toInt() and 0xFF) shl 8) or (pkt[off + 9].toInt() and 0xFF)
                off += 10
                if (off + rdLen > pkt.size) return addrs
                if (type == 1 && rdLen == 4) {
                    addrs += InetAddress.getByAddress(pkt.copyOfRange(off, off + 4))
                } else if (type == 28 && rdLen == 16) {
                    addrs += InetAddress.getByAddress(pkt.copyOfRange(off, off + 16))
                }
                off += rdLen
            }
            return addrs
        }

        private fun skipDnsName(pkt: ByteArray, start: Int): Int {
            var off = start
            while (off < pkt.size) {
                val len = pkt[off].toInt() and 0xFF
                if (len == 0) return off + 1
                if ((len and 0xC0) == 0xC0) return off + 2
                off += 1 + len
            }
            return -1
        }
    }
}
