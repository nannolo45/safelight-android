package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/** 1.5.191: redeveloped photos as bright as the original (BrightnessMatch). */
class BrightnessMatch15191Test {
    private val W = 120; private val H = 90
    /** A scene from deep shadow to light through a film-like curve of contrast [g], at [ev]. */
    private fun shot(ev: Float, g: Float, lamp: Float = 0f): BrightnessMatch.Tones {
        val px = IntArray(W * H) { i ->
            val x = (i % W) / W.toFloat()
            var s = 0.18f * 2f.pow(-4f + 6f * x + ev)
            if (x in 0.5f..0.5f + lamp) s = 0.75f * 2f.pow(ev)
            val v = (s / 0.18f).pow(g).let { it / (it + 4f) }
            val c = LookAudit144Test.enc(v)
            (0xFF shl 24) or (c shl 16) or (c shl 8) or c
        }
        return BrightnessMatch.tones(px, W, H)
    }

    @Test fun findsTheExposureOfTheShot() = runBlocking {
        for (ev in listOf(-1.7f, -0.67f, 0f, 0.33f, 1f, 2f)) {
            val got = BrightnessMatch.solve(shot(ev, 1.2f)) { shot(it, 1.2f) }
            assertEquals(ev, got!!, 0.06f)
        }
    }

    @Test fun anotherLookGetsTheSameMidTones() = runBlocking {
        val ref = shot(0.5f, 1.2f)
        val ev = BrightnessMatch.solve(ref) { shot(it, 1.8f) }!!
        assertTrue(kotlin.math.abs(BrightnessMatch.difference(ref, shot(ev, 1.8f))) < 0.05f)
    }

    @Test fun givesUpWhenThereIsNothingToCompare() = runBlocking {
        val black = BrightnessMatch.tones(IntArray(W * H) { 0xFF000000.toInt() }, W, H)
        assertNull(BrightnessMatch.solve(black) { shot(it, 1.2f) })
        assertNull("more than 3 stops off", BrightnessMatch.solve(shot(4.5f, 1.2f)) { shot(it - 3f, 1.2f) })
    }

    @Test fun liftingDoesNotBurnHighlights() = runBlocking {
        fun out(ev: Float): BrightnessMatch.Tones { val t = shot(ev, 1.2f); return BrightnessMatch.Tones(t.ranks, if (ev > 0.8f) 0.2f else 0f) }
        val ev = BrightnessMatch.solve(shot(1.5f, 1.2f)) { out(it) }!!
        assertTrue("$ev", ev in 0.4f..0.8f)
    }
}
