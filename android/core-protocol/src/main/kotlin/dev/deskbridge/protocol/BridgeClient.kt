package dev.deskbridge.protocol

import dev.deskbridge.protocol.proto.BiometricAuthResponse
import dev.deskbridge.protocol.proto.Capabilities
import dev.deskbridge.protocol.proto.ClipboardSync
import dev.deskbridge.protocol.proto.ControlCommand
import dev.deskbridge.protocol.proto.ControlEnvelope
import dev.deskbridge.protocol.proto.DeviceHello
import dev.deskbridge.protocol.proto.DevicePlatform
import dev.deskbridge.protocol.proto.FileTransferAck
import dev.deskbridge.protocol.proto.FileTransferComplete
import dev.deskbridge.protocol.proto.FileTransferOffer
import dev.deskbridge.protocol.proto.NotificationEvent
import dev.deskbridge.protocol.proto.PairConfirm
import dev.deskbridge.protocol.proto.PairRequest
import dev.deskbridge.protocol.proto.StreamConfig
import dev.deskbridge.protocol.proto.StreamKind
import okio.ByteString.Companion.toByteString
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

private val UDP_AAD = "deskbridge-udp".toByteArray(Charsets.UTF_8)

data class PairedHostSession(
    val hostDeviceId: String,
    val hostDeviceName: String,
    val hostIdentitySpki: ByteArray,
    val sasCode: String,
)

/**
 * Reusable pure-Kotlin DeskBridge client (works identically on JDK 21 and Android API 26+).
 */
