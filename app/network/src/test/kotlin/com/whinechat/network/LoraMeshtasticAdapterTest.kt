package com.whinechat.network

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LoraMeshtasticAdapterTest {
    @Test
    fun meshtasticStreamFrameAndProtobufRoundtrip() {
        val sample = "whinechat-lora-msg-v050".toByteArray(Charsets.UTF_8)
        val proto = LoraMeshtasticAdapter.buildToRadioProtobuf(sample, channel = 2, hopLimit = 4)
        val framed = LoraMeshtasticAdapter.encodeMeshtasticStreamFrame(proto)
        assertEquals(LoraMeshtasticAdapter.STREAM_START_1, framed[0])
        assertEquals(LoraMeshtasticAdapter.STREAM_START_2, framed[1])

        val decodedProto = LoraMeshtasticAdapter.decodeMeshtasticStreamFrame(framed)
        assertNotNull(decodedProto)
        val extracted = LoraMeshtasticAdapter.parseFromRadioPayload(decodedProto!!)
        assertArrayEquals(sample, extracted)
    }

    @Test
    fun compactWhineChatFrameRoundtripAndRejectsBadMagic() {
        val payload = "wc-compact".toByteArray(Charsets.UTF_8)
        val frame = LoraMeshtasticAdapter.wrapFrame(0x12, 0x03, payload)
        val parsed = LoraMeshtasticAdapter.unwrapFrame(frame)
        assertNotNull(parsed)
        assertEquals(0x12.toByte(), parsed!!.first)
        assertEquals(0x03.toByte(), parsed.second)
        assertArrayEquals(payload, parsed.third)
        assertNull(LoraMeshtasticAdapter.unwrapFrame(byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04)))
    }
}
