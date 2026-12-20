package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** 1.1.7: clipped highlights stay neutral where the lens-shading map's channels differ. */
class RawColour117Test {
    private fun frame(value: Int, shading: RawFrame.Shading): RawFrame {
        val w = 16; val h = 16
        return RawFrame(w, h, ShortArray(w * h) { value.toShort() }, RawFrame.cfaColors(0), FloatArray(4) { 64f }, 1023f,
            floatArrayOf(2f, 1f, 1f, 1.6f), floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), shading)
    }

    /** RGGB map 2×2: centre-less test grid where red gets 1.3× more corner gain than green. */
    private val map = RawFrame.Shading(2, 2, floatArrayOf(
        1.3f, 1.3f, 1.3f, 1.3f,   // R
        1f, 1f, 1f, 1f,           // G even
        1f, 1f, 1f, 1f,           // G odd
        1.1f, 1.1f, 1.1f, 1.1f,   // B
    ))

    @Test fun clippedStaysNeutral() = runBlocking {
        val out = RawDeveloper.normalise(frame(1023, map))
        // Every channel at the same level → white, not pink.
        val r = out[0]; val g = out[1]; val b = out[17]
        assertEquals(g, r, 1e-5f); assertEquals(g, b, 1e-5f)
    }

    @Test fun midTonesKeepTheMap() = runBlocking {
        val out = RawDeveloper.normalise(frame(64 + 100, map))
        val v = 100f / (1023f - 64f)
        assertEquals(v * 1.3f * 2f, out[0], 1e-5f)
        assertEquals(v * 1f * 1f, out[1], 1e-5f)
        assertEquals(v * 1.1f * 1.6f, out[17], 1e-5f)
    }

    @Test fun brightnessOnlyUsesGreen() = runBlocking {
        RawDeveloper.shadingLumaOnly = true
        try {
            val out = RawDeveloper.normalise(frame(64 + 100, map))
            val v = 100f / (1023f - 64f)
            assertEquals(v * 1f * 2f, out[0], 1e-5f)
            assertEquals(v * 1f * 1.6f, out[17], 1e-5f)
        } finally { RawDeveloper.shadingLumaOnly = false }
    }
}
