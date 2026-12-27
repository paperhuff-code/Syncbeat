package com.syncbeat.app.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import java.net.Inet4Address
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredHost(
    val serviceName: String,
    val hostIp: String,
    val port: Int,
)

/**
 * Local Wi-Fi service advertiser (Host) and browser (Client) for _syncbeat._tcp.
 *
 * Calls [onMulticastLockNeeded] strictly around active NSD registration/discovery
 * so SyncBeatService holds WifiManager.MulticastLock only while actively needed.
 */
class NsdHelper(
    context: Context,
    private val onMulticastLockNeeded: (Boolean) -> Unit,
    private val onLog: (String) -> Unit,
) {
    private val nsdManager: NsdManager? = context.applicationContext.getSystemService(NsdManager::class.java)
    private val callbackExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SyncBeatNsd").apply { isDaemon = true }
    }

    private val lock = Any()
    private val advertisingActive = AtomicBoolean(false)
    private val discoveryActive = AtomicBoolean(false)

    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    private val discoveredByName = linkedMapOf<String, DiscoveredHost>()
    private var serviceInfoCallbacks = mutableMapOf<String, NsdManager.ServiceInfoCallback>()
    private val legacyResolveQueue = ArrayDeque<NsdServiceInfo>()
    private var legacyResolveInFlight = false
    private var currentLocalIp: String? = null
    private var onHostsChangedCallback: ((List<DiscoveredHost>) -> Unit)? = null

    fun startAdvertising(port: Int, onStatus: (String) -> Unit) {
        val manager = nsdManager ?: run {
            onStatus("NSD unavailable")
            onLog("WARN: NsdManager unavailable; manual IP fallback required")
            return
        }
        if (advertisingActive.getAndSet(true)) return

        val serviceName = "SyncBeat-${Build.MODEL}".take(48)
        val serviceInfo = NsdServiceInfo().apply {
            this.serviceName = serviceName
            this.serviceType = SERVICE_TYPE
            this.port = port
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                onLog("NSD advertising: ${info.serviceName} ($SERVICE_TYPE:$port)")
                onStatus("Advertising as ${info.serviceName}")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                onLog("WARN: NSD registration failed (code=$errorCode)")
                onStatus("NSD error ($errorCode)")
                advertisingActive.set(false)
                onMulticastLockNeeded(false)
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                onLog("NSD unregistered: ${info.serviceName}")
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                onLog("WARN: NSD unregister failed (code=$errorCode)")
            }
        }

        synchronized(lock) {
            registrationListener = listener
        }
        onStatus("Starting NSD...")
        onMulticastLockNeeded(true)
        try {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (t: Throwable) {
            advertisingActive.set(false)
            synchronized(lock) { registrationListener = null }
            onMulticastLockNeeded(false)
            onStatus("NSD start failed")
            onLog("WARN: registerService threw: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    fun stopAdvertising() {
        val listener = synchronized(lock) {
            val l = registrationListener
            registrationListener = null
            l
        }
        val manager = nsdManager
        val wasActive = advertisingActive.getAndSet(false)
        if (listener != null && manager != null) {
            runCatching { manager.unregisterService(listener) }
                .onFailure { onLog("WARN: unregisterService threw: ${it.message}") }
        }
        if (wasActive || listener != null) {
            onMulticastLockNeeded(false)
        }
    }

    fun startDiscovery(
        localIp: String?,
        onHostsChanged: (List<DiscoveredHost>) -> Unit,
        onStatus: (String) -> Unit,
    ) {
        val manager = nsdManager ?: run {
            onStatus("NSD unavailable")
            onLog("WARN: NsdManager unavailable; use Gateway or manual IP")
            return
        }
        if (discoveryActive.getAndSet(true)) return

        synchronized(lock) {
            currentLocalIp = localIp
            onHostsChangedCallback = onHostsChanged
            discoveredByName.clear()
            legacyResolveQueue.clear()
            legacyResolveInFlight = false
        }
        onHostsChanged(emptyList())

        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                onLog("WARN: NSD discovery start failed (code=$errorCode)")
                onStatus("Discovery error ($errorCode)")
                stopDiscovery()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                onLog("WARN: NSD discovery stop failed (code=$errorCode)")
            }

            override fun onDiscoveryStarted(serviceType: String) {
                onLog("NSD discovery started for $serviceType")
                onStatus("Searching local Wi-Fi...")
            }

            override fun onDiscoveryStopped(serviceType: String) {
                onLog("NSD discovery stopped")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType.trimEnd('.') != SERVICE_TYPE) return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    registerInfoCallbackV34(manager, serviceInfo)
                } else {
                    enqueueLegacyResolve(manager, serviceInfo)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    unregisterInfoCallbackV34(manager, name)
                }
                val updated = synchronized(lock) {
                    discoveredByName.remove(name)
                    discoveredByName.values.toList()
                }
                synchronized(lock) { onHostsChangedCallback }?.invoke(updated)
            }
        }

        synchronized(lock) {
            discoveryListener = listener
        }
        onStatus("Starting NSD...")
        onMulticastLockNeeded(true)
        try {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (t: Throwable) {
            discoveryActive.set(false)
            synchronized(lock) {
                discoveryListener = null
                onHostsChangedCallback = null
            }
            onMulticastLockNeeded(false)
            onStatus("Discovery start failed")
            onLog("WARN: discoverServices threw: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    fun stopDiscovery() {
        val manager = nsdManager
        val listener: NsdManager.DiscoveryListener?
        val callbacksToUnregister: List<NsdManager.ServiceInfoCallback>
        synchronized(lock) {
            listener = discoveryListener
            discoveryListener = null
            callbacksToUnregister = serviceInfoCallbacks.values.toList()
            serviceInfoCallbacks.clear()
            legacyResolveQueue.clear()
            legacyResolveInFlight = false
            onHostsChangedCallback = null
        }

        val wasActive = discoveryActive.getAndSet(false)
        if (manager != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                for (cb in callbacksToUnregister) {
                    runCatching { manager.unregisterServiceInfoCallback(cb) }
                }
            }
            if (listener != null) {
                runCatching { manager.stopServiceDiscovery(listener) }
                    .onFailure { onLog("WARN: stopServiceDiscovery threw: ${it.message}") }
            }
        }
        if (wasActive || listener != null) {
            onMulticastLockNeeded(false)
        }
    }

    fun shutdown() {
        stopAdvertising()
        stopDiscovery()
        callbackExecutor.shutdownNow()
    }

    private fun registerInfoCallbackV34(manager: NsdManager, info: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val name = info.serviceName ?: return
        val cb = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                onLog("WARN: ServiceInfoCallback failed for $name (code=$errorCode)")
            }

            override fun onServiceUpdated(updatedInfo: NsdServiceInfo) {
                val ipv4 = updatedInfo.hostAddresses
                    .filterIsInstance<Inet4Address>()
                    .firstOrNull { !it.isLoopbackAddress }
                    ?.hostAddress
                    ?: return
                recordResolvedHost(updatedInfo.serviceName ?: name, ipv4, updatedInfo.port)
            }

            override fun onServiceLost() {
                val updated = synchronized(lock) {
                    discoveredByName.remove(name)
                    serviceInfoCallbacks.remove(name)
                    discoveredByName.values.toList()
                }
                synchronized(lock) { onHostsChangedCallback }?.invoke(updated)
            }

            override fun onServiceInfoCallbackUnregistered() = Unit
        }

        val previous = synchronized(lock) {
            if (!discoveryActive.get()) return
            serviceInfoCallbacks.put(name, cb)
        }
        if (previous != null) {
            runCatching { manager.unregisterServiceInfoCallback(previous) }
        }
        try {
            manager.registerServiceInfoCallback(info, callbackExecutor, cb)
        } catch (t: Throwable) {
            synchronized(lock) { serviceInfoCallbacks.remove(name) }
            onLog("WARN: registerServiceInfoCallback($name) threw: ${t.message}")
        }
    }

    private fun unregisterInfoCallbackV34(manager: NsdManager, name: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val cb = synchronized(lock) { serviceInfoCallbacks.remove(name) } ?: return
        runCatching { manager.unregisterServiceInfoCallback(cb) }
    }

    @Suppress("DEPRECATION")
    private fun enqueueLegacyResolve(manager: NsdManager, info: NsdServiceInfo) {
        val next = synchronized(lock) {
            if (!discoveryActive.get()) return
            if (legacyResolveInFlight) {
                legacyResolveQueue.addLast(info)
                null
            } else {
                legacyResolveInFlight = true
                info
            }
        } ?: return

        resolveLegacyOne(manager, next)
    }

    @Suppress("DEPRECATION")
    private fun resolveLegacyOne(manager: NsdManager, info: NsdServiceInfo) {
        manager.resolveService(
            info,
            object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    onLog("WARN: NSD resolve failed for ${serviceInfo.serviceName} (code=$errorCode)")
                    drainNextLegacy(manager)
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val addr = serviceInfo.host
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress
                        if (!ip.isNullOrBlank()) {
                            recordResolvedHost(serviceInfo.serviceName, ip, serviceInfo.port)
                        }
                    }
                    drainNextLegacy(manager)
                }
            },
        )
    }

    private fun drainNextLegacy(manager: NsdManager) {
        val next = synchronized(lock) {
            if (!discoveryActive.get() || legacyResolveQueue.isEmpty()) {
                legacyResolveInFlight = false
                null
            } else {
                legacyResolveQueue.removeFirst()
            }
        } ?: return
        resolveLegacyOne(manager, next)
    }

    private fun recordResolvedHost(serviceName: String, hostIp: String, port: Int) {
        if (port !in 1..65535) return
        val updated: List<DiscoveredHost>
        val callback: ((List<DiscoveredHost>) -> Unit)?
        synchronized(lock) {
            if (!discoveryActive.get()) return
            if (currentLocalIp != null && hostIp == currentLocalIp) return
            discoveredByName[serviceName] = DiscoveredHost(serviceName, hostIp, port)
            updated = discoveredByName.values.toList()
            callback = onHostsChangedCallback
        }
        onLog("NSD discovered Host: $serviceName @ $hostIp:$port")
        callback?.invoke(updated)
    }

    companion object {
        const val SERVICE_TYPE = "_syncbeat._tcp"
    }
}
