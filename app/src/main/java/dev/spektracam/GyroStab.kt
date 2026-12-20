package dev.spektracam

import android.content.ContentValues
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.HandlerThread
import android.os.Handler
import android.os.SystemClock
import android.provider.MediaStore
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 1.5.124 (from the Unspektrawesome review, Tom picked all five video ideas): our own video stabilisation from the
 * gyroscope, instead of the phone's. The gyro's rotation is integrated into the camera's orientation; a smoothed
 * "virtual camera" follows it slowly (time constant [TAU_S]), never further than the crop margin allows; each frame is
 * re-projected from the real camera to the virtual one (rotation homography K·Rᵀa·Rs·K⁻¹) when it goes to the encoder.
 * The image is zoomed by [ZOOM] so the moved frame's edges stay out of sight.
 *
 * Axes: the recorded picture is upright in the phone's portrait frame, so camera X = device x (right), camera Y =
 * −device y (down), camera Z (forward, back camera) = −device z.
 *
 * It also logs the raw gyro and accelerometer as a Gyroflow "gcsv" file beside the clip (pref gyroLog), so a clip can
 * be stabilised again on a computer with Gyroflow.
 */
class GyroStab(private val context: Context) : SensorEventListener {
    companion object {
        const val TAU_S = 0.6
        const val ZOOM = 1.12f
        /** Frame time used for the rotation: the frame's start plus about half its readout. */
        const val MID_FRAME_NS = 8_000_000L
        private const val CAP = 4096
    }

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private var thread: HandlerThread? = null

    // Orientation history (camera → world quaternions), written on the sensor thread.
    private val hTs = LongArray(CAP)
    private val hQ = DoubleArray(CAP * 4)
    @Volatile private var hN = 0L
    private val q = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
    private var lastTs = -1L

    // Virtual camera (GL thread).
    private val qs = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
    private var qsTs = -1L

    /** Focal length in pixels of the long side of the upright frame (set by the renderer). */
    @Volatile var focalOverLong = 0f

    // Gyroflow log.
    private var log: StringBuilder? = null
    private var logT0 = 0L
    private var lastAcc = floatArrayOf(0f, 0f, 0f)

    val available: Boolean get() = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null

