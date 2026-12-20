package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.5.7: centre / spot metering for Safelight's own exposure. */
class Metering157Test {
    private val w = 64; private val h = 48
    /** Dark frame with a bright 8×8 patch in the middle. */
    private val lums = FloatArray(w * h) { i -> val x = i % w; val y = i / w; if (x in 28..35 && y in 20..27) 0.5f else 0.02f }

    @Test fun spotOnThePatchExposesForIt() {
        val avg = AutoExposure.gainFromLums(lums)
        val (ls, hs) = AutoExposure.meterSamples(lums, null, w, h, "spot", 0.5f, 0.5f)
        val spot = AutoExposure.gainFromLums(ls, hiLums = hs)
        assertTrue("spot $spot avg $avg", spot < avg / 4f)
        assertTrue(ls.all { it == 0.5f })
    }

    @Test fun centreWeighsTheMiddleMore() {
        // A mid-bright middle (no highlight caps involved): only the weighting differs.
        val lums = FloatArray(w * h) { i -> val x = i % w; val y = i / w; if (x in 24..39 && y in 16..31) 0.08f else 0.02f }
        val avg = AutoExposure.gainFromLums(lums)
        val (ls, _) = AutoExposure.meterSamples(lums, null, w, h, "centre", 0f, 0f)
        val c = AutoExposure.gainFromLums(ls)
        assertTrue("centre $c avg $avg", c < avg)
        assertEquals(lums.size, AutoExposure.meterSamples(lums, null, w, h, "average", 0f, 0f).first.size)
    }
}
