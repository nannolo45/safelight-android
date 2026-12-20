package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class CalibrationTest {
    private val lut = javaClass.classLoader!!.getResourceAsStream("portra400.cube").use { Lut.parseCube(it) }

    private fun encLuma(r: Float, g: Float, b: Float) =
        0.2126f * Lut.srgbEncode(r) + 0.7152f * Lut.srgbEncode(g) + 0.0722f * Lut.srgbEncode(b)

    @Test fun recoversKnownCurveAndMatrix() {
        val trueM = floatArrayOf(1.10f, -0.06f, -0.04f, -0.03f, 0.95f, 0.08f, 0.02f, -0.12f, 1.10f)
        val trueG = { ye: Float -> 0.75f + 0.5f * ye } // phone lifts shadows, compresses highlights
        val rnd = Random(4)
        val n = 6000
        // Uniform in encoded (display) values, like real photos: plenty of shadows and mid-tones.
        val jpeg = FloatArray(n * 3) { Lut.srgbDecode(rnd.nextFloat() * 0.93f + 0.02f) }
        val raw = FloatArray(n * 3)
        for (i in 0 until n) {
            val o = i * 3
            val g = trueG(encLuma(jpeg[o], jpeg[o + 1], jpeg[o + 2]))
            val a = floatArrayOf(jpeg[o] * g, jpeg[o + 1] * g, jpeg[o + 2] * g)
            for (k in 0..2) raw[o + k] = trueM[k * 3] * a[0] + trueM[k * 3 + 1] * a[1] + trueM[k * 3 + 2] * a[2]
        }
        val cal = Calibration.fit(raw, jpeg, n)
        assertNotNull(cal)
        // Prediction error on fresh samples, in encoded (display) units
        val out = FloatArray(3)
        val errs = ArrayList<Float>()
        repeat(2000) {
            val j = FloatArray(3) { Lut.srgbDecode(rnd.nextFloat() * 0.8f + 0.1f) }
            val g = trueG(encLuma(j[0], j[1], j[2]))
            val want = FloatArray(3) { k -> trueM[k * 3] * j[0] * g + trueM[k * 3 + 1] * j[1] * g + trueM[k * 3 + 2] * j[2] * g }
            cal!!.apply(j[0], j[1], j[2], Lut.srgbEncode(j[0]), Lut.srgbEncode(j[1]), Lut.srgbEncode(j[2]), out)
            for (k in 0..2) errs += abs(Lut.srgbEncode(out[k].coerceIn(0f, 1f)) - Lut.srgbEncode(want[k].coerceIn(0f, 1f)))
        }
        errs.sort()
        val mean = errs.average(); val p95 = errs[(errs.size * 0.95).toInt()]
        assertTrue("mean error $mean", mean < 0.006)          // < ~1.5 code values
        assertTrue("95th percentile error $p95", p95 < 0.015f) // < ~4 code values
    }

    @Test fun identicalImagesGiveNearIdentity() {
        val rnd = Random(9)
        val n = 3000
        val jpeg = FloatArray(n * 3) { rnd.nextFloat() * 0.8f + 0.02f }
        val cal = Calibration.fit(jpeg.copyOf(), jpeg, n)!!
        for (v in cal.curve) assertEquals(1f, v, 0.02f)
        for (i in 0..8) assertEquals(if (i % 4 == 0) 1f else 0f, cal.matrix[i], 0.03f)
    }

    @Test fun tooLittleDataIsRejected() {
        assertEquals(null, Calibration.fit(FloatArray(30) { 0.5f }, FloatArray(30) { 0.5f }, 10))
    }

    @Test fun serialiseAndBlend() {
        val a = Calibration(FloatArray(Calibration.NODES) { 1f + it * 0.01f }, floatArrayOf(1.1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0.9f), 3)
        val b = Calibration.parse(a.serialize())
        assertEquals(3, b.shots)
        for (i in 0 until Calibration.NODES) assertEquals(a.curve[i], b.curve[i], 1e-6f)
        val first = Calibration.identity().blend(a)
        assertEquals(1, first.shots)
        assertEquals(1.1f, first.matrix[0], 1e-6f)
        val second = first.blend(Calibration.identity())
        assertEquals(1.1f + (1f - 1.1f) * 0.4f, second.matrix[0], 1e-5f)
        assertTrue(Calibration.parse("garbage").isIdentity)
    }

    @Test fun contrastCurveProperties() {
        for (c in listOf(-1f, -0.4f, 0.5f, 1f)) {
            assertEquals(0f, Look.applyContrast(0f, c), 1e-5f)
            assertEquals(1f, Look.applyContrast(1f, c), 1e-5f)
            assertEquals(0.5f, Look.applyContrast(0.5f, c), 1e-5f)
            var prev = -1f
            for (i in 0..100) { val v = Look.applyContrast(i / 100f, c); assertTrue(v >= prev - 1e-6f); prev = v }
        }
        assertEquals(0.3f, Look.applyContrast(0.3f, 0f), 0f)
        assertTrue(Look.applyContrast(0.3f, 1f) < 0.3f)   // more contrast: darker below pivot
        assertTrue(Look.applyContrast(0.3f, -1f) > 0.3f)  // less contrast: lighter below pivot
    }

    @Test fun p3OutputKeepsGreyNeutralWhenBlending() = runBlocking {
        val grey = (0xFF shl 24) or (118 shl 16) or (118 shl 8) or 118
        val px = IntArray(16) { grey }
        Developer.processPixels(px, 4, 4, lut, Look(strength = 0f, grain = 0f, halation = 0f), 1, p3 = true)
        val p = px[5]
        assertEquals((p shr 16) and 0xFF, (p shr 8) and 0xFF)
        assertEquals((p shr 8) and 0xFF, p and 0xFF)
        assertTrue(abs(((p shr 8) and 0xFF) - 118) <= 1)
    }

    @Test fun calibratedJpegPathUsesCalibration() = runBlocking {
        val grey = (0xFF shl 24) or (118 shl 16) or (118 shl 8) or 118
        val a = IntArray(16) { grey }; val b = IntArray(16) { grey }
        val brighter = Calibration(FloatArray(Calibration.NODES) { 2f }, floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), 1)
        Developer.processPixels(a, 4, 4, lut, Look(grain = 0f, halation = 0f), 1)
        Developer.processPixels(b, 4, 4, lut, Look(grain = 0f, halation = 0f), 1, cal = brighter)
        assertTrue(((b[5] shr 8) and 0xFF) > ((a[5] shr 8) and 0xFF) + 10)
    }
}

