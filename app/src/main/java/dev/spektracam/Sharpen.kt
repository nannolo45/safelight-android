package dev.spektracam

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Unsharp mask on the luminance of finished (encoded) ARGB pixels, applied after development.
 * One horizontal + vertical box blur of radius r stands in for the Gaussian; the luma difference
 * is added equally to R, G and B so colours don't fringe. A small threshold keeps grain and
 * flat skies from being sharpened into noise.
 */
object Sharpen {
    /** Below this luma difference (0..1) nothing is added; it ramps in over the next step. */
    const val THRESHOLD = 1.5f / 255f

    /** Full-resolution radius in pixels for size 0 (fine), 1 (normal), 2 (wide). */
    val RADIUS = floatArrayOf(1f, 1.5f, 2.5f)
    /** Recipe 0..100 → unsharp amount. */
    const val AMOUNT_MAX = 1.6f

    /**
     * Sharpening share for a RAW shot at [iso] (1.0.9): full up to ISO 400, fading (in stops) to a
     * quarter at ISO 3200 and above, so noise isn't sharpened into speckle.
     */
    fun isoScale(iso: Int?): Float = isoScale((iso ?: 100).toFloat())

    fun isoScale(iso: Float): Float {
        if (iso <= 400f) return 1f
        if (iso >= 3200f) return 0.25f
        val t = (kotlin.math.ln(iso / 400f) / kotlin.math.ln(8f))
        return 1f - 0.75f * t
    }

    suspend fun apply(px: IntArray, w: Int, h: Int, amount: Float, radius: Float) {
        if (amount <= 0f || w < 3 || h < 3) return
        val r = max(1, radius.roundToInt())
        // horizontal box blur of luma
        val hb = FloatArray(w * h)
        Developer.parallelRows(h) { y0, y1 ->
            val norm = 1f / (2 * r + 1)
            val row = FloatArray(w)
            for (y in y0 until y1) {
                val o = y * w
                for (x in 0 until w) row[x] = luma(px[o + x])
                var acc = 0f
                for (k in -r..r) acc += row[k.coerceIn(0, w - 1)]
                for (x in 0 until w) {
                    hb[o + x] = acc * norm
                    acc += row[(x + r + 1).coerceAtMost(w - 1)] - row[(x - r).coerceAtLeast(0)]
                }
            }
        }
        // vertical box blur column by column, then add the detail back
        val threads = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val colsPer = (w + threads - 1) / threads
        Developer.parallelRows(threads) { t0, t1 ->
            val norm = 1f / (2 * r + 1)
            for (t in t0 until t1) {
                val x0 = t * colsPer
                val x1 = minOf(w, x0 + colsPer)
                for (x in x0 until x1) {
                    var acc = 0f
                    for (k in -r..r) acc += hb[k.coerceIn(0, h - 1) * w + x]
                    for (y in 0 until h) {
                        val i = y * w + x
                        val blur = acc * norm
                        acc += hb[(y + r + 1).coerceAtMost(h - 1) * w + x] - hb[(y - r).coerceAtLeast(0) * w + x]
                        px[i] = sharpenPixel(px[i], blur, amount)
                    }
                }
            }
        }
    }

    fun luma(p: Int): Float =
        (0.2126f * ((p shr 16) and 0xFF) + 0.7152f * ((p shr 8) and 0xFF) + 0.0722f * (p and 0xFF)) / 255f

