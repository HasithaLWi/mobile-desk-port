package dev.deskbridge.protocol

import dev.deskbridge.protocol.proto.ControlEnvelope
import dev.deskbridge.protocol.proto.DeviceHello
import dev.deskbridge.protocol.proto.DevicePlatform
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import javax.crypto.AEADBadTagException

class ProtocolTests {
    @Test
    fun `envelope header matches Rust canonical little-endian bytes`() {
        val frame = WireFrame.of(Channel.INPUT, 7, 42u, "hello-bridge".toByteArray())
        val encoded = frame.encode()

        assertEquals(EnvelopeHeader.ENVELOPE_HEADER_LEN + 12, encoded.size)
        assertEquals(0x42.toByte(), encoded[0])
        assertEquals(0x44.toByte(), encoded[1])
        assertEquals(0x01.toByte(), encoded[2])
        assertEquals(0x02.toByte(), encoded[3])

        val decoded = WireFrame.readFrom(ByteArrayInputStream(encoded))
        assertEquals(frame, decoded)
    }

    @Test
    fun `input packet roundtrips 24-byte layout`() {
        val pkt = InputPacket(
            kind = InputPacketKind.MOUSE_MOVE_RELATIVE,
            pointerId = 0,
            buttons = 1,
            x = 12.5f,
            y = -4.25f,
            code = 0x01020304u,
        )
        val encoded = pkt.encode()
        assertEquals(InputPacket.INPUT_PACKET_LEN, encoded.size)
        assertEquals(pkt, InputPacket.decode(encoded))
    }

    @Test
    fun `p256 ecdh sas and directional aes256gcm replay guard`() {
        val phoneId = DeviceIdentity.generate()
        val hostId = DeviceIdentity.generate()
        val hostEph = EphemeralExchange()
        val phoneEph = EphemeralExchange()
        val salt = "deskbridge-salt-32bytes-test-000".toByteArray()

        val (hostSession, hostSas) = hostEph.deriveSession(phoneEph.publicBytes(), salt, SessionRole.HOST)
        val (phoneSession, phoneSas) = phoneEph.deriveSession(hostEph.publicBytes(), salt, SessionRole.CLIENT)

        assertEquals(hostSas, phoneSas)
        assertEquals(6, hostSas.length)

        val digest = transcriptHash(listOf(phoneEph.publicBytes(), hostEph.publicBytes(), salt))
        val phoneSig = phoneId.sign(digest)
        val hostSig = hostId.sign(digest)
        assertTrue(DeviceIdentity.verifySpki(phoneId.publicKeySpkiDer(), digest, phoneSig))
        assertTrue(DeviceIdentity.verifySpki(hostId.publicKeySpkiDer(), digest, hostSig))

        val aad = "deskbridge-udp".toByteArray()
        val sealed = phoneSession.seal(aad, "dx=10,dy=-5".toByteArray())
        // Reflection back to sender must fail due to separate directional keys.
        assertThrows(AEADBadTagException::class.java) {
            phoneSession.open(aad, sealed)
        }
        val opened = hostSession.open(aad, sealed)
        assertArrayEquals("dx=10,dy=-5".toByteArray(), opened)

        assertThrows(SecurityException::class.java) {
            hostSession.open(aad, sealed)
        }
    }

    @Test
    fun `wire protobuf control envelope serializes cleanly`() {
        val env = ControlEnvelope(
            hello = DeviceHello(
                device_id = "android-test",
                device_name = "Kotlin JVM Harness",
                platform = DevicePlatform.DEVICE_PLATFORM_ANDROID,
                protocol_version = 1,
            )
        )
        val bytes = ControlEnvelope.ADAPTER.encode(env)
        val decoded = ControlEnvelope.ADAPTER.decode(bytes)
        assertEquals("android-test", decoded.hello?.device_id)
    }

    @Test
    fun `static peer discovery returns configured host`() {
        val disc = StaticPeerDiscovery(listOf(DiscoveredPeer("h1", "PC", "127.0.0.1", 47200, 47201)))
        assertEquals(1, disc.discoverPeers().size)
        assertEquals("_deskbridge._tcp.local.", MDNS_SERVICE_TYPE)
    }
}
