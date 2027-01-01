package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/** 1.5.196 (Tom: a flash with no pre-flash after the scene changed; a completely yellow flash photo). */
class FlashReuse15196Test {
    private fun yaw(deg: Double): FloatArray { val h = Math.toRadians(deg) / 2; return floatArrayOf(0f, 0f, sin(h).toFloat(), cos(h).toFloat()) }

    @Test fun aimAngle() {
        assertEquals(0f, Aim.degrees(yaw(30.0), yaw(30.0)), 0.5f)
        assertEquals(40f, Aim.degrees(yaw(10.0), yaw(50.0)), 0.5f)
    }

    @Test fun turningAwayOrANewRoomLightDropsTheReading() {
        val room = floatArrayOf(0.5f, 1f, 0.8f)
        assertTrue(FlashWb.sameView(5f, room, room))
        assertTrue("no sensor, same light", FlashWb.sameView(null, room, floatArrayOf(0.52f, 1f, 0.78f)))
        assertFalse("turned away", FlashWb.sameView(40f, room, room))
        assertFalse("other light", FlashWb.sameView(2f, room, floatArrayOf(0.6f, 1f, 0.6f)))
    }

    @Test fun oneOddMeasurementDoesNotMoveTheLearnedLed() {
        val learned = floatArrayOf(0.55f, 1f, 0.6f)
        val blueWall = floatArrayOf(0.4f, 1f, 0.9f)
        assertTrue("first ones always count", FlashWb.plausible(learned, 1, blueWall))
        assertFalse(FlashWb.plausible(learned, 5, blueWall))
        assertTrue(FlashWb.plausible(learned, 5, floatArrayOf(0.57f, 1f, 0.58f)))
    }
}
