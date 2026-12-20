package dev.deskbridge.app.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.deskbridge.protocol.InputPacket
import dev.deskbridge.protocol.InputPacketKind

enum class FullscreenPreset(val label: String, val shortLabel: String) {
    FULL_TOUCHPAD("Full Touchpad", "Pad"),
    FULL_KEYBOARD("Full Keyboard", "Keys"),
    SPLIT_KB_TOUCHPAD("Keyboard + Pad", "Split"),
    CUSTOM("Custom", "Custom"),
}

data class FullscreenLayoutConfig(
    val preset: FullscreenPreset = FullscreenPreset.SPLIT_KB_TOUCHPAD,
    val showTouchpad: Boolean = true,
    val showMouseButtons: Boolean = true,
    val showFullKeyboard: Boolean = true,
    val showArrowPad: Boolean = true,
    val showMediaControls: Boolean = false,
    val lockLandscape: Boolean = false,
)

object FullscreenPrefs {
    private const val PREF_NAME = "mobidock_fullscreen_prefs"

    fun load(context: Context): FullscreenLayoutConfig {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val presetName = sp.getString("preset", FullscreenPreset.SPLIT_KB_TOUCHPAD.name)
        val preset = runCatching { FullscreenPreset.valueOf(presetName!!) }
            .getOrDefault(FullscreenPreset.SPLIT_KB_TOUCHPAD)
        return FullscreenLayoutConfig(
            preset = preset,
            showTouchpad = sp.getBoolean("showTouchpad", true),
            showMouseButtons = sp.getBoolean("showMouseButtons", true),
            showFullKeyboard = sp.getBoolean("showFullKeyboard", true),
            showArrowPad = sp.getBoolean("showArrowPad", true),
            showMediaControls = sp.getBoolean("showMediaControls", false),
            lockLandscape = sp.getBoolean("lockLandscape", false),
        )
    }

    fun save(context: Context, cfg: FullscreenLayoutConfig) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putString("preset", cfg.preset.name)
            .putBoolean("showTouchpad", cfg.showTouchpad)
            .putBoolean("showMouseButtons", cfg.showMouseButtons)
            .putBoolean("showFullKeyboard", cfg.showFullKeyboard)
            .putBoolean("showArrowPad", cfg.showArrowPad)
            .putBoolean("showMediaControls", cfg.showMediaControls)
            .putBoolean("lockLandscape", cfg.lockLandscape)
            .apply()
    }

    fun applyPreset(base: FullscreenLayoutConfig, preset: FullscreenPreset): FullscreenLayoutConfig =
        when (preset) {
            FullscreenPreset.FULL_TOUCHPAD -> base.copy(
                preset = preset,
                showTouchpad = true,
                showMouseButtons = true,
                showFullKeyboard = false,
                showArrowPad = false,
                showMediaControls = false,
            )
            FullscreenPreset.FULL_KEYBOARD -> base.copy(
                preset = preset,
                showTouchpad = false,
                showMouseButtons = false,
                showFullKeyboard = true,
                showArrowPad = true,
                showMediaControls = false,
            )
            FullscreenPreset.SPLIT_KB_TOUCHPAD -> base.copy(
                preset = preset,
                showTouchpad = true,
                showMouseButtons = true,
                showFullKeyboard = true,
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
    onInputPacket: (InputPacket) -> Unit,
    onTapKey: (UInt) -> Unit,
    onExit: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    var showCustomizer by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(cs.background)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(
                onClick = onExit,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) { Text("Exit", fontSize = 12.sp) }
            OutlinedButton(
                onClick = { showCustomizer = !showCustomizer },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) { Text(if (showCustomizer) "Done" else "Customize", fontSize = 12.sp) }
            OutlinedButton(
                onClick = onToggleLandscape,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) { Text(if (config.lockLandscape) "Portrait" else "Landscape", fontSize = 12.sp) }
            Text(
                text = config.preset.label,
                color = cs.onSurfaceVariant,
                fontSize = 12.sp,
                modifier = Modifier.padding(start = 4.dp),
            )
        }

        if (showCustomizer) {
            FullscreenCustomizerPanel(config = config, onConfigChange = onConfigChange)
        }

        BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val isWide = maxWidth > maxHeight
            if (isWide && config.showTouchpad && config.showFullKeyboard) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1.1f).fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FullKeyboardDeck(
                            showArrows = config.showArrowPad,
                            showMedia = config.showMediaControls,
                            onTapKey = onTapKey,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Column(
                        modifier = Modifier.weight(0.9f).fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        RawTouchpadArea(
                            onInputPacket = onInputPacket,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                        )
                        if (config.showMouseButtons) {
                            MouseClickRow(onInputPacket)
                        }
                    }
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (config.showTouchpad) {
                        RawTouchpadArea(
                            onInputPacket = onInputPacket,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(if (config.showFullKeyboard) 0.9f else 1f),
                        )
                    }
                    if (config.showMouseButtons) {
                        MouseClickRow(onInputPacket)
                    }
                    if (config.showFullKeyboard) {
                        FullKeyboardDeck(
                            showArrows = config.showArrowPad,
                            showMedia = config.showMediaControls,
                            onTapKey = onTapKey,
                            modifier = Modifier.fillMaxWidth().weight(1f),
                        )
                    } else {
                        if (config.showArrowPad) ArrowPadRow(onTapKey)
                        if (config.showMediaControls) MediaControlsRow(onTapKey)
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
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FullscreenPreset.entries.forEach { preset ->
                    FilterChip(
                        selected = config.preset == preset,
                        onClick = { onConfigChange(FullscreenPrefs.applyPreset(config, preset)) },
                        label = { Text(preset.shortLabel, fontSize = 12.sp) },
                    )
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                ToggleItem("Touchpad", config.showTouchpad) {
                    onConfigChange(config.copy(preset = FullscreenPreset.CUSTOM, showTouchpad = it))
                }
                ToggleItem("Clicks", config.showMouseButtons) {
                    onConfigChange(config.copy(preset = FullscreenPreset.CUSTOM, showMouseButtons = it))
                }
                ToggleItem("Keyboard", config.showFullKeyboard) {
                    onConfigChange(config.copy(preset = FullscreenPreset.CUSTOM, showFullKeyboard = it))
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                ToggleItem("Arrows", config.showArrowPad) {
                    onConfigChange(config.copy(preset = FullscreenPreset.CUSTOM, showArrowPad = it))
                }
                ToggleItem("Media Keys", config.showMediaControls) {
                    onConfigChange(config.copy(preset = FullscreenPreset.CUSTOM, showMediaControls = it))
                }
            }
        }
    }
}

