package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** 1.5.86/1.5.88: film grain backs off above the look's film speed; hot photosites trimmed before demosaic; stronger coarse colour denoise at high ISO. */
class HighIso1586Test {
    @Test fun grainFollowsIsoFromTheFilmsSpeed() {
        // 1.5.88: full grain up to the look's film speed, then ¼ three stops above it.
        assertEquals(1f, Look.isoGrain(100f, 400f), 0f)
        assertEquals(1f, Look.isoGrain(400f, 400f), 0f)
        assertEquals(0.75f, Look.isoGrain(800f, 400f), 1e-4f)
        assertEquals(Look.GRAIN_ISO_MIN, Look.isoGrain(3200f, 400f), 1e-6f)
        assertEquals(Look.GRAIN_ISO_MIN, Look.isoGrain(6400f, 400f), 1e-6f)
        // Vision3 50D is cut back from ISO 50; Portra 800 push 2 keeps full grain to 3200.
        assertEquals(0.5f, Look.isoGrain(200f, 50f), 1e-4f)
        assertEquals(1f, Look.isoGrain(3200f, 3200f), 0f)
        // Tom's example: a 400 film at ISO 1700 keeps about half its grain; Auto shows it in % of the look's own.
        assertEquals(48, Look.grainPercent(100, 1700f, 400f))
        assertEquals(24, Look.grainPercent(50, 1700f, 400f))
        assertEquals(listOf(0, 25, 50, 75, 100), Look.GRAIN_STEPS)
        Look.grainAuto = false
        try { assertEquals(1f, Look.isoGrain(6400f, 400f), 0f); assertEquals(75, Look.grainPercent(75, 6400f, 400f)) } finally { Look.grainAuto = true }
    }

    @Test fun looksCarryTheirFilmSpeed() {
        val r = Recipe(base = "vision50d")
        assertEquals(50f, r.toLook(0f).filmIso, 0f)
        assertEquals(200f, Recipe(base = "vision50d", push = 2).toLook(0f).filmIso, 1e-3f)
        assertEquals(800f, Recipe(base = "portra800").toLook(0f).filmIso, 0f)
        assertEquals(Look.DEFAULT_FILM_ISO, stockIso("neutral"), 0f)
        assertTrue(STOCKS.all { it.iso in 25..3200 })
    }

    private fun noisyGrey(w: Int, h: Int, level: Float, sigma: Float, seed: Long): FloatArray {
        val r = Random(seed); return FloatArray(w * h) { level + sigma * r.nextGaussian().toFloat() }
    }

    @Test fun hotSiteTrimmed() = runBlocking {
        val w = 64; val h = 64
        val cfa = noisyGrey(w, h, 0.05f, 0.004f, 1)
        val i = 30 * w + 31
        cfa[i] = 0.6f
        val n = RawDeveloper.suppressHotPixels(cfa, w, h)
        assertTrue("hot site left at ${cfa[i]}", cfa[i] < 0.08f)
        assertTrue("noise trimmed too: $n", n in 1..3)
    }

    @Test fun glintKept() = runBlocking {
        val w = 64; val h = 64
        val cfa = noisyGrey(w, h, 0.05f, 0.004f, 2)
        // A point of light: one site plus some of it on the four touching sites (the lens's spread).
        val c = 30 * w + 31
        cfa[c] = 0.9f; cfa[c - 1] = 0.5f; cfa[c + 1] = 0.5f; cfa[c - w] = 0.5f; cfa[c + w] = 0.5f
        RawDeveloper.suppressHotPixels(cfa, w, h)
        assertEquals(0.9f, cfa[c], 0f)
    }

    @Test fun plainNoiseBarelyTouched() = runBlocking {
        val w = 512; val h = 512
        // High-ISO shadow: little light, lots of noise.
        val cfa = noisyGrey(w, h, 0.01f, 0.004f, 3)
        val n = RawDeveloper.suppressHotPixels(cfa, w, h)
        assertTrue("trimmed $n of ${w * h}", n < w * h / 2000)
    }

    @Test fun coarseColourDenoiseGrowsWithIso() {
        assertEquals(1f, ChromaDenoise.boostAt(800f, 4), 0f)
        assertEquals(1f, ChromaDenoise.boostAt(100f, 0), 0f)
        for (j in 0 until ChromaDenoise.LEVELS) assertEquals(ChromaDenoise.BOOST_HI[j], ChromaDenoise.boostAt(6400f, j), 1e-6f)
        assertTrue(ChromaDenoise.boostAt(3200f, 4) > ChromaDenoise.boostAt(3200f, 0))
        val cal = arrayOf(FloatArray(5) { 1f }, FloatArray(5) { 2f })
        val b = ChromaDenoise.boostForIso(cal, 3200f)
        assertEquals(2f * ChromaDenoise.BOOST_HI[3], b[1][3], 1e-6f)
    }
}
