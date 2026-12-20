package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow

/** 1.5.20: preview calibration learned from the live preview, refitted over a kept set of photos. */
class CalibrationSet1520Test {
    private val gw = CalibrationSet.GW; private val gh = CalibrationSet.GH

    /** A scene on the sensor grid (landscape): smooth colour patches. */
    private fun scene(seed: Int): FloatArray {
        val r = java.util.Random(seed.toLong())
        val px = 16; val py = 12
        val patches = Array(px * py) { floatArrayOf(0.02f + r.nextFloat() * 0.5f, 0.02f + r.nextFloat() * 0.5f, 0.02f + r.nextFloat() * 0.5f) }
        return FloatArray(gw * gh * 3) { i -> val p = i / 3; val x = p % gw; val y = p / gw; patches[(y * py / gh) * px + x * px / gw][i % 3] }
    }

    /** What the phone's preview would show: more saturated (×[k] chroma) and brighter shadows, as camera codes, turned upright (90°). */
    private fun previewCodes(raw: FloatArray, k: Float = 1.3f): Triple<IntArray, Int, Int> {
        // Upright portrait: width gh, height gw (a quarter turn clockwise of the sensor image).
        val w = gh; val h = gw
        val out = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val sx = y; val sy = gh - 1 - x   // inverse of a clockwise turn
            val o = (sy * gw + sx) * 3
            val l = 0.2126f * raw[o] + 0.7152f * raw[o + 1] + 0.0722f * raw[o + 2]
            val c = IntArray(3) { ch ->
                val v = (l + (raw[o + ch] - l) * k).coerceIn(0f, 1f).toDouble().pow(0.85).toFloat()
                Math.round(Lut.srgbEncode(v) * 255f).coerceIn(0, 255)
            }
            out[y * w + x] = (0xFF shl 24) or (c[0] shl 16) or (c[1] shl 8) or c[2]
        }
        return Triple(out, w, h)
    }

    private fun sat(a: FloatArray): Double {
        var s = 0.0
        for (i in 0 until a.size / 3) { val o = i * 3; s += maxOf(a[o], a[o + 1], a[o + 2]) - minOf(a[o], a[o + 1], a[o + 2]) }
        return s / (a.size / 3)
    }

    @Test fun findsOrientationAndLearnsSaturation() {
        val dir = createTempFile("cal", "").also { it.delete(); it.mkdirs() }
        try {
            val set = CalibrationSet(dir)
            for (k in 0 until 3) {
                val raw = scene(k)
                val (codes, w, h) = previewCodes(raw)
                val (prev, match, _) = CalibrationSet.previewGrid(codes, w, h, raw)
                assertTrue("match $match", match > 0.95f)
                CalibrationSet.matchLevel(raw, prev)
                set.add("p$k", prev, raw, null, 1000L + k, 400, 6f, match)
            }
            assertEquals(3, set.list().size)
            val cal = set.fitAll()
            assertEquals(3, cal.shots)
            // The calibrated preview of a new scene is about as saturated as its RAW (the plain preview is ~30 % more).
            val raw = scene(9)
            val (codes, w, h) = previewCodes(raw)
            val (prev, _, _) = CalibrationSet.previewGrid(codes, w, h, raw)
            val out = FloatArray(prev.size); val t = FloatArray(3)
            for (i in 0 until prev.size / 3) {
                val o = i * 3
                cal.apply(prev[o], prev[o + 1], prev[o + 2], Lut.srgbEncode(prev[o]), Lut.srgbEncode(prev[o + 1]), Lut.srgbEncode(prev[o + 2]), t)
                out[o] = t[0]; out[o + 1] = t[1]; out[o + 2] = t[2]
            }
            CalibrationSet.matchLevel(raw, out)
            val before = sat(prev) / sat(raw.copyOf().also { CalibrationSet.matchLevel(it, prev) })
            val after = sat(out) / sat(raw)
            assertTrue("saturation ratio before $before after $after", before > 1.1 && abs(after - 1) < 0.05)
            // Switching photos off and removing them.
            set.setEnabled("p0", false)
            assertEquals(2, set.fitAll().shots)
            set.remove("p1")
            assertEquals(1, set.fitAll().shots)
            set.clear()
            assertEquals(0, set.list().size)
            assertEquals(0, set.fitAll().shots)
        } finally { dir.deleteRecursively() }
    }

    /** A scene with the whole tone range: patches from deep shadow to near white. */
    private fun fullScene(seed: Int): FloatArray {
        val r = java.util.Random(seed.toLong())
        val px = 16; val py = 12
        val patches = Array(px * py) {
            val y = Lut.srgbDecode(0.04f + r.nextFloat() * 0.9f)
            floatArrayOf(y * (0.3f + r.nextFloat() * 0.9f), y * (0.3f + r.nextFloat() * 0.9f), y * (0.3f + r.nextFloat() * 0.9f))
        }
        return FloatArray(gw * gh * 3) { i -> val p = i / 3; val x = p % gw; val y = p / gw; patches[(y * py / gh) * px + x * px / gw][i % 3].coerceAtMost(0.98f) }
    }

    @Test fun saysWhenTrainedAndSetsAsideOddPhotos() {
        val dir = createTempFile("cal", "").also { it.delete(); it.mkdirs() }
        try {
            val set = CalibrationSet(dir)
            fun addPair(i: Int, k: Float) {
                val raw = fullScene(100 + i)
                val (codes, w, h) = previewCodes(raw, k)
                val (prev, m, ori) = CalibrationSet.previewGrid(codes, w, h, raw)
                CalibrationSet.matchLevel(raw, prev)
                set.add("q$i", prev, raw, null, 1000L + i, 400, 6f, m, if (i % 2 == 0) 2.2f else 0.9f, ori)
            }
            for (i in 0 until 5) addPair(i, 1.3f)
            val s5 = set.train().second
            assertTrue("too few", !s5.trained && !s5.photosOk)
            assertTrue("lamp/day ${s5.lamp} ${s5.day}", s5.lamp && s5.day)
            addPair(5, 1.3f); addPair(6, 1.3f)
            val st = set.train().second
            assertTrue("tones ${st.tones} colours ${st.colours} change ${st.change}: ${st.lines()}", st.trained)
            // Two photos from a different processing don't fit the rest: the app switches them off.
            addPair(7, 2.4f); addPair(8, 2.4f)
            val st2 = set.train().second
            val off = set.list().filter { it.auto && !it.enabled }.map { it.name }.toSet()
            assertEquals("${set.list().map { "${it.name} ${it.err}" }}", setOf("q7", "q8"), off)
            assertTrue(st2.trained)
            assertEquals(st2.trained, CalibrationSet.Status.parse(st2.serialize())!!.trained)
            assertEquals(2, CalibrationSet.Status.parse(st2.serialize())!!.autoOff)
        } finally { dir.deleteRecursively() }
    }
}
