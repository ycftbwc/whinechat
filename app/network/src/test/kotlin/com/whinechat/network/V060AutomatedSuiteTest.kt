package com.whinechat.network

import com.whinechat.model.DeliveryState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

@OptIn(ExperimentalCoroutinesApi::class)
class V060AutomatedSuiteTest {
    @Test
    fun directTcpLocalhostHelloMsgAckNegentropyAndPex() = runBlocking {
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val helloReceived = CompletableDeferred<String>()
        val msgReceived = CompletableDeferred<String>()
        val ackReceived = CompletableDeferred<String>()

        val peerB = DirectTcpTransport(
            scope = ioScope,
            onPeerHello = { peer, _, _ -> helloReceived.complete(peer.displayName) },
            onIncomingEnvelope = { env, _ -> msgReceived.complete(env) },
            onDeliveryAck = { },
            onStatusChanged = { _, _, _ -> },
            localNegentropyItemsProvider = { """[{"ts":1,"id":"${"aa".repeat(32)}"}]""" },
        )
        val peerA = DirectTcpTransport(
            scope = ioScope,
            onPeerHello = { _, _, _ -> },
            onIncomingEnvelope = { _, _ -> },
            onDeliveryAck = { id -> ackReceived.complete(id) },
            onStatusChanged = { _, _, _ -> },
        )
        peerB.start(0)
        peerA.start(0)
        try {
            val portB = peerB.listeningPort
            assertTrue(portB > 0)

            val helloOk = peerA.sendHello(
                host = "127.0.0.1",
                port = portB,
                ed25519Hex = "11".repeat(32),
                x25519Hex = "22".repeat(32),
                displayName = "Alice",
                shortFingerprint = "1111",
                publicTags = listOf("mesh"),
            )
            assertTrue(helloOk)
            assertEquals("Alice", withTimeout(5_000) { helloReceived.await() })

            val env = """{"type":"msg","id":"m-local-1","body":"hi"}"""
            val sent = peerA.sendEnvelope("127.0.0.1", portB, env)
            assertTrue(sent)
            assertEquals(env, withTimeout(5_000) { msgReceived.await() })
            assertEquals("m-local-1", withTimeout(5_000) { ackReceived.await() })

            // Negentropy RPC gracefully returns false when running on JVM without native .so,
            // or true when native .so is present on classpath.
            val negResult = peerA.reconcileNegentropy("127.0.0.1", portB)
            assertEquals(NativeCryptoBridge.isNativeActive, negResult)

            // PEX send cleanly handles native presence/absence without throwing.
            val pexResult = peerA.sendPexPeers("127.0.0.1", portB, listOf("192.168.1.9" to 4001))
            assertEquals(NativeCryptoBridge.isNativeActive, pexResult)
        } finally {
            peerA.stop()
            peerB.stop()
            ioScope.cancel()
        }
    }

    @Test
    fun meshBundlePoolSupportsLargeAndUnlimitedCaps() {
        val pool = MeshBundlePool(maxPoolBytes = 500L * 1024L * 1024L)
        val chunk100Kb = ByteArray(100 * 1024) { 0x42 }
        assertTrue(pool.addBundle("b1", "t", chunk100Kb))
        assertEquals(100L * 1024L, pool.currentPoolBytes())

        // Switch to 0 = Unlimited (512 MiB safety ceiling).
        pool.updateMaxPoolBytes(0L)
        val chunk2Mb = ByteArray(2 * 1024 * 1024) { 0x17 }
        assertTrue(pool.addBundle("b2", "t", chunk2Mb))
        assertEquals(2, pool.currentCount())
        assertTrue(pool.currentPoolBytes() > 2L * 1024L * 1024L)
    }

    @Test
    fun bep5CompactNodesParses26ByteEntries() {
        val entry1 = ByteArray(26).apply {
            this[20] = 192.toByte()
            this[21] = 0
            this[22] = 2
            this[23] = 10
            this[24] = (6881 ushr 8).toByte()
            this[25] = (6881 and 0xFF).toByte()
        }
        val entry2 = ByteArray(26).apply {
            this[20] = 198.toByte()
            this[21] = 51
            this[22] = 100
            this[23] = 7
            this[24] = (51413 ushr 8).toByte()
            this[25] = (51413 and 0xFF).toByte()
        }
        val bencode = ByteArrayOutputStream().apply {
            write("d1:rd5:nodes52:".toByteArray(Charsets.ISO_8859_1))
            write(entry1)
            write(entry2)
            write("ee".toByteArray(Charsets.ISO_8859_1))
        }.toByteArray()

        val parsed = Bep5DhtClient.parseCompactNodes(bencode)
        assertEquals(listOf("192.0.2.10:6881", "198.51.100.7:51413"), parsed)
    }

