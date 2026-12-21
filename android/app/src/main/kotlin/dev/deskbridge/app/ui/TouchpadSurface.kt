package dev.deskbridge.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.deskbridge.protocol.InputPacket
import dev.deskbridge.protocol.InputPacketKind

@Composable
fun TouchpadSurface(
    modifier: Modifier = Modifier,
    onInputPacket: (InputPacket) -> Unit,
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    var dragging by remember { mutableStateOf(false) }
    var dragLockEnabled by remember { mutableStateOf(FullscreenPrefs.load(context).dragLock) }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(240.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(cs.surfaceVariant)
                .border(
                    width = if (dragging) 2.5.dp else 1.dp,
                    color = if (dragging) cs.primary else cs.outline,
                    shape = RoundedCornerShape(16.dp),
                )
                .touchpadGestures(
                    onInputPacket = onInputPacket,
                    onDraggingChanged = { dragging = it },
                    dragLockEnabled = dragLockEnabled,
                )
                .padding(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (dragging) {
                    if (dragLockEnabled) {
                        "Drag locked — tap once to drop"
                    } else {
                        "Dragging — lift finger to drop"
                    }
                } else {
                    "1-finger: Move • Tap: Left Click • Double-tap & drag: Hold\n2-finger drag: Scroll • 2-finger tap: Right Click"
                },
                color = if (dragging) cs.primary else cs.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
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
            FilterChip(
                selected = dragLockEnabled,
                onClick = {
                    val next = !dragLockEnabled
                    dragLockEnabled = next
                    val current = FullscreenPrefs.load(context)
                    FullscreenPrefs.save(context, current.copy(dragLock = next))
                },
                label = { Text("Drag Lock") },
            )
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
