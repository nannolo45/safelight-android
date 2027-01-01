package dev.spektracam

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.util.Random
import kotlin.math.pow

/** 1.5.206 (Tom, 1 Jan): the light viewfinder's correction toward the RAW ([ViewMatch], [RawGrid]). */
class ViewMatch15206Test {
    private val w = ViewMatch.GW; private val h = ViewMatch.GH

    /** Patches of many colours and tones over a slow gradient, linear. */
    private fun scene(rnd: Random = Random(3)): FloatArray {
        val out = FloatArray(w * h * 3)
        for (by in 0 until 6) for (bx in 0 until 8) {
            val y = 2f.pow(-7f + 7f * rnd.nextFloat()); val c = FloatArray(3) { 0.5f + rnd.nextFloat() }
            for (j in 0 until 8) for (i in 0 until 8) for (k in 0..2)
                out[((by * 8 + j) * w + bx * 8 + i) * 3 + k] = (y * c[k] * (0.9f + 0.2f * i / 8f)).coerceAtMost(0.95f)
        }
        return out
    }

    /** A made-up phone: saturating matrix, contrasty tone curve, brighter overall, 8-bit codes. */
    private fun phone(raw: FloatArray, gain: Float = 1.3f): FloatArray {
        val m = floatArrayOf(1.2f, -0.12f, -0.08f, -0.1f, 1.18f, -0.08f, -0.05f, -0.15f, 1.2f)
        return FloatArray(raw.size) { o ->
            val i = o / 3 * 3; val c = o % 3
            val l = ((m[c * 3] * raw[i] + m[c * 3 + 1] * raw[i + 1] + m[c * 3 + 2] * raw[i + 2]) * gain).coerceIn(0f, 1f)
            val e = Lut.srgbEncode(l); val s = e + 0.35f * (e * e * (3 - 2 * e) - e)
            Developer.DEC[Math.round(s * 255f).coerceIn(0, 255)]
        }
    }

    @Test fun findsToneCurveAndColoursOfAPhone() {
        val raw = scene(); val p = phone(raw)
        val before = ViewMatch.error(ViewMatch.identity(), p, raw, w, h)
        val fit = ViewMatch.fit(p, raw, w, h, ViewMatch.identity())!!
        val after = ViewMatch.error(fit, p, raw, w, h)
        assertTrue("from $before to $after levels", before > 10f && after < 2.5f)
        // The renderer's table and matrix say the same as [apply].
        val t = fit.decode(); val m = fit.matrix().matrix; val k = 120
        val lin = FloatArray(3) { Developer.DEC[k] }; val a = fit.apply(lin)
        for (c in 0..2) assertEquals(a[c], (m[c * 3] + m[c * 3 + 1] + m[c * 3 + 2]) * t.lin[0][k], 1e-4f)
        for (i in 1..255) assertTrue(t.lin[0][i] >= t.lin[0][i - 1])
    }

    @Test fun aWallOnlyTeachesItsOwnTone() {
        val start = ViewMatch.start("CPH2207", false, true)!!
        val p = FloatArray(w * h * 3) { 0.2f + 0.01f * ((it / 3) % 7) }
        val raw = start.apply(p)
        val fit = ViewMatch.fit(p, raw, w, h, start)!!
        for (k in 0 until ViewMatch.NODES) assertEquals(start.curve[k], fit.curve[k], 0.03f)
        assertArrayEquals(start.m, fit.m, 0.03f)
    }

    @Test fun keepsBrightnessShiftAndStorage() {
        val raw = scene(); val p = phone(raw)
        val a = ViewMatch.identity(); val b = ViewMatch(FloatArray(ViewMatch.NODES) { 0.5f }, a.m)
        assertEquals(0.5f, ViewMatch.level(b, p) - ViewMatch.level(a, p), 1e-3f)
        val r = ViewMatch.parse(b.serialize())!!
        assertArrayEquals(b.curve, r.curve, 0f)
        assertNull(ViewMatch.parse("1,2")); assertNull(ViewMatch.parse(null))
        assertNull(ViewMatch.parse((List(ViewMatch.NODES) { 9f } + a.m.toList()).joinToString(",")))
        assertNull("another phone starts without values", ViewMatch.start("Pixel", false, true))
        for (f in 0..3) assertArrayEquals(raw, ViewMatch.flip(ViewMatch.flip(raw, w, h, f), w, h, f), 0f)
    }

