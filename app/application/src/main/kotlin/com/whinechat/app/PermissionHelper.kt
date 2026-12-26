package com.whinechat.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

data class PermissionEntry(
    val permission: String,
    val label: String,
    val description: String,
    val granted: Boolean,
)

/**
 * Computes the runtime permissions WhineChat needs on the current Android API
 * level so onboarding and Network can request everything cleanly upfront.
 */
object PermissionHelper {
    fun requiredRuntimePermissions(): Array<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list += Manifest.permission.BLUETOOTH_SCAN
            list += Manifest.permission.BLUETOOTH_ADVERTISE
            list += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            list += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list += Manifest.permission.NEARBY_WIFI_DEVICES
            list += Manifest.permission.POST_NOTIFICATIONS
        }
        list += Manifest.permission.CAMERA
        list += Manifest.permission.RECORD_AUDIO
        return list.toTypedArray()
    }

    fun statusEntries(context: Context): List<PermissionEntry> {
        val items = mutableListOf<PermissionEntry>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val btOk = listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT,
            ).all { isGranted(context, it) }
            items += PermissionEntry(
                permission = Manifest.permission.BLUETOOTH_SCAN,
                label = "Bluetooth nearby",
                description = "Find and pass encrypted notes with phones around you (no location tracking).",
                granted = btOk,
            )
        } else {
            items += PermissionEntry(
                permission = Manifest.permission.ACCESS_FINE_LOCATION,
                label = "Bluetooth discovery (Android 11-)",
                description = "Required by older Android versions for Bluetooth LE scanning.",
                granted = isGranted(context, Manifest.permission.ACCESS_FINE_LOCATION),
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            items += PermissionEntry(
                permission = Manifest.permission.NEARBY_WIFI_DEVICES,
                label = "Nearby Wi-Fi",
                description = "Discover peers on the same Wi-Fi, hotspot, or Wi-Fi Direct.",
                granted = isGranted(context, Manifest.permission.NEARBY_WIFI_DEVICES),
            )
            items += PermissionEntry(
                permission = Manifest.permission.POST_NOTIFICATIONS,
                label = "Notifications",
                description = "Optional alerts for incoming messages and opt-in Mesh Plus mode.",
                granted = isGranted(context, Manifest.permission.POST_NOTIFICATIONS),
            )
        }
        items += PermissionEntry(
            permission = Manifest.permission.CAMERA,
            label = "Camera (QR scanner)",
            description = "Scan friend invite cards, group QR codes, and Linux node pairing codes.",
            granted = isGranted(context, Manifest.permission.CAMERA),
        )
        items += PermissionEntry(
            permission = Manifest.permission.RECORD_AUDIO,
            label = "Microphone (audio share)",
            description = "Optional last-resort offline contact sharing via short audio tones.",
            granted = isGranted(context, Manifest.permission.RECORD_AUDIO),
        )
        return items
    }

    fun isGranted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
