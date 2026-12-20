package dev.deskbridge.app.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import dev.deskbridge.protocol.DiscoveredPeer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Discovers DeskBridge Windows hosts on the local Wi-Fi network via mDNS (`_deskbridge._tcp.`).
 */
class NsdDiscoveryAdapter(context: Context) {
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val _peers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    val peers: StateFlow<List<DiscoveredPeer>> = _peers.asStateFlow()

    private var discoveryListener: NsdManager.DiscoveryListener? = null

    fun start() {
        if (discoveryListener != null) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String?) = Unit
            override fun onDiscoveryStopped(serviceType: String?) = Unit
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                stop()
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit

            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceType.contains("_deskbridge._tcp")) return
                runCatching {
                    @Suppress("DEPRECATION")
                    nsdManager.resolveService(
                        service,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo?, code: Int) = Unit
                            override fun onServiceResolved(resolved: NsdServiceInfo) {
                                @Suppress("DEPRECATION")
                                val host = resolved.host?.hostAddress ?: return
                                val id = resolved.attributes["id"]?.toString(Charsets.UTF_8)
                                    ?: resolved.serviceName
                                val name = resolved.attributes["name"]?.toString(Charsets.UTF_8)
                                    ?: resolved.serviceName
                                val udp = resolved.attributes["udp"]?.toString(Charsets.UTF_8)
                                    ?.toIntOrNull() ?: 47201
                                val peer = DiscoveredPeer(id, name, host, resolved.port, udp)
                                _peers.value = (_peers.value.filterNot { it.deviceId == id }) + peer
                            }
                        },
                    )
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                _peers.value = _peers.value.filterNot { it.deviceName == service.serviceName }
            }
        }
        discoveryListener = listener
        runCatching {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    fun stop() {
        val active = discoveryListener ?: return
        discoveryListener = null
        runCatching { nsdManager.stopServiceDiscovery(active) }
    }

    companion object {
        private const val SERVICE_TYPE = "_deskbridge._tcp."
    }
}
