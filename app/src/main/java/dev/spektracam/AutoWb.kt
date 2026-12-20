package dev.spektracam

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/**
 * White balance refinement on top of the camera's auto white balance (1.2.0).
 *
 * Phone AWB deliberately leaves warm light warm ("keep the ambience"); on the Find X3 Neo a lamp-lit room came out
 * clearly orange, and the film looks then add their own warmth. This measures the cast that is left, along the
 * amber–blue axis only (the direction light sources differ in), and removes [strength] of it through the look's
 * Warmth, so the same correction happens in the preview, the photo (RAW or JPEG), video and the Lab.
 *
 * The estimate favours near-neutral mid-tones (a wall, a ceiling, paper): strongly coloured things and the darkest
 * and brightest areas count for little, so a red sofa or a sunset sky doesn't drag it. The correction is capped, so a
 * scene that really is warm (candlelight, sunset) keeps much of its mood.
 */
object AutoWb {
    /** Share of the remaining cast removed: 0 = the camera's AWB as it is. Settings › Capture › Processing. */
    @Volatile var strength = 0.6f
    val STRENGTHS = listOf("camera" to 0f, "natural" to 0.6f, "neutral" to 0.9f)

    /** ln(R/B) change per unit of Look.warm (Look.wbGains: R × 2^(0.6w), B × 2^(−0.6w)). */
    private const val PER_WARM = 0.8318f
    /** At most this much Warmth either way (≈ ±0.6 stop on red and on blue). */
    const val MAX_SHIFT = 1.0f
    /** 1.4.1, preview: share of the gap closed per meter (7.5 a second → ≈2.5 s to settle), and the most per meter. */
    const val SMOOTH = 0.05f
    const val MAX_STEP = 0.03f
    /** Frames whose median (camera-linear) is under this are only noise: they don't move the estimate. */
    const val MIN_MEDIAN = 0.004f
    /** Casts smaller than this (in ln(R/B)) are left alone. */
    private const val DEAD = 0.04f

    /**
     * The amber–blue cast of linear RGB samples ([n] triplets in [rgb]): weighted mean of ln(R/B), 0 = neutral,
     * positive = warm. NaN if there is nothing to judge by.
     */
    fun cast(rgb: FloatArray, n: Int): Float {
        if (n <= 0) return Float.NaN
        val lum = FloatArray(n) { i -> 0.2126f * rgb[i * 3] + 0.7152f * rgb[i * 3 + 1] + 0.0722f * rgb[i * 3 + 2] }
        val sorted = lum.copyOf(); sorted.sort()
        val med = sorted[n / 2]
        val hi = sorted[(n * 0.98f).toInt().coerceAtMost(n - 1)]
        if (med <= 1e-6f) return Float.NaN
        var acc = 0.0; var wsum = 0.0
        for (i in 0 until n) {
            val l = lum[i]
            if (l < med / 16f || l >= hi) continue
            val r = max(rgb[i * 3], 1e-6f); val g = max(rgb[i * 3 + 1], 1e-6f); val b = max(rgb[i * 3 + 2], 1e-6f)
            val rg = ln(r / g); val bg = ln(b / g)
            // Distance from the amber–blue line: a green or magenta object, or any strong colour, counts little.
            val off = (rg + bg) / 2f
            val sat = sqrt(rg * rg + bg * bg)
            val w = (sqrt(l / med) / (1f + (sat / 0.6f) * (sat / 0.6f)) / (1f + (off / 0.15f) * (off / 0.15f))).toDouble()
            acc += w * (rg - bg); wsum += w
        }
        if (wsum < 1e-9) return Float.NaN
        // 1.5.59 (Tom's selfie: preview walls neutral, photo walls warm): skin sits on the amber side of the amber–blue
        // line and, filling a selfie, pulled this estimate ≈0.3 warm, so the loop cooled the walls past Natural's warmth
        // while the photo (measured on the RAW's near-neutral cluster, RawNeutral) kept it. The estimate now settles on
        // the main cluster around it, as RawNeutral does: samples far from the current estimate count less, [MODE_PASSES]
        // times.
        var est = acc / wsum
        repeat(MODE_PASSES) {
            var a2 = 0.0; var w2 = 0.0
            for (i in 0 until n) {
                val l = lum[i]
                if (l < med / 16f || l >= hi) continue
                val r = max(rgb[i * 3], 1e-6f); val g = max(rgb[i * 3 + 1], 1e-6f); val b = max(rgb[i * 3 + 2], 1e-6f)
                val rg = ln(r / g); val bg = ln(b / g)
                val off = (rg + bg) / 2f
                val sat = sqrt(rg * rg + bg * bg)
                val d = ((rg - bg) - est) / MODE_WIDTH
                val w = sqrt(l / med) / (1f + (sat / 0.6f) * (sat / 0.6f)) / (1f + (off / 0.15f) * (off / 0.15f)) / (1.0 + d * d)
                a2 += w * (rg - bg); w2 += w
            }
            if (w2 > 1e-9) est = a2 / w2
        }
        return est.toFloat()
    }

    /** Passes and width (ln R/B) of the cluster search in [cast]. */
    const val MODE_PASSES = 6
    const val MODE_WIDTH = 0.25f

    /**
     * 1.4.2: the green–magenta cast of the same near-neutral samples: weighted mean of ln(G / √(R·B)), 0 = neutral,
     * positive = green. NaN if there is nothing to judge by.
     */
    fun castGm(rgb: FloatArray, n: Int): Float {
        if (n <= 0) return Float.NaN
        val lum = FloatArray(n) { i -> 0.2126f * rgb[i * 3] + 0.7152f * rgb[i * 3 + 1] + 0.0722f * rgb[i * 3 + 2] }
        val sorted = lum.copyOf(); sorted.sort()
        val med = sorted[n / 2]
        val hi = sorted[(n * 0.98f).toInt().coerceAtMost(n - 1)]
        if (med <= 1e-6f) return Float.NaN
        var acc = 0.0; var wsum = 0.0
        for (i in 0 until n) {
            val l = lum[i]
            if (l < med / 4f || l >= hi) continue
            val r = max(rgb[i * 3], 1e-6f); val g = max(rgb[i * 3 + 1], 1e-6f); val b = max(rgb[i * 3 + 2], 1e-6f)
            val rg = ln(r / g); val bg = ln(b / g)
            val sat = sqrt(rg * rg + bg * bg)
            val gm = -(rg + bg) / 2f
            val w = (sqrt(l / med) / (1f + (sat / 0.4f) * (sat / 0.4f))).toDouble()
            acc += w * gm; wsum += w
        }
        return if (wsum < 1e-9) Float.NaN else (acc / wsum).toFloat()
    }

    /** Warmth to add to the look so that [strength] of the cast goes ([enabled] = false or no estimate → 0). */
    fun warmShift(rgb: FloatArray, n: Int, enabled: Boolean = true): Float {
        if (!enabled || strength <= 0f) return 0f
        return shiftFor(cast(rgb, n))
    }

    fun shiftFor(cast: Float): Float {
        if (cast.isNaN() || strength <= 0f || kotlin.math.abs(cast) < DEAD) return 0f
        return (-strength * cast / PER_WARM).coerceIn(-MAX_SHIFT, MAX_SHIFT)
    }

    fun apply(look: Look, shift: Float): Look = if (shift == 0f) look else look.copy(warm = look.warm + shift)
}
