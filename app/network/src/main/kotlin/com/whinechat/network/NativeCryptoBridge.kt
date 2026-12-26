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

data class CoreDutyCycleResult(
    val scanIntervalSec: Int,
    val scanWindowMs: Int,
    val advertiseIntervalMs: Int,
    val useHardwarePendingIntent: Boolean,
    val allowWifiUpgrade: Boolean,
    val estWakeupsPerHour: Int,
    val estBatteryPctPerDay: Float,
)

data class CoreRatchetStep(
    val sessionJson: String,
    val payloadJson: String,
    val plaintext: String,
)

data class CoreEscalationStatus(
    val stage: Int,
    val blockingClass: String,
    val plainStatus: String,
)

data class CoreSealedEnvelopeResult(
    val senderPubkeyHex: String,
    val ratchetMsgJson: String,
)

data class CoreErasureShards(
    val shardLen: Int,
    val originalLen: Int,
    val shardsJson: String,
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
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                ).invoke(null, seedHex, epochSlot, caps, hopHint) as? String
            }.getOrNull()
            if (!res.isNullOrBlank()) return res
        }
        val d = MessageDigest.getInstance("SHA-256").digest("$seedHex:$epochSlot:$caps:$hopHint".toByteArray())
        return d.take(16).joinToString("") { "%02x".format(it) }
    }

    fun argon2idHashHex(password: String, saltHex: String): String {
        val cls = ffiClass
        if (cls != null) {
            val res = runCatching {
                cls.getMethod("argon2idHashHex", String::class.java, String::class.java)
                    .invoke(null, password, saltHex) as? String
            }.getOrNull()
            if (!res.isNullOrBlank()) return res
        }
        val d = MessageDigest.getInstance("SHA-256").digest("wc-fallback:$saltHex:$password".toByteArray())
        return d.joinToString("") { "%02x".format(it) }
    }

    fun ed25519SignHex(seedHex: String, messageHex: String): String {
        val cls = ffiClass ?: return ""
        return runCatching {
            cls.getMethod("ed25519SignHex", String::class.java, String::class.java)
                .invoke(null, seedHex, messageHex) as? String ?: ""
        }.getOrDefault("")
    }

    fun ed25519VerifyHex(pubkeyHex: String, messageHex: String, signatureHex: String): Boolean {
        val cls = ffiClass ?: return false
        return runCatching {
            cls.getMethod("ed25519VerifyHex", String::class.java, String::class.java, String::class.java)
                .invoke(null, pubkeyHex, messageHex, signatureHex) as? Boolean ?: false
        }.getOrDefault(false)
    }

    fun ratchetInitAliceJson(sharedSecretHex: String, bobDhPubHex: String): String {
        val cls = ffiClass ?: return ""
        return runCatching {
            cls.getMethod("ratchetInitAliceJson", String::class.java, String::class.java)
                .invoke(null, sharedSecretHex, bobDhPubHex) as? String ?: ""
        }.getOrDefault("")
    }

    fun ratchetInitBobJson(sharedSecretHex: String, bobDhSecretHex: String): String {
        val cls = ffiClass ?: return ""
        return runCatching {
            cls.getMethod("ratchetInitBobJson", String::class.java, String::class.java)
                .invoke(null, sharedSecretHex, bobDhSecretHex) as? String ?: ""
        }.getOrDefault("")
    }

    fun ratchetEncryptJson(sessionJson: String, plaintext: String, aad: String): CoreRatchetStep? {
        val cls = ffiClass ?: return null
        return runCatching {
            val rec = cls.getMethod("ratchetEncryptJson", String::class.java, String::class.java, String::class.java)
                .invoke(null, sessionJson, plaintext, aad) ?: return null
            val rc = rec.javaClass
            CoreRatchetStep(
                sessionJson = rc.getMethod("getSessionJson").invoke(rec) as String,
                payloadJson = rc.getMethod("getPayloadJson").invoke(rec) as String,
                plaintext = rc.getMethod("getPlaintext").invoke(rec) as String,
            )
        }.getOrNull()
    }

    fun ratchetDecryptJson(sessionJson: String, messageJson: String, aad: String): CoreRatchetStep? {
        val cls = ffiClass ?: return null
        return runCatching {
            val rec = cls.getMethod("ratchetDecryptJson", String::class.java, String::class.java, String::class.java)
                .invoke(null, sessionJson, messageJson, aad) ?: return null
            val rc = rec.javaClass
            CoreRatchetStep(
                sessionJson = rc.getMethod("getSessionJson").invoke(rec) as String,
                payloadJson = rc.getMethod("getPayloadJson").invoke(rec) as String,
                plaintext = rc.getMethod("getPlaintext").invoke(rec) as String,
            )
        }.getOrNull()
    }

    fun computeMeshDutyCycle(
        modeIndex: Int,
        screenOn: Boolean,
        charging: Boolean,
        onUnmeteredWifi: Boolean,
        batteryPct: Int,
        batterySaver: Boolean,
        movingRecently: Boolean,
        neighborCount: Int,
    ): CoreDutyCycleResult {
        val cls = ffiClass
        if (cls != null) {
            val res = runCatching {
                val rec = cls.getMethod(
                    "computeMeshDutyCycle",
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                ).invoke(
                    null,
                    modeIndex,
                    screenOn,
                    charging,
                    onUnmeteredWifi,
                    batteryPct.coerceIn(0, 100),
                    batterySaver,
                    movingRecently,
                    neighborCount.coerceIn(0, 32000),
                ) ?: return@runCatching null
                val rc = rec.javaClass
                CoreDutyCycleResult(
                    scanIntervalSec = (rc.getMethod("getScanIntervalSec").invoke(rec) as Number).toInt(),
                    scanWindowMs = (rc.getMethod("getScanWindowMs").invoke(rec) as Number).toInt(),
                    advertiseIntervalMs = (rc.getMethod("getAdvertiseIntervalMs").invoke(rec) as Number).toInt(),
                    useHardwarePendingIntent = rc.getMethod("getUseHardwarePendingIntent").invoke(rec) as Boolean,
                    allowWifiUpgrade = rc.getMethod("getAllowWifiUpgrade").invoke(rec) as Boolean,
                    estWakeupsPerHour = (rc.getMethod("getEstWakeupsPerHour").invoke(rec) as Number).toInt(),
                    estBatteryPctPerDay = (rc.getMethod("getEstBatteryPctPerDay").invoke(rec) as Number).toFloat(),
                )
            }.getOrNull()
            if (res != null) return res
        }
        val estPct = when (modeIndex) {
            0 -> 0f
            1 -> 0.3f
            3 -> if (movingRecently) 4.2f else 2.8f
            else -> if (movingRecently) 1.4f else 0.9f
        }
        return CoreDutyCycleResult(
            scanIntervalSec = if (movingRecently) 15 else 60,
            scanWindowMs = if (screenOn) 2500 else 1000,
            advertiseIntervalMs = 1000,
            useHardwarePendingIntent = !screenOn,
            allowWifiUpgrade = charging && onUnmeteredWifi,
            estWakeupsPerHour = if (movingRecently) 24 else 8,
            estBatteryPctPerDay = estPct,
        )
    }

    fun classifyAndEscalate(
        dnsMismatch: Int,
        tcpSynDrop: Int,
        tlsRst: Int,
        udpDropTcpOk: Int,
        throughputCliff: Boolean,
        allEgressDead: Boolean,
        isHelperMobile: Boolean,
        activeOrChargingWifi: Boolean,
        maxResistance: Boolean,
    ): CoreEscalationStatus {
        val cls = ffiClass
        if (cls != null) {
            val res = runCatching {
                val rec = cls.getMethod(
                    "classifyAndEscalate",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                ).invoke(
                    null,
                    dnsMismatch,
                    tcpSynDrop,
                    tlsRst,
                    udpDropTcpOk,
                    throughputCliff,
                    allEgressDead,
                    isHelperMobile,
                    activeOrChargingWifi,
                    maxResistance,
                ) ?: return@runCatching null
                val rc = rec.javaClass
                CoreEscalationStatus(
                    stage = (rc.getMethod("getStage").invoke(rec) as Number).toInt(),
                    blockingClass = rc.getMethod("getBlockingClass").invoke(rec) as String,
                    plainStatus = rc.getMethod("getPlainStatus").invoke(rec) as String,
                )
            }.getOrNull()
            if (res != null) return res
        }
        return when {
            maxResistance -> CoreEscalationStatus(4, "Manual", "Maximum protection mode is active.")
            allEgressDead -> CoreEscalationStatus(5, "TotalShutdown", "Standard internet looks unavailable; relying on local radio.")
            dnsMismatch >= 2 -> CoreEscalationStatus(3, "DnsPoisoning", "Standard lookups look interfered with; using encrypted lookups.")
            tlsRst >= 2 -> CoreEscalationStatus(3, "SniBlocking", "Direct paths are restricted here; using web-shaped carriers.")
            tcpSynDrop >= 3 -> CoreEscalationStatus(3, "IpBlocking", "Direct connections appear filtered; trying alternate carriers.")
            udpDropTcpOk >= 2 -> CoreEscalationStatus(2, "ProtocolFingerprinting", "UDP appears blocked; preferring TCP/TLS relays.")
            else -> CoreEscalationStatus(1, "Healthy", "Connected directly with the lowest battery cost.")
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun splitQrFrames(data: ByteArray, chunkBytes: Int = 140): List<String> {
        val hex = data.joinToString("") { "%02x".format(it) }
        val cls = ffiClass
        if (cls != null) {
            val res = runCatching {
                cls.getMethod("splitQrFrames", String::class.java, Int::class.javaPrimitiveType)
                    .invoke(null, hex, chunkBytes) as? List<String>
            }.getOrNull()
            if (!res.isNullOrEmpty()) return res
        }
        val size = chunkBytes.coerceAtLeast(32)
        val chunks = data.toList().chunked(size)
        val total = chunks.size.coerceAtLeast(1)
        return chunks.mapIndexed { idx, part ->
            "WCQR:${idx + 1}:$total:${part.joinToString("") { "%02x".format(it) }}"
        }
    }

    fun reassembleQrFrames(frames: List<String>): ByteArray? {
        val cls = ffiClass
        if (cls != null) {
            val hex = runCatching {
                cls.getMethod("reassembleQrFrames", List::class.java)
                    .invoke(null, frames) as? String
            }.getOrNull()
            if (!hex.isNullOrBlank()) return hexToBytes(hex)
        }
        val parsed = frames.mapNotNull { f ->
            val parts = f.split(':', limit = 4)
            if (parts.size != 4 || parts[0] != "WCQR") return@mapNotNull null
            val idx = parts[1].toIntOrNull() ?: return@mapNotNull null
            val total = parts[2].toIntOrNull() ?: return@mapNotNull null
            val bytes = hexToBytes(parts[3]) ?: return@mapNotNull null
            Triple(idx, total, bytes)
        }
        val expected = parsed.firstOrNull()?.second ?: return null
        val unique = parsed.distinctBy { it.first }.sortedBy { it.first }
        if (unique.size != expected) return null
        val totalLen = unique.sumOf { it.third.size }
        val out = ByteArray(totalLen)
        var pos = 0
        unique.forEach { (_, _, b) ->
            System.arraycopy(b, 0, out, pos, b.size)
            pos += b.size
        }
        return out
    }

    @Suppress("UNCHECKED_CAST")
    fun encodeFskTones(data: ByteArray, baseHz: Int = 1800, stepHz: Int = 120): IntArray {
        val hex = data.joinToString("") { "%02x".format(it) }
        val cls = ffiClass
        if (cls != null) {
            val res = runCatching {
                cls.getMethod(
                    "encodeFskTones",
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                ).invoke(null, hex, baseHz, stepHz) as? List<Number>
            }.getOrNull()
            if (!res.isNullOrEmpty()) return res.map { it.toInt() }.toIntArray()
        }
        val out = IntArray(data.size * 2)
        for (i in data.indices) {
            val b = data[i].toInt() and 0xFF
            out[i * 2] = baseHz + (b ushr 4) * stepHz
            out[i * 2 + 1] = baseHz + (b and 0x0F) * stepHz
        }
        return out
    }

    fun verifyUpdateManifestJson(manifestJson: String, pinnedPubkeyHex: String): Boolean {
        val cls = ffiClass ?: return false
        return runCatching {
            cls.getMethod("verifyUpdateManifestJson", String::class.java, String::class.java)
                .invoke(null, manifestJson, pinnedPubkeyHex) as? Boolean ?: false
        }.getOrDefault(false)
    }

    fun verifyInstanceBundleJson(bundleJson: String, pinnedPubkeyHex: String): Boolean {
        val cls = ffiClass ?: return false
        return runCatching {
            cls.getMethod("verifyInstanceBundleJson", String::class.java, String::class.java)
                .invoke(null, bundleJson, pinnedPubkeyHex) as? Boolean ?: false
        }.getOrDefault(false)
    }

    fun tryUpnpMapBlocking(localPort: Int, leaseSec: Int = 3600): String {
        val cls = ffiClass ?: return ""
        return runCatching {
            cls.getMethod("tryUpnpMapBlocking", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .invoke(null, localPort, leaseSec) as? String ?: ""
        }.getOrDefault("")
    }

    fun tryUpnpUnmapBlocking(localPort: Int): Boolean {
        val cls = ffiClass ?: return false
        return runCatching {
            cls.getMethod("tryUpnpUnmapBlocking", Int::class.javaPrimitiveType)
                .invoke(null, localPort) as? Boolean ?: false
        }.getOrDefault(false)
    }

    fun ratchetInitBobFromSeedJson(mySeedHex: String, sharedSecretHex: String): String {
        val cls = ffiClass ?: return ""
        return runCatching {
            cls.getMethod("ratchetInitBobFromSeedJson", String::class.java, String::class.java)
                .invoke(null, mySeedHex, sharedSecretHex) as? String ?: ""
        }.getOrDefault("")
    }

    fun sealSenderEnvelopeBase64(
        recipientMailboxKeyHex: String,
        senderPubkeyHex: String,
        ratchetMsgJson: String,
    ): String {
        val cls = ffiClass ?: return ""
        return runCatching {
            cls.getMethod(
                "sealSenderEnvelopeBase64",
                String::class.java,
                String::class.java,
                String::class.java,
            ).invoke(null, recipientMailboxKeyHex, senderPubkeyHex, ratchetMsgJson) as? String ?: ""
        }.getOrDefault("")
    }

    fun openSenderEnvelopeBase64(
        recipientMailboxKeyHex: String,
        sealedB64: String,
    ): CoreSealedEnvelopeResult? {
        val cls = ffiClass ?: return null
        return runCatching {
            val rec = cls.getMethod("openSenderEnvelopeBase64", String::class.java, String::class.java)
                .invoke(null, recipientMailboxKeyHex, sealedB64) ?: return null
            val rc = rec.javaClass
            val sender = rc.getMethod("getSenderPubkeyHex").invoke(rec) as String
            val msg = rc.getMethod("getRatchetMsgJson").invoke(rec) as String
            if (sender.isBlank() || msg.isBlank()) null else CoreSealedEnvelopeResult(sender, msg)
        }.getOrNull()
    }

    fun derivePrivateMailboxTopicHex(sharedSecretHex: String, epochHour: Long): String {
        val cls = ffiClass
        if (cls != null) {
            val res = runCatching {
                cls.getMethod("derivePrivateMailboxTopicHex", String::class.java, Long::class.javaPrimitiveType)
                    .invoke(null, sharedSecretHex, epochHour) as? String
            }.getOrNull()
            if (!res.isNullOrBlank()) return res
        }
        val d = MessageDigest.getInstance("SHA-256").digest("wc-mbx-v1:$sharedSecretHex:$epochHour".toByteArray())
        return d.joinToString("") { "%02x".format(it) }
    }

    fun deriveRendezvousTopicHex(tag: String, geohashCell: String?, epochDay: Long): String {
        val cls = ffiClass
        if (cls != null) {
            val res = runCatching {
                cls.getMethod("deriveRendezvousTopicHex", String::class.java, String::class.java, Long::class.javaPrimitiveType)
                    .invoke(null, tag, geohashCell, epochDay) as? String
            }.getOrNull()
            if (!res.isNullOrBlank()) return res
        }
        val clean = tag.trim().lowercase()
        val geo = geohashCell?.trim()?.lowercase().orEmpty()
        val d = MessageDigest.getInstance("SHA-256").digest("wc-rnd-v1:$epochDay:$clean:$geo".toByteArray())
        return d.joinToString("") { "%02x".format(it) }
    }

    fun erasureEncodeBase64(payloadB64: String, dataShards: Int = 3, recoveryShards: Int = 2): CoreErasureShards? {
        val cls = ffiClass ?: return null
        return runCatching {
            val rec = cls.getMethod(
                "erasureEncodeBase64",
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            ).invoke(null, payloadB64, dataShards, recoveryShards) ?: return null
            val rc = rec.javaClass
            CoreErasureShards(
                shardLen = (rc.getMethod("getShardLen").invoke(rec) as Number).toInt(),
                originalLen = (rc.getMethod("getOriginalLen").invoke(rec) as Number).toInt(),
                shardsJson = rc.getMethod("getShardsJson").invoke(rec) as String,
            )
        }.getOrNull()
    }

    fun erasureDecodeBase64(
        dataShards: Int,
        recoveryShards: Int,
        shardLen: Int,
        originalLen: Int,
        shardsJson: String,
    ): String {
        val cls = ffiClass ?: return ""
        return runCatching {
            cls.getMethod(
                "erasureDecodeBase64",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
            ).invoke(null, dataShards, recoveryShards, shardLen, originalLen, shardsJson) as? String ?: ""
        }.getOrDefault("")
    }

    fun encryptRestrictedFieldBase64(visibilityIndex: Int, authorizedKeyHex: String, plaintext: String): String {
        val cls = ffiClass
        if (cls != null) {
            val res = runCatching {
                cls.getMethod(
                    "encryptRestrictedFieldBase64",
                    Int::class.javaPrimitiveType,
                    String::class.java,
                    String::class.java,
                ).invoke(null, visibilityIndex, authorizedKeyHex, plaintext) as? String
            }.getOrNull()
            if (!res.isNullOrBlank()) return res
        }
        return if (visibilityIndex == 0) {
            Base64.getEncoder().encodeToString(plaintext.toByteArray(Charsets.UTF_8))
        } else {
            encryptBoxBase64(authorizedKeyHex, plaintext, "vis:$visibilityIndex")
        }
    }

    fun decryptRestrictedFieldBase64(visibilityIndex: Int, authorizedKeyHex: String, ciphertextB64: String): String {
        val cls = ffiClass
        if (cls != null) {
            val res = runCatching {
                cls.getMethod(
                    "decryptRestrictedFieldBase64",
                    Int::class.javaPrimitiveType,
                    String::class.java,
                    String::class.java,
                ).invoke(null, visibilityIndex, authorizedKeyHex, ciphertextB64) as? String
            }.getOrNull()
            if (!res.isNullOrBlank()) return res
        }
        return if (visibilityIndex == 0) {
            runCatching { String(Base64.getDecoder().decode(ciphertextB64), Charsets.UTF_8) }.getOrDefault("")
        } else {
            decryptBoxBase64(authorizedKeyHex, ciphertextB64, "vis:$visibilityIndex")
        }
    }

    fun encodeSignedCborRecordBase64(
        seedHex: String,
        kindIndex: Int,
        lamportTs: Long,
        createdEpochSec: Long,
        ttlSec: Long,
        payloadUtf8: String,
        powBits: Int = 4,
        compressPublic: Boolean = false,
    ): String {
        val cls = ffiClass ?: return ""
        return runCatching {
            cls.getMethod(
                "encodeSignedCborRecordBase64",
                String::class.java,
                Int::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                String::class.java,
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            ).invoke(null, seedHex, kindIndex, lamportTs, createdEpochSec, ttlSec, payloadUtf8, powBits, compressPublic) as? String ?: ""
        }.getOrDefault("")
    }

    fun verifySignedCborRecordBase64(
        encodedB64: String,
        minPowBits: Int = 4,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        decompressPublic: Boolean = false,
    ): String {
        val cls = ffiClass ?: return ""
        return runCatching {
            cls.getMethod(
                "verifySignedCborRecordBase64",
                String::class.java,
                Int::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            ).invoke(null, encodedB64, minPowBits, nowEpochSec, decompressPublic) as? String ?: ""
        }.getOrDefault("")
    }

    fun negentropyInitiateHex(itemsJson: String): String {
        val cls = ffiClass ?: return ""
        return runCatching {
            cls.getMethod("negentropyInitiateHex", String::class.java)
                .invoke(null, itemsJson) as? String ?: ""
        }.getOrDefault("")
    }

    fun negentropyRespondHex(itemsJson: String, queryHex: String): String {
        val cls = ffiClass ?: return ""
        return runCatching {
            cls.getMethod("negentropyRespondHex", String::class.java, String::class.java)
                .invoke(null, itemsJson, queryHex) as? String ?: ""
        }.getOrDefault("")
    }

    fun negentropyReconcileIdsJson(itemsJson: String, replyHex: String): String {
        val cls = ffiClass ?: return """{"have":[],"need":[]}"""
        return runCatching {
            cls.getMethod("negentropyReconcileIdsJson", String::class.java, String::class.java)
                .invoke(null, itemsJson, replyHex) as? String ?: """{"have":[],"need":[]}"""
        }.getOrDefault("""{"have":[],"need":[]}""")
    }

    fun poolSyncInstancesJson(instancesJson: String): Int {
        val cls = ffiClass ?: return 0
        return runCatching {
            (cls.getMethod("poolSyncInstancesJson", String::class.java).invoke(null, instancesJson) as Number).toInt()
        }.getOrDefault(0)
    }

    fun poolRecordOutcome(id: String, ok: Boolean, latencyMs: Int, bytes: Long, nowSec: Long) {
        val cls = ffiClass ?: return
        runCatching {
            cls.getMethod(
                "poolRecordOutcome",
                String::class.java,
                Boolean::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
            ).invoke(null, id, ok, latencyMs, bytes, nowSec)
        }
    }

    fun poolPickSubsetJson(kind: String, count: Int): String {
        val cls = ffiClass ?: return "[]"
        return runCatching {
            cls.getMethod("poolPickSubsetJson", String::class.java, Int::class.javaPrimitiveType)
                .invoke(null, kind, count) as? String ?: "[]"
        }.getOrDefault("[]")
    }

    fun poolPruneDead(maxFailures: Int = 5): Int {
        val cls = ffiClass ?: return 0
        return runCatching {
            (cls.getMethod("poolPruneDead", Int::class.javaPrimitiveType).invoke(null, maxFailures) as Number).toInt()
        }.getOrDefault(0)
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
