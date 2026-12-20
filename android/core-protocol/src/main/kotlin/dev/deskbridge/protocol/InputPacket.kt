package dev.deskbridge.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class InputPacketKind(val code: Byte) {
    MOUSE_MOVE_RELATIVE(1),
    MOUSE_BUTTON(2),
    MOUSE_SCROLL(3),
    KEY_ACTION(4),
    TOUCH_CONTACT(5),
    GAMEPAD_AXIS(6),
    GAMEPAD_BUTTON(7),
    SENSOR_SAMPLE(8),
    KEY_UNICODE(9),
    MOUSE_MOVE_ABSOLUTE(10);

    companion object {
        fun fromCode(code: Byte): InputPacketKind =
            entries.firstOrNull { it.code == code }
                ?: throw IllegalArgumentException("Unknown InputPacketKind: $code")
    }
}

/**
 * Fixed 24-byte compact binary input/sensor packet matching Rust `bridge_protocol::InputPacket` byte-for-byte.
 */
data class InputPacket(
    val kind: InputPacketKind,
    val pointerId: Int = 0,
    val buttons: Int = 0,
    val x: Float = 0f,
    val y: Float = 0f,
    val auxA: Float = 0f,
    val auxB: Float = 0f,
    val code: UInt = 0u,
) {
    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(INPUT_PACKET_LEN).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(kind.code)
        buf.put(pointerId.toByte())
        buf.put(buttons.toByte())
        buf.put(0.toByte())
        buf.putFloat(x)
        buf.putFloat(y)
        buf.putFloat(auxA)
        buf.putFloat(auxB)
        buf.putInt(code.toInt())
        return buf.array()
    }

    companion object {
        const val INPUT_PACKET_LEN = 24

        fun decode(bytes: ByteArray): InputPacket {
            require(bytes.size == INPUT_PACKET_LEN) { "Expected exact $INPUT_PACKET_LEN bytes" }
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val kind = InputPacketKind.fromCode(buf.get())
            val pointerId = buf.get().toInt() and 0xFF
            val buttons = buf.get().toInt() and 0xFF
            buf.get() // reserved
            val x = buf.float
            val y = buf.float
            val auxA = buf.float
            val auxB = buf.float
            val code = buf.int.toUInt()
            return InputPacket(kind, pointerId, buttons, x, y, auxA, auxB, code)
        }
    }
}
