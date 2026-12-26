package com.whinechat.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo

/**
 * Local LAN / hotspot mDNS/DNS-SD discovery bridge (`_whinechat._tcp.`).
 * Works completely offline with zero internet dependency.
 */
class MdnsLanBridge(
    context: Context,
    private val onPeerResolved: (host: String, port: Int) -> Unit,
) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var registrationListener: NsdManager.RegistrationListener? = null

    fun start(listenPort: Int) {
        val manager = nsd ?: return
        val info = NsdServiceInfo().apply {
            serviceName = "wc-${(System.currentTimeMillis() % 100_000)}"
            serviceType = SERVICE_TYPE
            port = listenPort
        }
        val regListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        registrationListener = regListener
        runCatching { manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, regListener) }

        val discListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType.contains("_whinechat")) {
                    @Suppress("DEPRECATION")
                    manager.resolveService(
                        service,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                                @Suppress("DEPRECATION")
                                val host = serviceInfo.host?.hostAddress ?: return
                                onPeerResolved(host, serviceInfo.port)
                            }
                        },
                    )
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        discoveryListener = discListener
        runCatching { manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discListener) }
    }

    fun stop() {
        val manager = nsd ?: return
        discoveryListener?.let { runCatching { manager.stopServiceDiscovery(it) } }
        registrationListener?.let { runCatching { manager.unregisterService(it) } }
        discoveryListener = null
        registrationListener = null
    }

    companion object {
        const val SERVICE_TYPE = "_whinechat._tcp."
    }
}
