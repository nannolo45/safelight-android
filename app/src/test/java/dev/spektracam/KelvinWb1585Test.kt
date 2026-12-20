package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.5.85: white balance from Kelvin and tint through the sensor's calibration. */
class KelvinWb1585Test {
    // A typical phone calibration (XYZ → camera), illuminant A (17) and D65 (21).
    private val cmA = floatArrayOf(1.0577f, -0.4373f, -0.1219f, -0.4148f, 1.2316f, 0.1985f, -0.0681f, 0.2132f, 0.6085f)
    private val cmD = floatArrayOf(0.8163f, -0.2577f, -0.0867f, -0.4592f, 1.2669f, 0.2133f, -0.0901f, 0.1772f, 0.5841f)

    @Test fun planckLocusKnownPoints() {
        val a = SensorColor.planckXy(2856f); assertEquals(0.4476f, a[0], 0.002f); assertEquals(0.4074f, a[1], 0.002f)
        val d = SensorColor.planckXy(6504f); assertEquals(0.3135f, d[0], 0.003f); assertEquals(0.3236f, d[1], 0.003f)
        for (k in listOf(2500f, 3200f, 5500f, 8000f)) assertEquals(k, SensorColor.cctFromXy(SensorColor.lightXy(k, 0f)[0], SensorColor.lightXy(k, 0f)[1]), k * 0.03f)
    }

    @Test fun tintGoesMagentaAndGreen() {
        val g = SensorColor.lightXy(5500f, -30f); val m = SensorColor.lightXy(5500f, 30f); val n = SensorColor.lightXy(5500f, 0f)
        assertTrue("green light lies above the locus", g[1] > n[1])
        assertTrue("magenta light below", m[1] < n[1])
    }

    @Test fun neutralRoundTripsToItsTemperature() {
        for (k in listOf(2856f, 3500f, 4500f, 5500f, 6504f)) {   // PhotoWb.cct stops at the calibration lights
            val n = SensorColor.neutralFor(cmA, cmD, 17, 21, k, 0f)!!
            assertEquals(1f, n[1], 0f)
            assertEquals("$k", k, PhotoWb.cct(cmA, cmD, 17, 21, n), k * 0.04f)
        }
        // Warmer light: more red, less blue in the camera's neutral.
        val warm = SensorColor.neutralFor(cmA, cmD, 17, 21, 3000f, 0f)!!; val cool = SensorColor.neutralFor(cmA, cmD, 17, 21, 7000f, 0f)!!
        assertTrue("${warm.toList()} ${cool.toList()}", warm[0] / warm[2] > cool[0] / cool[2])
    }

    @Test fun lookKeepsCustomWhiteBalance() {
        val r = Recipe(base = "portra400", wb = 6, wbKelvin = 4300, wbTint = -12)
        val d = Recipe.decode(r.encode())!!
        assertEquals(6, d.wb); assertEquals(4300, d.wbKelvin); assertEquals(-12, d.wbTint)
        assertEquals(0, Recipe.decode("b=portra400")!!.wbKelvin)
    }
}

/** 1.5.89: the WB menu shows each option's Kelvin; Auto's comes from the frame's gains. */
class WbKelvin1589Test {
    private val cmA = floatArrayOf(1.0577f, -0.4373f, -0.1219f, -0.4148f, 1.2316f, 0.1985f, -0.0681f, 0.2132f, 0.6085f)
    private val cmD = floatArrayOf(0.8163f, -0.2577f, -0.0867f, -0.4592f, 1.2669f, 0.2133f, -0.0901f, 0.1772f, 0.5841f)
    @Test fun cctOfNeutralRoundTrips() {
        for (k in listOf(2856f, 4000f, 5500f, 6504f, 7500f, 9000f)) {
            val n = SensorColor.neutralFor(cmA, cmD, 17, 21, k, 0f)!!
            assertEquals("$k", k, SensorColor.cctOf(cmA, cmD, 17, 21, n), k * 0.05f)
        }
    }
}
