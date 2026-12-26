package com.whinechat.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local LAN / hotspot mDNS/DNS-SD discovery bridge (`_whinechat._tcp.`).
 * Acquires a Wi-Fi [WifiManager.MulticastLock], uses Android 14+
 * `registerServiceInfoCallback` when available, serializes legacy resolves,
 * and filters out this device's own IP addresses.
 */
class MdnsLanBridge(
    private val context: Context,
    private val onPeerResolved: (host: String, port: Int) -> Unit,
    private val onStatusChanged: (working: Boolean, note: String) -> Unit = { _, _ -> },
) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private var multicastLock: WifiManager.MulticastLock? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private val resolveExecutor = Executors.newSingleThreadExecutor()
    private val resolving = AtomicBoolean(false)
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private val serviceCallbacks = ConcurrentHashMap<String, NsdManager.ServiceInfoCallback>()
    private val discoveredPeers = ConcurrentHashMap.newKeySet<String>()
    private var localServiceName: String = ""

    fun start(listenPort: Int) {
        stop()
        val manager = nsd ?: run {
            onStatusChanged(false, "Unavailable on this device")
            return
        }
        val localIps = collectLocalIpv4s()
        if (localIps.isEmpty()) {
            onStatusChanged(false, "No Wi-Fi or LAN connection")
            return
        }

        runCatching {
            val lock = wifiManager?.createMulticastLock("whinechat-mdns")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        }

        localServiceName = "wc-${(System.currentTimeMillis() % 100_000)}"
        val info = NsdServiceInfo().apply {
            serviceName = localServiceName
            serviceType = SERVICE_TYPE
            port = listenPort
        }

        val regListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                localServiceName = serviceInfo.serviceName
                onStatusChanged(true, "Active on LAN · ${discoveredPeers.size} local peers")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                onStatusChanged(false, "Registration failed ($errorCode)")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        registrationListener = regListener
        runCatching { manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, regListener) }
            .onFailure { onStatusChanged(false, "Wi-Fi multicast blocked") }

        val discListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                onStatusChanged(true, "Active on LAN · ${discoveredPeers.size} local peers")
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceType.contains("_whinechat")) return
                if (service.serviceName == localServiceName) return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    registerModernCallback(manager, service, localIps)
                } else {
                    enqueueLegacyResolve(manager, service, localIps)
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    serviceCallbacks.remove(service.serviceName)?.let { cb ->
                        runCatching { manager.unregisterServiceInfoCallback(cb) }
                    }
                }
                discoveredPeers.removeIf { it.startsWith("${service.serviceName}@") }
                onStatusChanged(true, "Active on LAN · ${discoveredPeers.size} local peers")
            }

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                onStatusChanged(false, "Discovery failed ($errorCode)")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        discoveryListener = discListener
        runCatching { manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discListener) }
    }

    private fun registerModernCallback(
        manager: NsdManager,
        service: NsdServiceInfo,
        localIps: Set<String>,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        if (serviceCallbacks.containsKey(service.serviceName)) return
        val cb = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = Unit
            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                val host = serviceInfo.hostAddresses.firstOrNull { it is Inet4Address }?.hostAddress
                    ?: serviceInfo.hostAddresses.firstOrNull()?.hostAddress
                    ?: return
                if (host in localIps) return
                val key = "${serviceInfo.serviceName}@$host:${serviceInfo.port}"
                if (discoveredPeers.add(key)) {
                    onStatusChanged(true, "Active on LAN · ${discoveredPeers.size} local peers")
                }
                onPeerResolved(host, serviceInfo.port)
            }

            override fun onServiceLost() {
                discoveredPeers.removeIf { it.startsWith("${service.serviceName}@") }
                onStatusChanged(true, "Active on LAN · ${discoveredPeers.size} local peers")
            }

            override fun onServiceInfoCallbackUnregistered() = Unit
        }
        serviceCallbacks[service.serviceName] = cb
        runCatching { manager.registerServiceInfoCallback(service, resolveExecutor, cb) }
    }

    private fun enqueueLegacyResolve(
        manager: NsdManager,
        service: NsdServiceInfo,
        localIps: Set<String>,
    ) {
        synchronized(resolveQueue) { resolveQueue.addLast(service) }
        drainLegacyQueue(manager, localIps)
    }

    private fun drainLegacyQueue(manager: NsdManager, localIps: Set<String>) {
        if (!resolving.compareAndSet(false, true)) return
        val next = synchronized(resolveQueue) { resolveQueue.removeFirstOrNull() }
        if (next == null) {
            resolving.set(false)
            return
        }
        @Suppress("DEPRECATION")
        runCatching {
            manager.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        resolving.set(false)
                        drainLegacyQueue(manager, localIps)
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        val host = serviceInfo.host?.hostAddress
                        if (host != null && host !in localIps) {
                            val key = "${serviceInfo.serviceName}@$host:${serviceInfo.port}"
                            if (discoveredPeers.add(key)) {
                                onStatusChanged(true, "Active on LAN · ${discoveredPeers.size} local peers")
                            }
                            onPeerResolved(host, serviceInfo.port)
                        }
                        resolving.set(false)
                        drainLegacyQueue(manager, localIps)
                    }
                },
            )
        }.onFailure {
            resolving.set(false)
            drainLegacyQueue(manager, localIps)
        }
    }

    fun stop() {
        val manager = nsd
        if (manager != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                serviceCallbacks.values.forEach { cb ->
                    runCatching { manager.unregisterServiceInfoCallback(cb) }
                }
                serviceCallbacks.clear()
            }
            discoveryListener?.let { runCatching { manager.stopServiceDiscovery(it) } }
            registrationListener?.let { runCatching { manager.unregisterService(it) } }
        }
        discoveryListener = null
        registrationListener = null
        synchronized(resolveQueue) { resolveQueue.clear() }
        resolving.set(false)
        discoveredPeers.clear()
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
    }

    private fun collectLocalIpv4s(): Set<String> = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
            .toSet()
    }.getOrDefault(emptySet())

    companion object {
        const val SERVICE_TYPE = "_whinechat._tcp."
    }
}
