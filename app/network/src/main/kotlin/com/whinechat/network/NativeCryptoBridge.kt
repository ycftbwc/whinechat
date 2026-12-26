package com.whinechat.network

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class DerivedNativeIdentity(
    val seedHex: String,
    val ed25519PubHex: String,
    val x25519PubHex: String,
    val nostrPubHex: String,
    val shortFingerprint: String,
)

/**
 * Clean reflection facade over UniFFI-generated `uniffi.whinechat_ffi` exports,
 * with safe JVM/Android fallbacks so unit tests and environments without `.so`
 * artifacts keep working deterministically.
 */
object NativeCryptoBridge {
    private val ffiClass: Class<*>? by lazy {
        if (!WhineChatNativeBridge.isLoaded) return@lazy null
        runCatching { Class.forName("uniffi.whinechat_ffi.Whinechat_ffiKt") }.getOrNull()
    }

    val isNativeActive: Boolean
        get() = ffiClass != null

    fun coreVersion(): String = runCatching {
        ffiClass?.getMethod("coreVersion")?.invoke(null) as? String
    }.getOrNull() ?: "fallback"

    fun hardwareAesEnabled(): Boolean = runCatching {
        ffiClass?.getMethod("hardwareAesEnabled")?.invoke(null) as? Boolean
    }.getOrNull() ?: false

    fun deriveIdentityFromSeed(seedHex: String): DerivedNativeIdentity? {
        val cls = ffiClass ?: return null
        return runCatching {
            val rec = cls.getMethod("deriveIdentityFromSeed", String::class.java)
                .invoke(null, seedHex) ?: return null
            val rc = rec.javaClass
            DerivedNativeIdentity(
                seedHex = rc.getMethod("getSeedHex").invoke(rec) as String,
                ed25519PubHex = rc.getMethod("getEd25519PubkeyHex").invoke(rec) as String,
                x25519PubHex = rc.getMethod("getX25519PubkeyHex").invoke(rec) as String,
                nostrPubHex = rc.getMethod("getNostrPubkeyHex").invoke(rec) as String,
                shortFingerprint = rc.getMethod("getShortFingerprint").invoke(rec) as String,
            )
        }.getOrNull()
    }

    fun signNostrEventJson(
        seedHex: String,
        createdAt: Long,
        kind: Int,
        tagsJson: String,
        content: String,
    ): String {
        val cls = ffiClass ?: return ""
        return runCatching {
            cls.getMethod(
                "signNostrEventJson",
                String::class.java,
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
                String::class.java,
            ).invoke(null, seedHex, createdAt, kind, tagsJson, content) as? String ?: ""
        }.getOrDefault("")
    }

    fun deriveSharedSecretHex(mySeedHex: String, peerX25519PubHex: String): String {
        val cls = ffiClass
        if (cls != null) {
            val res = runCatching {
                cls.getMethod("deriveSharedSecretHex", String::class.java, String::class.java)
                    .invoke(null, mySeedHex, peerX25519PubHex) as? String
            }.getOrNull()
            if (!res.isNullOrBlank()) return res
        }
        return ""
    }

    fun encryptBoxBase64(keyHex: String, plaintext: String, aad: String): String {
        val cls = ffiClass
        if (cls != null) {
            val res = runCatching {
                cls.getMethod("encryptBoxBase64", String::class.java, String::class.java, String::class.java)
                    .invoke(null, keyHex, plaintext, aad) as? String
            }.getOrNull()
            if (!res.isNullOrBlank()) return res
        }
        // Portable AES-256-GCM fallback (distinct 0xF1 prefix) for JVM tests / non-native envs.
        return runCatching {
            val key = hexToBytes(keyHex) ?: return ""
            val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
            val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val packet = ByteArray(1 + 12 + ct.size)
            packet[0] = 0xF1.toByte()
            System.arraycopy(nonce, 0, packet, 1, 12)
            System.arraycopy(ct, 0, packet, 13, ct.size)
            Base64.getEncoder().encodeToString(packet)
        }.getOrDefault("")
    }

    fun decryptBoxBase64(keyHex: String, encoded: String, aad: String): String {
        val raw = runCatching { Base64.getDecoder().decode(encoded.trim()) }.getOrNull() ?: return ""
        if (raw.size < 29) return ""
        if (raw[0] == 0xF1.toByte()) {
            return runCatching {
                val key = hexToBytes(keyHex) ?: return ""
                val nonce = raw.copyOfRange(1, 13)
                val ct = raw.copyOfRange(13, raw.size)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
                String(cipher.doFinal(ct), Charsets.UTF_8)
            }.getOrDefault("")
        }
        val cls = ffiClass ?: return ""
        return runCatching {
            cls.getMethod("decryptBoxBase64", String::class.java, String::class.java, String::class.java)
                .invoke(null, keyHex, encoded, aad) as? String ?: ""
        }.getOrDefault("")
    }

