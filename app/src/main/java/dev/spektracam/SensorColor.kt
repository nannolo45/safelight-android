package dev.spektracam

/**
 * Camera colour from the sensor's factory calibration (the same data a DNG carries), DNG-style:
 * interpolate the forward matrices for the scene's colour temperature, then XYZ(D50) → linear sRGB.
 *
 * Needed because some phones (this Oppo among them) report an identity COLOR_CORRECTION_TRANSFORM
 * in capture results, which leaves RAW development at roughly half saturation.
 */
object SensorColor {

    /** XYZ (D50, Bradford-adapted) → linear sRGB (D65). */
    val XYZ_D50_TO_SRGB = floatArrayOf(
        3.1338561f, -1.6168667f, -0.4906146f,
        -0.9787684f, 1.9161415f, 0.0334540f,
        0.0719453f, -0.2289914f, 1.4052427f,
    )

    /** EXIF LightSource code → correlated colour temperature (K). */
    fun illuminantCct(code: Int): Float = when (code) {
        17, 3 -> 2856f; 24 -> 3200f; 15 -> 3450f; 2, 14 -> 4230f; 18 -> 4874f; 13 -> 4940f
        23 -> 5003f; 1, 4, 9 -> 5500f; 20 -> 5503f; 12 -> 6430f; 10 -> 6500f; 21 -> 6504f
        19 -> 6774f; 11 -> 7500f; 22 -> 7504f
        else -> 5000f
    }

