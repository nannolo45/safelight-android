package dev.spektracam

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Output frame shapes (crops of the sensor's 4:3). Ratios are long side : short side. */
object Frames {
    val RATIOS = listOf("4:3" to 4f / 3, "3:2" to 1.5f, "1:1" to 1f, "16:9" to 16f / 9, "65:24" to 65f / 24)

    fun ratioOf(id: String): Float = RATIOS.firstOrNull { it.first == id }?.second ?: RATIOS[0].second

    /** Centred crop of a w×h image to [ratio] (long:short), as x, y, cw, ch. Works for portrait and landscape. */
    fun cropRect(w: Int, h: Int, ratio: Float): IntArray {
        val long = max(w, h)
        val short = min(w, h)
        val own = long.toFloat() / short
        if (short <= 0 || abs(ratio - own) < 1e-3f) return intArrayOf(0, 0, w, h)
        var cl = long
        var cs = short
        if (ratio > own) cs = even(long / ratio) else cl = even(short * ratio)
        cl = cl.coerceIn(2, long); cs = cs.coerceIn(2, short)
        val cw = if (w >= h) cl else cs
        val ch = if (w >= h) cs else cl
        return intArrayOf((w - cw) / 2, (h - ch) / 2, cw, ch)
    }

    /** Floor to an even number of pixels (the small epsilon absorbs float error on exact ratios). */
    private fun even(v: Float): Int = ((v + 1e-3f).toInt()) and 1.inv()
}

/** Manual-focus slider (0..100) ↔ lens focus distance in dioptres. */
object FocusScale {
    private const val FAR_M = 25f
    private const val INF_POS = 96

    /** 0 → the lens's minimum focus distance, ≥96 → infinity (0 dioptres); logarithmic in between. */
    fun diopters(pos: Int, minFocusDiopters: Float): Float {
        if (minFocusDiopters <= 0f || pos >= INF_POS) return 0f
        val near = 1f / minFocusDiopters
        if (near >= FAR_M) return 0f
        val p = pos.coerceAtLeast(0) / INF_POS.toFloat()
        val dist = near * (FAR_M / near).pow(p)
        return (1f / dist).coerceIn(0f, minFocusDiopters)
    }

    fun label(diopters: Float): String {
        if (diopters < 0.045f) return "∞"
        val m = 1f / diopters
        return when {
            m < 1f -> "${(m * 100).roundToInt()} cm"
            m < 10f -> "%.1f m".format(java.util.Locale.US, m)
            else -> "${m.roundToInt()} m"
        }
    }
}

/** Live histogram maths on the output (post-look) image. */
object Histogram {
    /** Counts of [luma] (0..1) in [n] bins, scaled so the tallest bin is 1 (all zero for no samples). */
    fun bins(luma: FloatArray, n: Int = 32): FloatArray {
        val out = FloatArray(n)
        for (v in luma) out[(v.coerceIn(0f, 1f) * n).toInt().coerceAtMost(n - 1)] += 1f
        val top = out.max()
        if (top > 0f) for (i in out.indices) out[i] /= top
        return out
    }

    /** Share of samples whose brightest channel is at or above [threshold]. */
    fun clippedFraction(maxChannel: FloatArray, threshold: Float = 0.98f): Float {
        if (maxChannel.isEmpty()) return 0f
        return maxChannel.count { it >= threshold }.toFloat() / maxChannel.size
    }
}

/**
 * Sensor ↔ upright preview coordinates, shared by tap-to-focus, spot metering and face detection.
 * (u, v) is a point of the displayed, upright preview (0..1, origin top left); (sx, sy) the same point
 * in the sensor's active array, normalised to 0..1.
 */
object FaceMap {
    /** Preview → sensor. [orientation] = SENSOR_ORIENTATION, [front] = the preview is mirrored. */
    fun toSensor(u: Float, v: Float, orientation: Int, front: Boolean): Pair<Float, Float> {
        val uu = if (front) 1f - u else u
        return when (orientation) {
            90 -> v to 1f - uu
            180 -> 1f - uu to 1f - v
            270 -> 1f - v to uu
            else -> uu to v
        }
    }

    /** Sensor → preview: the exact inverse of [toSensor]. */
    fun toPreview(sx: Float, sy: Float, orientation: Int, front: Boolean): Pair<Float, Float> {
        val (uu, v) = when (orientation) {
            90 -> 1f - sy to sx
            180 -> 1f - sx to 1f - sy
            270 -> sy to 1f - sx
            else -> sx to sy
        }
        return (if (front) 1f - uu else uu) to v
    }

    /** A rectangle in normalised sensor coordinates (left, top, right, bottom) → the upright preview's (u0, v0, u1, v1). */
    fun rectToPreview(l: Float, t: Float, r: Float, b: Float, orientation: Int, front: Boolean): FloatArray {
        val (ua, va) = toPreview(l, t, orientation, front)
        val (ub, vb) = toPreview(r, b, orientation, front)
        return floatArrayOf(minOf(ua, ub).coerceIn(0f, 1f), minOf(va, vb).coerceIn(0f, 1f), maxOf(ua, ub).coerceIn(0f, 1f), maxOf(va, vb).coerceIn(0f, 1f))
    }

    /** A preview rectangle (u0, v0, u1, v1) → normalised sensor rectangle (left, top, right, bottom). */
    fun rectToSensor(rect: FloatArray, orientation: Int, front: Boolean): FloatArray {
        val (xa, ya) = toSensor(rect[0], rect[1], orientation, front)
        val (xb, yb) = toSensor(rect[2], rect[3], orientation, front)
        return floatArrayOf(minOf(xa, xb).coerceIn(0f, 1f), minOf(ya, yb).coerceIn(0f, 1f), maxOf(xa, xb).coerceIn(0f, 1f), maxOf(ya, yb).coerceIn(0f, 1f))
    }
}

/** Which detected face autofocus follows, and the small box around an eye. Rectangles are (u0, v0, u1, v1) in the upright preview. */
object Tracking {
    /**
     * Index of the face to follow, or -1 for none. With a user pick ([pickU] ≥ 0) it is the face under that point (else the
     * nearest centre within a quarter of the frame); otherwise the largest face, preferring those near the middle.
     */
    fun choose(faces: List<FloatArray>, pickU: Float = -1f, pickV: Float = -1f): Int {
        if (faces.isEmpty()) return -1
        fun cx(f: FloatArray) = (f[0] + f[2]) / 2
        fun cy(f: FloatArray) = (f[1] + f[3]) / 2
        if (pickU >= 0f) {
            faces.indexOfFirst { pickU in it[0]..it[2] && pickV in it[1]..it[3] }.let { if (it >= 0) return it }
            val d = faces.map { Math.hypot((cx(it) - pickU).toDouble(), (cy(it) - pickV).toDouble()) }
            val i = d.indices.minByOrNull { d[it] }!!
            if (d[i] < 0.25) return i
        }
        val score = faces.map { f ->
            val area = (f[2] - f[0]) * (f[3] - f[1])
            area / (1f + 4f * Math.hypot((cx(f) - 0.5).toDouble(), (cy(f) - 0.5).toDouble()).toFloat())
        }
        return score.indices.maxByOrNull { score[it] }!!
    }

    /** Whether (u, v) lies inside [rect] grown by [margin] on every side. */
    fun hit(rect: FloatArray, u: Float, v: Float, margin: Float = 0.02f) =
        u in (rect[0] - margin)..(rect[2] + margin) && v in (rect[1] - margin)..(rect[3] + margin)

    /** The eye (as u, v) closer to the reference point; ties go to the first. */
    fun nearestEye(a: FloatArray, b: FloatArray, refU: Float, refV: Float): FloatArray {
        val da = Math.hypot((a[0] - refU).toDouble(), (a[1] - refV).toDouble())
        val db = Math.hypot((b[0] - refU).toDouble(), (b[1] - refV).toDouble())
        return if (db < da) b else a
    }

    /** A small box (u0, v0, u1, v1) around an eye at (u, v); [half] is the half-width in preview units, clamped inside the frame. */
    fun eyeBox(u: Float, v: Float, half: Float): FloatArray {
        val h = half.coerceIn(0.015f, 0.12f)
        return floatArrayOf((u - h).coerceAtLeast(0f), (v - h).coerceAtLeast(0f), (u + h).coerceAtMost(1f), (v + h).coerceAtMost(1f))
    }

    /** True when two rectangles differ by more than [tol] anywhere (so the camera is only re-aimed on real movement). */
    fun moved(a: FloatArray?, b: FloatArray?, tol: Float = 0.02f): Boolean {
        if (a == null || b == null) return (a == null) != (b == null)
        return (0..3).any { Math.abs(a[it] - b[it]) > tol }
    }
}
