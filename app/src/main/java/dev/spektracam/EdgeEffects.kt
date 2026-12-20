package dev.spektracam

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 1.5.116: film edge effects (Tom, 19 Dec: "all of them" from the Unspektrawesome review). While a colour film
 * develops, each layer releases a development inhibitor (DIR couplers) in proportion to the dye it forms. The inhibitor
 * spreads a little through the emulsion (tens of µm, with a faint tail to a few hundred) and holds back development
 * in that layer and its neighbours. The film's measured curves already contain the inhibition of an evenly exposed
 * area; what they miss is the spatial part: at an edge the dense side gets less inhibitor from its thin neighbour and
 * comes out denser still, the thin side thinner. That is film's acutance (the Mackie-line overshoot) and its colour
 * edges.
 *
 * Here: the negative's density code of the picture is sampled on a grid of [CELLS] cells along the short side (40 µm
 * on a 24 mm frame, about the near spread), and a blurred copy (the 200 µm tail, weight [TAIL_W]) is made from it. At
 * each pixel the inhibitor reaching it is (1 − [TAIL_W]) × grid + [TAIL_W] × tail; what differs from its own density,
 * through the layer matrix [G], is taken off the log exposure ([amount] × [G] × (neighbours − own)), and the pixel is
 * developed again. Even areas are unchanged. Slides: the inhibitor comes from the first (black-and-white) development,
 * whose silver runs opposite to the final dye, so the sign flips. Same idea as spektrafilm-ofx's DIR stage
 * (reimplemented, not copied); layer matrix from the same published gammas.
 * The preview ([FilmRenderer], uDir*) renders the same grid from its own frame and blurs it alike.
 */
object EdgeEffects {
    /** Grid cells along the short side. */
    const val CELLS = 600f
    /** Share of the inhibitor that comes from the 200 µm tail. */
    const val TAIL_W = 0.06f
    /** Tail sigma as a share of the short side: 200 µm of a 24 mm frame. */
    const val TAIL_SIGMA = 200f / 24000f
    /** Density code → log exposure code: the LUT input spans 13 stops, log10(2) × 13 per code unit. */
    const val LOG10_TO_CODE = 1f / (13f * 0.30103f)
    /** Look.edge default (Unspektrawesome's 0.4). */
    const val DEFAULT = 0.4f

    /**
     * Inhibition of layer (row: cyan/red-sensitive, magenta/green, yellow/blue) by the inhibitor of layer (column),
     * in log exposure per unit of normalised density.
     */
    val G = floatArrayOf(
        0.336f, 0.154f, 0.168f,
        0.353f, 0.319f, 0.226f,
        0.302f, 0.353f, 0.273f,
    )
    /** Black-and-white film: every layer the same, the mean of [G]'s rows. */
    val G_MONO = (0..2).map { r -> G[r * 3] + G[r * 3 + 1] + G[r * 3 + 2] }.average().toFloat()

    /** Grid cell size in pixels for a picture with short side [shortSide]. */
    fun cell(shortSide: Int): Int = max(1, (shortSide / CELLS).roundToInt())

    /** Box radius (grid cells) of each of the three box passes that make the tail. */
    fun tailRadius(shortSide: Int, cell: Int): Int {
        val s = TAIL_SIGMA * shortSide / cell
        return max(1, ((sqrt(1f + 4f * s * s) - 1f) / 2f).roundToInt())
    }

    /**
     * Per-look constants for [lut] and [amount], or null when off: [sign, scale, mono (1/0), density per code unit
     * r, g, b], scale = amount × [LOG10_TO_CODE]. The inhibitor follows the layer's real density. Two-stage stocks only (a one-stage LUT has no density between the stages).
     */
    fun params(lut: Lut, amount: Float): FloatArray? {
        if (amount <= 0.001f || lut.print == null) return null
        val a = FloatArray(3); val b = FloatArray(3)
        lut.sampleOwn(Lut.encodeIn(0.05f), Lut.encodeIn(0.05f), Lut.encodeIn(0.05f), a)
        lut.sampleOwn(Lut.encodeIn(0.6f), Lut.encodeIn(0.6f), Lut.encodeIn(0.6f), b)
        val sign = if (b[1] >= a[1]) 1f else -1f
        // Mono: a strongly coloured light gives the same density in every layer.
        lut.sampleOwn(Lut.encodeIn(0.6f), Lut.encodeIn(0.05f), Lut.encodeIn(0.05f), a)
        val mono = abs3(a[0] - a[1]) < 1e-3f && abs3(a[1] - a[2]) < 1e-3f
        val lo = lut.dMin ?: return null; val hi = lut.dMax ?: return null
        return floatArrayOf(sign, amount * LOG10_TO_CODE, if (mono) 1f else 0f, hi[0] - lo[0], hi[1] - lo[1], hi[2] - lo[2])
    }
    private fun abs3(v: Float) = if (v < 0f) -v else v

