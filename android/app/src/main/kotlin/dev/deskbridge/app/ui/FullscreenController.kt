package dev.deskbridge.app.ui

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.deskbridge.app.media.DesktopScaleMode
import dev.deskbridge.app.media.DesktopStreamView
import dev.deskbridge.app.media.DesktopZoomState
import dev.deskbridge.app.media.PcScreenInputMode
import dev.deskbridge.protocol.InputPacket
import dev.deskbridge.protocol.InputPacketKind
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

enum class FullscreenPreset(val label: String, val shortLabel: String) {
    FULL_TOUCHPAD("Full Touchpad", "Pad"),
    FULL_KEYBOARD("Full Keyboard", "Keys"),
    SPLIT_KB_TOUCHPAD("Keyboard + Pad", "Split"),
    DESKTOP_ONLY("PC Screen", "Screen"),
    DESKTOP_TOUCHPAD("Screen + Pad", "Scr+Pad"),
    DESKTOP_ALL("Screen + All", "Scr+All"),
    CUSTOM("Custom", "Custom"),
}

data class FullscreenLayoutConfig(
    val preset: FullscreenPreset = FullscreenPreset.SPLIT_KB_TOUCHPAD,
    val showDesktopScreen: Boolean = false,
    val showTouchpad: Boolean = true,
    val showMouseButtons: Boolean = true,
    val showFullKeyboard: Boolean = true,
    val showShortcuts: Boolean = false,
    val showArrowPad: Boolean = true,
    val showMediaControls: Boolean = false,
    val lockLandscape: Boolean = false,
    val dragLock: Boolean = false,
    val pcInputMode: PcScreenInputMode = PcScreenInputMode.TOUCH,
    val pcScaleMode: DesktopScaleMode = DesktopScaleMode.FIT,
    val pcAudioEnabled: Boolean = true,
)

object FullscreenPrefs {
    private const val PREF_NAME = "mobidock_fullscreen_prefs"

    fun load(context: Context): FullscreenLayoutConfig {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val presetName = sp.getString("preset", FullscreenPreset.SPLIT_KB_TOUCHPAD.name)
        val preset = runCatching { FullscreenPreset.valueOf(presetName!!) }
            .getOrDefault(FullscreenPreset.SPLIT_KB_TOUCHPAD)
        val inputModeName = sp.getString("pcInputMode", PcScreenInputMode.TOUCH.name)
        val pcInputMode = runCatching { PcScreenInputMode.valueOf(inputModeName!!) }
            .getOrDefault(PcScreenInputMode.TOUCH)
        val scaleModeName = sp.getString("pcScaleMode", DesktopScaleMode.FIT.name)
        val pcScaleMode = runCatching { DesktopScaleMode.valueOf(scaleModeName!!) }
            .getOrDefault(DesktopScaleMode.FIT)
        return FullscreenLayoutConfig(
            preset = preset,
            showDesktopScreen = sp.getBoolean("showDesktopScreen", false),
            showTouchpad = sp.getBoolean("showTouchpad", true),
            showMouseButtons = sp.getBoolean("showMouseButtons", true),
            showFullKeyboard = sp.getBoolean("showFullKeyboard", true),
            showShortcuts = sp.getBoolean("showShortcuts", false),
            showArrowPad = sp.getBoolean("showArrowPad", true),
            showMediaControls = sp.getBoolean("showMediaControls", false),
            lockLandscape = sp.getBoolean("lockLandscape", false),
            dragLock = sp.getBoolean("dragLock", false),
            pcInputMode = pcInputMode,
            pcScaleMode = pcScaleMode,
            pcAudioEnabled = sp.getBoolean("pcAudioEnabled", true),
        )
    }

