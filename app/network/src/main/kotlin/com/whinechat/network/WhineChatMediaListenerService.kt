package com.whinechat.network

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object MediaNowPlayingBus {
    private val _currentTrack = MutableStateFlow("")
    val currentTrack: StateFlow<String> = _currentTrack.asStateFlow()

    @Volatile
    var enabledByUser: Boolean = false

    fun update(track: String) {
        if (enabledByUser && track.isNotBlank()) {
            _currentTrack.value = track.take(80)
        }
    }

    fun clear() {
        _currentTrack.value = ""
    }
}

/**
 * Strictly opt-in local NotificationListenerService reading active media
 * playback metadata (artist + track) solely on-device so users can optionally
 * reflect what they're listening to in their Live status.
 */
class WhineChatMediaListenerService : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (!MediaNowPlayingBus.enabledByUser || sbn == null) return
        val extras = sbn.notification?.extras ?: return
        val template = extras.getString(Notification.EXTRA_TEMPLATE).orEmpty()
        if (!template.contains("MediaStyle", ignoreCase = true) &&
            sbn.notification.category != Notification.CATEGORY_TRANSPORT
        ) {
            return
        }
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val label = when {
            title.isNotBlank() && text.isNotBlank() -> "$title — $text"
            title.isNotBlank() -> title
            else -> ""
        }
        if (label.isNotBlank()) {
            MediaNowPlayingBus.update(label)
        }
    }
}