    /**
     * Log exposure codes [e] shifted by the edge effect, from this pixel's density [d] and the inhibitor [inh] reaching
     * it ([Map.sample]); [p] from [params]. The preview's shader does the same (FilmRenderer, uDirP).
     */
    fun shift(p: FloatArray, d: FloatArray, inh: FloatArray, e: FloatArray) {
        val k = p[0] * p[1]
        val x0 = (inh[0] - d[0]) * p[3]; val x1 = (inh[1] - d[1]) * p[4]; val x2 = (inh[2] - d[2]) * p[5]
        if (p[2] > 0.5f) {
            val m = G_MONO * (x0 + x1 + x2) / 3f
            for (c in 0..2) e[c] = (e[c] - k * m).coerceIn(0f, 1f)
        } else for (c in 0..2) e[c] = (e[c] - k * (G[c * 3] * x0 + G[c * 3 + 1] * x1 + G[c * 3 + 2] * x2)).coerceIn(0f, 1f)
    }

    /** The density grid ([near]) and its blurred tail, 3 planes each (cyan, magenta, yellow). */
    class Map(val near: FloatArray, val tail: FloatArray, val mw: Int, val mh: Int, val w: Int, val h: Int) {
        private val plane = mw * mh
        /** The inhibitor reaching pixel ([x], [y]) of the [w]×[h] picture, per layer, into [out]. */
        fun sample(x: Int, y: Int, out: FloatArray) {
            // Texel centres as the GPU's linear filter puts them (texture(uDir, vRaw)).
            val fx = ((x + 0.5f) / w * mw - 0.5f).coerceIn(0f, (mw - 1).toFloat())
            val fy = ((y + 0.5f) / h * mh - 0.5f).coerceIn(0f, (mh - 1).toFloat())
            val x0 = min(fx.toInt(), mw - 2).coerceAtLeast(0)
            val y0 = min(fy.toInt(), mh - 2).coerceAtLeast(0)
            val tx = fx - x0; val ty = fy - y0
            val x1 = if (mw > 1) 1 else 0
            val y1 = if (mh > 1) mw else 0
            for (c in 0..2) {
                val i = c * plane + y0 * mw + x0
                fun lerp(a: FloatArray): Float {
                    val top = a[i] + (a[i + x1] - a[i]) * tx
                    val bot = a[i + y1] + (a[i + y1 + x1] - a[i + y1]) * tx
                    return top + (bot - top) * ty
                }
                out[c] = (1f - TAIL_W) * lerp(near) + TAIL_W * lerp(tail)
            }
        }
    }

    /**
     * Builds the grid for a [w]×[h] picture: [densityAt] writes the negative's (developed) density code at a pixel
     * into its array; called once per cell, at the cell's centre.
     */
    suspend fun build(w: Int, h: Int, densityAt: (x: Int, y: Int, out: FloatArray) -> Unit): Map {
        val short = min(w, h)
        val cell = cell(short)
        val mw = (w + cell - 1) / cell
        val mh = (h + cell - 1) / cell
        val plane = mw * mh
        val near = FloatArray(3 * plane)
        Developer.parallelRows(mh) { r0, r1 ->
            val f = FloatArray(3)
            for (my in r0 until r1) for (mx in 0 until mw) {
                // Centre of the cell as the GPU samples it: ((i + 0.5) / mw) of the frame.
                val x = (((mx + 0.5f) / mw) * w).toInt().coerceIn(0, w - 1)
                val y = (((my + 0.5f) / mh) * h).toInt().coerceIn(0, h - 1)
                densityAt(x, y, f)
                val i = my * mw + mx
                near[i] = f[0]; near[plane + i] = f[1]; near[2 * plane + i] = f[2]
            }
        }
        val r = tailRadius(short, cell)
        val tail = FloatArray(3 * plane)
        val a = FloatArray(plane); val t = FloatArray(plane)
        for (c in 0..2) {
            near.copyInto(a, 0, c * plane, (c + 1) * plane)
            repeat(3) { Developer.boxH(a, t, mw, mh, r); Developer.boxV(t, a, mw, mh, r) }
            a.copyInto(tail, c * plane)
        }
        return Map(near, tail, mw, mh, w, h)
    }
}