    /** The RAW on the grid: right way up, black level, gains, shading, matrix and the clip rule of the RAW viewfinder. */
    @Test fun rawGridIsUprightAndDeveloped() {
        val sw = 1024; val sh = 768; val stride = sw + 16
        val cfa = intArrayOf(2, 1, 1, 0) // BGGR, as on Tom's phone
        // Sensor picture: red grows to the right, blue downwards, green even.
        fun lin(c: Int, x: Int, y: Int) = when (c) { 0 -> 0.1f + 0.3f * x / sw; 2 -> 0.1f + 0.3f * y / sh; else -> 0.2f }
        val gains = floatArrayOf(2f, 1f, 1f, 1.6f) // by position: blue, green, green, red
        val shade = FloatArray(2 * 2 * 4) { 1.25f }
        val data = java.nio.ShortBuffer.allocate(stride * sh)
        for (y in 0 until sh) for (x in 0 until sw) { val p = (y and 1) * 2 + (x and 1)
            data.put(y * stride + x, (64 + lin(cfa[p], x, y) / gains[p] / 1.25f * 959f).toInt().toShort()) }
        val meta = RawMeta(FloatArray(4) { 64f }, 1023f, gains, floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), shade, 2, 2, "k")
        for ((ori, front) in listOf(90 to false, 270 to true)) {
            val g = RawGrid.sample(data, sw, sh, stride, meta, cfa, ori, front)
            for (gy in listOf(0, 20, 47)) for (gx in listOf(0, 30, 63)) {
                val (sx, sy) = FaceMap.toSensor((gx + 0.5f) / w, (gy + 0.5f) / h, ori, front)
                val o = (gy * w + gx) * 3
                assertEquals(lin(0, (sx * sw).toInt(), 0), g[o], 0.006f)
                assertEquals(0.2f, g[o + 1], 0.004f)
                assertEquals(lin(2, 0, (sy * sh).toInt()), g[o + 2], 0.006f)
            }
        }
        // Everything clipped: neutral, at the weakest channel's clip.
        for (i in 0 until data.capacity()) data.put(i, 1023)
        val c = RawGrid.sample(data, sw, sh, stride, meta, cfa, 90, false)
        for (k in 0..2) assertEquals(1.25f, c[k], 1e-3f)
    }

    /**
     * Tom's training photos of 11 Dec (TRAIN_DIR, not in the repository): the phone's stream against the RAW through a film,
     * with the calibration 1.5.204 really had (taught with the RAW viewfinder's log picture), with the start values, live.
     */
    @Test fun probe() {
        val root = System.getenv("TRAIN_DIR"); Assume.assumeTrue(root != null)
        fun pair(f: File) = java.io.DataInputStream(f.inputStream().buffered()).use { i -> i.readInt(); val n = i.readInt() * i.readInt() * 3
            FloatArray(n) { i.readFloat() } to FloatArray(n) { i.readFloat() } }
        val lut = File("src/main/assets/" + Luts.assetPath("portra400", false)).inputStream().use { Lut.parseBin(it) }
        val look = Recipe(base = "portra400").toLook(0f).copy(grain = 0f, halation = 0f)
        /** As the viewfinder: metered, then through the film. */
        fun film(l: FloatArray, iw: Int, ih: Int, stretch: Boolean, gain: Float? = null): Pair<IntArray, Float> {
            val lum = FloatArray(iw * ih) { (0.2126f * l[it * 3] + 0.7152f * l[it * 3 + 1] + 0.0722f * l[it * 3 + 2]).coerceAtMost(1f) }
            val g = gain ?: AutoExposure.gainFromLums(lum, sceneEv = 7f)
            val proc = LookProcessor(lut, look, 0, iw, ih, null); val f = FloatArray(3); val hc = FloatArray(3)
            return IntArray(iw * ih) { i ->
                hc[0] = l[i * 3]; hc[1] = l[i * 3 + 1]; hc[2] = l[i * 3 + 2]
                if (stretch) Developer.highlights(hc[0], hc[1], hc[2], hc)
                proc.shade(hc[0] * g, hc[1] * g, hc[2] * g, 0f, 0f, 0f, i % iw, i / iw, f)
            } to g
        }
        fun cal(c: Calibration, p: FloatArray): FloatArray { val o = FloatArray(p.size); val t = FloatArray(3)
            for (i in 0 until p.size / 3) { val k = i * 3; c.apply(p[k], p[k + 1], p[k + 2], Lut.srgbEncode(p[k]), Lut.srgbEncode(p[k + 1]), Lut.srgbEncode(p[k + 2]), t); t.copyInto(o, k) }; return o }
        for (cam in listOf("back", "front")) {
            val fs = File(root, "caln7_$cam").listFiles { f -> f.name.endsWith(".pair") }!!.sorted()
            val ps = fs.map { pair(it) }
            // 1.5.115–1.5.204: the "preview" of a pair was the RAW viewfinder's log picture, read as sRGB.
            val bad = ps.map { (_, r) -> val q = FloatArray(r.size) { Developer.DEC[Math.round(NegLog.code(r[it]) * 255f)] }; val m = r.copyOf(); CalibrationSet.matchLevel(m, q); q to m }
            fun all(x: List<FloatArray>) = FloatArray(x.sumOf { it.size }).also { a -> var o = 0; for (v in x) { v.copyInto(a, o); o += v.size } }
            val was = Calibration.fit(all(bad.map { it.second }), all(bad.map { it.first }), ps.size * w * h)!!
            println("$cam: taught wrongly: curve " + was.curve.joinToString(" ") { "%.2f".format(it) })
            val start = ViewMatch.start("CPH2207", cam == "front", true)!!
            val sums = Array(4) { FloatArray(2) }; val sheet = ArrayList<List<IntArray>>()
            for ((n, pr) in ps.withIndex()) {
                val (p, r) = pr
                val fit = ViewMatch.fit(p, r, w, h, start); assertNotNull(fit)
                val even = ViewMatch.evenness(r, w, h); val want = film(r, w, h, false).first
                val shown = listOf(cal(was, p) to true, p to true, start.apply(p) to false, fit!!.apply(p) to false)
                val line = shown.mapIndexed { k, (l, s) ->
                    val got = film(l, w, h, s).first; val e = ArrayList<Int>()
                    for (i in got.indices) if (even[i] > 0.3f) e += intArrayOf(16, 8, 0).maxOf { b -> Math.abs(((got[i] shr b) and 255) - ((want[i] shr b) and 255)) }
                    e.sort(); sums[k][0] += e[e.size / 2].toFloat() / ps.size; sums[k][1] += e[e.size * 9 / 10].toFloat() / ps.size
                    "${e[e.size / 2]}/${e[e.size * 9 / 10]}"
                }
                println("  ${fs[n].name} " + line.joinToString("  "))
                sheet += listOf(film(shown[0].first, w, h, true).first, film(shown[3].first, w, h, false).first, want)
            }
            println("$cam, levels off after Portra 400 (half of the even parts within / nine in ten): 1.5.204 %.1f/%.1f · uncorrected %.1f/%.1f · start values %.1f/%.1f · live %.1f/%.1f".format(
                *sums.flatMap { it.toList() }.toTypedArray()))
            // One row of pictures a photo: as 1.5.204, as now, the RAW.
            File("build/viewmatch").mkdirs()
            File("build/viewmatch/$cam.ppm").outputStream().buffered().use { o ->
                o.write("P6 ${3 * w} ${sheet.size * h} 255\n".toByteArray())
                for (row in sheet) for (y in 0 until h) for (px in row) for (x in 0 until w) { val c = px[y * w + x]; o.write(c shr 16); o.write(c shr 8); o.write(c) }
            }
        }
    }
}
