package com.whinechat.network

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareSession
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat
import java.net.NetworkInterface

/**
 * Opportunistic higher-bandwidth local radio links (Wi-Fi Aware / NAN,
 * Wi-Fi Direct, and USB tethering/OTG LAN). Every platform call is guarded
 * with `runCatching` and permission checks so OS/OEM restrictions (e.g.
 * missing `CHANGE_WIFI_STATE` on Android 16) never crash the app.
 */
class WifiAwareDirectAdapter(private val context: Context) {
    private var awareSession: WifiAwareSession? = null

    val isWifiAwareSupported: Boolean
        get() = runCatching {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)
        }.getOrDefault(false)

    val isWifiDirectSupported: Boolean
        get() = runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)
        }.getOrDefault(false)

    fun hasChangeWifiState(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CHANGE_WIFI_STATE) ==
            PackageManager.PERMISSION_GRANTED

    fun hasUsbTetherOrLanInterface(): Boolean = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().any { iface ->
            iface.isUp && !iface.isLoopback &&
                (iface.name.startsWith("rndis") || iface.name.startsWith("usb") || iface.name.startsWith("eth"))
        }
    }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    fun attachWifiAware(onResult: (Boolean) -> Unit) {
        if (!isWifiAwareSupported || Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !hasChangeWifiState()) {
            onResult(false)
            return
        }
        runCatching {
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
        }.onFailure {
            onResult(false)
        }
    }

    fun closeWifiAware() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                awareSession?.close()
            }
        }
        awareSession = null
    }

    @SuppressLint("MissingPermission")
    fun discoverWifiDirectPeers(
        onGroupOwnerReady: (hostIp: String) -> Unit = {},
        onResult: (Boolean) -> Unit,
    ) {
        if (!isWifiDirectSupported || !hasChangeWifiState()) {
            onResult(false)
            return
        }
        runCatching {
            val mgr = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager ?: run {
                onResult(false)
                return
            }
            val channel = mgr.initialize(context, Looper.getMainLooper(), null) ?: run {
                onResult(false)
                return
            }
            mgr.requestConnectionInfo(channel) { info ->
                val host = info?.groupOwnerAddress?.hostAddress
                if (info?.groupFormed == true && !host.isNullOrBlank()) {
                    onGroupOwnerReady(host)
                }
            }
            mgr.requestPeers(channel) { peers ->
                if (peers?.deviceList?.isNotEmpty() == true) {
                    mgr.requestConnectionInfo(channel) { info ->
                        val host = info?.groupOwnerAddress?.hostAddress
                        if (info?.groupFormed == true && !host.isNullOrBlank()) {
                            onGroupOwnerReady(host)
                        }
                    }
                }
            }
            mgr.discoverPeers(
                channel,
                object : WifiP2pManager.ActionListener {
                    override fun onSuccess() = onResult(true)
                    override fun onFailure(reason: Int) = onResult(false)
                },
            )
        }.onFailure {
            onResult(false)
        }
    }
}
