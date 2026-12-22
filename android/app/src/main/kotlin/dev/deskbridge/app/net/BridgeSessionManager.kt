package dev.deskbridge.app.net

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import dev.deskbridge.app.media.CameraStreamer
import dev.deskbridge.app.media.MicStreamer
import dev.deskbridge.app.media.SensorStreamer
import dev.deskbridge.app.service.RemoteControlBridge
import dev.deskbridge.app.util.CrashLogStore
import dev.deskbridge.protocol.AudioCodec
import dev.deskbridge.protocol.AudioFrameHeader
import dev.deskbridge.protocol.BridgeClient
import dev.deskbridge.protocol.Channel
import dev.deskbridge.protocol.DeviceIdentity
import dev.deskbridge.protocol.InputPacket
import dev.deskbridge.protocol.InputPacketKind
import dev.deskbridge.protocol.proto.ControlEnvelope
import dev.deskbridge.protocol.proto.FileTransferAck
import dev.deskbridge.protocol.proto.FileTransferComplete
import dev.deskbridge.protocol.proto.FileTransferOffer
import dev.deskbridge.protocol.proto.StreamKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel as CoroutineChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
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
    val desktopStreamActive: Boolean = false,
    val webcamActive: Boolean = false,
    val webcamFramesSent: Int = 0,
    val cameraFront: Boolean = false,
    val micActive: Boolean = false,
    val sensorsActive: Boolean = false,
    val pendingAuth: PendingBiometricRequest? = null,
    val status: String = "Disconnected — scan PC QR code or tap a discovered PC.",
)

/**
 * Shared session coordinator keeping networking, Camera2, AudioRecord, sensors, and file I/O
 * off the main thread with bounded queues, full-duplex control reading, and heartbeat detection.
 */
object BridgeSessionManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(SessionUiState())
    val state: StateFlow<SessionUiState> = _state.asStateFlow()

    private val cachedIdentity: DeviceIdentity by lazy { DeviceIdentity.generate() }
    private val deviceId: String = "android-${UUID.randomUUID().toString().take(8)}"

    @Volatile
    private var client: BridgeClient? = null
    @Volatile
    private var lastActivityMs: Long = 0L

    private var connectJob: Job? = null
    private var readerJob: Job? = null
    private var heartbeatJob: Job? = null
    private var videoSenderJob: Job? = null
    private var audioSenderJob: Job? = null
    private var udpSenderJob: Job? = null

    private var appContext: Context? = null
    @Volatile
    private var lastClipboardText: String? = null
    private var videoQueue = CoroutineChannel<ByteArray>(capacity = 32, onBufferOverflow = BufferOverflow.SUSPEND)
    @Volatile
    private var videoAwaitingKeyframe = false
    private var audioQueue = CoroutineChannel<Pair<Int, ByteArray>>(capacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    @Volatile
    private var pcAudioEnabled: Boolean = true
    private var pcAudioTrack: AudioTrack? = null
    private var pcAudioRate: Int = 0
    private var pcAudioChannels: Int = 0
    private val udpQueueLock = Any()
    private val udpPending = ArrayDeque<Pair<Channel, InputPacket>>()
    private var udpSignal = CoroutineChannel<Unit>(capacity = CoroutineChannel.CONFLATED)

    @Volatile
    private var pendingFileAck: CompletableDeferred<FileTransferAck>? = null
    @Volatile
    private var pendingFileComplete: CompletableDeferred<FileTransferComplete>? = null

    private class IncomingFileState(
        val transferId: String,
        val safeName: String,
        val expectedSize: Long,
        val expectedSha256: ByteArray,
        val mimeType: String,
        val tempFile: File,
        val output: FileOutputStream,
        val hasher: MessageDigest = MessageDigest.getInstance("SHA-256"),
        var receivedBytes: Long = 0L,
    )

    @Volatile
    private var incomingFile: IncomingFileState? = null

    @Volatile
    var desktopVideoListener: ((ByteArray) -> Unit)? = null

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
        context: Context? = null,
        expectedSpki: ByteArray? = null,
    ) {
        if (context != null) appContext = context.applicationContext
        val cleanHost = host.trim()
        val cleanToken = pairingToken.trim()
        connectJob?.cancel()
        _state.value = _state.value.copy(
            connecting = true,
            status = "Pairing with $cleanHost...",
        )
        connectJob = scope.launch {
            val startedAt = System.currentTimeMillis()
            var newClient: BridgeClient? = null
            runCatching {
                disconnectInternal()
                newClient = BridgeClient(
                    deviceId = deviceId,
                    deviceName = deviceName,
                    identity = cachedIdentity,
                )
                val paired = newClient!!.connectAndPair(
                    host = cleanHost,
                    controlPort = controlPort,
                    udpPort = udpPort,
                    pairingToken = cleanToken,
                    timeoutMs = 5_000,
                    connectTimeoutMs = 5_000,
                    readTimeoutAfterPairMs = 0,
                )
                if (expectedSpki != null && !paired.hostIdentitySpki.contentEquals(expectedSpki)) {
                    throw SecurityException("PC identity key changed! Forget this PC and scan QR again.")
                }
                appContext?.let { ctx ->
                    TrustedPeerStore.save(
                        context = ctx,
                        deviceId = paired.hostDeviceId,
                        hostName = paired.hostDeviceName,
                        spkiDer = paired.hostIdentitySpki,
                        lastIp = cleanHost,
                        controlPort = controlPort,
                        udpPort = udpPort,
                        token = cleanToken,
                    )
                }
                val elapsedMs = System.currentTimeMillis() - startedAt
                client = newClient
                lastActivityMs = System.currentTimeMillis()
                startSessionWorkers(newClient!!)
                _state.value = SessionUiState(
                    connected = true,
                    hostName = paired.hostDeviceName,
                    sasCode = paired.sasCode,
                    cameraFront = _state.value.cameraFront,
                    status = "Paired with ${paired.hostDeviceName} (Verify ${paired.sasCode} · ${elapsedMs}ms)",
                )
            }.onFailure { err ->
                runCatching { newClient?.close() }
                disconnectInternal()
                if (err is kotlinx.coroutines.CancellationException) return@onFailure
                val msg = "Connection failed: ${err.message ?: err::class.java.simpleName}"
                CrashLogStore.recordError("Pairing", msg, err)
                _state.value = SessionUiState(
                    connected = false,
                    cameraFront = _state.value.cameraFront,
                    status = msg,
                )
            }
        }
    }

    fun cancelConnect() {
        connectJob?.cancel()
        connectJob = null
        scope.launch {
            disconnectInternal()
            _state.value = SessionUiState(
                cameraFront = _state.value.cameraFront,
                status = "Pairing cancelled.",
            )
        }
    }

    fun disconnect() {
        connectJob?.cancel()
        connectJob = null
        scope.launch {
            disconnectInternal()
            _state.value = SessionUiState(
                cameraFront = _state.value.cameraFront,
                status = "Disconnected",
            )
        }
    }

    private fun handleRemoteDisconnect(reason: String) {
        if (client == null && !_state.value.connected) return
        disconnectInternal()
        CrashLogStore.recordError("Session", reason)
        _state.value = SessionUiState(
            connected = false,
            cameraFront = _state.value.cameraFront,
            status = "$reason — tap to reconnect",
        )
    }

    private fun disconnectInternal() {
        readerJob?.cancel()
        readerJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        videoSenderJob?.cancel()
        videoSenderJob = null
        audioSenderJob?.cancel()
        audioSenderJob = null
        udpSenderJob?.cancel()
        udpSenderJob = null
        pendingFileAck?.cancel()
        pendingFileAck = null
        pendingFileComplete?.cancel()
        pendingFileComplete = null
        abortIncomingFile()

        stopWebcam()
        stopMic()
        stopSensors()
        releasePcAudioTrack()
        runCatching { client?.close() }
        client = null
    }

    private fun startSessionWorkers(active: BridgeClient) {
        videoQueue = CoroutineChannel(capacity = 32, onBufferOverflow = BufferOverflow.SUSPEND)
        videoAwaitingKeyframe = false
        audioQueue = CoroutineChannel(capacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        synchronized(udpQueueLock) { udpPending.clear() }
        udpSignal = CoroutineChannel(capacity = CoroutineChannel.CONFLATED)

        videoSenderJob = scope.launch {
            for (payload in videoQueue) {
                if (client !== active) break
                val seq = videoSeq.getAndIncrement().toUInt()
                try {
                    active.sendRawTcpFrame(Channel.VIDEO, 1, seq, payload)
                } catch (err: Throwable) {
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    handleRemoteDisconnect("Video send failed: ${err.message}")
                    break
                }
            }
        }

        audioSenderJob = scope.launch {
            for ((streamId, payload) in audioQueue) {
                if (client !== active) break
                val seq = audioSeq.getAndIncrement().toUInt()
                try {
                    active.sendRawTcpFrame(Channel.AUDIO, streamId, seq, payload)
                } catch (err: Throwable) {
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    handleRemoteDisconnect("Audio send failed: ${err.message}")
                    break
                }
            }
        }

        udpSenderJob = scope.launch {
            for (@Suppress("UNUSED_VARIABLE") signal in udpSignal) {
                while (client === active) {
                    val next = synchronized(udpQueueLock) { udpPending.removeFirstOrNull() } ?: break
                    val (channel, pkt) = next
                    val seq = if (channel == Channel.SENSORS) {
                        sensorSeq.getAndIncrement().toUInt()
                    } else {
                        inputSeq.getAndIncrement().toUInt()
                    }
                    runCatching { active.sendInputUdp(channel, seq, pkt) }
                }
            }
        }

        readerJob = scope.launch {
            runCatching {
                while (isActive && client === active) {
                    val wireFrame = active.readWireFrame()
                    lastActivityMs = System.currentTimeMillis()
                    if (wireFrame.header.channel == Channel.VIDEO) {
                        desktopVideoListener?.invoke(wireFrame.payload)
                        continue
                    }
                    if (wireFrame.header.channel == Channel.AUDIO) {
                        handleIncomingPcAudio(wireFrame.payload)
                        continue
                    }
                    if (wireFrame.header.channel == Channel.DATA) {
                        handleIncomingFileChunk(active, wireFrame.payload)
                        continue
                    }
                    if (wireFrame.header.channel != Channel.CONTROL) continue
                    val env = ControlEnvelope.ADAPTER.decode(wireFrame.payload)
                    val pingTs = env.command?.ping_timestamp_us
                    if (pingTs != null && pingTs != 0L) {
                        runCatching { active.sendPong(pingTs) }
                        continue
                    }
                    env.file_offer?.let { offer ->
                        handleIncomingFileOffer(active, offer)
                    }
                    env.file_ack?.let { ack ->
                        pendingFileAck?.complete(ack)
                    }
                    env.file_complete?.let { done ->
                        pendingFileComplete?.complete(done)
                    }
                    env.auth_request?.let { req ->
                        _state.value = _state.value.copy(
                            pendingAuth = PendingBiometricRequest(
                                requestId = req.request_id,
                                actionLabel = req.action_label.ifBlank { "Approve PC action" },
                                challenge = req.challenge.toByteArray(),
                            ),
                            status = "PC requested screen-lock approval.",
                        )
                    }
                    env.clipboard?.let { clip ->
                        val text = clip.data_.utf8()
                        if (text.isNotEmpty() && text != lastClipboardText) {
                            lastClipboardText = text
                            val ctx = appContext
                            if (ctx != null) {
                                scope.launch(Dispatchers.Main) {
                                    runCatching {
                                        val mgr = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        mgr.setPrimaryClip(ClipData.newPlainText("MobiDock", text))
                                    }
                                }
                            }
                            _state.value = _state.value.copy(
                                status = "Clipboard synced from PC (${text.length} chars)",
                            )
                        }
                    }
                    env.remote_input?.let { cmd ->
                        RemoteControlBridge.remoteInputHandler?.invoke(cmd)
                    }
                    env.notification_action?.let { action ->
                        RemoteControlBridge.notificationActionHandler?.invoke(action)
                    }
                }
            }.onFailure { err ->
                if (client === active) {
                    handleRemoteDisconnect("PC disconnected (${err.message ?: "closed"})")
                }
            }
        }

        heartbeatJob = scope.launch {
            while (isActive && client === active) {
                delay(4_000L)
                val idleMs = System.currentTimeMillis() - lastActivityMs
                if (idleMs > 15_000L) {
                    handleRemoteDisconnect("PC connection timed out")
                    break
                }
                if (idleMs >= 5_000L) {
                    try {
                        active.sendPing()
                    } catch (err: Throwable) {
                        if (err is kotlinx.coroutines.CancellationException) throw err
                        handleRemoteDisconnect("PC connection lost (${err.message})")
                        break
                    }
                }
            }
        }
    }

    fun setCameraFront(front: Boolean) {
        _state.value = _state.value.copy(cameraFront = front)
    }

    fun requestDesktopStream(
        enabled: Boolean,
        width: Int = 1280,
        height: Int = 720,
        fps: Int = 30,
        bitrateBps: Int = 3_000_000,
    ) {
        val active = client ?: run {
            _state.value = _state.value.copy(
                desktopStreamActive = false,
                status = "Connect to your PC before starting PC Screen view.",
            )
            return
        }
        _state.value = _state.value.copy(
            desktopStreamActive = enabled,
            status = if (enabled) "Requesting PC screen..." else "PC screen stopped",
        )
        scope.launch {
            runCatching {
                if (enabled) {
                    active.sendStartStream(
                        kind = StreamKind.STREAM_KIND_PC_DESKTOP,
                        width = width,
                        height = height,
                        fps = fps,
                        bitrateBps = bitrateBps,
                        codec = "h264",
                    )
                } else {
                    active.sendStopStream(StreamKind.STREAM_KIND_PC_DESKTOP)
                }
            }.onFailure { err ->
                CrashLogStore.recordError("DesktopView", "Stream request failed: ${err.message}", err)
                _state.value = _state.value.copy(
                    desktopStreamActive = false,
                    status = "PC screen request failed: ${err.message}",
                )
            }
        }
    }

    fun reportScreenShareState(active: Boolean, message: String) {
        _state.value = _state.value.copy(
            screenShareActive = active,
            screenFramesSent = if (active) _state.value.screenFramesSent else 0,
            status = message,
        )
    }

    fun reportScreenShareFrames(count: Int, width: Int, height: Int, codecLabel: String = "H.264") {
        _state.value = _state.value.copy(
            screenShareActive = true,
            screenFramesSent = count,
            status = "Sharing $codecLabel (${width}x${height} · $count frames)",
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

    fun queueLocalBiometricTest(actionLabel: String = "Verify your identity on MobiDock") {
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
        if (active == null || pending.requestId.startsWith("local-")) {
            _state.value = _state.value.copy(
                status = if (approved) "Screen lock verified." else "Verification cancelled: $errorMessage",
            )
            return
        }
        scope.launch {
            runCatching {
                val sig = if (approved) active.signWithIdentity(pending.challenge) else ByteArray(0)
                active.sendBiometricAuthResponse(pending.requestId, approved, sig, errorMessage)
                _state.value = _state.value.copy(
                    status = if (approved) "Approved PC action." else "Denied PC action.",
                )
            }.onFailure { err ->
                CrashLogStore.recordError("ScreenLock", "Approval send error: ${err.message}", err)
                _state.value = _state.value.copy(status = "Approval send error: ${err.message}")
            }
        }
    }

    fun sendVideoFrame(payload: ByteArray) {
        if (client == null) return
        // Apply GOP-safe queueing only to H.264 (codec id 1); JPEG frames are independent.
        val isH264 = payload.size > 1 && payload[0].toInt() == 1
        if (isH264) {
            val isKeyframe = payload[1].toInt() == 1
            if (videoAwaitingKeyframe) {
                if (!isKeyframe) return
                videoAwaitingKeyframe = false
            }
            val sent = videoQueue.trySend(payload)
            if (sent.isFailure && !isKeyframe) {
                videoAwaitingKeyframe = true
            }
        } else {
            videoAwaitingKeyframe = false
            videoQueue.trySend(payload)
        }
    }

    fun requestPcAudioStream(enabled: Boolean) {
        pcAudioEnabled = enabled
        if (!enabled) {
            releasePcAudioTrack()
        }
        val active = client ?: return
        scope.launch {
            runCatching {
                if (enabled) {
                    active.sendStartStream(
                        kind = StreamKind.STREAM_KIND_SYSTEM_AUDIO,
                        width = 0,
                        height = 0,
                        fps = 0,
                        bitrateBps = 0,
                        codec = "pcm16",
                    )
                } else {
                    active.sendStopStream(StreamKind.STREAM_KIND_SYSTEM_AUDIO)
                }
            }.onFailure { err ->
                CrashLogStore.recordError("PcAudio", "Audio stream request failed: ${err.message}", err)
            }
        }
    }

    private fun handleIncomingPcAudio(payload: ByteArray) {
        if (!pcAudioEnabled) return
        if (payload.size <= AudioFrameHeader.AUDIO_HEADER_LEN) return
        val hdr = runCatching { AudioFrameHeader.decode(payload) }.getOrNull() ?: return
        if (hdr.codec != AudioCodec.PCM16_LE) return
        val sr = hdr.sampleRateHz.coerceIn(8_000, 96_000)
        val ch = hdr.channels.coerceIn(1, 2)
        val track = ensurePcAudioTrack(sr, ch) ?: return
        val pcmLen = payload.size - AudioFrameHeader.AUDIO_HEADER_LEN
        runCatching {
            track.write(
                payload,
                AudioFrameHeader.AUDIO_HEADER_LEN,
                pcmLen,
                AudioTrack.WRITE_NON_BLOCKING,
            )
        }
    }

    private fun ensurePcAudioTrack(sampleRate: Int, channels: Int): AudioTrack? {
        val existing = pcAudioTrack
        if (existing != null && pcAudioRate == sampleRate && pcAudioChannels == channels) {
            return existing
        }
        releasePcAudioTrack()
        val chMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            chMask,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return null
        val created = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(chMask)
                        .build(),
                )
                .setBufferSizeInBytes((minBuf * 3).coerceAtLeast(3840 * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
                .apply { play() }
        }.onFailure { err ->
            CrashLogStore.recordError("PcAudio", "AudioTrack init failed: ${err.message}", err)
        }.getOrNull()
        pcAudioTrack = created
        pcAudioRate = sampleRate
        pcAudioChannels = channels
        return created
    }

    private fun releasePcAudioTrack() {
        val old = pcAudioTrack
        pcAudioTrack = null
        pcAudioRate = 0
        pcAudioChannels = 0
        runCatching { old?.pause() }
        runCatching { old?.flush() }
        runCatching { old?.release() }
    }

    private fun sendAudioFrame(payload: ByteArray) {
        if (client == null) return
        audioQueue.trySend(2 to payload)
    }

    fun sendSystemAudioFrame(payload: ByteArray) {
        if (client == null) return
        audioQueue.trySend(3 to payload)
    }

    private fun enqueueUdp(channel: Channel, packet: InputPacket) {
        synchronized(udpQueueLock) {
            val isMoveRel = packet.kind == InputPacketKind.MOUSE_MOVE_RELATIVE
            val isMoveAbs = packet.kind == InputPacketKind.MOUSE_MOVE_ABSOLUTE
            val isScroll = packet.kind == InputPacketKind.MOUSE_SCROLL
            val isSensor = packet.kind == InputPacketKind.SENSOR_SAMPLE
            val isTouchMove = packet.kind == InputPacketKind.TOUCH_CONTACT && packet.buttons == 2

            val tail = udpPending.lastOrNull()
            if (isMoveRel && tail != null && tail.first == channel &&
                tail.second.kind == InputPacketKind.MOUSE_MOVE_RELATIVE &&
                tail.second.buttons == packet.buttons
            ) {
                udpPending[udpPending.lastIndex] = channel to tail.second.copy(
                    x = tail.second.x + packet.x,
                    y = tail.second.y + packet.y,
                )
            } else if (isMoveAbs && tail != null && tail.first == channel &&
                tail.second.kind == InputPacketKind.MOUSE_MOVE_ABSOLUTE &&
                tail.second.buttons == packet.buttons
            ) {
                udpPending[udpPending.lastIndex] = channel to packet
            } else if (isScroll && tail != null && tail.first == channel &&
                tail.second.kind == InputPacketKind.MOUSE_SCROLL
            ) {
                udpPending[udpPending.lastIndex] = channel to tail.second.copy(
                    x = tail.second.x + packet.x,
                    y = tail.second.y + packet.y,
                )
            } else if (isSensor && tail != null && tail.first == channel &&
                tail.second.kind == InputPacketKind.SENSOR_SAMPLE
            ) {
                udpPending[udpPending.lastIndex] = channel to packet
            } else if (isTouchMove) {
                var replaced = false
                for (i in udpPending.lastIndex downTo maxOf(0, udpPending.size - 8)) {
                    val item = udpPending[i]
                    if (item.first == channel &&
                        item.second.kind == InputPacketKind.TOUCH_CONTACT &&
                        item.second.pointerId == packet.pointerId &&
                        item.second.buttons == 2
                    ) {
                        udpPending[i] = channel to packet
                        replaced = true
                        break
                    }
                }
                if (!replaced) {
                    if (udpPending.size >= 256) dropOldestCoalescableLocked()
                    udpPending.addLast(channel to packet)
                }
            } else {
                // Discrete events (buttons, keys, touch down/up) are never evicted by moves.
                if (udpPending.size >= 256) dropOldestCoalescableLocked()
                udpPending.addLast(channel to packet)
            }
        }
        udpSignal.trySend(Unit)
    }

    private fun dropOldestCoalescableLocked() {
        val idx = udpPending.indexOfFirst { (_, pkt) ->
            pkt.kind == InputPacketKind.MOUSE_MOVE_RELATIVE ||
                pkt.kind == InputPacketKind.MOUSE_MOVE_ABSOLUTE ||
                pkt.kind == InputPacketKind.MOUSE_SCROLL ||
                pkt.kind == InputPacketKind.SENSOR_SAMPLE ||
                (pkt.kind == InputPacketKind.TOUCH_CONTACT && pkt.buttons == 2)
        }
        if (idx >= 0) {
            udpPending.removeAt(idx)
        }
    }

    private fun sendSensorSample(packet: InputPacket) {
        if (client == null) return
        enqueueUdp(Channel.SENSORS, packet)
    }

    fun sendInput(packet: InputPacket) {
        if (client == null) return
        enqueueUdp(Channel.INPUT, packet)
    }

    fun tapKey(vkCode: UInt) {
        sendInput(InputPacket(kind = InputPacketKind.KEY_ACTION, buttons = 1, code = vkCode))
        sendInput(InputPacket(kind = InputPacketKind.KEY_ACTION, buttons = 0, code = vkCode))
    }

    fun tapChar(ch: Char) {
        val code = ch.code.toUInt()
        sendInput(InputPacket(kind = InputPacketKind.KEY_UNICODE, buttons = 1, code = code))
        sendInput(InputPacket(kind = InputPacketKind.KEY_UNICODE, buttons = 0, code = code))
    }

    fun sendClipboard(text: String) {
        val active = client ?: run {
            _state.value = _state.value.copy(status = "Connect to your PC before sending clipboard.")
            return
        }
        lastClipboardText = text
        val seq = clipboardSeq.getAndIncrement()
        scope.launch {
            runCatching {
                active.sendClipboardText(text, seq)
                _state.value = _state.value.copy(status = "Clipboard sent (${text.length} chars)")
            }.onFailure { err ->
                CrashLogStore.recordError("Clipboard", "Clipboard send failed: ${err.message}", err)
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
                _state.value = _state.value.copy(status = "Preparing $fileName...")

                // Pass 1: stream SHA-256 + exact byte length without loading the whole file into RAM.
                val md = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(32 * 1024)
                var totalSize = 0L
                resolver.openInputStream(uri)?.use { input ->
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        md.update(buf, 0, read)
                        totalSize += read.toLong()
                    }
                } ?: error("Unable to read selected file")
                check(totalSize > 0L) { "Selected file is empty (0 bytes)." }
                val digest = md.digest()

                val ackDeferred = CompletableDeferred<FileTransferAck>()
                val doneDeferred = CompletableDeferred<FileTransferComplete>()
                pendingFileAck = ackDeferred
                pendingFileComplete = doneDeferred

                val transferId = UUID.randomUUID().toString()
                active.sendFileOffer(transferId, fileName, totalSize, digest, mime)
                val ack = withTimeout(10_000L) { ackDeferred.await() }
                check(ack.accepted && ack.transfer_id == transferId) {
                    "PC rejected file: ${ack.reason}"
                }

                // Pass 2: stream 32 KiB chunks directly from InputStream.
                _state.value = _state.value.copy(status = "Sending $fileName ($totalSize bytes)...")
                var chunkSeq = 1u
                resolver.openInputStream(uri)?.use { input ->
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        val chunk = if (read == buf.size) buf.copyOf() else buf.copyOf(read)
                        active.sendRawTcpFrame(Channel.DATA, 1, chunkSeq, chunk)
                        chunkSeq += 1u
                    }
                } ?: error("Unable to re-open selected file")

                val result = withTimeout(15_000L) { doneDeferred.await() }
                check(result.verified) { "PC SHA-256 check failed" }
                _state.value = _state.value.copy(
                    status = "Sent $fileName (${result.bytes_received} bytes)",
                )
            }.onFailure { err ->
                val msg = "File send failed: ${err.message ?: err::class.java.simpleName}"
                CrashLogStore.recordError("FileSend", msg, err)
                _state.value = _state.value.copy(status = msg)
            }.also {
                pendingFileAck = null
                pendingFileComplete = null
            }
        }
    }

    private fun sanitizeFileName(raw: String): String {
        val leaf = raw.replace('\\', '/').substringAfterLast('/')
        val cleaned = leaf.map { ch ->
            when (ch) {
                '<', '>', ':', '"', '/', '\\', '|', '?', '*', '\u0000' -> '_'
                else -> ch
            }
        }.joinToString("").trim().trim('.')
        return cleaned.ifBlank { "shared_file.bin" }
    }

    private fun abortIncomingFile() {
        val prev = incomingFile ?: return
        incomingFile = null
        runCatching { prev.output.close() }
        runCatching { prev.tempFile.delete() }
    }

    private fun handleIncomingFileOffer(active: BridgeClient, offer: FileTransferOffer) {
        val ctx = appContext
        if (ctx == null) {
            runCatching { active.sendFileAck(offer.transfer_id, false, "app context unavailable") }
            return
        }
        abortIncomingFile()
        runCatching {
            val safeName = sanitizeFileName(offer.file_name)
            val temp = File(ctx.cacheDir, "mobidock_in_${System.currentTimeMillis()}.part")
            val fos = FileOutputStream(temp)
            incomingFile = IncomingFileState(
                transferId = offer.transfer_id,
                safeName = safeName,
                expectedSize = offer.file_size,
                expectedSha256 = offer.sha256.toByteArray(),
                mimeType = offer.mime_type.ifBlank { "application/octet-stream" },
                tempFile = temp,
                output = fos,
            )
            active.sendFileAck(offer.transfer_id, true, "ok")
            _state.value = _state.value.copy(status = "Receiving $safeName from PC...")
        }.onFailure { err ->
            abortIncomingFile()
            CrashLogStore.recordError("FileReceive", "Offer error: ${err.message}", err)
            runCatching { active.sendFileAck(offer.transfer_id, false, err.message ?: "error") }
        }
    }

    private fun handleIncomingFileChunk(active: BridgeClient, chunk: ByteArray) {
        val inc = incomingFile ?: return
        runCatching {
            inc.output.write(chunk)
            inc.hasher.update(chunk)
            inc.receivedBytes += chunk.size.toLong()
            if (inc.receivedBytes >= inc.expectedSize) {
                incomingFile = null
                inc.output.flush()
                inc.output.close()
                val digest = inc.hasher.finalizeDigestCompat()
                val verified = inc.receivedBytes == inc.expectedSize &&
                    digest.contentEquals(inc.expectedSha256)
                if (verified) {
                    val savedLabel = persistReceivedFile(inc.tempFile, inc.safeName, inc.mimeType)
                    _state.value = _state.value.copy(
                        status = "Saved ${inc.safeName} ($savedLabel)",
                    )
                } else {
                    _state.value = _state.value.copy(
                        status = "File verification failed for ${inc.safeName}",
                    )
                }
                runCatching { inc.tempFile.delete() }
                active.sendFileComplete(inc.transferId, verified, inc.receivedBytes, digest)
            }
        }.onFailure { err ->
            abortIncomingFile()
            CrashLogStore.recordError("FileReceive", "Receive error: ${err.message}", err)
            _state.value = _state.value.copy(status = "File receive failed: ${err.message}")
            runCatching {
                active.sendFileComplete(inc.transferId, false, inc.receivedBytes, ByteArray(0))
            }
        }
    }

    private fun MessageDigest.finalizeDigestCompat(): ByteArray = this.digest()

    private fun persistReceivedFile(temp: File, safeName: String, mimeType: String): String {
        val ctx = appContext ?: return "cache"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = ctx.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/MobiDock")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                resolver.openOutputStream(uri)?.use { out ->
                    temp.inputStream().use { input -> input.copyTo(out) }
                }
                val doneValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, doneValues, null, null)
                return "Downloads/MobiDock"
            }
        }
        val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "MobiDock")
        dir.mkdirs()
        val dest = File(dir, safeName)
        temp.inputStream().use { input ->
            FileOutputStream(dest).use { out -> input.copyTo(out) }
        }
        return dest.parent ?: "Downloads/MobiDock"
    }

    private fun resolveFileName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return@runCatching cursor.getString(idx)
                }
                null
            } ?: uri.lastPathSegment
    }.getOrNull() ?: uri.lastPathSegment
}
