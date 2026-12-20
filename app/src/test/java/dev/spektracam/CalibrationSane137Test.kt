package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.3.7: a calibration can't crush or stretch the shadows any more. */
class CalibrationSane137Test {
    /** Tom's fit from the crushed-curve days (caln3_back, 26 shots). */
    private val old = floatArrayOf(4.315152f, 3.7830482f, 2.882328f, 2.0670552f, 1.5456034f, 1.2227018f, 1.0214782f, 0.8808182f,
        0.75811404f, 0.65877837f, 0.58724725f, 0.5333951f, 0.49649295f, 0.47257066f, 0.448356f, 0.42849487f, 0.4223083f)

    private fun out(c: FloatArray, i: Int) = Lut.srgbDecode(i / 16f) * c[i]

    @Test fun boundedAndRising() {
        val s = Calibration.sane(old)
        val med = old.sorted()[8]
        for (v in s) assertTrue("$v", v in med / 2f - 1e-5f..med * 2f + 1e-5f)
        for (i in 2..16) assertTrue("node $i", out(s, i) >= out(s, i - 1) - 1e-7f)
    }

    @Test fun gentleCurvesUntouched() {
        val c = FloatArray(17) { 1f + 0.1f * kotlin.math.sin(it / 3f) }
        val s = Calibration.sane(c)
        for (i in c.indices) assertEquals(c[i], s[i], 1e-6f)
    }

    @Test fun parsedCalibrationsAreSanitised() {
        val cal = Calibration.parse((old.toList() + listOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)).joinToString(",") + ";26")
        assertTrue(cal.curve.maxOrNull()!! / cal.curve.minOrNull()!! <= 4.001f)
    }
}