    fun sharpenPixel(p: Int, blur: Float, amount: Float): Int {
        val d = luma(p) - blur
        val ad = abs(d)
        if (ad <= THRESHOLD) return p
        val ramp = ((ad - THRESHOLD) / THRESHOLD).coerceAtMost(1f)
        val add = (d * amount * ramp * 255f)
        val r = (((p shr 16) and 0xFF) + add).roundToInt().coerceIn(0, 255)
        val g = (((p shr 8) and 0xFF) + add).roundToInt().coerceIn(0, 255)
        val b = ((p and 0xFF) + add).roundToInt().coerceIn(0, 255)
        return (p and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
    }

    /**
     * 1.5.18 (Tom: "details being lost in the noise, even with grain completely turned off"): for RAW development the
     * sharpening runs on the denoised linear brightness, before the film look and its grain, and only on detail above
     * the noise expected there ([noiseAt], std at that pixel): noise and grain are no longer sharpened into speckle.
     */
    suspend fun lumaPlane(y: FloatArray, w: Int, h: Int, amount: Float, radius: Float, noiseAt: (Int, Int, Float) -> Float) {
        if (amount <= 0f || w < 3 || h < 3) return
        val r = max(1, radius.roundToInt())
        val hb = FloatArray(w * h)
        Developer.parallelRows(h) { y0, y1 ->
            val norm = 1f / (2 * r + 1)
            for (yy in y0 until y1) {
                val o = yy * w
                var acc = 0f
                for (k in -r..r) acc += y[o + k.coerceIn(0, w - 1)]
                for (x in 0 until w) {
                    hb[o + x] = acc * norm
                    acc += y[o + (x + r + 1).coerceAtMost(w - 1)] - y[o + (x - r).coerceAtLeast(0)]
                }
            }
        }
        val blur = FloatArray(w * h)
        val threads = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val colsPer = (w + threads - 1) / threads
        Developer.parallelRows(threads) { t0, t1 ->
            val norm = 1f / (2 * r + 1)
            for (t in t0 until t1) {
                val x0 = t * colsPer; val x1 = minOf(w, x0 + colsPer)
                for (x in x0 until x1) {
                    var acc = 0f
                    for (k in -r..r) acc += hb[k.coerceIn(0, h - 1) * w + x]
                    for (yy in 0 until h) {
                        blur[yy * w + x] = acc * norm
                        acc += hb[(yy + r + 1).coerceAtMost(h - 1) * w + x] - hb[(yy - r).coerceAtLeast(0) * w + x]
                    }
                }
            }
        }
        Developer.parallelRows(h) { y0, y1 ->
            for (yy in y0 until y1) for (x in 0 until w) {
                val i = yy * w + x
                val v = y[i]; val d = v - blur[i]
                val t = NOISE_K * noiseAt(x, yy, v)
                val ad = abs(d)
                if (ad <= t) continue
                val ramp = if (t > 0f) ((ad - t) / t).coerceAtMost(1f) else 1f
                y[i] = max(0f, v + d * amount * ramp)
            }
        }
    }

    /**
     * 1.5.54 (Tom: "details still a bit lacking, even with sharpening cranked"): for RAW development the sharpening is a
     * gain on the denoiser's own detail scales (1, 2, 4, 8, 16 px) instead of a 5 px box unsharp mask on top. Only detail
     * that passed the noise test is raised, so the ISO cut can be much gentler ([rawIsoScale]); the 4–16 px scales are
     * microcontrast (texture, wrinkles, fabric), the 1–2 px ones edge crispness. Size Fine / Normal / Wide moves the weight
     * from the finest scales toward the coarser ones.
     */
    fun detailBoost(amount: Float, radius: Float): FloatArray? {
        if (amount <= 0f) return null
        val w = when {
            radius < 1.25f -> floatArrayOf(0.7f, 0.6f, 0.4f, 0.25f, 0.1f)
            // 1.5.116: 8 and 16 px halved (were 0.4, 0.2). Tom's side-by-side with Unspektrawesome (19 Dec): the
            // wide scales drew a dark rim ~9 levels deep along the curtain and round the leaves; film's own edge
            // effects (EdgeEffects) now give the acutance.
            radius < 2f -> floatArrayOf(0.5f, 0.7f, 0.6f, 0.2f, 0.1f)
            else -> floatArrayOf(0.3f, 0.5f, 0.7f, 0.6f, 0.3f)
        }
        return FloatArray(w.size) { w[it] * amount }
    }

    /** 1.5.54: ISO share for [detailBoost]: full up to ISO 800, easing to 0.6 at ISO 6400 (noise is already kept out of it). */
    fun rawIsoScale(iso: Float): Float {
        if (iso <= 800f) return 1f
        if (iso >= 6400f) return 0.6f
        return 1f - 0.4f * (kotlin.math.ln(iso / 800f) / kotlin.math.ln(8f))
    }

    /** Detail must stand this many noise std above the denoised brightness's leftover noise to be sharpened. */
    const val NOISE_K = 0.8f
}
