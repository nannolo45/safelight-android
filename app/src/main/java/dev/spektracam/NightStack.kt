package dev.spektracam

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Night mode (1.1): merges a handheld burst into one cleaner frame.
 *
 * Frames are compared on a grid of "cells" of 2×2 pixels (one Bayer quad for RAW, 2×2 pixels for
 * JPEG), through a square-root brightness so noise is about equally loud in shadows and highlights.
 * Alignment: one global shift found coarse-to-fine on an image pyramid, then a shift per 32×32-pixel
 * tile, so a slight rotation or a near/far difference is followed too. Shifts are whole cells
 * (2 pixels), which keeps the Bayer colours in place.
 *
 * Merging is robust: where an aligned frame still differs from the reference by more than its own
 * noise (something moved, or a tile couldn't be aligned), it counts less, then not at all. Moving
 * things therefore come sharp from the reference frame instead of as ghosts.
 */
object NightAlign {
    /** Tile side in cells (32 pixels). */
    const val TILE = 16
    /** Smoothed |difference| / noise at or below this: full weight. */
    const val K_FULL = 2.5f
    /** At or above this: rejected. */
    const val K_ZERO = 5f
    /** Search radius (cells) at the coarsest pyramid level. */
    const val GLOBAL_RADIUS = 8
    /** Search radius (cells, half-resolution grid) for each tile around the global shift. */
    const val TILE_RADIUS = 3

    class Grid(val w: Int, val h: Int, val v: FloatArray) {
        operator fun get(x: Int, y: Int) = v[y * w + x]
    }

    /** How one frame lines up with the reference: shifts per tile (cells) and a 0..1 weight per cell. */
    class Plan(
        val cw: Int, val ch: Int, val tilesX: Int, val tilesY: Int,
        val sx: IntArray, val sy: IntArray, val weight: FloatArray,
        val globalX: Int, val globalY: Int,
    ) {
        fun tile(cx: Int, cy: Int) = min(cy / TILE, tilesY - 1) * tilesX + min(cx / TILE, tilesX - 1)
        val meanWeight: Float get() = if (weight.isEmpty()) 0f else weight.sum() / weight.size
    }

    fun down2(g: Grid): Grid {
        val w = g.w / 2; val h = g.h / 2
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val i = 2 * y * g.w + 2 * x
            out[y * w + x] = 0.25f * (g.v[i] + g.v[i + 1] + g.v[i + g.w] + g.v[i + g.w + 1])
        }
        return Grid(w, h, out)
    }

    /** Level 0 = [base]; each next level half the size, until the short side would drop below [minSide]. */
    fun pyramid(base: Grid, minSide: Int = 40): List<Grid> {
        val levels = arrayListOf(base)
        while (min(levels.last().w, levels.last().h) / 2 >= minSide) levels += down2(levels.last())
        return levels
    }

    /** Mean |a(x, y) − b(x + dx, y + dy)| over [x0, x1) × [y0, y1) where both exist, every [step] cells. */
    fun cost(a: Grid, b: Grid, dx: Int, dy: Int, x0: Int, y0: Int, x1: Int, y1: Int, step: Int = 1): Float {
        val xs = max(x0, -dx); val xe = min(x1, b.w - dx)
        val ys = max(y0, -dy); val ye = min(y1, b.h - dy)
        if (xe - xs < 2 || ye - ys < 2) return Float.MAX_VALUE
        var acc = 0.0
        var n = 0
        var y = ys
        while (y < ye) {
            val ra = y * a.w
            val rb = (y + dy) * b.w + dx
            var x = xs
            while (x < xe) { acc += abs(a.v[ra + x] - b.v[rb + x]); n++; x += step }
            y += step
        }
        // Too little overlap is not a match.
        if (n * step * step < (x1 - x0) * (y1 - y0) / 4) return Float.MAX_VALUE
        return (acc / n).toFloat()
    }

    /** Best (dx, dy) of [cur] against [ref] around (cx, cy) within ±[r] over a region; ties go to the centre. */
    private fun search(ref: Grid, cur: Grid, cx: Int, cy: Int, r: Int, x0: Int, y0: Int, x1: Int, y1: Int, step: Int): IntArray {
        var best = Float.MAX_VALUE
        var bx = cx; var by = cy
        for (dy in cy - r..cy + r) for (dx in cx - r..cx + r) {
            // A whisker of preference for small moves keeps flat, featureless areas from wandering.
            val c = cost(ref, cur, dx, dy, x0, y0, x1, y1, step) * (1f + 0.01f * (abs(dx - cx) + abs(dy - cy)))
            if (c < best) { best = c; bx = dx; by = dy }
        }
        return intArrayOf(bx, by)
    }

    /** Whole-frame shift (cells, level 0) of [cur] against [ref], coarse to fine. */
    fun global(ref: List<Grid>, cur: List<Grid>): IntArray {
        val top = min(ref.size, cur.size) - 1
        var s = intArrayOf(0, 0)
        for (l in top downTo 0) {
            val a = ref[l]; val b = cur[l]
            if (l < top) { s[0] *= 2; s[1] *= 2 }
            val r = if (l == top) GLOBAL_RADIUS else 1
            // Sample sparsely on big levels: a few tens of thousands of cells decide a global shift.
            val step = max(1, sqrt(a.w.toDouble() * a.h / 40_000.0).toInt())
            s = search(a, b, s[0], s[1], r, 0, 0, a.w, a.h, step)
        }
        return s
    }

    /** Align [cur] to [ref] (pyramids of the same size) and weigh every cell. */
    suspend fun plan(ref: List<Grid>, cur: List<Grid>): Plan {
        val r0 = ref[0]; val c0 = cur[0]
        require(r0.w == c0.w && r0.h == c0.h) { "Frames differ in size" }
        val cw = r0.w; val ch = r0.h
        val g = global(ref, cur)
        val tx = max(1, (cw + TILE - 1) / TILE)
        val ty = max(1, (ch + TILE - 1) / TILE)
        val sx = IntArray(tx * ty); val sy = IntArray(tx * ty)
        val half = ref.size > 1 && cur.size > 1
        Developer.parallelRows(ty) { t0, t1 ->
            for (t in t0 until t1) for (u in 0 until tx) {
                val x0 = u * TILE; val y0 = t * TILE
                val x1 = min(cw, x0 + TILE); val y1 = min(ch, y0 + TILE)
                val s = if (half) {
                    // On the half-size grid first (cheap, ±3 there = ±6 cells), then ±1 at full size.
                    val a = ref[1]; val b = cur[1]
                    val h = search(a, b, g[0] / 2, g[1] / 2, TILE_RADIUS, x0 / 2, y0 / 2, max(x0 / 2 + 1, x1 / 2), max(y0 / 2 + 1, y1 / 2), 1)
                    search(r0, c0, h[0] * 2, h[1] * 2, 1, x0, y0, x1, y1, 1)
                } else search(r0, c0, g[0], g[1], TILE_RADIUS, x0, y0, x1, y1, 1)
                sx[t * tx + u] = s[0]; sy[t * tx + u] = s[1]
            }
        }
        val plan = Plan(cw, ch, tx, ty, sx, sy, FloatArray(cw * ch), g[0], g[1])
        weigh(r0, c0, plan)
        return plan
    }

    /**
     * Per-cell weight: the aligned difference, smoothed over 3×3 cells, against the noise at that
     * brightness (measured from the frames themselves, robustly, in 8 brightness bands).
     */
    suspend fun weigh(ref: Grid, cur: Grid, plan: Plan) {
        val cw = plan.cw; val ch = plan.ch
        val d = FloatArray(cw * ch)
        Developer.parallelRows(ch) { y0, y1 ->
            for (y in y0 until y1) for (x in 0 until cw) {
                val t = plan.tile(x, y)
                val xx = x + plan.sx[t]; val yy = y + plan.sy[t]
                d[y * cw + x] = if (xx in 0 until cw && yy in 0 until ch) cur.v[yy * cw + xx] - ref.v[y * cw + x] else Float.NaN
            }
        }
        val ds = FloatArray(cw * ch)
        Developer.parallelRows(ch) { y0, y1 ->
            for (y in y0 until y1) for (x in 0 until cw) {
                var acc = 0f; var n = 0; var bad = false
                for (j in -1..1) {
                    val yy = y + j
                    if (yy < 0 || yy >= ch) continue
                    for (i in -1..1) {
                        val xx = x + i
                        if (xx < 0 || xx >= cw) continue
                        val v = d[yy * cw + xx]
                        if (v.isNaN()) { bad = true } else { acc += v; n++ }
                    }
                }
                ds[y * cw + x] = if (bad || n == 0) Float.NaN else acc / n
            }
        }
        val noise = NoiseBands.measure(ref.v, ds)
        val w = plan.weight
        for (i in w.indices) {
            val v = ds[i]
            w[i] = if (v.isNaN()) 0f else weightFor(abs(v) / noise.sigma(ref.v[i]))
        }
    }

    fun weightFor(ratio: Float): Float = when {
        ratio <= K_FULL -> 1f
        ratio >= K_ZERO -> 0f
        else -> (K_ZERO - ratio) / (K_ZERO - K_FULL)
    }
}

