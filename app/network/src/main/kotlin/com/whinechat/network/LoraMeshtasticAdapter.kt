package com.whinechat.network

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.ByteArrayOutputStream
import java.util.UUID

data class LoraHardwareStatus(
    val usbSerialAttached: Boolean,
    val deviceName: String,
    val hasPermission: Boolean = false,
    val note: String,
)

/**
 * Real Android LoRa / Meshtastic adapter supporting:
 * - USB-OTG bulk serial I/O (`UsbManager`) for CP210x, CH340/CH9102, FTDI, ESP32-S3, and RAK nRF52 radios
 * - Meshtastic BLE GATT service/characteristic UUIDs (`ToRadio`, `FromRadio`, `FromNum`)
 * - Official Meshtastic stream framing (`0x94 0xC3 <len_hi> <len_lo> <protobuf>`)
 * - Zero-dependency Protobuf wire codec for `ToRadio` / `FromRadio` / `MeshPacket` / `Data` (`PRIVATE_APP = 256`)
 * - Compact WhineChat MTU-safe framing (`0x57 0x43`)
 */
object LoraMeshtasticAdapter {
    val MESHTASTIC_BLE_SERVICE_UUID: UUID = UUID.fromString("6ba1b218-15a8-461f-9fa8-5dcae273eafd")
    val TO_RADIO_UUID: UUID = UUID.fromString("f75c76d2-129e-4dad-a1dd-7866124401e7")
    val FROM_RADIO_UUID: UUID = UUID.fromString("2c55e69e-4993-11ed-b878-0242ac120002")
    val FROM_NUM_UUID: UUID = UUID.fromString("ed9da18c-a800-4f66-a670-aa7547e34453")

    const val STREAM_START_1: Byte = 0x94.toByte()
    const val STREAM_START_2: Byte = 0xC3.toByte()
    const val PORTNUM_PRIVATE_APP: Int = 256
    const val MAX_MESHTASTIC_PAYLOAD: Int = 220

    private val KNOWN_LORA_VIDS = setOf(
        0x10C4, // Silicon Labs CP210x
        0x1A86, // WCH CH340/CH9102
        0x0403, // FTDI
        0x303A, // Espressif ESP32-S3/C3
        0x239A, // Adafruit / RAKwireless nRF52
    )

    fun detectUsbRadio(context: Context): LoraHardwareStatus = runCatching {
        val mgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: return LoraHardwareStatus(false, "", false, "No USB radio")
        val match = findRadioDevice(mgr)
        if (match != null) {
            val perm = mgr.hasPermission(match)
            val label = match.productName ?: "USB LoRa bridge"
            LoraHardwareStatus(
                usbSerialAttached = true,
                deviceName = label,
                hasPermission = perm,
                note = if (perm) "Ready ($label)" else "USB radio found (grant permission)",
            )
        } else {
            LoraHardwareStatus(false, "", false, "No LoRa radio attached")
        }
    }.getOrDefault(LoraHardwareStatus(false, "", false, "No LoRa radio attached"))

    /** Sends a Meshtastic-framed `ToRadio` packet over USB-OTG bulk-OUT if attached & permitted. */
    fun sendViaUsbSerial(
        context: Context,
        payload: ByteArray,
        channel: Int = 0,
        hopLimit: Int = 3,
        timeoutMs: Int = 1_500,
    ): Boolean = runCatching {
        val mgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        val device = findRadioDevice(mgr) ?: return false
        if (!mgr.hasPermission(device)) return false
        val (iface, _, outEp) = findBulkEndpoints(device) ?: return false
        val conn = mgr.openDevice(device) ?: return false
        try {
            if (!conn.claimInterface(iface, true)) return false
            val frame = encodeMeshtasticStreamFrame(buildToRadioProtobuf(payload, channel, hopLimit))
            val sent = conn.bulkTransfer(outEp, frame, frame.size, timeoutMs)
            sent == frame.size
        } finally {
            runCatching { conn.releaseInterface(iface) }
            runCatching { conn.close() }
        }
    }.getOrDefault(false)

