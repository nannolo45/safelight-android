package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.sqrt

/** 1.1.9: wavelet brightness denoise. */
class LumaDenoise119Test {
    private fun std(a: FloatArray, idx: List<Int>): Double {
        val m = idx.sumOf { a[it].toDouble() } / idx.size
        return sqrt(idx.sumOf { (a[it] - m) * (a[it] - m).toDouble() } / idx.size)
    }

    @Test fun flatNoiseDropsMeanStays() {
        val w = 200; val h = 200; val r = Random(1)
        val sigma = 0.01f
        val y = FloatArray(w * h) { 0.1f + sigma * r.nextGaussian().toFloat() }
        val before = y.copyOf()
        LumaDenoise.denoiseTile(y, FloatArray(w * h) { sigma }, w, h, 1f)
        val inner = (70 until 130).flatMap { yy -> (70 until 130).map { yy * w + it } }
        val a = std(before, inner); val b = std(y, inner)
        // 1.5.13: lighter, with 30 % of the noise put back (KEEP): ÷2.5 instead of ÷3.
        assertTrue("noise $a → $b", b < a / 2.5)
        assertEquals(inner.sumOf { before[it].toDouble() } / inner.size, inner.sumOf { y[it].toDouble() } / inner.size, 0.001)
    }

    @Test fun edgesSurvive() {
        // A step of 10 noise std: still a step of nearly full height two pixels either side.
        val w = 128; val h = 64; val r = Random(2)
        val sigma = 0.005f
        val y = FloatArray(w * h) { i -> (if (i % w < 64) 0.05f else 0.10f) + sigma * r.nextGaussian().toFloat() }
        LumaDenoise.denoiseTile(y, FloatArray(w * h) { sigma }, w, h, 1f)
        var lo = 0.0; var hi = 0.0
        for (yy in 10 until 54) { lo += y[yy * w + 61]; hi += y[yy * w + 66] }
        val step = (hi - lo) / 44
        assertTrue("step $step", step > 0.045)
    }

    @Test fun strengthZeroLeavesItAlone() {
        val y = FloatArray(100) { it * 0.01f }
        val c = y.copyOf()
        LumaDenoise.denoiseTile(y, FloatArray(100) { 0.1f }, 10, 10, 0f)
        assertTrue(y.contentEquals(c))
    }

    @Test fun tilesJoinSeamlessly() = runBlocking {
        // A smooth ramp with noise across several tiles: no jump at the tile borders.
        val w = 1100; val h = 600; val r = Random(3)
        val src = FloatArray(w * h) { i -> 0.02f + 0.08f * (i % w) / w + 0.004f * r.nextGaussian().toFloat() }
        val res = LumaDenoise.run(w, h, 1f, { x, y -> src[y * w + x] }, sigmaAt = { _, _, _ -> 0.004f })
        for (x in listOf(511, 1023)) {
            var d = 0.0
            for (y in 100 until 500) d += res[y * w + x + 1] - res[y * w + x]
            assertEquals(0.08 / w, d / 400, 0.0005)
        }
    }
}