class SaturationTest {
    @org.junit.Test fun saturationBehaves() {
        val f = floatArrayOf(0.7f, 0.4f, 0.2f)
        val y = 0.2126f * 0.7f + 0.7152f * 0.4f + 0.0722f * 0.2f
        val mono = f.copyOf(); Look.applySaturation(mono, -1f)
        for (c in 0..2) org.junit.Assert.assertEquals(y, mono[c], 1e-5f)
        val same = f.copyOf(); Look.applySaturation(same, 0f)
        org.junit.Assert.assertArrayEquals(f, same, 0f)
        val more = f.copyOf(); Look.applySaturation(more, 0.5f)
        org.junit.Assert.assertTrue(more[0] - more[2] > f[0] - f[2])
        val grey = floatArrayOf(0.5f, 0.5f, 0.5f); Look.applySaturation(grey, 1f)
        org.junit.Assert.assertArrayEquals(floatArrayOf(0.5f, 0.5f, 0.5f), grey, 1e-6f)
    }
}

class CurveTest {
    @org.junit.Test fun shadowsHighlightsBehave() {
        for (s in listOf(-1f, 0f, 1f)) for (h in listOf(-1f, 0f, 1f)) {
            org.junit.Assert.assertEquals(0f, Look.applyCurve(0f, s, h), 1e-6f)
            org.junit.Assert.assertEquals(1f, Look.applyCurve(1f, s, h), 1e-6f)
            var prev = -1f
            for (i in 0..200) { val v = Look.applyCurve(i / 200f, s, h); org.junit.Assert.assertTrue("s=$s h=$h", v >= prev - 1e-6f); prev = v }
        }
        org.junit.Assert.assertTrue(Look.applyCurve(0.2f, 1f, 0f) > 0.25f)       // lifts shadows
        org.junit.Assert.assertEquals(0.8f, Look.applyCurve(0.8f, 1f, 0f), 0.01f) // barely touches highlights
        org.junit.Assert.assertTrue(Look.applyCurve(0.8f, 0f, -1f) < 0.75f)      // pulls highlights down
        org.junit.Assert.assertEquals(0.2f, Look.applyCurve(0.2f, 0f, -1f), 0.01f)
    }

    @org.junit.Test fun srgbTonemapCurveIsMonotonicAndExact() {
        val pts = CameraController.srgbCurve(64)
        org.junit.Assert.assertEquals(128, pts.size)
        org.junit.Assert.assertEquals(0f, pts[0], 0f); org.junit.Assert.assertEquals(1f, pts[126], 1e-6f); org.junit.Assert.assertEquals(1f, pts[127], 1e-5f)
        for (i in 1 until 64) org.junit.Assert.assertTrue(pts[i * 2] > pts[i * 2 - 2] && pts[i * 2 + 1] > pts[i * 2 - 1])
        // piecewise-linear interpolation of the curve stays within ~1 code value of true sRGB in mid-tones
        for (x in listOf(0.05f, 0.18f, 0.5f, 0.8f)) {
            var i = 0; while (pts[(i + 1) * 2] < x) i++
            val t = (x - pts[i * 2]) / (pts[i * 2 + 2] - pts[i * 2])
            val y = pts[i * 2 + 1] + t * (pts[i * 2 + 3] - pts[i * 2 + 1])
            org.junit.Assert.assertEquals(Lut.srgbEncode(x), y, 0.005f)
        }
    }
}