    fun save(context: Context, cfg: FullscreenLayoutConfig) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putString("preset", cfg.preset.name)
            .putBoolean("showDesktopScreen", cfg.showDesktopScreen)
            .putBoolean("showTouchpad", cfg.showTouchpad)
            .putBoolean("showMouseButtons", cfg.showMouseButtons)
            .putBoolean("showFullKeyboard", cfg.showFullKeyboard)
            .putBoolean("showShortcuts", cfg.showShortcuts)
            .putBoolean("showArrowPad", cfg.showArrowPad)
            .putBoolean("showMediaControls", cfg.showMediaControls)
            .putBoolean("lockLandscape", cfg.lockLandscape)
            .putBoolean("dragLock", cfg.dragLock)
            .putString("pcInputMode", cfg.pcInputMode.name)
            .putString("pcScaleMode", cfg.pcScaleMode.name)
            .putBoolean("pcAudioEnabled", cfg.pcAudioEnabled)
            .apply()
    }

    fun applyPreset(base: FullscreenLayoutConfig, preset: FullscreenPreset): FullscreenLayoutConfig =
        when (preset) {
            FullscreenPreset.FULL_TOUCHPAD -> base.copy(
                preset = preset,
                showDesktopScreen = false,
                showTouchpad = true,
                showMouseButtons = true,
                showFullKeyboard = false,
                showShortcuts = false,
                showArrowPad = false,
                showMediaControls = false,
            )
            FullscreenPreset.FULL_KEYBOARD -> base.copy(
                preset = preset,
                showDesktopScreen = false,
                showTouchpad = false,
                showMouseButtons = false,
                showFullKeyboard = true,
                showShortcuts = true,
                showArrowPad = true,
                showMediaControls = false,
            )
            FullscreenPreset.SPLIT_KB_TOUCHPAD -> base.copy(
                preset = preset,
                showDesktopScreen = false,
                showTouchpad = true,
                showMouseButtons = true,
                showFullKeyboard = true,
                showShortcuts = false,
                showArrowPad = false,
                showMediaControls = false,
            )
            FullscreenPreset.DESKTOP_ONLY -> base.copy(
                preset = preset,
                showDesktopScreen = true,
                showTouchpad = false,
                showMouseButtons = false,
                showFullKeyboard = false,
                showShortcuts = false,
                showArrowPad = false,
                showMediaControls = false,
            )
            FullscreenPreset.DESKTOP_TOUCHPAD -> base.copy(
                preset = preset,
                showDesktopScreen = true,
                showTouchpad = true,
                showMouseButtons = true,
                showFullKeyboard = false,
                showShortcuts = false,
                showArrowPad = false,
                showMediaControls = false,
            )
            FullscreenPreset.DESKTOP_ALL -> base.copy(
                preset = preset,
                showDesktopScreen = true,
                showTouchpad = true,
                showMouseButtons = true,
                showFullKeyboard = true,
                showShortcuts = true,
                showArrowPad = false,
                showMediaControls = false,
            )
            FullscreenPreset.CUSTOM -> base.copy(preset = preset)
        }
}

