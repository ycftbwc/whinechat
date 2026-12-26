package com.whinechat.network

import android.content.Context
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

object UnifiedPushHelper {
    fun registerFirstAvailable(context: Context): String {
        val distributors = runCatching { UnifiedPush.getDistributors(context) }.getOrDefault(emptyList())
        if (distributors.isEmpty()) {
            UnifiedPushBus.emitFailed("No distributor installed (install ntfy or Sunup)")
            return "No UnifiedPush distributor installed. Install ntfy or Sunup to receive wake pings."
        }
        val chosen = distributors.first()
        UnifiedPush.saveDistributor(context, chosen)
        UnifiedPush.register(context)
        return "Requested push registration via $chosen"
    }

    fun unregister(context: Context) {
        runCatching { UnifiedPush.unregister(context) }
        UnifiedPushBus.emitEndpoint("")
    }
}

object UnifiedPushBus {
    private val _endpoint = MutableStateFlow("")
    val endpoint: StateFlow<String> = _endpoint.asStateFlow()

    private val _status = MutableStateFlow("Not registered")
    val status: StateFlow<String> = _status.asStateFlow()

    private val _wakeEvents = MutableSharedFlow<ByteArray>(extraBufferCapacity = 16)
    val wakeEvents: SharedFlow<ByteArray> = _wakeEvents.asSharedFlow()

    fun emitEndpoint(url: String) {
        _endpoint.value = url
        _status.value = if (url.isNotBlank()) "Registered" else "Not registered"
    }

    fun emitWake(payload: ByteArray) {
        _wakeEvents.tryEmit(payload)
    }

    fun emitFailed(reason: String) {
        _status.value = "Registration failed: $reason"
    }
}

/**
 * Receives wake-up pings from any user-selected UnifiedPush distributor
 * (e.g. ntfy, Sunup, Gotify-UP) with zero Google Play Services or FCM.
 */
class WhineChatUnifiedPushService : PushService() {
    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        val prefs = getSharedPreferences("whinechat_up", MODE_PRIVATE)
        prefs.edit().putString("endpoint_url", endpoint.url).apply()
        UnifiedPushBus.emitEndpoint(endpoint.url)
    }

    override fun onMessage(message: PushMessage, instance: String) {
        UnifiedPushBus.emitWake(message.content)
    }

    override fun onUnregistered(instance: String) {
        val prefs = getSharedPreferences("whinechat_up", MODE_PRIVATE)
        prefs.edit().remove("endpoint_url").apply()
        UnifiedPushBus.emitEndpoint("")
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        UnifiedPushBus.emitFailed(reason.name)
    }
}
