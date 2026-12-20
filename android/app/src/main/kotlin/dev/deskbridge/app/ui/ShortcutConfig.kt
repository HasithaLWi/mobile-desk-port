package dev.deskbridge.app.ui

import android.content.Context
import dev.deskbridge.protocol.InputPacket
import dev.deskbridge.protocol.InputPacketKind

enum class StickyModState {
    OFF,
    ARMED,
    LOCKED;

    fun nextTap(): StickyModState = when (this) {
        OFF -> ARMED
        ARMED -> LOCKED
        LOCKED -> OFF
    }
}

data class ShortcutCombo(
    val id: String,
    val label: String,
    val ctrl: Boolean = false,
    val shift: Boolean = false,
    val alt: Boolean = false,
    val win: Boolean = false,
    val keyLabel: String,
    val vkCode: UInt,
)

object ShortcutDefaults {
    const val VK_SHIFT: UInt = 0x10u
    const val VK_CONTROL: UInt = 0x11u
    const val VK_MENU: UInt = 0x12u
    const val VK_LWIN: UInt = 0x5Bu

    val builtIns: List<ShortcutCombo> = listOf(
        ShortcutCombo("b_copy", "Ctrl+C", ctrl = true, keyLabel = "C", vkCode = 'C'.code.toUInt()),
        ShortcutCombo("b_paste", "Ctrl+V", ctrl = true, keyLabel = "V", vkCode = 'V'.code.toUInt()),
        ShortcutCombo("b_cut", "Ctrl+X", ctrl = true, keyLabel = "X", vkCode = 'X'.code.toUInt()),
        ShortcutCombo("b_undo", "Ctrl+Z", ctrl = true, keyLabel = "Z", vkCode = 'Z'.code.toUInt()),
        ShortcutCombo("b_redo", "Ctrl+Y", ctrl = true, keyLabel = "Y", vkCode = 'Y'.code.toUInt()),
        ShortcutCombo("b_all", "Ctrl+A", ctrl = true, keyLabel = "A", vkCode = 'A'.code.toUInt()),
        ShortcutCombo("b_save", "Ctrl+S", ctrl = true, keyLabel = "S", vkCode = 'S'.code.toUInt()),
        ShortcutCombo("b_close_tab", "Ctrl+W", ctrl = true, keyLabel = "W", vkCode = 'W'.code.toUInt()),
        ShortcutCombo("b_new_tab", "Ctrl+T", ctrl = true, keyLabel = "T", vkCode = 'T'.code.toUInt()),
        ShortcutCombo("b_alttab", "Alt+Tab", alt = true, keyLabel = "Tab", vkCode = 0x09u),
        ShortcutCombo("b_altf4", "Alt+F4", alt = true, keyLabel = "F4", vkCode = 0x73u),
        ShortcutCombo("b_wind", "Win+D", win = true, keyLabel = "D", vkCode = 'D'.code.toUInt()),
        ShortcutCombo("b_taskmgr", "Ctrl+Shift+Esc", ctrl = true, shift = true, keyLabel = "Esc", vkCode = 0x1Bu),
        ShortcutCombo("b_snip", "Win+Shift+S", win = true, shift = true, keyLabel = "S", vkCode = 'S'.code.toUInt()),
    )

    val selectableKeys: List<Pair<String, UInt>> = buildList {
        ('A'..'Z').forEach { add(it.toString() to it.code.toUInt()) }
        ('0'..'9').forEach { add(it.toString() to it.code.toUInt()) }
        (1..12).forEach { add("F$it" to (0x6F + it).toUInt()) }
        add("Enter" to 0x0Du)
        add("Tab" to 0x09u)
        add("Esc" to 0x1Bu)
        add("Space" to 0x20u)
        add("Bksp" to 0x08u)
        add("Del" to 0x2Eu)
        add("Home" to 0x24u)
        add("End" to 0x23u)
        add("PgUp" to 0x21u)
        add("PgDn" to 0x22u)
        add("←" to 0x25u)
        add("↑" to 0x26u)
        add("↓" to 0x28u)
        add("→" to 0x27u)
        add("." to 0xBEu)
        add("," to 0xBCu)
        add("/" to 0xBFu)
        add("-" to 0xBDu)
        add("=" to 0xBBu)
    }

    fun formatLabel(
        ctrl: Boolean,
        shift: Boolean,
        alt: Boolean,
        win: Boolean,
        keyLabel: String,
    ): String {
        val parts = mutableListOf<String>()
        if (ctrl) parts.add("Ctrl")
        if (shift) parts.add("Shift")
        if (alt) parts.add("Alt")
        if (win) parts.add("Win")
        parts.add(keyLabel)
        return parts.joinToString("+")
    }

    /**
     * Dispatches a key chord in strict reverse-release order:
     * modifiers down -> key down -> key up -> modifiers up (reverse).
     */
    fun dispatchCombo(combo: ShortcutCombo, onInputPacket: (InputPacket) -> Unit) {
        val mods = mutableListOf<UInt>()
        if (combo.ctrl) mods.add(VK_CONTROL)
        if (combo.shift) mods.add(VK_SHIFT)
        if (combo.alt) mods.add(VK_MENU)
        if (combo.win) mods.add(VK_LWIN)

        mods.forEach { vk ->
            onInputPacket(InputPacket(kind = InputPacketKind.KEY_ACTION, buttons = 1, code = vk))
        }
        onInputPacket(InputPacket(kind = InputPacketKind.KEY_ACTION, buttons = 1, code = combo.vkCode))
        onInputPacket(InputPacket(kind = InputPacketKind.KEY_ACTION, buttons = 0, code = combo.vkCode))
        mods.asReversed().forEach { vk ->
            onInputPacket(InputPacket(kind = InputPacketKind.KEY_ACTION, buttons = 0, code = vk))
        }
    }
}

object CustomShortcutStore {
    private const val PREF_NAME = "mobidock_custom_shortcuts"
    private const val KEY_LIST = "items"

    fun load(context: Context): List<ShortcutCombo> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LIST, "")
            .orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split("\n").mapNotNull { line ->
            val p = line.split("|")
            if (p.size != 8) return@mapNotNull null
            val vk = p[7].toUIntOrNull() ?: return@mapNotNull null
            ShortcutCombo(
                id = p[0],
                label = p[1],
                ctrl = p[2] == "1",
                shift = p[3] == "1",
                alt = p[4] == "1",
                win = p[5] == "1",
                keyLabel = p[6],
                vkCode = vk,
            )
        }
    }

    fun save(context: Context, list: List<ShortcutCombo>) {
        val serialized = list.joinToString("\n") { c ->
            listOf(
                c.id,
                c.label.replace("|", ""),
                if (c.ctrl) "1" else "0",
                if (c.shift) "1" else "0",
                if (c.alt) "1" else "0",
                if (c.win) "1" else "0",
                c.keyLabel.replace("|", ""),
                c.vkCode.toString(),
            ).joinToString("|")
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LIST, serialized)
            .apply()
    }
}
