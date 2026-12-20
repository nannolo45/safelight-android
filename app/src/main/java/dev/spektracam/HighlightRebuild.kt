package dev.spektracam

import kotlin.math.max
import kotlin.math.min

/**
 * 1.5.115: blown highlights rebuilt from the RAW data (after Unspektrawesome's highlight reconstruction; idea only, our
 * own code). Until now [RawDeveloper.normalise] capped every channel where the first one clipped: a lamp, a sunlit
 * cloud or a white shirt in the sun became a flat neutral plate at the clip level, and the film's shoulder, which is
 * what makes film highlights look like film, had nothing above the clip to roll off.
 *
 * On the white-balanced CFA (one quad = R, G, G, B):
 *  1. Colour: bright quads with no clipped channel that agree with their neighbours (not on an edge) give their
 *     chromaticity to a pyramid of 8×8-sample cells. Each cell takes its colour from the finest level that has enough
 *     of them, then the coarser ones, the rest from neutral: the colour of the nearest unclipped bright area reaches
 *     into the clipped one, and deep inside a large blown area it fades to white.
 *  2. Brightness: in a quad with clipped channels, the scale s that fits that colour to the unclipped channels
 *     (least squares). A clipped channel only says that its true value is at least its clip level, which bounds s
 *     from below. With every channel clipped, s is that bound.
 *  3. Clipped samples become s × colour of their channel, never less than they were, never less than the darkest
 *     unclipped channel (a channel clips because it is the strongest: this keeps magenta out of blown skies) and at
 *     most [MAX_OVER] × their clip level.
 */
object HighlightRebuild {
    /** A photosite at or above this share of the RAW white level counts as clipped. */
    const val CLIP_T = 0.98f
    /** A clean quad lends its colour only when its brightest channel is at least this share of the lowest clip level. */
    private const val BRIGHT = 0.25f
    /** Neighbouring quads must agree in colour within this (each channel's share, relative) for a quad to lend its colour. */
    private const val AGREE = 0.08f
    /** Quads a cell needs for full confidence in its own colour. */
    private const val CONF = 4f
    /** The most a rebuilt channel may reach, × its own clip level (2 stops). */
    const val MAX_OVER = 4f
    /** Cell side in quads (8×8 photosites). */
    private const val CELL = 4

    /** Settings: rebuild (default) or the old neutral cap. */
    @Volatile var enabled = true

