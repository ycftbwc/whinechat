package com.whinechat.network

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build

/**
 * Detects the active default router gateway IP (for the manual port-forward
 * wizard) and returns concise OEM-specific background battery tips.
 */
object NetworkGatewayHelper {
    fun detectGatewayIp(context: Context): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return ""
        val net = cm.activeNetwork ?: return ""
        val props = cm.getLinkProperties(net) ?: return ""
        return props.routes
            .firstOrNull { it.isDefaultRoute && it.gateway != null }
            ?.gateway
            ?.hostAddress
            .orEmpty()
    }

    fun oemBatteryTip(): String {
        val m = Build.MANUFACTURER.lowercase()
        return when {
            "xiaomi" in m || "redmi" in m || "poco" in m ->
                "On Xiaomi/HyperOS: App info → Battery saver → No restrictions, enable Autostart, and lock WhineChat in Recents."
            "samsung" in m ->
                "On Samsung One UI: Device care → Battery → Background usage limits → add WhineChat to Never sleeping apps."
            "oneplus" in m || "oppo" in m || "realme" in m ->
                "On OnePlus/Oppo/Realme: Battery → App battery management → allow background activity and auto-launch."
            "huawei" in m || "honor" in m ->
                "On Huawei/Honor: App launch → switch to Manage manually and enable background run."
            else ->
                "Allow unrestricted background battery use only if you opt into Full Node or Dedicated Node mode."
        }
    }
}
