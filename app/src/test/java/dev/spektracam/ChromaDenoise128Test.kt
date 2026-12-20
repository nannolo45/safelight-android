package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random
import kotlin.math.abs
import kotlin.math.sqrt

/** 1.2.8: wavelet colour noise reduction (half resolution, noise measured per scale from the photo). */
class ChromaDenoise128Test {
    /** Blotchy colour noise like a demosaicked dim RAW: white noise blurred to blobs a few pixels wide. */
    private fun blotches(w: Int, h: Int, amp: Float, seed: Long): FloatArray {
        val r = Random(seed); val a = FloatArray(w * h) { r.nextGaussian().toFloat() }
        val b = FloatArray(w * h)
        repeat(2) {
            for (y in 0 until h) for (x in 0 until w) {
                var s = 0f; var n = 0
                for (dy in -2..2) for (dx in -2..2) { val xx = x + dx; val yy = y + dy; if (xx in 0 until w && yy in 0 until h) { s += a[yy * w + xx]; n++ } }
                b[y * w + x] = s / n
            }
            System.arraycopy(b, 0, a, 0, a.size)
        }
        val sd = sqrt(a.map { it * it }.average()).toFloat()
        return FloatArray(a.size) { a[it] / sd * amp }
    }

    /** Calibration for this test's kind of noise: unit blotchy noise in R and B, as the app does with simulated sensor noise. */
    private val calib by lazy {
        val n = 256; val ur = blotches(n, n, 1f, 77); val ub = blotches(n, n, 1f, 78)
        ChromaDenoise.calibrate({ x, y, c -> val i = y * n + x; c[0] = ur[i]; c[1] = 0f; c[2] = ub[i] }, n)
    }

    /** [sigma]: the noise amplitude the test added (the app gets it from the sensor's noise model). */
    private fun run(w: Int, h: Int, r: FloatArray, g: FloatArray, b: FloatArray, strength: Float = 1f, sigma: Float = 0.02f) = runBlocking {
        ChromaDenoise.run(w, h, strength, { x, y, c -> val i = y * w + x; c[0] = r[i]; c[1] = g[i]; c[2] = b[i] }, { _, _, _ -> sigma }, calib)
    }

    private fun std(v: List<Float>): Float { val m = v.average(); return sqrt(v.map { (it - m) * (it - m) }.average()).toFloat() }

    @Test fun blotchyColourNoiseOnGreyIsRemoved() {
        val w = 400; val h = 300
        val nr = blotches(w, h, 0.02f, 1); val nb = blotches(w, h, 0.02f, 2)
        val grey = 0.1f
        val r = FloatArray(w * h) { grey + nr[it] }; val b = FloatArray(w * h) { grey + nb[it] }; val g = FloatArray(w * h) { grey }
        val p = run(w, h, r, g, b)
        val before = std((0 until w * h).map { r[it] - (0.2126f * r[it] + 0.7152f * g[it] + 0.0722f * b[it]) })
        val o = FloatArray(2); val after = ArrayList<Float>(); val mean = ArrayList<Float>()
        for (y in 0 until h) for (x in 0 until w) { p.at(x, y, o); after += o[0]; mean += o[0] }
        println("NOISE FACTOR ${before / std(after)}")
        // 1.5.13: lighter colour noise reduction (SCALE 0.5): ÷3 instead of ÷4.
        assertTrue("colour noise ÷ ${before / std(after)}", std(after) < before / 3)
        assertEquals(0.0, mean.average(), 0.002)    // grey stays grey
    }

