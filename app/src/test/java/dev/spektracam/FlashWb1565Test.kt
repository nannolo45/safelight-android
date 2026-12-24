package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ln

class FlashWb1565Test {
    private val led = floatArrayOf(0.52f, 1f, 0.68f)       // a slightly warm-green LED, camera-native
    private val tungsten = floatArrayOf(0.85f, 1f, 0.32f)  // lamp-lit room

    @Test fun ledColourComesBackFromAMixedPreflashFrame() {
        val share = 0.6
        val mixed = FlashWb.mix(led, tungsten, share.toFloat())
        val got = FlashWb.ledFromMix(mixed, tungsten, share)!!
        assertEquals(led[0], got[0], 1e-4f)
        assertEquals(led[2], got[2], 1e-4f)
    }

    @Test fun tooLittleTorchLightGivesNoReading() {
        assertNull(FlashWb.ledFromMix(tungsten, tungsten, 0.1))
        assertNotNull(FlashWb.ledFromMix(tungsten, tungsten, 0.6))
    }

    @Test fun castFoldsIntoTheLightsNeutral() {
        // Gains balanced for tungsten, the meter still sees a blue cast (ab < 0) under the torch: the light is cooler.
        val n = FlashWb.lightNeutral(tungsten, -0.8f, 0f)
        assertTrue(n[0] < tungsten[0] && n[2] > tungsten[2])
        assertEquals(-0.8, ln(n[0] / n[2].toDouble()) - ln(tungsten[0] / tungsten[2].toDouble()), 1e-4)
        // A green cast: the light has more green than the gains assume, so R and B of its neutral are lower.
        val g = FlashWb.lightNeutral(tungsten, 0f, 0.1f)
        assertTrue(g[0] < tungsten[0] && g[2] < tungsten[2])
    }

    @Test fun measurementIsKeptNearDaylight() {
        val d65 = floatArrayOf(0.5f, 1f, 0.7f)
        val wild = FlashWb.clampToward(floatArrayOf(1.5f, 1f, 0.1f), d65, FlashWb.MAX_DEV)
        assertEquals(FlashWb.MAX_DEV, ln(wild[0] / d65[0].toDouble()), 1e-4)
        assertEquals(-FlashWb.MAX_DEV, ln(wild[2] / d65[2].toDouble()), 1e-4)
    }

    @Test fun learningSettlesOnTheLed() {
        var l: FloatArray? = null
        for (i in 0 until 12) l = FlashWb.learn(l, i, led)
        assertEquals(led[0], l!![0], 1e-4f)
        // A first reading counts fully, then later ones move it partly.
        val first = FlashWb.learn(null, 0, tungsten)
        assertEquals(tungsten[0], first[0], 1e-6f)
        val second = FlashWb.learn(first, 1, led)
        assertTrue(second[0] < tungsten[0] && second[0] > led[0])
    }

    @Test fun readingHoldsWhileTheSceneDoes() {
        val g = floatArrayOf(2f, 1f, 1.5f)
        assertTrue(FlashWb.stillValid(5_000, 1000.0, 1100.0, g, g))
        assertFalse("brighter by a stop", FlashWb.stillValid(5_000, 2000.0, 1000.0, g, g))
        assertFalse("white balance drifted", FlashWb.stillValid(5_000, 1000.0, 1000.0, floatArrayOf(2.5f, 1f, 1.5f), g))
        assertFalse("too old", FlashWb.stillValid(FlashWb.MAX_AGE_MS + 1, 1000.0, 1000.0, g, g))
        assertTrue("a minute, same scene", FlashWb.stillValid(60_000, 1000.0, 1000.0, g, g))
    }

    @Test fun mostlyAmbientKeepsTheRoomsWarmth() {
        val flashLit = FlashWb.mix(led, tungsten, 0.9f)
        val roomLit = FlashWb.mix(led, tungsten, 0.2f)
        assertTrue(ln(roomLit[0] / roomLit[2]) > ln(flashLit[0] / flashLit[2]))
    }

    @Test fun learnedLedKeepsDaylightsGreen() {
        val d65 = floatArrayOf(0.5f, 1f, 0.7f)
        // A reading 0.2 ln too magenta (R and B high) and a bit warm: only the warmth stays.
        val n = FlashWb.onDaylightLine(floatArrayOf(0.5f * Math.exp(0.3).toFloat(), 1f, 0.7f * Math.exp(0.1).toFloat()), d65)
        val gm = ln(1.0 / Math.sqrt(n[0].toDouble() * n[2])) - ln(1.0 / Math.sqrt(d65[0].toDouble() * d65[2]))
        assertEquals(0.0, gm, 1e-5)
        assertEquals(0.2, ln(n[0] / n[2].toDouble()) - ln(d65[0] / d65[2].toDouble()), 1e-5)
        val far = FlashWb.onDaylightLine(floatArrayOf(2f, 1f, 0.2f), d65)
        assertEquals(FlashWb.MAX_AB, ln(far[0] / far[2].toDouble()) - ln(d65[0] / d65[2].toDouble()), 1e-5)
    }

    @Test fun darkRoomNeverReusesAReading() {
        assertFalse(FlashWb.canCompare(0.5f))
        assertFalse(FlashWb.canCompare(Float.NaN))
        assertTrue(FlashWb.canCompare(5f))
    }
}
