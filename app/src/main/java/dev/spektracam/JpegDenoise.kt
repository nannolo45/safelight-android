package dev.spektracam

import kotlin.math.abs
import kotlin.math.max

/**
 * 1.5.56 (Tom: "from the selfie camera there are some beauty filters being applied"): photos that have no RAW (the
 * front camera, or JPEG-only) used the phone's own still processing: its strongest noise reduction (skin smoothed
 * away) and its edge sharpening (crisp outlines): together the "beauty" look. Now those stills ask the camera for the
 * lightest noise reduction it offers and no sharpening ([CameraController]), and this does the brightness noise
 * reduction instead, the same wavelet denoiser as RAW ([LumaDenoise]), on the decoded picture before the look.
 *
 * There is no sensor noise model for a JPEG, so the noise is measured on the picture itself: the median absolute
 * finest-scale detail (robust: texture and edges are a minority of pixels), in the sRGB-encoded brightness, where
 * shot noise is roughly even across tones.
 */
object JpegDenoise {
    /** Lighter than RAW's: the camera's minimal noise reduction has already taken the colour noise and some grit. */
    const val STRENGTH = 0.8f

    fun luma(p: Int) = (0.2126f * ((p shr 16) and 0xFF) + 0.7152f * ((p shr 8) and 0xFF) + 0.0722f * (p and 0xFF)) / 255f

    /** Noise std of the encoded brightness, from the finest à trous scale (MAD / 0.6745 / its unit-noise norm). */
    fun estimateSigma(px: IntArray, w: Int, h: Int): Float {
        val step = max(1, minOf(w, h) / 600)
        val d = ArrayList<Float>()
        var y = 2
        while (y < h - 2) {
            var x = 2
            while (x < w - 2) {
                val c = luma(px[y * w + x])
                // B3 spline at step 1, separable, 5×5
                val k = floatArrayOf(1f, 4f, 6f, 4f, 1f)
                var s = 0f
                for (j in -2..2) for (i in -2..2) s += k[j + 2] * k[i + 2] * luma(px[(y + j) * w + x + i])
                d += abs(c - s / 256f)
                x += step * 3
            }
            y += step * 3
        }
        if (d.size < 100) return 0f
        d.sort()
        return d[d.size / 2] / 0.6745f / LumaDenoise.NORM[0]
    }

    suspend fun apply(px: IntArray, w: Int, h: Int, strength: Float) {
        if (strength <= 0f || w < 16 || h < 16) return
        val sigma = estimateSigma(px, w, h)
        if (sigma < 0.5f / 255f) return
        val den = LumaDenoise.run(w, h, strength * STRENGTH / LumaDenoise.SCALE, { x, y -> luma(px[y * w + x]) }, { _, _, _ -> sigma })
        Developer.parallelRows(h) { y0, y1 ->
            for (y in y0 until y1) for (x in 0 until w) {
                val i = y * w + x; val p = px[i]
                val dlt = (den[i] - luma(p)) * 255f
                val r = (((p shr 16) and 0xFF) + dlt).let { Math.round(it).coerceIn(0, 255) }
                val g = (((p shr 8) and 0xFF) + dlt).let { Math.round(it).coerceIn(0, 255) }
                val b = ((p and 0xFF) + dlt).let { Math.round(it).coerceIn(0, 255) }
                px[i] = (p and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
            }
        }
    }
}
