package dev.deskbridge.app

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import dev.deskbridge.app.net.BridgeSessionManager
import dev.deskbridge.app.net.NsdDiscoveryAdapter
import dev.deskbridge.app.service.PeripheralBridgeService
import dev.deskbridge.app.ui.DeskBridgeTheme
import dev.deskbridge.app.ui.FullscreenControllerOverlay
import dev.deskbridge.app.ui.FullscreenPrefs
import dev.deskbridge.app.ui.FullscreenPreset
import dev.deskbridge.app.ui.TouchpadSurface
import dev.deskbridge.protocol.InputPacket
import dev.deskbridge.protocol.parsePairingUri

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            DeskBridgeTheme {
                DeskBridgeApp(
                    onSetImmersive = { enabled -> setImmersiveMode(enabled) },
                    onSetLandscape = { landscape ->
                        requestedOrientation = if (landscape) {
                            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        } else {
                            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                        }
                    },
                )
            }
        }
    }

    private fun setImmersiveMode(enabled: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (enabled) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}

@Composable
private fun DeskBridgeApp(
    onSetImmersive: (Boolean) -> Unit,
    onSetLandscape: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val sessionState by BridgeSessionManager.state.collectAsState()
    var fullscreenActive by remember { mutableStateOf(false) }
    var fsConfig by remember { mutableStateOf(FullscreenPrefs.load(context)) }

    if (fullscreenActive) {
        FullscreenControllerOverlay(
            config = fsConfig,
            onConfigChange = { next ->
                fsConfig = next
                FullscreenPrefs.save(context, next)
            },
            onToggleLandscape = {
                val next = fsConfig.copy(lockLandscape = !fsConfig.lockLandscape)
                fsConfig = next
                FullscreenPrefs.save(context, next)
                onSetLandscape(next.lockLandscape)
            },
            onInputPacket = { pkt -> BridgeSessionManager.sendInput(pkt) },
            onTapKey = { vk -> BridgeSessionManager.tapKey(vk) },
            onExit = {
                fullscreenActive = false
                onSetImmersive(false)
                onSetLandscape(false)
            },
        )
        return
    }

    val nsdAdapter = remember { NsdDiscoveryAdapter(context) }
    DisposableEffect(Unit) {
        nsdAdapter.start()
        onDispose { nsdAdapter.stop() }
    }
    val discoveredPeers by nsdAdapter.peers.collectAsState()

    var hostIp by remember { mutableStateOf("192.168.8.100") }
    var controlPort by remember { mutableStateOf("47200") }
    var udpPort by remember { mutableStateOf("47201") }
    var pairingToken by remember { mutableStateOf("842910") }
    var showManualIp by remember { mutableStateOf(false) }
    var lastEvent by remember { mutableStateOf("No input sent yet") }
    var localStatus by remember { mutableStateOf("") }

    val cameraPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            BridgeSessionManager.startWebcam(context, sessionState.cameraFront)
        } else {
            localStatus = "Camera permission denied."
        }
    }
    val micPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            BridgeSessionManager.startMic()
        } else {
            localStatus = "Microphone permission denied."
        }
    }
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) BridgeSessionManager.sendFile(context, uri)
    }

    fun startForegroundAndConnect(ip: String, tcp: Int, udp: Int, token: String) {
        val svc = Intent(context, PeripheralBridgeService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(svc)
        } else {
            context.startService(svc)
        }
        BridgeSessionManager.connect(
            host = ip,
            controlPort = tcp,
            udpPort = udp,
            pairingToken = token,
            deviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
        )
    }

    fun scanQrAndPair() {
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .enableAutoZoom()
            .build()
        val scanner = GmsBarcodeScanning.getClient(context, options)
        scanner.startScan()
            .addOnSuccessListener { barcode ->
                val raw = barcode.rawValue.orEmpty()
                val parsed = parsePairingUri(raw)
                if (parsed == null) {
                    localStatus = "Unrecognized QR code."
                    return@addOnSuccessListener
                }
                hostIp = parsed.hostIp
                controlPort = parsed.tcpPort.toString()
                udpPort = parsed.udpPort.toString()
                pairingToken = parsed.token
                startForegroundAndConnect(parsed.hostIp, parsed.tcpPort, parsed.udpPort, parsed.token)
            }
            .addOnFailureListener { err ->
                localStatus = "QR scan failed: ${err.message}"
            }
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
        ) {
            val isLandscape = maxWidth > maxHeight

            val pairingCard: @Composable () -> Unit = {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Easy Pair (QR & Auto-Discovery)", style = MaterialTheme.typography.titleMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(modifier = Modifier.weight(1f), onClick = { scanQrAndPair() }) {
                                Text("Scan PC QR Code")
                            }
                            OutlinedButton(
                                onClick = { showManualIp = !showManualIp },
                            ) {
                                Text(if (showManualIp) "Hide IP" else "Manual IP")
                            }
                        }
                        if (discoveredPeers.isNotEmpty()) {
                            Text("Discovered on LAN (mDNS):", style = MaterialTheme.typography.labelMedium)
                            discoveredPeers.forEach { peer ->
                                OutlinedButton(
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        hostIp = peer.host
                                        controlPort = peer.controlPort.toString()
                                        udpPort = peer.udpPort.toString()
                                        startForegroundAndConnect(
                                            peer.host,
                                            peer.controlPort,
                                            peer.udpPort,
                                            pairingToken,
                                        )
                                    },
                                ) {
                                    Text("${peer.deviceName} (${peer.host}:${peer.controlPort})")
                                }
                            }
                        }
                        if (showManualIp || sessionState.connected) {
                            if (showManualIp) {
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
                                        label = { Text("TCP") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f),
                                    )
                                    OutlinedTextField(
                                        value = udpPort,
                                        onValueChange = { udpPort = it },
                                        label = { Text("UDP") },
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
                            }
                            Button(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    if (sessionState.connected) {
                                        BridgeSessionManager.disconnect()
                                        context.stopService(Intent(context, PeripheralBridgeService::class.java))
                                    } else {
                                        startForegroundAndConnect(
                                            hostIp,
                                            controlPort.toIntOrNull() ?: 47200,
                                            udpPort.toIntOrNull() ?: 47201,
                                            pairingToken,
                                        )
                                    }
                                },
                            ) {
                                Text(if (sessionState.connected) "Disconnect" else "Connect & Pair")
                            }
                        }
                    }
                }
            }

            val toolsAndMediaCard: @Composable () -> Unit = {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Camera, Mic & Tools (Phase 4)", style = MaterialTheme.typography.titleMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    if (sessionState.webcamActive) {
                                        BridgeSessionManager.stopWebcam()
                                    } else {
                                        cameraPermLauncher.launch(Manifest.permission.CAMERA)
                                    }
                                },
                            ) {
                                Text(if (sessionState.webcamActive) "Stop Cam" else "Start Webcam")
                            }
                            Button(
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    if (sessionState.micActive) {
                                        BridgeSessionManager.stopMic()
                                    } else {
                                        micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    }
                                },
                            ) {
                                Text(if (sessionState.micActive) "Stop Mic" else "Start Mic")
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    val mgr = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    val text = mgr.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                                    if (!text.isNullOrEmpty()) BridgeSessionManager.sendClipboard(text)
                                },
                            ) { Text("Send Clip") }
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                onClick = { filePicker.launch(arrayOf("*/*")) },
                            ) { Text("Send File") }
                        }
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                            },
                        ) { Text("Enable Notification Mirroring Access") }
                    }
                }
            }

            val controlCard: @Composable () -> Unit = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = {
                                fullscreenActive = true
                                onSetImmersive(true)
                                onSetLandscape(fsConfig.lockLandscape)
                            },
                        ) { Text("Fullscreen") }
                        FullscreenPreset.entries.take(3).forEach { preset ->
                            FilterChip(
                                selected = fsConfig.preset == preset,
                                onClick = {
                                    fsConfig = FullscreenPrefs.applyPreset(fsConfig, preset)
                                    FullscreenPrefs.save(context, fsConfig)
                                },
                                label = { Text(preset.label.substringBefore(" ")) },
                            )
                        }
                    }
                    Text("Last Packet: $lastEvent", style = MaterialTheme.typography.bodySmall)
                    TouchpadSurface(
                        modifier = Modifier.fillMaxWidth(),
                        onInputPacket = { pkt: InputPacket ->
                            BridgeSessionManager.sendInput(pkt)
                            lastEvent = "${pkt.kind} x=%.1f y=%.1f btn=${pkt.buttons}".format(pkt.x, pkt.y)
                        },
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "DeskBridge v${BuildConfig.VERSION_NAME}",
                            style = MaterialTheme.typography.headlineSmall,
                        )
                        Text(
                            text = if (localStatus.isNotBlank()) localStatus else sessionState.status,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    OutlinedButton(onClick = { onSetLandscape(!isLandscape) }) {
                        Text(if (isLandscape) "Portrait" else "Rotate")
                    }
                }

                if (isLandscape) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            pairingCard()
                            toolsAndMediaCard()
                        }
                        Column(modifier = Modifier.weight(1.1f)) {
                            controlCard()
                        }
                    }
                } else {
                    pairingCard()
                    toolsAndMediaCard()
                    controlCard()
                }
            }
        }
    }
}
