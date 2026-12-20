package dev.deskbridge.app.net

import android.content.Context
import android.util.Base64

data class TrustedPeer(
    val deviceId: String,
    val hostName: String,
    val spkiBase64: String,
    val lastIp: String,
    val controlPort: Int,
    val udpPort: Int,
    val token: String,
) {
    fun spkiBytes(): ByteArray = Base64.decode(spkiBase64, Base64.NO_WRAP)
}

/**
 * Remembers the most recently paired PC (with pinned ECDSA SPKI public key) for fast
 * 1-tap or automatic reconnection on trusted home Wi-Fi.
 */
object TrustedPeerStore {
    private const val PREFS_NAME = "mobidock_trusted_peers"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_HOST_NAME = "host_name"
    private const val KEY_SPKI = "spki_b64"
    private const val KEY_LAST_IP = "last_ip"
    private const val KEY_CONTROL_PORT = "control_port"
    private const val KEY_UDP_PORT = "udp_port"
    private const val KEY_TOKEN = "token"

    fun save(
        context: Context,
        deviceId: String,
        hostName: String,
        spkiDer: ByteArray,
        lastIp: String,
        controlPort: Int,
        udpPort: Int,
        token: String,
    ) {
        val spkiB64 = Base64.encodeToString(spkiDer, Base64.NO_WRAP)
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DEVICE_ID, deviceId)
            .putString(KEY_HOST_NAME, hostName)
            .putString(KEY_SPKI, spkiB64)
            .putString(KEY_LAST_IP, lastIp)
            .putInt(KEY_CONTROL_PORT, controlPort)
            .putInt(KEY_UDP_PORT, udpPort)
            .putString(KEY_TOKEN, token)
            .apply()
    }

    fun load(context: Context): TrustedPeer? {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val deviceId = prefs.getString(KEY_DEVICE_ID, null)?.takeIf { it.isNotBlank() } ?: return null
        val hostName = prefs.getString(KEY_HOST_NAME, null) ?: "MobiDock PC"
        val spki = prefs.getString(KEY_SPKI, null)?.takeIf { it.isNotBlank() } ?: return null
        val lastIp = prefs.getString(KEY_LAST_IP, null)?.takeIf { it.isNotBlank() } ?: return null
        val tcp = prefs.getInt(KEY_CONTROL_PORT, 47200)
        val udp = prefs.getInt(KEY_UDP_PORT, 47201)
        val token = prefs.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() } ?: return null
        return TrustedPeer(deviceId, hostName, spki, lastIp, tcp, udp, token)
    }

    fun clear(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }
}
