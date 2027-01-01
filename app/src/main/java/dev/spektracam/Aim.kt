package dev.spektracam

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * 1.5.196 (Tom: a flash fired at once, with no pre-flash, although the scene had completely changed): where the phone
 * points, from the game rotation vector (gyro + accelerometer, no compass). Runs only while a pre-flash reading is
 * kept, so it costs nothing the rest of the time.
 */
class Aim(context: Context) : SensorEventListener {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val sensor = sm?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) ?: sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    @Volatile private var q: FloatArray? = null
    private var on = false

    /** The latest orientation (unit quaternion x, y, z, w), or null before the first reading / without a sensor. */
    val now: FloatArray? get() = q?.copyOf()

    fun start() { if (on || sensor == null) return; on = true; sm?.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI) }
    fun stop() { if (!on) return; on = false; sm?.unregisterListener(this); q = null }

    override fun onSensorChanged(e: SensorEvent) {
        val v = e.values
        val w = if (v.size >= 4) v[3] else sqrt((1f - v[0] * v[0] - v[1] * v[1] - v[2] * v[2]).coerceAtLeast(0f))
        q = floatArrayOf(v[0], v[1], v[2], w)
    }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    companion object {
        /** Angle in degrees between two orientations (quaternions). */
        fun degrees(a: FloatArray, b: FloatArray): Float {
            val d = abs(a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3]).coerceAtMost(1f)
            return Math.toDegrees(2.0 * acos(d.toDouble())).toFloat()
        }
    }
}
