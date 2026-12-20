package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class RawDeveloperTest {
    private val lut = javaClass.classLoader!!.getResourceAsStream("portra400.cube").use { Lut.parseCube(it) }
    private val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    /** Mosaic a linear camera-RGB function into a 10-bit RAW frame. */
    private fun frame(
        w: Int, h: Int, arrangement: Int, gains: FloatArray = floatArrayOf(1f, 1f, 1f, 1f),
        shading: RawFrame.Shading? = null, rgb: (Int, Int) -> FloatArray,
    ): RawFrame {
        val colors = RawFrame.cfaColors(arrangement)
        val black = 64f; val white = 1023f
        val data = ShortArray(w * h) { i ->
            val x = i % w; val y = i / w
            val c = colors[(y and 1) * 2 + (x and 1)]
            val v = rgb(x, y)[c].coerceIn(0f, 1f)
            Math.round(black + v * (white - black)).toShort()
        }
        return RawFrame(w, h, data, colors, FloatArray(4) { black }, white, gains, identity, shading)
    }

    @Test fun cfaTablesAgree() {
        for (a in 0..3) {
            val colors = RawFrame.cfaColors(a)
            val rggb = RawFrame.rggbIndex(a)
            for (p in 0..3) assertEquals(colors[p], intArrayOf(0, 1, 1, 2)[rggb[p]])
        }
    }

    @Test fun flatColourSurvivesDemosaicForEveryPattern() = runBlocking {
        for (a in 0..3) {
            val fr = frame(16, 12, a) { _, _ -> floatArrayOf(0.4f, 0.2f, 0.1f) }
            val cfa = RawDeveloper.normalise(fr)
            val out = FloatArray(3)
            for ((x, y) in listOf(0 to 0, 1 to 0, 0 to 1, 7 to 5, 8 to 6, 15 to 11, 14 to 10)) {
                RawDeveloper.demosaic(cfa, fr.cfaColor, 16, 12, x, y, out)
                assertEquals("pattern $a ($x,$y) R", 0.4f, out[0], 3e-3f)
                assertEquals("pattern $a ($x,$y) G", 0.2f, out[1], 3e-3f)
                assertEquals("pattern $a ($x,$y) B", 0.1f, out[2], 3e-3f)
            }
        }
    }

    @Test fun smoothGradientDemosaicsAccurately() = runBlocking {
        val w = 64; val h = 48
        val fn = { x: Int, y: Int -> floatArrayOf(0.1f + 0.008f * x, 0.2f + 0.005f * y, 0.05f + 0.004f * (x + y)) }
        val fr = frame(w, h, 0, rgb = fn)
        val cfa = RawDeveloper.normalise(fr)
        val out = FloatArray(3)
        var maxErr = 0f
        for (y in 2 until h - 2) for (x in 2 until w - 2) {
            RawDeveloper.demosaic(cfa, fr.cfaColor, w, h, x, y, out)
            val exp = fn(x, y)
            for (c in 0..2) maxErr = maxOf(maxErr, abs(out[c] - exp[c]))
        }
        assertTrue("max demosaic error $maxErr", maxErr < 4e-3f)
    }

    @Test fun neutralGreyMatchesDirectLutLookup() = runBlocking {
        val fr = frame(32, 24, 2) { _, _ -> floatArrayOf(0.18f, 0.18f, 0.18f) }
        val look = Look(grain = 0f, halation = 0f)
        val res = RawDeveloper.develop(fr, lut, look, 1, normOverride = 1f)
        val f = FloatArray(3)
        val e = Lut.encodeIn(0.18f * look.lutGain())
        lut.sample(e, e, e, f)
        val p = res.pixels[12 * 32 + 16]
        val got = intArrayOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF)
        for (c in 0..2) assertTrue("ch $c got ${got[c]} want ${f[c] * 255}", abs(got[c] - f[c] * 255f) <= 1.5f)
    }

    @Test fun clippedHighlightsStayNeutral() = runBlocking {
        val gains = floatArrayOf(2.0f, 1.0f, 1.0f, 1.7f) // RGGB: R, G, G, B
        val fr = frame(16, 12, 0, gains) { _, _ -> floatArrayOf(1f, 1f, 1f) }
        val cfa = RawDeveloper.normalise(fr)
        val out = FloatArray(3)
        RawDeveloper.demosaic(cfa, fr.cfaColor, 16, 12, 8, 6, out)
        assertEquals(out[1], out[0], 1e-4f)
        assertEquals(out[1], out[2], 1e-4f)
    }

    @Test fun lensShadingIsApplied() = runBlocking {
        val sh = RawFrame.Shading(2, 2, FloatArray(16) { 2f })
        val fr = frame(8, 8, 0, shading = sh) { _, _ -> floatArrayOf(0.1f, 0.1f, 0.1f) }
        val cfa = RawDeveloper.normalise(fr)
        assertEquals(0.2f, cfa[3 * 8 + 3], 2e-3f)
    }

    @Test fun exposureMatchingUsesMidtoneMedian() {
        val mw = 16; val mh = 12
        val block = FloatArray(mw * mh * 3) { 0.1f }
        val jpeg = FloatArray(32 * 24) { 0.2f }
        assertEquals(2f, RawDeveloper.matchExposure(block, mw, mh, jpeg, 32, 24), 1e-3f)
        // no JPEG: log-average to middle grey
        assertEquals(1.8f, RawDeveloper.matchExposure(block, mw, mh, null, 0, 0), 1e-3f)
    }
}

