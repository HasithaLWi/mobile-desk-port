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
import dev.deskbridge.protocol.VideoCodec
import dev.deskbridge.protocol.VideoFrameHeader
import java.io.ByteArrayOutputStream

/**
 * Streams Android Camera2 frames encoded as JPEG inside [VideoFrameHeader] payloads over Channel.VIDEO.
 * Compatible directly with Rust's pure-Rust `zune-jpeg` decoder + `wgpu` viewport + shared-memory webcam.
 */
class CameraStreamer(
    private val context: Context,
    private val onEncodedFrame: (ByteArray) -> Unit,
    private val onError: (String) -> Unit,
) {
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var lastFrameMs: Long = 0L

    @SuppressLint("MissingPermission")
    fun start(width: Int = 640, height: Int = 480, targetFps: Int = 15, frontCamera: Boolean = false) {
        stop()
        val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val targetFacing = if (frontCamera) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val cameraId = mgr.cameraIdList.firstOrNull { id ->
            mgr.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing
        } ?: mgr.cameraIdList.firstOrNull() ?: run {
            onError("No camera available on device")
            return
        }

        val minIntervalMs = (1000L / targetFps.coerceIn(1, 30))
        val bgThread = HandlerThread("DeskBridgeCamera").apply { start() }
        val bgHandler = Handler(bgThread.looper)
        thread = bgThread
        handler = bgHandler

        val reader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ ir ->
            val image = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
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
                onEncodedFrame(hdr + out.toByteArray())
            } catch (t: Throwable) {
                onError("Camera frame error: ${t.message}")
            } finally {
                image.close()
            }
        }, bgHandler)

        runCatching {
            mgr.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        cameraDevice = device
                        val surface = reader.surface
                        @Suppress("DEPRECATION")
                        device.createCaptureSession(
                            listOf(surface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    captureSession = session
                                    val req = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                        addTarget(surface)
                                    }.build()
                                    session.setRepeatingRequest(req, null, bgHandler)
                                }

                                override fun onConfigureFailed(session: CameraCaptureSession) {
                                    onError("Camera session configuration failed")
                                }
                            },
                            bgHandler,
                        )
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        stop()
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        onError("Camera2 error code: $error")
                        stop()
                    }
                },
                bgHandler,
            )
        }.onFailure { err ->
            onError("Unable to open camera: ${err.message}")
            stop()
        }
    }

    fun stop() {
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
        var pos = 0
        for (row in 0 until height) {
            val rowStart = row * yPlane.rowStride
            for (col in 0 until width) {
                nv21[pos++] = yBuf.get(rowStart + col * yPlane.pixelStride)
            }
        }

        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        for (row in 0 until height / 2) {
            val uRow = row * uPlane.rowStride
            val vRow = row * vPlane.rowStride
            for (col in 0 until width / 2) {
                nv21[pos++] = vBuf.get(vRow + col * vPlane.pixelStride)
                nv21[pos++] = uBuf.get(uRow + col * uPlane.pixelStride)
            }
        }
        return nv21
    }
}
