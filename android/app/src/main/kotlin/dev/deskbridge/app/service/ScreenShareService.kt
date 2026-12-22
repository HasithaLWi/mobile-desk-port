package dev.deskbridge.app.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import dev.deskbridge.app.media.StreamQuality
import dev.deskbridge.app.media.StreamQualityPrefs
import dev.deskbridge.app.net.BridgeSessionManager
import dev.deskbridge.app.util.CrashLogStore
import dev.deskbridge.protocol.AudioCodec
import dev.deskbridge.protocol.AudioFrameHeader
import dev.deskbridge.protocol.VideoCodec
import dev.deskbridge.protocol.VideoFrameHeader
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-app screen & internal-audio sharing over Wi-Fi using Android `MediaProjection`.
 *
 * - Prefers hardware H.264 (`MediaCodec` Surface input -> zero CPU pixel copy), with JPEG fallback.
 * - Dynamically resizes `VirtualDisplay` + recreates `MediaCodec` on portrait <-> landscape rotation
 *   using the same `MediaProjection` token (zero second permission popup).
 * - Optionally captures internal phone media/game audio via `AudioPlaybackCaptureConfiguration`
 *   (Android 10+ / API 29+, 48 kHz stereo PCM16 chunks on `Channel.AUDIO`, `stream_id = 3`).
 */
class ScreenShareService : Service() {
    private val encoderLock = Any()
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var displayManager: DisplayManager? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var imageReader: ImageReader? = null
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var drainThread: Thread? = null
    private val draining = AtomicBoolean(false)
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var lastFrameMs: Long = 0L
    private var frameCount: Int = 0
    private var csdBytes: ByteArray? = null

    private var activeQuality: StreamQuality = StreamQuality.NATIVE
    private var activeDpi: Int = 320
    private var currentCapW: Int = 0
    private var currentCapH: Int = 0
    private var usingH264: Boolean = true
    private var includeAudio: Boolean = true
    private var pendingResizeRunnable: Runnable? = null

