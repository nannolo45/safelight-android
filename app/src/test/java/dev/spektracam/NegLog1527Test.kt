package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NegLog1527Test {
    @Test fun logCurveRoundTrips() {
        for (l in listOf(0f, 0.001f, 0.01f, 0.18f, 0.5f, 1f, 2f)) assertEquals(l, NegLog.lin(NegLog.code(l)), 1e-4f + l * 1e-4f)
        assertEquals(0f, NegLog.code(0f), 1e-6f)
        assertEquals(1f, NegLog.code(NegLog.MAX), 1e-6f)
    }

    @Test fun decodeTableMatchesCurve() {
        val d = CamDecode.NEGATIVE
        for (k in listOf(0, 10, 128, 200, 255)) assertEquals(NegLog.lin(k / 255f), d.decode(1, k.toFloat()), 1e-6f)
        // Neutral sensor clip (1.0) sits well under the top code, leaving room for saturated colours.
        assertTrue(NegLog.code(1f) * 255 in 215f..230f)
    }

    @Test fun binnedSizeFromSensor() {
        val w = 4096; val h = 3072
        assertEquals(2048, (w / 2) and 1.inv())
        assertEquals(1152, ((w * 9 / 16) / 2) and 1.inv())
        assertEquals(384, ((h - 2304) / 2) and 1.inv())
    }
}
