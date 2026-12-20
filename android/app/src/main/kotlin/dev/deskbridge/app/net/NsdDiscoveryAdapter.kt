package dev.deskbridge.app.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import dev.deskbridge.protocol.DiscoveredPeer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Discovers MobiDock Windows hosts on local Wi-Fi via mDNS (`_deskbridge._tcp.`).
 * Serializes `resolveService` calls so Android never drops resolves with `FAILURE_ALREADY_ACTIVE`,
 * and supports `pause()`/`resume()` so discovery stays quiet while connecting or paired.
 */
class NsdDiscoveryAdapter(context: Context) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private var multicastLock: WifiManager.MulticastLock? = null

    private val _peers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    val peers: StateFlow<List<DiscoveredPeer>> = _peers.asStateFlow()

    private val resolveLock = Any()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private val resolving = AtomicBoolean(false)

    @Volatile
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    @Volatile
    private var paused: Boolean = false

    fun start() {
        if (paused || discoveryListener != null) return
        acquireMulticastLock()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String?) = Unit
            override fun onDiscoveryStopped(serviceType: String?) = Unit
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                stop()
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit

            override fun onServiceFound(service: NsdServiceInfo) {
                if (paused || !service.serviceType.contains("_deskbridge._tcp")) return
                synchronized(resolveLock) {
                    if (resolveQueue.size < 16) {
                        resolveQueue.addLast(service)
                    }
                }
                drainNextResolve()
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                _peers.value = _peers.value.filterNot { it.deviceName == service.serviceName }
            }
        }
        discoveryListener = listener
        runCatching {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            discoveryListener = null
            releaseMulticastLock()
        }
    }

    fun pause() {
        paused = true
        synchronized(resolveLock) {
            resolveQueue.clear()
        }
        stopInternal()
    }

    fun resume() {
        paused = false
        start()
    }

    fun stop() {
        paused = true
        synchronized(resolveLock) {
            resolveQueue.clear()
        }
        stopInternal()
    }

    private fun stopInternal() {
        val active = discoveryListener
        discoveryListener = null
        if (active != null) {
            runCatching { nsdManager.stopServiceDiscovery(active) }
        }
        resolving.set(false)
        releaseMulticastLock()
    }

    private fun drainNextResolve() {
        if (paused) return
        if (!resolving.compareAndSet(false, true)) return
        val next = synchronized(resolveLock) { resolveQueue.pollFirst() }
        if (next == null) {
            resolving.set(false)
            return
        }
        runCatching {
            @Suppress("DEPRECATION")
            nsdManager.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo?, code: Int) {
                        resolving.set(false)
                        drainNextResolve()
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        runCatching {
                            @Suppress("DEPRECATION")
                            val host = resolved.host?.hostAddress ?: return@runCatching
                            val id = resolved.attributes["id"]?.toString(Charsets.UTF_8)
                                ?: resolved.serviceName
                            val name = resolved.attributes["name"]?.toString(Charsets.UTF_8)
                                ?: resolved.serviceName
                            val udp = resolved.attributes["udp"]?.toString(Charsets.UTF_8)
                                ?.toIntOrNull() ?: 47201
                            val peer = DiscoveredPeer(id, name, host, resolved.port, udp)
                            _peers.value = (_peers.value.filterNot { it.deviceId == id }) + peer
                        }
                        resolving.set(false)
                        drainNextResolve()
                    }
                },
            )
        }.onFailure {
            resolving.set(false)
            drainNextResolve()
        }
    }

    private fun acquireMulticastLock() {
        runCatching {
            val lock = multicastLock ?: wifiManager?.createMulticastLock("MobiDockMdns")?.apply {
                setReferenceCounted(false)
                multicastLock = this
            }
            if (lock != null && !lock.isHeld) {
                lock.acquire()
            }
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }
    }

    companion object {
        private const val SERVICE_TYPE = "_deskbridge._tcp."
    }
}
