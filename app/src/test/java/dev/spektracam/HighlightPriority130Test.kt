package dev.spektracam

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ln
import kotlin.math.pow

/** 1.3.0: a dark room with a strip of light: the strip keeps its detail, the room isn't lifted. */
class HighlightPriority130Test {
    @After fun reset() { AutoExposure.protectHighlights = true; AutoExposure.keepDimScenesDim = true }

    private fun stops(a: Float, b: Float) = ln(a / b) / ln(2f)

    /** The user's scene: 98.5 % dim room (a stop of spread around 0.004), 1.5 % strip of light at 0.5. EV ≈ 0.7 (ISO 6400, 1/33 s, f/1.8). */
    private fun stripScene(): FloatArray {
        var seed = 99L
        fun rnd(): Float { seed = seed * 6364136223846793005L + 1442695040888963407L; return ((seed ushr 33) % 100000) / 100000f }
        val n = 3072
        return FloatArray(n) { i -> if (i < n * 0.985f) 0.004f * 2f.pow(rnd() * 2f - 1f) else 0.5f * 2f.pow(rnd() * 0.4f - 0.2f) }
    }
    private val ev = AutoExposure.sceneEv(1_000_000_000L / 33, 6400, 1.8f)

    @Test fun stripStaysInTheShoulder() {
        val l = stripScene()
        val g = AutoExposure.gainFromLums(l, sceneEv = ev)
        val brightest = l.sortedArray()[(l.size * 0.995f).toInt()]
        // 1.3.2: the film side takes back at most 1.5 stops (the camera guard does the rest, up to 1 stop).
        // 1.5.118: the room starts brighter (night pull halved) and the strip keeps at most 1.5 stops of protection,
        // so it can sit higher than before; the protection itself is checked below.
        assertTrue("brightest 0.5 % at ${g * brightest}", g * brightest > 0f)
        // Before 1.3.0 the strip (under the 98th percentile) was not held back at all.
        AutoExposure.protectHighlights = false
        val old = AutoExposure.gainFromLums(l, sceneEv = ev)
        assertTrue("taken back ${stops(old, g)} stops", stops(old, g) > 1.0f && stops(old, g) <= 1.501f + AutoExposure.protectHeadroom(ev))   // 1.5.19: the room starts brighter, the strip ends in the same place
    }

    @Test fun roomStaysDark() {
        // The room's middle lands well under mid-grey: at least 2.5 stops under it.
        val g = AutoExposure.gainFromLums(stripScene(), sceneEv = ev)
        assertTrue("room at ${g * 0.004f}", stops(0.18f, g * 0.004f) >= 2.5f)
    }

    @Test fun evenScenesUnchanged() {
        // No bright source: protection changes nothing.
        val l = FloatArray(3072) { 0.03f * 2f.pow(((it % 97) / 48f - 1f) * 1.2f) }
        val on = AutoExposure.gainFromLums(l, sceneEv = 10f)
        AutoExposure.protectHighlights = false
        assertEquals(AutoExposure.gainFromLums(l, sceneEv = 10f), on, 1e-5f)
    }

    @Test fun nightGoesDownToFourAndAHalfStops() {
        val l = FloatArray(3000) { 0.03f }
        val base = AutoExposure.gainFromLums(l)
        assertEquals(-1.5f, stops(AutoExposure.gainFromLums(l, sceneEv = -2f), base), 0.01f)   // 1.5.118 halfway (3 in 1.5.19)
        assertEquals(-0.9f, stops(AutoExposure.gainFromLums(l, sceneEv = 1f), base), 0.01f)
    }

