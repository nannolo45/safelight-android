package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ln

/** 1.4.2: one white balance loop (PhotoWb) instead of the phone's AWB plus AutoWb; no colour in noise-only darks. */
class OwnWb142Test {
    /** A camera whose picture's cast follows the gains: ab = ln(R/B) of a grey under light [light] (ln R/B of the raw grey). */
    private fun cast(wb: PhotoWb, lightAb: Float, lightGm: Float): Pair<Float, Float> {
        val ab = lightAb + ln(wb.gains[0]) - ln(wb.gains[2])
        val gm = lightGm - (ln(wb.gains[0]) + ln(wb.gains[2])) / 2f
        return ab to gm
    }

    @Test fun convergesSlowlyToNeutralWithoutJumps() {
        val wb = PhotoWb(floatArrayOf(1.5f, 1f, 1.5f)).also { it.keepWarm = 0f }
        var steps = 0; var last = wb.gains.copyOf()
        repeat(200) {
            val (ab, gm) = cast(wb, 0.6f, 0.2f)
            wb.step(ab, gm, 6500f); steps++
            for (c in listOf(0, 2)) assertTrue(abs(ln(wb.gains[c] / last[c])) <= PhotoWb.FAST_STEP * 1.6f)
            last = wb.gains.copyOf()
        }
        val (ab, gm) = cast(wb, 0.6f, 0.2f)
        assertEquals(0f, ab, 0.05f); assertEquals(0f, gm, 0.05f)
    }

    @Test fun tungstenKeepsSomeWarmthDaylightNone() {
        val wb = PhotoWb(floatArrayOf(1f, 1f, 1f))
        repeat(400) { val (ab, gm) = cast(wb, -0.8f, 0f); wb.step(ab, gm, 2700f) }
        assertTrue("warm kept ${cast(wb, -0.8f, 0f).first}", cast(wb, -0.8f, 0f).first in 0.2f..0.32f)
        val wb2 = PhotoWb(floatArrayOf(1f, 1f, 1f))
        repeat(400) { val (ab, gm) = cast(wb2, 0.3f, 0f); wb2.step(ab, gm, 6500f) }
        assertEquals(0f, cast(wb2, 0.3f, 0f).first, 0.04f)
    }

    @Test fun darkFramesDontMoveIt() {
        val wb = PhotoWb(floatArrayOf(2f, 1f, 1.5f))
        assertFalse(wb.step(Float.NaN, Float.NaN, 3000f))
        assertEquals(2f, wb.gains[0]); assertEquals(1.5f, wb.gains[2])
    }

    @Test fun noColourInNoiseOnlyDarks() {
        val t = Look.darkChromaT(6400)
        assertEquals(0f, Look.darkChroma(0.004f, t), 1e-6f)
        assertEquals(1f, Look.darkChroma(0.03f, t), 1e-6f)
        assertEquals(1f, Look.darkChroma(0.001f, Look.darkChromaT(0)), 0f)
        // At ISO 400 only the very lowest codes lose colour.
        assertEquals(1f, Look.darkChroma(0.002f, Look.darkChromaT(400)), 1e-6f)
    }

    @Test fun greenMagentaCastReadsTheRightWay() {
        val n = 500
        val magenta = FloatArray(n * 3) { i -> (1f + (i / 3) % 10 * 0.05f) * when (i % 3) { 1 -> 0.15f; else -> 0.2f } }
        assertTrue(AutoWb.castGm(magenta, n) < -0.2f)
        val green = FloatArray(n * 3) { i -> (1f + (i / 3) % 10 * 0.05f) * when (i % 3) { 1 -> 0.25f; else -> 0.2f } }
        assertTrue(AutoWb.castGm(green, n) > 0.15f)
    }
}

/** 1.4.3: our own preview noise reduction; push/pull on Double-X. */
class Nr143Test {
    @Test fun noiseReductionGrowsWithIso() {
        assertEquals(0f, FilmRenderer.nrSigmaFor(0), 0f)
        assertEquals(0.004f, FilmRenderer.nrSigmaFor(100), 1e-6f)
        assertEquals(0.032f, FilmRenderer.nrSigmaFor(6400), 1e-5f)
    }

    @Test fun doubleXPushRaisesContrast() {
        val lut = java.io.File("src/main/assets/" + Luts.assetPath("doublex", false, Luts.FINISH_SCAN)).inputStream().use { Lut.parseBin(it) }
        fun spread(push: Float): Float {
            val p = LookProcessor(lut, Look(push = push, grain = 0f, halation = 0f), 1, 4, 4, null, false)
            val f = FloatArray(3)
            val lo = p.shade(0.18f / 4f, 0.18f / 4f, 0.18f / 4f, 0.05f, 0.05f, 0.05f, 0, 0, f)
            val hi = p.shade(0.18f * 2f, 0.18f * 2f, 0.18f * 2f, 0.3f, 0.3f, 0.3f, 0, 0, f)
            return (((hi shr 8) and 255) - ((lo shr 8) and 255)).toFloat()
        }
        assertTrue("push ${spread(2f)} vs ${spread(0f)}", spread(2f) > spread(0f) + 8f)
        assertTrue("pull ${spread(-1f)} vs ${spread(0f)}", spread(-1f) < spread(0f) - 4f)
    }
}
