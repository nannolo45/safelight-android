package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.3.6: decoding with the tone curve the camera reports (curves from Tom's diagnostics, 8 Dec). */
class CamDecode136Test {
    /** "Contrast curve" mode on the Find X3 Neo: 64 even points with a hard toe (first 12 as reported, then a straight run to 1). */
    private val crushX = floatArrayOf(0f, 0.01587f, 0.03175f, 0.04762f, 0.06349f, 0.07937f, 0.09524f, 0.11111f, 0.12698f, 0.14286f, 0.15873f, 0.17460f, 1f)
    private val crushY = floatArrayOf(0f, 0.0001f, 0.0011f, 0.0039f, 0.0095f, 0.0186f, 0.0315f, 0.0482f, 0.0685f, 0.0918f, 0.1174f, 0.1444f, 1f)
    /** Its normal ("fast") curve: 32 points, rich in the shadows (first 12 as reported, then straight to 1). */
    private val fastX = floatArrayOf(0f, 0.03226f, 0.06452f, 0.09677f, 0.12903f, 0.16129f, 0.19355f, 0.22581f, 0.25806f, 0.29032f, 0.32258f, 0.35484f, 1f)
    private val fastY = floatArrayOf(0f, 0.0802f, 0.1711f, 0.2600f, 0.3363f, 0.3891f, 0.4340f, 0.4761f, 0.5181f, 0.5513f, 0.5836f, 0.6139f, 1f)

    private fun dec(x: FloatArray, y: FloatArray) = CamDecode.fromCurve(Array(3) { x }, Array(3) { y })!!

    @Test fun invertsTheCurve() {
        val d = dec(fastX, fastY)
        // Code for 17.11 % output ↔ 6.45 % input, and back.
        assertEquals(0.06452f, d.decode(1, 0.1711f * 255f), 2e-4f)
        assertEquals(0f, d.lin[1][0], 0f)
        assertEquals(1f, d.lin[1][255], 1e-6f)
        for (k in 1..255) assertTrue("rising at $k", d.lin[1][k] >= d.lin[1][k - 1])
    }

    /** Why the dark desk went black: with the contrast curve, inputs under 5 % fill only 2 of 256 levels; the normal curve gives them 31. */
    @Test fun shadowLevels() {
        fun levelsUnder(x: FloatArray, y: FloatArray, lin: Float): Int {
            var i = 1; while (x[i] < lin) i++
            val out = y[i - 1] + (lin - x[i - 1]) / (x[i] - x[i - 1]) * (y[i] - y[i - 1])
            return (out * 255f).toInt()
        }
        val crush = levelsUnder(crushX, crushY, 0.05f)
        val fast = levelsUnder(fastX, fastY, 0.05f)
        assertTrue("contrast curve $crush levels", crush <= 2)
        assertTrue("normal curve $fast levels", fast >= 30)
    }

    @Test fun srgbFallbackMatchesTheOldDecode() {
        for (k in 0..255) assertEquals(Developer.DEC[k], CamDecode.SRGB.lin[1][k], 0f)
        assertEquals(Lut.srgbEncode(Developer.DEC[100]), CamDecode.SRGB.enc[0][100], 1e-5f)
    }

    @Test fun rejectsBrokenCurves() {
        assertNull(CamDecode.fromCurve(Array(3) { floatArrayOf(0f, 0.5f) }, Array(3) { floatArrayOf(0f, 0.5f) }))       // never reaches white
        assertNull(CamDecode.fromCurve(Array(3) { floatArrayOf(0f, 0.6f, 0.5f, 1f) }, Array(3) { floatArrayOf(0f, 0.3f, 0.4f, 1f) })) // x goes back
    }
}
