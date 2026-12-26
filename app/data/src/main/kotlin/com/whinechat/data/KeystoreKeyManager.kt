package com.whinechat.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Wraps the local SQLCipher database passphrase using Android Keystore
 * (StrongBox when supported, TEE otherwise). Falls back cleanly to a
 * password-derived PBKDF2-HMAC-SHA256 encrypted file if hardware keystore
 * operations are unavailable on a device.
 */
class KeystoreKeyManager(private val context: Context) {
    private val keyAlias = "whinechat_db_wrap_v1"
    private val wrappedFile = File(context.noBackupFilesDir, "db_key.wrapped")
    private val fallbackSaltFile = File(context.noBackupFilesDir, "db_key.salt")
    private val random = SecureRandom()

    val isStrongBoxSupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)

    fun loadOrCreateDbPassphrase(userPassword: String? = null): ByteArray {
        val hwResult = runCatching {
            val key = getOrCreateKeystoreKey()
            if (wrappedFile.exists()) {
                unwrapWithKeystore(key, wrappedFile.readBytes())
            } else {
                val raw = ByteArray(32).also { random.nextBytes(it) }
                wrappedFile.writeBytes(wrapWithKeystore(key, raw))
                raw
            }
        }
        if (hwResult.isSuccess) return hwResult.getOrThrow()

        // Software fallback when Android Keystore is unavailable or invalidated.
        val pass = (userPassword ?: "whinechat-local-device-fallback").toCharArray()
        val salt = if (fallbackSaltFile.exists()) {
            fallbackSaltFile.readBytes()
        } else {
            ByteArray(16).also { random.nextBytes(it); fallbackSaltFile.writeBytes(it) }
        }
        val spec = PBEKeySpec(pass, salt, 120_000, 256)
        val derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        val wrapKey = SecretKeySpec(derived, "AES")
        return if (wrappedFile.exists()) {
            unwrapWithSoftware(wrapKey, wrappedFile.readBytes())
        } else {
            val raw = ByteArray(32).also { random.nextBytes(it) }
            wrappedFile.writeBytes(wrapWithSoftware(wrapKey, raw))
            raw
        }
    }

    fun exportEncryptedBytes(plaintext: ByteArray, password: String): String {
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val key = deriveAesKey(password, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plaintext)
        val blob = byteArrayOf(1) + salt + iv + ct
        return Base64.getEncoder().encodeToString(blob)
    }

    fun importEncryptedBytes(encoded: String, password: String): ByteArray {
        val blob = Base64.getDecoder().decode(encoded)
        require(blob.size > 29 && blob[0] == 1.toByte()) { "Unsupported backup format" }
        val salt = blob.copyOfRange(1, 17)
        val iv = blob.copyOfRange(17, 29)
        val ct = blob.copyOfRange(29, blob.size)
        val key = deriveAesKey(password, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return cipher.doFinal(ct)
    }

    private fun deriveAesKey(password: String, salt: ByteArray): SecretKey {
        val spec = PBEKeySpec(password.toCharArray(), salt, 150_000, 256)
        val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(bytes, "AES")
    }

    private fun getOrCreateKeystoreKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val builder = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && isStrongBoxSupported) {
            runCatching { builder.setIsStrongBoxBacked(true) }
        }
        gen.init(builder.build())
        return gen.generateKey()
    }

    private fun wrapWithKeystore(key: SecretKey, raw: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ct = cipher.doFinal(raw)
        return byteArrayOf(iv.size.toByte()) + iv + ct
    }

    private fun unwrapWithKeystore(key: SecretKey, blob: ByteArray): ByteArray {
        val ivLen = blob[0].toInt() and 0xFF
        val iv = blob.copyOfRange(1, 1 + ivLen)
        val ct = blob.copyOfRange(1 + ivLen, blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return cipher.doFinal(ct)
    }

    private fun wrapWithSoftware(key: SecretKey, raw: ByteArray): ByteArray {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(raw)
        return byteArrayOf(iv.size.toByte()) + iv + ct
    }

    private fun unwrapWithSoftware(key: SecretKey, blob: ByteArray): ByteArray {
        val ivLen = blob[0].toInt() and 0xFF
        val iv = blob.copyOfRange(1, 1 + ivLen)
        val ct = blob.copyOfRange(1 + ivLen, blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return cipher.doFinal(ct)
    }
}
