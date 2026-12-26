package com.whinechat.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.Socket

data class I2pProbeResult(
    val routerPresent: Boolean,
    val note: String,
)

/**
 * Local I2P SAM v3.1 bridge adapter (e.g. I2Pd / I2P Android app running on
 * `127.0.0.1:7656`). Performs the standard SAM `HELLO VERSION` handshake.
 */
object I2pSamTransport {
    const val DEFAULT_SAM_HOST = "127.0.0.1"
    const val DEFAULT_SAM_PORT = 7656

    suspend fun probeLocalSam(
        host: String = DEFAULT_SAM_HOST,
        port: Int = DEFAULT_SAM_PORT,
    ): I2pProbeResult = withContext(Dispatchers.IO) {
        val ok = runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), 1_500)
                s.soTimeout = 1_500
                PrintWriter(s.getOutputStream(), true).println("HELLO VERSION MIN=3.0 MAX=3.3")
                val reply = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8)).readLine()
                reply != null && reply.contains("RESULT=OK")
            }
        }.getOrDefault(false)
        if (ok) {
            I2pProbeResult(true, "Local I2P SAM ready")
        } else {
            I2pProbeResult(false, "I2P router not running")
        }
    }
}