/** Robust noise level of [diff] per brightness band of [level] (1.4826 × median |diff| per band). */
class NoiseBands(private val edges: FloatArray, private val sigmas: FloatArray) {
    fun sigma(level: Float): Float {
        var b = 0
        while (b < edges.size && level > edges[b]) b++
        return sigmas[b]
    }

    companion object {
        const val BANDS = 8

        fun measure(level: FloatArray, diff: FloatArray): NoiseBands {
            val step = max(1, level.size / 60_000)
            val lv = ArrayList<Float>(); val dv = ArrayList<Float>()
            var i = 0
            while (i < level.size) {
                if (!diff[i].isNaN()) { lv += level[i]; dv += abs(diff[i]) }
                i += step
            }
            val top = lv.maxOrNull() ?: 1f
            // Never call perfectly identical frames noiseless: a hair of tolerance stays.
            val floor = max(1e-4f, 0.002f * top)
            if (lv.size < BANDS * 8) return NoiseBands(FloatArray(0), floatArrayOf(max(floor, median(dv) * 1.4826f)))
            val sorted = lv.sorted()
            val edges = FloatArray(BANDS - 1) { sorted[(it + 1) * sorted.size / BANDS] }
            val buckets = Array(BANDS) { ArrayList<Float>() }
            for (k in lv.indices) {
                var b = 0
                while (b < edges.size && lv[k] > edges[b]) b++
                buckets[b] += dv[k]
            }
            val all = median(dv) * 1.4826f
            val sig = FloatArray(BANDS) { b -> max(floor, if (buckets[b].size >= 16) median(buckets[b]) * 1.4826f else all) }
            return NoiseBands(edges, sig)
        }

        private fun median(v: List<Float>): Float = if (v.isEmpty()) 0f else v.sorted()[v.size / 2]
    }
}

