package com.whinechat.network

import android.content.Context
import android.hardware.usb.UsbManager
import java.util.UUID

data class LoraHardwareStatus(
    val usbSerialAttached: Boolean,
    val deviceName: String,
    val note: String,
)

/**
 * Hardware detector and compact MTU-safe frame codec (`0x57 0x43` magic) for
 * external LoRa / Meshtastic-class USB-Serial or BLE radios.
 */
object LoraMeshtasticAdapter {
    val MESHTASTIC_BLE_SERVICE_UUID: UUID = UUID.fromString("6ba1b218-15a8-461f-9fa8-5dcae273eafd")

    // Common USB-Serial & ESP32/nRF52 VIDs used by Heltec, RAK, LilyGO, T-Beam boards.
    private val KNOWN_LORA_VIDS = setOf(
        0x10C4, // Silicon Labs CP210x
        0x1A86, // WCH CH340/CH9102
        0x0403, // FTDI
        0x303A, // Espressif ESP32-S3/C3
        0x239A, // Adafruit / RAKwireless nRF52
    )

    fun detectUsbRadio(context: Context): LoraHardwareStatus = runCatching {
        val mgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: return LoraHardwareStatus(false, "", "No USB radio")
        val match = mgr.deviceList.values.firstOrNull { it.vendorId in KNOWN_LORA_VIDS }
        if (match != null) {
            LoraHardwareStatus(
                usbSerialAttached = true,
                deviceName = match.productName ?: "USB LoRa bridge",
                note = "Detected ${match.productName ?: "USB serial radio"}",
            )
        } else {
            LoraHardwareStatus(false, "", "No LoRa radio attached")
        }
    }.getOrDefault(LoraHardwareStatus(false, "", "No LoRa radio attached"))

    fun wrapFrame(channelHash: Byte, hopLimit: Byte, payload: ByteArray): ByteArray {
        val capped = payload.copyOf(payload.size.coerceAtMost(220))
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
}
