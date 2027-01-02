package dev.spektracam

import kotlin.math.sqrt

/**
 * 1.5.209 (Tom's video battery test: 15 of 24 frames a second in a 4K clip): a clip and the live picture come from one
 * drawing of the film, so when that takes longer than a frame lasts, the clip loses frames. This watches the frames as they
 * come and makes the film's drawing smaller ([scale] of the camera's picture) until all of them fit; the clip keeps its
 * size. If a smaller drawing doesn't help, the film wasn't what held it up, and it goes back to full size. GL thread only.
 */
class VideoLoad(private val fps: Int, start: Float = 1f) {
    var scale = start; private set
    /** Frames drawn, and frames the camera should have given in between but didn't. */
    var frames = 0; private set
    var lost = 0; private set
    private var last = -1L
    private var skip = WARM_UP
    private var from = -1L; private var n = 0
    private var behind = 0
    private var rateBefore = 0.0
    private var gaveUp = false

    /** A frame taken at [ts] (ns) is being drawn; [exposureNs] is its exposure: a long one makes frames rare by itself. True: [scale] changed. */
    fun frame(ts: Long, exposureNs: Long): Boolean {
        if (ts == last) return false  // the same frame drawn again
        val gap = ts - last
        if (last in 0 until ts) {
            val every = 1e9 / fps
            if (exposureNs <= every * 1.05) lost += (Math.round(gap / every).toInt() - 1).coerceIn(0, fps)
            else { from = -1L; behind = 0 }
        }
        last = ts; frames++
        if (gaveUp) return false
        if (skip > 0) { skip--; from = -1L; return false }
        if (from < 0 || ts <= from) { from = ts; n = 0; return false }
        n++
        if (ts - from < WINDOW_NS) return false
        val rate = n * 1e9 / (ts - from)
        from = ts; n = 0
        if (rate >= fps * ENOUGH) { behind = 0; return false }
        if (++behind < 2) return false
        behind = 0
        if (rateBefore > 0 && rate < rateBefore * 1.05) { gaveUp = true; val was = scale; scale = 1f; return was != 1f }
        val next = STEPS.firstOrNull { it < scale - 0.01f && it <= scale * sqrt(rate / fps).toFloat() + 0.01f } ?: STEPS.last()
        if (next >= scale) { gaveUp = true; return false }
        rateBefore = rate; scale = next; skip = 3
        return true
    }

    /** Two seconds: a shorter clip says nothing. */
    val fpsWorth get() = fps * 2

    /** What to begin the next clip like this one with. */
    fun keep(): Float = if (gaveUp && scale == 1f) 1f else scale

    companion object {
        val STEPS = listOf(1f, 0.85f, 0.75f, 0.67f, 0.6f, 0.5f)
        private const val WARM_UP = 6
        private const val WINDOW_NS = 400_000_000L
        /** Of the clip's frames; one late frame in a window isn't falling behind. */
        private const val ENOUGH = 0.9
    }
}
