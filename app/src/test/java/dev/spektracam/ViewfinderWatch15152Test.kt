package dev.spektracam

import org.junit.Assert.*
import org.junit.Test

/** 1.5.152: a viewfinder without a picture starts the camera again, and a working or merely busy one is left alone. */
class ViewfinderWatch15152Test {
    @Test fun aLivePictureIsLeftAlone() {
        val w = ViewfinderWatch().apply { arm(0) }
        for (t in 1000L..60_000L step 1000L) assertFalse(w.stalled(t, t - 33, false))
    }

    @Test fun noPictureAfterComingBackStartsAgainAndThenGivesUp() {
        val w = ViewfinderWatch().apply { arm(100_000) }
        // The last frame is from before the app was left.
        val at = (101_000L..200_000L step 1000L).filter { w.stalled(it, 90_000, false) }
        assertEquals(listOf(103_000L, 109_000L, 121_000L), at)
    }

    @Test fun aFrameGivesNewTries() {
        val w = ViewfinderWatch().apply { arm(0) }
        assertTrue(w.stalled(3000, 0, false))
        assertFalse(w.stalled(4000, 3900, false))
        assertTrue(w.stalled(6900, 3900, false))
    }

    @Test fun longExposuresAndTheBackgroundDontCount() {
        val w = ViewfinderWatch().apply { arm(0) }
        for (t in 1000L..40_000L step 1000L) assertFalse(w.stalled(t, 0, true))
        assertFalse(w.stalled(42_000, 0, false))
        w.disarm()
        assertFalse(w.stalled(90_000, 0, false))
    }
}
