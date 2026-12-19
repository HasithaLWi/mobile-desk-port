package dev.deskbridge.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import dev.deskbridge.protocol.InputPacket
import dev.deskbridge.protocol.InputPacketKind

@Composable
fun TouchpadSurface(
    modifier: Modifier = Modifier,
    onInputPacket: (InputPacket) -> Unit,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF131A26))
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = {
                        onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 1))
                        onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0))
                    },
                )
            }
            .pointerInput(Unit) {
                detectDragGestures { change, dragAmount ->
                    change.consume()
                    onInputPacket(
                        InputPacket(
                            kind = InputPacketKind.MOUSE_MOVE_RELATIVE,
                            x = dragAmount.x,
                            y = dragAmount.y,
                        ),
                    )
                }
            }
            .padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "PC Touchpad Area (Drag to Move, Tap to Click)",
            color = Color(0xFF94A3B8),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
