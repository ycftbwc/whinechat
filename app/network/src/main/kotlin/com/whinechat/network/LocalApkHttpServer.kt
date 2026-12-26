package com.whinechat.network

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket

/**
 * Minimal ephemeral HTTP server serving the currently installed WhineChat APK
 * directly over local Wi-Fi or phone hotspot with zero app store dependency.
 */
class LocalApkHttpServer(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    fun start(): String? {
        stop()
        val ip = DirectTcpTransport.findLocalLanIpv4().ifBlank { return null }
        val apkFile = File(context.applicationInfo.sourceDir)
        if (!apkFile.exists()) return null
        val socket = runCatching { ServerSocket(0) }.getOrNull() ?: return null
        serverSocket = socket
        val url = "http://$ip:${socket.localPort}/whinechat.apk"

        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive && !socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                launch(Dispatchers.IO) { serveClient(client, apkFile) }
            }
        }
        return url
    }

    private fun serveClient(socket: Socket, apkFile: File) {
        socket.use { s ->
            s.soTimeout = 10_000
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
            val requestLine = runCatching { reader.readLine() }.getOrNull().orEmpty()
            // Drain headers safely.
            while (true) {
                val line = runCatching { reader.readLine() }.getOrNull() ?: break
                if (line.isEmpty()) break
            }
            val out = s.getOutputStream()
            if (requestLine.startsWith("GET ")) {
                val header = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: application/vnd.android.package-archive\r\n")
                    append("Content-Disposition: attachment; filename=\"whinechat.apk\"\r\n")
                    append("Content-Length: ${apkFile.length()}\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(header.toByteArray(Charsets.ISO_8859_1))
                apkFile.inputStream().use { input -> input.copyTo(out) }
            } else {
                out.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            }
            out.flush()
        }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
    }
}