@Composable
fun FullscreenControllerOverlay(
    config: FullscreenLayoutConfig,
    onConfigChange: (FullscreenLayoutConfig) -> Unit,
    onToggleLandscape: () -> Unit,
    onSetDesktopStream: (Boolean) -> Unit,
    onSetPcAudio: (Boolean) -> Unit = {},
    onInputPacket: (InputPacket) -> Unit,
    onTapKey: (UInt) -> Unit,
    onTapChar: (Char) -> Unit,
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    var showCustomizer by remember { mutableStateOf(false) }
    var showComboBuilder by remember { mutableStateOf(false) }
    var customShortcuts by remember { mutableStateOf(CustomShortcutStore.load(context)) }
    val pureScreenMode = config.showDesktopScreen &&
        !config.showTouchpad &&
        !config.showFullKeyboard &&
        !config.showMouseButtons &&
        !config.showArrowPad &&
        !config.showMediaControls
    var menuExpanded by remember(pureScreenMode) { mutableStateOf(!pureScreenMode) }
    var hudInteractTick by remember { mutableIntStateOf(0) }
    var zoomMode by remember { mutableStateOf(false) }
    var zoomState by remember { mutableStateOf(DesktopZoomState()) }
    var notchOffsetX by remember { mutableFloatStateOf(0f) }

    // Auto-collapse overlay HUD after 5 s of inactivity when no sub-panel is open.
    LaunchedEffect(menuExpanded, hudInteractTick, showCustomizer, showComboBuilder, pureScreenMode) {
        if (menuExpanded && pureScreenMode && !showCustomizer && !showComboBuilder) {
            delay(5_000L)
            menuExpanded = false
        }
    }

    // 3-state sticky OS modifiers (OFF -> ARMED -> LOCKED)
    var shiftState by remember { mutableStateOf(StickyModState.OFF) }
    var ctrlState by remember { mutableStateOf(StickyModState.OFF) }
    var altState by remember { mutableStateOf(StickyModState.OFF) }
    var winState by remember { mutableStateOf(StickyModState.OFF) }

    fun setModDown(vk: UInt, down: Boolean) {
        onInputPacket(
            InputPacket(kind = InputPacketKind.KEY_ACTION, buttons = if (down) 1 else 0, code = vk),
        )
    }

    fun releaseAllMods() {
        if (shiftState != StickyModState.OFF) setModDown(ShortcutDefaults.VK_SHIFT, false)
        if (ctrlState != StickyModState.OFF) setModDown(ShortcutDefaults.VK_CONTROL, false)
        if (altState != StickyModState.OFF) setModDown(ShortcutDefaults.VK_MENU, false)
        if (winState != StickyModState.OFF) setModDown(ShortcutDefaults.VK_LWIN, false)
        shiftState = StickyModState.OFF
        ctrlState = StickyModState.OFF
        altState = StickyModState.OFF
        winState = StickyModState.OFF
    }

    fun consumeArmedMods() {
        if (shiftState == StickyModState.ARMED) {
            setModDown(ShortcutDefaults.VK_SHIFT, false)
            shiftState = StickyModState.OFF
        }
        if (ctrlState == StickyModState.ARMED) {
            setModDown(ShortcutDefaults.VK_CONTROL, false)
            ctrlState = StickyModState.OFF
        }
        if (altState == StickyModState.ARMED) {
            setModDown(ShortcutDefaults.VK_MENU, false)
            altState = StickyModState.OFF
        }
        if (winState == StickyModState.ARMED) {
            setModDown(ShortcutDefaults.VK_LWIN, false)
            winState = StickyModState.OFF
        }
    }

    fun sendKeyWithMods(vk: UInt) {
        onTapKey(vk)
        consumeArmedMods()
    }

    fun sendCharWithMods(ch: Char) {
        val hasOsMod = ctrlState != StickyModState.OFF ||
            altState != StickyModState.OFF ||
            winState != StickyModState.OFF
        if (hasOsMod && ch.isLetterOrDigit()) {
            onTapKey(ch.uppercaseChar().code.toUInt())
        } else {
            val outCh = if (shiftState != StickyModState.OFF && ch.isLetter()) {
                ch.uppercaseChar()
            } else {
                ch
            }
            onTapChar(outCh)
        }
        consumeArmedMods()
    }

    fun toggleMod(vk: UInt, current: StickyModState, update: (StickyModState) -> Unit) {
        val next = current.nextTap()
        val wasHeld = current != StickyModState.OFF
        val isHeld = next != StickyModState.OFF
        if (isHeld && !wasHeld) setModDown(vk, true)
        if (!isHeld && wasHeld) setModDown(vk, false)
        update(next)
    }

    DisposableEffect(Unit) {
        onDispose { releaseAllMods() }
    }

    val outerBg = if (config.showDesktopScreen && !config.showTouchpad && !config.showFullKeyboard) {
        Color.Black
    } else {
        cs.background
    }
    val outerModifier = if (pureScreenMode) {
        Modifier
            .fillMaxSize()
            .background(Color.Black)
    } else {
        Modifier
            .fillMaxSize()
            .background(outerBg)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 6.dp, vertical = 4.dp)
    }

    Box(modifier = outerModifier) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(if (pureScreenMode) 0.dp else 6.dp),
        ) {
            if (!pureScreenMode && config.showShortcuts) {
                ShortcutStrip(
                    combos = customShortcuts + ShortcutDefaults.builtIns,
                    onRun = { combo ->
                        releaseAllMods()
                        ShortcutDefaults.dispatchCombo(combo, onInputPacket)
                    },
                    onRemoveCustom = { id ->
                        val updated = customShortcuts.filterNot { it.id == id }
                        customShortcuts = updated
                        CustomShortcutStore.save(context, updated)
                    },
                )
            }

            BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val isWide = maxWidth > maxHeight
            val showPadOrKeys = config.showTouchpad || config.showFullKeyboard

            if (isWide && config.showDesktopScreen && showPadOrKeys) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DesktopStreamView(
                        modifier = Modifier.weight(1.25f).fillMaxHeight(),
                        inputMode = config.pcInputMode,
                        scaleMode = config.pcScaleMode,
                        zoomMode = zoomMode,
                        zoomState = zoomState,
                        onZoomStateChange = { zoomState = it },
                        dragLockEnabled = config.dragLock,
                        onInputPacket = onInputPacket,
                    )
                    Column(
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (config.showTouchpad) {
                            RawTouchpadArea(
                                onInputPacket = { pkt ->
                                    onInputPacket(pkt)
                                    if (pkt.kind == InputPacketKind.MOUSE_BUTTON && pkt.buttons == 0) {
                                        consumeArmedMods()
                                    }
                                },
                                dragLockEnabled = config.dragLock,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(if (config.showFullKeyboard) 0.7f else 1f),
                            )
                        }
                        if (config.showMouseButtons) {
                            MouseClickRow { pkt ->
                                onInputPacket(pkt)
                                if (pkt.buttons == 0) consumeArmedMods()
                            }
                        }
                        if (config.showFullKeyboard) {
                            FullKeyboardDeck(
                                shiftState = shiftState,
                                ctrlState = ctrlState,
                                altState = altState,
                                winState = winState,
                                onToggleShift = { toggleMod(ShortcutDefaults.VK_SHIFT, shiftState) { shiftState = it } },
                                onToggleCtrl = { toggleMod(ShortcutDefaults.VK_CONTROL, ctrlState) { ctrlState = it } },
                                onToggleAlt = { toggleMod(ShortcutDefaults.VK_MENU, altState) { altState = it } },
                                onToggleWin = { toggleMod(ShortcutDefaults.VK_LWIN, winState) { winState = it } },
                                showArrows = config.showArrowPad,
                                showMedia = config.showMediaControls,
                                onTapKey = ::sendKeyWithMods,
                                onTapChar = ::sendCharWithMods,
                                modifier = Modifier.fillMaxWidth().weight(1f),
                            )
                        }
                    }
                }
            } else if (isWide && config.showTouchpad && config.showFullKeyboard) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FullKeyboardDeck(
                        shiftState = shiftState,
                        ctrlState = ctrlState,
                        altState = altState,
                        winState = winState,
                        onToggleShift = { toggleMod(ShortcutDefaults.VK_SHIFT, shiftState) { shiftState = it } },
                        onToggleCtrl = { toggleMod(ShortcutDefaults.VK_CONTROL, ctrlState) { ctrlState = it } },
                        onToggleAlt = { toggleMod(ShortcutDefaults.VK_MENU, altState) { altState = it } },
                        onToggleWin = { toggleMod(ShortcutDefaults.VK_LWIN, winState) { winState = it } },
                        showArrows = config.showArrowPad,
                        showMedia = config.showMediaControls,
                        onTapKey = ::sendKeyWithMods,
                        onTapChar = ::sendCharWithMods,
                        modifier = Modifier.weight(1.1f).fillMaxHeight(),
                    )
                    Column(
                        modifier = Modifier.weight(0.9f).fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        RawTouchpadArea(
                            onInputPacket = { pkt ->
                                onInputPacket(pkt)
                                if (pkt.kind == InputPacketKind.MOUSE_BUTTON && pkt.buttons == 0) {
                                    consumeArmedMods()
                                }
                            },
                            dragLockEnabled = config.dragLock,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                        )
                        if (config.showMouseButtons) {
                            MouseClickRow { pkt ->
                                onInputPacket(pkt)
                                if (pkt.buttons == 0) consumeArmedMods()
                            }
                        }
                    }
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(if (pureScreenMode) 0.dp else 6.dp),
                ) {
                    if (config.showDesktopScreen) {
                        DesktopStreamView(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(if (showPadOrKeys) 0.95f else 1f),
                            inputMode = config.pcInputMode,
                            scaleMode = config.pcScaleMode,
                            zoomMode = zoomMode,
                            zoomState = zoomState,
                            onZoomStateChange = { zoomState = it },
                            dragLockEnabled = config.dragLock,
                            onInputPacket = onInputPacket,
                        )
                    }
                    if (config.showTouchpad) {
                        RawTouchpadArea(
                            onInputPacket = { pkt ->
                                onInputPacket(pkt)
                                if (pkt.kind == InputPacketKind.MOUSE_BUTTON && pkt.buttons == 0) {
                                    consumeArmedMods()
                                }
                            },
                            dragLockEnabled = config.dragLock,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(if (config.showFullKeyboard) 0.7f else 1f),
                        )
                    }
                    if (config.showMouseButtons) {
                        MouseClickRow { pkt ->
                            onInputPacket(pkt)
                            if (pkt.buttons == 0) consumeArmedMods()
                        }
                    }
                    if (config.showFullKeyboard) {
                        FullKeyboardDeck(
                            shiftState = shiftState,
                            ctrlState = ctrlState,
                            altState = altState,
                            winState = winState,
                            onToggleShift = { toggleMod(ShortcutDefaults.VK_SHIFT, shiftState) { shiftState = it } },
                            onToggleCtrl = { toggleMod(ShortcutDefaults.VK_CONTROL, ctrlState) { ctrlState = it } },
                            onToggleAlt = { toggleMod(ShortcutDefaults.VK_MENU, altState) { altState = it } },
                            onToggleWin = { toggleMod(ShortcutDefaults.VK_LWIN, winState) { winState = it } },
                            showArrows = config.showArrowPad,
                            showMedia = config.showMediaControls,
                            onTapKey = ::sendKeyWithMods,
                            onTapChar = ::sendCharWithMods,
                            modifier = Modifier.fillMaxWidth().weight(1f),
                        )
                    } else {
                        if (config.showArrowPad) ArrowPadRow(::sendKeyWithMods)
                        if (config.showMediaControls) MediaControlsRow(::sendKeyWithMods)
                    }
                }
            }
        }
        }

        // Draggable top-edge notch pill to open/hide controls & quick-lock Zoom/Pan.
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .offset { IntOffset(notchOffsetX.roundToInt(), 0) }
                .padding(top = if (pureScreenMode) 4.dp else 0.dp)
                .pointerInput(Unit) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        notchOffsetX = (notchOffsetX + dragAmount.x).coerceIn(-360f, 360f)
                    }
                },
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                color = Color(0xFF0F172A).copy(alpha = if (menuExpanded) 0.90f else 0.45f),
                shape = RoundedCornerShape(999.dp),
                modifier = Modifier
                    .clickable {
                        menuExpanded = !menuExpanded
                        hudInteractTick += 1
                    },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .width(24.dp)
                            .height(3.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color.White.copy(alpha = 0.85f)),
                    )
                    Text(
                        text = if (menuExpanded) "Hide" else "Menu",
                        color = Color.White,
                        fontSize = 10.sp,
                    )
                }
            }

            if (config.showDesktopScreen) {
                Surface(
                    color = if (zoomMode) {
                        Color(0xFF2563EB).copy(alpha = 0.92f)
                    } else {
                        Color(0xFF0F172A).copy(alpha = 0.45f)
                    },
                    shape = RoundedCornerShape(999.dp),
                    modifier = Modifier.clickable {
                        zoomMode = !zoomMode
                        hudInteractTick += 1
                    },
                ) {
                    Text(
                        text = if (zoomMode) "Zoom ON • Control OFF" else "Zoom",
                        color = Color.White,
                        fontSize = 10.sp,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }

                if (zoomState.scale > 1.05f) {
                    Surface(
                        color = Color(0xFF0F172A).copy(alpha = 0.72f),
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.clickable {
                            zoomState = DesktopZoomState()
                            zoomMode = false
                        },
                    ) {
                        Text(
                            text = "1×",
                            color = Color.White,
                            fontSize = 10.sp,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }

        // Collapsible overlay HUD floats above the video without resizing/reflowing the stream.
        AnimatedVisibility(
            visible = menuExpanded,
            enter = fadeIn() + slideInVertically { -it / 2 },
            exit = fadeOut() + slideOutVertically { -it / 2 },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.displayCutout)
                .padding(top = 34.dp, start = 8.dp, end = 8.dp),
        ) {
            Surface(
                color = cs.surface.copy(alpha = 0.96f),
                shape = RoundedCornerShape(16.dp),
                shadowElevation = 8.dp,
                tonalElevation = 4.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, cs.outline.copy(alpha = 0.4f), RoundedCornerShape(16.dp)),
            ) {
                Column(
                    modifier = Modifier
                        .padding(8.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = {
                                releaseAllMods()
                                onExit()
                            },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) { Text("Exit", fontSize = 11.sp) }
                        FilterChip(
                            selected = config.showDesktopScreen,
                            onClick = {
                                val nextOn = !config.showDesktopScreen
                                val next = config.copy(
                                    preset = FullscreenPreset.CUSTOM,
                                    showDesktopScreen = nextOn,
                                )
                                onConfigChange(next)
                                onSetDesktopStream(nextOn)
                                hudInteractTick += 1
                            },
                            label = { Text(if (config.showDesktopScreen) "Screen: ON" else "Screen: OFF", fontSize = 11.sp) },
                        )
                        if (config.showDesktopScreen) {
                            PcScreenInputMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = !zoomMode && config.pcInputMode == mode,
                                    onClick = {
                                        zoomMode = false
                                        onConfigChange(config.copy(pcInputMode = mode))
                                        hudInteractTick += 1
                                    },
                                    label = { Text(mode.shortLabel, fontSize = 11.sp) },
                                )
                            }
                            FilterChip(
                                selected = config.pcScaleMode == DesktopScaleMode.FILL,
                                onClick = {
                                    val nextScale = if (config.pcScaleMode == DesktopScaleMode.FIT) {
                                        DesktopScaleMode.FILL
                                    } else {
                                        DesktopScaleMode.FIT
                                    }
                                    zoomState = DesktopZoomState()
                                    onConfigChange(config.copy(pcScaleMode = nextScale))
                                    hudInteractTick += 1
                                },
                                label = { Text(config.pcScaleMode.label, fontSize = 11.sp) },
                            )
                            FilterChip(
                                selected = config.pcAudioEnabled,
                                onClick = {
                                    val nextAudio = !config.pcAudioEnabled
                                    onConfigChange(config.copy(pcAudioEnabled = nextAudio))
                                    onSetPcAudio(nextAudio)
                                    hudInteractTick += 1
                                },
                                label = {
                                    Text(
                                        if (config.pcAudioEnabled) "PC Audio: ON" else "PC Audio: OFF",
                                        fontSize = 11.sp,
                                    )
                                },
                            )
                        }
                        if (config.showTouchpad || config.pcInputMode == PcScreenInputMode.TRACKPAD) {
                            FilterChip(
                                selected = config.dragLock,
                                onClick = {
                                    onConfigChange(config.copy(dragLock = !config.dragLock))
                                    hudInteractTick += 1
                                },
                                label = { Text("Drag Lock", fontSize = 11.sp) },
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                showCustomizer = !showCustomizer
                                hudInteractTick += 1
                            },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) { Text(if (showCustomizer) "Done" else "Layout", fontSize = 11.sp) }
                        OutlinedButton(
                            onClick = {
                                showComboBuilder = !showComboBuilder
                                hudInteractTick += 1
                            },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) { Text(if (showComboBuilder) "Hide Combo" else "+ Combo", fontSize = 11.sp) }
                        OutlinedButton(
                            onClick = {
                                onToggleLandscape()
                                hudInteractTick += 1
                            },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) { Text(if (config.lockLandscape) "Portrait" else "Land", fontSize = 11.sp) }
                    }

                    if (showCustomizer) {
                        FullscreenCustomizerPanel(
                            config = config,
                            onConfigChange = { next ->
                                val screenChanged = next.showDesktopScreen != config.showDesktopScreen
                                onConfigChange(next)
                                if (screenChanged) onSetDesktopStream(next.showDesktopScreen)
                                hudInteractTick += 1
                            },
                        )
                    }

                    if (config.showShortcuts || showComboBuilder || pureScreenMode) {
                        ShortcutStrip(
                            combos = customShortcuts + ShortcutDefaults.builtIns,
                            onRun = { combo ->
                                releaseAllMods()
                                ShortcutDefaults.dispatchCombo(combo, onInputPacket)
                                hudInteractTick += 1
                            },
                            onRemoveCustom = { id ->
                                val updated = customShortcuts.filterNot { it.id == id }
                                customShortcuts = updated
                                CustomShortcutStore.save(context, updated)
                                hudInteractTick += 1
                            },
                        )
                    }

                    if (showComboBuilder) {
                        ComboBuilderPanel(
                            onSend = { combo ->
                                releaseAllMods()
                                ShortcutDefaults.dispatchCombo(combo, onInputPacket)
                                hudInteractTick += 1
                            },
                            onPin = { combo ->
                                val updated = (listOf(combo) + customShortcuts).take(12)
                                customShortcuts = updated
                                CustomShortcutStore.save(context, updated)
                                hudInteractTick += 1
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FullscreenCustomizerPanel(
    config: FullscreenLayoutConfig,
    onConfigChange: (FullscreenLayoutConfig) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FullscreenPreset.entries.forEach { preset ->
                    FilterChip(
                        selected = config.preset == preset,
                        onClick = { onConfigChange(FullscreenPrefs.applyPreset(config, preset)) },
                        label = { Text(preset.shortLabel, fontSize = 11.sp) },
                    )
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                ToggleItem("PC Screen", config.showDesktopScreen) {
                    onConfigChange(config.copy(preset = FullscreenPreset.CUSTOM, showDesktopScreen = it))
                }
                ToggleItem("Touchpad", config.showTouchpad) {
                    onConfigChange(config.copy(preset = FullscreenPreset.CUSTOM, showTouchpad = it))
                }
                ToggleItem("Clicks", config.showMouseButtons) {
                    onConfigChange(config.copy(preset = FullscreenPreset.CUSTOM, showMouseButtons = it))
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                ToggleItem("Keyboard", config.showFullKeyboard) {
                    onConfigChange(config.copy(preset = FullscreenPreset.CUSTOM, showFullKeyboard = it))
                }
                ToggleItem("Shortcuts", config.showShortcuts) {
                    onConfigChange(config.copy(preset = FullscreenPreset.CUSTOM, showShortcuts = it))
                }
                ToggleItem("Arrows", config.showArrowPad) {
                    onConfigChange(config.copy(preset = FullscreenPreset.CUSTOM, showArrowPad = it))
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                ToggleItem("Media Keys", config.showMediaControls) {
                    onConfigChange(config.copy(preset = FullscreenPreset.CUSTOM, showMediaControls = it))
                }
            }
        }
    }
}

@Composable
private fun ShortcutStrip(
    combos: List<ShortcutCombo>,
    onRun: (ShortcutCombo) -> Unit,
    onRemoveCustom: (String) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        combos.forEach { combo ->
            val isCustom = combo.id.startsWith("c_")
            OutlinedButton(
                modifier = Modifier.height(32.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                onClick = { onRun(combo) },
            ) {
                Text(if (isCustom) "${combo.label} ★" else combo.label, fontSize = 11.sp, maxLines = 1)
            }
            if (isCustom) {
                OutlinedButton(
                    modifier = Modifier.height(32.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.error),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    onClick = { onRemoveCustom(combo.id) },
                ) { Text("×", fontSize = 12.sp) }
            }
        }
    }
}

@Composable
private fun ComboBuilderPanel(
    onSend: (ShortcutCombo) -> Unit,
    onPin: (ShortcutCombo) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    var useCtrl by remember { mutableStateOf(true) }
    var useShift by remember { mutableStateOf(false) }
    var useAlt by remember { mutableStateOf(false) }
    var useWin by remember { mutableStateOf(false) }
    var selectedKey by remember { mutableStateOf("C" to 'C'.code.toUInt()) }

    val previewLabel = ShortcutDefaults.formatLabel(useCtrl, useShift, useAlt, useWin, selectedKey.first)
    fun buildCombo(prefix: String): ShortcutCombo = ShortcutCombo(
        id = "${prefix}_${System.currentTimeMillis()}",
        label = previewLabel,
        ctrl = useCtrl,
        shift = useShift,
        alt = useAlt,
        win = useWin,
        keyLabel = selectedKey.first,
        vkCode = selectedKey.second,
    )

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Build Shortcut: $previewLabel", style = MaterialTheme.typography.labelMedium, color = cs.onSurface)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(selected = useCtrl, onClick = { useCtrl = !useCtrl }, label = { Text("Ctrl", fontSize = 11.sp) })
                FilterChip(selected = useShift, onClick = { useShift = !useShift }, label = { Text("Shift", fontSize = 11.sp) })
                FilterChip(selected = useAlt, onClick = { useAlt = !useAlt }, label = { Text("Alt", fontSize = 11.sp) })
                FilterChip(selected = useWin, onClick = { useWin = !useWin }, label = { Text("Win", fontSize = 11.sp) })
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ShortcutDefaults.selectableKeys.forEach { pair ->
                    FilterChip(
                        selected = selectedKey.first == pair.first,
                        onClick = { selectedKey = pair },
                        label = { Text(pair.first, fontSize = 11.sp) },
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    modifier = Modifier.weight(1f),
                    onClick = { onSend(buildCombo("s")) },
                ) { Text("Send $previewLabel", fontSize = 12.sp) }
                OutlinedButton(
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                    onClick = { onPin(buildCombo("c")) },
                ) { Text("Pin", fontSize = 12.sp) }
            }
        }
    }
}

@Composable
private fun ToggleItem(label: String, checked: Boolean, onToggle: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onToggle)
        Text(label, fontSize = 11.sp)
    }
}

@Composable
fun RawTouchpadArea(
    onInputPacket: (InputPacket) -> Unit,
    modifier: Modifier = Modifier,
    dragLockEnabled: Boolean = false,
) {
    val cs = MaterialTheme.colorScheme
    var dragging by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(cs.surfaceVariant)
            .border(
                width = if (dragging) 2.5.dp else 1.dp,
                color = if (dragging) cs.primary else cs.outline,
                shape = RoundedCornerShape(14.dp),
            )
            .touchpadGestures(
                onInputPacket = onInputPacket,
                onDraggingChanged = { dragging = it },
                dragLockEnabled = dragLockEnabled,
            ),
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
                "1-finger: Move / Tap / Double-tap & drag • 2-finger: Scroll / Right"
            },
            color = if (dragging) cs.primary else cs.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
fun MouseClickRow(onInputPacket: (InputPacket) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(
            modifier = Modifier.weight(1f).height(40.dp),
            onClick = {
                onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 1))
                onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0))
            },
        ) { Text("Left Click") }
        Button(
            modifier = Modifier.weight(1f).height(40.dp),
            onClick = {
                onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 2))
                onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0))
            },
        ) { Text("Right Click") }
    }
}

