package dev.deskbridge.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.deskbridge.app.ui.TouchpadSurface
import dev.deskbridge.protocol.InputPacket

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    CompanionHomeScreen()
                }
            }
        }
    }
}

@Composable
private fun CompanionHomeScreen() {
    var touchpadActive by remember { mutableStateOf(false) }
    var lastEvent by remember { mutableStateOf("No input sent yet") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(text = "DeskBridge Companion", style = MaterialTheme.typography.headlineSmall)
        Text(
            text = "Plane 1 (App): Touchpad, Webcam, Mic, Sensors, Files, Biometric Auth\n" +
                "Plane 2 (ADB UID 2000): Mirroring, Virtual Display, UHID Gaming",
            style = MaterialTheme.typography.bodyMedium,
        )

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text = "Last Packet: $lastEvent", style = MaterialTheme.typography.bodySmall)
                Button(onClick = { touchpadActive = !touchpadActive }) {
                    Text(if (touchpadActive) "Hide Touchpad" else "Open PC Touchpad Mode")
                }
            }
        }

        if (touchpadActive) {
            TouchpadSurface(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                onInputPacket = { pkt: InputPacket ->
                    lastEvent = "${pkt.kind} dx=%.1f dy=%.1f btn=${pkt.buttons}".format(pkt.x, pkt.y)
                },
            )
        }
    }
}
