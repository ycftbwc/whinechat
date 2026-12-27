package com.whinechat.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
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
    private val seedKey = stringPreferencesKey("identity_seed_hex")
    private val totpSecretKey = stringPreferencesKey("totp_secret_b32")
    private val ratchetSessionsKey = stringPreferencesKey("ratchet_sessions_json")
    private val pairedNodesKey = stringPreferencesKey("paired_nodes_json")
    private val peerContactsKey = stringPreferencesKey("peer_contacts_json")
    private val unifiedPushKey = stringPreferencesKey("unified_push_endpoint")
    private val meshModeKey = stringPreferencesKey("mesh_mode")
    private val dailyCapMbKey = intPreferencesKey("daily_cap_mb")

    @Volatile
    var argon2Hasher: ((password: String, saltHex: String) -> String)? = null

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
        seedHexOverride: String? = null,
        ed25519HexOverride: String? = null,
        x25519HexOverride: String? = null,
        fingerprintOverride: String? = null,
        recoveryPhraseOverride: String? = null,
        totpSecretOverride: String? = null,
    ): IdentityProfile {
        val cleanName = displayName.trim().ifBlank { "Traveler" }
        val rng = SecureRandom()
        val seedHex = seedHexOverride?.takeIf { it.length == 64 } ?: ByteArray(32).also { rng.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val pubHex = ed25519HexOverride?.takeIf { it.length == 64 } ?: generatePublicHex(rng)
        val x25519Hex = x25519HexOverride?.takeIf { it.length == 64 } ?: generatePublicHex(rng)
        val fp = fingerprintOverride?.takeIf { it.isNotBlank() } ?: shortFingerprint(pubHex)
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
        val phrase = recoveryPhraseOverride?.takeIf { it.isNotBlank() } ?: generateFallbackWords(rng)
        val encryptedPhrase = keystore.exportEncryptedBytes(phrase.toByteArray(), password)
        val totpSecret = totpSecretOverride?.takeIf { it.isNotBlank() } ?: generateBase32Secret(rng)
        context.identityStore.edit { prefs ->
            prefs[profileKey] = json.encodeToString(created)
            prefs[passwordHashKey] = verifier
            prefs[recoveryPhraseKey] = encryptedPhrase
            prefs[seedKey] = seedHex
            prefs[totpSecretKey] = totpSecret
            prefs[onboardedKey] = true
            prefs[dedicatedNodeKey] = false
        }
        return created
    }

    suspend fun getOrCreateSeedHex(): String {
        val existing = context.identityStore.data.first()[seedKey]
        if (!existing.isNullOrBlank() && existing.length == 64) return existing
        val generated = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        context.identityStore.edit { it[seedKey] = generated }
        return generated
    }

    suspend fun getOrCreateTotpSecret(generator: (() -> String)? = null): String {
        val existing = context.identityStore.data.first()[totpSecretKey]
        if (!existing.isNullOrBlank()) return existing
        val generated = generator?.invoke()?.takeIf { it.isNotBlank() } ?: generateBase32Secret(SecureRandom())
        context.identityStore.edit { it[totpSecretKey] = generated }
        return generated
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
        if (stored.startsWith("wc-argon2:")) {
            val parts = stored.split(':', limit = 3)
            if (parts.size != 3) return false
            val saltHex = parts[1]
            val expectedHash = parts[2]
            val h = argon2Hasher?.invoke(password, saltHex) ?: return false
            return h.equals(expectedHash, ignoreCase = true)
        }
        return legacyHashPassword(password) == stored
    }

    suspend fun saveRatchetSession(peerKeyHex: String, sessionJson: String) {
        val current = loadRatchetSessions().toMutableMap()
        current[peerKeyHex] = sessionJson
        context.identityStore.edit { it[ratchetSessionsKey] = json.encodeToString(current) }
    }

    suspend fun loadRatchetSessions(): Map<String, String> {
        val raw = context.identityStore.data.first()[ratchetSessionsKey] ?: return emptyMap()
        return runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrDefault(emptyMap())
    }

    suspend fun savePairedNode(code: String, endpoint: String) {
        val current = loadPairedNodes().toMutableMap()
        current[code] = endpoint
        context.identityStore.edit { it[pairedNodesKey] = json.encodeToString(current) }
    }

    suspend fun loadPairedNodes(): Map<String, String> {
        val raw = context.identityStore.data.first()[pairedNodesKey] ?: return emptyMap()
        return runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrDefault(emptyMap())
    }

    suspend fun savePeerContact(ed25519Hex: String, encodedValue: String) {
        if (ed25519Hex.length != 64 || encodedValue.isBlank()) return
        val current = loadPeerContacts().toMutableMap()
        if (current[ed25519Hex] == encodedValue) return
        current[ed25519Hex] = encodedValue
        context.identityStore.edit { it[peerContactsKey] = json.encodeToString(current) }
    }

    suspend fun loadPeerContacts(): Map<String, String> {
        val raw = context.identityStore.data.first()[peerContactsKey] ?: return emptyMap()
        return runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrDefault(emptyMap())
    }

    suspend fun saveUnifiedPushEndpoint(url: String) {
        context.identityStore.edit { it[unifiedPushKey] = url }
    }

    suspend fun getUnifiedPushEndpoint(): String =
        context.identityStore.data.first()[unifiedPushKey].orEmpty()

    suspend fun saveMeshMode(name: String) {
        context.identityStore.edit { it[meshModeKey] = name }
    }

    suspend fun loadMeshMode(): String? =
        context.identityStore.data.first()[meshModeKey]

    suspend fun saveDailyCapMb(mb: Int) {
        context.identityStore.edit { it[dailyCapMbKey] = mb.coerceAtLeast(0) }
    }

    suspend fun loadDailyCapMb(): Int? =
        context.identityStore.data.first()[dailyCapMbKey]

    suspend fun disableDedicatedNodeMode() {
        context.identityStore.edit { it[dedicatedNodeKey] = false }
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
        val hasher = argon2Hasher
        if (hasher != null) {
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
            val digest = hasher(password, salt)
            if (digest.length == 64) return "wc-argon2:$salt:$digest"
        }
        return legacyHashPassword(password)
    }

    private fun legacyHashPassword(password: String): String {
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

    private fun generateBase32Secret(rng: SecureRandom): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val bytes = ByteArray(20).also { rng.nextBytes(it) }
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
        if (bitsLeft > 0) sb.append(alphabet[(buffer shl (5 - bitsLeft)) and 0x1F])
        return sb.toString()
    }
}