class OrientTest {
    /** Reference: rotate clockwise by 90° steps, then mirror horizontally, on an explicit grid. */
    private fun reference(w: Int, h: Int, rot: Int, mirror: Boolean): IntArray {
        var grid = Array(h) { y -> IntArray(w) { x -> y * w + x } }
        repeat(rot / 90) {
            val gh = grid.size; val gw = grid[0].size
            grid = Array(gw) { ny -> IntArray(gh) { nx -> grid[gh - 1 - nx][ny] } }
        }
        if (mirror) grid = Array(grid.size) { y -> grid[y].reversedArray() }
        return grid.flatMap { it.toList() }.toIntArray()
    }

    @org.junit.Test fun matchesExplicitRotation() {
        val w = 5; val h = 3
        for (rot in listOf(0, 90, 180, 270)) for (mirror in listOf(false, true)) {
            val o = RawDeveloper.Orient(w, h, rot, mirror)
            val out = IntArray(w * h)
            for (y in 0 until h) for (x in 0 until w) out[o.index(x, y)] = y * w + x
            org.junit.Assert.assertArrayEquals("rot $rot mirror $mirror", reference(w, h, rot, mirror), out)
        }
    }
}

class ShadowNoiseTest {
    @org.junit.Test fun noiseAroundBlackAveragesToBlack() = kotlinx.coroutines.runBlocking {
        val w = 64; val h = 48
        val rnd = java.util.Random(3)
        // pure black scene with ±6 DN read noise around the black level of 64 (10-bit)
        val data = ShortArray(w * h) { Math.round(64 + rnd.nextGaussian() * 6).toInt().coerceAtLeast(0).toShort() }
        val fr = RawFrame(w, h, data, RawFrame.cfaColors(3), FloatArray(4) { 64f }, 1023f,
            floatArrayOf(2.7f, 1f, 1f, 1.05f), floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), null)
        val cfa = RawDeveloper.normalise(fr)
        val out = FloatArray(3); var sum = 0.0; var n = 0
        for (y in 2 until h - 2) for (x in 2 until w - 2) { RawDeveloper.demosaic(cfa, fr.cfaColor, w, h, x, y, out); sum += out[1]; n++ }
        val mean = sum / n
        // clipping at 0 before averaging would give ≈ +0.0025 (0.4σ); unbiased stays ≈ 0
        org.junit.Assert.assertTrue("mean $mean", kotlin.math.abs(mean) < 0.0008)
    }
}

class FlareTest {
    @org.junit.Test fun recoversIspBlackOffset() {
        val mw = 40; val mh = 30; val rnd = java.util.Random(5)
        val block = FloatArray(mw * mh * 3); val jpeg = FloatArray(mw * mh)
        val g = 3f; val flare = 0.002f
        for (i in 0 until mw * mh) {
            val scene = Math.exp(rnd.nextGaussian() * 1.6 - 3.0).toFloat()   // linear, wide range incl. deep shadows
            for (c in 0..2) block[i * 3 + c] = scene + flare
            jpeg[i] = (g * scene).coerceAtMost(1f)
        }
        val est = RawDeveloper.estimateFlare(block, mw, mh, jpeg, mw, mh)
        org.junit.Assert.assertEquals(flare, est, 0.0004f)
        // no offset → nothing subtracted
        for (i in 0 until mw * mh) for (c in 0..2) block[i * 3 + c] -= flare
        org.junit.Assert.assertEquals(0f, RawDeveloper.estimateFlare(block, mw, mh, jpeg, mw, mh), 0.0003f)
    }
}

/** 1.3.12: a dark tungsten-lit room (Tom, ISO 6400): the phone JPEG's toe must not be taken for flare. */
class DarkRoomFlareTest {
    @org.junit.Test fun jpegToeIsNotFlare_andWarmthIsKept() {
        val mw = 60; val mh = 45; val rnd = java.util.Random(7)
        val block = FloatArray(mw * mh * 3); val jpeg = FloatArray(mw * mh)
        val g = 15f; val toe = 0.015f
        val lums = FloatArray(mw * mh)
        for (i in 0 until mw * mh) {
            val scene = Math.exp(rnd.nextGaussian() * 1.3 - 5.5).toFloat()   // median ≈ 0.004: a near-dark room
            // warm light the phone's AWB left warm: R > G > B
            block[i * 3] = scene * 1.25f; block[i * 3 + 1] = scene; block[i * 3 + 2] = scene * 0.6f
            lums[i] = 0.2126f * block[i * 3] + 0.7152f * block[i * 3 + 1] + 0.0722f * block[i * 3 + 2]
            jpeg[i] = (kotlin.math.max(0f, g * lums[i] - toe) / (1f - toe)).coerceAtMost(1f)   // HAL toe crushes the darks
        }
        val med = lums.copyOf().also { it.sort() }[lums.size / 2]
        val est = RawDeveloper.estimateFlare(block, mw, mh, jpeg, mw, mh)
        org.junit.Assert.assertTrue("flare $est vs median $med", est <= 0.1f * med + 1e-7f)
        // The median wall keeps its colour: R/B changes by under 15 %.
        val rb0 = 1.25f / 0.6f; val rb1 = (1.25f * med - est) / (0.6f * med - est)
        org.junit.Assert.assertTrue("R/B $rb0 → $rb1", rb1 / rb0 < 1.15f)
    }
}

