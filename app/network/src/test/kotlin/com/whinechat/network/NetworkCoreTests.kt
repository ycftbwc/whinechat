package com.whinechat.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkCoreTests {
    @Test
    fun inviteCodecRoundTripsCardsGroupsAndLan() {
        val ed = "aa".repeat(32)
        val x = "bb".repeat(32)
        val cardUrl = InviteCodec.encodeContactCard(ed, x, "Deniz Kaya", "192.168.1.42", 4001)
        val parsedCard = InviteCodec.parse(cardUrl) as ParsedInvite.ContactCard
        assertEquals(ed, parsedCard.ed25519Hex)
        assertEquals(x, parsedCard.x25519Hex)
        assertEquals("Deniz Kaya", parsedCard.displayName)
        assertEquals("192.168.1.42", parsedCard.lanHost)
        assertEquals(4001, parsedCard.lanPort)

        val gKey = "cc".repeat(32)
        val gUrl = InviteCodec.encodeGroupInvite("grp-1234", gKey, "Weekend Cyclists")
        val parsedGroup = InviteCodec.parse(gUrl) as ParsedInvite.GroupInvite
        assertEquals("grp-1234", parsedGroup.groupId)
        assertEquals(gKey, parsedGroup.groupKeyHex)
        assertEquals("Weekend Cyclists", parsedGroup.title)

        val lan = InviteCodec.parse("10.0.0.5:4001") as ParsedInvite.LanPeer
        assertEquals("10.0.0.5", lan.host)
        assertEquals(4001, lan.port)

        val node = InviteCodec.parse("WC-7F2A-4001@192.168.1.9") as ParsedInvite.NodePairing
        assertEquals("WC-7F2A-4001", node.code)
        assertEquals("192.168.1.9", node.host)
        assertEquals(4001, node.port)
    }

    @Test
    fun stunXorMappedParserMatchesRfc5389() {
        val tx = ByteArray(12) { (it + 1).toByte() }
        val pkt = byteArrayOf(
            0x01, 0x01, 0x00, 0x0C,
            0x21, 0x12, 0xA4.toByte(), 0x42,
        ) + tx + byteArrayOf(
            0x00, 0x20, 0x00, 0x08, 0x00, 0x01,
            ((4001 xor 0x2112) shr 8).toByte(),
            (4001 xor 0x2112).toByte(),
            (203 xor 0x21).toByte(),
            0x12,
            (113 xor 0xA4).toByte(),
            (5 xor 0x42).toByte(),
        )
        assertEquals("203.0.113.5:4001", StunReachabilityProber.parseXorMappedIpv4(pkt, tx))
    }

    @Test
    fun bundledInstancesParserExtractsEntries() {
        val sample = """
            {"instances":[{"id":"nostr:a","kind":"nostr","address":"wss://relay.example","operator":"op"}]}
        """.trimIndent()
        val parsed = BundledInstancesLoader.parseJson(sample)
        assertEquals(1, parsed.size)
        assertEquals("nostr", parsed[0].kind)
        assertEquals("wss://relay.example", parsed[0].address)
    }

    @Test
    fun boxEncryptDecryptFallbackRoundTrips() {
        val key = "42".repeat(32)
        val ct = NativeCryptoBridge.encryptBoxBase64(key, "hello local mesh", "msg-99")
        assertTrue(ct.isNotBlank())
        assertEquals("hello local mesh", NativeCryptoBridge.decryptBoxBase64(key, ct, "msg-99"))
        assertEquals("", NativeCryptoBridge.decryptBoxBase64(key, ct, "wrong-aad"))
    }

    @Test
    fun totpSecretGenerates32CharBase32AndRejectsInvalidCode() {
        val secret = NativeCryptoBridge.generateTotpSecretBase32()
        assertNotNull(secret)
        assertEquals(32, secret.length)
        assertTrue(!NativeCryptoBridge.verifyTotp(secret, "abcdef"))
    }

    @Test
    fun meshBundlePoolEnforcesDedupHopCapAndTtl() {
        val pool = MeshBundlePool(maxPoolBytes = 100L)
        assertTrue(pool.addBundle("b1", "t", ByteArray(60) { 1 }, hopLimit = 2, ttlSec = 10, nowSec = 100))
        assertTrue(!pool.addBundle("b1", "t", ByteArray(60) { 1 }, hopLimit = 2, ttlSec = 10, nowSec = 100))
        assertTrue(pool.addBundle("b2", "t", ByteArray(60) { 2 }, hopLimit = 1, ttlSec = 10, nowSec = 101))
        // Evicted oldest b1 to stay under 100 bytes.
        assertEquals(1, pool.currentCount())
        assertEquals("b2", pool.drainForRelay(5, nowSec = 102).first().id)
        pool.decrementHop("b2")
        assertEquals(0, pool.currentCount())
        pool.addBundle("b3", "t", ByteArray(10) { 3 }, hopLimit = 2, ttlSec = 5, nowSec = 100)
        assertEquals(1, pool.pruneExpired(nowSec = 110))
    }

    @Test
    fun deviceLinkInviteRoundTrips() {
        val seed = "12".repeat(32)
        val url = InviteCodec.encodeDeviceLink(seed, "482910", "Spare Phone")
        val parsed = InviteCodec.parse(url) as ParsedInvite.DeviceLink
        assertEquals(seed, parsed.seedHex)
        assertEquals("482910", parsed.pin)
        assertEquals("Spare Phone", parsed.displayName)
    }

    @Test
    fun dohQueryAndResponseParserHandleIpv4() {
        val q = DohDnsResolver.buildDnsQuery("relay.example", qtype = 1)
        assertTrue(q.size > 16)
        assertEquals(0x01.toByte(), q[2]) // RD flag
        // Build minimal DNS response with 1 question (copied from q) + 1 A record 198.51.100.7
        val resp = q.clone().also { it[0] = 0x12; it[6] = 0x00; it[7] = 0x01 } + byteArrayOf(
            0xC0.toByte(), 0x0C, // name pointer
            0x00, 0x01, // A
            0x00, 0x01, // IN
            0x00, 0x00, 0x00, 0x3C, // TTL 60
            0x00, 0x04, // RDLEN 4
            198.toByte(), 51, 100, 7,
        )
        val addrs = DohDnsResolver.parseDnsResponse(resp)
        assertEquals(1, addrs.size)
        assertEquals("198.51.100.7", addrs[0].hostAddress)
    }

    @Test
    fun mqttFramingUsesValidPacketTypes() {
        assertEquals(0x10.toByte(), MqttCarrierTransport.encodeConnect("wc-test")[0])
        assertEquals(0x82.toByte(), MqttCarrierTransport.encodeSubscribe(1, "whinechat/v1/t")[0])
        assertEquals(0x30.toByte(), MqttCarrierTransport.encodePublish("whinechat/v1/t", "hi".toByteArray())[0])
        assertEquals(0xC0.toByte(), MqttCarrierTransport.encodePingReq()[0])
    }

    @Test
    fun acousticFskModemRoundTripsShortPayload() {
        val payload = "WC:abcd:1234:Deniz".toByteArray(Charsets.UTF_8)
        val pcm = AcousticFskModem.synthesizePcm(payload)
        val decoded = AcousticFskModem.decodePcm(pcm)
        assertNotNull(decoded)
        assertEquals("WC:abcd:1234:Deniz", String(decoded!!, Charsets.UTF_8))
    }

    @Test
    fun animatedQrSplitAndReassembleFallbackRoundTrips() {
        val data = "whinechat-offline-bundle-payload-with-multiple-frames-1234567890".toByteArray()
        val frames = NativeCryptoBridge.splitQrFrames(data, chunkBytes = 32)
        assertTrue(frames.size >= 2)
        val restored = NativeCryptoBridge.reassembleQrFrames(frames.reversed())
        assertNotNull(restored)
        assertEquals(String(data), String(restored!!))
    }

    @Test
    fun mqttEndpointParserDetectsTlsAndPort8883() {
        val tls = MqttCarrierTransport.parseEndpoint("tls://test.mosquitto.org:8883")
        assertNotNull(tls)
        assertEquals("test.mosquitto.org", tls!!.host)
        assertEquals(8883, tls.port)
        assertTrue(tls.useTls)

        val implicit = MqttCarrierTransport.parseEndpoint("broker.emqx.io:8883")
        assertNotNull(implicit)
        assertTrue(implicit!!.useTls)

        val plain = MqttCarrierTransport.parseEndpoint("tcp://127.0.0.1:1883")
        assertNotNull(plain)
        assertTrue(!plain!!.useTls)
    }

    @Test
    fun dhtTrackerLoraYggdrasilAndCooccurrenceHelpersWork() {
        val gp = Bep5DhtClient.encodeGetPeers(ByteArray(20) { 0x42 })
        assertTrue(String(gp, Charsets.ISO_8859_1).contains("get_peers"))

        val conn = BtTrackerRendezvous.encodeUdpConnectRequest(777)
        assertEquals(16, conn.size)
        val resp = ByteArray(16)
        resp[4] = 0; resp[5] = 0; resp[6] = 0x03; resp[7] = 0x09 // tx=777
        resp[15] = 42
        assertEquals(42L, BtTrackerRendezvous.parseUdpConnectResponse(resp, 777))

        val wrapped = LoraMeshtasticAdapter.wrapFrame(0x11, 3, "hi-lora".toByteArray())
        val unwrapped = LoraMeshtasticAdapter.unwrapFrame(wrapped)
        assertNotNull(unwrapped)
        assertEquals(0x11.toByte(), unwrapped!!.first)
        assertEquals("hi-lora", String(unwrapped.third))

        val yggAddr = ByteArray(16).also { it[0] = 0x02 }
        val nonYgg = ByteArray(16).also { it[0] = 0x20 }
        assertTrue(YggdrasilPeerAdapter.isYggdrasilIpv6(yggAddr))
        assertTrue(!YggdrasilPeerAdapter.isYggdrasilIpv6(nonYgg))

        val related = CooccurrenceTracker.suggestRelated(
            myTags = listOf("Cycling", "Coffee"),
            peers = listOf(
                com.whinechat.model.PeerSummary("p1", "A", "AAAA", listOf("Cycling", "Jazz", "Baking")),
                com.whinechat.model.PeerSummary("p2", "B", "BBBB", listOf("Coffee", "Jazz")),
            ),
        )
        assertEquals("Jazz", related.first())
    }

    @Test
    fun btTrackerParsesIpv4Ipv6DictAndWebTorrentJson() {
        // Compact IPv4 5:peers
        val v4 = byteArrayOf(198.toByte(), 51, 100, 12, (6881 ushr 8).toByte(), (6881 and 0xFF).toByte())
        val bodyV4 = "d8:intervali60e5:peers6:".toByteArray(Charsets.ISO_8859_1) + v4 + "e".toByteArray(Charsets.ISO_8859_1)
        assertEquals(listOf("198.51.100.12" to 6881), BtTrackerRendezvous.parseHttpCompactPeers(bodyV4))

        // Compact IPv6 6:peers6 (18 bytes: 2001:db8::1 port 4001)
        val v6 = ByteArray(18).apply {
            this[0] = 0x20; this[1] = 0x01; this[2] = 0x0d; this[3] = 0xb8.toByte()
            this[15] = 0x01
            this[16] = (4001 ushr 8).toByte(); this[17] = (4001 and 0xFF).toByte()
        }
        val bodyV6 = "d8:intervali60e6:peers618:".toByteArray(Charsets.ISO_8859_1) + v6 + "e".toByteArray(Charsets.ISO_8859_1)
        val parsedV6 = BtTrackerRendezvous.parseHttpCompactPeersV6(bodyV6)
        assertEquals(1, parsedV6.size)
        assertEquals(4001, parsedV6[0].second)
        assertTrue(parsedV6[0].first.startsWith("[2001:db8:"))

        // Dict peer list
        val dictBody = "d5:peersld2:ip13:203.0.113.1004:porti4005eeee".toByteArray(Charsets.ISO_8859_1)
        assertEquals(listOf("203.0.113.100" to 4005), BtTrackerRendezvous.parseHttpDictPeers(dictBody))

        // WebTorrent announce JSON & offer/peers response parsing
        val annJson = BtTrackerRendezvous.buildWebTorrentAnnounceJson("aa".repeat(20), sdpOffer = "v=0\r\n")
        assertTrue(annJson.contains("\"action\":\"announce\""))
        assertTrue(annJson.contains("\"offers\""))

        var gotOffer = ""
        val endpoints = mutableListOf<Pair<String, Int>>()
        val wtResp = """{"peer_id":"peer123","offer":{"type":"offer","sdp":"v=0\r\n"},"peers":[{"ip":"192.0.2.9","port":5001}]}"""
        assertTrue(
            BtTrackerRendezvous.parseWebTorrentResponse(
                wtResp,
                onWebRtcOffer = { gotOffer = it },
                onPeerEndpoint = { h, p -> endpoints += h to p },
            ),
        )
        assertTrue(gotOffer.contains("webrtc_offer"))
        assertEquals(listOf("192.0.2.9" to 5001), endpoints)
    }

    @Test
    fun nostrUpdatePoolDeduplicatesAndDoesNotChurnTrackedRelays() {
        val statuses = mutableListOf<String>()
        val transport = NostrRelayTransport(
            onPeerDiscovered = { _, _ -> },
            onIncomingCipherEnvelope = {},
            onRelayAcceptedEvent = { _, _ -> },
            onStatusChanged = { _, _, _, note -> statuses += note },
        )
        try {
            val base = listOf(
                com.whinechat.model.InstanceEntry("n1", "nostr", "wss://relay1.invalid", "op1", true, 0.5f, 0, false),
                com.whinechat.model.InstanceEntry("n2", "nostr", "wss://relay2.invalid", "op2", true, 0.5f, 0, false),
                com.whinechat.model.InstanceEntry("n3", "nostr", "wss://relay3.invalid", "op3", true, 0.5f, 0, false),
            )
            transport.updatePool(base, maxRelays = 3)
            val expanded = base + com.whinechat.model.InstanceEntry("n4", "nostr", "wss://relay4.invalid", "op4", true, 0.5f, 0, false)
            repeat(5) {
                transport.updatePool(expanded, maxRelays = 3)
            }
            assertTrue(transport.trackedRelayCount() <= 3)
            assertTrue(transport.seenRelayCount() >= 4)
            // Status callback must be deduplicated across repeated no-op pool updates.
            assertEquals(1, statuses.count { it == "Connecting…" })
        } finally {
            transport.stop()
        }
    }

    @Test
    fun directTcpRoutesSealedV2AndMlsMsgAndReturnsAck() {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
        val received = mutableListOf<String>()
        val acks = mutableListOf<String>()
        val server = DirectTcpTransport(
            scope = scope,
            onPeerHello = { _, _, _ -> },
            onIncomingEnvelope = { env, _ -> received += env },
            onDeliveryAck = { id -> acks += id },
            onStatusChanged = { _, _, _ -> },
        )
        try {
            server.start(0)
            val port = server.listeningPort
            assertTrue(port > 0)
            val ok1 = kotlinx.coroutines.runBlocking {
                server.sendEnvelope("127.0.0.1", port, """{"type":"sealed_v2","id":"s-1","eph":"${"aa".repeat(32)}","blob":"xx"}""")
            }
            val ok2 = kotlinx.coroutines.runBlocking {
                server.sendEnvelope("127.0.0.1", port, """{"type":"mls_msg","id":"m-1","group_id":"g1","mls":"yy"}""")
            }
            assertTrue(ok1 && ok2)
            assertEquals(2, received.size)
            assertEquals(listOf("s-1", "m-1"), acks)
        } finally {
            server.stop()
        }
    }

    @Test
    fun nostrAnchorRelaysOverlapAndHandleKind30078EnvelopesAndRejections() {
        val cipherReceived = mutableListOf<String>()
        val t1 = NostrRelayTransport(
            onPeerDiscovered = { _, _ -> },
            onIncomingCipherEnvelope = { cipherReceived += it },
            onRelayAcceptedEvent = { _, _ -> },
            onStatusChanged = { _, _, _, _ -> },
        )
        val t2 = NostrRelayTransport(
            onPeerDiscovered = { _, _ -> },
            onIncomingCipherEnvelope = {},
            onRelayAcceptedEvent = { _, _ -> },
            onStatusChanged = { _, _, _, _ -> },
        )
        try {
            val urls = (1..30).map { "wss://relay$it.example" }
            val pick1 = t1.selectCandidateRelays(urls, listOf("wss://relay22.example", "wss://relay17.example"), 5)
            val pick2 = t2.selectCandidateRelays(urls, listOf("wss://relay9.example", "wss://relay30.example"), 5)
            assertTrue(pick1.intersect(pick2.toSet()).size >= 2)
            assertTrue(pick1.contains("wss://relay1.example") && pick1.contains("wss://relay2.example"))

            val envContent = """{"type":"sealed_v2","id":"e1","eph":"${"bb".repeat(32)}","blob":"zz"}"""
            val event = """["EVENT","wc-inbox",{"kind":30078,"content":${kotlinx.serialization.json.JsonPrimitive(envContent)}}]"""
            t1.handleRelayMessageForTest("wss://relay1.example", event)
            assertEquals(listOf(envContent), cipherReceived)

            t1.handleRelayMessageForTest("wss://relay1.example", """["OK","ev-1",false,"restricted: paid relay"]""")
            assertTrue(t1.isRelayRejected("wss://relay1.example"))
            val afterReject = t1.selectCandidateRelays(urls, emptyList(), 5)
            assertTrue(!afterReject.contains("wss://relay1.example"))
        } finally {
            t1.stop()
            t2.stop()
        }
    }

    @Test
    fun ntfyPrioritizesNtfyShFirstEvenWhenAlphabetical() {
        val t = NtfyMailboxTransport()
        val entries = listOf(
            com.whinechat.model.InstanceEntry("a", "ntfy", "https://ntfy.adminforge.de", "op", true, 0.9f, 10, false),
            com.whinechat.model.InstanceEntry("b", "ntfy", "https://ntfy.envs.net", "op", true, 0.9f, 10, false),
            com.whinechat.model.InstanceEntry("c", "ntfy", "https://ntfy.sh", "op", true, 0.5f, 50, false),
        )
        val ordered = t.ntfyBaseUrls(entries)
        assertEquals("https://ntfy.sh", ordered.first())
        assertEquals(3, ordered.size)
    }
}
