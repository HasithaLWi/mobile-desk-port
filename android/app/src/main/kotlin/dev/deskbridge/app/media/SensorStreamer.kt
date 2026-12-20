package dev.deskbridge.app.media

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import dev.deskbridge.protocol.InputPacket
import dev.deskbridge.protocol.InputPacketKind

/**
 * Streams Android orientation / motion sensor samples (`GAME_ROTATION_VECTOR` or accelerometer)
 * as compact 24-byte `SENSOR_SAMPLE` packets over the encrypted UDP channel.
 */
class SensorStreamer(
    context: Context,
    private val onSample: (InputPacket) -> Unit,
) : SensorEventListener {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotationSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private var lastSentMs: Long = 0L
    private var active: Boolean = false

    fun start(): Boolean {
        if (active) return true
        val sensor = rotationSensor ?: return false
        active = sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        return active
    }

    fun stop() {
        if (!active) return
        sensorManager.unregisterListener(this)
        active = false
    }

    override fun onSensorChanged(event: SensorEvent?) {
        val ev = event ?: return
        val now = System.currentTimeMillis()
        if (now - lastSentMs < MIN_INTERVAL_MS) return
        lastSentMs = now

        val vals = ev.values
        val x = vals.getOrElse(0) { 0f }
        val y = vals.getOrElse(1) { 0f }
        val z = vals.getOrElse(2) { 0f }
        onSample(
            InputPacket(
                kind = InputPacketKind.SENSOR_SAMPLE,
                x = x,
                y = y,
                auxA = z,
                auxB = ev.sensor.type.toFloat(),
            ),
        )
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val MIN_INTERVAL_MS = 25L // ~40 Hz smooth motion stream
    }
}
