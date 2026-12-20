package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Safelight109Test {
    @Test fun sharpenFullAtLowIso() {
        assertEquals(1f, Sharpen.isoScale(null), 1e-6f)
        assertEquals(1f, Sharpen.isoScale(100), 1e-6f)
        assertEquals(1f, Sharpen.isoScale(400), 1e-6f)
    }

    @Test fun sharpenFadesWithIso() {
        val a = Sharpen.isoScale(800); val b = Sharpen.isoScale(1600); val c = Sharpen.isoScale(3200)
        assertTrue(a < 1f && b < a && c < b)
        assertEquals(0.25f, c, 1e-4f)
        assertEquals(0.25f, Sharpen.isoScale(6400), 1e-4f)
    }

    @Test fun noiseReductionIsStrongerThanBefore() {
        assertTrue(RawDeveloper.NoiseReducer.LUMA_BOOST > 1f)
        assertTrue(RawDeveloper.NoiseReducer.CHROMA_BOOST * RawDeveloper.NoiseReducer.LUMA_BOOST > 16f)
    }
}
