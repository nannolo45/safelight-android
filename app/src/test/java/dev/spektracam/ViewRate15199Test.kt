package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** 1.5.199 (Tom's numbers: 1332 mA live, heat severe). */
class ViewRate15199Test {
    @Test fun fewerFramesWhenNobodyMovesThePhoneAndWhenHotOnlyIfChosen() {
        assertEquals("off by default", 30, ViewRate.pick(idle = false, heat = 5, saveHot = false, fixed = false))
        assertEquals(15, ViewRate.pick(false, heat = 3, saveHot = true, fixed = false))
        assertEquals("only warm", 30, ViewRate.pick(false, heat = 2, saveHot = true, fixed = false))
        assertEquals(15, ViewRate.pick(true, heat = 0, saveHot = false, fixed = false))
        assertEquals("merges and video keep every frame", 30, ViewRate.pick(true, heat = 4, saveHot = true, fixed = true))
    }
    @Test fun framesAreLeftOutWhenTheCameraGivesTooMany() {
        fun shown(every: Long, fps: Int): Int { var last = 0L; var n = 0; for (i in 1..90) { val t = 5_000_000_000L + i * every + (i % 3) * 400_000L; if (ViewRate.show(last, t, fps)) { last = t; n++ } }; return n }
        assertEquals("a 30 fps camera, 15 wanted", 45, shown(33_333_333L, 15))
        assertEquals("a camera that does keep to 15", 90, shown(66_666_666L, 15))
        assertEquals("all of them", 90, shown(33_333_333L, 30))
        assertEquals("the clock started again", true, ViewRate.show(9_000_000_000L, 1_000L, 15))
    }
    @Test fun theSensorSlowsOnlyWhereItOffersThatRate() {
        assertEquals(15..15, ViewRate.sensorRange(listOf(5..15, 15..15, 15..30, 30..30)))
        assertEquals(5..15, ViewRate.sensorRange(listOf(5..30, 5..15)))
        assertEquals(null, ViewRate.sensorRange(listOf(15..30, 30..30)))
    }
    @Test fun theLogNamesVideoToo() {
        assertEquals("recording RAW video", PowerLog.doing(true, true, true, false, 30))
        assertEquals("live picture, video mode + developing", PowerLog.doing(true, false, false, true, 30))
        assertEquals("live picture, 20 fps + developing", PowerLog.doing(false, false, false, true, 20))
    }
    @Test fun theBatteryTestReadsEachStepAfterItSettled() = runBlocking {
        var ma: Double? = 0.0; var waited = 0L; val seen = ArrayList<String>()
        val r = PowerTest.run(listOf(PowerTest.Step("all") { ma = 1300.0 }, PowerTest.Step("less") { ma = 900.0 }, PowerTest.Step("none") { ma = null }), { ma }, { (waited * 24 / 1000).toInt() }, wait = { waited += it }) { seen += it.first }
        assertEquals(listOf("all", "less", "none"), seen.map { it.substringBefore(" [") })
        assertEquals("all [24 shown a second]: 1300 mA\nless [24 shown a second]: 900 mA (-400)\nnone [24 shown a second]: not told", PowerTest.text(r))
        assertEquals(3 * (PowerTest.SETTLE_MS + PowerTest.READ_MS), waited)
    }
    /** 1.5.208: the 1.5.207 result didn't tell which viewfinder it had measured; and two steps may share a name. */
    @Test fun eachLineSaysWhatRan() = runBlocking {
        var src = "Lightweight"; var ma = 470.0; var waited = 0L
        val steps = listOf(PowerTest.Step("live", 10_000L) { }, PowerTest.Step("live") { ma = 650.0; src = "RAW sensor" }, PowerTest.Step("live") { ma = 480.0; src = "Lightweight" })
        val r = PowerTest.run(steps, { ma }, { 0 }, { src }, { waited += it })
        assertEquals("live [0 shown a second, Lightweight]: 470 mA\nlive [0 shown a second, RAW sensor]: 650 mA (+180)\nlive [0 shown a second, Lightweight]: 480 mA (+10)", PowerTest.text(r))
        assertEquals(PowerTest.length(steps), waited)
    }
    /** 1.5.212 (Tom: are development cycles counted?): 6 s at 400 mA more than before = 0.67 mAh. */
    @Test fun developingIsReadAsWhatItTakesOnTop() = runBlocking {
        var ma = 500.0; var t = 0L
        val w = PowerTest.Work(6_000L, "photo") { val end = t + 6_000L; ma = 900.0; while (t < end) kotlinx.coroutines.yield(); ma = 500.0; 1.0 }
        val bad = PowerTest.Work(1_000L, "photo") { error("no photo") }
        val r = PowerTest.run(listOf(PowerTest.Step("live") { }, PowerTest.Step("a photo", work = w) { }, PowerTest.Step("another", work = bad) { }), { ma }, { 0 }, wait = { t += it }, now = { t })
        val s = PowerTest.text(r).lines()
        val mah = Regex("a photo: ([0-9.]+) mAh per photo on top of 500 mA, 6 s each").matchEntire(s[1])?.groupValues?.get(1)?.toDouble()
        assertEquals(s[1], 0.67, mah ?: 0.0, 0.07)
        assertEquals("another: failed (no photo)", s[2])
    }
}
