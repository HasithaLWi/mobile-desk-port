package dev.deskbridge.app

import android.Manifest
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.FragmentActivity
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import dev.deskbridge.app.net.BridgeSessionManager
import dev.deskbridge.app.net.NsdDiscoveryAdapter
import dev.deskbridge.app.security.BiometricAuthHelper
import dev.deskbridge.app.service.PeripheralBridgeService
import dev.deskbridge.app.service.ScreenShareService
import dev.deskbridge.app.ui.FullscreenControllerOverlay
import dev.deskbridge.app.ui.FullscreenPrefs
import dev.deskbridge.app.ui.FullscreenPreset
import dev.deskbridge.app.ui.MobiDockTheme
import dev.deskbridge.app.ui.TouchpadSurface
import dev.deskbridge.protocol.InputPacket
import dev.deskbridge.protocol.parsePairingUri

class MainActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("mobidock_ui_prefs", Context.MODE_PRIVATE)
        val initialDark = prefs.getBoolean("dark_theme", false) // Default: Light

        setContent {
            var darkTheme by remember { mutableStateOf(initialDark) }
            LaunchedEffect(darkTheme) {
                prefs.edit().putBoolean("dark_theme", darkTheme).apply()
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.isAppearanceLightStatusBars = !darkTheme
                controller.isAppearanceLightNavigationBars = !darkTheme
            }
            MobiDockTheme(darkTheme = darkTheme) {
                MobiDockApp(
                    activity = this,
                    darkTheme = darkTheme,
                    onToggleTheme = { darkTheme = !darkTheme },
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
private fun MobiDockApp(
    activity: FragmentActivity,
    darkTheme: Boolean,
    onToggleTheme: () -> Unit,
    onSetImmersive: (Boolean) -> Unit,
    onSetLandscape: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val sessionState by BridgeSessionManager.state.collectAsState()
    var fullscreenActive by remember { mutableStateOf(false) }
    var fsConfig by remember { mutableStateOf(FullscreenPrefs.load(context)) }

    LaunchedEffect(sessionState.pendingAuth) {
        val req = sessionState.pendingAuth ?: return@LaunchedEffect
        BiometricAuthHelper.requestApproval(
            activity = activity,
            actionLabel = req.actionLabel,
            onApproved = { BridgeSessionManager.respondBiometric(approved = true) },
            onDenied = { reason -> BridgeSessionManager.respondBiometric(approved = false, reason) },
        )
    }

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
    var showAbout by remember { mutableStateOf(false) }
    var lastEvent by remember { mutableStateOf("Ready") }
    var localStatus by remember { mutableStateOf("") }

    val screenShareLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svcIntent = Intent(context, ScreenShareService::class.java).apply {
                putExtra(ScreenShareService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenShareService.EXTRA_RESULT_DATA, result.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svcIntent)
            } else {
                context.startService(svcIntent)
            }
        } else {
            localStatus = "Screen sharing permission cancelled."
        }
    }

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
        GmsBarcodeScanning.getClient(context, options).startScan()
            .addOnSuccessListener { barcode ->
                val parsed = parsePairingUri(barcode.rawValue.orEmpty())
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

    Scaffold(contentWindowInsets = WindowInsets.safeDrawing) { innerPadding ->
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
                        Text("Quick Pair", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(modifier = Modifier.weight(1f), onClick = { scanQrAndPair() }) {
                                Text("Scan PC QR")
                            }
                            OutlinedButton(
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                                onClick = { showManualIp = !showManualIp },
                            ) {
                                Text(if (showManualIp) "Hide IP" else "Manual IP")
                            }
                        }
                        if (discoveredPeers.isNotEmpty()) {
                            Text("Nearby PCs:", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                            discoveredPeers.forEach { peer ->
                                OutlinedButton(
                                    modifier = Modifier.fillMaxWidth(),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                                    onClick = {
                                        hostIp = peer.host
                                        controlPort = peer.controlPort.toString()
                                        udpPort = peer.udpPort.toString()
                                        startForegroundAndConnect(peer.host, peer.controlPort, peer.udpPort, pairingToken)
                                    },
                                ) {
                                    Text("${peer.deviceName} (${peer.host})")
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
                                        label = { Text("Port") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f),
                                    )
                                    OutlinedTextField(
                                        value = udpPort,
                                        onValueChange = { udpPort = it },
                                        label = { Text("Stream Port") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                OutlinedTextField(
                                    value = pairingToken,
                                    onValueChange = { pairingToken = it },
                                    label = { Text("Pair PIN") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            Button(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    if (sessionState.connected) {
                                        context.stopService(Intent(context, ScreenShareService::class.java))
                                        context.stopService(Intent(context, PeripheralBridgeService::class.java))
                                        BridgeSessionManager.disconnect()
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
                        Text("Screen, Camera & Tools", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = cs.secondary, contentColor = cs.onSecondary),
                            onClick = {
                                if (sessionState.screenShareActive) {
                                    context.stopService(Intent(context, ScreenShareService::class.java))
                                } else if (!sessionState.connected) {
                                    localStatus = "Connect to your PC before sharing your screen."
                                } else {
                                    val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                                    screenShareLauncher.launch(mpm.createScreenCaptureIntent())
                                }
                            },
                        ) {
                            Text(
                                if (sessionState.screenShareActive) {
                                    "Stop Screen Share (${sessionState.screenFramesSent} frames)"
                                } else {
                                    "Share Phone Screen to PC"
                                },
                            )
                        }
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
                                Text(
                                    if (sessionState.webcamActive) {
                                        "Stop Cam (${sessionState.webcamFramesSent})"
                                    } else {
                                        "Webcam"
                                    },
                                )
                            }
                            OutlinedButton(
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                                onClick = {
                                    val nextFront = !sessionState.cameraFront
                                    if (sessionState.webcamActive) {
                                        BridgeSessionManager.startWebcam(context, nextFront)
                                    } else {
                                        localStatus = "Next camera: ${if (nextFront) "Front" else "Rear"}"
                                        cameraPermLauncher.launch(Manifest.permission.CAMERA)
                                    }
                                },
                            ) { Text(if (sessionState.cameraFront) "Front" else "Rear") }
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
                                Text(if (sessionState.micActive) "Stop Mic" else "Mic")
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                                onClick = {
                                    if (sessionState.sensorsActive) {
                                        BridgeSessionManager.stopSensors()
                                    } else {
                                        BridgeSessionManager.startSensors(context)
                                    }
                                },
                            ) { Text(if (sessionState.sensorsActive) "Stop Motion" else "Motion") }
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                                onClick = {
                                    BridgeSessionManager.queueLocalBiometricTest("Verify your identity on MobiDock")
                                },
                            ) { Text("Fingerprint") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                                onClick = {
                                    val mgr = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    val text = mgr.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                                    if (!text.isNullOrEmpty()) BridgeSessionManager.sendClipboard(text)
                                },
                            ) { Text("Send Clip") }
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                                onClick = { filePicker.launch(arrayOf("*/*")) },
                            ) { Text("Send File") }
                        }
                        if (BuildConfig.NOTIFICATIONS_SUPPORTED) {
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                                onClick = {
                                    context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                                },
                            ) { Text("Enable Notification Mirroring") }
                        }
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
                        listOf(
                            FullscreenPreset.FULL_TOUCHPAD,
                            FullscreenPreset.FULL_KEYBOARD,
                            FullscreenPreset.SPLIT_KB_TOUCHPAD,
                        ).forEach { preset ->
                            FilterChip(
                                selected = fsConfig.preset == preset,
                                onClick = {
                                    fsConfig = FullscreenPrefs.applyPreset(fsConfig, preset)
                                    FullscreenPrefs.save(context, fsConfig)
                                },
                                label = { Text(preset.shortLabel) },
                            )
                        }
                    }
                    Text("Input: $lastEvent", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    TouchpadSurface(
                        modifier = Modifier.fillMaxWidth(),
                        onInputPacket = { pkt: InputPacket ->
                            BridgeSessionManager.sendInput(pkt)
                            lastEvent = "${pkt.kind} x=%.1f y=%.1f btn=${pkt.buttons}".format(pkt.x, pkt.y)
                        },
                    )
                }
            }

            val aboutCard: @Composable () -> Unit = {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("About MobiDock", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            text = "MobiDock MobileDesk Bridge v${BuildConfig.VERSION_NAME}\n" +
                                "Edition: ${BuildConfig.EDITION_LABEL}\n" +
                                "Developer: HasithaLWi (Hasitha Wijesinghe)\n" +
                                "Team: Zentinova\n" +
                                "Repo: github.com/HasithaLWi/mobile-desk-port\n" +
                                "100% local encrypted bridge · Zero cloud servers",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                        )
                    }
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
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Image(
                            painter = painterResource(R.drawable.mobidock_wordmark),
                            contentDescription = "MobiDock",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .height(42.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color.White)
                                .border(1.dp, cs.outline, RoundedCornerShape(8.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                        Column {
                            Text(
                                text = "v${BuildConfig.VERSION_NAME}",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = if (localStatus.isNotBlank()) localStatus else sessionState.status,
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                                fontSize = 11.sp,
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                            onClick = onToggleTheme,
                        ) { Text(if (darkTheme) "Light" else "Dark", fontSize = 12.sp) }
                        OutlinedButton(
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                            onClick = { onSetLandscape(!isLandscape) },
                        ) { Text(if (isLandscape) "Port" else "Land", fontSize = 12.sp) }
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
                        Column(
                            modifier = Modifier.weight(1.1f),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            controlCard()
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                                onClick = { showAbout = !showAbout },
                            ) { Text(if (showAbout) "Hide Credits" else "About & Credits") }
                            if (showAbout) aboutCard()
                        }
                    }
                } else {
                    pairingCard()
                    toolsAndMediaCard()
                    controlCard()
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                        onClick = { showAbout = !showAbout },
                    ) { Text(if (showAbout) "Hide Credits" else "About & Credits") }
                    if (showAbout) aboutCard()
                }
            }
        }
    }
}
