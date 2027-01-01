package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.5.198 (Tom: the battery still drains): the live picture's noise cleaning at the screen's size, and the power log. */
class Battery15198Test {
    @Test fun theLivePictureIsCleanedAtTheSizeItIsShown() {
        val (w, h) = FilmRenderer.nrSize(1536, 2048, 1080, 1600)
        assertEquals(1080, w); assertEquals(1440, h)
        assertTrue("half the work", w * h * 2 < 1536 * 2048 * 1.02)
        assertEquals("never above the source", 1080 to 1440, FilmRenderer.nrSize(1080, 1440, 1440, 3000))
        assertEquals("no view yet", 1536 to 2048, FilmRenderer.nrSize(1536, 2048, 1, 1))
    }
    @Test fun phonesTellTheirCurrentInTwoUnits() {
        assertEquals(1750.0, PowerLog.milliamps(-1_750_000L)!!, 0.0)
        assertEquals(1750.0, PowerLog.milliamps(1750L)!!, 0.0)
        assertNull(PowerLog.milliamps(Long.MIN_VALUE)); assertNull(PowerLog.milliamps(0L))
    }
}
