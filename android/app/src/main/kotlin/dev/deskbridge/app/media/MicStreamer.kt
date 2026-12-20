package dev.deskbridge.app.media

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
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
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(chunkBytes * 2)

        worker = Thread({
            var recorder: AudioRecord? = null
            try {
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sampleRateHz,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf,
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    onError("AudioRecord failed to initialize")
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
                    }
                }
            } catch (t: Throwable) {
                onError("Microphone error: ${t.message}")
            } finally {
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
                running.set(false)
            }
        }, "DeskBridgeMic").apply { start() }
    }

    fun stop() {
        running.set(false)
        worker?.interrupt()
        worker = null
    }
}
