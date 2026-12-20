package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MinShutter1549Test {
    private fun ae(min: Long) = PhotoAe(10_000L, 1_000_000_000L, 100, 6400).also { it.minShutterNs = min }

    @Test fun autoKeepsTheOldProgramAboveTheKnee() {
        val a = ae(0L); a.start(25_000_000L, 800)
        assertEquals(25_000_000L to 800, a.split())
    }

    @Test fun minShutterRaisesIsoInsteadOfSlowing() {
        val a = ae(4_000_000L)          // 1/250
        a.start(16_666_667L, 400)       // light for 1/60 at ISO 400 (1.5.62: above the knee, so the minimum holds)
        val (e, i) = a.split()
        assertEquals(4_000_000L, e)
        assertEquals(1666, i)
        a.start(400_000L, 100)          // bright: faster than the minimum at base ISO (1.5.62: past the diagonal)
        assertEquals(400_000L to 100, a.split())
        a.start(1_000_000L, 100)        // on the diagonal: faster than the minimum, ISO a little up
        val (e2, i2) = a.split()
        assertTrue("$e2/$i2", e2 in 600_000L..800_000L && i2 in 120..170)
    }

    @Test fun pastTopIsoTheShutterStillSlows() {
        val a = ae(4_000_000L)
        a.start(33_333_333L, 6400)
        val (e, i) = a.split()
        assertEquals(6400, i)
        assertEquals(33_333_333L, e)
    }
}
