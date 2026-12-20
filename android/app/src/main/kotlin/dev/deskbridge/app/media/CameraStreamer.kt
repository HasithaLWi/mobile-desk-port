package dev.deskbridge.app.media

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import dev.deskbridge.app.util.CrashLogStore
import dev.deskbridge.protocol.VideoCodec
import dev.deskbridge.protocol.VideoFrameHeader
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Streams Android Camera2 frames encoded as JPEG inside [VideoFrameHeader] payloads over Channel.VIDEO.
 * All camera setup and callbacks run on a background `HandlerThread` and guard against platform errors.
 */
class CameraStreamer(
    private val context: Context,
    private val onEncodedFrame: (ByteArray, Int, Int, Int) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val stopping = AtomicBoolean(false)
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var lastFrameMs: Long = 0L
    private var framesSent: Int = 0

    @SuppressLint("MissingPermission")
    fun start(
        preferredW: Int = 640,
        preferredH: Int = 480,
        targetFps: Int = 15,
        frontCamera: Boolean = false,
    ) {
        stop()
        stopping.set(false)
        val bgThread = HandlerThread("MobiDockCamera").apply { start() }
        val bgHandler = Handler(bgThread.looper)
        thread = bgThread
        handler = bgHandler
        framesSent = 0

        bgHandler.post {
            if (stopping.get()) return@post
            runCatching {
                val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                val targetFacing = if (frontCamera) {
                    CameraCharacteristics.LENS_FACING_FRONT
                } else {
                    CameraCharacteristics.LENS_FACING_BACK
                }
                val cameraId = mgr.cameraIdList.firstOrNull { id ->
                    mgr.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing
                } ?: mgr.cameraIdList.firstOrNull() ?: error("No camera available on device")

                val chars = mgr.getCameraCharacteristics(cameraId)
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val supported = map?.getOutputSizes(ImageFormat.YUV_420_888).orEmpty()
                val chosen = supported
                    .filter { it.width <= 1280 && it.height <= 960 }
                    .minByOrNull { abs(it.width - preferredW) + abs(it.height - preferredH) }
                val width = chosen?.width ?: preferredW
                val height = chosen?.height ?: preferredH
                val minIntervalMs = 1000L / targetFps.coerceIn(1, 30)

                val reader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 2)
                imageReader = reader
                reader.setOnImageAvailableListener({ ir ->
                    if (stopping.get()) return@setOnImageAvailableListener
                    val image = runCatching { ir.acquireLatestImage() }.getOrNull()
                        ?: return@setOnImageAvailableListener
                    try {
                        val now = System.currentTimeMillis()
                        if (now - lastFrameMs < minIntervalMs) return@setOnImageAvailableListener
                        lastFrameMs = now
                        val nv21 = yuv420ToNv21(image)
                        val out = ByteArrayOutputStream(32 * 1024)
                        YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
                            .compressToJpeg(Rect(0, 0, image.width, image.height), 70, out)
                        val hdr = VideoFrameHeader(
                            codec = VideoCodec.JPEG,
                            width = image.width,
                            height = image.height,
                            ptsUs = System.nanoTime() / 1_000L,
                        ).encode()
                        framesSent += 1
                        onEncodedFrame(hdr + out.toByteArray(), framesSent, image.width, image.height)
                    } catch (t: Throwable) {
                        CrashLogStore.recordError("WebcamFrame", "${t::class.java.simpleName}: ${t.message}", t)
                        onError("Camera frame error: ${t.message}")
                    } finally {
                        runCatching { image.close() }
                    }
                }, bgHandler)

                mgr.openCamera(
                    cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(device: CameraDevice) {
                            if (stopping.get()) {
                                runCatching { device.close() }
                                return
                            }
                            cameraDevice = device
                            val surface = reader.surface
                            runCatching {
                                @Suppress("DEPRECATION")
                                device.createCaptureSession(
                                    listOf(surface),
                                    object : CameraCaptureSession.StateCallback() {
                                        override fun onConfigured(session: CameraCaptureSession) {
                                            if (stopping.get()) {
                                                runCatching { session.close() }
                                                return
                                            }
                                            captureSession = session
                                            runCatching {
                                                val req = device
                                                    .createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                                                    .apply { addTarget(surface) }
                                                    .build()
                                                session.setRepeatingRequest(req, null, bgHandler)
                                            }.onFailure { err ->
                                                CrashLogStore.recordError("Webcam", "Preview start failed: ${err.message}", err)
                                                onError("Camera preview failed: ${err.message}")
                                                stop()
                                            }
                                        }

                                        override fun onConfigureFailed(session: CameraCaptureSession) {
                                            val msg = "Camera session configuration failed (${width}x${height})"
                                            CrashLogStore.recordError("Webcam", msg)
                                            onError(msg)
                                            stop()
                                        }
                                    },
                                    bgHandler,
                                )
                            }.onFailure { err ->
                                CrashLogStore.recordError("Webcam", "Session create failed: ${err.message}", err)
                                onError("Unable to start camera session: ${err.message}")
                                stop()
                            }
                        }

                        override fun onDisconnected(device: CameraDevice) {
                            onError("Camera disconnected.")
                            stop()
                        }

                        override fun onError(device: CameraDevice, error: Int) {
                            val msg = "Camera error code: $error"
                            CrashLogStore.recordError("Webcam", msg)
                            onError(msg)
                            stop()
                        }
                    },
                    bgHandler,
                )
            }.onFailure { err ->
                val msg = "Unable to open camera: ${err::class.java.simpleName}: ${err.message}"
                CrashLogStore.recordError("Webcam", msg, err)
                onError(msg)
                stop()
            }
        }
    }

    fun stop() {
        stopping.set(true)
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { thread?.quitSafely() }
        thread = null
        handler = null
    }

    private fun yuv420ToNv21(image: Image): ByteArray {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val uvSize = ySize / 2
        val nv21 = ByteArray(ySize + uvSize)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val yCap = yBuf.capacity()
        var pos = 0
        for (row in 0 until height) {
            val rowStart = row * yPlane.rowStride
            for (col in 0 until width) {
                val idx = rowStart + col * yPlane.pixelStride
                nv21[pos++] = if (idx < yCap) yBuf.get(idx) else 0
            }
        }

        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val uCap = uBuf.capacity()
        val vCap = vBuf.capacity()
        for (row in 0 until height / 2) {
            val uRow = row * uPlane.rowStride
            val vRow = row * vPlane.rowStride
            for (col in 0 until width / 2) {
                val vi = vRow + col * vPlane.pixelStride
                val ui = uRow + col * uPlane.pixelStride
                if (pos < nv21.size) nv21[pos++] = if (vi < vCap) vBuf.get(vi) else 128.toByte()
                if (pos < nv21.size) nv21[pos++] = if (ui < uCap) uBuf.get(ui) else 128.toByte()
            }
        }
        return nv21
    }
}
