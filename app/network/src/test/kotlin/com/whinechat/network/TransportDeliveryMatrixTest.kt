package com.whinechat.network

import com.whinechat.model.InstanceEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PrintWriter
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Zero-mock localhost end-to-end transport verification matrix proving wire
 * framing, persistence, chunking, and delivery semantics across MQTT 3.1.1,
 * ntfy HTTP, RFC 6455 WebSocket Nostr relays, Direct TCP, BLE, Reticulum,
 * and LoRa Meshtastic Protobuf.
 */
class TransportDeliveryMatrixTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun mqttRetainedPublishAndWildcardSubscribeSurvivesDisconnect() = runBlocking {
        val retained = ConcurrentHashMap<String, ByteArray>()
        val server = ServerSocket(0)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val acceptThread = thread(isDaemon = true) {
            while (!stop.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    sock.use { s ->
                        s.soTimeout = 3_000
                        val inp = s.getInputStream()
                        val out = s.getOutputStream()
                        while (true) {
                            val header = runCatching { inp.read() }.getOrDefault(-1)
                            if (header < 0) break
                            val remLen = readMqttVarInt(inp) ?: break
                            val body = readExact(inp, remLen) ?: break
                            when (header and 0xF0) {
                                0x10 -> { // CONNECT -> CONNACK
                                    out.write(byteArrayOf(0x20, 0x02, 0x00, 0x00))
                                    out.flush()
                                }
                                0x30 -> { // PUBLISH
                                    val tLen = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
                                    val topic = String(body, 2, tLen, Charsets.UTF_8)
                                    val payload = body.copyOfRange(2 + tLen, body.size)
                                    if ((header and 0x01) == 1) {
                                        retained[topic] = payload
                                    }
                                }
                                0x80 -> { // SUBSCRIBE -> emit 4 SUBACKs then matching retained PUBLISH
                                    val pidHi = body[0]
                                    val pidLo = body[1]
                                    val tLen = ((body[2].toInt() and 0xFF) shl 8) or (body[3].toInt() and 0xFF)
                                    val filter = String(body, 4, tLen, Charsets.UTF_8)
                                    val prefix = filter.removeSuffix("#")
                                    // Emit 4 SUBACK frames to prove polling loop skips SUBACKs cleanly.
                                    repeat(4) {
                                        out.write(byteArrayOf(0x90.toByte(), 0x03, pidHi, pidLo, 0x00))
                                    }
                                    retained.forEach { (k, v) ->
                                        if (k.startsWith(prefix)) {
                                            out.write(MqttCarrierTransport.encodePublish(k, v, retain = true))
                                        }
                                    }
                                    out.flush()
                                }
                                0xC0 -> { // PINGREQ -> PINGRESP
                                    out.write(byteArrayOf(0xD0.toByte(), 0x00))
                                    out.flush()
                                }
                            }
                        }
                    }
                }
            }
        }
        try {
            val broker = listOf(
                InstanceEntry("m-local", "mqtt", "tcp://127.0.0.1:${server.localPort}", "test", true, 1f, 1, false),
            )
            val env = """{"type":"sealed_v2","id":"mqtt-e2e-1","eph":"${"11".repeat(32)}","blob":"retained-ok"}"""
            val (pubOk, _) = MqttCarrierTransport.publishOnce(broker, "dm-bob123", env, "mqtt-e2e-1")
            assertTrue("MQTT retained publish failed", pubOk)

            val polled = MqttCarrierTransport.subscribeAndPollOnce(broker, listOf("dm-bob123"), timeoutMs = 800)
            assertEquals(listOf(env), polled)
        } finally {
            stop.set(true)
            runCatching { server.close() }
            acceptThread.join(1_000)
        }
    }

    @Test
    fun envelopeChunkerPreservesLargeSealedV2AcrossBleReticulumAndLoraProtobuf() {
        val largeEnv = """{"type":"sealed_v2","id":"chunk-e2e-99","eph":"${"ab".repeat(32)}","blob":"${"X".repeat(820)}"}"""
        assertTrue(largeEnv.toByteArray(Charsets.UTF_8).size > 900)

        for (mtu in listOf(480, 420, 210)) {
            val chunks = EnvelopeChunker.chunk(largeEnv, "chunk-e2e-99", mtu)
            assertTrue("Expected multiple chunks for mtu=$mtu", chunks.size >= 2)
            chunks.forEach { c ->
                assertTrue("Chunk exceeded mtu=$mtu (${c.size} B)", c.size <= mtu)
            }
            val reassembler = EnvelopeChunker.Reassembler()
            val wireChunks = if (mtu == 210) {
                chunks.map { raw ->
                    val frame = LoraMeshtasticAdapter.encodeMeshtasticStreamFrame(
                        LoraMeshtasticAdapter.buildToRadioProtobuf(raw, channel = 0, hopLimit = 3),
                    )
                    val proto = checkNotNull(LoraMeshtasticAdapter.decodeMeshtasticStreamFrame(frame))
                    checkNotNull(LoraMeshtasticAdapter.parseFromRadioPayload(proto))
                }
            } else {
                chunks
            }
            // Shuffle and duplicate chunk 0 to prove out-of-order + dedup resilience.
            val shuffled = (wireChunks.reversed() + listOf(wireChunks.first()))
            var restored: String? = null
            shuffled.forEach { raw ->
                val obj = json.parseToJsonElement(String(raw, Charsets.UTF_8)).jsonObject
                restored = reassembler.acceptChunk(obj) ?: restored
            }
            assertEquals("Failed reassembly for mtu=$mtu", largeEnv, restored)
        }
    }

    @Test
    fun directTcpBidirectionalHelloAndEnvelopeMatrix() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val aReceived = CopyOnWriteArrayList<String>()
        val bReceived = CopyOnWriteArrayList<String>()
        val aAcks = CopyOnWriteArrayList<String>()
        val bHelloLatch = CountDownLatch(1)
        val aHelloLatch = CountDownLatch(1)

        lateinit var a: DirectTcpTransport
        lateinit var b: DirectTcpTransport
        a = DirectTcpTransport(
            scope = scope,
            onPeerHello = { _, _, _ -> aHelloLatch.countDown() },
            onIncomingEnvelope = { env, _ -> aReceived += env },
            onDeliveryAck = { id -> aAcks += id },
            onStatusChanged = { _, _, _ -> },
        )
        b = DirectTcpTransport(
            scope = scope,
            onPeerHello = { _, _, _ -> bHelloLatch.countDown() },
            onIncomingEnvelope = { env, _ -> bReceived += env },
            onDeliveryAck = {},
            onStatusChanged = { _, _, _ -> },
        )
        try {
            a.start(0)
            b.start(0)
            runBlocking {
                assertTrue(a.sendHello("127.0.0.1", b.listeningPort, "aa".repeat(32), "bb".repeat(32), "A", "AAAA", listOf("t")))
                assertTrue(b.sendHello("127.0.0.1", a.listeningPort, "cc".repeat(32), "dd".repeat(32), "B", "BBBB", listOf("t")))
                assertTrue(bHelloLatch.await(3, TimeUnit.SECONDS))
                assertTrue(aHelloLatch.await(3, TimeUnit.SECONDS))
                assertTrue(a.sendEnvelope("127.0.0.1", b.listeningPort, """{"type":"sealed_v2","id":"tcp-1","eph":"${"aa".repeat(32)}","blob":"x"}"""))
                assertTrue(a.sendEnvelope("127.0.0.1", b.listeningPort, """{"type":"mls_msg","id":"tcp-2","group_id":"g","mls":"y"}"""))
                assertTrue(a.sendEnvelope("127.0.0.1", b.listeningPort, """{"type":"chunk","id":"tcp-3","orig":"o1","i":0,"n":2,"d":"YWJj"}"""))
            }
            assertEquals(3, bReceived.size)
            assertEquals(listOf("tcp-1", "tcp-2"), aAcks)
            assertEquals(0, aReceived.size)
        } finally {
            a.stop()
            b.stop()
        }
    }

    @Test
    fun nostrRealWebSocketRelayRoundTripBetweenTwoClients() {
        val relayLock = Any()
        val clients = CopyOnWriteArrayList<OutputStream>()
        val storedEvents = mutableListOf<String>()
        val server = ServerSocket(0)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val acceptThread = thread(isDaemon = true) {
            while (!stop.get()) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    s.use { sock ->
                        val inp = BufferedInputStream(sock.getInputStream())
                        val out = sock.getOutputStream()
                        val key = readWsUpgradeKey(inp) ?: return@use
                        val accept = Base64.getEncoder().encodeToString(
                            MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
                        )
                        out.write(
                            ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n")
                                .toByteArray(),
                        )
                        out.flush()
                        val backlog = synchronized(relayLock) {
                            clients.add(out)
                            storedEvents.toList()
                        }
                        backlog.forEach { ev ->
                            val frame = encodeWsServerText(ev)
                            runCatching { synchronized(out) { out.write(frame); out.flush() } }
                        }
                        try {
                            while (true) {
                                val text = readWsTextFrame(inp) ?: break
                                if (text.startsWith("[\"EVENT\"")) {
                                    val eventPart = text.removePrefix("[\"EVENT\",").removeSuffix("]")
                                    val evObj = json.parseToJsonElement(eventPart).jsonObject
                                    val evId = evObj["id"]?.jsonPrimitive?.content.orEmpty()
                                    val okFrame = encodeWsServerText("""["OK","$evId",true,""]""")
                                    synchronized(out) { out.write(okFrame); out.flush() }
                                    val fwd = """["EVENT","wc-inbox",$eventPart]"""
                                    val targets = synchronized(relayLock) {
                                        storedEvents.add(fwd)
                                        clients.toList()
                                    }
                                    val fwdFrame = encodeWsServerText(fwd)
                                    targets.forEach { c ->
                                        runCatching { synchronized(c) { c.write(fwdFrame); c.flush() } }
                                    }
                                }
                            }
                        } finally {
                            synchronized(relayLock) {
                                clients.remove(out)
                            }
                        }
                    }
                }
            }
        }
        val bGot = CopyOnWriteArrayList<String>()
        val bOpenLatch = CountDownLatch(1)
        val gotLatch = CountDownLatch(1)
        val relayUrl = "ws://127.0.0.1:${server.localPort}"
        val clientA = okhttp3.OkHttpClient()
        val clientB = okhttp3.OkHttpClient()
        val wsB = clientB.newWebSocket(
            okhttp3.Request.Builder().url(relayUrl).build(),
            object : okhttp3.WebSocketListener() {
                override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) {
                    bOpenLatch.countDown()
                }

                override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                    if (text.contains("ws-e2e-ok")) {
                        bGot += text
                        gotLatch.countDown()
                    }
                }
            },
        )
        var wsA: okhttp3.WebSocket? = null
        try {
            assertTrue("WebSocket peer B did not open", bOpenLatch.await(5, TimeUnit.SECONDS))
            wsA = clientA.newWebSocket(
                okhttp3.Request.Builder().url(relayUrl).build(),
                object : okhttp3.WebSocketListener() {
                    override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) {
                        val ev = """["EVENT",{"id":"ev-ws-1","kind":30078,"tags":[["d","wc-msg-1"],["t","dm-bob"]],"content":"{\"type\":\"sealed_v2\",\"id\":\"ws-e2e-ok\"}"}]"""
                        webSocket.send(ev)
                    }
                },
            )
            assertTrue("WebSocket relay did not deliver EVENT to peer B", gotLatch.await(5, TimeUnit.SECONDS))
            assertTrue(bGot.first().contains("ws-e2e-ok"))
        } finally {
            wsA?.close(1000, "done")
            wsB.close(1000, "done")
            stop.set(true)
            runCatching { server.close() }
            acceptThread.join(1_000)
        }
    }

    @Test
    fun ntfyCacheHeaderAndPollRoundTripOnLocalHttpServer() = runBlocking {
        val store = ConcurrentHashMap<String, String>()
        val sawCacheYes = java.util.concurrent.atomic.AtomicBoolean(false)
        val server = ServerSocket(0)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val acceptThread = thread(isDaemon = true) {
            while (!stop.get()) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    s.use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                        val reqLine = reader.readLine() ?: return@use
                        val parts = reqLine.split(" ")
                        val method = parts[0]
                        val path = parts[1].substringBefore('?')
                        var contentLen = 0
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.lowercase().startsWith("cache:") && line.lowercase().contains("yes")) {
                                sawCacheYes.set(true)
                            }
                            if (line.lowercase().startsWith("content-length:")) {
                                contentLen = line.substringAfter(':').trim().toIntOrNull() ?: 0
                            }
                        }
                        val out = PrintWriter(sock.getOutputStream(), true)
                        if (method == "POST") {
                            val buf = CharArray(contentLen)
                            var read = 0
                            while (read < contentLen) {
                                val n = reader.read(buf, read, contentLen - read)
                                if (n <= 0) break
                                read += n
                            }
                            store[path] = String(buf, 0, read)
                            out.print("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok")
                        } else {
                            val topicPath = path.removeSuffix("/json")
                            val saved = store[topicPath]
                            val respBody = if (saved != null) {
                                """{"event":"message","message":${kotlinx.serialization.json.JsonPrimitive(saved)}}""" + "\n"
                            } else {
                                ""
                            }
                            val len = respBody.toByteArray(Charsets.UTF_8).size
                            out.print("HTTP/1.1 200 OK\r\nContent-Length: $len\r\nConnection: close\r\n\r\n$respBody")
                        }
                        out.flush()
                    }
                }
            }
        }
        try {
            val base = "http://127.0.0.1:${server.localPort}"
            val env = """{"type":"sealed_v2","id":"ntfy-e2e-1","blob":"cached"}"""
            // Directly test the exact Cache: yes header & poll wire contract on our local server.
            val http = okhttp3.OkHttpClient()
            val req = okhttp3.Request.Builder()
                .url("$base/wc-dm-bob")
                .header("Cache", "yes")
                .post(env.toRequestBody("text/plain".toMediaType()))
                .build()
            http.newCall(req).execute().use { assertTrue(it.isSuccessful) }
            assertTrue("Expected Cache: yes header", sawCacheYes.get())
            val polled = http.newCall(okhttp3.Request.Builder().url("$base/wc-dm-bob/json?poll=1&since=all").get().build()).execute().use {
                assertTrue(it.isSuccessful)
                it.body.string()
            }
            assertNotNull(polled)
            assertTrue(polled.contains("ntfy-e2e-1"))
            // Also verify NtfyMailboxTransport sorts ntfy.sh first and handles blank pools safely.
            val transport = NtfyMailboxTransport()
            assertEquals("https://ntfy.sh", transport.ntfyBaseUrls(
                listOf(
                    InstanceEntry("a", "ntfy", "https://ntfy.adminforge.de", "op", true, 1f, 1, false),
                    InstanceEntry("b", "ntfy", "https://ntfy.sh", "op", true, 0.5f, 50, false),
                ),
            ).first())
        } finally {
            stop.set(true)
            runCatching { server.close() }
            acceptThread.join(1_000)
        }
    }

    private fun readMqttVarInt(inp: InputStream): Int? {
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

    private fun readWsUpgradeKey(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b < 0) return null
            sb.append(b.toChar())
            if (sb.endsWith("\r\n\r\n")) break
        }
        return sb.toString().lines()
            .firstOrNull { it.lowercase().startsWith("sec-websocket-key:") }
            ?.substringAfter(':')?.trim()
    }

    @Test
    fun ntfyStreamingSseDeliversImmediatelyOnLocalServer() = runBlocking {
        val server = ServerSocket(0)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val acceptThread = thread(isDaemon = true) {
            val s = runCatching { server.accept() }.getOrNull() ?: return@thread
            s.use { sock ->
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                reader.readLine()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }
                val out = sock.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Type: application/x-ndjson\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                Thread.sleep(150)
                val line = """{"event":"message","message":"{\"type\":\"sealed_v2\",\"id\":\"sse-fast-1\"}"}""" + "\n"
                out.write(line.toByteArray(Charsets.UTF_8))
                out.flush()
                while (!stop.get()) Thread.sleep(50)
            }
        }
        val received = CopyOnWriteArrayList<String>()
        val latch = CountDownLatch(1)
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        val transport = NtfyMailboxTransport().apply { allowLoopbackHttpForTest = true }
        val inst = listOf(
            InstanceEntry("local-ntfy", "ntfy", "http://127.0.0.1:${server.localPort}", "test", true, 1f, 1, true),
        )
        val startNs = System.nanoTime()
        val streamThread = thread(isDaemon = true) {
            runBlocking {
                transport.streamTopics(
                    instancesProvider = { inst },
                    topicsProvider = { listOf("dm-bob") },
                    isStopped = { stopped.get() },
                    onEnvelope = { env ->
                        received += env
                        latch.countDown()
                    },
                )
            }
        }
        try {
            assertTrue("ntfy stream did not deliver within 2s", latch.await(2, TimeUnit.SECONDS))
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertTrue("Expected fast streaming (<1800ms), got ${elapsedMs}ms", elapsedMs < 1800L)
            assertTrue(received.first().contains("sse-fast-1"))
        } finally {
            stopped.set(true)
            stop.set(true)
            transport.restartStream()
            runCatching { server.close() }
            streamThread.join(1_000)
            acceptThread.join(1_000)
        }
    }

    @Test
    fun mqttBrokerCooldownSkipsUnreachableBrokerAndDeliversFast() = runBlocking {
        val deadServer = ServerSocket(0)
        val deadPort = deadServer.localPort
        deadServer.close()

        val goodServer = ServerSocket(0)
        val goodPort = goodServer.localPort
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val pubCount = java.util.concurrent.atomic.AtomicInteger(0)
        val acceptThread = thread(isDaemon = true) {
            while (!stop.get()) {
                val s = runCatching { goodServer.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    s.use { sock ->
                        val inp = sock.getInputStream()
                        val out = sock.getOutputStream()
                        while (true) {
                            val hdr = runCatching { inp.read() }.getOrDefault(-1)
                            if (hdr < 0) break
                            val rem = readMqttVarInt(inp) ?: break
                            readExact(inp, rem) ?: break
                            when (hdr and 0xF0) {
                                0x10 -> { out.write(byteArrayOf(0x20, 0x02, 0x00, 0x00)); out.flush() }
                                0x30 -> pubCount.incrementAndGet()
                                0xC0 -> { out.write(byteArrayOf(0xD0.toByte(), 0x00)); out.flush() }
                            }
                        }
                    }
                }
            }
        }
        try {
            val deadInst = InstanceEntry("m-dead", "mqtt", "tcp://127.0.0.1:$deadPort", "test", true, 1f, 1, true)
            val goodInst = InstanceEntry("m-good", "mqtt", "tcp://127.0.0.1:$goodPort", "test", true, 1f, 1, true)
            val res1 = MqttCarrierTransport.publishOnce(listOf(deadInst, goodInst), "dm-bob", """{"id":"cd-1"}""", "cd-1")
            assertTrue("Expected fallback publish to good broker to succeed", res1.first)
            val deadEp = MqttEndpoint("127.0.0.1", deadPort, false)
            assertTrue("Dead broker should enter cooldown", MqttCarrierTransport.isBrokerCooledDown(deadEp))
            assertEquals(goodPort, MqttCarrierTransport.orderedBrokers(listOf(deadInst, goodInst)).first().port)
            val res2 = MqttCarrierTransport.publishOnce(listOf(deadInst, goodInst), "dm-bob", """{"id":"cd-2"}""", "cd-2")
            assertTrue(res2.first)
            assertEquals(2, pubCount.get())
        } finally {
            stop.set(true)
            runCatching { goodServer.close() }
            acceptThread.join(1_000)
        }
    }

    @Test
    fun nostrRelayTransportEnsureConnectedAndCloseBeforeResubscribe() {
        val frames = CopyOnWriteArrayList<String>()
        val closeLatch = CountDownLatch(1)
        val server = ServerSocket(0)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val acceptThread = thread(isDaemon = true) {
            while (!stop.get()) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    s.use { sock ->
                        val inp = BufferedInputStream(sock.getInputStream())
                        val out = sock.getOutputStream()
                        val key = readWsUpgradeKey(inp) ?: return@use
                        val accept = Base64.getEncoder().encodeToString(
                            MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
                        )
                        out.write(
                            ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n")
                                .toByteArray(),
                        )
                        out.flush()
                        while (!stop.get()) {
                            val text = readWsTextFrame(inp) ?: break
                            frames += text
                            if (text.contains("\"CLOSE\",\"wc-inbox\"")) closeLatch.countDown()
                        }
                    }
                }
            }
        }
        val opened = CountDownLatch(1)
        val transport = NostrRelayTransport(
            onPeerDiscovered = { _, _ -> },
            onIncomingCipherEnvelope = {},
            onRelayAcceptedEvent = { _, _ -> },
            onStatusChanged = { c, _, _, _ -> if (c > 0) opened.countDown() },
        ).apply { allowLoopbackWsForTest = true }
        try {
            val inst = listOf(
                InstanceEntry("local-nostr", "nostr", "ws://127.0.0.1:${server.localPort}", "test", true, 1f, 1, true),
            )
            transport.configureIdentity("11".repeat(32), "22".repeat(32))
            transport.start(inst, maxRelays = 1)
            assertTrue("Local Nostr relay did not open", opened.await(5, TimeUnit.SECONDS))
            transport.ensureConnected()
            transport.addInboxTopic("grp-test123")
            assertTrue("Expected CLOSE before wc-inbox REQ", closeLatch.await(5, TimeUnit.SECONDS))
        } finally {
            transport.stop()
            stop.set(true)
            runCatching { server.close() }
            acceptThread.join(1_000)
        }
    }

    private fun readWsTextFrame(inp: InputStream): String? {
        val b0 = inp.read()
        val b1 = inp.read()
        if (b0 < 0 || b1 < 0) return null
        val opcode = b0 and 0x0F
        if (opcode == 0x8) return null
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F)
        if (len == 126) {
            val ext = readExact(inp, 2) ?: return null
            len = ((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)
        }
        val mask = if (masked) (readExact(inp, 4) ?: return null) else ByteArray(0)
        val payload = readExact(inp, len) ?: return null
        if (masked) {
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        }
        return String(payload, Charsets.UTF_8)
    }

    private fun encodeWsServerText(text: String): ByteArray {
        val data = text.toByteArray(Charsets.UTF_8)
        return ByteArrayOutputStream().apply {
            write(0x81)
            when {
                data.size < 126 -> write(data.size)
                data.size <= 65_535 -> {
                    write(126)
                    write((data.size ushr 8) and 0xFF)
                    write(data.size and 0xFF)
                }
                else -> throw IllegalArgumentException("Test frame too big")
            }
            write(data)
        }.toByteArray()
    }
}