    fun mul(a: FloatArray, b: FloatArray) = FloatArray(9) { i ->
        val r = i / 3; val c = i % 3
        a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c]
    }

    fun mulVec(a: FloatArray, v: FloatArray) = FloatArray(3) { r -> a[r * 3] * v[0] + a[r * 3 + 1] * v[1] + a[r * 3 + 2] * v[2] }

    fun inverse(m: FloatArray): FloatArray? {
        val det = m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * m[7] - m[4] * m[6])
        if (kotlin.math.abs(det) < 1e-9f) return null
        val d = 1f / det
        return floatArrayOf(
            (m[4] * m[8] - m[5] * m[7]) * d, (m[2] * m[7] - m[1] * m[8]) * d, (m[1] * m[5] - m[2] * m[4]) * d,
            (m[5] * m[6] - m[3] * m[8]) * d, (m[0] * m[8] - m[2] * m[6]) * d, (m[2] * m[3] - m[0] * m[5]) * d,
            (m[3] * m[7] - m[4] * m[6]) * d, (m[1] * m[6] - m[0] * m[7]) * d, (m[0] * m[4] - m[1] * m[3]) * d,
        )
    }

    private fun lerp(a: FloatArray, b: FloatArray, w: Float) = FloatArray(9) { a[it] * w + b[it] * (1 - w) }

    /** 1.5.85: CIE xy of a Planckian (black-body) light of [kelvin] K (Kim et al. 2002 cubic fit, 1667–25000 K). */
    fun planckXy(kelvin: Float): FloatArray {
        val t = kelvin.coerceIn(1667f, 25000f).toDouble()
        val x = if (t <= 4000) -0.2661239e9 / (t * t * t) - 0.2343589e6 / (t * t) + 0.8776956e3 / t + 0.179910
        else -3.0258469e9 / (t * t * t) + 2.1070379e6 / (t * t) + 0.2226347e3 / t + 0.240390
        val y = when {
            t <= 2222 -> -1.1063814 * x * x * x - 1.34811020 * x * x + 2.18555832 * x - 0.20219683
            t <= 4000 -> -0.9549476 * x * x * x - 1.37418593 * x * x + 2.09137015 * x - 0.16748867
            else -> 3.0817580 * x * x * x - 5.87338670 * x * x + 3.75112997 * x - 0.37001483
        }
        return floatArrayOf(x.toFloat(), y.toFloat())
    }

    /** Δuv (CIE 1960) per unit of white balance tint: ±50 ≈ ±0.02, about what an editor's tint covers. */
    const val TINT_DUV = 0.0004f

    /**
     * 1.5.85 (Tom): xy of the light [kelvin] K with [tint] (+ magenta, − green): a step of [TINT_DUV] × tint across the
     * Planckian locus in CIE 1960 uv, as photo editors measure tint.
     */
    fun lightXy(kelvin: Float, tint: Float): FloatArray {
        fun uv(xy: FloatArray): FloatArray { val d = -2f * xy[0] + 12f * xy[1] + 3f; return floatArrayOf(4f * xy[0] / d, 6f * xy[1] / d) }
        val k = kelvin.coerceIn(1700f, 24000f)
        val c = uv(planckXy(k)); val a = uv(planckXy(k - 50f)); val b = uv(planckXy(k + 50f))
        var nu = -(b[1] - a[1]); var nv = b[0] - a[0]
        val len = kotlin.math.sqrt(nu * nu + nv * nv).coerceAtLeast(1e-9f); nu /= len; nv /= len
        if (nv < 0f) { nu = -nu; nv = -nv }   // n points to green (above the locus); magenta is below
        val u = c[0] - nu * tint * TINT_DUV; val v = c[1] - nv * tint * TINT_DUV
        val d = 2f * u - 8f * v + 4f
        return floatArrayOf(3f * u / d, 2f * v / d)
    }

    /**
     * 1.5.85: camera-native neutral (G = 1) of the light [kelvin] K / [tint], from the sensor's colour matrices
     * interpolated in 1/CCT between its two calibration lights (DNG-style). Null without calibration.
     */
    fun neutralFor(cm1: FloatArray?, cm2: FloatArray?, ill1: Int, ill2: Int, kelvin: Float, tint: Float): FloatArray? {
        val cmA = cm1 ?: cm2 ?: return null; val cmB = cm2 ?: cm1 ?: return null
        val t1 = illuminantCct(ill1); val t2 = illuminantCct(ill2)
        val w = if (t1 == t2) 0.5f else ((1f / kelvin - 1f / t2) / (1f / t1 - 1f / t2)).coerceIn(0f, 1f)
        val xy = lightXy(kelvin, tint)
        val xyz = floatArrayOf(xy[0] / xy[1], 1f, (1f - xy[0] - xy[1]) / xy[1])
        val n = mulVec(lerp(cmA, cmB, w), xyz)
        if (!(n[0] > 0f && n[1] > 0f && n[2] > 0f)) return null
        return floatArrayOf(n[0] / n[1], 1f, n[2] / n[1])
    }

    /**
     * 1.5.89: colour temperature (K) of the light a camera-native [neutral] balances, through the colour matrices
     * (interpolated DNG-style, past the calibration lights with the nearer one). NaN without calibration.
     */
    fun cctOf(cm1: FloatArray?, cm2: FloatArray?, ill1: Int, ill2: Int, neutral: FloatArray): Float {
        val a = cm1 ?: cm2 ?: return Float.NaN; val b = cm2 ?: cm1 ?: return Float.NaN
        val w = weight(a, b, ill1, ill2, neutral)
        val inv = inverse(lerp(a, b, w)) ?: return Float.NaN
        val xyz = mulVec(inv, neutral); val s = xyz[0] + xyz[1] + xyz[2]
        if (!(s > 0f)) return Float.NaN
        return cctFromXy(xyz[0] / s, xyz[1] / s)
    }

    /** McCamy's approximation of CCT from CIE xy. */
    fun cctFromXy(x: Float, y: Float): Float {
        val n = (x - 0.3320f) / (0.1858f - y)
        return (449f * n * n * n + 3525f * n * n + 6823.3f * n + 5520.33f).coerceIn(1500f, 25000f)
    }

    /**
     * Weight for calibration set 1 (vs 2) for a camera-native [neutral], DNG-style (iterated, linear in 1/CCT).
     * Without colour matrices: 0.5.
     */
    fun weight(cm1: FloatArray?, cm2: FloatArray?, ill1: Int, ill2: Int, neutral: FloatArray): Float {
        if (cm1 == null || cm2 == null) return 0.5f
        val t1 = illuminantCct(ill1); val t2 = illuminantCct(ill2)
        if (t1 == t2) return 0.5f
        var w = 0.5f
        repeat(4) {
            val cm = lerp(cm1, cm2, w)
            val inv = inverse(cm) ?: return w
            val xyz = mulVec(inv, neutral)
            val s = xyz[0] + xyz[1] + xyz[2]
            if (s <= 0f) return w
            val cct = cctFromXy(xyz[0] / s, xyz[1] / s)
            w = ((1f / cct - 1f / t2) / (1f / t1 - 1f / t2)).coerceIn(0f, 1f)
        }
        return w
    }

    /**
     * White-balanced camera RGB → linear sRGB, rows normalised so neutral stays neutral.
     * Returns null when the camera publishes no forward matrix.
     */
    fun ccm(fm1: FloatArray?, fm2: FloatArray?, cm1: FloatArray?, cm2: FloatArray?, ill1: Int, ill2: Int, neutral: FloatArray): FloatArray? {
        val fm = when {
            fm1 != null && fm2 != null -> lerp(fm1, fm2, weight(cm1, cm2, ill1, ill2, neutral))
            fm1 != null -> fm1
            fm2 != null -> fm2
            else -> return null
        }
        val m = mul(XYZ_D50_TO_SRGB, fm)
        for (r in 0..2) {
            val sum = m[r * 3] + m[r * 3 + 1] + m[r * 3 + 2]
            if (sum <= 0.05f) return null
            for (c in 0..2) m[r * 3 + c] /= sum
        }
        return m
    }

    fun isIdentity(m: FloatArray?) = m != null && (0..8).all { kotlin.math.abs(m[it] - (if (it % 4 == 0) 1f else 0f)) < 1e-3f }
}
