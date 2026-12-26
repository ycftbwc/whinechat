package com.whinechat.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.whinechat.model.CoarseLocation
import com.whinechat.model.IdentityProfile
import com.whinechat.model.LiveStatus
import com.whinechat.model.VisibilityLevel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom

private val Context.identityStore by preferencesDataStore(name = "whinechat_identity")

/**
 * Manages the on-device identity profile, password-gated unlock flag,
 * encrypted backup export/import, and recovery phrase storage.
 * Note: Cryptographic protocol operations move onto the shared Rust core via
 * UniFFI in M3; this repository keeps the local encrypted UI profile intact.
 */
class LocalIdentityRepository(
    private val context: Context,
    private val keystore: KeystoreKeyManager,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val profileKey = stringPreferencesKey("profile_json")
    private val onboardedKey = booleanPreferencesKey("onboarded")
    private val dedicatedNodeKey = booleanPreferencesKey("dedicated_node")
    private val passwordHashKey = stringPreferencesKey("password_verifier")
    private val recoveryPhraseKey = stringPreferencesKey("recovery_phrase_enc")

    val isOnboarded: Flow<Boolean> = context.identityStore.data.map { it[onboardedKey] ?: false }
    val isDedicatedNode: Flow<Boolean> = context.identityStore.data.map { it[dedicatedNodeKey] ?: false }

    val profile: Flow<IdentityProfile?> = context.identityStore.data.map { prefs ->
        prefs[profileKey]?.let { runCatching { json.decodeFromString<IdentityProfile>(it) }.getOrNull() }
    }

    suspend fun registerIdentity(
        displayName: String,
        password: String,
        bio: String = "",
        avatarSeed: Int = 0,
    ): IdentityProfile {
        val cleanName = displayName.trim().ifBlank { "Traveler" }
        val rng = SecureRandom()
        val pubHex = generatePublicHex(rng)
        val x25519Hex = generatePublicHex(rng)
        val fp = shortFingerprint(pubHex)
        val created = IdentityProfile(
            publicKeyHex = pubHex,
            x25519PublicKeyHex = x25519Hex,
            displayName = cleanName,
            shortFingerprint = fp,
            avatarSeed = avatarSeed,
            bio = bio.trim(),
            bioVisibility = VisibilityLevel.PUBLIC,
            liveStatus = LiveStatus(visibility = VisibilityLevel.FRIENDS_ONLY),
            location = CoarseLocation(visibility = VisibilityLevel.PRIVATE),
        )
        val verifier = hashPassword(password)
        val phrase = generateFallbackWords(rng)
        val encryptedPhrase = keystore.exportEncryptedBytes(phrase.toByteArray(), password)
        context.identityStore.edit { prefs ->
            prefs[profileKey] = json.encodeToString(created)
            prefs[passwordHashKey] = verifier
            prefs[recoveryPhraseKey] = encryptedPhrase
            prefs[onboardedKey] = true
            prefs[dedicatedNodeKey] = false
        }
        return created
    }

    suspend fun enableDedicatedNodeMode() {
        val rng = SecureRandom()
        val pubHex = generatePublicHex(rng)
        val nodeProfile = IdentityProfile(
            publicKeyHex = pubHex,
            x25519PublicKeyHex = generatePublicHex(rng),
            displayName = "Node",
            shortFingerprint = shortFingerprint(pubHex),
        )
        context.identityStore.edit { prefs ->
            prefs[profileKey] = json.encodeToString(nodeProfile)
            prefs[dedicatedNodeKey] = true
            prefs[onboardedKey] = true
        }
    }

    suspend fun updateProfile(transform: (IdentityProfile) -> IdentityProfile) {
        val current = profile.first() ?: return
        val updated = transform(current)
        context.identityStore.edit { prefs ->
            prefs[profileKey] = json.encodeToString(updated)
        }
    }

    suspend fun verifyPassword(password: String): Boolean {
        val stored = context.identityStore.data.first()[passwordHashKey] ?: return false
        return hashPassword(password) == stored
    }

    suspend fun revealRecoveryPhrase(password: String): String? {
        val enc = context.identityStore.data.first()[recoveryPhraseKey] ?: return null
        return runCatching {
            String(keystore.importEncryptedBytes(enc, password))
        }.getOrNull()
    }

    suspend fun exportEncryptedBackup(password: String): String {
        val current = profile.first() ?: error("No identity exists")
        val payload = json.encodeToString(current).toByteArray()
        return keystore.exportEncryptedBytes(payload, password)
    }

    suspend fun importEncryptedBackup(encoded: String, password: String): IdentityProfile {
        val raw = keystore.importEncryptedBytes(encoded, password)
        val restored = json.decodeFromString<IdentityProfile>(String(raw))
        context.identityStore.edit { prefs ->
            prefs[profileKey] = json.encodeToString(restored)
            prefs[passwordHashKey] = hashPassword(password)
            prefs[onboardedKey] = true
        }
        return restored
    }

    private fun generatePublicHex(rng: SecureRandom): String {
        val kpg = runCatching { KeyPairGenerator.getInstance("X25519") }.getOrNull()
        val bytes = if (kpg != null) {
            kpg.generateKeyPair().public.encoded.takeLast(32).toByteArray()
        } else {
            ByteArray(32).also { rng.nextBytes(it) }
        }
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun shortFingerprint(pubHex: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(pubHex.toByteArray())
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return (0 until 4).map { i -> alphabet[(digest[i].toInt() and 0xFF) % alphabet.length] }.joinToString("")
    }

    private fun hashPassword(password: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest("whinechat-pw-v1:$password".toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun generateFallbackWords(rng: SecureRandom): String {
        val words = listOf(
            "harbor", "lantern", "meadow", "compass", "quartz", "willow", "anchor", "beacon",
            "ember", "forest", "signal", "planet", "bridge", "canyon", "silver", "ripple",
            "cedar", "marble", "orbit", "pebble", "summit", "timber", "voyage", "zenith",
        )
        return (0 until 12).joinToString(" ") { words[rng.nextInt(words.size)] }
    }
}