class BridgeClient(
    private val deviceId: String,
    private val deviceName: String,
    private val identity: DeviceIdentity = DeviceIdentity.generate(),
) : Closeable {
    @Volatile
    private var tcpSocket: Socket? = null
    private var tcpIn: InputStream? = null
    private var tcpOut: OutputStream? = null
    @Volatile
    private var udpSocket: DatagramSocket? = null
    private var hostAddr: InetAddress? = null
    private var hostUdpPort: Int = 0
    private var udpCipher: UdpCipherSession? = null
    private var controlSeq: UInt = 1u
    private val tcpWriteLock = Any()
    private val udpWriteLock = Any()

    fun connectAndPair(
        host: String,
        controlPort: Int,
        udpPort: Int,
        pairingToken: String,
        timeoutMs: Int = 5_000,
        connectTimeoutMs: Int = timeoutMs,
        readTimeoutAfterPairMs: Int = timeoutMs,
    ): PairedHostSession {
        val targetAddr = InetAddress.getByName(host)
        val socket = Socket()
        tcpSocket = socket
        socket.tcpNoDelay = true
        socket.keepAlive = true
        socket.connect(InetSocketAddress(targetAddr, controlPort), connectTimeoutMs)
        socket.soTimeout = timeoutMs
        tcpIn = socket.getInputStream()
        tcpOut = socket.getOutputStream()
        hostAddr = targetAddr
        hostUdpPort = udpPort
        udpSocket = DatagramSocket()

        val eph = EphemeralExchange()
        val clientEphPub = eph.publicBytes()

        val req = ControlEnvelope(
            pair_request = PairRequest(
                client_hello = DeviceHello(
                    device_id = deviceId,
                    device_name = deviceName,
                    platform = DevicePlatform.DEVICE_PLATFORM_ANDROID,
                    protocol_version = 1,
                    identity_pub_key_spki = identity.publicKeySpkiDer().toByteString(),
                    ephemeral_pub_key = clientEphPub.toByteString(),
                    capabilities = Capabilities(
                        webcam_stream = true,
                        mic_stream = true,
                        touchpad_source = true,
                        clipboard_sync = true,
                        file_transfer = true,
                        notifications = true,
                        sensors = true,
                        biometric_auth = true,
                    ),
                ),
                pairing_token = pairingToken,
            ),
        )
        sendControl(req)

        val challengeEnv = readControl()
        challengeEnv.pair_result?.let {
            if (!it.paired) throw SecurityException("Pairing rejected by host: ${it.reason}")
        }
        val challenge = challengeEnv.pair_challenge
            ?: throw IllegalStateException("Expected PairChallenge, got $challengeEnv")
        val hostHello = challenge.host_hello
            ?: throw IllegalStateException("PairChallenge missing host_hello")

        val hostEphPub = hostHello.ephemeral_pub_key.toByteArray()
        val nonce = challenge.challenge_nonce.toByteArray()
        val (cipher, sas) = eph.deriveSession(hostEphPub, nonce, SessionRole.CLIENT)
        check(sas == challenge.sas_code) { "SAS mismatch: local=$sas remote=${challenge.sas_code}" }

        val digest = transcriptHash(listOf(clientEphPub, hostEphPub, nonce))
        val hostSigOk = DeviceIdentity.verifySpki(
            hostHello.identity_pub_key_spki.toByteArray(),
            digest,
            challenge.host_signature.toByteArray(),
        )
        if (!hostSigOk) {
            throw SecurityException("Host ECDSA signature verification failed")
        }

        val confirm = ControlEnvelope(
            pair_confirm = PairConfirm(
                signature = identity.sign(digest).toByteString(),
                accepted = true,
            ),
        )
        sendControl(confirm)

        val resultEnv = readControl()
        val result = resultEnv.pair_result
            ?: throw IllegalStateException("Expected PairResult, got $resultEnv")
        if (!result.paired) {
            throw SecurityException("Host rejected pairing confirmation: ${result.reason}")
        }

        udpCipher = cipher
        socket.soTimeout = readTimeoutAfterPairMs
        return PairedHostSession(
            hostDeviceId = hostHello.device_id,
            hostDeviceName = hostHello.device_name,
            hostIdentitySpki = hostHello.identity_pub_key_spki.toByteArray(),
            sasCode = sas,
        )
    }

    /** Sends a PingTimestampUs control command and returns measured RTT in microseconds. */
    fun pingRttMicros(): Long {
        val sentUs = System.nanoTime() / 1_000L
        sendControl(ControlEnvelope(command = ControlCommand(ping_timestamp_us = sentUs)))
        val reply = readControl()
        val echoed = reply.command?.pong_timestamp_us
            ?: throw IllegalStateException("Expected pong_timestamp_us, got $reply")
        check(echoed == sentUs) { "Pong timestamp mismatch: sent=$sentUs echoed=$echoed" }
        return (System.nanoTime() / 1_000L) - sentUs
    }

    fun sendPing(timestampUs: Long = System.nanoTime() / 1_000L) {
        sendControl(ControlEnvelope(command = ControlCommand(ping_timestamp_us = timestampUs)))
    }

    fun sendPong(timestampUs: Long) {
        sendControl(ControlEnvelope(command = ControlCommand(pong_timestamp_us = timestampUs)))
    }

    fun sendFileOffer(
        transferId: String,
        fileName: String,
        fileSize: Long,
        sha256: ByteArray,
        mimeType: String = "application/octet-stream",
    ) {
        sendControl(
            ControlEnvelope(
                file_offer = FileTransferOffer(
                    transfer_id = transferId,
                    file_name = fileName,
                    file_size = fileSize,
                    mime_type = mimeType,
                    sha256 = sha256.toByteString(),
                ),
            ),
        )
    }

    fun sendFileAck(
        transferId: String,
        accepted: Boolean,
        reason: String = "ok",
    ) {
        sendControl(
            ControlEnvelope(
                file_ack = FileTransferAck(
                    transfer_id = transferId,
                    accepted = accepted,
                    resume_offset = 0L,
                    reason = reason,
                ),
            ),
        )
    }

    fun sendFileComplete(
        transferId: String,
        verified: Boolean,
        bytesReceived: Long,
        sha256: ByteArray,
    ) {
        sendControl(
            ControlEnvelope(
                file_complete = FileTransferComplete(
                    transfer_id = transferId,
                    verified = verified,
                    bytes_received = bytesReceived,
                    sha256 = sha256.toByteString(),
                ),
            ),
        )
    }

    fun sendClipboardText(text: String, seq: Long) {
        sendControl(
            ControlEnvelope(
                clipboard = ClipboardSync(
                    mime_type = "text/plain",
                    data_ = text.toByteArray(Charsets.UTF_8).toByteString(),
                    sequence = seq,
                    source_device_id = deviceId,
                ),
            ),
        )
    }

    fun signWithIdentity(message: ByteArray): ByteArray = identity.sign(message)

    fun sendBiometricAuthResponse(
        requestId: String,
        approved: Boolean,
        signature: ByteArray = ByteArray(0),
        errorMessage: String = "",
    ) {
        sendControl(
            ControlEnvelope(
                auth_response = BiometricAuthResponse(
                    request_id = requestId,
                    approved = approved,
                    signature = signature.toByteString(),
                    error_message = errorMessage,
                ),
            ),
        )
    }

    fun readControlEnvelope(): ControlEnvelope = readControl()

    fun readWireFrame(): WireFrame {
        val input = checkNotNull(tcpIn) { "Not connected" }
        return WireFrame.readFrom(input)
    }

    fun sendStartStream(
        kind: StreamKind,
        width: Int,
        height: Int,
        fps: Int,
        bitrateBps: Int,
        codec: String = "h264",
    ) {
        sendControl(
            ControlEnvelope(
                command = ControlCommand(
                    start_stream = StreamConfig(
                        kind = kind,
                        width = width,
                        height = height,
                        fps = fps,
                        bitrate_bps = bitrateBps,
                        codec = codec,
                    ),
                ),
            ),
        )
    }

    fun sendStopStream(kind: StreamKind) {
        sendControl(ControlEnvelope(command = ControlCommand(stop_stream = kind)))
    }

    fun sendNotificationEvent(
        notificationId: String,
        packageName: String,
        appName: String,
        title: String,
        body: String,
        postedAtMs: Long,
        dismissed: Boolean = false,
        actions: List<String> = emptyList(),
    ) {
        sendControl(
            ControlEnvelope(
                notification = NotificationEvent(
                    notification_id = notificationId,
                    package_name = packageName,
                    app_name = appName,
                    title = title,
                    body = body,
                    posted_at_ms = postedAtMs,
                    dismissed = dismissed,
                    actions = actions,
                ),
            ),
        )
    }

    /** Encrypts and sends a compact 24-byte InputPacket over UDP; returns raw datagram bytes for replay testing. */
    fun sendInputUdp(channel: Channel, seq: UInt, packet: InputPacket): ByteArray {
        val cipher = checkNotNull(udpCipher) { "Not paired yet" }
        val inner = WireFrame.of(channel, 0, seq, packet.encode()).encode()
        val sealed = cipher.seal(UDP_AAD, inner)
        sendRawUdpDatagram(sealed)
        return sealed
    }

    fun sendRawUdpDatagram(datagram: ByteArray) {
        synchronized(udpWriteLock) {
            val sock = checkNotNull(udpSocket) { "UDP socket not initialized" }
            val addr = checkNotNull(hostAddr) { "Host address not set" }
            sock.send(DatagramPacket(datagram, datagram.size, addr, hostUdpPort))
        }
    }

    fun sendRawTcpFrame(channel: Channel, streamId: Int, seq: UInt, payload: ByteArray) {
        synchronized(tcpWriteLock) {
            val out = checkNotNull(tcpOut) { "Not connected" }
            out.write(WireFrame.of(channel, streamId, seq, payload).encode())
            out.flush()
        }
    }

    fun sendFile(
        transferId: String,
        fileName: String,
        data: ByteArray,
        mimeType: String = "application/octet-stream",
        chunkSize: Int = 32 * 1024,
    ): FileTransferComplete {
        val expectedSha = sha256Digest(data)
        sendControl(
            ControlEnvelope(
                file_offer = FileTransferOffer(
                    transfer_id = transferId,
                    file_name = fileName,
                    file_size = data.size.toLong(),
                    mime_type = mimeType,
                    sha256 = expectedSha.toByteString(),
                ),
            ),
        )
        val ackEnv = readControl()
        val ack = ackEnv.file_ack ?: throw IllegalStateException("Expected FileTransferAck, got $ackEnv")
        check(ack.accepted && ack.transfer_id == transferId) { "File transfer rejected: ${ack.reason}" }

        var offset = 0
        var chunkSeq = 1u
        while (offset < data.size) {
            val end = minOf(offset + chunkSize, data.size)
            sendRawTcpFrame(Channel.DATA, 1, chunkSeq, data.copyOfRange(offset, end))
            offset = end
            chunkSeq += 1u
        }

        val doneEnv = readControl()
        val done = doneEnv.file_complete
            ?: throw IllegalStateException("Expected FileTransferComplete, got $doneEnv")
        check(done.verified) { "Host SHA-256 verification failed for $transferId" }
        check(done.bytes_received == data.size.toLong()) { "Byte count mismatch: ${done.bytes_received} != ${data.size}" }
        check(done.sha256.toByteArray().contentEquals(expectedSha)) { "Returned SHA-256 mismatch" }
        return done
    }

    private fun sendControl(envelope: ControlEnvelope) {
        synchronized(tcpWriteLock) {
            val bytes = ControlEnvelope.ADAPTER.encode(envelope)
            sendRawTcpFrame(Channel.CONTROL, 0, controlSeq, bytes)
            controlSeq += 1u
        }
    }

    private fun readControl(): ControlEnvelope {
        val input = checkNotNull(tcpIn) { "Not connected" }
        val frame = WireFrame.readFrom(input)
        check(frame.header.channel == Channel.CONTROL) {
            "Expected CONTROL frame, got ${frame.header.channel}"
        }
        return ControlEnvelope.ADAPTER.decode(frame.payload)
    }

    override fun close() {
        runCatching { udpSocket?.close() }
        runCatching { tcpSocket?.close() }
    }
}
