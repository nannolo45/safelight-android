package dev.spektracam

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Colour noise reduction for RAW development (1.2.8).
 *
 * 1.1.9 gave brightness a wavelet denoiser; colour still took the old pull toward an 8×8-block average. In dim rooms
 * that pull is almost total, so the colour of every pixel became a bilinear blend of block averages — and averages of
 * 64 noisy pixels are still noisy, so the photo showed red and blue blotches 4–16 px across (measured on the user's
 * shots: colour blotches 30–50 % stronger than the same DNG simply brightened, while brightness was cleaner). With the
 * brightness noise gone those blotches were all that was left to see.
 *
 * Colour differences (R−Y, B−Y) are denoised here with the same à trous wavelets, at half resolution (colour detail is
 * coarse after demosaicing, and it keeps memory at a quarter): five scales of 2–32 full pixels. Demosaicing makes colour
 * noise strongly correlated, so the noise each scale carries is not the white-noise textbook value: [calibrate] runs a
 * patch of pure simulated sensor noise through the same demosaic, colour matrix and gains and measures it per scale.
 * (Measuring it from the photo itself was tried first and wiped out genuine colour detail wherever there was a lot of it.)
 * Colour edges are far above the noise and pass; nothing of the removed colour noise is put back.
 */
object ChromaDenoise {
    const val LEVELS = 5
    /** Threshold in measured noise std per scale, at standard strength. */
    val K = floatArrayOf(3.0f, 3.0f, 2.8f, 2.5f, 2.2f)
    /** Reach of five scales at half resolution: 2·(1+2+4+8+16) = 62 → 64 half-pixels. */
    /** 1.5.13: multiplier on [run]'s strength, 0.5 (was 1: colour detail came out smooth and waxy). 1.5.18: 0.8 (colour mottle hid detail). */
    @JvmField var SCALE = 0.8f
    const val MARGIN = 64
    const val TILE = 256

    /**
     * 1.5.86 (Tom: red blobs at high ISO, "probably chroma noise"): a real sensor's colour noise at high gain has more
     * low-frequency mottle than the simulated white sensor noise of [calibrate] (row/column and fixed-pattern noise,
     * gain differences between sites), so the coarse scales let blotches through. From ISO [BOOST_ISO_LO] to
     * [BOOST_ISO_HI] the thresholds grow to [BOOST_HI] per scale (fine scales barely: colour detail lives there).
     */
    val BOOST_HI = floatArrayOf(1.15f, 1.3f, 1.55f, 1.8f, 2.0f)
    const val BOOST_ISO_LO = 800f
    const val BOOST_ISO_HI = 3200f

    fun boostAt(iso: Float, j: Int): Float {
        if (iso <= BOOST_ISO_LO) return 1f
        val t = (kotlin.math.ln(iso / BOOST_ISO_LO) / kotlin.math.ln(BOOST_ISO_HI / BOOST_ISO_LO)).coerceAtMost(1f)
        return 1f + (BOOST_HI[j] - 1f) * t
    }

    /** [calib] with each scale's noise raised by [boostAt]. */
    fun boostForIso(calib: Array<FloatArray>, iso: Float): Array<FloatArray> =
        Array(calib.size) { k -> FloatArray(LEVELS) { j -> calib[k][j] * boostAt(iso, j) } }

    /** Half-resolution colour planes: R−Y and B−Y, [hw]×[hh] (each half pixel = a 2×2 block of the frame). */
    class Planes(val dr: FloatArray, val db: FloatArray, val hw: Int, val hh: Int) {
        /** Bilinear value at full-resolution pixel ([x], [y]) into [out] (dr, db). */
        fun at(x: Int, y: Int, out: FloatArray) {
            val gx = ((x - 0.5f) * 0.5f).coerceIn(0f, (hw - 1).toFloat())
            val gy = ((y - 0.5f) * 0.5f).coerceIn(0f, (hh - 1).toFloat())
            val x0 = min(gx.toInt(), max(hw - 2, 0)); val y0 = min(gy.toInt(), max(hh - 2, 0))
            val tx = gx - x0; val ty = gy - y0
            val x1 = if (hw > 1) 1 else 0; val y1 = if (hh > 1) hw else 0
            val i = y0 * hw + x0
            fun bl(p: FloatArray): Float {
                val top = p[i] + (p[i + x1] - p[i]) * tx
                val bot = p[i + y1] + (p[i + y1 + x1] - p[i + y1]) * tx
                return top + (bot - top) * ty
            }
            out[0] = bl(dr); out[1] = bl(db)
        }
    }

    /**
     * Noise std of each wavelet scale of each colour plane ([0] = R−Y, [1] = B−Y), per unit of [shapeAt]: [noiseAt] fills
     * (R, G, B) of a pure-noise image whose noise has unit [shapeAt] everywhere (n×n pixels, before binning).
     */
    fun calibrate(noiseAt: (Int, Int, FloatArray) -> Unit, n: Int = 256): Array<FloatArray> {
        val hn = n / 2
        val dr = FloatArray(hn * hn); val db = FloatArray(hn * hn); val c = FloatArray(3)
        for (yy in 0 until hn) for (xx in 0 until hn) {
            var r = 0f; var g = 0f; var b = 0f
            for (dy in 0..1) for (dx in 0..1) { noiseAt(2 * xx + dx, 2 * yy + dy, c); r += c[0]; g += c[1]; b += c[2] }
            r /= 4; g /= 4; b /= 4
            val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
            dr[yy * hn + xx] = r - lum; db[yy * hn + xx] = b - lum
        }
        return arrayOf(scaleStd(dr, hn), scaleStd(db, hn))
    }

