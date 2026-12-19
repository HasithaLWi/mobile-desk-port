package dev.deskbridge.protocol

import kotlinx.coroutines.flow.Flow

/**
 * Hardware abstraction boundaries separating Android OS/device APIs from testable core protocol logic.
 */
interface TouchpadSource {
    val packets: Flow<InputPacket>
}

interface CameraCapturePort {
    suspend fun startStream(width: Int, height: Int, fps: Int, bitrateBps: Int, frontCamera: Boolean)
    suspend fun stopStream()
}

interface AudioCapturePort {
    suspend fun startMicrophone(sampleRateHz: Int = 48_000, frameMs: Int = 20)
    suspend fun stopMicrophone()
}

interface SensorSource {
    val samples: Flow<InputPacket>
    suspend fun setEnabled(enabled: Boolean)
}

interface BiometricSigner {
    suspend fun authorizeChallenge(actionLabel: String, challenge: ByteArray): Result<ByteArray>
}
