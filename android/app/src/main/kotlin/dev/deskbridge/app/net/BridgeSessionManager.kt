package dev.deskbridge.app.net

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dev.deskbridge.app.media.CameraStreamer
import dev.deskbridge.app.media.MicStreamer
import dev.deskbridge.app.media.SensorStreamer
import dev.deskbridge.protocol.BridgeClient
import dev.deskbridge.protocol.Channel
import dev.deskbridge.protocol.InputPacket
import dev.deskbridge.protocol.InputPacketKind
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

data class PendingBiometricRequest(
    val requestId: String,
    val actionLabel: String,
    val challenge: ByteArray,
)

data class SessionUiState(
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val hostName: String? = null,
    val sasCode: String? = null,
    val screenShareActive: Boolean = false,
    val screenFramesSent: Int = 0,
    val webcamActive: Boolean = false,
    val webcamFramesSent: Int = 0,
    val cameraFront: Boolean = false,
    val micActive: Boolean = false,
    val sensorsActive: Boolean = false,
    val pendingAuth: PendingBiometricRequest? = null,
    val status: String = "Disconnected — scan PC QR code or tap a discovered PC.",
)

/**
 * Shared session coordinator keeping networking, Camera2, AudioRecord, and sensors off the main thread.
 */
object BridgeSessionManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(SessionUiState())
    val state: StateFlow<SessionUiState> = _state.asStateFlow()

    @Volatile
    private var client: BridgeClient? = null
    private var cameraStreamer: CameraStreamer? = null
    private var micStreamer: MicStreamer? = null
    private var sensorStreamer: SensorStreamer? = null

    private val inputSeq = AtomicInteger(1)
    private val sensorSeq = AtomicInteger(1)
    private val videoSeq = AtomicInteger(1)
    private val audioSeq = AtomicInteger(1)
    private val clipboardSeq = AtomicLong(1L)

    fun connect(
        host: String,
        controlPort: Int,
        udpPort: Int,
        pairingToken: String,
        deviceName: String,
    ) {
        if (_state.value.connecting) return
        _state.value = _state.value.copy(connecting = true, status = "Pairing with $host...")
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
                    cameraFront = _state.value.cameraFront,
                    status = "Paired with ${paired.hostDeviceName} (Verify ${paired.sasCode})",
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
        stopWebcam()
        stopMic()
        stopSensors()
        client?.close()
        client = null
    }

    fun reportScreenShareState(active: Boolean, message: String) {
        _state.value = _state.value.copy(
            screenShareActive = active,
            screenFramesSent = if (active) _state.value.screenFramesSent else 0,
            status = message,
        )
    }

    fun reportScreenShareFrames(count: Int, width: Int, height: Int) {
        _state.value = _state.value.copy(
            screenShareActive = true,
            screenFramesSent = count,
            status = "Sharing screen (${width}x${height} · $count frames)",
        )
    }

    fun startWebcam(context: Context, frontCamera: Boolean = _state.value.cameraFront) {
        if (!_state.value.connected) {
            _state.value = _state.value.copy(status = "Connect to your PC before starting Webcam.")
            return
        }
        stopWebcam()
        val streamer = CameraStreamer(
            context = context.applicationContext,
            onEncodedFrame = { payload, count, w, h ->
                sendVideoFrame(payload)
                if (count == 1 || count % 15 == 0) {
                    _state.value = _state.value.copy(
                        webcamActive = true,
                        webcamFramesSent = count,
                        status = "Webcam active (${w}x${h} · $count frames)",
                    )
                }
            },
            onError = { err ->
                _state.value = _state.value.copy(webcamActive = false, status = err)
            },
        )
        cameraStreamer = streamer
        streamer.start(preferredW = 640, preferredH = 480, targetFps = 15, frontCamera = frontCamera)
        _state.value = _state.value.copy(
            webcamActive = true,
            webcamFramesSent = 0,
            cameraFront = frontCamera,
            status = "Starting ${if (frontCamera) "front" else "rear"} camera...",
        )
    }

    fun stopWebcam() {
        cameraStreamer?.stop()
        cameraStreamer = null
        if (_state.value.webcamActive) {
            _state.value = _state.value.copy(webcamActive = false, webcamFramesSent = 0, status = "Webcam stopped")
        }
    }

    fun startMic() {
        if (!_state.value.connected) {
            _state.value = _state.value.copy(status = "Connect to your PC before starting Mic.")
            return
        }
        stopMic()
        val streamer = MicStreamer(
            onEncodedAudio = { payload -> sendAudioFrame(payload) },
            onError = { err ->
                _state.value = _state.value.copy(micActive = false, status = err)
            },
        )
        micStreamer = streamer
        streamer.start(sampleRateHz = 48_000, frameMs = 20)
        _state.value = _state.value.copy(micActive = true, status = "Microphone streaming")
    }

    fun stopMic() {
        micStreamer?.stop()
        micStreamer = null
        if (_state.value.micActive) {
            _state.value = _state.value.copy(micActive = false, status = "Microphone stopped")
        }
    }

    fun startSensors(context: Context) {
        if (!_state.value.connected) {
            _state.value = _state.value.copy(status = "Connect to your PC before enabling Motion Sensors.")
            return
        }
        stopSensors()
        val streamer = SensorStreamer(context.applicationContext) { pkt ->
            sendSensorSample(pkt)
        }
        if (streamer.start()) {
            sensorStreamer = streamer
            _state.value = _state.value.copy(sensorsActive = true, status = "Motion sensors streaming")
        } else {
            _state.value = _state.value.copy(sensorsActive = false, status = "No motion sensor found on phone.")
        }
    }

    fun stopSensors() {
        sensorStreamer?.stop()
        sensorStreamer = null
        if (_state.value.sensorsActive) {
            _state.value = _state.value.copy(sensorsActive = false, status = "Motion sensors stopped")
        }
    }

    fun queueLocalBiometricTest(actionLabel: String = "Local biometric verification check") {
        _state.value = _state.value.copy(
            pendingAuth = PendingBiometricRequest(
                requestId = "local-${System.currentTimeMillis()}",
                actionLabel = actionLabel,
                challenge = actionLabel.toByteArray(Charsets.UTF_8),
            ),
        )
    }

    fun respondBiometric(approved: Boolean, errorMessage: String = "") {
        val pending = _state.value.pendingAuth ?: return
        _state.value = _state.value.copy(pendingAuth = null)
        val active = client
        if (active == null) {
            _state.value = _state.value.copy(
                status = if (approved) "Fingerprint verified locally." else "Fingerprint denied: $errorMessage",
            )
            return
        }
        scope.launch {
            runCatching {
                val sig = if (approved) active.signWithIdentity(pending.challenge) else ByteArray(0)
                active.sendBiometricAuthResponse(pending.requestId, approved, sig, errorMessage)
                _state.value = _state.value.copy(
                    status = if (approved) "Approved PC action with fingerprint." else "Denied PC action.",
                )
            }.onFailure { err ->
                _state.value = _state.value.copy(status = "Approval send error: ${err.message}")
            }
        }
    }

    fun sendVideoFrame(payload: ByteArray) {
        val active = client ?: return
        val seq = videoSeq.getAndIncrement().toUInt()
        scope.launch {
            runCatching { active.sendRawTcpFrame(Channel.VIDEO, 1, seq, payload) }
        }
    }

    private fun sendAudioFrame(payload: ByteArray) {
        val active = client ?: return
        val seq = audioSeq.getAndIncrement().toUInt()
        scope.launch {
            runCatching { active.sendRawTcpFrame(Channel.AUDIO, 2, seq, payload) }
        }
    }

    private fun sendSensorSample(packet: InputPacket) {
        val active = client ?: return
        val seq = sensorSeq.getAndIncrement().toUInt()
        scope.launch {
            runCatching { active.sendInputUdp(Channel.SENSORS, seq, packet) }
        }
    }

    fun sendInput(packet: InputPacket) {
        val active = client ?: return
        val seq = inputSeq.getAndIncrement().toUInt()
        scope.launch {
            runCatching { active.sendInputUdp(Channel.INPUT, seq, packet) }
        }
    }

    fun tapKey(vkCode: UInt) {
        sendInput(InputPacket(kind = InputPacketKind.KEY_ACTION, buttons = 1, code = vkCode))
        sendInput(InputPacket(kind = InputPacketKind.KEY_ACTION, buttons = 0, code = vkCode))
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
            _state.value = _state.value.copy(status = "Connect to your PC before sending files.")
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
                    status = "Sent $fileName (${result.bytes_received} bytes)",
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
