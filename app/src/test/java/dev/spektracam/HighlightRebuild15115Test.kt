package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.5.115: blown highlights rebuilt from the unclipped channels and the colour around them ([HighlightRebuild]). */
class HighlightRebuild15115Test {
    private val colors = intArrayOf(0, 1, 1, 2)   // RGGB

    /** A warm lamp: colour (1, 0.6, 0.3), brightness rising to 3× the clip in the middle; R clips first. */
    private fun lamp(w: Int, h: Int): Triple<FloatArray, FloatArray, ByteArray> {
        val truth = FloatArray(w * h); val cfa = FloatArray(w * h); val clip = ByteArray((w / 2) * (h / 2))
        val col = floatArrayOf(1f, 0.6f, 0.3f)
        for (y in 0 until h) for (x in 0 until w) {
            val d = kotlin.math.hypot((x - w / 2f) / (w / 2f), (y - h / 2f) / (h / 2f))
            val b = 3f * kotlin.math.exp(-d * d * 3f).toFloat()
            val pos = (y and 1) * 2 + (x and 1)
            val v = b * col[colors[pos]]
            truth[y * w + x] = v
            cfa[y * w + x] = minOf(v, 1f)
            if (v >= HighlightRebuild.CLIP_T) { val q = (y / 2) * (w / 2) + x / 2; clip[q] = (clip[q].toInt() or (1 shl pos)).toByte() }
        }
        return Triple(truth, cfa, clip)
    }

    @Test fun redRebuiltWithTheLampsColour() = runBlocking {
        val w = 128; val h = 128
        val (truth, cfa, clip) = lamp(w, h)
        val n = HighlightRebuild.run(cfa, w, h, colors, clip, { _, _, _ -> 1f }, 1f)
        assertTrue("quads rebuilt $n", n > 0)
        // A quad where only R clipped (G, B fine): R comes back close to the truth, not stuck at the clip.
        var checked = 0
        for (qy in 0 until h / 2) for (qx in 0 until w / 2) {
            val i = (qy * 2) * w + qx * 2
            if (clip[qy * (w / 2) + qx].toInt() == 1 && truth[i + w + 1] < 0.95f) {
                val ratio = cfa[i] / truth[i]
                assertTrue("R at ($qx,$qy) ${cfa[i]} vs ${truth[i]}", ratio in 0.85f..1.15f)
                checked++
            }
        }
        assertTrue("checked $checked", checked > 20)
    }

    @Test fun nothingClippedNothingChanged() = runBlocking {
        val w = 32; val h = 32
        val cfa = FloatArray(w * h) { 0.4f }
        val copy = cfa.copyOf()
        assertEquals(0, HighlightRebuild.run(cfa, w, h, colors, ByteArray(16 * 16), { _, _, _ -> 1f }, 1f))
        assertTrue(cfa.contentEquals(copy))
    }

    @Test fun fullyBlownStaysNeutralAndAtLeastTheClip() = runBlocking {
        val w = 64; val h = 64
        val cfa = FloatArray(w * h) { 1f }
        val clip = ByteArray(32 * 32) { 15 }
        HighlightRebuild.run(cfa, w, h, colors, clip, { _, _, _ -> 1f }, 1f)
        val r = cfa[0]; val g = cfa[1]; val b = cfa[w + 1]
        assertEquals(r, g, 1e-4f); assertEquals(g, b, 1e-4f)
        assertTrue(r >= 1f && r <= HighlightRebuild.MAX_OVER)
    }
}