/**
 * Night merge of RAW frames. The first frame is the reference: the result keeps its geometry, its
 * metadata and its look-up of the phone's JPEG (exposure matching).
 */
class BayerStack(val ref: RawFrame) {
    val w = ref.w
    val h = ref.h
    private val cw = w / 2
    private val ch = h / 2
    private val refPyr = NightAlign.pyramid(cells(ref))
    /** Black-subtracted sum of the reference and every added frame's merged version (1.5.121: frequency merge). */
    private val sum = FloatArray(w * h) { i -> (ref.data[i].toInt() and 0xFFFF) - ref.black[pos(i)] }
    var frames = 1; private set
    /** Average share each added frame contributed (1 = fully used), for diagnostics. */
    val used = ArrayList<Float>()

    private fun pos(i: Int) = ((i / w) and 1) * 2 + ((i % w) and 1)

    fun fits(f: RawFrame) = f.w == w && f.h == h && f.cfaColor.contentEquals(ref.cfaColor)

    /** Align and add one frame; null if it doesn't fit (another size or colour pattern). */
    suspend fun add(f: RawFrame): NightAlign.Plan? {
        if (!fits(f)) return null
        val plan = NightAlign.plan(refPyr, NightAlign.pyramid(cells(f)))
        val share = FreqMerge.add(ref, f, plan, sum)
        contrib += share
        frames++
        used += share
        return plan
    }

