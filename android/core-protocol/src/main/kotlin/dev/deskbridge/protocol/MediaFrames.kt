package dev.deskbridge.protocol

import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class VideoCodec(val id: Byte) {
    RAW_NV12(0),
    H264_ANNEX_B(1),
    JPEG(2);

    companion object {
        fun fromId(id: Byte): VideoCodec =
            entries.firstOrNull { it.id == id }
                ?: throw IllegalArgumentException("Unknown VideoCodec: $id")
    }
}

/** 16-byte little-endian header matching Rust `bridge_protocol::VideoFrameHeader`. */
data class VideoFrameHeader(
    val codec: VideoCodec,
    val flags: Byte = 0,
    val width: Int,
    val height: Int,
    val ptsUs: Long,
) {
    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(VIDEO_HEADER_LEN).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(codec.id)
        buf.put(flags)
        buf.putShort(0)
        buf.putShort(width.toShort())
        buf.putShort(height.toShort())
        buf.putLong(ptsUs)
        return buf.array()
    }

    companion object {
        const val VIDEO_HEADER_LEN = 16

        fun decode(bytes: ByteArray): VideoFrameHeader {
            require(bytes.size >= VIDEO_HEADER_LEN) { "Incomplete VideoFrameHeader" }
            val buf = ByteBuffer.wrap(bytes, 0, VIDEO_HEADER_LEN).order(ByteOrder.LITTLE_ENDIAN)
            val codec = VideoCodec.fromId(buf.get())
            val flags = buf.get()
            buf.short // reserved
            val width = buf.short.toInt() and 0xFFFF
            val height = buf.short.toInt() and 0xFFFF
            val ptsUs = buf.long
            return VideoFrameHeader(codec, flags, width, height, ptsUs)
        }
    }
}

enum class AudioCodec(val id: Byte) {
    PCM16_LE(0),
    OPUS(1);

    companion object {
        fun fromId(id: Byte): AudioCodec =
            entries.firstOrNull { it.id == id }
                ?: throw IllegalArgumentException("Unknown AudioCodec: $id")
    }
}

/** 12-byte little-endian header matching Rust `bridge_protocol::AudioFrameHeader`. */
data class AudioFrameHeader(
    val codec: AudioCodec,
    val channels: Int = 1,
    val sampleRateHz: Int = 48_000,
    val ptsUs: Long,
) {
    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(AUDIO_HEADER_LEN).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(codec.id)
        buf.put(channels.toByte())
        buf.putShort(sampleRateHz.toShort())
        buf.putLong(ptsUs)
        return buf.array()
    }

    companion object {
        const val AUDIO_HEADER_LEN = 12

        fun decode(bytes: ByteArray): AudioFrameHeader {
            require(bytes.size >= AUDIO_HEADER_LEN) { "Incomplete AudioFrameHeader" }
            val buf = ByteBuffer.wrap(bytes, 0, AUDIO_HEADER_LEN).order(ByteOrder.LITTLE_ENDIAN)
            val codec = AudioCodec.fromId(buf.get())
            val channels = buf.get().toInt() and 0xFF
            val sampleRateHz = buf.short.toInt() and 0xFFFF
            val ptsUs = buf.long
            return AudioFrameHeader(codec, channels, sampleRateHz, ptsUs)
        }
    }
}

data class ParsedPairingUri(
    val hostIp: String,
    val tcpPort: Int,
    val udpPort: Int,
    val token: String,
    val hostName: String,
)

/** Parses `deskbridge://pair?ip=...&tcp=...&udp=...&token=...&host=...` scanned from PC QR code. */
fun parsePairingUri(raw: String): ParsedPairingUri? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("deskbridge://pair?")) return null
    val query = trimmed.substringAfter("?")
    val params = query.split("&").mapNotNull { pair ->
        val idx = pair.indexOf('=')
        if (idx <= 0) return@mapNotNull null
        val key = pair.substring(0, idx)
        val value = URLDecoder.decode(pair.substring(idx + 1), Charsets.UTF_8.name())
        key to value
    }.toMap()

    val ip = params["ip"]?.takeIf { it.isNotBlank() } ?: return null
    val tcp = params["tcp"]?.toIntOrNull() ?: return null
    val udp = params["udp"]?.toIntOrNull() ?: return null
    val token = params["token"]?.takeIf { it.isNotBlank() } ?: return null
    val host = params["host"]?.takeIf { it.isNotBlank() } ?: "Windows Desktop"
    return ParsedPairingUri(ip, tcp, udp, token, host)
}
