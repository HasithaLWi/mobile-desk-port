package dev.deskbridge.app

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.FragmentActivity
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import dev.deskbridge.app.media.StreamQuality
import dev.deskbridge.app.media.StreamQualityPrefs
import dev.deskbridge.app.net.BridgeSessionManager
import dev.deskbridge.app.net.NsdDiscoveryAdapter
import dev.deskbridge.app.net.TrustedPeerStore
import dev.deskbridge.app.security.BiometricAuthHelper
import dev.deskbridge.app.service.PeripheralBridgeService
import dev.deskbridge.app.service.ScreenShareService
import dev.deskbridge.app.ui.FullscreenControllerOverlay
import dev.deskbridge.app.ui.FullscreenPrefs
import dev.deskbridge.app.ui.FullscreenPreset
import dev.deskbridge.app.ui.MobiDockTheme
import dev.deskbridge.app.ui.TouchpadSurface
import dev.deskbridge.app.util.CrashLogStore
import dev.deskbridge.protocol.InputPacket
import dev.deskbridge.protocol.parsePairingUri

class MainActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        CrashLogStore.install(this)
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (enabled) {
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                } else {
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                }
            }
        }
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
    val crashLogText by CrashLogStore.logText.collectAsState()
    val hasUnreadError by CrashLogStore.hasUnreadError.collectAsState()
    var fullscreenActive by remember { mutableStateOf(false) }
    var fsConfig by remember { mutableStateOf(FullscreenPrefs.load(context)) }
    var inAppApprovalReason by remember { mutableStateOf<String?>(null) }
    var inAppApprovalLabel by remember { mutableStateOf("Approve PC action") }

    val legacyCredentialLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            BridgeSessionManager.respondBiometric(approved = true)
        } else {
            BridgeSessionManager.respondBiometric(approved = false, "Cancelled")
        }
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { /* Non-blocking: foreground services still run even if user declines. */ }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                runCatching { notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
            }
        }
    }

    LaunchedEffect(sessionState.pendingAuth) {
        val req = sessionState.pendingAuth ?: return@LaunchedEffect
        inAppApprovalLabel = req.actionLabel
        BiometricAuthHelper.requestApproval(
            activity = activity,
            actionLabel = req.actionLabel,
            onApproved = { BridgeSessionManager.respondBiometric(approved = true) },
            onDenied = { reason -> BridgeSessionManager.respondBiometric(approved = false, reason) },
            onLegacyCredentialIntent = { intent ->
                runCatching { legacyCredentialLauncher.launch(intent) }.onFailure { err ->
                    CrashLogStore.recordError("ScreenLock", "Legacy lock launch failed", err)
                    inAppApprovalReason = "Could not open device lock screen."
                }
            },
            onNeedsInAppFallback = { reason ->
                inAppApprovalReason = reason
            },
        )
    }

    if (inAppApprovalReason != null) {
        AlertDialog(
            onDismissRequest = {
                inAppApprovalReason = null
                BridgeSessionManager.respondBiometric(approved = false, "Cancelled")
            },
            title = { Text("Confirm PC Action") },
            text = {
                Text(
                    "$inAppApprovalLabel\n\n${inAppApprovalReason.orEmpty()}\n" +
                        "You can approve once here, or add a Pattern/PIN/Password in Android Settings.",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        inAppApprovalReason = null
                        BridgeSessionManager.respondBiometric(approved = true)
                    },
                ) { Text("Approve") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
                            }.onFailure { err ->
                                CrashLogStore.recordError("Settings", "Unable to open Security Settings", err)
                            }
                        },
                    ) { Text("Set Lock") }
                    TextButton(
                        onClick = {
                            inAppApprovalReason = null
                            BridgeSessionManager.respondBiometric(approved = false, "Denied")
                        },
                    ) { Text("Deny") }
                }
            },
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
            onSetDesktopStream = { enabled ->
                BridgeSessionManager.requestDesktopStream(enabled)
                if (enabled) {
                    BridgeSessionManager.requestPcAudioStream(fsConfig.pcAudioEnabled)
                } else {
                    BridgeSessionManager.requestPcAudioStream(false)
                }
            },
            onSetPcAudio = { enabled ->
                BridgeSessionManager.requestPcAudioStream(enabled)
            },
            onInputPacket = { pkt -> BridgeSessionManager.sendInput(pkt) },
            onTapKey = { vk -> BridgeSessionManager.tapKey(vk) },
            onTapChar = { ch -> BridgeSessionManager.tapChar(ch) },
            onExit = {
                if (sessionState.desktopStreamActive) {
                    BridgeSessionManager.requestDesktopStream(false)
                }
                BridgeSessionManager.requestPcAudioStream(false)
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
    LaunchedEffect(sessionState.connecting, sessionState.connected) {
        if (sessionState.connecting || sessionState.connected) {
            nsdAdapter.pause()
        } else {
            nsdAdapter.resume()
        }
    }
    val discoveredPeers by nsdAdapter.peers.collectAsState()

    var trustedPeer by remember { mutableStateOf(TrustedPeerStore.load(context)) }
    var streamQuality by remember { mutableStateOf(StreamQualityPrefs.load(context)) }
    var includePhoneAudio by remember { mutableStateOf(StreamQualityPrefs.loadIncludePhoneAudio(context)) }
    var autoTried by remember { mutableStateOf(false) }

    var hostIp by remember { mutableStateOf(trustedPeer?.lastIp ?: "192.168.8.100") }
    var controlPort by remember { mutableStateOf((trustedPeer?.controlPort ?: 47200).toString()) }
    var udpPort by remember { mutableStateOf((trustedPeer?.udpPort ?: 47201).toString()) }
    var pairingToken by remember { mutableStateOf(trustedPeer?.token ?: "842910") }
    var showManualIp by remember { mutableStateOf(false) }
    var showAbout by remember { mutableStateOf(false) }
    var showCrashLog by remember { mutableStateOf(false) }
    var lastEvent by remember { mutableStateOf("Ready") }
    var localStatus by remember { mutableStateOf("") }

    val screenShareLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            runCatching {
                val svcIntent = Intent(context, ScreenShareService::class.java).apply {
                    putExtra(ScreenShareService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(ScreenShareService.EXTRA_RESULT_DATA, result.data)
                    putExtra(ScreenShareService.EXTRA_INCLUDE_AUDIO, includePhoneAudio)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(svcIntent)
                } else {
                    context.startService(svcIntent)
                }
                localStatus = ""
            }.onFailure { err ->
                val msg = "Screen share could not start: ${err::class.java.simpleName}: ${err.message}"
                CrashLogStore.recordError("ScreenShare", msg, err)
                localStatus = msg
            }
        } else {
            localStatus = "Screen sharing permission cancelled."
        }
    }

    val screenAudioPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        // Proceed with MediaProjection prompt regardless; audio skips gracefully if declined.
        runCatching {
            val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenShareLauncher.launch(mpm.createScreenCaptureIntent())
        }.onFailure { err ->
            val msg = "Unable to open screen share prompt: ${err.message}"
            CrashLogStore.recordError("ScreenShare", msg, err)
            localStatus = msg
        }
    }

    val cameraPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            localStatus = ""
            BridgeSessionManager.startWebcam(context, BridgeSessionManager.state.value.cameraFront)
        } else {
            localStatus = "Camera permission denied."
        }
    }
    val micPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            localStatus = ""
            BridgeSessionManager.startMic()
        } else {
            localStatus = "Microphone permission denied."
        }
    }
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            localStatus = ""
            BridgeSessionManager.sendFile(context, uri)
        }
    }

    fun startForegroundAndConnect(
        ip: String,
        tcp: Int,
        udp: Int,
        token: String,
        expectedSpki: ByteArray? = null,
    ) {
        localStatus = ""
        runCatching {
            val svc = Intent(context, PeripheralBridgeService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svc)
            } else {
                context.startService(svc)
            }
        }.onFailure { err ->
            CrashLogStore.recordError("SessionService", "Keepalive skipped: ${err.message}", err)
        }
        BridgeSessionManager.connect(
            host = ip,
            controlPort = tcp,
            udpPort = udp,
            pairingToken = token,
            deviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
            context = context,
            expectedSpki = expectedSpki,
        )
    }

    LaunchedEffect(sessionState.connected) {
        if (sessionState.connected) {
            trustedPeer = TrustedPeerStore.load(context)
        }
    }

    LaunchedEffect(discoveredPeers, trustedPeer) {
        val saved = trustedPeer ?: return@LaunchedEffect
        if (autoTried || sessionState.connected || sessionState.connecting) return@LaunchedEffect
        val match = discoveredPeers.firstOrNull { it.deviceId == saved.deviceId } ?: return@LaunchedEffect
        autoTried = true
        hostIp = match.host
        controlPort = match.controlPort.toString()
        udpPort = match.udpPort.toString()
        pairingToken = saved.token
        startForegroundAndConnect(match.host, match.controlPort, match.udpPort, saved.token, saved.spkiBytes())
    }

    fun scanQrAndPair() {
        runCatching {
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
                    CrashLogStore.recordError("QRScan", "QR scan failed: ${err.message}", err)
                    localStatus = "QR scan failed: ${err.message}"
                }
        }.onFailure { err ->
            CrashLogStore.recordError("QRScan", "QR scanner unavailable: ${err.message}", err)
            localStatus = "QR scanner unavailable: ${err.message}"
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
                        if (trustedPeer != null && !sessionState.connected && !sessionState.connecting) {
                            val saved = trustedPeer!!
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        startForegroundAndConnect(
                                            saved.lastIp,
                                            saved.controlPort,
                                            saved.udpPort,
                                            saved.token,
                                            saved.spkiBytes(),
                                        )
                                    },
                                ) {
                                    Text("Reconnect ${saved.hostName}")
                                }
                                OutlinedButton(
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                                    onClick = {
                                        TrustedPeerStore.clear(context)
                                        trustedPeer = null
                                        localStatus = "Forgot trusted PC."
                                    },
                                ) {
                                    Text("Forget")
                                }
                            }
                        }
                        if (discoveredPeers.isNotEmpty() && !sessionState.connected) {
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
                        if (sessionState.connecting) {
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                                onClick = { BridgeSessionManager.cancelConnect() },
                            ) {
                                Text("Cancel Pairing")
                            }
                        }
                        if (showManualIp || sessionState.connected) {
                            if (showManualIp && !sessionState.connected) {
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
                                        runCatching { context.stopService(Intent(context, ScreenShareService::class.java)) }
                                        runCatching { context.stopService(Intent(context, PeripheralBridgeService::class.java)) }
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
                        Text("Screen Quality", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            StreamQuality.entries.forEach { q ->
                                FilterChip(
                                    selected = streamQuality == q,
                                    onClick = {
                                        streamQuality = q
                                        StreamQualityPrefs.save(context, q)
                                        localStatus = "Screen quality: ${q.label} (${q.targetFps} FPS)"
                                    },
                                    label = { Text(q.label, fontSize = 11.sp) },
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FilterChip(
                                selected = includePhoneAudio,
                                onClick = {
                                    val next = !includePhoneAudio
                                    includePhoneAudio = next
                                    StreamQualityPrefs.saveIncludePhoneAudio(context, next)
                                    if (sessionState.screenShareActive) {
                                        val updateIntent = Intent(context, ScreenShareService::class.java).apply {
                                            action = ScreenShareService.ACTION_SET_AUDIO
                                            putExtra(ScreenShareService.EXTRA_INCLUDE_AUDIO, next)
                                        }
                                        runCatching { context.startService(updateIntent) }
                                    }
                                },
                                label = {
                                    Text(
                                        if (includePhoneAudio) "Include Phone Audio: ON" else "Include Phone Audio: OFF",
                                        fontSize = 11.sp,
                                    )
                                },
                            )
                        }
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = cs.secondary, contentColor = cs.onSecondary),
                            onClick = {
                                if (sessionState.screenShareActive) {
                                    runCatching { context.stopService(Intent(context, ScreenShareService::class.java)) }
                                } else if (!sessionState.connected) {
                                    localStatus = "Connect to your PC before sharing your screen."
                                } else if (
                                    includePhoneAudio &&
                                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                                    ContextCompat.checkSelfPermission(
                                        context,
                                        Manifest.permission.RECORD_AUDIO,
                                    ) != PackageManager.PERMISSION_GRANTED
                                ) {
                                    runCatching { screenAudioPermLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                                } else {
                                    runCatching {
                                        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                                        screenShareLauncher.launch(mpm.createScreenCaptureIntent())
                                    }.onFailure { err ->
                                        val msg = "Unable to open screen share prompt: ${err.message}"
                                        CrashLogStore.recordError("ScreenShare", msg, err)
                                        localStatus = msg
                                    }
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
                                    } else if (!sessionState.connected) {
                                        localStatus = "Connect to your PC before starting Webcam."
                                    } else {
                                        runCatching { cameraPermLauncher.launch(Manifest.permission.CAMERA) }
                                            .onFailure { err ->
                                                CrashLogStore.recordError("Webcam", "Permission launch failed: ${err.message}", err)
                                                localStatus = "Camera prompt failed: ${err.message}"
                                            }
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
                                    BridgeSessionManager.setCameraFront(nextFront)
                                    if (sessionState.webcamActive) {
                                        BridgeSessionManager.startWebcam(context, nextFront)
                                    } else {
                                        localStatus = "Camera set to ${if (nextFront) "Front" else "Rear"}"
                                    }
                                },
                            ) { Text(if (sessionState.cameraFront) "Front" else "Rear") }
                            Button(
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    if (sessionState.micActive) {
                                        BridgeSessionManager.stopMic()
                                    } else if (!sessionState.connected) {
                                        localStatus = "Connect to your PC before starting Mic."
                                    } else {
                                        runCatching { micPermLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                                            .onFailure { err ->
                                                CrashLogStore.recordError("Mic", "Permission launch failed: ${err.message}", err)
                                                localStatus = "Mic prompt failed: ${err.message}"
                                            }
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
                                    BridgeSessionManager.queueLocalBiometricTest(
                                        "Verify with Pattern, PIN, Password, or Biometrics",
                                    )
                                },
                            ) { Text("Verify Lock") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                                onClick = {
                                    runCatching {
                                        val mgr = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        val clip = mgr.primaryClip
                                        val text = if (clip != null && clip.itemCount > 0) {
                                            clip.getItemAt(0)?.coerceToText(context)?.toString()
                                        } else {
                                            null
                                        }
                                        if (!text.isNullOrEmpty()) {
                                            localStatus = ""
                                            BridgeSessionManager.sendClipboard(text)
                                        } else {
                                            localStatus = "Clipboard is empty."
                                        }
                                    }.onFailure { err ->
                                        CrashLogStore.recordError("Clipboard", "Clipboard read failed: ${err.message}", err)
                                        localStatus = "Clipboard error: ${err.message}"
                                    }
                                },
                            ) { Text("Send Clip") }
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                                onClick = {
                                    if (!sessionState.connected) {
                                        localStatus = "Connect to your PC before sending files."
                                    } else {
                                        runCatching { filePicker.launch(arrayOf("*/*")) }
                                            .onFailure { err ->
                                                CrashLogStore.recordError("FileSend", "File picker failed: ${err.message}", err)
                                                localStatus = "File picker error: ${err.message}"
                                            }
                                    }
                                },
                            ) { Text("Send File") }
                        }
                        if (BuildConfig.SCREEN_CONTROL_SUPPORTED) {
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                                onClick = {
                                    runCatching {
                                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                    }.onFailure { err ->
                                        CrashLogStore.recordError("ScreenControl", "Settings open failed: ${err.message}", err)
                                        localStatus = "Could not open Accessibility settings."
                                    }
                                },
                            ) { Text("Enable Screen Control (PC → Phone)") }
                        }
                        if (BuildConfig.NOTIFICATIONS_SUPPORTED) {
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                                onClick = {
                                    runCatching {
                                        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                                    }.onFailure { err ->
                                        CrashLogStore.recordError("Notifications", "Settings open failed: ${err.message}", err)
                                        localStatus = "Could not open Notification Access settings."
                                    }
                                },
                            ) { Text("Enable Notification Mirroring") }
                        }
                    }
                }
            }

            val controlCard: @Composable () -> Unit = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = {
                                fullscreenActive = true
                                onSetImmersive(true)
                                onSetLandscape(fsConfig.lockLandscape)
                                if (fsConfig.showDesktopScreen) {
                                    BridgeSessionManager.requestDesktopStream(true)
                                    BridgeSessionManager.requestPcAudioStream(fsConfig.pcAudioEnabled)
                                }
                            },
                        ) { Text("Fullscreen") }
                        listOf(
                            FullscreenPreset.FULL_TOUCHPAD,
                            FullscreenPreset.FULL_KEYBOARD,
                            FullscreenPreset.SPLIT_KB_TOUCHPAD,
                            FullscreenPreset.DESKTOP_ONLY,
                            FullscreenPreset.DESKTOP_TOUCHPAD,
                            FullscreenPreset.DESKTOP_ALL,
                        ).forEach { preset ->
                            FilterChip(
                                selected = fsConfig.preset == preset,
                                onClick = {
                                    fsConfig = FullscreenPrefs.applyPreset(fsConfig, preset)
                                    FullscreenPrefs.save(context, fsConfig)
                                },
                                label = { Text(preset.shortLabel, fontSize = 11.sp) },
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

            val errorLogCard: @Composable () -> Unit = {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Error & Crash Log", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                                    onClick = {
                                        runCatching {
                                            val mgr = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                            mgr.setPrimaryClip(ClipData.newPlainText("MobiDock Log", crashLogText))
                                            localStatus = "Error log copied."
                                        }
                                    },
                                ) { Text("Copy", fontSize = 12.sp) }
                                OutlinedButton(
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                                    onClick = { CrashLogStore.clear() },
                                ) { Text("Clear", fontSize = 12.sp) }
                            }
                        }
                        Text(
                            text = if (crashLogText.isBlank()) "No errors recorded." else crashLogText,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = cs.onSurfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 220.dp)
                                .verticalScroll(rememberScrollState())
                                .clip(RoundedCornerShape(8.dp))
                                .background(cs.surfaceVariant)
                                .padding(8.dp),
                        )
                    }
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

            val footerButtons: @Composable () -> Unit = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                        onClick = { showAbout = !showAbout },
                    ) { Text(if (showAbout) "Hide Credits" else "About & Credits") }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = if (hasUnreadError) MaterialTheme.colorScheme.error else cs.onSurface,
                        ),
                        onClick = {
                            showCrashLog = !showCrashLog
                            if (showCrashLog) CrashLogStore.markViewed()
                        },
                    ) {
                        Text(
                            if (showCrashLog) {
                                "Hide Log"
                            } else if (hasUnreadError) {
                                "Error Log (!)"
                            } else {
                                "Error Log"
                            },
                        )
                    }
                }
                if (showCrashLog) errorLogCard()
                if (showAbout) aboutCard()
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
                            footerButtons()
                        }
                    }
                } else {
                    pairingCard()
                    toolsAndMediaCard()
                    controlCard()
                    footerButtons()
                }
            }
        }
    }
}