    fun start(withLog: Boolean) {
        if (thread != null) return
        val t = HandlerThread("gyro").apply { start() }
        thread = t
        hN = 0; lastTs = -1L; qsTs = -1L
        q[0] = 1.0; q[1] = 0.0; q[2] = 0.0; q[3] = 0.0
        qs[0] = 1.0; qs[1] = 0.0; qs[2] = 0.0; qs[3] = 0.0
        log = if (withLog) StringBuilder(1 shl 20) else null
        logT0 = SystemClock.elapsedRealtimeNanos()
        val h = Handler(t.looper)
        sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST, h) }
        if (withLog) sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST, h) }
    }

    fun stop() {
        sm.unregisterListener(this)
        thread?.quitSafely(); thread = null
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_ACCELEROMETER) { lastAcc = floatArrayOf(e.values[0], e.values[1], e.values[2]); return }
        if (e.sensor.type != Sensor.TYPE_GYROSCOPE) return
        val ts = e.timestamp
        val wx = e.values[0].toDouble(); val wy = -e.values[1].toDouble(); val wz = -e.values[2].toDouble()
        if (lastTs > 0) {
            val dt = (ts - lastTs) * 1e-9
            if (dt in 0.0..0.1) integrate(wx * dt, wy * dt, wz * dt)
        }
        lastTs = ts
        val n = hN
        val k = (n % CAP).toInt()
        hTs[k] = ts
        for (i in 0..3) hQ[k * 4 + i] = q[i]
        hN = n + 1
        log?.let { sb ->
            // t in µs since the log started, gyro in 1e-4 rad/s and acceleration in 1e-4 g (device axes, as measured).
            if (sb.length < 60_000_000) sb.append((ts - logT0) / 1000).append(',')
                .append((e.values[0] * 1e4f).toInt()).append(',').append((e.values[1] * 1e4f).toInt()).append(',').append((e.values[2] * 1e4f).toInt()).append(',')
                .append((lastAcc[0] / 9.80665f * 1e4f).toInt()).append(',').append((lastAcc[1] / 9.80665f * 1e4f).toInt()).append(',').append((lastAcc[2] / 9.80665f * 1e4f).toInt()).append('\n')
        }
    }

    /** q ← q ⊗ exp(½·θ), θ = body rotation vector. */
    private fun integrate(ax: Double, ay: Double, az: Double) {
        val a = sqrt(ax * ax + ay * ay + az * az)
        if (a < 1e-12) return
        val s = sin(a / 2) / a; val c = cos(a / 2)
        val bw = c; val bx = ax * s; val by = ay * s; val bz = az * s
        val w = q[0]; val x = q[1]; val y = q[2]; val z = q[3]
        q[0] = w * bw - x * bx - y * by - z * bz
        q[1] = w * bx + x * bw + y * bz - z * by
        q[2] = w * by - x * bz + y * bw + z * bx
        q[3] = w * bz + x * by - y * bx + z * bw
        val n = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]); for (i in 0..3) q[i] /= n
    }

    /** The real camera's orientation at [ts] (boot clock), interpolated in the history; null without data. */
    private fun orientationAt(ts: Long): DoubleArray? {
        val n = hN
        if (n < 2) return null
        val lo = maxOf(0L, n - CAP + 1)
        var i = n - 1
        while (i > lo && hTs[(i % CAP).toInt()] > ts) i--
        val a = (i % CAP).toInt(); val b = ((i + 1).coerceAtMost(n - 1) % CAP).toInt()
        val ta = hTs[a]; val tb = hTs[b]
        val f = if (tb > ta) ((ts - ta).toDouble() / (tb - ta)).coerceIn(0.0, 1.0) else 0.0
        return slerp(DoubleArray(4) { hQ[a * 4 + it] }, DoubleArray(4) { hQ[b * 4 + it] }, f)
    }

    /**
     * Rotation (3×3, row-major) taking a virtual-camera ray to the real camera's ray, for the frame stamped [camTs]
     * (the camera's clock); null = no correction. [halfShortPx] and [focalPx] give the crop's angular margin.
     */
    fun correction(camTs: Long, focalPx: Float, halfShortPx: Float): FloatArray? {
        val boot = SystemClock.elapsedRealtimeNanos(); val mono = System.nanoTime()
        val ts = (if (abs(camTs - boot) < abs(camTs - mono)) camTs else camTs + (boot - mono)) + MID_FRAME_NS
        val qa = orientationAt(ts) ?: return null
        if (qsTs < 0) { System.arraycopy(qa, 0, qs, 0, 4); qsTs = ts }
        val dt = ((ts - qsTs) * 1e-9).coerceIn(0.0, 0.2); qsTs = ts
        var nq = slerp(qs, qa, 1 - exp(-dt / TAU_S))
        // Never further from the real camera than the zoom's margin allows (a third kept for rotation and roll).
        val margin = atan(halfShortPx * (1 - 1 / ZOOM) * 0.67 / focalPx)
        val ang = angle(nq, qa)
        if (ang > margin) nq = slerp(nq, qa, 1 - margin / ang)
        System.arraycopy(nq, 0, qs, 0, 4)
        // R = Raᵀ · Rs
        val ra = matrix(qa); val rs = matrix(qs)
        return FloatArray(9) { k -> val r = k / 3; val c = k % 3; (ra[0 * 3 + r] * rs[0 * 3 + c] + ra[1 * 3 + r] * rs[1 * 3 + c] + ra[2 * 3 + r] * rs[2 * 3 + c]).toFloat() }
    }

    /** 1.5.125: rolling shutter: readout time first → last sensor row, exposure, and which way rows run in the upright frame. */
    @Volatile var skewNs = 0L
    @Volatile var exposureNs = 0L
    /** Sensor orientation (degrees): 90 → row 0 is the upright frame's right edge (u = 1), 270 → its left edge. */
    @Volatile var sensorDegrees = 90

    /**
     * Rotations for [n] + 1 moments across the frame's readout (row 0 … last row), each Ra(t)ᵀ·Rs against the virtual
     * camera of the last [correction] call; null without gyro data.
     */
    fun readout(camTs: Long, n: Int): Array<FloatArray>? {
        if (qsTs < 0) return null
        val boot = SystemClock.elapsedRealtimeNanos(); val mono = System.nanoTime()
        val start = (if (abs(camTs - boot) < abs(camTs - mono)) camTs else camTs + (boot - mono)) + exposureNs / 2
        val rs = matrix(qs)
        return Array(n + 1) { i ->
            val qa = orientationAt(start + skewNs * i / n) ?: return null
            val ra = matrix(qa)
            FloatArray(9) { k -> val r = k / 3; val c = k % 3; (ra[0 * 3 + r] * rs[0 * 3 + c] + ra[1 * 3 + r] * rs[1 * 3 + c] + ra[2 * 3 + r] * rs[2 * 3 + c]).toFloat() }
        }
    }

    /** Readout share (0 = first row read) of a point at texture u of the upright frame. */
    fun readoutAt(u: Float): Float = if (sensorDegrees == 270) u else 1f - u

    private fun angle(a: DoubleArray, b: DoubleArray): Double {
        val d = abs(a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3]).coerceAtMost(1.0)
        return 2 * acos(d)
    }

    private fun slerp(a: DoubleArray, b0: DoubleArray, t: Double): DoubleArray {
        var d = a[0] * b0[0] + a[1] * b0[1] + a[2] * b0[2] + a[3] * b0[3]
        val b = if (d < 0) { d = -d; DoubleArray(4) { -b0[it] } } else b0
        if (d > 0.9995) {
            val r = DoubleArray(4) { a[it] + t * (b[it] - a[it]) }
            val n = sqrt(r.sumOf { it * it }); return DoubleArray(4) { r[it] / n }
        }
        val th = acos(d); val s = sin(th)
        val wa = sin((1 - t) * th) / s; val wb = sin(t * th) / s
        return DoubleArray(4) { wa * a[it] + wb * b[it] }
    }

    private fun matrix(q: DoubleArray): DoubleArray {
        val (w, x, y, z) = q
        return doubleArrayOf(
            1 - 2 * (y * y + z * z), 2 * (x * y - w * z), 2 * (x * z + w * y),
            2 * (x * y + w * z), 1 - 2 * (x * x + z * z), 2 * (y * z - w * x),
            2 * (x * z - w * y), 2 * (y * z + w * x), 1 - 2 * (x * x + y * y),
        )
    }

    /**
     * Writes the Gyroflow log (Documents/Safelight/<clip>.gcsv) with time zero at the clip's first frame [clipT0Mono]
     * (CLOCK_MONOTONIC, as the recorder keeps it).
     */
    fun saveLog(clipName: String, clipT0Mono: Long) {
        val sb = log ?: return
        log = null
        if (sb.isEmpty() || clipName.isBlank()) return
        try {
            val t0Boot = if (clipT0Mono > 0) clipT0Mono + (SystemClock.elapsedRealtimeNanos() - System.nanoTime()) else logT0
            val shiftUs = (t0Boot - logT0) / 1000
            val head = StringBuilder()
                .append("GYROFLOW IMU LOG\nversion,1.3\nid,safelight\norientation,XYZ\n")
                .append("note,Android device axes (x right, y up, z out of the screen in portrait)\n")
                .append("vendor,Safelight\nvideofilename,").append(clipName).append('\n')
                .append("tscale,0.000001\ngscale,0.0001\nascale,0.0001\nt,gx,gy,gz,ax,ay,az\n")
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, clipName.substringBeforeLast('.') + ".gcsv")
                put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Documents/Safelight")
            }
            val u = context.contentResolver.insert(MediaStore.Files.getContentUri("external"), values) ?: return
            context.contentResolver.openOutputStream(u)?.bufferedWriter()?.use { w ->
                w.write(head.toString())
                // Shift every time so 0 is the clip's first frame (samples before it come out negative).
                for (line in sb.lineSequence()) {
                    if (line.isEmpty()) continue
                    val c = line.indexOf(',')
                    w.write((line.substring(0, c).toLong() - shiftUs).toString()); w.write(line, c, line.length - c); w.write("\n")
                }
            }
        } catch (e: Exception) { android.util.Log.w("GyroStab", "gcsv", e) }
    }
}
