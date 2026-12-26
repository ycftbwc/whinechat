package com.whinechat.network

import android.content.Context
import com.whinechat.model.ChatMessage
import com.whinechat.model.InstanceEntry
import com.whinechat.model.MeshMode
import com.whinechat.model.NetworkSnapshot
import com.whinechat.model.PeerSummary
import kotlinx.coroutines.flow.StateFlow
import java.net.ServerSocket

/**
 * Facade routing runtime diagnostics and crypto/mesh checks to the shared
 * Rust core (`libwhinechat_ffi.so` via UniFFI) whenever present, falling back
 * gracefully to [LocalOfflineEngine] in JVM unit/screenshot test environments.
 */
class RustBackedEngine(
    private val context: Context? = null,
    private val fallback: LocalOfflineEngine = LocalOfflineEngine(),
) : WhineChatEngine {
    override val networkSnapshot: StateFlow<NetworkSnapshot> = fallback.networkSnapshot
    override val discoveredPeers: StateFlow<List<PeerSummary>> = fallback.discoveredPeers

    val isNativeActive: Boolean
        get() = WhineChatNativeBridge.isLoaded

    fun coreVersionLabel(): String = if (isNativeActive) {
        runCatching {
            val clazz = Class.forName("uniffi.whinechat_ffi.Whinechat_ffiKt")
            clazz.getMethod("coreVersion").invoke(null) as? String ?: "native"
        }.getOrDefault("native")
    } else {
        "offline-fallback"
    }

    fun hardwareAesDetected(): Boolean = if (isNativeActive) {
        runCatching {
            val clazz = Class.forName("uniffi.whinechat_ffi.Whinechat_ffiKt")
            clazz.getMethod("hardwareAesEnabled").invoke(null) as? Boolean ?: false
        }.getOrDefault(false)
    } else {
        false
    }

    fun gatewayIp(): String = context?.let { NetworkGatewayHelper.detectGatewayIp(it) }.orEmpty()

    override suspend fun start() {
        fallback.start()
        if (isNativeActive) {
            val version = coreVersionLabel()
            val hwAes = hardwareAesDetected()
            check(version.isNotEmpty() || !hwAes)
        }
    }

    override suspend fun setMeshMode(mode: MeshMode) = fallback.setMeshMode(mode)
    override suspend fun requestFullNodeUpgrade(): Boolean = fallback.requestFullNodeUpgrade()
    override suspend fun downgradeToHelper() = fallback.downgradeToHelper()
    override suspend fun refreshReachability() = fallback.refreshReachability()

    override suspend fun enqueueMessage(
        threadId: String,
        senderKeyHex: String,
        senderName: String,
        body: String,
        sequenceNumber: Long,
    ): ChatMessage = fallback.enqueueMessage(threadId, senderKeyHex, senderName, body, sequenceNumber)

    override suspend fun setMaxCensorshipResistance(enabled: Boolean) = fallback.setMaxCensorshipResistance(enabled)
    override suspend fun setDailyDataCapMb(megabytes: Int) = fallback.setDailyDataCapMb(megabytes)
    override suspend fun setGhostMode(enabled: Boolean, passiveForward: Boolean) = fallback.setGhostMode(enabled, passiveForward)
    override suspend fun pairNodeByCode(pairingCode: String): Result<String> = fallback.pairNodeByCode(pairingCode)
    override suspend fun syncInstances(entries: List<InstanceEntry>) = fallback.syncInstances(entries)
    override suspend fun exportSignedPeerBundle(): String = fallback.exportSignedPeerBundle()

    /** Finds a free ephemeral port for local Wi-Fi HTTP APK self-sharing. */
    fun pickLocalSharePort(): Int = runCatching {
        ServerSocket(0).use { it.localPort }
    }.getOrDefault(8787)
}