    @Test fun aColourEdgeSurvives() {
        // Left half red-ish, right half blue-ish, same brightness, with blotchy noise on top.
        val w = 400; val h = 200
        val nr = blotches(w, h, 0.01f, 3)
        val r = FloatArray(w * h); val g = FloatArray(w * h); val b = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x; val left = x < w / 2
            r[i] = (if (left) 0.2f else 0.05f) + nr[i]; b[i] = if (left) 0.05f else 0.2f; g[i] = 0.1f
        }
        val p = run(w, h, r, g, b, sigma = 0.01f)
        val o = FloatArray(2)
        fun avgDr(x: Int): Float { var s = 0f; for (y in 20 until h - 20) { p.at(x, y, o); s += o[0] }; return s / (h - 40) }
        val far = avgDr(40) - avgDr(w - 40)
        val p0 = run(w, h, r, g, b, 0f, sigma = 0.01f)
        val prof = (1..10).joinToString(" ") { d -> val q = p0.let { pp -> var s1 = 0f; var s2 = 0f; for (y in 20 until h - 20) { pp.at(w / 2 - d, y, o); s1 += o[0]; pp.at(w / 2 + d - 1, y, o); s2 += o[0] }; (s1 - s2) / (h - 40) }; "%d:%.2f/%.2f".format(d, q / far, (avgDr(w / 2 - d) - avgDr(w / 2 + d - 1)) / far) }
        println("EDGE PROFILE (binned only / denoised): " + prof)
        val near = avgDr(w / 2 - 4) - avgDr(w / 2 + 3)
        // Half-resolution binning alone keeps 0.99 four pixels out; the denoised edge keeps ~0.8 there (the old 8×8-block
        // colour pull blended colour over 8–16 px in dim areas).
        assertTrue("edge kept ${near / far}", near / far > 0.75f)
    }

    @Test fun cleanColourDetailIsLeftAlone() {
        // Fine colour stripes 8 px wide in a photo with a little noise: they are far above it and stay.
        val w = 256; val h = 128
        val r = FloatArray(w * h) { i -> if ((i % w) / 8 % 2 == 0) 0.3f else 0.1f }; val g = FloatArray(w * h) { 0.15f }; val b = FloatArray(w * h) { 0.15f }
        val p = run(w, h, r, g, b, sigma = 0.005f)
        val o = FloatArray(2); var lo = 1f; var hi = -1f
        for (x in 16 until w - 16) { p.at(x, 64, o); lo = minOf(lo, o[0]); hi = maxOf(hi, o[0]) }
        assertTrue("stripes kept ${hi - lo}", hi - lo > 0.12f)
    }

    @Test fun strengthZeroOnlyBins() {
        val w = 64; val h = 64
        val r = FloatArray(w * h) { 0.2f }; val g = FloatArray(w * h) { 0.1f }; val b = FloatArray(w * h) { 0.05f }
        val p = run(w, h, r, g, b, 0f)
        val o = FloatArray(2); p.at(30, 30, o)
        val lum = 0.2126f * 0.2f + 0.7152f * 0.1f + 0.0722f * 0.05f
        assertEquals(0.2f - lum, o[0], 1e-5f); assertEquals(0.05f - lum, o[1], 1e-5f)
    }

    /**
     * Not a check: when a dump of the user's photo is present (sandbox only: width, height, then linear R, G, B planes as
     * little-endian floats), write the cleaned colour differences (dr, db at full resolution) next to it for a preview.
     */
    @Test fun previewOnUsersPhoto() {
        val f = File("/home/claude/noise/photo.f32"); if (!f.exists()) return
        val bb = java.nio.ByteBuffer.wrap(f.readBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val w = bb.int; val h = bb.int; val n = w * h
        val r = FloatArray(n) { bb.float }; val g = FloatArray(n) { bb.float }; val b = FloatArray(n) { bb.float }
        // The photo is already through the film look, so its colour noise is measured roughly: std of R−Y high-pass in a flat wall.
        val p = run(w, h, r, g, b, sigma = System.getProperty("previewSigma")?.toFloat() ?: 0.05f)
        val out = java.nio.ByteBuffer.allocate(8 * n).order(java.nio.ByteOrder.LITTLE_ENDIAN); val o = FloatArray(2)
        val db = FloatArray(n)
        for (y in 0 until h) for (x in 0 until w) { p.at(x, y, o); out.putFloat(o[0]); db[y * w + x] = o[1] }
        for (v in db) out.putFloat(v)
        File("/home/claude/noise/out/chroma.f32").writeBytes(out.array())
    }
}