    private fun scaleStd(p: FloatArray, n: Int): FloatArray {
        val out = FloatArray(LEVELS)
        var c = p.copyOf(); var nxt = FloatArray(p.size); val tmp = FloatArray(p.size)
        for (j in 0 until LEVELS) {
            LumaDenoise.smooth(c, nxt, tmp, n, n, 1 shl j)
            var s = 0.0; var k = 0
            // Away from the mirrored edges.
            val m = minOf(2 * (1 shl j) + 2, n / 4)
            for (y in m until n - m) for (x in m until n - m) { val d = c[y * n + x] - nxt[y * n + x]; s += d * d; k++ }
            out[j] = kotlin.math.sqrt(s / k).toFloat()
            val sw = c; c = nxt; nxt = sw
        }
        return out
    }

    /**
     * [pixelAt] fills (R, G, B) of full-resolution pixel (x, y) (linear, after the colour matrix); [shapeAt] gives the
     * noise std at (x, y) for brightness lum in the units [calib] was measured in ([calibrate]).
     */
    suspend fun run(w: Int, h: Int, strength: Float, pixelAt: (Int, Int, FloatArray) -> Unit, shapeAt: (Int, Int, Float) -> Float, calib: Array<FloatArray>, check: (() -> Unit)? = null): Planes {
        val hw = (w + 1) / 2; val hh = (h + 1) / 2
        val dr = FloatArray(hw * hh); val db = FloatArray(hw * hh); val sig = FloatArray(hw * hh)
        // Bin 2×2 into colour differences and brightness.
        Developer.parallelRows(hh) { r0, r1 ->
            val c = FloatArray(3)
            for (yy in r0 until r1) { if (yy and 15 == 0) check?.invoke(); for (xx in 0 until hw) {
                var r = 0f; var g = 0f; var b = 0f; var n = 0
                for (dy in 0..1) for (dx in 0..1) {
                    val x = 2 * xx + dx; val y = 2 * yy + dy
                    if (x >= w || y >= h) continue
                    pixelAt(x, y, c); r += c[0]; g += c[1]; b += c[2]; n++
                }
                r /= n; g /= n; b /= n
                val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val i = yy * hw + xx
                dr[i] = r - lum; db[i] = b - lum
                sig[i] = max(shapeAt(min(2 * xx, w - 1), min(2 * yy, h - 1), lum), 1e-9f)
            } }
        }
        LumaDenoise.smoothSigma(sig, hw, hh)
        if (strength * SCALE > 0f) {
            denoisePlane(dr, sig, hw, hh, strength * SCALE, calib[0], check)
            denoisePlane(db, sig, hw, hh, strength * SCALE, calib[1], check)
        }
        return Planes(dr, db, hw, hh)
    }

    private suspend fun denoisePlane(p: FloatArray, sig: FloatArray, w: Int, h: Int, strength: Float, scale: FloatArray, check: (() -> Unit)?) {
        val res = FloatArray(w * h)
        val tx = (w + TILE - 1) / TILE; val ty = (h + TILE - 1) / TILE
        Developer.parallelRows(tx * ty) { t0, t1 ->
            for (t in t0 until t1) {
                check?.invoke()
                val x0 = (t % tx) * TILE; val y0 = (t / tx) * TILE
                val x1 = min(w, x0 + TILE); val y1 = min(h, y0 + TILE)
                val ex0 = max(0, x0 - MARGIN); val ey0 = max(0, y0 - MARGIN)
                val ex1 = min(w, x1 + MARGIN); val ey1 = min(h, y1 + MARGIN)
                val tw = ex1 - ex0; val th = ey1 - ey0
                val buf = FloatArray(tw * th); val s = FloatArray(tw * th)
                for (yy in 0 until th) {
                    System.arraycopy(p, (ey0 + yy) * w + ex0, buf, yy * tw, tw)
                    System.arraycopy(sig, (ey0 + yy) * w + ex0, s, yy * tw, tw)
                }
                denoiseTile(buf, s, tw, th, strength, scale)
                for (yy in y0 until y1) System.arraycopy(buf, (yy - ey0) * tw + (x0 - ex0), res, yy * w + x0, x1 - x0)
            }
        }
        System.arraycopy(res, 0, p, 0, p.size)
    }

    /** One tile in place: each scale's coefficients shrunk (garrote) at K[j]·strength·scale[j]·σ(pixel). */
    fun denoiseTile(y: FloatArray, sigma: FloatArray, tw: Int, th: Int, strength: Float, scale: FloatArray) {
        val n = tw * th
        var c = y.copyOf(); var nxt = FloatArray(n)
        val tmp = FloatArray(n); val out = FloatArray(n)
        for (j in 0 until LEVELS) {
            LumaDenoise.smooth(c, nxt, tmp, tw, th, 1 shl j)
            val kj = K[j] * strength * scale[j]
            for (q in 0 until n) {
                // Non-negative garrote: noise-sized coefficients go as with a soft threshold, but a strong one (a colour
                // edge) loses only t²/w instead of all of t, so edges keep their strength across the five scales.
                val wv = c[q] - nxt[q]
                val t = kj * sigma[q]
                if (abs(wv) > t) out[q] += wv - t * t / wv
            }
            val sw = c; c = nxt; nxt = sw
        }
        for (q in 0 until n) y[q] = out[q] + c[q]
    }

}
