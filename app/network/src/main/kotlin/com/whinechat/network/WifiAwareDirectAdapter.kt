package com.whinechat.network

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareSession
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import java.net.NetworkInterface

/**
 * Opportunistic higher-bandwidth local radio links (Wi-Fi Aware / NAN,
 * Wi-Fi Direct, and USB tethering/OTG LAN). Invoked only for burst sync when
 * peers are already charging on Wi-Fi or explicitly exchanging large bundles.
 */
class WifiAwareDirectAdapter(private val context: Context) {
    private var awareSession: WifiAwareSession? = null

    val isWifiAwareSupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)

    val isWifiDirectSupported: Boolean
        get() = context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)

    fun hasUsbTetherOrLanInterface(): Boolean = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().any { iface ->
            iface.isUp && !iface.isLoopback &&
                (iface.name.startsWith("rndis") || iface.name.startsWith("usb") || iface.name.startsWith("eth"))
        }
    }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    fun attachWifiAware(onResult: (Boolean) -> Unit) {
        if (!isWifiAwareSupported || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            onResult(false)
            return
        }
        val mgr = context.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager
        if (mgr == null || !mgr.isAvailable) {
            onResult(false)
            return
        }
        mgr.attach(
            object : AttachCallback() {
                override fun onAttached(session: WifiAwareSession) {
                    awareSession = session
                    onResult(true)
                }

                override fun onAttachFailed() {
                    onResult(false)
                }
            },
            null,
        )
    }

    fun closeWifiAware() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            awareSession?.close()
        }
        awareSession = null
    }

    @SuppressLint("MissingPermission")
    fun discoverWifiDirectPeers(onResult: (Boolean) -> Unit) {
        if (!isWifiDirectSupported) {
            onResult(false)
            return
        }
        val mgr = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager ?: run {
            onResult(false)
            return
        }
        val channel = mgr.initialize(context, Looper.getMainLooper(), null) ?: run {
            onResult(false)
            return
        }
        mgr.discoverPeers(
            channel,
            object : WifiP2pManager.ActionListener {
                override fun onSuccess() = onResult(true)
                override fun onFailure(reason: Int) = onResult(false)
            },
        )
    }
}