    @Test
    fun bep5ValuesAndTokenAndBtTrackerAnnounceParseCleanly() {
        val peer1 = byteArrayOf(192.toByte(), 0, 2, 55, (4001 ushr 8).toByte(), (4001 and 0xFF).toByte())
        val peer2 = byteArrayOf(198.toByte(), 51, 100, 9, (5005 ushr 8).toByte(), (5005 and 0xFF).toByte())
        val dhtResp = ByteArrayOutputStream().apply {
            write("d1:rd5:token4:abcd6:valuesl6:".toByteArray(Charsets.ISO_8859_1))
            write(peer1)
            write("6:".toByteArray(Charsets.ISO_8859_1))
            write(peer2)
            write("eee".toByteArray(Charsets.ISO_8859_1))
        }.toByteArray()
        assertEquals(listOf("192.0.2.55" to 4001, "198.51.100.9" to 5005), Bep5DhtClient.parseCompactValues(dhtResp))
        assertEquals("abcd", String(Bep5DhtClient.parseToken(dhtResp)!!, Charsets.ISO_8859_1))

        val annReq = BtTrackerRendezvous.encodeUdpAnnounceRequest(1234L, 99, ByteArray(20) { 0x11 }, 4001)
        assertEquals(98, annReq.size)

        val udpResp = ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 1)) // action=announce
            write(byteArrayOf(0, 0, 0, 99)) // txId=99
            write(ByteArray(12)) // interval, leechers, seeders
            write(peer1)
            write(peer2)
        }.toByteArray()
        assertEquals(listOf("192.0.2.55" to 4001, "198.51.100.9" to 5005), BtTrackerRendezvous.parseUdpAnnouncePeers(udpResp, 99))

        val httpResp = ByteArrayOutputStream().apply {
            write("d8:intervali600e5:peers12:".toByteArray(Charsets.ISO_8859_1))
            write(peer1)
            write(peer2)
            write("e".toByteArray(Charsets.ISO_8859_1))
        }.toByteArray()
        assertEquals(listOf("192.0.2.55" to 4001, "198.51.100.9" to 5005), BtTrackerRendezvous.parseHttpCompactPeers(httpResp))
    }

    @Test
    fun rustBackedEngineRefusesBlankEnvelopeWhenKeyMissing() = runTest {
        // Without a real Context, RustBackedEngine delegates to LocalOfflineEngine,
        // while verifying the public send API never emits blank/broken state on missing DH key.
        val shared = NativeCryptoBridge.deriveSharedSecretHex("11".repeat(32), "22".repeat(32))
        if (!NativeCryptoBridge.isNativeActive) {
            assertEquals("", shared)
        }
        val engine = RustBackedEngine(context = null)
        val msg = engine.sendEncryptedMessage(
            threadId = "dm-test",
            targetKeyOrGroupId = "22".repeat(32),
            isGroup = false,
            groupKeyHex = null,
            senderKeyHex = "11".repeat(32),
            senderName = "Alice",
            body = "hello",
            sequenceNumber = 1L,
        )
        assertTrue(msg.deliveryState != DeliveryState.FAILED)
    }

    @Test
    fun mqttCarrierParsesTlsAndPlainUrisAndFramesConnect() {
        val tlsEp = MqttCarrierTransport.parseEndpoint("tls://broker.emqx.io:8883")
        assertNotNull(tlsEp)
        assertEquals("broker.emqx.io", tlsEp!!.host)
        assertEquals(8883, tlsEp.port)
        assertTrue(tlsEp.useTls)

        val plainEp = MqttCarrierTransport.parseEndpoint("tcp://127.0.0.1:1883")
        assertNotNull(plainEp)
        assertEquals("127.0.0.1", plainEp!!.host)
        assertEquals(1883, plainEp.port)
        assertFalse(plainEp.useTls)

        val connect = MqttCarrierTransport.encodeConnect("wc-test")
        assertEquals(0x10.toByte(), connect[0])
        val pub = MqttCarrierTransport.encodePublish("whinechat/v1/t", """{"ok":true}""".toByteArray())
        assertEquals(0x31.toByte(), pub[0])
    }
}