class AutoExposureTest {
    @org.junit.Test fun placesLogAverageOnMiddleGrey() {
        val lums = FloatArray(1000) { if (it % 2 == 0) 0.02f else 0.08f } // geo mean 0.04
        org.junit.Assert.assertEquals(0.18f / 0.04f, AutoExposure.gainFromLums(lums), 1e-3f)
        org.junit.Assert.assertEquals(2 * 0.18f / 0.04f, AutoExposure.gainFromLums(lums, ratio = 2f), 1e-3f)
        // scale-invariant: the same scene recorded 2 stops darker gets 4× the gain → identical film exposure
        val darker = FloatArray(1000) { lums[it] / 4 }
        org.junit.Assert.assertEquals(4 * AutoExposure.gainFromLums(lums), AutoExposure.gainFromLums(darker), 1e-3f)
    }

    @org.junit.Test fun rawAndJpegPathsAgreeOnExposure() = kotlinx.coroutines.runBlocking {
        val lut = javaClass.classLoader!!.getResourceAsStream("portra400.cube").use { Lut.parseCube(it) }
        // A flat grey scene recorded at two different brightnesses develops to the same result.
        val grey1 = (0xFF shl 24) or (60 shl 16) or (60 shl 8) or 60
        val grey2 = (0xFF shl 24) or (120 shl 16) or (120 shl 8) or 120
        val a = IntArray(64 * 48) { grey1 }; val b = IntArray(64 * 48) { grey2 }
        val look = Look(grain = 0f, halation = 0f)
        Developer.processPixels(a, 64, 48, lut, look, 1, autoExposure = true)
        Developer.processPixels(b, 64, 48, lut, look, 1, autoExposure = true)
        org.junit.Assert.assertTrue(kotlin.math.abs((a[100] and 0xFF) - (b[100] and 0xFF)) <= 1)
    }
}

class SensorColorTest {
    // linear sRGB (D65) → XYZ (D50, Bradford): the inverse of XYZ_D50_TO_SRGB
    private val srgbToXyzD50 = floatArrayOf(
        0.4360747f, 0.3850649f, 0.1430804f,
        0.2225045f, 0.7168786f, 0.0606169f,
        0.0139322f, 0.0971045f, 0.7141733f,
    )

    @org.junit.Test fun forwardMatrixOfAnSrgbCameraGivesIdentity() {
        val m = SensorColor.ccm(srgbToXyzD50, srgbToXyzD50, null, null, 21, 17, floatArrayOf(1f, 1f, 1f))!!
        for (i in 0..8) org.junit.Assert.assertEquals(if (i % 4 == 0) 1f else 0f, m[i], 2e-3f)
    }

    @org.junit.Test fun desaturatedCameraGetsSaturatingMatrix() {
        // A camera whose channels overlap: camera RGB = mix of sRGB → its forward matrix = srgbToXyz · inverse(mix)
        val mix = floatArrayOf(0.7f, 0.25f, 0.05f, 0.15f, 0.7f, 0.15f, 0.05f, 0.25f, 0.7f)
        val fm = SensorColor.mul(srgbToXyzD50, SensorColor.inverse(mix)!!)
        val m = SensorColor.ccm(fm, fm, null, null, 21, 17, floatArrayOf(1f, 1f, 1f))!!
        org.junit.Assert.assertTrue("diagonal > 1", m[0] > 1.2f && m[4] > 1.2f && m[8] > 1.2f)
        // recovers a pure red seen through the overlapping channels
        val red = SensorColor.mulVec(m, SensorColor.mulVec(mix, floatArrayOf(1f, 0f, 0f)))
        org.junit.Assert.assertEquals(1f, red[0], 0.02f); org.junit.Assert.assertEquals(0f, red[1], 0.02f)
        // neutral stays neutral
        val grey = SensorColor.mulVec(m, floatArrayOf(0.5f, 0.5f, 0.5f))
        for (c in 0..2) org.junit.Assert.assertEquals(0.5f, grey[c], 1e-3f)
    }

    @org.junit.Test fun weightFollowsSceneTemperature() {
        // Colour matrices of an sRGB camera (XYZ → camera); neutral of D65 white → weight toward D65 set
        val cm = SensorColor.inverse(srgbToXyzD50)!!
        val d65Neutral = floatArrayOf(1f, 1f, 1f) // camera = sRGB; D65 white is (1,1,1) in sRGB…
        val w = SensorColor.weight(cm, cm, 21, 17, d65Neutral)
        // …which through a D50-referred matrix reads ~5000 K: between StdA (2856) and D65 (6504), nearer D65
        org.junit.Assert.assertTrue("w=$w", w in 0.6f..1f)
        org.junit.Assert.assertTrue(SensorColor.cctFromXy(0.3127f, 0.3290f) in 6400f..6600f)
        org.junit.Assert.assertTrue(SensorColor.cctFromXy(0.4476f, 0.4074f) in 2750f..2950f)
    }

    @org.junit.Test fun detectsIdentity() {
        org.junit.Assert.assertTrue(SensorColor.isIdentity(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)))
        org.junit.Assert.assertFalse(SensorColor.isIdentity(floatArrayOf(1.5f, -0.5f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)))
    }
}
