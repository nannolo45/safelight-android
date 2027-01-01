package dev.spektracam

/**
 * 1.3.6: how to turn the camera's 8-bit codes back into linear light: the inverse of the tone curve the camera reports
 * for that very frame (CaptureResult.TONEMAP_CURVE).
 *
 * Diagnostics on 8 Dec showed that this phone ignores the curve Safelight asked for (plain sRGB, later a log curve) and
 * applies its own: in "contrast curve" mode one with a hard toe (input 3 % → 0.1 %, 6 % → 1 %), which sent every
 * shadow under about 5 % to level 0, and in its normal mode a shadow-rich one (3 % → 8 %, 6 % → 17 %). Safelight now
 * leaves the phone its normal curve and undoes exactly the curve each frame reports, so linear light is right whatever
 * the phone does; without a reported curve it falls back to sRGB.
 *
 * [enc] holds, per channel and code, the linear value sRGB-encoded (what the calibration, the strength blend and the
 * GPU texture work with); [lin] the linear value.
 */
class CamDecode private constructor(val lin: Array<FloatArray>, val key: String) {
    val enc: Array<FloatArray> = Array(3) { c -> FloatArray(256) { Lut.srgbEncode(lin[c][it]) } }

    /** Text form for a Lab sample (1.3.7): "dec1;" then 3 × 256 linear values. */
    fun serialize(): String = "dec1;" + lin.joinToString(";") { t -> t.joinToString(",") }

    /** Linear value of code [v] + a fraction [d] (dither), channel [c]. */
    fun decode(c: Int, v: Float): Float {
        val x = v.coerceIn(0f, 255f)
        val i = minOf(x.toInt(), 254)
        val t = lin[c]
        return t[i] + (t[i + 1] - t[i]) * (x - i)
    }

    companion object {
        /** 1.3.8: false = decode camera codes as sRGB (see CameraController.decodeOf). */
        const val USE_REPORTED = false
        val SRGB = CamDecode(Array(3) { Developer.DEC }, "srgb")

        /** 1.5.27: the video negative's log curve ([NegLog]) as a decode table. */
        val NEGATIVE: CamDecode by lazy { CamDecode(Array(3) { FloatArray(256) { k -> NegLog.lin(k / 255f) } }, "neglog1") }

        /** 1.5.206: a table worked out elsewhere ([ViewMatch.decode]). */
        fun of(lin: Array<FloatArray>, key: String) = CamDecode(lin, key)

        fun parse(s: String): CamDecode? = try {
            val parts = s.trim().split(";")
            if (parts.size != 4 || parts[0] != "dec1") null
            else CamDecode(Array(3) { c -> parts[c + 1].split(",").map { it.toFloat() }.toFloatArray().also { require(it.size == 256) } }, "parsed:" + s.hashCode())
        } catch (e: Exception) { null }

        /**
         * From the camera's curve points per channel (x = linear input, y = output, both 0…1, rising). Returns null
         * when the points can't be a usable curve.
         */
        fun fromCurve(xs: Array<FloatArray>, ys: Array<FloatArray>): CamDecode? {
            if (xs.size != 3 || ys.size != 3) return null
            val tables = Array(3) { c -> invert(xs[c], ys[c]) ?: return null }
            val key = buildString { for (c in 0..2) for (i in xs[c].indices) append(xs[c][i]).append(':').append(ys[c][i]).append(',') }
            return CamDecode(tables, key)
        }

        /** Code k → the input whose output is k/255 (straight lines between points, like the camera; flat runs → their start). */
        fun invert(x: FloatArray, y: FloatArray): FloatArray? {
            val n = x.size
            if (n < 2 || y.size != n) return null
            for (i in 1 until n) if (x[i] < x[i - 1] || y[i] < y[i - 1] - 1e-6f) return null
            if (y[n - 1] < 0.9f) return null
            return FloatArray(256) { k ->
                val v = k / 255f
                when {
                    v <= y[0] -> x[0]
                    v >= y[n - 1] -> x[n - 1]
                    else -> {
                        var i = 1
                        while (y[i] < v) i++
                        val y0 = y[i - 1]; val y1 = y[i]
                        if (y1 - y0 < 1e-7f) x[i - 1] else x[i - 1] + (v - y0) / (y1 - y0) * (x[i] - x[i - 1])
                    }
                }
            }
        }
    }
}
