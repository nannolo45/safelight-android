package dev.spektracam

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Brightness noise reduction for RAW development (1.1.9).
 *
 * Until 1.1.8 the RAW path pulled each pixel's brightness toward an 8×8-block average, by an amount set by the noise
 * model. That either left the noise in (fine texture survived, and so did the noise: a dim room at ISO 2000 came
 * out about 4× noisier than the phone's own JPEG) or, pushed harder, smeared everything into blocks.
 *
 * This is the standard approach of RAW editors instead: an "à trous" wavelet split of the brightness into five
 * detail scales (1, 2, 4, 8, 16 px) plus what is left, and every detail coefficient smaller than the noise expected at
 * that scale is shrunk toward zero (soft threshold). Edges and texture are far larger than the noise and pass; flat
 * areas lose their noise. The noise expected at each pixel comes from the sensor's noise model at that pixel's
 * brightness, so shadows and highlights each get what they need. A little of the removed noise is put back, so
 * surfaces keep some life instead of looking waxy.
 *
 * Works in tiles with a margin wide enough for the coarsest scale, so memory stays small and all cores work.
 */
object LumaDenoise {
    const val LEVELS = 5
    /** Noise std of each detail scale for unit white noise, B3-spline à trous (Starck & Murtagh). */
    val NORM = floatArrayOf(0.8908f, 0.2007f, 0.0856f, 0.0413f, 0.0205f)
    /** Threshold in noise std per scale at standard strength: the finest scales carry most of the noise. */
    val K = floatArrayOf(1.8f, 1.5f, 1.2f, 0.9f, 0.6f)
    /** Share of the removed noise that is put back (texture, film-like). */
    /** 1.5.13 (Tom: photos "feel digital in a bad way", waxy next to darktable on the same DNG): 0.12 → 0.3. 1.5.18: 0.2. */
    @JvmField var KEEP = 0.2f
    /**
     * 1.5.13: multiplier on [run]'s strength, 0.4: lighter, so texture survives. 1.5.18 (Tom: "details being lost in the
     * noise"): 0.65, with the sharpening moved before the grain and above the noise. 1.5.54: 0.9 with the garrote
     * shrink ([denoiseTile]): less noise than 0.65 with the soft threshold and more texture kept.
     */
    @JvmField var SCALE = 0.9f

    /**
     * 1.5.58 (Tom: selfies look beauty-filtered; front camera RAW at ISO 3100–4100, 1/125 s): at high ISO skin texture is
     * no bigger than the noise, so the denoiser took it with the noise: smooth, waxy skin under the film grain. More of
     * what is removed goes back as ISO rises: [KEEP] up to ISO 800, [KEEP_HIGH] from ISO 3200 (log in between). Grittier,
     * as fast film is, but skin keeps its texture.
     */
    const val KEEP_HIGH = 0.45f
    fun keepForIso(iso: Float): Float {
        if (iso <= 800f) return KEEP
        if (iso >= 3200f) return KEEP_HIGH
        return KEEP + (KEEP_HIGH - KEEP) * (kotlin.math.ln(iso / 800f) / kotlin.math.ln(4f))
    }
    /** Reach of the five scales: 2·(1+2+4+8+16) = 62 px. */
    const val MARGIN = 64
    const val TILE = 512

    /**
     * Denoise one tile in place. [y]: brightness, [tw]×[th]; [sigma]: the noise std expected at each pixel (same
     * layout); [strength]: 1 = standard, 0 = off. Pixels within [MARGIN] of a tile edge that isn't an image edge
     * are only context: callers keep the inner part.
     */
    fun denoiseTile(y: FloatArray, sigma: FloatArray, tw: Int, th: Int, strength: Float, keep: Float = KEEP, boost: FloatArray? = null) {
        if (strength <= 0f && boost == null) return
        val n = tw * th
        var c = y.copyOf()
        var nxt = FloatArray(n)
        val tmp = FloatArray(n)
        val out = FloatArray(n)
        val extra = if (boost != null) FloatArray(n) else null
        for (j in 0 until LEVELS) {
            val step = 1 shl j
            smooth(c, nxt, tmp, tw, th, step)
            val kj = K[j] * strength * NORM[j]
            val bj = boost?.getOrNull(j) ?: 0f
            for (i in 0 until n) {
                val w = c[i] - nxt[i]
                val t = kj * sigma[i]
                // 1.5.54: non-negative garrote (w · (1 − t²/w²)) instead of the soft threshold (w − t). The soft threshold
                // took t off EVERY detail coefficient, so all fine texture lost contrast (skin, hair, fabric: 15–30 % at
                // 1–2 px at ISO 1000); the garrote leaves detail well above the noise almost untouched.
                val w2 = w * w
                if (w2 > t * t) {
                    val d = w * (1f - t * t / w2)
                    out[i] += d
                    // Detail boost (sharpening / microcontrast) on what survived the noise test only, so noise isn't amplified.
                    if (bj != 0f) extra!![i] += d * bj
                }
            }
            val s = c; c = nxt; nxt = s
        }
        for (i in 0 until n) {
            val den = out[i] + c[i]
            y[i] = den + keep * (y[i] - den) + (extra?.get(i) ?: 0f)
        }
    }

    /** B3 spline [1 4 6 4 1]/16 with holes of [step], separable, mirrored at the tile edges. */
    internal fun smooth(src: FloatArray, dst: FloatArray, tmp: FloatArray, w: Int, h: Int, step: Int) {
        for (yy in 0 until h) {
            val o = yy * w
            for (x in 0 until w) {
                tmp[o + x] = (src[o + refl(x - 2 * step, w)] + src[o + refl(x + 2 * step, w)] +
                    4f * (src[o + refl(x - step, w)] + src[o + refl(x + step, w)]) + 6f * src[o + x]) * (1f / 16f)
            }
        }
        for (yy in 0 until h) {
            val o = yy * w
            val m2 = refl(yy - 2 * step, h) * w; val m1 = refl(yy - step, h) * w
            val p1 = refl(yy + step, h) * w; val p2 = refl(yy + 2 * step, h) * w
            for (x in 0 until w) {
                dst[o + x] = (tmp[m2 + x] + tmp[p2 + x] + 4f * (tmp[m1 + x] + tmp[p1 + x]) + 6f * tmp[o + x]) * (1f / 16f)
            }
        }
    }

    private fun refl(v: Int, n: Int): Int {
        if (n == 1) return 0
        var x = v
        while (x < 0 || x >= n) x = if (x < 0) -x else 2 * (n - 1) - x
        return x
    }

    /**
     * The whole image: [lumaAt] gives the brightness of pixel (x, y) and [sigmaAt] its expected noise std; returns the
     * denoised brightness (w×h). Tiles run in parallel.
     */
    suspend fun run(w: Int, h: Int, strength: Float, lumaAt: (Int, Int) -> Float, sigmaAt: (Int, Int, Float) -> Float,
                    /** 1.5.54: per-scale detail gain added on top (see [Sharpen.detailBoost]); null = none. */
                    boost: FloatArray? = null,
                    /** 1.5.58: share of the removed detail put back; see [keepForIso]. */
                    keep: Float = KEEP,
                    /** 1.5.195: called before each tile; may throw. */
                    check: (() -> Unit)? = null): FloatArray {
        val res = FloatArray(w * h)
        val tx = (w + TILE - 1) / TILE
        val ty = (h + TILE - 1) / TILE
        Developer.parallelRows(tx * ty) { t0, t1 ->
            for (t in t0 until t1) {
                check?.invoke()
                val x0 = (t % tx) * TILE; val y0 = (t / tx) * TILE
                val x1 = min(w, x0 + TILE); val y1 = min(h, y0 + TILE)
                val ex0 = max(0, x0 - MARGIN); val ey0 = max(0, y0 - MARGIN)
                val ex1 = min(w, x1 + MARGIN); val ey1 = min(h, y1 + MARGIN)
                val tw = ex1 - ex0; val th = ey1 - ey0
                val buf = FloatArray(tw * th)
                val sig = FloatArray(tw * th)
                for (yy in 0 until th) for (xx in 0 until tw) {
                    val v = lumaAt(ex0 + xx, ey0 + yy)
                    buf[yy * tw + xx] = v
                    sig[yy * tw + xx] = sigmaAt(ex0 + xx, ey0 + yy, v)
                }
                // Noise depends on the brightness, not on the noise itself: estimate it from a lightly smoothed copy.
                smoothSigma(sig, tw, th)
                denoiseTile(buf, sig, tw, th, strength * SCALE, keep, boost)
                for (yy in y0 until y1) {
                    val so = (yy - ey0) * tw - ex0
                    System.arraycopy(buf, so + x0, res, yy * w + x0, x1 - x0)
                }
            }
        }
        return res
    }

    /** 9×9 box average (two passes), so the noise estimate isn't itself noisy. */
    internal fun smoothSigma(s: FloatArray, w: Int, h: Int) {
        val tmp = FloatArray(s.size)
        val r = 4
        for (yy in 0 until h) {
            val o = yy * w
            for (x in 0 until w) {
                var a = 0f; var k = 0
                for (d in -r..r) { val xx = x + d; if (xx in 0 until w) { a += s[o + xx]; k++ } }
                tmp[o + x] = a / k
            }
        }
        for (yy in 0 until h) for (x in 0 until w) {
            var a = 0f; var k = 0
            for (d in -r..r) { val y2 = yy + d; if (y2 in 0 until h) { a += tmp[y2 * w + x]; k++ } }
            s[yy * w + x] = a / k
        }
    }
}