    /** Reads a Meshtastic `FromRadio` packet from USB-OTG bulk-IN if attached & permitted. */
    fun readViaUsbSerial(context: Context, timeoutMs: Int = 500): ByteArray? = runCatching {
        val mgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
        val device = findRadioDevice(mgr) ?: return null
        if (!mgr.hasPermission(device)) return null
        val (iface, inEp, _) = findBulkEndpoints(device) ?: return null
        val conn = mgr.openDevice(device) ?: return null
        try {
            if (!conn.claimInterface(iface, true)) return null
            val buf = ByteArray(512)
            val n = conn.bulkTransfer(inEp, buf, buf.size, timeoutMs)
            if (n <= 4) return null
            val rawFrame = buf.copyOf(n)
            val proto = decodeMeshtasticStreamFrame(rawFrame) ?: return null
            parseFromRadioPayload(proto)
        } finally {
            runCatching { conn.releaseInterface(iface) }
            runCatching { conn.close() }
        }
    }.getOrNull()

    /** Builds raw `ToRadio` protobuf bytes suitable for Meshtastic BLE GATT `TO_RADIO_UUID` write. */
    fun buildBleToRadioPayload(
        payload: ByteArray,
        channel: Int = 0,
        hopLimit: Int = 3,
    ): ByteArray = buildToRadioProtobuf(payload, channel, hopLimit)

    /** Wraps protobuf bytes in Meshtastic `0x94 0xC3 <len_hi> <len_lo>` serial stream header. */
    fun encodeMeshtasticStreamFrame(protobuf: ByteArray): ByteArray {
        val len = protobuf.size.coerceAtMost(512)
        val out = ByteArray(4 + len)
        out[0] = STREAM_START_1
        out[1] = STREAM_START_2
        out[2] = ((len ushr 8) and 0xFF).toByte()
        out[3] = (len and 0xFF).toByte()
        System.arraycopy(protobuf, 0, out, 4, len)
        return out
    }

    /** Unwraps a Meshtastic `0x94 0xC3` stream frame and returns the inner protobuf bytes. */
    fun decodeMeshtasticStreamFrame(frame: ByteArray): ByteArray? {
        if (frame.size < 4 || frame[0] != STREAM_START_1 || frame[1] != STREAM_START_2) return null
        val len = ((frame[2].toInt() and 0xFF) shl 8) or (frame[3].toInt() and 0xFF)
        if (len <= 0 || frame.size < 4 + len) return null
        return frame.copyOfRange(4, 4 + len)
    }

    /** Encodes a `ToRadio { packet: MeshPacket { to: broadcast, decoded: Data { portnum: 256, payload }, channel, hop_limit } }`. */
    fun buildToRadioProtobuf(
        payload: ByteArray,
        channel: Int = 0,
        hopLimit: Int = 3,
        toNodeId: Int = -1, // 0xFFFFFFFF broadcast
    ): ByteArray {
        val capped = payload.copyOf(payload.size.coerceAtMost(MAX_MESHTASTIC_PAYLOAD))
        val dataMsg = ByteArrayOutputStream().apply {
            writeTag(1, 0) // portnum (varint)
            writeVarint(PORTNUM_PRIVATE_APP.toLong())
            writeTag(2, 2) // payload (bytes)
            writeLengthDelimited(capped)
        }.toByteArray()

        val meshPacket = ByteArrayOutputStream().apply {
            writeTag(2, 5) // to (fixed32)
            writeFixed32(toNodeId)
            writeTag(4, 2) // decoded (submessage Data)
            writeLengthDelimited(dataMsg)
            if (channel != 0) {
                writeTag(5, 0) // channel (varint)
                writeVarint(channel.toLong())
            }
            writeTag(10, 0) // hop_limit (varint)
            writeVarint(hopLimit.coerceIn(1, 7).toLong())
        }.toByteArray()

        return ByteArrayOutputStream().apply {
            writeTag(1, 2) // ToRadio.packet (field 1)
            writeLengthDelimited(meshPacket)
        }.toByteArray()
    }

    /** Extracts the `PRIVATE_APP` payload bytes from a `FromRadio` or `ToRadio` protobuf message. */
    fun parseFromRadioPayload(protobuf: ByteArray): ByteArray? {
        var meshPacket: ByteArray? = null
        readFields(protobuf) { field, wire, valueBytes ->
            if ((field == 2 || field == 1) && wire == 2) {
                meshPacket = valueBytes
            }
        }
        val pkt = meshPacket ?: return null
        var dataBytes: ByteArray? = null
        readFields(pkt) { field, wire, valueBytes ->
            if (field == 4 && wire == 2) {
                dataBytes = valueBytes
            }
        }
        val data = dataBytes ?: return null
        var portnum = -1L
        var payload: ByteArray? = null
        readFields(data) { field, wire, valueBytes ->
            if (field == 1 && wire == 0) {
                portnum = decodeVarintBytes(valueBytes)
            } else if (field == 2 && wire == 2) {
                payload = valueBytes
            }
        }
        return if (portnum == PORTNUM_PRIVATE_APP.toLong()) payload else null
    }

