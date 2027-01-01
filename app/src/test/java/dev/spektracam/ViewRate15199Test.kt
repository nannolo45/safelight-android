package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** 1.5.199 (Tom's numbers: 1332 mA live, heat severe). */
class ViewRate15199Test {
    @Test fun fewerFramesOnlyWhenNobodyMovesThePhone() {
        assertEquals(30, ViewRate.pick(idle = false, heat = 3, fixed = false))
        assertEquals(15, ViewRate.pick(true, heat = 0, fixed = false))
        assertEquals(15, ViewRate.pick(false, heat = 4, fixed = false))
        assertEquals("merges and video keep every frame", 30, ViewRate.pick(true, heat = 4, fixed = true))
    }
    @Test fun theLogNamesVideoToo() {
        assertEquals("recording RAW video", PowerLog.doing(true, true, true, false, 30))
        assertEquals("live picture, video mode + developing", PowerLog.doing(true, false, false, true, 30))
        assertEquals("live picture, 20 fps + developing", PowerLog.doing(false, false, false, true, 20))
    }
    @Test fun theBatteryTestReadsEachStepAfterItSettled() = runBlocking {
        var ma: Double? = 0.0; var waited = 0L; val seen = ArrayList<String>()
        val r = PowerTest.run(listOf(PowerTest.Step("all") { ma = 1300.0 }, PowerTest.Step("less") { ma = 900.0 }, PowerTest.Step("none") { ma = null }), { ma }, { (waited * 24 / 1000).toInt() }, { waited += it }) { seen += it.first }
        assertEquals(listOf("all", "less", "none"), seen.map { it.substringBefore(" [") })
        assertEquals("all [24 shown a second]: 1300 mA\nless [24 shown a second]: 900 mA (-400)\nnone [24 shown a second]: not told", PowerTest.text(r))
        assertEquals(3 * (PowerTest.SETTLE_MS + PowerTest.READ_MS), waited)
    }
}
