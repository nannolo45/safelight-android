package dev.spektracam

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.log2

/**
 * 1.5.191: a redeveloped photo as bright as the one it was taken as. Developing again meters the RAW afresh, so the exposure
 * compensation (or a hand-set exposure) of the shot was lost. This finds the exposure at which the new development, through
 * its own look, has the original's mid-tones. (Idea from the Negs editor's "Match camera brightness"; own method and code.)
 *
 * Both pictures are compared by the brightness their pixels reach at nine ranks (10 … 90 %) in the middle of the frame. Only
 * ranks that are neither near black nor near white in the original count, since those say nothing about exposure.
 */
object BrightnessMatch {
    /** Largest correction, stops. */
    const val MAX_EV = 3f
    /** Close enough, stops of picture brightness. */
    private const val DONE = 0.03f
    /** Share of the frame left out on every side: borders and vignettes. */
    private const val MARGIN = 0.12f
    /** More near-white than this beyond the original's (or the plain development's) and the picture isn't lifted further. */
    private const val WHITE_ROOM = 0.015f
    private const val WHITE = 0.9f

    /** Brightness (linear luminance) at each rank, dark to light, and the near-white share of the frame. */
    class Tones(val ranks: FloatArray, val white: Float)

    fun tones(px: IntArray, w: Int, h: Int): Tones {
        val x0 = (w * MARGIN).toInt(); val x1 = w - x0; val y0 = (h * MARGIN).toInt(); val y1 = h - y0
        val hist = IntArray(4096); var n = 0; var white = 0
        for (y in y0 until y1) for (x in x0 until x1) {
            val p = px[y * w + x]
            val l = 0.2126f * LIN[(p shr 16) and 255] + 0.7152f * LIN[(p shr 8) and 255] + 0.0722f * LIN[p and 255]
            hist[(Math.sqrt(l.toDouble()) * 4095).toInt().coerceIn(0, 4095)]++; n++
            if (l > WHITE) white++
        }
        val out = FloatArray(9); var sum = 0; var k = 0
        for (i in hist.indices) { sum += hist[i]; while (k < 9 && sum >= (k + 1) * n / 10f) { val v = i / 4095f; out[k++] = v * v } }
        return Tones(out, if (n > 0) white / n.toFloat() else 0f)
    }

    fun tones(bm: Bitmap): Tones {
        val px = IntArray(bm.width * bm.height); bm.getPixels(px, 0, bm.width, 0, 0, bm.width, bm.height)
        return tones(px, bm.width, bm.height)
    }

    private val LIN = FloatArray(256) { val c = it / 255f; if (c <= 0.04045f) c / 12.92f else Math.pow(((c + 0.055f) / 1.055f).toDouble(), 2.4).toFloat() }

    /** How much brighter [out] is than [ref], in stops: the middle one of the usable ranks; NaN when fewer than three are. */
    fun difference(ref: Tones, out: Tones): Float {
        val d = (0 until 9).filter { ref.ranks[it] in 0.012f..0.75f }.map { log2(maxOf(out.ranks[it], 1e-4f) / ref.ranks[it]) }.sorted()
        if (d.size < 3) return Float.NaN
        return if (d.size % 2 == 1) d[d.size / 2] else (d[d.size / 2 - 1] + d[d.size / 2]) / 2
    }

    /**
     * The exposure (stops, on top of the metered one) at which [render] is as bright as [ref]; null when the pictures can't be
     * compared or it would take more than [MAX_EV]. [render] develops a small picture at the given exposure.
     */
    suspend fun solve(ref: Tones, render: suspend (Float) -> Tones): Float? {
        val plain = render(0f)
        val e0 = difference(ref, plain)
        if (e0.isNaN()) return null
        if (abs(e0) <= DONE) return 0f
        // Brightness rises with exposure: close in from the plain development towards the other side.
        var a = 0f; var ea = e0
        var b = (-e0 / 1.5f).coerceIn(-MAX_EV, MAX_EV); var eb = difference(ref, render(b)); var tries = 0
        while (ea * eb > 0f && abs(b) < MAX_EV && tries++ < 4) { a = b; ea = eb; b = (b * 2f).coerceIn(-MAX_EV, MAX_EV); eb = difference(ref, render(b)) }
        if (ea * eb > 0f) return if (abs(eb) < 0.15f) b else null
        var ev = b; var e = eb
        repeat(6) {
            if (abs(e) <= DONE) return@repeat
            // Secant step, kept inside the bracket.
            val t = (ea / (ea - eb)).coerceIn(0.1f, 0.9f)
            ev = a + (b - a) * t; e = difference(ref, render(ev))
            if (e * ea > 0f) { a = ev; ea = e } else { b = ev; eb = e }
        }
        if (ev <= 0f) return ev
        // Lifting must not burn the highlights: step back until near-white stays about where it was.
        val limit = maxOf(ref.white, plain.white) * 1.2f + WHITE_ROOM
        repeat(6) { if (render(ev).white <= limit) return ev; ev *= 0.85f }
        return ev
    }
}
