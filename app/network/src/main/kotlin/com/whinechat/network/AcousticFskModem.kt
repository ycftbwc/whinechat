package com.whinechat.network

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Last-resort offline acoustic 16-ary FSK modem using Rust-generated tone
 * tables (`encodeFskTones`), preamble + CRC-16 framing, `AudioTrack` output,
 * and Goertzel frequency detection via `AudioRecord`.
 */
object AcousticFskModem {
    const val SAMPLE_RATE = 44_100
    const val BASE_HZ = 1800
    const val STEP_HZ = 120
    const val SYMBOL_MS = 45
    private const val PREAMBLE_HZ = 1200

    fun crc16(data: ByteArray): Int {
        var crc = 0xFFFF
        for (b in data) {
            crc = crc xor ((b.toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if ((crc and 0x8000) != 0) (crc shl 1) xor 0x1021 else crc shl 1
            }
        }
        return crc and 0xFFFF
    }

    fun framePayload(payload: ByteArray): ByteArray {
        val len = payload.size.coerceAtMost(96)
        val body = payload.copyOf(len)
        val crc = crc16(body)
        val out = ByteArray(1 + len + 2)
        out[0] = len.toByte()
        System.arraycopy(body, 0, out, 1, len)
        out[1 + len] = ((crc ushr 8) and 0xFF).toByte()
        out[2 + len] = (crc and 0xFF).toByte()
        return out
    }

    fun unframePayload(framed: ByteArray): ByteArray? {
        if (framed.size < 3) return null
        val len = framed[0].toInt() and 0xFF
        if (framed.size < 1 + len + 2) return null
        val body = framed.copyOfRange(1, 1 + len)
        val expected = ((framed[1 + len].toInt() and 0xFF) shl 8) or (framed[2 + len].toInt() and 0xFF)
        return if (crc16(body) == expected) body else null
    }

    fun synthesizePcm(payload: ByteArray): ShortArray {
        val framed = framePayload(payload)
        val tones = NativeCryptoBridge.encodeFskTones(framed, BASE_HZ, STEP_HZ)
        val samplesPerSym = SAMPLE_RATE * SYMBOL_MS / 1000
        val totalSymbols = 2 + tones.size // 2 preamble tones + data nibbles
        val pcm = ShortArray(totalSymbols * samplesPerSym)
        val freqs = IntArray(totalSymbols)
        freqs[0] = PREAMBLE_HZ
        freqs[1] = PREAMBLE_HZ + 240
        System.arraycopy(tones, 0, freqs, 2, tones.size)

        var pos = 0
        for (freq in freqs) {
            for (i in 0 until samplesPerSym) {
                val env = when {
                    i < 64 -> i / 64.0
                    i > samplesPerSym - 64 -> (samplesPerSym - i) / 64.0
                    else -> 1.0
                }
                val sample = sin(2.0 * PI * freq * i / SAMPLE_RATE) * 0.65 * env
                pcm[pos++] = (sample * Short.MAX_VALUE).toInt().toShort()
            }
        }
        return pcm
    }

    fun decodePcm(pcm: ShortArray): ByteArray? {
        val samplesPerSym = SAMPLE_RATE * SYMBOL_MS / 1000
        if (pcm.size < samplesPerSym * 8) return null
        val candidateFreqs = IntArray(16) { BASE_HZ + it * STEP_HZ }
        // Locate preamble tone offset.
        var startIdx = -1
        var off = 0
        while (off + samplesPerSym * 4 <= pcm.size) {
            val p0 = goertzelPower(pcm, off, samplesPerSym, PREAMBLE_HZ)
            val p1 = goertzelPower(pcm, off + samplesPerSym, samplesPerSym, PREAMBLE_HZ + 240)
            if (p0 > 1e6 && p1 > 1e6) {
                startIdx = off + samplesPerSym * 2
                break
            }
            off += samplesPerSym / 4
        }
        if (startIdx < 0) return null

        val nibbles = mutableListOf<Int>()
        var cursor = startIdx
        while (cursor + samplesPerSym <= pcm.size) {
            var bestSym = 0
            var bestPow = 0.0
            for (s in candidateFreqs.indices) {
                val pow = goertzelPower(pcm, cursor, samplesPerSym, candidateFreqs[s])
                if (pow > bestPow) {
                    bestPow = pow
                    bestSym = s
                }
            }
            if (bestPow < 5e5) break
            nibbles += bestSym
            cursor += samplesPerSym
        }
        if (nibbles.size < 6) return null
        val bytes = ByteArray(nibbles.size / 2) { i ->
            ((nibbles[i * 2] shl 4) or nibbles[i * 2 + 1]).toByte()
        }
        return unframePayload(bytes)
    }

    private fun goertzelPower(samples: ShortArray, offset: Int, len: Int, targetHz: Int): Double {
        val k = (0.5 + len.toDouble() * targetHz / SAMPLE_RATE).toInt()
        val omega = 2.0 * PI * k / len
        val coeff = 2.0 * cos(omega)
        var s0: Double
        var s1 = 0.0
        var s2 = 0.0
        for (i in 0 until len) {
            s0 = samples[offset + i].toDouble() + coeff * s1 - s2
            s2 = s1
            s1 = s0
        }
        return s1 * s1 + s2 * s2 - coeff * s1 * s2
    }

    suspend fun transmit(payload: ByteArray): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val pcm = synthesizePcm(payload)
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(pcm, 0, pcm.size)
            track.play()
            Thread.sleep((pcm.size * 1000L / SAMPLE_RATE) + 150L)
            track.release()
            true
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    suspend fun listenOnce(durationMs: Int = 5_000): ByteArray? = withContext(Dispatchers.IO) {
        val totalSamples = SAMPLE_RATE * durationMs / 1000
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4096)
        val rec = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf,
            )
        }.getOrNull() ?: return@withContext null
        return@withContext try {
            val buf = ShortArray(totalSamples)
            var offset = 0
            rec.startRecording()
            while (offset < totalSamples) {
                val n = rec.read(buf, offset, (totalSamples - offset).coerceAtMost(minBuf / 2))
                if (n <= 0) break
                offset += n
            }
            rec.stop()
            decodePcm(buf.copyOf(offset))
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { rec.release() }
        }
    }
}
