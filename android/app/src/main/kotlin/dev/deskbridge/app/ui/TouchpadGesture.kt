package dev.deskbridge.app.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import dev.deskbridge.protocol.InputPacket
import dev.deskbridge.protocol.InputPacketKind
import kotlin.math.abs
import kotlin.math.hypot

private const val DOUBLE_TAP_WINDOW_MS = 350L
private const val TAP_MAX_DURATION_MS = 260L

/**
 * Industry-standard touchpad gesture handler:
 * - Touch slop deadzone on tap #1 so thumb jitter never breaks taps or double-taps
 * - 1-finger drag: relative cursor movement
 * - 1-finger tap: left click (or release if Drag Lock is engaged)
 * - Double-tap quick lift: native Windows double-click
 * - Double-tap & drag: holds left mouse button down with haptic feedback (optional Drag Lock)
 * - 2-finger drag: scroll
 * - 2-finger tap: right click
 */
fun Modifier.touchpadGestures(
    onInputPacket: (InputPacket) -> Unit,
    onDraggingChanged: (Boolean) -> Unit,
    dragLockEnabled: Boolean = false,
): Modifier = composed {
    val haptic = LocalHapticFeedback.current
    val currentOnInput by rememberUpdatedState(onInputPacket)
    val currentOnDragging by rememberUpdatedState(onDraggingChanged)
    val currentDragLock by rememberUpdatedState(dragLockEnabled)

    DisposableEffect(Unit) {
        onDispose {
            // Safety: never leave left button stuck if screen closes during a drag lock.
            currentOnInput(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0))
            currentOnDragging(false)
        }
    }

    Modifier.pointerInput(Unit) {
        val touchSlop = viewConfiguration.touchSlop.coerceAtLeast(10f)
        val dragLatchSlop = (touchSlop * 0.45f).coerceAtLeast(4f)
        var lastSingleTapUpMs = 0L
        var dragLocked = false

        awaitEachGesture {
            val firstDown = awaitFirstDown(requireUnconsumed = false)
            val downMs = System.currentTimeMillis()
            val withinDoubleTap = !dragLocked &&
                (downMs - lastSingleTapUpMs) in 1L..DOUBLE_TAP_WINDOW_MS
            var accumX = 0f
            var accumY = 0f
            var maxPointers = 1
            var movedPastSlop = false
            var isDragging = dragLocked
            var releasedDragLockByTap = false

            // Wait until slop is crossed before treating a double-tap as a drag so
            // quick double-click still works natively on Windows.
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    val active = event.changes.count { it.pressed }
                    if (active > maxPointers) maxPointers = active

                    val pan = event.calculatePan()
                    if (abs(pan.x) > 0.05f || abs(pan.y) > 0.05f) {
                        accumX += pan.x
                        accumY += pan.y
                        val dist = hypot(accumX, accumY)

                        if (!movedPastSlop) {
                            val threshold = if (withinDoubleTap) dragLatchSlop else touchSlop
                            if (dist >= threshold && active == 1) {
                                movedPastSlop = true
                                if (withinDoubleTap && !isDragging) {
                                    isDragging = true
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    currentOnDragging(true)
                                    currentOnInput(
                                        InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 1),
                                    )
                                }
                                currentOnInput(
                                    InputPacket(
                                        kind = InputPacketKind.MOUSE_MOVE_RELATIVE,
                                        buttons = if (isDragging) 1 else 0,
                                        x = accumX,
                                        y = accumY,
                                    ),
                                )
                            } else if (dist >= touchSlop && active >= 2) {
                                movedPastSlop = true
                            }
                        } else {
                            if (!isDragging && active >= 2) {
                                currentOnInput(
                                    InputPacket(
                                        kind = InputPacketKind.MOUSE_SCROLL,
                                        x = pan.x * 0.05f,
                                        y = pan.y * 0.05f,
                                    ),
                                )
                            } else {
                                currentOnInput(
                                    InputPacket(
                                        kind = InputPacketKind.MOUSE_MOVE_RELATIVE,
                                        buttons = if (isDragging) 1 else 0,
                                        x = pan.x,
                                        y = pan.y,
                                    ),
                                )
                            }
                        }
                        event.changes.forEach {
                            if (it.positionChanged()) it.consume()
                        }
                    }
                    if (active == 0) break
                }
            } finally {
                if (dragLocked && !movedPastSlop) {
                    // Single tap while Drag Lock is active releases the held button cleanly.
                    dragLocked = false
                    releasedDragLockByTap = true
                    currentOnInput(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0))
                    currentOnDragging(false)
                    lastSingleTapUpMs = 0L
                } else if (isDragging) {
                    if (currentDragLock) {
                        dragLocked = true
                        currentOnDragging(true)
                    } else {
                        dragLocked = false
                        currentOnInput(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0))
                        currentOnDragging(false)
                    }
                    lastSingleTapUpMs = 0L
                }
            }

            if (releasedDragLockByTap || isDragging) {
                return@awaitEachGesture
            }

            val upMs = System.currentTimeMillis()
            val isTap = !movedPastSlop && (upMs - downMs) <= TAP_MAX_DURATION_MS
            if (isTap) {
                val btnMask = if (maxPointers >= 2) 2 else 1
                currentOnInput(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = btnMask))
                currentOnInput(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0))
                lastSingleTapUpMs = if (btnMask == 1 && !withinDoubleTap) upMs else 0L
                if (firstDown.pressed) firstDown.consume()
            } else {
                lastSingleTapUpMs = 0L
            }
        }
    }
}
