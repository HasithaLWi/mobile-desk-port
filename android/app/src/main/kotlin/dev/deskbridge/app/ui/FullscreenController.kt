package dev.deskbridge.app.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
    onTapChar: (Char) -> Unit,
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
                            onTapChar = onTapChar,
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
                            onTapChar = onTapChar,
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
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = if (dragging) {
                "Dragging — lift finger to drop"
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
    onTapChar: (Char) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    var symbolsMode by remember { mutableStateOf(false) }
    var shiftOn by remember { mutableStateOf(false) }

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
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        // Top utility row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            listOf("Esc" to 0x1Bu, "Tab" to 0x09u, "F5" to 0x74u, "F11" to 0x7Au, "Del" to 0x2Eu, "Bksp" to 0x08u)
                .forEach { (label, vk) ->
                    OutlinedButton(
                        modifier = Modifier.weight(1f).height(38.dp),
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
                            modifier = Modifier.weight(1f).height(40.dp),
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
                        Button(
                            modifier = Modifier.weight(1.3f).height(40.dp),
                            colors = if (shiftOn) {
                                ButtonDefaults.buttonColors(containerColor = cs.primary, contentColor = cs.onPrimary)
                            } else {
                                ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface)
                            },
                            contentPadding = PaddingValues(0.dp),
                            onClick = { shiftOn = !shiftOn },
                        ) { Text("⇧", fontSize = 14.sp) }
                    }
                    row.forEach { baseCh ->
                        val ch = if (shiftOn && baseCh.isLetter()) baseCh.uppercaseChar() else baseCh
                        OutlinedButton(
                            modifier = Modifier.weight(1f).height(40.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                            contentPadding = PaddingValues(0.dp),
                            onClick = { onTapChar(ch) },
                        ) { Text(ch.toString(), fontSize = 12.sp, maxLines = 1) }
                    }
                    if (idx == 3) {
                        OutlinedButton(
                            modifier = Modifier.weight(1.2f).height(40.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                            contentPadding = PaddingValues(0.dp),
                            onClick = { onTapChar('.') },
                        ) { Text(".", fontSize = 14.sp) }
                    }
                }
            }
            // Quick punctuation strip right under letters
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(',', '.', '-', '/', '@', ':', '!', '?').forEach { sym ->
                    OutlinedButton(
                        modifier = Modifier.weight(1f).height(36.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                        contentPadding = PaddingValues(0.dp),
                        onClick = { onTapChar(sym) },
                    ) { Text(sym.toString(), fontSize = 13.sp, maxLines = 1) }
                }
            }
        }

        // Bottom modifiers + symbols toggle + Space + Enter
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Button(
                modifier = Modifier.weight(1.2f).height(40.dp),
                colors = if (symbolsMode) {
                    ButtonDefaults.buttonColors(containerColor = cs.primary, contentColor = cs.onPrimary)
                } else {
                    ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface)
                },
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp),
                onClick = { symbolsMode = !symbolsMode },
            ) { Text(if (symbolsMode) "ABC" else "?123", fontSize = 11.sp, maxLines = 1) }
            OutlinedButton(
                modifier = Modifier.weight(0.9f).height(40.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                contentPadding = PaddingValues(0.dp),
                onClick = { onTapKey(0x11u) },
            ) { Text("Ctrl", fontSize = 10.sp) }
            OutlinedButton(
                modifier = Modifier.weight(0.9f).height(40.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                contentPadding = PaddingValues(0.dp),
                onClick = { onTapKey(0x5Bu) },
            ) { Text("Win", fontSize = 10.sp) }
            OutlinedButton(
                modifier = Modifier.weight(0.9f).height(40.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                contentPadding = PaddingValues(0.dp),
                onClick = { onTapKey(0x12u) },
            ) { Text("Alt", fontSize = 10.sp) }
            OutlinedButton(
                modifier = Modifier.weight(2.0f).height(40.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                contentPadding = PaddingValues(0.dp),
                onClick = { onTapKey(0x20u) },
            ) { Text("Space", fontSize = 11.sp) }
            OutlinedButton(
                modifier = Modifier.weight(1.2f).height(40.dp),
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
