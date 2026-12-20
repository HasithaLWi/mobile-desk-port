package dev.deskbridge.app.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.unit.dp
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

/**
 * Hardware-accelerated H.264 viewer for PC -> Phone desktop mirroring.
 * Renders directly onto a `SurfaceView` with aspect-ratio fitting and direct-touch
 * absolute mouse injection (`MOUSE_MOVE_ABSOLUTE`).
 */
@Composable
fun DesktopStreamView(
    modifier: Modifier = Modifier,
    onInputPacket: (InputPacket) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    var videoW by remember { mutableIntStateOf(16) }
    var videoH by remember { mutableIntStateOf(9) }
    var hasFrame by remember { mutableStateOf(false) }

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
            .clip(RoundedCornerShape(12.dp))
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        val boxW = maxWidth
        val boxH = maxHeight
        val frameAspect = videoW.toFloat() / videoH.coerceAtLeast(1).toFloat()
        val boxAspect = if (boxH > 0.dp) boxW / boxH else frameAspect
        val (fitW, fitH) = if (frameAspect > boxAspect) {
            boxW to (boxW / frameAspect)
        } else {
            (boxH * frameAspect) to boxH
        }

        Box(
            modifier = Modifier
                .size(fitW, fitH)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val first = awaitFirstDown(requireUnconsumed = false)
                        val wPx = size.width.coerceAtLeast(1).toFloat()
                        val hPx = size.height.coerceAtLeast(1).toFloat()
                        var nx = (first.position.x / wPx).coerceIn(0f, 1f)
                        var ny = (first.position.y / hPx).coerceIn(0f, 1f)
                        var moved = false
                        var maxPointers = 1
                        var draggingLeft = false

                        onInputPacket(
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
                                if (abs(pan.x) > 1.5f || abs(pan.y) > 1.5f) {
                                    moved = true
                                    if (active >= 2) {
                                        onInputPacket(
                                            InputPacket(
                                                kind = InputPacketKind.MOUSE_SCROLL,
                                                x = pan.x * 0.04f,
                                                y = pan.y * 0.04f,
                                            ),
                                        )
                                    } else {
                                        if (!draggingLeft) {
                                            draggingLeft = true
                                            onInputPacket(
                                                InputPacket(
                                                    kind = InputPacketKind.MOUSE_BUTTON,
                                                    buttons = 1,
                                                ),
                                            )
                                        }
                                        val p = event.changes.firstOrNull { it.pressed }?.position
                                        if (p != null) {
                                            nx = (p.x / wPx).coerceIn(0f, 1f)
                                            ny = (p.y / hPx).coerceIn(0f, 1f)
                                            onInputPacket(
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
                                if (active == 0) break
                            }
                        } finally {
                            if (draggingLeft) {
                                onInputPacket(
                                    InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0),
                                )
                            }
                        }

                        if (!moved) {
                            val btn = if (maxPointers >= 2) 2 else 1
                            onInputPacket(
                                InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = btn),
                            )
                            onInputPacket(
                                InputPacket(kind = InputPacketKind.MOUSE_BUTTON, buttons = 0),
                            )
                        }
                    }
                },
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        holder.addCallback(
                            object : SurfaceHolder.Callback {
                                override fun surfaceCreated(holder: SurfaceHolder) {
                                    player.attachSurface(holder.surface)
                                }

                                override fun surfaceChanged(
                                    holder: SurfaceHolder,
                                    format: Int,
                                    width: Int,
                                    height: Int,
                                ) {
                                    player.attachSurface(holder.surface)
                                }

                                override fun surfaceDestroyed(holder: SurfaceHolder) {
                                    player.detachSurface()
                                }
                            },
                        )
                    }
                },
            )
        }

        if (!hasFrame) {
            Text(
                text = "Waiting for PC screen stream...",
                color = Color.White,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .background(cs.surface.copy(alpha = 0.0f)),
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
