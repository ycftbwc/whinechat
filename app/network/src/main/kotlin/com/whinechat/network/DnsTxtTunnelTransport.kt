package com.whinechat.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Stage-5 opt-in DNS TXT chunked query carrier layered on RFC 8484 DoH for
 * extreme filtering scenarios where only HTTPS resolver traffic passes.
 */
object DnsTxtTunnelTransport {
    private val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    fun encodeChunkLabels(payload: ByteArray, baseDomain: String): List<String> {
        val hex = payload.joinToString("") { "%02x".format(it) }
        return hex.chunked(48).mapIndexed { idx, chunk -> "$idx.$chunk.${baseDomain.trimEnd('.')}" }
    }

    suspend fun sendSmallPointer(
        payload: ByteArray,
        baseDomain: String,
        dohEndpoint: String = "https://dns.quad9.net/dns-query",
    ): Boolean = withContext(Dispatchers.IO) {
        if (baseDomain.isBlank() || payload.isEmpty() || payload.size > 180) return@withContext false
        val labels = encodeChunkLabels(payload, baseDomain)
        var sentAll = true
        for (fqdn in labels.take(8)) {
            val ok = runCatching {
                val query = DohDnsResolver.buildDnsQuery(fqdn, qtype = 16) // TXT
                val req = Request.Builder()
                    .url(dohEndpoint)
                    .header("Accept", "application/dns-message")
                    .post(query.toRequestBody("application/dns-message".toMediaType()))
                    .build()
                client.newCall(req).execute().use { it.isSuccessful }
            }.getOrDefault(false)
            if (!ok) {
                sentAll = false
                break
            }
        }
        sentAll
    }
}
