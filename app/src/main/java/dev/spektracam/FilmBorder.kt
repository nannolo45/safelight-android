package dev.spektracam

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 1.5.0: the film border of a scan, around the saved photo (Tom, 9 Dec: film edge effects).
 *
 * Sized as a 35 mm frame: the photo's short side is 24 mm. Two styles:
 *  - [EDGE]: the frame as a scanner's carrier shows it: a thin band of the film's own black (unexposed film through
 *    the look, grain and all) and the frame's slightly rounded corners.
 *  - [STRIP]: the whole width of the film: rebate, KS perforations (4.75 mm pitch, 8 a frame) and edge markings
 *    (the stock's name, frame numbers), pre-exposed light rendered through the same film.
 *
 * The rebate is not painted: unexposed film (no light) and the edge print (a fixed exposure) go through the look's
 * own film and grain ([shade]), so a slide's rebate is its maximum density, a print's is the paper's black, and the
 * markings take the stock's colour. Perforations are holes: the scanner's light shows through a slide's, a negative's
 * are inverted to the deepest black. Saved photos only; the preview, the DNG and Lab samples have no border.
 */
object FilmBorder {
    const val OFF = "off"
    const val EDGE = "edge"
    const val STRIP = "strip"
    val STYLES = listOf(OFF, EDGE, STRIP)

    /** Millimetres of the 35 mm frame's short side. */
    private const val SHORT_MM = 24f
    private const val EDGE_MARGIN = 1.0f
    private const val CORNER = 0.45f
    private const val SOFT = 0.04f
    /** STRIP: across the film (35 mm film: (35 − 24) / 2) and along it (half the gap between frames). */
    private const val REBATE = 5.5f
    private const val GAP = 1.0f
    private const val PERF_PITCH = 4.75f
    private const val PERF_LEN = 2.794f
    private const val PERF_H = 1.98f
    private const val PERF_FROM_EDGE = 2.0f
    private const val PERF_R = 0.5f
    /** Edge print: 7 dots tall, from the film's edge. */
    private const val TEXT_H = 1.05f
    private const val TEXT_FROM_EDGE = 0.5f
    /** Exposure of the pre-exposed edge print, linear scene light (1⅕ stops over mid-grey: light, not burnt to paper white). */
    const val TEXT_LIGHT = 0.4f

    /** The edge-print name of a stock: the name without maker, process or push. */
    fun label(stockId: String): String {
        val s = STOCKS.firstOrNull { it.id == stockId } ?: return "SAFELIGHT"
        return s.name.replace("Fuji ", "").replace(" B&W reversal", "").replace(" B&W", "")
            .replace(Regex(" push \\d"), "").replace("Ektachrome E100", "E100").uppercase()
    }

    fun size(style: String, w: Int, h: Int): IntArray {
        val s = min(w, h) / SHORT_MM
        return when (style) {
            EDGE -> { val m = Math.round(EDGE_MARGIN * s); intArrayOf(w + 2 * m, h + 2 * m) }
            STRIP -> {
                val a = Math.round(REBATE * s); val b = Math.round(GAP * s)
                if (w >= h) intArrayOf(w + 2 * b, h + 2 * a) else intArrayOf(w + 2 * a, h + 2 * b)
            }
            else -> intArrayOf(w, h)
        }
    }

    /**
     * Returns the bordered pixels (size from [size]). [shade] renders scene light ([0] for unexposed film) at an
     * output pixel through the look's film; [slide]: reversal film (light through the perforations).
     */
    suspend fun apply(
        px: IntArray, w: Int, h: Int, style: String, label: String, frame: Int, slide: Boolean,
        shade: (light: Float, x: Int, y: Int) -> Int,
    ): IntArray {
        if (style != EDGE && style != STRIP) return px
        val (ow, oh) = size(style, w, h).let { it[0] to it[1] }
        val s = min(w, h) / SHORT_MM
        val land = w >= h
        // Image placement, and the strip's own axes: u along the film, v across it (v = 0 at the film's top edge).
        val ix = (ow - w) / 2; val iy = (oh - h) / 2
        val alongLen = if (land) ow else oh
        val acrossLen = if (land) oh else ow
        val frameCentre = alongLen / 2f / s
        val hole = if (slide) 0xFFF4F2EE.toInt() else 0xFF020202.toInt()
        val topText = "  $label  $label  $label  $label  $label  $label"
        val n = ((frame - 1) % 36 + 36) % 36 + 1
        val bottomText = "$n  >${n}A      $label      ${n + 1}  >${n + 1}A"
        val out = IntArray(ow * oh)
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
        val rows = (oh + threads - 1) / threads
        coroutineScope {
            (0 until threads).map { t ->
                async(Dispatchers.Default) {
                    for (y in t * rows until min(oh, (t + 1) * rows)) for (x in 0 until ow) {
                        val o = y * ow + x
                        val lx = x - ix; val ly = y - iy
                        // Coverage of the image (rounded frame corners, softened by a few hundredths of a mm).
                        val cov = frameCover(lx + 0.5f, ly + 0.5f, w, h, CORNER * s, SOFT * s)
                        if (cov >= 1f) { out[o] = px[ly * w + lx]; continue }
                        // In millimetres along (u) and across (v) the film.
                        val u = (if (land) x + 0.5f else y + 0.5f) / s
                        val v = (if (land) y + 0.5f else x + 0.5f) / s
                        var light = 0f
                        var holeCov = 0f
                        if (style == STRIP) {
                            val vb = acrossLen / s - v // from the far edge
                            holeCov = max(perf(u, v, frameCentre, s), perf(u, vb, frameCentre, s))
                            if (v < TEXT_FROM_EDGE + TEXT_H + 0.2f) light = TEXT_LIGHT * text(topText, u - 2f, v - TEXT_FROM_EDGE, s)
                            else if (vb < TEXT_FROM_EDGE + TEXT_H + 0.2f) light = TEXT_LIGHT * text(bottomText, u - 3f, TEXT_FROM_EDGE + TEXT_H - vb, s)
                        }
                        var c = shade(light, x, y)
                        if (holeCov > 0f) c = mixArgb(c, hole, holeCov)
                        if (cov > 0f && lx in 0 until w && ly in 0 until h) c = mixArgb(c, px[ly * w + lx], cov)
                        out[o] = c
                    }
                }
            }.awaitAll()
        }
        return out
    }

    /** Coverage (0…1) of the frame's image area with rounded corners of radius [r] px, edge softness [soft] px. */
    fun frameCover(x: Float, y: Float, w: Int, h: Int, r: Float, soft: Float): Float {
        if (x < -soft || y < -soft || x > w + soft || y > h + soft) return 0f
        val qx = abs(x - w / 2f) - (w / 2f - r)
        val qy = abs(y - h / 2f) - (h / 2f - r)
        val d = sqrt(max(qx, 0f).let { it * it } + max(qy, 0f).let { it * it }) + min(max(qx, qy), 0f) - r
        return smooth(-d, soft)
    }

    private fun smooth(d: Float, soft: Float): Float {
        val t = ((d / max(soft, 1e-3f)) * 0.5f + 0.5f).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Coverage of a perforation at (u, v) mm (v from the nearer film edge). Holes sit symmetric about the frame. */
    private fun perf(u: Float, v: Float, centre: Float, s: Float): Float {
        if (v < PERF_FROM_EDGE - 0.1f || v > PERF_FROM_EDGE + PERF_H + 0.1f) return 0f
        val k = Math.round((u - centre - PERF_PITCH / 2f) / PERF_PITCH)
        val cu = centre + PERF_PITCH / 2f + k * PERF_PITCH
        val qx = abs(u - cu) - (PERF_LEN / 2f - PERF_R)
        val qy = abs(v - (PERF_FROM_EDGE + PERF_H / 2f)) - (PERF_H / 2f - PERF_R)
        val d = sqrt(max(qx, 0f).let { it * it } + max(qy, 0f).let { it * it }) + min(max(qx, qy), 0f) - PERF_R
        return smooth(-d * s, 1.2f)
    }

    /** Coverage of the edge print at (u, v) mm from the text's origin (v down from its top), 2×2 samples a pixel. */
    private fun text(t: String, u: Float, v: Float, s: Float): Float {
        if (v < -0.1f || v > TEXT_H + 0.1f || u < -0.1f) return 0f
        val dot = TEXT_H / 7f
        val half = 0.25f / s
        var acc = 0f
        for (sy in 0..1) for (sx in 0..1) {
            val uu = u + (sx * 2 - 1) * half; val vv = v + (sy * 2 - 1) * half
            val col = Math.floor((uu / dot).toDouble()).toInt(); val row = Math.floor((vv / dot).toDouble()).toInt()
            if (row !in 0..6 || col < 0) continue
            val ci = col / 6; val cx = col % 6
            if (ci >= t.length || cx == 5) continue
            if (Font.on(t[ci], cx, row)) acc += 0.25f
        }
        return acc
    }

    private fun mixArgb(a: Int, b: Int, t: Float): Int {
        if (t <= 0f) return a
        if (t >= 1f) return b
        val r = ((a shr 16) and 0xFF) + (((b shr 16) and 0xFF) - ((a shr 16) and 0xFF)) * t
        val g = ((a shr 8) and 0xFF) + (((b shr 8) and 0xFF) - ((a shr 8) and 0xFF)) * t
        val bl = (a and 0xFF) + ((b and 0xFF) - (a and 0xFF)) * t
        return (0xFF shl 24) or (Math.round(r) shl 16) or (Math.round(g) shl 8) or Math.round(bl)
    }

    /** A 5×7 dot font, like the edge printers' (rows top to bottom, bit 4 = left column). '>' is the frame arrow. */
    object Font {
        private val glyphs: Map<Char, IntArray> = mapOf(
            ' ' to intArrayOf(0, 0, 0, 0, 0, 0, 0),
            '0' to intArrayOf(0x0E, 0x11, 0x13, 0x15, 0x19, 0x11, 0x0E),
            '1' to intArrayOf(0x04, 0x0C, 0x04, 0x04, 0x04, 0x04, 0x0E),
            '2' to intArrayOf(0x0E, 0x11, 0x01, 0x02, 0x04, 0x08, 0x1F),
            '3' to intArrayOf(0x1F, 0x02, 0x04, 0x02, 0x01, 0x11, 0x0E),
            '4' to intArrayOf(0x02, 0x06, 0x0A, 0x12, 0x1F, 0x02, 0x02),
            '5' to intArrayOf(0x1F, 0x10, 0x1E, 0x01, 0x01, 0x11, 0x0E),
            '6' to intArrayOf(0x06, 0x08, 0x10, 0x1E, 0x11, 0x11, 0x0E),
            '7' to intArrayOf(0x1F, 0x01, 0x02, 0x04, 0x08, 0x08, 0x08),
            '8' to intArrayOf(0x0E, 0x11, 0x11, 0x0E, 0x11, 0x11, 0x0E),
            '9' to intArrayOf(0x0E, 0x11, 0x11, 0x0F, 0x01, 0x02, 0x0C),
            'A' to intArrayOf(0x0E, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11),
            'B' to intArrayOf(0x1E, 0x11, 0x11, 0x1E, 0x11, 0x11, 0x1E),
            'C' to intArrayOf(0x0E, 0x11, 0x10, 0x10, 0x10, 0x11, 0x0E),
            'D' to intArrayOf(0x1C, 0x12, 0x11, 0x11, 0x11, 0x12, 0x1C),
            'E' to intArrayOf(0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x1F),
            'F' to intArrayOf(0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x10),
            'G' to intArrayOf(0x0E, 0x11, 0x10, 0x17, 0x11, 0x11, 0x0F),
            'H' to intArrayOf(0x11, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11),
            'I' to intArrayOf(0x0E, 0x04, 0x04, 0x04, 0x04, 0x04, 0x0E),
            'J' to intArrayOf(0x07, 0x02, 0x02, 0x02, 0x02, 0x12, 0x0C),
            'K' to intArrayOf(0x11, 0x12, 0x14, 0x18, 0x14, 0x12, 0x11),
            'L' to intArrayOf(0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x1F),
            'M' to intArrayOf(0x11, 0x1B, 0x15, 0x15, 0x11, 0x11, 0x11),
            'N' to intArrayOf(0x11, 0x11, 0x19, 0x15, 0x13, 0x11, 0x11),
            'O' to intArrayOf(0x0E, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E),
            'P' to intArrayOf(0x1E, 0x11, 0x11, 0x1E, 0x10, 0x10, 0x10),
            'Q' to intArrayOf(0x0E, 0x11, 0x11, 0x11, 0x15, 0x12, 0x0D),
            'R' to intArrayOf(0x1E, 0x11, 0x11, 0x1E, 0x14, 0x12, 0x11),
            'S' to intArrayOf(0x0F, 0x10, 0x10, 0x0E, 0x01, 0x01, 0x1E),
            'T' to intArrayOf(0x1F, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04),
            'U' to intArrayOf(0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E),
            'V' to intArrayOf(0x11, 0x11, 0x11, 0x11, 0x11, 0x0A, 0x04),
            'W' to intArrayOf(0x11, 0x11, 0x11, 0x15, 0x15, 0x15, 0x0A),
            'X' to intArrayOf(0x11, 0x11, 0x0A, 0x04, 0x0A, 0x11, 0x11),
            'Y' to intArrayOf(0x11, 0x11, 0x11, 0x0A, 0x04, 0x04, 0x04),
            'Z' to intArrayOf(0x1F, 0x01, 0x02, 0x04, 0x08, 0x10, 0x1F),
            '-' to intArrayOf(0, 0, 0, 0x1F, 0, 0, 0),
            '.' to intArrayOf(0, 0, 0, 0, 0, 0x0C, 0x0C),
            '>' to intArrayOf(0x10, 0x18, 0x1C, 0x1E, 0x1C, 0x18, 0x10),
        )
        fun has(c: Char) = glyphs.containsKey(c)
        fun on(c: Char, col: Int, row: Int): Boolean {
            val g = glyphs[c] ?: return false
            return (g[row] shr (4 - col)) and 1 == 1
        }
    }
}
