package dev.deskbridge.app.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import dev.deskbridge.app.net.BridgeSessionManager
import dev.deskbridge.protocol.VideoCodec
import dev.deskbridge.protocol.VideoFrameHeader
import java.io.ByteArrayOutputStream

/**
 * In-app screen sharing over Wi-Fi using Android `MediaProjection`.
 * Follows Android 14-16 strict rules: `startForeground(MEDIA_PROJECTION)` FIRST,
 * then `getMediaProjection`, then `registerCallback`, then `createVirtualDisplay`.
 */
class ScreenShareService : Service() {
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var lastFrameMs: Long = 0L
    private var frameCount: Int = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture()
            stopSelf()
            return START_NOT_STICKY
        }

        ensureChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        if (resultCode != Activity.RESULT_OK || data == null) {
            BridgeSessionManager.reportScreenShareState(false, "Screen share cancelled.")
            stopCapture()
            stopSelf()
            return START_NOT_STICKY
        }

        startCapture(resultCode, data)
        return START_NOT_STICKY
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        stopCapture()
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mgr.getMediaProjection(resultCode, data)
        if (projection == null) {
            BridgeSessionManager.reportScreenShareState(false, "Could not start screen projection.")
            stopSelf()
            return
        }
        mediaProjection = projection

        val bgThread = HandlerThread("MobiDockScreenShare").apply { start() }
        val bgHandler = Handler(bgThread.looper)
        thread = bgThread
        handler = bgHandler

        projection.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    stopCapture()
                    stopSelf()
                }
            },
            bgHandler,
        )

        val metrics = resources.displayMetrics
        val targetWidth = 540
        val scale = targetWidth.toFloat() / metrics.widthPixels.coerceAtLeast(1)
        val capW = targetWidth
        val capH = ((metrics.heightPixels * scale).toInt().coerceAtLeast(2)) and 1.inv()

        val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        frameCount = 0

        reader.setOnImageAvailableListener({ ir ->
            val image = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                if (now - lastFrameMs < MIN_INTERVAL_MS) return@setOnImageAvailableListener
                lastFrameMs = now

                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * image.width
                val bitmapWidth = image.width + rowPadding / pixelStride
                val rawBmp = Bitmap.createBitmap(bitmapWidth, image.height, Bitmap.Config.ARGB_8888)
                buffer.rewind()
                rawBmp.copyPixelsFromBuffer(buffer)
                val cropped = if (bitmapWidth != image.width) {
                    Bitmap.createBitmap(rawBmp, 0, 0, image.width, image.height).also { rawBmp.recycle() }
                } else {
                    rawBmp
                }

                val out = ByteArrayOutputStream(48 * 1024)
                cropped.compress(Bitmap.CompressFormat.JPEG, 65, out)
                cropped.recycle()

                val hdr = VideoFrameHeader(
                    codec = VideoCodec.JPEG,
                    width = image.width,
                    height = image.height,
                    ptsUs = System.nanoTime() / 1_000L,
                ).encode()
                BridgeSessionManager.sendVideoFrame(hdr + out.toByteArray())
                frameCount += 1
                if (frameCount == 1 || frameCount % 15 == 0) {
                    BridgeSessionManager.reportScreenShareFrames(frameCount, image.width, image.height)
                }
            } catch (t: Throwable) {
                BridgeSessionManager.reportScreenShareState(false, "Screen share error: ${t.message}")
            } finally {
                image.close()
            }
        }, bgHandler)

        virtualDisplay = projection.createVirtualDisplay(
            "MobiDockScreen",
            capW,
            capH,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            bgHandler,
        )
        BridgeSessionManager.reportScreenShareState(true, "Sharing screen (${capW}x${capH})")
    }

    private fun stopCapture() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        runCatching { thread?.quitSafely() }
        thread = null
        handler = null
        BridgeSessionManager.reportScreenShareState(false, "Screen sharing stopped")
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, ScreenShareService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("MobiDock Screen Sharing")
            .setContentText("Streaming phone screen to your PC")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .addAction(Notification.Action.Builder(null, "Stop", stopPending).build())
            .setOngoing(true)
            .build()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            mgr.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "MobiDock Screen Share", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    companion object {
        const val ACTION_STOP = "dev.deskbridge.app.SCREEN_STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "mobidock_screen_share"
        private const val NOTIFICATION_ID = 1002
        private const val MIN_INTERVAL_MS = 85L // ~12 FPS clean Wi-Fi JPEG stream
    }
}