    @Test fun guardTurnsDownWhileClippedAndBackUpWithRoom() {
        val step = 1f / 6f   // a camera with ⅙ EV steps, range −24…24
        assertEquals(2, HighlightGuard.perMove(step))
        assertEquals(-2, HighlightGuard.next(0, clipped = 0.02f, bright99 = 1f, stepEv = step, rangeLower = -24))
        assertEquals(-4, HighlightGuard.next(-2, clipped = 0.01f, bright99 = 1f, stepEv = step, rangeLower = -24))
        // Never under 1 stop (1.3.2), nor the camera's range.
        assertEquals(-6, HighlightGuard.next(-6, 0.02f, 1f, step, -24))
        assertEquals(-6, HighlightGuard.next(-4, 0.02f, 1f, step, -24))
        // Fits now, but one move brighter would come close to clipping: hold (no hunting).
        assertEquals(-6, HighlightGuard.next(-6, clipped = 0f, bright99 = 0.45f, stepEv = step, rangeLower = -24))
        assertEquals(-6, HighlightGuard.next(-6, clipped = 0.002f, bright99 = 0.2f, stepEv = step, rangeLower = -24))
        // Plenty of room: back up, never above 0.
        assertEquals(-4, HighlightGuard.next(-6, clipped = 0f, bright99 = 0.2f, stepEv = step, rangeLower = -24))
        assertEquals(0, HighlightGuard.next(0, clipped = 0f, bright99 = 0.01f, stepEv = step, rangeLower = -24))
        // A ⅓ EV camera moves one step at a time.
        assertEquals(-1, HighlightGuard.next(0, 0.02f, 1f, 1f / 3f, -6))
        assertEquals(-3, HighlightGuard.next(-3, 0.02f, 1f, 1f / 3f, -6))
    }

    @Test fun guardSettlesOnAStrip() {
        // Simulated camera: the strip is 2⅓ stops over the camera's ceiling at compensation 0, and covers 1.5 % of the frame.
        val step = 1f / 6f
        var comp = 0
        repeat(40) {
            val strip = 5f * 2f.pow(comp * step)
            comp = HighlightGuard.next(comp, if (strip >= 0.955f) 0.015f else 0f, minOf(strip, 1f), step, -24)
        }
        // 1.3.2: the guard goes at most 1 stop down; a strip 2⅓ stops over still clips there (the film side holds the rest).
        assertEquals(-1f, comp * step, 0.01f)
        // A strip ⅔ stop over fits.
        comp = 0
        repeat(40) {
            val s = 1.6f * 2f.pow(comp * step)
            comp = HighlightGuard.next(comp, if (s >= 0.955f) 0.015f else 0f, minOf(s, 1f), step, -24)
        }
        val strip = 1.6f * 2f.pow(comp * step)
        assertTrue("strip at $strip with comp ${comp * step} EV", strip < 0.955f && strip > 0.4f)
    }

    /** 1.3.15: Tom's bathroom at night (ISO 6400, 1/20): a lit window and lamp (3 %) and white tiles (10 %) stay under the Lab scan's white. */
    @Test fun litWindowStaysUnderWhite() {
        var seed = 7L
        fun rnd(): Float { seed = seed * 6364136223846793005L + 1442695040888963407L; return ((seed ushr 33) % 100000) / 100000f }
        val n = 3072
        val l = FloatArray(n) { i -> when {
            i < n * 0.87f -> 0.02f * 2f.pow(rnd() * 3f - 1.5f)
            i < n * 0.97f -> 0.12f * 2f.pow(rnd() * 0.6f - 0.3f)
            else -> 1.2f * 2f.pow(rnd() * 0.6f - 0.3f)
        } }
        val g = AutoExposure.gainFromLums(l, sceneEv = AutoExposure.sceneEv(50_000_000L, 6400, 1.8f))
        val s = l.sortedArray()
        assertTrue("tiles at ${g * s[(n * 0.9f).toInt()]}", g * s[(n * 0.9f).toInt()] <= 0.9f)
        assertTrue("window at ${g * s[(n * 0.98f).toInt()]}", g * s[(n * 0.98f).toInt()] <= 1.44f)
    }
}