    private val audioRunning = AtomicBoolean(false)
    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture(reportStopped = true)
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_SET_AUDIO) {
            val enabled = intent.getBooleanExtra(EXTRA_INCLUDE_AUDIO, true)
            includeAudio = enabled
            if (enabled) {
                mediaProjection?.let { startInternalAudioIfAllowed(it) }
            } else {
                stopInternalAudio()
            }
            return START_NOT_STICKY
        }

        val fgResult = runCatching {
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
        }
        fgResult.onFailure { err ->
            val msg = "Screen share service blocked: ${err.message}"
            CrashLogStore.recordError("ScreenShare", msg, err)
            BridgeSessionManager.reportScreenShareState(false, msg)
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data: Intent? = intent?.let {
            IntentCompat.getParcelableExtra(it, EXTRA_RESULT_DATA, Intent::class.java)
        }
        includeAudio = intent?.getBooleanExtra(
            EXTRA_INCLUDE_AUDIO,
            StreamQualityPrefs.loadIncludePhoneAudio(this),
        ) ?: StreamQualityPrefs.loadIncludePhoneAudio(this)

        if (resultCode != Activity.RESULT_OK || data == null) {
            BridgeSessionManager.reportScreenShareState(false, "Screen share cancelled.")
            stopCapture(reportStopped = false)
            stopSelf()
            return START_NOT_STICKY
        }

        if (!BridgeSessionManager.state.value.connected) {
            BridgeSessionManager.reportScreenShareState(false, "Connect to your PC before sharing screen.")
            stopCapture(reportStopped = false)
            stopSelf()
            return START_NOT_STICKY
        }

        runCatching {
            startCapture(resultCode, data)
        }.onFailure { err ->
            val msg = "Screen share failed: ${err::class.java.simpleName}: ${err.message}"
            CrashLogStore.recordError("ScreenShare", msg, err)
            BridgeSessionManager.reportScreenShareState(false, msg)
            stopCapture(reportStopped = false)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        scheduleRotationCheck()
    }

    private fun readRealDisplayMetrics(): Pair<Int, Int> {
        val wm = getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val bounds = wm.currentWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) {
                return bounds.width() to bounds.height()
            }
        }
        val dm = DisplayManager::class.java.let { getSystemService(it) }
        val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null) {
            val real = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(real)
            if (real.widthPixels > 0 && real.heightPixels > 0) {
                return real.widthPixels to real.heightPixels
            }
        }
        return resources.displayMetrics.widthPixels to resources.displayMetrics.heightPixels
    }

    private fun scheduleRotationCheck() {
        val h = bgHandler ?: return
        pendingResizeRunnable?.let { h.removeCallbacks(it) }
        val task = Runnable { checkAndApplyRotation() }
        pendingResizeRunnable = task
        h.postDelayed(task, 140L)
    }

    private fun checkAndApplyRotation() {
        val proj = mediaProjection ?: return
        val vd = virtualDisplay ?: return
        val h = bgHandler ?: return
        val (rawW, rawH) = readRealDisplayMetrics()
        val (nextW, nextH) = activeQuality.resolveSize(rawW, rawH)
        if (nextW == currentCapW && nextH == currentCapH) return

        synchronized(encoderLock) {
            if (nextW == currentCapW && nextH == currentCapH) return
            runCatching {
                if (usingH264) {
                    val oldCodec = codec
                    val oldSurface = inputSurface
                    draining.set(false)
                    runCatching { drainThread?.join(350) }
                    drainThread = null

                    val (newCodec, newSurface) = createH264Encoder(nextW, nextH, activeQuality)
                    vd.resize(nextW, nextH, activeDpi)
                    vd.setSurface(newSurface)
                    codec = newCodec
                    inputSurface = newSurface
                    csdBytes = null
                    currentCapW = nextW
                    currentCapH = nextH
                    startH264DrainLoop(newCodec, nextW, nextH)

                    runCatching { oldCodec?.stop() }
                    runCatching { oldCodec?.release() }
                    runCatching { oldSurface?.release() }
                    BridgeSessionManager.reportScreenShareState(
                        true,
                        "Sharing screen H.264 (${nextW}x${nextH})",
                    )
                } else {
                    val oldReader = imageReader
                    val (newReader, jw, jh) = createJpegReader(nextW, nextH, activeQuality, h)
                    vd.resize(jw, jh, activeDpi)
                    vd.setSurface(newReader.surface)
                    imageReader = newReader
                    currentCapW = jw
                    currentCapH = jh
                    runCatching { oldReader?.close() }
                    BridgeSessionManager.reportScreenShareState(
                        true,
                        "Sharing screen JPEG (${jw}x${jh})",
                    )
                }
            }.onFailure { err ->
                CrashLogStore.recordError(
                    "ScreenShare",
                    "Rotation resize failed (${nextW}x${nextH}): ${err.message}",
                    err,
                )
                // Re-attempt keeping projection alive if OEM rejected resize.
                if (mediaProjection === proj) {
                    startInternalAudioIfAllowed(proj)
                }
            }
        }
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        stopCapture(reportStopped = false)
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mgr.getMediaProjection(resultCode, data)
            ?: error("Android returned null MediaProjection token")
        mediaProjection = projection

        val thread = HandlerThread("MobiDockScreenShare").apply { start() }
        val handler = Handler(thread.looper)
        bgThread = thread
        bgHandler = handler

        projection.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    stopCapture(reportStopped = true)
                    stopSelf()
                }
            },
            handler,
        )

        val dm = getSystemService(DisplayManager::class.java)
        displayManager = dm
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) {
                    scheduleRotationCheck()
                }
            }
        }
        displayListener = listener
        dm?.registerDisplayListener(listener, handler)

        activeQuality = StreamQualityPrefs.load(this)
        activeDpi = resources.displayMetrics.densityDpi
        val (rawW, rawH) = readRealDisplayMetrics()
        val (capW, capH) = activeQuality.resolveSize(rawW, rawH)

        val h264Ok = runCatching {
            val (enc, surf) = createH264Encoder(capW, capH, activeQuality)
            codec = enc
            inputSurface = surf
            csdBytes = null
            frameCount = 0
            currentCapW = capW
            currentCapH = capH
            usingH264 = true

            virtualDisplay = projection.createVirtualDisplay(
                "MobiDockScreen",
                capW,
                capH,
                activeDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surf,
                null,
                handler,
            )
            startH264DrainLoop(enc, capW, capH)
            BridgeSessionManager.reportScreenShareState(true, "Sharing screen H.264 (${capW}x${capH})")
        }.onFailure { err ->
            CrashLogStore.recordError(
                "ScreenShare",
                "H.264 encoder unavailable (${err.message}); falling back to JPEG.",
                err,
            )
            releaseMediaObjectsOnly()
        }.isSuccess

        if (!h264Ok) {
            usingH264 = false
            val (reader, jw, jh) = createJpegReader(capW, capH, activeQuality, handler)
            imageReader = reader
            frameCount = 0
            currentCapW = jw
            currentCapH = jh
            virtualDisplay = projection.createVirtualDisplay(
                "MobiDockScreen",
                jw,
                jh,
                activeDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler,
            )
            BridgeSessionManager.reportScreenShareState(true, "Sharing screen JPEG (${jw}x${jh})")
        }

        if (includeAudio) {
            startInternalAudioIfAllowed(projection)
        }
    }

    private fun createH264Encoder(
        capW: Int,
        capH: Int,
        quality: StreamQuality,
    ): Pair<MediaCodec, Surface> {
        val level = if (maxOf(capW, capH) <= 1280) {
            MediaCodecInfo.CodecProfileLevel.AVCLevel31
        } else {
            MediaCodecInfo.CodecProfileLevel.AVCLevel41
        }
        val baseFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, capW, capH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, quality.bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, quality.targetFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            runCatching { setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709) }
            runCatching { setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED) }
            runCatching { setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching { setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { setInteger(MediaFormat.KEY_LATENCY, 0) }
                runCatching { setInteger(MediaFormat.KEY_PRIORITY, 0) }
            }
        }

        // OpenH264 decoder only supports Baseline/Main without B-frames; prefer Baseline+Level paired.
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val configuredBaseline = runCatching {
            val strictFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, capW, capH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, quality.bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, quality.targetFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
                runCatching { setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709) }
                runCatching { setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED) }
                runCatching { setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO) }
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                setInteger(MediaFormat.KEY_LEVEL, level)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    runCatching { setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching { setInteger(MediaFormat.KEY_LATENCY, 0) }
                    runCatching { setInteger(MediaFormat.KEY_PRIORITY, 0) }
                }
            }
            enc.configure(strictFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }.isSuccess
        if (!configuredBaseline) {
            enc.reset()
            enc.configure(baseFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        val surf = enc.createInputSurface()
        enc.start()
        return enc to surf
    }

    private fun startH264DrainLoop(enc: MediaCodec, capW: Int, capH: Int) {
        draining.set(true)
        drainThread = Thread({
            val info = MediaCodec.BufferInfo()
            try {
                while (draining.get()) {
                    val outIdx = enc.dequeueOutputBuffer(info, 10_000L)
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) continue
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val fmt = enc.outputFormat
                        val sps = fmt.getByteBuffer("csd-0")
                        val pps = fmt.getByteBuffer("csd-1")
                        if (sps != null && pps != null) {
                            val combined = ByteArray(sps.remaining() + pps.remaining())
                            val spsLen = sps.remaining()
                            sps.duplicate().get(combined, 0, spsLen)
                            pps.duplicate().get(combined, spsLen, pps.remaining())
                            csdBytes = combined
                        }
                        continue
                    }
                    if (outIdx >= 0) {
                        val outBuf = enc.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val chunk = ByteArray(info.size)
                            outBuf.get(chunk)

                            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (isConfig) {
                                csdBytes = chunk
                            } else {
                                val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                val payloadBytes = if (isKey && csdBytes != null) {
                                    csdBytes!! + chunk
                                } else {
                                    chunk
                                }
                                val hdr = VideoFrameHeader(
                                    codec = VideoCodec.H264_ANNEX_B,
                                    flags = if (isKey) 1 else 0,
                                    width = capW,
                                    height = capH,
                                    ptsUs = info.presentationTimeUs,
                                ).encode()
                                BridgeSessionManager.sendVideoFrame(hdr + payloadBytes)
                                frameCount += 1
                                if (frameCount == 1 || frameCount % 30 == 0) {
                                    BridgeSessionManager.reportScreenShareFrames(
                                        frameCount,
                                        capW,
                                        capH,
                                        "H.264",
                                    )
                                }
                            }
                        }
                        enc.releaseOutputBuffer(outIdx, false)
                    }
                }
            } catch (t: Throwable) {
                if (draining.get()) {
                    CrashLogStore.recordError("ScreenShare", "H.264 drain stopped: ${t.message}", t)
                }
            }
        }, "MobiDockH264Drain").apply { start() }
    }

    private fun createJpegReader(
        capW: Int,
        capH: Int,
        quality: StreamQuality,
        handler: Handler,
    ): Triple<ImageReader, Int, Int> {
        val jpegScale = (540f / minOf(capW, capH).coerceAtLeast(1)).coerceAtMost(1f)
        val jw = ((capW * jpegScale).toInt().coerceAtLeast(2)) and 1.inv()
        val jh = ((capH * jpegScale).toInt().coerceAtLeast(2)) and 1.inv()
        val minIntervalMs = (1000L / quality.targetFps.coerceIn(10, 15))

        val reader = ImageReader.newInstance(jw, jh, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ ir ->
            val image = runCatching { ir.acquireLatestImage() }.getOrNull()
                ?: return@setOnImageAvailableListener
            var rawBmp: Bitmap? = null
            var cropped: Bitmap? = null
            try {
                val now = System.currentTimeMillis()
                if (now - lastFrameMs < minIntervalMs) return@setOnImageAvailableListener
                lastFrameMs = now

                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride.coerceAtLeast(1)
                val rowStride = plane.rowStride
                val rowPadding = (rowStride - pixelStride * image.width).coerceAtLeast(0)
                val bitmapWidth = image.width + rowPadding / pixelStride
                rawBmp = Bitmap.createBitmap(bitmapWidth, image.height, Bitmap.Config.ARGB_8888)
                buffer.rewind()
                rawBmp.copyPixelsFromBuffer(buffer)
                cropped = if (bitmapWidth != image.width) {
                    Bitmap.createBitmap(rawBmp, 0, 0, image.width, image.height).also {
                        rawBmp?.recycle()
                        rawBmp = null
                    }
                } else {
                    rawBmp.also { rawBmp = null }
                }

                val out = ByteArrayOutputStream(48 * 1024)
                cropped!!.compress(Bitmap.CompressFormat.JPEG, 72, out)

                val hdr = VideoFrameHeader(
                    codec = VideoCodec.JPEG,
                    width = image.width,
                    height = image.height,
                    ptsUs = System.nanoTime() / 1_000L,
                ).encode()
                BridgeSessionManager.sendVideoFrame(hdr + out.toByteArray())
                frameCount += 1
                if (frameCount == 1 || frameCount % 15 == 0) {
                    BridgeSessionManager.reportScreenShareFrames(frameCount, image.width, image.height, "JPEG")
                }
            } catch (t: Throwable) {
                CrashLogStore.recordError("ScreenShareFrame", "${t::class.java.simpleName}: ${t.message}", t)
                BridgeSessionManager.reportScreenShareState(false, "Screen share error: ${t.message}")
            } finally {
                runCatching { cropped?.recycle() }
                runCatching { rawBmp?.recycle() }
                runCatching { image.close() }
            }
        }, handler)
        return Triple(reader, jw, jh)
    }

    @SuppressLint("MissingPermission")
    private fun startInternalAudioIfAllowed(projection: MediaProjection) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (!includeAudio) return
        val hasPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            CrashLogStore.recordError(
                "ScreenAudio",
                "RECORD_AUDIO permission not granted; phone audio skipped.",
            )
            return
        }
        if (!audioRunning.compareAndSet(false, true)) return

        val sampleRate = 48_000
        val chunkBytes = 960 * 2 * 2 // 20 ms stereo PCM16
        audioThread = Thread({
            var recorder: AudioRecord? = null
            try {
                val cfg = AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                val fmt = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT,
                ).coerceAtLeast(chunkBytes * 2)
                recorder = AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(minBuf)
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build()
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    CrashLogStore.recordError("ScreenAudio", "AudioPlaybackCapture failed to initialize")
                    return@Thread
                }
                audioRecord = recorder
                val buf = ByteArray(chunkBytes)
                recorder.startRecording()
                while (audioRunning.get()) {
                    val read = recorder.read(buf, 0, buf.size)
                    if (read > 0) {
                        val hdr = AudioFrameHeader(
                            codec = AudioCodec.PCM16_LE,
                            channels = 2,
                            sampleRateHz = sampleRate,
                            ptsUs = System.nanoTime() / 1_000L,
                        ).encode()
                        BridgeSessionManager.sendSystemAudioFrame(hdr + buf.copyOf(read))
                    } else if (read < 0) {
                        break
                    }
                }
            } catch (t: Throwable) {
                if (audioRunning.get()) {
                    CrashLogStore.recordError("ScreenAudio", "Internal audio error: ${t.message}", t)
                }
            } finally {
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
                audioRecord = null
                audioRunning.set(false)
            }
        }, "MobiDockSysAudio").apply { start() }
    }

    private fun stopInternalAudio() {
        audioRunning.set(false)
        runCatching { audioRecord?.stop() }
        runCatching { audioThread?.interrupt() }
        runCatching { audioThread?.join(250) }
        audioThread = null
        audioRecord = null
    }

    private fun releaseMediaObjectsOnly() {
        draining.set(false)
        runCatching { drainThread?.join(400) }
        drainThread = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        runCatching { imageReader?.close() }
        imageReader = null
    }

    private fun stopCapture(reportStopped: Boolean) {
        stopInternalAudio()
        pendingResizeRunnable?.let { bgHandler?.removeCallbacks(it) }
        pendingResizeRunnable = null
        displayListener?.let { displayManager?.unregisterDisplayListener(it) }
        displayListener = null
        displayManager = null
        releaseMediaObjectsOnly()
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        runCatching { bgThread?.quitSafely() }
        bgThread = null
        bgHandler = null
        currentCapW = 0
        currentCapH = 0
        if (reportStopped) {
            BridgeSessionManager.reportScreenShareState(false, "Screen sharing stopped")
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    override fun onDestroy() {
        stopCapture(reportStopped = true)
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
            .setContentText("Streaming phone screen & audio to your PC")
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
        const val ACTION_SET_AUDIO = "dev.deskbridge.app.SCREEN_SET_AUDIO"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_INCLUDE_AUDIO = "include_audio"
        private const val CHANNEL_ID = "mobidock_screen_share"
        private const val NOTIFICATION_ID = 1002
    }
}
