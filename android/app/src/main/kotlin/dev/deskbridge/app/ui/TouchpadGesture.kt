package dev.deskbridge.app.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import dev.deskbridge.protocol.InputPacket
import dev.deskbridge.protocol.InputPacketKind
import kotlin.math.abs

private const val DOUBLE_TAP_WINDOW_MS = 280L

/**
 * Shared touchpad gesture handler supporting:
 * - 1-finger drag: move cursor
 * - 1-finger tap: left click
 * - Double-tap & hold/drag: left-button drag (for moving windows, files, selecting text)
 * - 2-finger drag: scroll
 * - 2-finger tap: right click
 */
fun Modifier.touchpadGestures(
    onInputPacket: (InputPacket) -> Unit,
    onDraggingChanged: (Boolean) -> Unit,
): Modifier = this.pointerInput(Unit) {
    var lastSingleTapUpMs = 0L
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        val downMs = System.currentTimeMillis()
        var isDoubleTapDrag = (downMs - lastSingleTapUpMs) in 1L..DOUBLE_TAP_WINDOW_MS
        var moved = false
        var maxPointers = 1

        if (isDoubleTapDrag) {
            onDraggingChanged(true)
            onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 1))
        }

        try {
            while (true) {
                val event = awaitPointerEvent()
                val active = event.changes.count { it.pressed }
                if (active > maxPointers) maxPointers = active

                val pan = event.calculatePan()
                if (abs(pan.x) > 0.1f || abs(pan.y) > 0.1f) {
                    moved = true
                    if (!isDoubleTapDrag && active >= 2) {
                        onInputPacket(
                            InputPacket(
                                kind = InputPacketKind.MOUSE_SCROLL,
                                x = pan.x * 0.05f,
                                y = pan.y * 0.05f,
                            ),
                        )
                    } else {
                        onInputPacket(
                            InputPacket(
                                kind = InputPacketKind.MOUSE_MOVE_RELATIVE,
                                buttons = if (isDoubleTapDrag) 1 else 0,
                                x = pan.x,
                                y = pan.y,
                            ),
                        )
                    }
                    event.changes.forEach {
                        if (it.positionChanged()) it.consume()
                    }
                }
                if (active == 0) break
            }
        } finally {
            if (isDoubleTapDrag) {
                onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0))
                onDraggingChanged(false)
                lastSingleTapUpMs = 0L
            }
        }

        if (!isDoubleTapDrag && !moved) {
            val btnMask = if (maxPointers >= 2) 2 else 1
            onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = btnMask))
            onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0))
            lastSingleTapUpMs = if (btnMask == 1) System.currentTimeMillis() else 0L
        }
    }
}
