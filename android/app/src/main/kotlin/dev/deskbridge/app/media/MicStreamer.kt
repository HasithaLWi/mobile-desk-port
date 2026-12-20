package dev.deskbridge.app.media

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import dev.deskbridge.app.util.CrashLogStore
import dev.deskbridge.protocol.AudioCodec
import dev.deskbridge.protocol.AudioFrameHeader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures 48 kHz mono PCM16 voice audio (`VOICE_COMMUNICATION` AEC/NS) in 20 ms chunks
 * and emits framed payloads over Channel.AUDIO for the desktop jitter buffer / virtual mic.
 */
class MicStreamer(
    private val onEncodedAudio: (ByteArray) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private var worker: Thread? = null

    @SuppressLint("MissingPermission")
    fun start(sampleRateHz: Int = 48_000, frameMs: Int = 20) {
        if (!running.compareAndSet(false, true)) return
        val chunkBytes = (sampleRateHz * 2 * frameMs) / 1000 // 1920 bytes @ 48kHz/20ms

        worker = Thread({
            var recorder: AudioRecord? = null
            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRateHz,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
                if (minBuf <= 0) {
                    val msg = "Audio buffer unsupported on this phone ($minBuf)"
                    CrashLogStore.recordError("Mic", msg)
                    onError(msg)
                    return@Thread
                }
                val bufSize = minBuf.coerceAtLeast(chunkBytes * 2)
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sampleRateHz,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize,
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    val msg = "AudioRecord failed to initialize"
                    CrashLogStore.recordError("Mic", msg)
                    onError(msg)
                    return@Thread
                }
                val buffer = ByteArray(chunkBytes)
                recorder.startRecording()
                while (running.get()) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        val hdr = AudioFrameHeader(
                            codec = AudioCodec.PCM16_LE,
                            channels = 1,
                            sampleRateHz = sampleRateHz,
                            ptsUs = System.nanoTime() / 1_000L,
                        ).encode()
                        onEncodedAudio(hdr + buffer.copyOf(read))
                    } else if (read < 0) {
                        val msg = "Microphone read error ($read)"
                        CrashLogStore.recordError("Mic", msg)
                        onError(msg)
                        break
                    }
                }
            } catch (t: Throwable) {
                val msg = "Microphone error: ${t::class.java.simpleName}: ${t.message}"
                CrashLogStore.recordError("Mic", msg, t)
                onError(msg)
            } finally {
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
                running.set(false)
            }
        }, "MobiDockMic").apply { start() }
    }

    fun stop() {
        running.set(false)
        worker?.interrupt()
        worker = null
    }
}
