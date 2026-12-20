package dev.deskbridge.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.unit.dp
import dev.deskbridge.protocol.InputPacket
import dev.deskbridge.protocol.InputPacketKind

@Composable
fun TouchpadSurface(
    modifier: Modifier = Modifier,
    onInputPacket: (InputPacket) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(240.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(cs.surfaceVariant)
                .border(1.dp, cs.outline, RoundedCornerShape(16.dp))
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        var moved = false
                        var maxPointers = 1
                        while (true) {
                            val event = awaitPointerEvent()
                            val active = event.changes.count { it.pressed }
                            if (active > maxPointers) maxPointers = active

                            val pan = event.calculatePan()
                            if (pan.x != 0f || pan.y != 0f) {
                                moved = true
                                if (active >= 2) {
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
                        if (!moved) {
                            val btnMask = if (maxPointers >= 2) 2 else 1
                            onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = btnMask))
                            onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0))
                        }
                    }
                }
                .padding(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "1-finger drag: Move • Tap: Left Click\n2-finger drag: Scroll • 2-finger tap: Right Click",
                color = cs.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                modifier = Modifier.weight(1f),
                onClick = {
                    onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 1))
                    onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0))
                },
            ) {
                Text("Left Click")
            }
            Button(
                modifier = Modifier.weight(1f),
                onClick = {
                    onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 2))
                    onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0))
                },
            ) {
                Text("Right Click")
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            QuickKeyButton("Esc", 0x1Bu, Modifier.weight(1f), onInputPacket)
            QuickKeyButton("Space", 0x20u, Modifier.weight(1f), onInputPacket)
            QuickKeyButton("Bksp", 0x08u, Modifier.weight(1f), onInputPacket)
            QuickKeyButton("Enter", 0x0Du, Modifier.weight(1f), onInputPacket)
        }
    }
}

@Composable
private fun QuickKeyButton(
    label: String,
    vkCode: UInt,
    modifier: Modifier,
    onInputPacket: (InputPacket) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    OutlinedButton(
        modifier = modifier,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
        onClick = {
            onInputPacket(InputPacket(kind = InputPacketKind.KEY_ACTION, buttons = 1, code = vkCode))
            onInputPacket(InputPacket(kind = InputPacketKind.KEY_ACTION, buttons = 0, code = vkCode))
        },
    ) {
        Text(label)
    }
}