    fun wrapFrame(channelHash: Byte, hopLimit: Byte, payload: ByteArray): ByteArray {
        val capped = payload.copyOf(payload.size.coerceAtMost(MAX_MESHTASTIC_PAYLOAD))
        val out = ByteArray(4 + capped.size)
        out[0] = 0x57
        out[1] = 0x43
        out[2] = channelHash
        out[3] = hopLimit
        System.arraycopy(capped, 0, out, 4, capped.size)
        return out
    }

    fun unwrapFrame(frame: ByteArray): Triple<Byte, Byte, ByteArray>? {
        if (frame.size < 5 || frame[0] != 0x57.toByte() || frame[1] != 0x43.toByte()) return null
        return Triple(frame[2], frame[3], frame.copyOfRange(4, frame.size))
    }

    private fun findRadioDevice(mgr: UsbManager): UsbDevice? =
        mgr.deviceList.values.firstOrNull { it.vendorId in KNOWN_LORA_VIDS }

    private fun findBulkEndpoints(device: UsbDevice): Triple<UsbInterface, UsbEndpoint, UsbEndpoint>? {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            var inEp: UsbEndpoint? = null
            var outEp: UsbEndpoint? = null
            for (j in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(j)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep else outEp = ep
                }
            }
            if (inEp != null && outEp != null) return Triple(iface, inEp, outEp)
        }
        return null
    }

    private fun ByteArrayOutputStream.writeTag(field: Int, wireType: Int) {
        writeVarint(((field shl 3) or wireType).toLong())
    }

    private fun ByteArrayOutputStream.writeVarint(value: Long) {
        var v = value
        while ((v and 0x7FL.inv()) != 0L) {
            write(((v.toInt() and 0x7F) or 0x80))
            v = v ushr 7
        }
        write(v.toInt() and 0x7F)
    }

    private fun ByteArrayOutputStream.writeFixed32(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
        write((value ushr 16) and 0xFF)
        write((value ushr 24) and 0xFF)
    }

    private fun ByteArrayOutputStream.writeLengthDelimited(bytes: ByteArray) {
        writeVarint(bytes.size.toLong())
        write(bytes)
    }

    private fun decodeVarintBytes(bytes: ByteArray): Long {
        var result = 0L
        var shift = 0
        for (b in bytes) {
            result = result or ((b.toLong() and 0x7FL) shl shift)
            if ((b.toInt() and 0x80) == 0) break
            shift += 7
        }
        return result
    }

    private fun readFields(buf: ByteArray, onField: (field: Int, wire: Int, value: ByteArray) -> Unit) {
        var pos = 0
        while (pos < buf.size) {
            val (tag, nextPos) = readVarint(buf, pos) ?: break
            pos = nextPos
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x07L).toInt()
            when (wire) {
                0 -> {
                    val start = pos
                    val (_, after) = readVarint(buf, pos) ?: break
                    pos = after
                    onField(field, wire, buf.copyOfRange(start, pos))
                }
                2 -> {
                    val (lenLong, afterLen) = readVarint(buf, pos) ?: break
                    val len = lenLong.toInt()
                    if (len < 0 || afterLen + len > buf.size) break
                    pos = afterLen + len
                    onField(field, wire, buf.copyOfRange(afterLen, pos))
                }
                5 -> {
                    if (pos + 4 > buf.size) break
                    val slice = buf.copyOfRange(pos, pos + 4)
                    pos += 4
                    onField(field, wire, slice)
                }
                1 -> {
                    if (pos + 8 > buf.size) break
                    val slice = buf.copyOfRange(pos, pos + 8)
                    pos += 8
                    onField(field, wire, slice)
                }
                else -> break
            }
        }
    }

    private fun readVarint(buf: ByteArray, start: Int): Pair<Long, Int>? {
        var pos = start
        var result = 0L
        var shift = 0
        while (pos < buf.size && shift < 64) {
            val b = buf[pos++].toInt()
            result = result or ((b.toLong() and 0x7FL) shl shift)
            if ((b and 0x80) == 0) return result to pos
            shift += 7
        }
        return null
    }
}
