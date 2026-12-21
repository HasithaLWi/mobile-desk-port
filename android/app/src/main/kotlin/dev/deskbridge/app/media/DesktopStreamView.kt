package dev.deskbridge.app.media

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.viewinterop.AndroidView
import dev.deskbridge.app.net.BridgeSessionManager
import dev.deskbridge.app.util.CrashLogStore
import dev.deskbridge.protocol.InputPacket
import dev.deskbridge.protocol.InputPacketKind
import dev.deskbridge.protocol.VideoCodec
import dev.deskbridge.protocol.VideoFrameHeader
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.hypot

enum class PcScreenInputMode(val label: String, val shortLabel: String) {
    TOUCH("Direct Touch", "Touch"),
    MOUSE("Direct Mouse", "Mouse"),
    TRACKPAD("Trackpad", "Pad"),
}

enum class DesktopScaleMode(val label: String) {
    FIT("Fit"),
    FILL("Fill"),
}

data class DesktopZoomState(
    val scale: Float = 1f,
    val panX: Float = 0f,
    val panY: Float = 0f,
)

private const val MAX_ZOOM = 5f
private const val DOUBLE_TAP_ZOOM = 2.5f
private const val DOUBLE_TAP_MS = 320L

/**
 * Hardware-accelerated H.264 viewer for PC -> Phone desktop mirroring.
 * Uses `TextureView` so client-side `1x-5x` pinch-zoom and panning run smoothly on GPU
 * with exact inverse coordinate mapping and zero extra encoding or bandwidth cost.
 *
 * Supports:
 * - `zoomMode = true`: PC control paused; 1-finger pan, pinch zoom, double-tap zoom/reset
 * - `PcScreenInputMode.TOUCH`: native Windows multi-touch (`TOUCH_CONTACT`)
 * - `PcScreenInputMode.MOUSE`: absolute mouse (`MOUSE_MOVE_ABSOLUTE`) for apps like Blender
 * - `PcScreenInputMode.TRACKPAD`: relative cursor movement directly on the stream surface
 */