@Composable
private fun StickyModButton(
    label: String,
    state: StickyModState,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val display = when (state) {
        StickyModState.OFF -> label
        StickyModState.ARMED -> "$label•"
        StickyModState.LOCKED -> "$label🔒"
    }
    if (state == StickyModState.LOCKED) {
        Button(
            modifier = modifier.height(38.dp),
            colors = ButtonDefaults.buttonColors(containerColor = cs.primary, contentColor = cs.onPrimary),
            contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp),
            onClick = onClick,
        ) { Text(display, fontSize = 10.sp, maxLines = 1) }
    } else if (state == StickyModState.ARMED) {
        Button(
            modifier = modifier.height(38.dp),
            colors = ButtonDefaults.buttonColors(containerColor = cs.secondary, contentColor = cs.onSecondary),
            contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp),
            onClick = onClick,
        ) { Text(display, fontSize = 10.sp, maxLines = 1) }
    } else {
        OutlinedButton(
            modifier = modifier.height(38.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
            contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp),
            onClick = onClick,
        ) { Text(display, fontSize = 10.sp, maxLines = 1) }
    }
}

@Composable
private fun FullKeyboardDeck(
    shiftState: StickyModState,
    ctrlState: StickyModState,
    altState: StickyModState,
    winState: StickyModState,
    onToggleShift: () -> Unit,
    onToggleCtrl: () -> Unit,
    onToggleAlt: () -> Unit,
    onToggleWin: () -> Unit,
    showArrows: Boolean,
    showMedia: Boolean,
    onTapKey: (UInt) -> Unit,
    onTapChar: (Char) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    var symbolsMode by remember { mutableStateOf(false) }

    val letterRows = remember {
        listOf(
            "1234567890".toList(),
            "qwertyuiop".toList(),
            "asdfghjkl".toList(),
            "zxcvbnm".toList(),
        )
    }
    val symbolRows = remember {
        listOf(
            listOf('!', '@', '#', '$', '%', '^', '&', '*', '(', ')'),
            listOf('-', '_', '=', '+', '[', ']', '{', '}', '\\', '|'),
            listOf(';', ':', '\'', '"', ',', '.', '<', '>', '/', '?'),
            listOf('`', '~', '€', '£', '¥', '•', '°', '…'),
        )
    }

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            listOf("Esc" to 0x1Bu, "Tab" to 0x09u, "F5" to 0x74u, "F11" to 0x7Au, "Del" to 0x2Eu, "Bksp" to 0x08u)
                .forEach { (label, vk) ->
                    OutlinedButton(
                        modifier = Modifier.weight(1f).height(36.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                        contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp),
                        onClick = { onTapKey(vk) },
                    ) { Text(label, fontSize = 11.sp, maxLines = 1) }
                }
        }

        if (symbolsMode) {
            symbolRows.forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    row.forEach { ch ->
                        OutlinedButton(
                            modifier = Modifier.weight(1f).height(38.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                            contentPadding = PaddingValues(0.dp),
                            onClick = { onTapChar(ch) },
                        ) { Text(ch.toString(), fontSize = 13.sp, maxLines = 1) }
                    }
                }
            }
        } else {
            letterRows.forEachIndexed { idx, row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (idx == 3) {
                        StickyModButton(
                            label = "⇧",
                            state = shiftState,
                            modifier = Modifier.weight(1.4f),
                            onClick = onToggleShift,
                        )
                    }
                    row.forEach { baseCh ->
                        val ch = if (shiftState != StickyModState.OFF && baseCh.isLetter()) {
                            baseCh.uppercaseChar()
                        } else {
                            baseCh
                        }
                        OutlinedButton(
                            modifier = Modifier.weight(1f).height(38.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                            contentPadding = PaddingValues(0.dp),
                            onClick = { onTapChar(ch) },
                        ) { Text(ch.toString(), fontSize = 12.sp, maxLines = 1) }
                    }
                    if (idx == 3) {
                        OutlinedButton(
                            modifier = Modifier.weight(1.1f).height(38.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                            contentPadding = PaddingValues(0.dp),
                            onClick = { onTapChar('.') },
                        ) { Text(".", fontSize = 14.sp) }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(',', '.', '-', '/', '@', ':', '!', '?').forEach { sym ->
                    OutlinedButton(
                        modifier = Modifier.weight(1f).height(34.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                        contentPadding = PaddingValues(0.dp),
                        onClick = { onTapChar(sym) },
                    ) { Text(sym.toString(), fontSize = 13.sp, maxLines = 1) }
                }
            }
        }

        // Bottom sticky modifiers + symbols toggle + Space + Enter
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Button(
                modifier = Modifier.weight(1.1f).height(38.dp),
                colors = if (symbolsMode) {
                    ButtonDefaults.buttonColors(containerColor = cs.primary, contentColor = cs.onPrimary)
                } else {
                    ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface)
                },
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp),
                onClick = { symbolsMode = !symbolsMode },
            ) { Text(if (symbolsMode) "ABC" else "?123", fontSize = 10.sp, maxLines = 1) }
            StickyModButton("Ctrl", ctrlState, Modifier.weight(0.95f), onToggleCtrl)
            StickyModButton("Win", winState, Modifier.weight(0.9f), onToggleWin)
            StickyModButton("Alt", altState, Modifier.weight(0.9f), onToggleAlt)
            OutlinedButton(
                modifier = Modifier.weight(1.9f).height(38.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                contentPadding = PaddingValues(0.dp),
                onClick = { onTapKey(0x20u) },
            ) { Text("Space", fontSize = 11.sp) }
            OutlinedButton(
                modifier = Modifier.weight(1.15f).height(38.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                contentPadding = PaddingValues(0.dp),
                onClick = { onTapKey(0x0Du) },
            ) { Text("Enter", fontSize = 11.sp) }
        }

        if (showArrows) ArrowPadRow(onTapKey)
        if (showMedia) MediaControlsRow(onTapKey)
    }
}

@Composable
private fun ArrowPadRow(onTapKey: (UInt) -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("←" to 0x25u, "↑" to 0x26u, "↓" to 0x28u, "→" to 0x27u).forEach { (label, vk) ->
            OutlinedButton(
                modifier = Modifier.weight(1f).height(36.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                contentPadding = PaddingValues(0.dp),
                onClick = { onTapKey(vk) },
            ) { Text(label, fontSize = 14.sp) }
        }
    }
}

@Composable
private fun MediaControlsRow(onTapKey: (UInt) -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(
            "Prev" to 0xB1u,
            "Play" to 0xB3u,
            "Next" to 0xB0u,
            "Vol-" to 0xAEu,
            "Vol+" to 0xAFu,
            "Mute" to 0xADu,
        ).forEach { (label, vk) ->
            OutlinedButton(
                modifier = Modifier.weight(1f).height(36.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                contentPadding = PaddingValues(0.dp),
                onClick = { onTapKey(vk) },
            ) { Text(label, fontSize = 10.sp) }
        }
    }
}
