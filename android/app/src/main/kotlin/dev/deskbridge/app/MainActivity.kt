package dev.deskbridge.app

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.deskbridge.app.net.BridgeSessionManager
import dev.deskbridge.app.service.PeripheralBridgeService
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
    val context = LocalContext.current
    val sessionState by BridgeSessionManager.state.collectAsState()

    var hostIp by remember { mutableStateOf("192.168.1.100") }
    var controlPort by remember { mutableStateOf("47200") }
    var udpPort by remember { mutableStateOf("47201") }
    var pairingToken by remember { mutableStateOf("842910") }
    var lastEvent by remember { mutableStateOf("No input sent yet") }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            BridgeSessionManager.sendFile(context, uri)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(text = "DeskBridge Companion", style = MaterialTheme.typography.headlineSmall)
        Text(text = sessionState.status, style = MaterialTheme.typography.bodySmall)

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("PC Pairing & Session", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    value = hostIp,
                    onValueChange = { hostIp = it },
                    label = { Text("PC Host IP") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = controlPort,
                        onValueChange = { controlPort = it },
                        label = { Text("TCP Port") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = udpPort,
                        onValueChange = { udpPort = it },
                        label = { Text("UDP Port") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                OutlinedTextField(
                    value = pairingToken,
                    onValueChange = { pairingToken = it },
                    label = { Text("Pairing Token") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            if (sessionState.connected) {
                                BridgeSessionManager.disconnect()
                                context.stopService(Intent(context, PeripheralBridgeService::class.java))
                            } else {
                                val svc = Intent(context, PeripheralBridgeService::class.java)
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    context.startForegroundService(svc)
                                } else {
                                    context.startService(svc)
                                }
                                BridgeSessionManager.connect(
                                    host = hostIp,
                                    controlPort = controlPort.toIntOrNull() ?: 47200,
                                    udpPort = udpPort.toIntOrNull() ?: 47201,
                                    pairingToken = pairingToken,
                                    deviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
                                )
                            }
                        },
                    ) {
                        Text(if (sessionState.connected) "Disconnect" else "Connect & Pair")
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Clipboard, Files & Notifications", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            val mgr = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val text = mgr.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                            if (!text.isNullOrEmpty()) {
                                BridgeSessionManager.sendClipboard(text)
                            }
                        },
                    ) {
                        Text("Send Clipboard")
                    }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = { filePicker.launch(arrayOf("*/*")) },
                    ) {
                        Text("Send File")
                    }
                }
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    },
                ) {
                    Text("Enable Notification Mirroring Access")
                }
            }
        }

        Text(text = "Last Touchpad Packet: $lastEvent", style = MaterialTheme.typography.bodySmall)
        TouchpadSurface(
            modifier = Modifier.fillMaxWidth(),
            onInputPacket = { pkt: InputPacket ->
                BridgeSessionManager.sendInput(pkt)
                lastEvent = "${pkt.kind} x=%.1f y=%.1f btn=${pkt.buttons}".format(pkt.x, pkt.y)
            },
        )
    }
}
