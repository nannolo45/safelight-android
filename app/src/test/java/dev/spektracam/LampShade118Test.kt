package dev.spektracam

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ln

/** 1.3.18: Tom's pendant lamp (8 Dec): the paper shade (~8 % of the frame) clipped flat; stock kept its ribs. */
class LampShade118Test {
    private fun stops(a: Float, b: Float) = ln(a / b) / ln(2f)

    private fun scene(): FloatArray {
        val n = 3072
        // Room at 0.06 (camera-linear, R=G=B), the shade at the camera's clip (1.0) on 8 % of it.
        return FloatArray(n * 3) { i -> if (i / 3 < n * 0.92f) 0.06f else 1f }
    }

    @Test fun clippedShadeTurnsTheSensorDown() {
        val rgb = scene(); val n = rgb.size / 3
        // As 1.3.17 metered it: clipped samples read 1.0 and passed the cap.
        val ev = 6.2f   // ISO 256, 1/60 s, f/1.8 (Tom's screenshot)
        val blind = AutoExposure.gainFromRgb(rgb, n, sceneEv = ev, clipAt = Float.POSITIVE_INFINITY)
        val seen = AutoExposure.gainFromRgb(rgb, n, sceneEv = ev)
        assertTrue("clip-aware ${stops(seen, blind)} st", stops(seen, blind) <= 0.001f)   // 1.5.115: both now meet the 1.5-stop pull limit
        // The sensor goes down (gain under 1), so the shade's ribs and texture come back under the camera's white.
        assertTrue("gain $seen blind $blind", seen < 0.9f)
    }

    @Test fun clippedWhiteKeepsNoWbTint() {
        // Tungsten correction: blue gain well over red. A clipped white must not come out cyan.
        val wb = floatArrayOf(0.8f, 1f, 1.35f)
        val nr = 0.2126f * wb[0] + 0.7152f * wb[1] + 0.0722f * wb[2]
        fun tinted(m: Float): FloatArray {
            val t = ((m - 0.9f) / 0.1f).coerceIn(0f, 1f); val cw = t * t * (3f - 2f * t)
            return FloatArray(3) { wb[it] + (nr - wb[it]) * cw }
        }
        val clipped = tinted(1f)
        assertTrue(clipped[0] == clipped[2])
        val mid = tinted(0.5f)
        assertTrue(mid[2] > mid[0])
    }
}

/** 1.4.1: Tom's bedside lamp at ISO 3317 still burnt out; and the preview's colour swung while panning. */
class LampAndWb141Test {
    private fun stops(a: Float, b: Float) = ln(a / b) / ln(2f)

    @Test fun smallClippedLampInADarkRoomIsTakenDownUpToThreeStops() {
        val n = 3072
        // Room at 0.01, a lamp (1.5 % of the frame) clipped at the camera's white.
        val rgb = FloatArray(n * 3) { i -> if (i / 3 < n * 0.985f) 0.01f else 1f }
        val ev = 1.5f
        val g = AutoExposure.gainFromRgb(rgb, n, sceneEv = ev)
        val free = AutoExposure.gainFromRgb(rgb, n, sceneEv = ev, clipAt = Float.POSITIVE_INFINITY).let { it }
        AutoExposure.protectHighlights = false
        val open = try { AutoExposure.gainFromRgb(rgb, n, sceneEv = ev) } finally { AutoExposure.protectHighlights = true }
        assertTrue("gain $g open $open", stops(g, open) <= -1f)   // 1.5.115: at most 1.5 stops now (was 3)
        assertTrue("${stops(g, free)}", stops(g, free) <= 0f)
    }

    @Test fun darkFrameFloorDoesNotTint() {
        val n = 3072; val r = java.util.Random(5)
        val rgb = FloatArray(n * 3) { r.nextFloat() * 0.01f * (if (it % 3 == 1) 0.5f else 1f) }
        val f = AutoExposure.blackFloor(rgb, n, 16f)
        assertTrue(f[0] == f[1] && f[1] == f[2])
    }

    @Test fun whiteBalanceSettlesSlowly() {
        // From 0 to a full correction takes many meters (≈ 2.5 s at 7.5 a second), never a jump.
        var w = 0f; var steps = 0
        while (kotlin.math.abs(1f - w) > 0.1f && steps < 1000) { w += ((1f - w) * AutoWb.SMOOTH).coerceIn(-AutoWb.MAX_STEP, AutoWb.MAX_STEP); steps++ }
        assertTrue("steps $steps", steps in 15..80)
    }
}
