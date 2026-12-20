package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DeveloperTest {
    private val lut = javaClass.classLoader!!.getResourceAsStream("portra400.cube").use { Lut.parseCube(it) }
    private val ref = javaClass.classLoader!!.getResourceAsStream("ref.txt").bufferedReader().readLines()
        .filter { it.startsWith("P ") }.map { it.split(" ").drop(1) }

    private fun px(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    @Test fun neutralLookMatchesReference() = runBlocking {
        for (evStr in listOf("-1.0000", "0.0000", "1.0000")) {
            val rows = ref.filter { it[0] == evStr }
            val pixels = IntArray(rows.size) { i -> px(rows[i][1].toInt(), rows[i][2].toInt(), rows[i][3].toInt()) }
            val look = Look(ev = evStr.toFloat(), warm = 0f, tint = 0f, strength = 1f, grain = 0f, halation = 0f)
            Developer.processPixels(pixels, pixels.size, 1, lut, look, seed = 1)
            // The input is decoded with a full-step TPDF dither (Developer.DITHER_IN = 1, since 1.3.0), so a single pixel can
            // land 2 code values from the undithered reference (seen at -1 EV). Allow that per pixel, but require the
            // average error to stay small so a real shift in the pipeline still fails.
            var maxDiff = 0
            var sumDiff = 0L
            rows.forEachIndexed { i, r ->
                val p = pixels[i]
                val got = intArrayOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF)
                for (c in 0..2) {
                    val exp = Math.round(r[4 + c].toFloat().coerceIn(0f, 1f) * 255f)
                    val d = abs(got[c] - exp)
                    maxDiff = maxOf(maxDiff, d)
                    sumDiff += d
                }
            }
            val meanDiff = sumDiff.toDouble() / (rows.size * 3)
            println("ev $evStr: max diff $maxDiff, mean diff ${"%.3f".format(meanDiff)} code values (${rows.size} pixels)")
            assertTrue("ev $evStr: max diff $maxDiff code values", maxDiff <= 2)
            assertTrue("ev $evStr: mean diff $meanDiff code values", meanDiff <= 0.6)
        }
    }

    @Test fun zeroStrengthIsIdentity() = runBlocking {
        val pixels = IntArray(64 * 48) { i -> px((i * 7) and 255, (i * 13) and 255, (i * 29) and 255) }
        val orig = pixels.copyOf()
        Developer.processPixels(pixels, 64, 48, lut, Look(strength = 0f, grain = 0.5f, halation = 0.5f, warm = 0.4f), seed = 3)
        assertArrayEquals(orig, pixels)
    }

    @Test fun wbGainsNeutralAndLuminancePreserving() {
        val g0 = Look().wbGains()
        for (c in 0..2) assertEquals(1f, g0[c], 1e-6f)
        val g = Look(warm = 0.7f, tint = -0.4f).wbGains()
        assertEquals(1f, 0.2126f * g[0] + 0.7152f * g[1] + 0.0722f * g[2], 1e-5f)
        assertTrue(g[0] > 1f && g[2] < 1f)
    }

    @Test fun grainIsZeroMeanAndBounded() = runBlocking {
        val w = 400; val h = 300
        val grey = px(118, 118, 118)
        val a = IntArray(w * h) { grey }
        val b = IntArray(w * h) { grey }
        Developer.processPixels(a, w, h, lut, Look(grain = 0f, halation = 0f), seed = 5)
        Developer.processPixels(b, w, h, lut, Look(grain = 1f, halation = 0f), seed = 5)
        var sum = 0.0; var maxAbs = 0
        for (i in a.indices) {
            val d = ((b[i] shr 8) and 0xFF) - ((a[i] shr 8) and 0xFF)
            sum += d; maxAbs = maxOf(maxAbs, abs(d))
        }
        val mean = sum / a.size
        assertTrue("grain mean $mean", abs(mean) < 0.5)
        assertTrue("grain max $maxAbs", maxAbs in 3..40)
    }

    @Test fun halationOnlyAffectsAroundHighlights() = runBlocking {
        val w = 300; val h = 200
        val img = IntArray(w * h) { px(40, 40, 40) }
        for (y in 90 until 110) for (x in 140 until 160) img[y * w + x] = px(255, 255, 255)
        val base = img.copyOf(); val hal = img.copyOf()
        Developer.processPixels(base, w, h, lut, Look(grain = 0f, halation = 0f), seed = 1)
        Developer.processPixels(hal, w, h, lut, Look(grain = 0f, halation = 1f), seed = 1)
        val near = 100 * w + 165; val far = 10 * w + 10
        val dNearR = ((hal[near] shr 16) and 0xFF) - ((base[near] shr 16) and 0xFF)
        val dNearB = (hal[near] and 0xFF) - (base[near] and 0xFF)
        assertTrue("red glow near highlight: $dNearR", dNearR > 3)
        assertTrue("glow is warm: r $dNearR > b $dNearB", dNearR > dNearB)
        assertEquals(base[far], hal[far])
    }

    @Test fun labels() {
        assertEquals("±0", Look.evLabel(0f))
        assertEquals("+⅓", Look.evLabel(1f / 3))
        assertEquals("−1⅔", Look.evLabel(-5f / 3))
        assertEquals("±0", Look.kelvinLabel(0f)); assertEquals("+30", Look.kelvinLabel(0.3f))
        assertEquals("M20", Look.tintLabel(0.2f))
    }
}
