package dev.deskbridge.protocol

import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class Channel(val id: Byte) {
    CONTROL(0x01),
    INPUT(0x02),
    VIDEO(0x03),
    AUDIO(0x04),
    DATA(0x05),
    SENSORS(0x06);

    companion object {
        fun fromId(id: Byte): Channel =
            entries.firstOrNull { it.id == id }
                ?: throw IllegalArgumentException("Unknown channel id: 0x%02x".format(id))
    }
}

data class EnvelopeHeader(
    val version: Byte = ENVELOPE_VERSION,
    val channel: Channel,
    val flags: Byte = 0,
    val streamId: Int = 0,
    val seq: UInt = 0u,
    val payloadLen: Int = 0,
) {
    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(ENVELOPE_HEADER_LEN).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(ENVELOPE_MAGIC.toShort())
        buf.put(version)
        buf.put(channel.id)
        buf.put(flags)
        buf.put(0.toByte())
        buf.putShort(streamId.toShort())
        buf.putInt(seq.toInt())
        buf.putInt(payloadLen)
        return buf.array()
    }

    companion object {
        const val ENVELOPE_MAGIC: Int = 0x4442
        const val ENVELOPE_VERSION: Byte = 1
        const val ENVELOPE_HEADER_LEN: Int = 16
        const val MAX_PAYLOAD_LEN: Int = 16 * 1024 * 1024

        fun decode(bytes: ByteArray): EnvelopeHeader {
            require(bytes.size >= ENVELOPE_HEADER_LEN) { "Incomplete header: ${bytes.size} bytes" }
            val buf = ByteBuffer.wrap(bytes, 0, ENVELOPE_HEADER_LEN).order(ByteOrder.LITTLE_ENDIAN)
            val magic = buf.short.toInt() and 0xFFFF
            require(magic == ENVELOPE_MAGIC) {
                "Invalid magic: expected 0x%04x, got 0x%04x".format(ENVELOPE_MAGIC, magic)
            }
            val version = buf.get()
            require(version == ENVELOPE_VERSION) { "Unsupported version: $version" }
            val channel = Channel.fromId(buf.get())
            val flags = buf.get()
            buf.get() // reserved
            val streamId = buf.short.toInt() and 0xFFFF
            val seq = buf.int.toUInt()
            val payloadLen = buf.int
            require(payloadLen in 0..MAX_PAYLOAD_LEN) { "Invalid payload length: $payloadLen" }
            return EnvelopeHeader(version, channel, flags, streamId, seq, payloadLen)
        }
    }
}

data class WireFrame(
    val header: EnvelopeHeader,
    val payload: ByteArray,
) {
    fun encode(): ByteArray {
        val hdr = header.copy(payloadLen = payload.size).encode()
        return hdr + payload
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WireFrame) return false
        return header == other.header && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int = 31 * header.hashCode() + payload.contentHashCode()

    companion object {
        fun of(channel: Channel, streamId: Int, seq: UInt, payload: ByteArray): WireFrame =
            WireFrame(
                header = EnvelopeHeader(
                    channel = channel,
                    streamId = streamId,
                    seq = seq,
                    payloadLen = payload.size,
                ),
                payload = payload,
            )

        fun readFrom(input: InputStream): WireFrame {
            val headerBytes = readExact(input, EnvelopeHeader.ENVELOPE_HEADER_LEN)
            val header = EnvelopeHeader.decode(headerBytes)
            val payload = readExact(input, header.payloadLen)
            return WireFrame(header, payload)
        }

        private fun readExact(input: InputStream, count: Int): ByteArray {
            val out = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val read = input.read(out, offset, count - offset)
                if (read < 0) throw EOFException("Stream closed while reading $count bytes")
                offset += read
            }
            return out
        }
    }
}
