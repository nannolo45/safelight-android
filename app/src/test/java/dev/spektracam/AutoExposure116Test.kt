package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ln
import kotlin.math.pow

/** 1.1.6: auto exposure that doesn't burn out dark rooms. */
class AutoExposure116Test {
    private fun stops(a: Float, b: Float) = (ln(a / b) / ln(2f))

    /** Deterministic bell-shaped spread of log-luminance around [mid] with [sigma] stops. */
    private fun spread(mid: Float, sigma: Float, n: Int = 3072): FloatArray {
        var seed = 12345L
        fun rnd(): Float { seed = (seed * 6364136223846793005L + 1442695040888963407L); return ((seed ushr 33) % 100000) / 100000f }
        return FloatArray(n) { val z = (rnd() + rnd() + rnd() + rnd() - 2f) * 1.732f; mid * 2f.pow(z * sigma) }
    }

    @Test fun evenSceneUnchanged() {
        assertEquals(0.18f / 0.05f, AutoExposure.gainFromLums(FloatArray(3072) { 0.05f }), 1e-3f)
        // A wide scene (1.2 stops of spread, its brightest 0.5 % ~3 stops over the average): 1.3.18 holds that top
        // under the camera's clip (HI995 0.85, was 1.3), so it sits ~⅔ stop under the plain log-average.
        val l = spread(0.03f, 1.2f)
        val geo = Math.exp(l.map { ln(it.toDouble()) }.average()).toFloat()
        assertEquals(-0.66f, stops(AutoExposure.gainFromLums(l), 0.18f / geo), 0.05f)
        // A narrower one is still the plain log-average.
        val l2 = spread(0.03f, 0.8f)
        val geo2 = Math.exp(l2.map { ln(it.toDouble()) }.average()).toFloat()
        assertEquals(0f, stops(AutoExposure.gainFromLums(l2), 0.18f / geo2), 0.05f)
        // Manual exposure still scales it.
        assertEquals(1f, stops(AutoExposure.gainFromLums(l, l.size, 2f), AutoExposure.gainFromLums(l)), 1e-3f)
    }

    @Test fun darkRoomWithLitShelves() {
        // A third of the frame near black (sofa, dark clothes), half in dim light, a fifth lit 4 stops brighter.
        val n = 3000
        val l = FloatArray(n) { i -> when { i < n * 0.3 -> 0.0002f; i < n * 0.8 -> 0.02f; else -> 0.32f } }
        val g = AutoExposure.gainFromLums(l)
        // The plain log-average (dark floor 6 stops under the median) would have asked for:
        val old = 0.18f / Math.exp(l.map { ln(maxOf(it, 0.02f / 64f).toDouble()) }.average()).toFloat()
        assertTrue("old ${old}", old * 0.32f > 4f)                      // lit part 4.5 stops over grey: burnt
        assertTrue("taken back by at least 1.5 stops, was ${stops(old, g)}", stops(old, g) >= 1.5f)
        assertTrue("lit part ${g * 0.32f}", g * 0.32f < 1.7f)           // now inside the film's shoulder
        assertTrue("dim part ${g * 0.02f}", g * 0.02f > 0.045f)         // and the room isn't sunk: within 2 stops of grey
    }

    @Test fun sameAtAnyScale() {
        // RAW data sits stops under the preview's scale: the same scene 3 stops darker gets exactly 8× the gain.
        val n = 3000
        val l = FloatArray(n) { i -> when { i < n * 0.3 -> 0.0016f; i < n * 0.8 -> 0.16f; else -> 2.5f } }
        val d = FloatArray(n) { l[it] / 8 }
        assertEquals(8 * AutoExposure.gainFromLums(l), AutoExposure.gainFromLums(d), 1e-3f)
    }

    @Test fun sceneBrightness() {
        // The user's dim-room shot: f/1.8, 1/100 s, ISO 1934 → about EV 4.
        assertEquals(4.07f, AutoExposure.sceneEv(10_000_000L, 1934, 1.8f), 0.05f)
        assertEquals(13.34f, AutoExposure.sceneEv(1_000_000_000L / 3200, 100, 1.8f), 0.05f)   // sunny day at f/1.8
        assertTrue(AutoExposure.sceneEv(0L, 100, 1.8f).isNaN())
    }

    @Test fun dimScenesStayDim() {
        val l = FloatArray(3000) { 0.03f }
        val base = AutoExposure.gainFromLums(l)
        assertEquals(base, AutoExposure.gainFromLums(l, sceneEv = Float.NaN), 1e-5f)       // unknown: as before
        assertEquals(base, AutoExposure.gainFromLums(l, sceneEv = 12f), 1e-5f)             // daylight: as before
        assertEquals(-0.3f, stops(AutoExposure.gainFromLums(l, sceneEv = 4f), base), 0.01f) // living room: 0.3 stops under (1.5.118 halfway; 0.6 in 1.5.19)
        assertEquals(-1.3f, stops(AutoExposure.gainFromLums(l, sceneEv = -1f), base), 0.01f)  // 0.2 per EV under EV 5.5 (1.5.118; 0.4 in 1.5.19)
        assertEquals(-1.9f, stops(AutoExposure.gainFromLums(l, sceneEv = -4f), base), 0.01f)
        assertEquals(-2f, stops(AutoExposure.gainFromLums(l, sceneEv = -6f), base), 0.01f)  // never more than 2 (1.5.118; 4 before)
        AutoExposure.keepDimScenesDim = false
        try { assertEquals(base, AutoExposure.gainFromLums(l, sceneEv = 4f), 1e-5f) } finally { AutoExposure.keepDimScenesDim = true }
    }
}
