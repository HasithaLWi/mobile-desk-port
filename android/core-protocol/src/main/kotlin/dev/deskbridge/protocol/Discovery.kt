package dev.deskbridge.protocol

const val MDNS_SERVICE_TYPE = "_deskbridge._tcp.local."

data class DiscoveredPeer(
    val deviceId: String,
    val deviceName: String,
    val host: String,
    val controlPort: Int,
    val udpPort: Int,
)

/**
 * OS-agnostic discovery contract. On Android `:app`, backed by `NsdManager`;
 * in headless JVM tests, backed by [StaticPeerDiscovery].
 */
interface PeerDiscoveryPort {
    fun discoverPeers(): List<DiscoveredPeer>
}

class StaticPeerDiscovery(private val peers: List<DiscoveredPeer>) : PeerDiscoveryPort {
    override fun discoverPeers(): List<DiscoveredPeer> = peers
}
