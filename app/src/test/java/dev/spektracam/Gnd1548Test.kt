package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Gnd1548Test {
    @Test fun darkensAboveALevelLine() {
        val g = Gnd(2f, 0f, 0.5f, 0.5f, 0f)
        assertEquals(0.25f, g.factor(0.5f, 0.1f, 0.75f), 1e-4f)
        assertEquals(1f, g.factor(0.5f, 0.9f, 0.75f), 1e-4f)
        val soft = Gnd(2f, 0f, 0.5f, 0.5f, 50f)
        assertEquals(0.5f, soft.factor(0.3f, 0.5f, 0.75f), 1e-3f)  // halfway through the fade: half the stops
    }

    @Test fun turnedLineDarkensTheRightSide() {
        val g = Gnd(1f, 90f, 0.5f, 0.5f, 0f)   // upright line, dark on the right
        assertEquals(0.5f, g.factor(0.9f, 0.5f, 0.75f), 1e-4f)
        assertEquals(1f, g.factor(0.1f, 0.5f, 0.75f), 1e-4f)
    }

    @Test fun sensorPixelsMapToThePreviewFrame() {
        val g = Gnd(2f, 0f, 0.5f, 0.5f, 0f)
        val m = g.mapper(40, 30, 90)   // landscape sensor, back camera turned 90° to portrait
        // The upright top edge is the sensor's left column.
        for (y in 0 until 30) assertEquals(0.25f, m(0, y), 1e-4f)
        for (y in 0 until 30) assertEquals(1f, m(39, y), 1e-4f)
        assertTrue(m(10, 5) < m(30, 5))
    }

    @Test fun ndGoesToNd64AndGndHasATile() {
        assertEquals(6, Creative.ND_STOPS.last())
        assertEquals("gnd", Creative.tileMode("c_gnd"))
        assertTrue(!Creative.needsRaw("gnd"))
    }
}