class AeBlackTest {
    @org.junit.Test fun crushedBlacksDontShiftExposure() {
        val n = 1000; val r = java.util.Random(9)
        val base = FloatArray(n) { Math.exp(r.nextGaussian() * 1.2 - 2.0).toFloat() }
        val zero = base.copyOf(); val tiny = base.copyOf()
        for (i in 0 until n / 4) { zero[i] = 0f; tiny[i] = 0.003f }   // a quarter of the frame is black
        val gz = AutoExposure.gainFromLums(zero); val gt = AutoExposure.gainFromLums(tiny)
        org.junit.Assert.assertTrue("$gz vs $gt", Math.abs(Math.log(gz / gt.toDouble()) / Math.log(2.0)) < 0.35)
    }
}

class NoiseReducerTest {
    private fun frame(s: Float, o: Float) = RawFrame(16, 16, ShortArray(256), RawFrame.cfaColors(0), FloatArray(4), 1023f,
        floatArrayOf(1f, 1f, 1f, 1f), floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), null).also { it.noiseS = s; it.noiseO = o }

    @org.junit.Test fun shadowsSmoothedAndUnbiased_brightPixelsKept() {
        val mw = 4; val mh = 4
        val dark = FloatArray(mw * mh * 3) { 0.004f }
        val rnd = java.util.Random(1)
        val nr = RawDeveloper.NoiseReducer(frame(0.01f, 2.7e-5f), dark, mw, mh, 8)
        var sum = 0.0; var sq = 0.0; var csq = 0.0; val n = 4000
        val px = FloatArray(3)
        repeat(n) {
            for (c in 0..2) px[c] = 0.004f + rnd.nextGaussian().toFloat() * 0.008f
            nr.apply(5, 5, px)
            val y = 0.2126 * px[0] + 0.7152 * px[1] + 0.0722 * px[2]
            sum += y; sq += (y - 0.004) * (y - 0.004); csq += (px[2] - y) * (px[2] - y)
        }
        org.junit.Assert.assertEquals(0.004, sum / n, 0.0005)
        org.junit.Assert.assertTrue("luma σ ${Math.sqrt(sq / n)}", Math.sqrt(sq / n) < 0.003)
        org.junit.Assert.assertTrue("chroma σ ${Math.sqrt(csq / n)}", Math.sqrt(csq / n) < 0.002)
        // bright, low-noise pixel keeps its own detail and colour
        val bright = FloatArray(mw * mh * 3) { 0.5f }
        val nr2 = RawDeveloper.NoiseReducer(frame(1.7e-4f, 1.6e-7f), bright, mw, mh, 8)
        val p = floatArrayOf(0.6f, 0.45f, 0.4f); nr2.apply(5, 5, p)
        org.junit.Assert.assertArrayEquals(floatArrayOf(0.6f, 0.45f, 0.4f), p, 0.003f)
    }
}

/** 1.3.14: the noise floor of a pushed dark frame (Tom's lavender veil) comes out; normal frames are untouched. */
class BlackFloorTest {
    @org.junit.Test fun floorOnlyWhenPushed_andNeverMoreThanHalfTheMedian() {
        val n = 3072; val r = java.util.Random(3)
        val rgb = FloatArray(n * 3)
        for (i in 0 until n) {
            val scene = if (i < n / 10) 0f else Math.exp(r.nextGaussian() * 1.0 - 5.0).toFloat()
            rgb[i * 3] = scene * 1.3f + 0.002f; rgb[i * 3 + 1] = scene + 0.002f; rgb[i * 3 + 2] = scene * 0.6f + 0.004f  // bluish floor
        }
        val none = AutoExposure.blackFloor(rgb, n, 1f)
        org.junit.Assert.assertArrayEquals(floatArrayOf(0f, 0f, 0f), none, 0f)
        val f = AutoExposure.blackFloor(rgb, n, 8f)
        // 1.4.1: neutral: the smallest channel floor from all three, so dark frames don't change colour.
        for (c in 0..2) org.junit.Assert.assertEquals(0.002f, f[c], 0.0003f)
        // A low-contrast frame (fog) keeps at least half of every channel's median.
        val fog = FloatArray(n * 3) { 0.05f + 0.001f * (it % 7) }
        val ff = AutoExposure.blackFloor(fog, n, 16f)
        for (c in 0..2) org.junit.Assert.assertTrue(ff[c] <= 0.5f * 0.053f)
    }
}