@Composable
fun DesktopStreamView(
    modifier: Modifier = Modifier,
    inputMode: PcScreenInputMode = PcScreenInputMode.TOUCH,
    scaleMode: DesktopScaleMode = DesktopScaleMode.FIT,
    zoomMode: Boolean = false,
    zoomState: DesktopZoomState = DesktopZoomState(),
    onZoomStateChange: (DesktopZoomState) -> Unit = {},
    dragLockEnabled: Boolean = false,
    onInputPacket: (InputPacket) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    var videoW by remember { mutableIntStateOf(16) }
    var videoH by remember { mutableIntStateOf(9) }
    var hasFrame by remember { mutableStateOf(false) }

    val currentZoom by rememberUpdatedState(zoomState)
    val currentOnZoom by rememberUpdatedState(onZoomStateChange)
    val currentInputMode by rememberUpdatedState(inputMode)
    val currentZoomMode by rememberUpdatedState(zoomMode)
    val currentOnInput by rememberUpdatedState(onInputPacket)
    val currentDragLock by rememberUpdatedState(dragLockEnabled)

    val player = remember {
        DesktopH264Player(
            onDimensions = { w, h ->
                videoW = w
                videoH = h
                hasFrame = true
            },
        )
    }

    DisposableEffect(player) {
        BridgeSessionManager.desktopVideoListener = { payload -> player.enqueue(payload) }
        onDispose {
            BridgeSessionManager.desktopVideoListener = null
            player.release()
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .clipToBounds()
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        val boxW = maxWidth
        val boxH = maxHeight
        val boxWPx = with(density) { boxW.toPx().coerceAtLeast(1f) }
        val boxHPx = with(density) { boxH.toPx().coerceAtLeast(1f) }

        val frameAspect = videoW.toFloat() / videoH.coerceAtLeast(1).toFloat()
        val boxAspect = boxWPx / boxHPx
        val (fitWPx, fitHPx) = when (scaleMode) {
            DesktopScaleMode.FIT -> {
                if (frameAspect > boxAspect) {
                    boxWPx to (boxWPx / frameAspect)
                } else {
                    (boxHPx * frameAspect) to boxHPx
                }
            }
            DesktopScaleMode.FILL -> {
                if (frameAspect > boxAspect) {
                    (boxHPx * frameAspect) to boxHPx
                } else {
                    boxWPx to (boxWPx / frameAspect)
                }
            }
        }
        val fitW = with(density) { fitWPx.toDp() }
        val fitH = with(density) { fitHPx.toDp() }

        fun clampZoom(scale: Float, panX: Float, panY: Float): DesktopZoomState {
            val s = scale.coerceIn(1f, MAX_ZOOM)
            val maxPanX = ((fitWPx * s - boxWPx) * 0.5f).coerceAtLeast(0f)
            val maxPanY = ((fitHPx * s - boxHPx) * 0.5f).coerceAtLeast(0f)
            return DesktopZoomState(
                scale = s,
                panX = panX.coerceIn(-maxPanX, maxPanX),
                panY = panY.coerceIn(-maxPanY, maxPanY),
            )
        }

        fun mapToVideo(px: Float, py: Float): Pair<Float, Float> {
            val zs = currentZoom
            val dx = px - (boxWPx * 0.5f + zs.panX)
            val dy = py - (boxHPx * 0.5f + zs.panY)
            val nx = (dx / (fitWPx * zs.scale) + 0.5f).coerceIn(0f, 1f)
            val ny = (dy / (fitHPx * zs.scale) + 0.5f).coerceIn(0f, 1f)
            return nx to ny
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(boxWPx, boxHPx, fitWPx, fitHPx, zoomMode, inputMode) {
                    val touchSlop = viewConfiguration.touchSlop.coerceAtLeast(10f)
                    val dragLatchSlop = (touchSlop * 0.45f).coerceAtLeast(4f)
                    var lastTapUpMs = 0L
                    var dragLocked = false

                    awaitEachGesture {
                        val first = awaitFirstDown(requireUnconsumed = false)
                        val downMs = System.currentTimeMillis()

                        if (currentZoomMode) {
                            // Zoom/Pan mode: PC input is completely paused.
                            var moved = false
                            var accumX = 0f
                            var accumY = 0f
                            var lastCentroidX = first.position.x
                            var lastCentroidY = first.position.y
                            while (true) {
                                val event = awaitPointerEvent()
                                val active = event.changes.count { it.pressed }
                                if (active == 0) break
                                val zoomFactor = event.calculateZoom()
                                val pan = event.calculatePan()
                                val centroid = event.calculateCentroid(useCurrent = true)
                                accumX += pan.x
                                accumY += pan.y
                                if (abs(zoomFactor - 1f) > 0.005f || hypot(accumX, accumY) >= touchSlop * 0.5f) {
                                    moved = true
                                }
                                if (moved) {
                                    val prev = currentZoom
                                    val nextScale = (prev.scale * zoomFactor).coerceIn(1f, MAX_ZOOM)
                                    val appliedZoom = nextScale / prev.scale
                                    val cx = centroid.x - boxWPx * 0.5f
                                    val cy = centroid.y - boxHPx * 0.5f
                                    val nextPanX = cx - (cx - prev.panX) * appliedZoom + pan.x
                                    val nextPanY = cy - (cy - prev.panY) * appliedZoom + pan.y
                                    currentOnZoom(clampZoom(nextScale, nextPanX, nextPanY))
                                    lastCentroidX = centroid.x
                                    lastCentroidY = centroid.y
                                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                                }
                            }
                            if (!moved && (System.currentTimeMillis() - downMs) <= 260L) {
                                val now = System.currentTimeMillis()
                                if ((now - lastTapUpMs) in 1L..DOUBLE_TAP_MS) {
                                    val prev = currentZoom
                                    if (prev.scale > 1.15f) {
                                        currentOnZoom(DesktopZoomState())
                                    } else {
                                        val cx = lastCentroidX - boxWPx * 0.5f
                                        val cy = lastCentroidY - boxHPx * 0.5f
                                        val targetScale = DOUBLE_TAP_ZOOM
                                        currentOnZoom(
                                            clampZoom(
                                                targetScale,
                                                -cx * (targetScale - 1f),
                                                -cy * (targetScale - 1f),
                                            ),
                                        )
                                    }
                                    lastTapUpMs = 0L
                                } else {
                                    lastTapUpMs = now
                                }
                            }
                            return@awaitEachGesture
                        }

                        when (currentInputMode) {
                            PcScreenInputMode.TOUCH -> {
                                // Native Windows multi-touch tracking stable pointer IDs 0..9.
                                val slots = linkedMapOf<PointerId, Int>()
                                val lastNorm = mutableMapOf<Int, Pair<Float, Float>>()

                                fun allocSlot(id: PointerId): Int? {
                                    slots[id]?.let { return it }
                                    val used = slots.values.toSet()
                                    val free = (0..9).firstOrNull { it !in used } ?: return null
                                    slots[id] = free
                                    return free
                                }

                                val (sx0, sy0) = mapToVideo(first.position.x, first.position.y)
                                val firstSlot = allocSlot(first.id)
                                if (firstSlot != null) {
                                    lastNorm[firstSlot] = sx0 to sy0
                                    currentOnInput(
                                        InputPacket(
                                            kind = InputPacketKind.TOUCH_CONTACT,
                                            pointerId = firstSlot,
                                            buttons = 1,
                                            x = sx0,
                                            y = sy0,
                                        ),
                                    )
                                }

                                try {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        var activeCount = 0
                                        for (change in event.changes) {
                                            val wasDown = slots.containsKey(change.id)
                                            if (change.pressed) {
                                                activeCount += 1
                                                val (nx, ny) = mapToVideo(change.position.x, change.position.y)
                                                if (!wasDown) {
                                                    val slot = allocSlot(change.id)
                                                    if (slot != null) {
                                                        lastNorm[slot] = nx to ny
                                                        currentOnInput(
                                                            InputPacket(
                                                                kind = InputPacketKind.TOUCH_CONTACT,
                                                                pointerId = slot,
                                                                buttons = 1,
                                                                x = nx,
                                                                y = ny,
                                                            ),
                                                        )
                                                    }
                                                } else if (change.positionChanged()) {
                                                    val slot = slots[change.id] ?: continue
                                                    lastNorm[slot] = nx to ny
                                                    currentOnInput(
                                                        InputPacket(
                                                            kind = InputPacketKind.TOUCH_CONTACT,
                                                            pointerId = slot,
                                                            buttons = 2,
                                                            x = nx,
                                                            y = ny,
                                                        ),
                                                    )
                                                }
                                                change.consume()
                                            } else if (wasDown) {
                                                val slot = slots.remove(change.id) ?: continue
                                                val (nx, ny) = mapToVideo(change.position.x, change.position.y)
                                                lastNorm.remove(slot)
                                                currentOnInput(
                                                    InputPacket(
                                                        kind = InputPacketKind.TOUCH_CONTACT,
                                                        pointerId = slot,
                                                        buttons = 0,
                                                        x = nx,
                                                        y = ny,
                                                    ),
                                                )
                                            }
                                        }
                                        if (activeCount == 0) break
                                    }
                                } finally {
                                    // Ensure no synthetic touch contact stays stuck on cancel.
                                    for ((_, slot) in slots) {
                                        val (nx, ny) = lastNorm[slot] ?: (0.5f to 0.5f)
                                        currentOnInput(
                                            InputPacket(
                                                kind = InputPacketKind.TOUCH_CONTACT,
                                                pointerId = slot,
                                                buttons = 0,
                                                x = nx,
                                                y = ny,
                                            ),
                                        )
                                    }
                                    slots.clear()
                                    lastNorm.clear()
                                }
                            }

                            PcScreenInputMode.MOUSE -> {
                                val (nx0, ny0) = mapToVideo(first.position.x, first.position.y)
                                var nx = nx0
                                var ny = ny0
                                var accumX = 0f
                                var accumY = 0f
                                var moved = false
                                var maxPointers = 1
                                var draggingLeft = false

                                currentOnInput(
                                    InputPacket(
                                        kind = InputPacketKind.MOUSE_MOVE_ABSOLUTE,
                                        buttons = 0,
                                        x = nx,
                                        y = ny,
                                    ),
                                )

                                try {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val active = event.changes.count { it.pressed }
                                        if (active > maxPointers) maxPointers = active
                                        val pan = event.calculatePan()
                                        if (abs(pan.x) > 0.05f || abs(pan.y) > 0.05f) {
                                            accumX += pan.x
                                            accumY += pan.y
                                            if (!moved && hypot(accumX, accumY) >= touchSlop * 0.5f) {
                                                moved = true
                                            }
                                            if (moved) {
                                                if (active >= 2) {
                                                    currentOnInput(
                                                        InputPacket(
                                                            kind = InputPacketKind.MOUSE_SCROLL,
                                                            x = pan.x * 0.04f,
                                                            y = pan.y * 0.04f,
                                                        ),
                                                    )
                                                } else {
                                                    if (!draggingLeft) {
                                                        draggingLeft = true
                                                        currentOnInput(
                                                            InputPacket(
                                                                kind = InputPacketKind.MOUSE_BUTTON,
                                                                buttons = 1,
                                                            ),
                                                        )
                                                    }
                                                    val p = event.changes.firstOrNull { it.pressed }?.position
                                                    if (p != null) {
                                                        val mapped = mapToVideo(p.x, p.y)
                                                        nx = mapped.first
                                                        ny = mapped.second
                                                        currentOnInput(
                                                            InputPacket(
                                                                kind = InputPacketKind.MOUSE_MOVE_ABSOLUTE,
                                                                buttons = 1,
                                                                x = nx,
                                                                y = ny,
                                                            ),
                                                        )
                                                    }
                                                }
                                                event.changes.forEach {
                                                    if (it.positionChanged()) it.consume()
                                                }
                                            }
                                        }
                                        if (active == 0) break
                                    }
                                } finally {
                                    if (draggingLeft) {
                                        currentOnInput(
                                            InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0),
                                        )
                                    }
                                }

                                if (!moved) {
                                    val btn = if (maxPointers >= 2) 2 else 1
                                    currentOnInput(
                                        InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = btn),
                                    )
                                    currentOnInput(
                                        InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0),
                                    )
                                }
                            }

                            PcScreenInputMode.TRACKPAD -> {
                                val withinDoubleTap = !dragLocked &&
                                    (downMs - lastTapUpMs) in 1L..DOUBLE_TAP_MS
                                var accumX = 0f
                                var accumY = 0f
                                var maxPointers = 1
                                var moved = false
                                var isDragging = dragLocked
                                var releasedLock = false

                                try {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val active = event.changes.count { it.pressed }
                                        if (active > maxPointers) maxPointers = active
                                        val pan = event.calculatePan()
                                        if (abs(pan.x) > 0.05f || abs(pan.y) > 0.05f) {
                                            accumX += pan.x
                                            accumY += pan.y
                                            val dist = hypot(accumX, accumY)
                                            if (!moved) {
                                                val threshold = if (withinDoubleTap) dragLatchSlop else touchSlop
                                                if (dist >= threshold && active == 1) {
                                                    moved = true
                                                    if (withinDoubleTap && !isDragging) {
                                                        isDragging = true
                                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                        currentOnInput(
                                                            InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 1),
                                                        )
                                                    }
                                                    currentOnInput(
                                                        InputPacket(
                                                            kind = InputPacketKind.MOUSE_MOVE_RELATIVE,
                                                            buttons = if (isDragging) 1 else 0,
                                                            x = accumX,
                                                            y = accumY,
                                                        ),
                                                    )
                                                } else if (dist >= touchSlop && active >= 2) {
                                                    moved = true
                                                }
                                            } else {
                                                if (!isDragging && active >= 2) {
                                                    currentOnInput(
                                                        InputPacket(
                                                            kind = InputPacketKind.MOUSE_SCROLL,
                                                            x = pan.x * 0.05f,
                                                            y = pan.y * 0.05f,
                                                        ),
                                                    )
                                                } else {
                                                    currentOnInput(
                                                        InputPacket(
                                                            kind = InputPacketKind.MOUSE_MOVE_RELATIVE,
                                                            buttons = if (isDragging) 1 else 0,
                                                            x = pan.x,
                                                            y = pan.y,
                                                        ),
                                                    )
                                                }
                                            }
                                            event.changes.forEach {
                                                if (it.positionChanged()) it.consume()
                                            }
                                        }
                                        if (active == 0) break
                                    }
                                } finally {
                                    if (dragLocked && !moved) {
                                        dragLocked = false
                                        releasedLock = true
                                        currentOnInput(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0))
                                        lastTapUpMs = 0L
                                    } else if (isDragging) {
                                        if (currentDragLock) {
                                            dragLocked = true
                                        } else {
                                            dragLocked = false
                                            currentOnInput(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0))
                                        }
                                        lastTapUpMs = 0L
                                    }
                                }

                                if (!releasedLock && !isDragging && !moved && (System.currentTimeMillis() - downMs) <= 260L) {
                                    val btn = if (maxPointers >= 2) 2 else 1
                                    currentOnInput(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = btn))
                                    currentOnInput(InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0))
                                    lastTapUpMs = if (btn == 1 && !withinDoubleTap) System.currentTimeMillis() else 0L
                                }
                            }
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(fitW, fitH)
                    .graphicsLayer {
                        scaleX = zoomState.scale
                        scaleY = zoomState.scale
                        translationX = zoomState.panX
                        translationY = zoomState.panY
                    },
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            isOpaque = true
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                private var boundSurface: Surface? = null

                                override fun onSurfaceTextureAvailable(
                                    surface: SurfaceTexture,
                                    width: Int,
                                    height: Int,
                                ) {
                                    boundSurface?.release()
                                    val s = Surface(surface)
                                    boundSurface = s
                                    player.attachSurface(s)
                                }

                                override fun onSurfaceTextureSizeChanged(
                                    surface: SurfaceTexture,
                                    width: Int,
                                    height: Int,
                                ) = Unit

                                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                    player.detachSurface()
                                    boundSurface?.release()
                                    boundSurface = null
                                    return true
                                }

                                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                            }
                        }
                    },
                )
            }
        }

        if (!hasFrame) {
            Text(
                text = "Waiting for PC screen stream...",
                color = Color.White,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.background(cs.surface.copy(alpha = 0.0f)),
            )
        }
    }
}

