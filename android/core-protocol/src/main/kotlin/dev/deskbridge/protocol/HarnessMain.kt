package dev.deskbridge.protocol

import kotlin.random.Random

/**
 * Desktop JVM simulator acting as a virtual Android device to verify the full Phase 1
 * Rust <-> Kotlin wire protocol, mutual auth, encrypted UDP, replay guard, and file transfer.
 *
 * Args: --host 127.0.0.1 --control-port 47200 --udp-port 47201 --token 842910
 */
fun main(args: Array<String>) {
    val parsed = parseArgs(args)
    val host = parsed["--host"] ?: "127.0.0.1"
    val controlPort = parsed["--control-port"]?.toInt() ?: 47200
    val udpPort = parsed["--udp-port"]?.toInt() ?: 47201
    val token = parsed["--token"] ?: "842910"

    val peers = StaticPeerDiscovery(
        listOf(DiscoveredPeer("win-host", "Windows Desktop", host, controlPort, udpPort)),
    ).discoverPeers()
    val target = peers.first()

    BridgeClient(deviceId = "kotlin-harness-1", deviceName = "Kotlin JVM Phone Simulator").use { client ->
        val paired = client.connectAndPair(
            host = target.host,
            controlPort = target.controlPort,
            udpPort = target.udpPort,
            pairingToken = token,
        )
        println("PAIRED host=${paired.hostDeviceName} sas=${paired.sasCode}")

        val rttUs = client.pingRttMicros()
        println("PING_OK rtt_us=$rttUs")

        client.sendClipboardText("hello-from-kotlin-harness", 1L)
        client.sendNotificationEvent(
            notificationId = "notif-1",
            packageName = "dev.deskbridge.app",
            appName = "Messages",
            title = "Alex",
            body = "Phase 2 mirroring ready!",
            postedAtMs = System.currentTimeMillis(),
            actions = listOf("Reply", "Dismiss"),
        )
        println("NOTIF_SENT id=notif-1")

        // Send 10 encrypted UDP input + sensor packets, then intentionally replay the first packet.
        var firstDatagram: ByteArray? = null
        for (i in 1..10) {
            val isSensor = i == 10
            val channel = if (isSensor) Channel.SENSORS else Channel.INPUT
            val kind = if (isSensor) InputPacketKind.SENSOR_SAMPLE else InputPacketKind.MOUSE_MOVE_RELATIVE
            val pkt = InputPacket(kind = kind, x = i * 1.5f, y = -i * 0.75f, buttons = if (i == 5) 1 else 0)
            val sealed = client.sendInputUdp(channel, i.toUInt(), pkt)
            if (firstDatagram == null) firstDatagram = sealed
        }
        client.sendRawUdpDatagram(checkNotNull(firstDatagram))
        println("UDP_SENT valid=10 replayed=1")

        // Send synthetic H.264-style NALUs and Opus-style audio frames.
        val fakeNalu = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65) + ByteArray(251) { it.toByte() }
        repeat(3) { idx ->
            client.sendRawTcpFrame(Channel.VIDEO, 1, (idx + 1).toUInt(), fakeNalu)
        }
        val fakeOpus = ByteArray(80) { (it * 3).toByte() }
        repeat(4) { idx ->
            client.sendRawTcpFrame(Channel.AUDIO, 2, (idx + 1).toUInt(), fakeOpus)
        }
        println("MEDIA_SENT video=3 audio=4")

        // Send a 1 MiB synthetic file and verify host SHA-256 response.
        val fileBytes = Random(42).nextBytes(1024 * 1024)
        val result = client.sendFile(
            transferId = "harness-file-1",
            fileName = "../nested/synthetic-1mb.bin",
            data = fileBytes,
        )
        println("FILE_OK bytes=${result.bytes_received} verified=${result.verified}")

        // Small pause so the host drains the final UDP datagrams before TCP EOF closes the session.
        Thread.sleep(150)
    }
}

private fun parseArgs(args: Array<String>): Map<String, String> {
    val map = mutableMapOf<String, String>()
    var i = 0
    while (i + 1 < args.size) {
        if (args[i].startsWith("--")) {
            map[args[i]] = args[i + 1]
            i += 2
        } else {
            i += 1
        }
    }
    return map
}
