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
}