private class DesktopH264Player(
    private val onDimensions: (Int, Int) -> Unit,
) {
    private val queue = LinkedBlockingQueue<ByteArray>(24)
    private val running = AtomicBoolean(false)
    @Volatile
    private var surface: Surface? = null
    private var worker: Thread? = null

    fun attachSurface(newSurface: Surface) {
        surface = newSurface
        if (running.compareAndSet(false, true)) {
            worker = Thread({ decodeLoop() }, "MobiDockDesktopDecode").apply { start() }
        }
    }

    fun detachSurface() {
        surface = null
        stopWorker()
    }

    fun enqueue(payload: ByteArray) {
        if (!running.get()) return
        if (!queue.offer(payload)) {
            queue.poll()
            queue.offer(payload)
        }
    }

    fun release() {
        surface = null
        stopWorker()
        queue.clear()
    }

    private fun stopWorker() {
        running.set(false)
        worker?.interrupt()
        worker = null
    }

    private fun decodeLoop() {
        var decoder: MediaCodec? = null
        var curW = 0
        var curH = 0
        val info = MediaCodec.BufferInfo()
        try {
            while (running.get()) {
                val payload = queue.poll(50L, TimeUnit.MILLISECONDS) ?: continue
                if (payload.size <= VideoFrameHeader.VIDEO_HEADER_LEN) continue
                val hdr = runCatching { VideoFrameHeader.decode(payload) }.getOrNull() ?: continue
                if (hdr.codec != VideoCodec.H264_ANNEX_B) continue
                val surf = surface ?: continue
                if (!surf.isValid) continue

                if (decoder == null || hdr.width != curW || hdr.height != curH) {
                    runCatching { decoder?.stop() }
                    runCatching { decoder?.release() }
                    curW = hdr.width.coerceAtLeast(16)
                    curH = hdr.height.coerceAtLeast(16)
                    val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, curW, curH)
                    decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                        configure(format, surf, null, 0)
                        start()
                    }
                    onDimensions(curW, curH)
                }

                val active = decoder
                val inIdx = active.dequeueInputBuffer(10_000L)
                if (inIdx >= 0) {
                    val buf = active.getInputBuffer(inIdx)
                    if (buf != null) {
                        buf.clear()
                        val dataLen = payload.size - VideoFrameHeader.VIDEO_HEADER_LEN
                        if (dataLen <= buf.remaining()) {
                            buf.put(payload, VideoFrameHeader.VIDEO_HEADER_LEN, dataLen)
                            active.queueInputBuffer(inIdx, 0, dataLen, hdr.ptsUs, 0)
                        } else {
                            active.queueInputBuffer(inIdx, 0, 0, hdr.ptsUs, 0)
                        }
                    }
                }

                while (running.get()) {
                    val outIdx = active.dequeueOutputBuffer(info, 0L)
                    if (outIdx >= 0) {
                        active.releaseOutputBuffer(outIdx, true)
                    } else {
                        break
                    }
                }
            }
        } catch (_: InterruptedException) {
            // Normal shutdown
        } catch (t: Throwable) {
            if (running.get()) {
                CrashLogStore.recordError("DesktopView", "H.264 decode error: ${t.message}", t)
            }
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            running.set(false)
        }
    }
}
