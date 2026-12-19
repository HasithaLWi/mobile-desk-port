package dev.deskbridge.app.net

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dev.deskbridge.protocol.BridgeClient
import dev.deskbridge.protocol.Channel
import dev.deskbridge.protocol.InputPacket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class SessionUiState(
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val hostName: String? = null,
    val sasCode: String? = null,
    val status: String = "Disconnected",
)

/**
 * Shared session coordinator keeping [BridgeClient] IO off the main thread.
 */
object BridgeSessionManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(SessionUiState())
    val state: StateFlow<SessionUiState> = _state.asStateFlow()

    @Volatile
    private var client: BridgeClient? = null
    private val inputSeq = AtomicInteger(1)
    private val clipboardSeq = AtomicLong(1L)

    fun connect(
        host: String,
        controlPort: Int,
        udpPort: Int,
        pairingToken: String,
        deviceName: String,
    ) {
        if (_state.value.connecting) return
        _state.value = SessionUiState(connecting = true, status = "Pairing with $host...")
        scope.launch {
            runCatching {
                disconnectInternal()
                val newClient = BridgeClient(
                    deviceId = "android-${UUID.randomUUID().toString().take(8)}",
                    deviceName = deviceName,
                )
                val paired = newClient.connectAndPair(
                    host = host.trim(),
                    controlPort = controlPort,
                    udpPort = udpPort,
                    pairingToken = pairingToken.trim(),
                )
                client = newClient
                _state.value = SessionUiState(
                    connected = true,
                    hostName = paired.hostDeviceName,
                    sasCode = paired.sasCode,
                    status = "Paired with ${paired.hostDeviceName} (SAS ${paired.sasCode})",
                )
            }.onFailure { err ->
                disconnectInternal()
                _state.value = SessionUiState(
                    connected = false,
                    status = "Connection failed: ${err.message}",
                )
            }
        }
    }

    fun disconnect() {
        scope.launch {
            disconnectInternal()
            _state.value = SessionUiState(status = "Disconnected")
        }
    }

    private fun disconnectInternal() {
        client?.close()
        client = null
    }

    fun sendInput(packet: InputPacket) {
        val active = client ?: return
        val seq = inputSeq.getAndIncrement().toUInt()
        scope.launch {
            runCatching {
                active.sendInputUdp(Channel.INPUT, seq, packet)
            }
        }
    }

    fun sendClipboard(text: String) {
        val active = client ?: return
        val seq = clipboardSeq.getAndIncrement()
        scope.launch {
            runCatching {
                active.sendClipboardText(text, seq)
                _state.value = _state.value.copy(status = "Clipboard sent (${text.length} chars)")
            }.onFailure { err ->
                _state.value = _state.value.copy(status = "Clipboard error: ${err.message}")
            }
        }
    }

    fun sendNotification(
        notificationId: String,
        packageName: String,
        appName: String,
        title: String,
        body: String,
        postedAtMs: Long,
        dismissed: Boolean,
        actions: List<String>,
    ) {
        val active = client ?: return
        scope.launch {
            runCatching {
                active.sendNotificationEvent(
                    notificationId = notificationId,
                    packageName = packageName,
                    appName = appName,
                    title = title,
                    body = body,
                    postedAtMs = postedAtMs,
                    dismissed = dismissed,
                    actions = actions,
                )
            }
        }
    }

    fun sendFile(context: Context, uri: Uri) {
        val active = client ?: run {
            _state.value = _state.value.copy(status = "Connect to PC before sending files.")
            return
        }
        scope.launch {
            runCatching {
                val resolver = context.contentResolver
                val fileName = resolveFileName(context, uri) ?: "shared_file.bin"
                val mime = resolver.getType(uri) ?: "application/octet-stream"
                val bytes = resolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: error("Unable to read selected file")
                val result = active.sendFile(
                    transferId = UUID.randomUUID().toString(),
                    fileName = fileName,
                    data = bytes,
                    mimeType = mime,
                )
                _state.value = _state.value.copy(
                    status = "Sent $fileName (${result.bytes_received} bytes, verified=${result.verified})",
                )
            }.onFailure { err ->
                _state.value = _state.value.copy(status = "File send failed: ${err.message}")
            }
        }
    }

    private fun resolveFileName(context: Context, uri: Uri): String? {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return cursor.getString(idx)
                }
            }
        return uri.lastPathSegment
    }
}