    /** 1.5.121: sum of each added frame's average share (1 − rejection over its tiles' frequencies). */
    private var contrib = 0f

    /** How many frames' worth of noise averaging the merge gives, on average. */
    fun effectiveFrames(): Float = 1f + contrib

    private fun mean(i: Int): Float = sum[i] / frames

    /**
     * The merged frame for development, with [scale] extra precision (samples, black and white × scale):
     * averaging leaves fractions a whole-number RAW sample would round away.
     */
    fun merged(): RawFrame {
        val k = scaleFor(ref.white)
        val top = ref.white * k
        val data = ShortArray(w * h) { i ->
            ((mean(i) + ref.black[pos(i)]) * k).roundToInt().coerceIn(0, top.toInt()).toShort()
        }
        val eff = effectiveFrames()
        return RawFrame(w, h, data, ref.cfaColor, FloatArray(4) { ref.black[it] * k }, top, ref.gains, ref.ccm, ref.shading).also {
            it.noiseS = ref.noiseS / max(1f, eff)
            it.noiseO = ref.noiseO / max(1f, eff)
            it.diag = ref.diag + "night: $frames frames merged, noise averaged ×${"%.1f".format(eff)} (frames used ${used.joinToString { "%.0f%%".format(it * 100) }})\n"
        }
    }

    /** The merged samples at the sensor's own scale, for the DNG (whose levels come from the camera). */
    fun dngSamples(): ShortArray = ShortArray(w * h) { i ->
        (mean(i) + ref.black[pos(i)]).roundToInt().coerceIn(0, ref.white.toInt()).toShort()
    }

    companion object {
        /** Largest power of two (≤ 16) that keeps white × scale within 16 bits. */
        fun scaleFor(white: Float): Int {
            var k = 1
            while (k < 16 && white * k * 2 <= 65535f) k *= 2
            return k
        }

        /** Square-root brightness per 2×2 quad, black removed, 0..1. */
        fun cells(f: RawFrame): NightAlign.Grid {
            val cw = f.w / 2; val ch = f.h / 2
            val range = f.white - f.black.average().toFloat()
            val out = FloatArray(cw * ch)
            for (cy in 0 until ch) {
                val r0 = 2 * cy * f.w; val r1 = r0 + f.w
                for (cx in 0 until cw) {
                    val x = 2 * cx
                    val s = (f.data[r0 + x].toInt() and 0xFFFF) - f.black[0] + (f.data[r0 + x + 1].toInt() and 0xFFFF) - f.black[1] +
                        (f.data[r1 + x].toInt() and 0xFFFF) - f.black[2] + (f.data[r1 + x + 1].toInt() and 0xFFFF) - f.black[3]
                    out[cy * cw + cx] = sqrt(max(0f, s * 0.25f / range))
                }
            }
            return NightAlign.Grid(cw, ch, out)
        }
    }
}

/**
 * Night merge of the phone's JPEG frames (RAW off or not available): ARGB pixels, all the same size,
 * sensor orientation. Weights are kept in sixteenths so the sums fit 16 bits per channel.
 */
