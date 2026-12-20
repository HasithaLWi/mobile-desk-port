package dev.deskbridge.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import dev.deskbridge.app.util.CrashLogStore
import dev.deskbridge.protocol.proto.RemoteInputCommand
import dev.deskbridge.protocol.proto.RemoteInputKind
import kotlin.math.hypot

/**
 * Full-edition opt-in AccessibilityService translating PC Live Screen mouse/keyboard events
 * into real Android gestures, text input, and Back/Home/Recents navigation over Wi-Fi.
 */
class MobiDockControlService : AccessibilityService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val strokePoints = mutableListOf<Pair<Float, Float>>()
    private var strokeDownTimeMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        RemoteControlBridge.remoteInputHandler = { cmd ->
            mainHandler.post {
                runCatching { handleCommand(cmd) }.onFailure { err ->
                    CrashLogStore.recordError("ScreenControl", "Input failed: ${err.message}", err)
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        RemoteControlBridge.remoteInputHandler = null
        super.onDestroy()
    }

    private fun handleCommand(cmd: RemoteInputCommand) {
        val dm = resources.displayMetrics
        val px = (cmd.x.coerceIn(0f, 1f) * dm.widthPixels)
        val py = (cmd.y.coerceIn(0f, 1f) * dm.heightPixels)

        when (cmd.kind) {
            RemoteInputKind.REMOTE_INPUT_TAP -> dispatchTap(px, py)
            RemoteInputKind.REMOTE_INPUT_DOWN -> {
                strokePoints.clear()
                strokePoints.add(px to py)
                strokeDownTimeMs = System.currentTimeMillis()
            }
            RemoteInputKind.REMOTE_INPUT_MOVE -> {
                if (strokePoints.isNotEmpty() && strokePoints.size < 40) {
                    val last = strokePoints.last()
                    if (hypot(px - last.first, py - last.second) >= 4f) {
                        strokePoints.add(px to py)
                    }
                }
            }
            RemoteInputKind.REMOTE_INPUT_UP -> {
                if (strokePoints.isEmpty()) {
                    dispatchTap(px, py)
                } else {
                    strokePoints.add(px to py)
                    val first = strokePoints.first()
                    val last = strokePoints.last()
                    if (strokePoints.size <= 2 && hypot(last.first - first.first, last.second - first.second) < 18f) {
                        dispatchTap(first.first, first.second)
                    } else {
                        val dur = (System.currentTimeMillis() - strokeDownTimeMs).coerceIn(80L, 1200L)
                        dispatchPath(strokePoints.toList(), dur)
                    }
                    strokePoints.clear()
                }
            }
            RemoteInputKind.REMOTE_INPUT_SCROLL -> {
                // Wheel up (+dy) scrolls content down -> swipe finger downward slightly.
                val swipeDy = (cmd.dy * 120f).coerceIn(-450f, 450f)
                val endY = (py + swipeDy).coerceIn(10f, dm.heightPixels - 10f)
                dispatchPath(listOf(px to py, px to endY), 160L)
            }
            RemoteInputKind.REMOTE_INPUT_BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
            RemoteInputKind.REMOTE_INPUT_HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
            RemoteInputKind.REMOTE_INPUT_RECENTS -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            RemoteInputKind.REMOTE_INPUT_TEXT -> {
                if (cmd.text.isNotEmpty()) appendTextToFocused(cmd.text)
            }
            RemoteInputKind.REMOTE_INPUT_KEY -> {
                when (cmd.keycode) {
                    67 -> deleteCharFromFocused() // KEYCODE_DEL
                    66 -> performEnterOnFocused() // KEYCODE_ENTER
                    else -> Unit
                }
            }
            else -> Unit
        }
    }

    private fun dispatchTap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 45L))
            .build()
        dispatchGesture(gesture, null, null)
    }

    private fun dispatchPath(points: List<Pair<Float, Float>>, durationMs: Long) {
        if (points.size < 2) return
        val path = Path().apply {
            moveTo(points.first().first, points.first().second)
            for (i in 1 until points.size) {
                lineTo(points[i].first, points[i].second)
            }
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        dispatchGesture(gesture, null, null)
    }

    private fun findFocusedInput(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        return root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
    }

    private fun appendTextToFocused(delta: String) {
        val node = findFocusedInput() ?: return
        try {
            val current = node.text?.toString().orEmpty()
            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    current + delta,
                )
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } finally {
            @Suppress("DEPRECATION")
            node.recycle()
        }
    }

    private fun deleteCharFromFocused() {
        val node = findFocusedInput() ?: return
        try {
            val current = node.text?.toString().orEmpty()
            if (current.isEmpty()) return
            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    current.dropLast(1),
                )
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } finally {
            @Suppress("DEPRECATION")
            node.recycle()
        }
    }

    private fun performEnterOnFocused() {
        val node = findFocusedInput() ?: return
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            } else {
                appendTextToFocused("\n")
            }
        } finally {
            @Suppress("DEPRECATION")
            node.recycle()
        }
    }
}
