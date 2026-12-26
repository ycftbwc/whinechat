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
}