    /**
     * [cfa]: normalised samples (white-balanced, lens shading applied, not capped). [clip]: per quad, bit pos set when that
     * photosite clipped. [level]: the clip level of photosite position pos at (x, y) in [cfa]'s units. Returns the
     * number of quads rebuilt.
     */
    suspend fun run(cfa: FloatArray, w: Int, h: Int, colors: IntArray, clip: ByteArray, level: (pos: Int, x: Int, y: Int) -> Float, lowClip: Float): Int {
        val qw = w / 2; val qh = h / 2
        if (qw < 2 || qh < 2) return 0
        var anyClip = false
        for (b in clip) if (b.toInt() != 0) { anyClip = true; break }
        if (!anyClip) return 0
        val cw = (qw + CELL - 1) / CELL; val ch = (qh + CELL - 1) / CELL
        // Level 0: summed chromaticity (r, g, b) and count of lending quads, per cell.
        val l0 = FloatArray(cw * ch * 4)
        val thr = BRIGHT * lowClip
        Developer.parallelRows(ch) { r0, r1 ->
            val q = FloatArray(3); val n = FloatArray(3)
            for (cy in r0 until r1) for (qy in cy * CELL until min(qh, cy * CELL + CELL)) for (qx in 0 until qw) {
                if (clip[qy * qw + qx].toInt() != 0) continue
                if (!quad(cfa, w, colors, qx, qy, q)) continue
                val m = max(q[0], max(q[1], q[2]))
                if (m < thr) continue
                // Not on an edge: the quad right of it and the one below (when there) must agree.
                if (qx + 1 < qw && (clip[qy * qw + qx + 1].toInt() != 0 || !quad(cfa, w, colors, qx + 1, qy, n) || !agree(q, n))) continue
                if (qy + 1 < qh && (clip[(qy + 1) * qw + qx].toInt() != 0 || !quad(cfa, w, colors, qx, qy + 1, n) || !agree(q, n))) continue
                val sum = q[0] + q[1] + q[2]
                val o = (cy * cw + qx / CELL) * 4
                l0[o] += q[0] / sum; l0[o + 1] += q[1] / sum; l0[o + 2] += q[2] / sum; l0[o + 3] += 1f
            }
        }
        // The pyramid: each level halves the grid, summing its children.
        val levels = ArrayList<FloatArray>(); val lw = ArrayList<Int>(); val lh = ArrayList<Int>()
        levels += l0; lw += cw; lh += ch
        while (lw.last() > 1 || lh.last() > 1) {
            val pw = lw.last(); val ph = lh.last(); val p = levels.last()
            val nw = (pw + 1) / 2; val nh = (ph + 1) / 2
            val nx = FloatArray(nw * nh * 4)
            for (y in 0 until ph) for (x in 0 until pw) {
                val s = (y * pw + x) * 4; val d = ((y / 2) * nw + x / 2) * 4
                for (k in 0..3) nx[d + k] += p[s + k]
            }
            levels += nx; lw += nw; lh += nh
        }
        // Colour per level-0 cell, finest level first.
        val col = FloatArray(cw * ch * 3)
        for (cy in 0 until ch) for (cx in 0 until cw) {
            var rest = 1f; var r = 0f; var g = 0f; var b = 0f
            var x = cx; var y = cy
            for (l in levels.indices) {
                val a = levels[l]; val o = (y * lw[l] + x) * 4
                val cnt = a[o + 3]
                if (cnt > 0f) {
                    val take = rest * min(1f, cnt / CONF)
                    r += take * a[o] / cnt; g += take * a[o + 1] / cnt; b += take * a[o + 2] / cnt
                    rest -= take
                    if (rest < 1e-3f) break
                }
                x /= 2; y /= 2
            }
            val o = (cy * cw + cx) * 3
            col[o] = r + rest / 3f; col[o + 1] = g + rest / 3f; col[o + 2] = b + rest / 3f
        }
        // Rebuild every quad with a clipped photosite (each writes only its own four).
        val done = java.util.concurrent.atomic.AtomicInteger()
        Developer.parallelRows(qh) { r0, r1 ->
            val c = FloatArray(3); val v = FloatArray(3); val lv = FloatArray(3); val clipped = BooleanArray(3)
            for (qy in r0 until r1) for (qx in 0 until qw) {
                val bits = clip[qy * qw + qx].toInt()
                if (bits == 0) continue
                colourAt(col, cw, ch, qx, qy, c)
                // Channel values (a clipped green pair uses its unclipped twin when there is one) and clip levels.
                v.fill(0f); lv.fill(Float.MAX_VALUE); clipped.fill(false)
                val gs = FloatArray(2); var gn = 0; var gUn = 0f; var gUnN = 0
                for (pos in 0..3) {
                    val x = qx * 2 + (pos and 1); val y = qy * 2 + (pos shr 1)
                    val k = colors[pos]; val s = cfa[y * w + x]
                    val isClip = (bits shr pos) and 1 != 0
                    lv[k] = min(lv[k], level(pos, x, y))
                    if (k == 1) { if (gn < 2) gs[gn++] = s; if (!isClip) { gUn += s; gUnN++ } }
                    else { v[k] = s; if (isClip) clipped[k] = true }
                }
                if (gUnN > 0) { v[1] = gUn / gUnN; clipped[1] = false } else { v[1] = max(gs[0], gs[1]); clipped[1] = true }
                var num = 0f; var den = 0f; var low = 0f; var minUn = Float.MAX_VALUE; var anyUn = false
                for (k in 0..2) {
                    if (clipped[k]) low = max(low, lv[k] / max(c[k], 1e-4f))
                    else { num += v[k] * c[k]; den += c[k] * c[k]; minUn = min(minUn, v[k]); anyUn = true }
                }
                val sc = max(if (den > 0f) num / den else 0f, low)
                val nv = FloatArray(3)
                for (k in 0..2) if (clipped[k]) {
                    var t = sc * c[k]
                    if (anyUn) t = max(t, minUn)
                    nv[k] = min(max(t, v[k]), lv[k] * MAX_OVER)
                }
                for (pos in 0..3) if ((bits shr pos) and 1 != 0) {
                    val x = qx * 2 + (pos and 1); val y = qy * 2 + (pos shr 1)
                    val k = colors[pos]
                    if (clipped[k]) cfa[y * w + x] = max(cfa[y * w + x], nv[k])
                }
                done.incrementAndGet()
            }
        }
        return done.get()
    }

    /** The quad's R, G (mean of the two), B. False when a value isn't usable. */
    private fun quad(cfa: FloatArray, w: Int, colors: IntArray, qx: Int, qy: Int, out: FloatArray): Boolean {
        out[0] = 0f; out[1] = 0f; out[2] = 0f
        for (pos in 0..3) {
            val s = cfa[(qy * 2 + (pos shr 1)) * w + qx * 2 + (pos and 1)]
            val k = colors[pos]
            out[k] += if (k == 1) s * 0.5f else s
        }
        return out[0] > 0f && out[1] > 0f && out[2] > 0f
    }

    /** Same colour (chromaticity within [AGREE] of each channel's share); brightness may differ (a lamp's falloff). */
    private fun agree(a: FloatArray, b: FloatArray): Boolean {
        val sa = a[0] + a[1] + a[2]; val sb = b[0] + b[1] + b[2]
        for (k in 0..2) { val x = a[k] / sa; val y = b[k] / sb; if (kotlin.math.abs(x - y) > AGREE * max(x, y)) return false }
        return true
    }

    /** Bilinear colour of the cells at the centre of quad ([qx], [qy]). */
    private fun colourAt(col: FloatArray, cw: Int, ch: Int, qx: Int, qy: Int, out: FloatArray) {
        val gx = ((qx + 0.5f) / CELL - 0.5f).coerceIn(0f, (cw - 1).toFloat())
        val gy = ((qy + 0.5f) / CELL - 0.5f).coerceIn(0f, (ch - 1).toFloat())
        val x0 = gx.toInt(); val y0 = gy.toInt()
        val x1 = min(x0 + 1, cw - 1); val y1 = min(y0 + 1, ch - 1)
        val tx = gx - x0; val ty = gy - y0
        for (k in 0..2) {
            val a = col[(y0 * cw + x0) * 3 + k]; val b = col[(y0 * cw + x1) * 3 + k]
            val c = col[(y1 * cw + x0) * 3 + k]; val d = col[(y1 * cw + x1) * 3 + k]
            out[k] = (a + (b - a) * tx) + ((c + (d - c) * tx) - (a + (b - a) * tx)) * ty
        }
    }
}