class RgbStack(private val refPx: IntArray, val w: Int, val h: Int) {
    private val cw = w / 2
    private val ch = h / 2
    private val refPyr = NightAlign.pyramid(cells(refPx, w, h))
    private val r = CharArray(w * h) { ((refPx[it] shr 16 and 0xFF) * Q).toChar() }
    private val g = CharArray(w * h) { ((refPx[it] shr 8 and 0xFF) * Q).toChar() }
    private val b = CharArray(w * h) { ((refPx[it] and 0xFF) * Q).toChar() }
    private val wsum = CharArray(cw * ch) { Q.toChar() }
    var frames = 1; private set
    val used = ArrayList<Float>()

    suspend fun add(px: IntArray, fw: Int, fh: Int): NightAlign.Plan? {
        if (fw != w || fh != h || frames >= MAX_FRAMES) return null
        val plan = NightAlign.plan(refPyr, NightAlign.pyramid(cells(px, w, h)))
        Developer.parallelRows(ch) { y0, y1 ->
            for (cy in y0 until y1) for (cx in 0 until cw) {
                val c = cy * cw + cx
                val wt = (plan.weight[c] * Q).roundToInt()
                if (wt <= 0) continue
                val t = plan.tile(cx, cy)
                val sx = 2 * (cx + plan.sx[t]); val sy = 2 * (cy + plan.sy[t])
                for (j in 0..1) for (i in 0..1) {
                    val dst = (2 * cy + j) * w + 2 * cx + i
                    val p = px[(sy + j) * w + sx + i]
                    r[dst] = (r[dst].code + wt * (p shr 16 and 0xFF)).toChar()
                    g[dst] = (g[dst].code + wt * (p shr 8 and 0xFF)).toChar()
                    b[dst] = (b[dst].code + wt * (p and 0xFF)).toChar()
                }
                wsum[c] = (wsum[c].code + wt).toChar()
            }
        }
        frames++
        used += plan.meanWeight
        return plan
    }

    fun effectiveFrames(): Float = if (wsum.isEmpty()) 1f else wsum.sumOf { it.code }.toFloat() / (wsum.size * Q)

    fun merged(): IntArray = merged(null)

    /** Mean brightness of the first frame (codes, 0..1). */
    fun meanLuma(): Float = refPyr.last().v.let { v -> if (v.isEmpty()) 0f else v.sum() / v.size }

    /** [curve] (code 0..1 → code): a tone change made on the sums, before they are rounded to 8 bits. */
    fun merged(curve: ((Float) -> Float)?): IntArray {
        val table = curve?.let { c -> ByteArray(4096) { (c(it / 4095f) * 255f).roundToInt().coerceIn(0, 255).toByte() } }
        return IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            val cx = x / 2; val cy = y / 2
            val ws = if (cx < cw && cy < ch) wsum[cy * cw + cx].code else Q
            val half = ws / 2
            fun v(s: Int): Int = if (table == null) ((s + half) / ws).coerceAtMost(255)
                else table[(s * (4095f / 255f) / ws).roundToInt().coerceIn(0, 4095)].toInt() and 0xFF
            (0xFF shl 24) or (v(r[i].code) shl 16) or (v(g[i].code) shl 8) or v(b[i].code)
        }
    }

    companion object {
        /** Weight steps per frame. 16 × 255 × MAX_FRAMES must stay below 65536. */
        const val Q = 16
        const val MAX_FRAMES = 16

        /** Luma per 2×2 block (already gamma-encoded), 0..1. */
        fun cells(px: IntArray, w: Int, h: Int): NightAlign.Grid {
            val cw = w / 2; val ch = h / 2
            val out = FloatArray(cw * ch)
            fun l(p: Int) = 0.299f * (p shr 16 and 0xFF) + 0.587f * (p shr 8 and 0xFF) + 0.114f * (p and 0xFF)
            for (cy in 0 until ch) for (cx in 0 until cw) {
                val i = 2 * cy * w + 2 * cx
                out[cy * cw + cx] = (l(px[i]) + l(px[i + 1]) + l(px[i + w]) + l(px[i + w + 1])) / (4f * 255f)
            }
            return NightAlign.Grid(cw, ch, out)
        }
    }
}