@Composable
private fun ToggleItem(label: String, checked: Boolean, onToggle: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onToggle)
        Text(label, fontSize = 12.sp)
    }
}

@Composable
fun RawTouchpadArea(
    onInputPacket: (InputPacket) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(cs.surfaceVariant)
            .border(1.dp, cs.outline, RoundedCornerShape(14.dp))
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
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                        if (active == 0) break
                    }
                    if (!moved) {
                        val btn = if (maxPointers >= 2) 2 else 1
                        onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = btn))
                        onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0))
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "1-finger: Move / Tap Left • 2-finger: Scroll / Tap Right",
            color = cs.onSurfaceVariant,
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
            modifier = Modifier.weight(1f).height(42.dp),
            onClick = {
                onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 1))
                onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0))
            },
        ) { Text("Left Click") }
        Button(
            modifier = Modifier.weight(1f).height(42.dp),
            onClick = {
                onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 2))
                onInputPacket(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0))
            },
        ) { Text("Right Click") }
    }
}

@Composable
private fun FullKeyboardDeck(
    showArrows: Boolean,
    showMedia: Boolean,
    onTapKey: (UInt) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val rows = remember {
        listOf(
            listOf("Esc" to 0x1Bu, "Tab" to 0x09u, "F5" to 0x74u, "F11" to 0x7Au, "Del" to 0x2Eu, "Bksp" to 0x08u),
            "1234567890".map { it.toString() to it.code.toUInt() },
            "QWERTYUIOP".map { it.toString() to it.code.toUInt() },
            "ASDFGHJKL".map { it.toString() to it.code.toUInt() },
            "ZXCVBNM".map { it.toString() to it.code.toUInt() },
            listOf("Ctrl" to 0x11u, "Win" to 0x5Bu, "Alt" to 0x12u, "Space" to 0x20u, "Enter" to 0x0Du),
        )
    }

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        rows.forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                row.forEach { (label, vk) ->
                    val weight = if (label == "Space") 2.4f else 1f
                    OutlinedButton(
                        modifier = Modifier.weight(weight).height(40.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                        contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp),
                        onClick = { onTapKey(vk) },
                    ) {
                        Text(label, fontSize = 11.sp, maxLines = 1)
                    }
                }
            }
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
                modifier = Modifier.weight(1f).height(38.dp),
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
                modifier = Modifier.weight(1f).height(38.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                contentPadding = PaddingValues(0.dp),
                onClick = { onTapKey(vk) },
            ) { Text(label, fontSize = 10.sp) }
        }
    }
}