    fun generateRecoveryPhrase(): String = runCatching {
        ffiClass?.getMethod("generateRecoveryPhrase")?.invoke(null) as? String
    }.getOrNull().orEmpty()

    fun generateTotpSecretBase32(): String {
        val native = runCatching {
            ffiClass?.getMethod("generateTotpSecretBase32")?.invoke(null) as? String
        }.getOrNull()
        if (!native.isNullOrBlank()) return native
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val bytes = ByteArray(20).also { SecureRandom().nextBytes(it) }
        return encodeBase32(bytes, alphabet)
    }

    fun verifyTotp(secretBase32: String, code: String): Boolean {
        val clean = code.trim()
        if (clean.length != 6 || !clean.all { it.isDigit() }) return false
        val cls = ffiClass
        if (cls != null) {
            val res = runCatching {
                cls.getMethod("verifyTotp", String::class.java, String::class.java)
                    .invoke(null, secretBase32, clean) as? Boolean
            }.getOrNull()
            if (res != null) return res
        }
        // RFC 6238 HMAC-SHA1 fallback (30s window, +/- 1 step skew).
        val key = decodeBase32(secretBase32) ?: return false
        val step = System.currentTimeMillis() / 1000L / 30L
        return (-1L..1L).any { offset -> computeTotp(key, step + offset) == clean }
    }

    fun buildBleBeaconHex(seedHex: String, epochSlot: Long, caps: Int = 1, hopHint: Int = 1): String {
        val cls = ffiClass
        if (cls != null) {
            val res = runCatching {
                cls.getMethod(
                    "buildBleBeaconHex",
                    String::class.java,
                    Long::class.javaPrimitiveType,
                    Byte::class.javaPrimitiveType,
                    Byte::class.javaPrimitiveType,
                ).invoke(null, seedHex, epochSlot, caps.toByte(), hopHint.toByte()) as? String
            }.getOrNull()
            if (!res.isNullOrBlank()) return res
        }
        val d = MessageDigest.getInstance("SHA-256").digest("$seedHex:$epochSlot:$caps:$hopHint".toByteArray())
        return d.take(16).joinToString("") { "%02x".format(it) }
    }

    private fun hexToBytes(hex: String): ByteArray? {
        val clean = hex.trim()
        if (clean.length % 2 != 0 || clean.isEmpty()) return null
        return runCatching {
            ByteArray(clean.length / 2) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }

    private fun computeTotp(key: ByteArray, counter: Long): String {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        val msg = ByteBuffer.allocate(8).putLong(counter).array()
        val h = mac.doFinal(msg)
        val offset = h.last().toInt() and 0x0F
        val bin = ((h[offset].toInt() and 0x7F) shl 24) or
            ((h[offset + 1].toInt() and 0xFF) shl 16) or
            ((h[offset + 2].toInt() and 0xFF) shl 8) or
            (h[offset + 3].toInt() and 0xFF)
        return (bin % 1_000_000).toString().padStart(6, '0')
    }

    private fun encodeBase32(bytes: ByteArray, alphabet: String): String {
        val sb = StringBuilder()
        var buffer = 0
        var bitsLeft = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bitsLeft += 8
            while (bitsLeft >= 5) {
                sb.append(alphabet[(buffer shr (bitsLeft - 5)) and 0x1F])
                bitsLeft -= 5
            }
        }
        if (bitsLeft > 0) {
            sb.append(alphabet[(buffer shl (5 - bitsLeft)) and 0x1F])
        }
        return sb.toString()
    }

    private fun decodeBase32(input: String): ByteArray? {
        val clean = input.trim().uppercase().replace("=", "").replace(" ", "")
        if (clean.isEmpty()) return null
        val out = ArrayList<Byte>(clean.length * 5 / 8)
        var buffer = 0
        var bitsLeft = 0
        for (c in clean) {
            val v = when (c) {
                in 'A'..'Z' -> c - 'A'
                in '2'..'7' -> c - '2' + 26
                else -> return null
            }
            buffer = (buffer shl 5) or v
            bitsLeft += 5
            if (bitsLeft >= 8) {
                out.add(((buffer shr (bitsLeft - 8)) and 0xFF).toByte())
                bitsLeft -= 8
            }
        }
        return out.toByteArray()
    }
}
