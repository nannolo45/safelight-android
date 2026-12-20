package dev.spektracam

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraModesTest {
    private fun crop(w: Int, h: Int, id: String) = Frames.cropRect(w, h, Frames.ratioOf(id))

    @Test fun cropPortrait() {
        assertArrayEquals(intArrayOf(0, 0, 3072, 4096), crop(3072, 4096, "4:3"))
        assertArrayEquals(intArrayOf(171, 0, 2730, 4096), crop(3072, 4096, "3:2"))
        assertArrayEquals(intArrayOf(0, 512, 3072, 3072), crop(3072, 4096, "1:1"))
    }

    @Test fun cropLandscape() {
        assertArrayEquals(intArrayOf(0, 0, 4096, 3072), crop(4096, 3072, "4:3"))
        assertArrayEquals(intArrayOf(0, 171, 4096, 2730), crop(4096, 3072, "3:2"))
        assertArrayEquals(intArrayOf(512, 0, 3072, 3072), crop(4096, 3072, "1:1"))
    }

    @Test fun cropWideRatios() {
        for (id in listOf("16:9", "65:24")) for ((w, h) in listOf(4096 to 3072, 3072 to 4096)) {
            val r = crop(w, h, id)
            val long = maxOf(r[2], r[3]); val short = minOf(r[2], r[3])
            assertEquals(Frames.ratioOf(id), long.toFloat() / short, 0.01f)
            assertTrue(r[0] >= 0 && r[1] >= 0 && r[0] + r[2] <= w && r[1] + r[3] <= h)
            assertEquals(maxOf(w, h), long) // wide ratios keep the long side
            assertEquals((w - r[2]) / 2, r[0]); assertEquals((h - r[3]) / 2, r[1])
        }
        assertEquals(4096, crop(4096, 3072, "65:24")[2])
        assertEquals(1512, crop(4096, 3072, "65:24")[3])
    }

    @Test fun focusScaleEndpointsAndMonotonic() {
        val min = 10f // 10 cm
        assertEquals(min, FocusScale.diopters(0, min), 1e-4f)
        assertEquals(0f, FocusScale.diopters(100, min), 0f)
        assertEquals(0f, FocusScale.diopters(96, min), 0f)
        var prev = Float.MAX_VALUE
        for (p in 0..100) { val d = FocusScale.diopters(p, min); assertTrue(d <= prev); prev = d }
        assertEquals(0f, FocusScale.diopters(50, 0f), 0f) // fixed focus
        assertEquals(1f / 0.35f, FocusScale.diopters(0, 1f / 0.35f), 1e-3f)
    }

    @Test fun focusLabels() {
        assertEquals("∞", FocusScale.label(0f))
        assertEquals("35 cm", FocusScale.label(1f / 0.35f))
        assertEquals("1.2 m", FocusScale.label(1f / 1.2f))
        assertEquals("10 m", FocusScale.label(0.1f))
        assertEquals("10 cm", FocusScale.label(10f))
    }

    @Test fun histogramBins() {
        val b = Histogram.bins(floatArrayOf(0f, 0f, 0f, 0.5f, 1f, 1.2f, -1f), 32)
        assertEquals(32, b.size)
        assertEquals(1f, b.max(), 0f)
        assertEquals(1f, b[0], 0f)          // 0, 0, 0 and -1 clamp to the first bin
        assertEquals(0.25f, b[16], 1e-6f)
        assertEquals(0.5f, b[31], 1e-6f)    // 1 and 1.2
        assertTrue(Histogram.bins(floatArrayOf(), 8).all { it == 0f })
    }

    @Test fun clippedFraction() {
        assertEquals(0.5f, Histogram.clippedFraction(floatArrayOf(1f, 0.99f, 0.5f, 0.2f)), 1e-6f)
        assertEquals(0f, Histogram.clippedFraction(floatArrayOf()), 0f)
        assertEquals(0.5f, Histogram.clippedFraction(floatArrayOf(0.9f, 0.7f, 0.6f, 0.95f), 0.9f), 1e-6f)
    }
}
