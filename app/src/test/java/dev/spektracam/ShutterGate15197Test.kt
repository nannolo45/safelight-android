package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.5.197 (Tom: "If I frame something and press the shutter it should take the photo, always"). */
class ShutterGate15197Test {
    @Test fun aSecondPressDuringAShortExposureIsTaken() {
        assertTrue(ShutterGate.canTake(capturing = true, plain = true, lit = false, waitMs = 33))
        assertFalse("not beside a flash", ShutterGate.canTake(true, plain = true, lit = true, waitMs = 0))
        assertFalse("not within a merge", ShutterGate.canTake(true, plain = false, lit = false, waitMs = 0))
    }
    @Test fun aPhotoThatWouldComeLateIsNotTaken() {
        assertFalse(ShutterGate.canTake(true, plain = true, lit = false, waitMs = ShutterGate.MAX_LATE_MS + 1))
        assertFalse(ShutterGate.canTake(false, plain = true, lit = false, waitMs = ShutterGate.UNKNOWN))
    }
    @Test fun exposuresAddUp() {
        val one = ShutterGate.freeAt(0, 1000, 200_000_000L); assertEquals(1200, one)
        assertEquals(1400, ShutterGate.freeAt(one, 1050, 200_000_000L))
        assertEquals(5100, ShutterGate.freeAt(one, 5000, null))
    }
}
