package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 1.3.9: log-input film LUTs (spektrafilm 0.3.4), print and scan finish, phone highlight handling. */
class Film139Test {
    private fun load(id: String, p3: Boolean, fin: String) =
        File("src/main/assets/" + Luts.assetPath(id, p3, fin)).inputStream().use { Lut.parseBin(it) }

    @Test fun encodingRoundTripsAndIsMonotonic() {
        var prev = -1f
        for (i in 0..2000) {
            val l = 0.18f * Math.pow(2.0, -14.0 + i * 0.01).toFloat()
            val c = Lut.encodeIn(l)
            assertTrue("monotonic at $l", c >= prev)
            prev = c
            if (c < 1f) assertEquals(l, Lut.decodeIn(c), l * 1e-3f)
        }
        assertEquals(0f, Lut.encodeIn(0f), 0f)
        assertEquals(0.5f, Lut.encodeIn(0.18f * Math.pow(2.0, -0.5).toFloat()), 1e-5f)
        assertEquals(1f, Lut.encodeIn(100f), 0f)
    }

    @Test fun everyStockLoadsInBothFinishesAndSpaces() {
        val f = FloatArray(3)
        for (b in FILM_BASES) for (p3 in listOf(false, true)) for (fin in listOf(Luts.FINISH_SCAN, Luts.FINISH_PRINT)) {
            val lut = load(b.id, p3, fin)
            assertEquals(33, lut.size)
            assertTrue(lut.film)
            // Mid-grey lands near mid-grey (sRGB 0.46 ± 0.06), and the grey axis only ever gets brighter.
            val m = Lut.encodeIn(0.18f)
            lut.sample(m, m, m, f)
            assertTrue("${b.id} $fin p3=$p3 mid ${f[1]}", f[1] in 0.38f..(if (isSlide(b.id)) 0.56f else 0.54f))
            var prev = -1f
            for (i in 0..64) { val c = i / 64f; lut.sample(c, c, c, f); assertTrue("${b.id} $fin grey axis at $c", f[1] >= prev - 2e-3f); prev = f[1] }
        }
    }

    /** 1.3.10: the lab-scan finish is set from Tom's own scans: neutral black ≈ 22/255, white reached ≈ 3 stops over mid-grey. */
    @Test fun scanFinishMatchesTheScanTargets() {
        val f = FloatArray(3)
        for (b in FILM_BASES.filter { !isSlide(it.id) }) {
            val lut = load(b.id, false, Luts.FINISH_SCAN)
            lut.sample(0f, 0f, 0f, f)
            for (c in 0..2) assertEquals("${b.id} black ch $c", 0.085f, f[c], 0.01f)
            val w = Lut.encodeIn(0.18f * 16f)
            lut.sample(w, w, w, f)
            assertTrue("${b.id} white at +4 stops ${f[1]}", f[1] > 0.97f)
            val m = Lut.encodeIn(0.18f)
            lut.sample(m, m, m, f)
            assertEquals("${b.id} mid", 0.50f, f[1], 0.02f)
        }
    }

    @Test fun phoneHighlightsKeepMidtonesAndFadeClippedColourToWhite() {
        val o = FloatArray(3)
        Developer.highlights(0.3f, 0.2f, 0.1f, o)
        assertEquals(0.3f, o[0], 0f); assertEquals(0.2f, o[1], 0f); assertEquals(0.1f, o[2], 0f)
        // The phone's white lands one stop higher.
        Developer.highlights(1f, 1f, 1f, o)
        assertEquals(Developer.HL_WHITE, o[1], 1e-5f)
        // A pixel with its red clipped turns neutral; a bright but unclipped colour keeps most of its colour.
        Developer.highlights(1f, 0.7f, 0.4f, o)
        assertEquals(o[0], o[1], 1e-5f); assertEquals(o[0], o[2], 1e-5f)
        Developer.highlights(0.8f, 0.5f, 0.2f, o)
        assertTrue(o[2] / o[0] < 0.3f)
        // Continuous and increasing along grey.
        var prev = 0f
        for (i in 0..1000) { Developer.highlights(i / 1000f, i / 1000f, i / 1000f, o); assertTrue(o[1] >= prev); prev = o[1] }
    }

    /** 1.3.11: colour stocks are two-stage (negative density, then print or scan); the chain stays inside the density range. */
    /** 1.4.0: slides are scanned as transparencies: deep black, the clear film as white ≈ 2½ stops over mid-grey. */
    @Test fun slidesHaveDeepBlacksAndAShortScale() {
        val f = FloatArray(3)
        for (st in STOCKS.filter { it.slide }) for (fin in listOf(Luts.FINISH_SCAN, Luts.FINISH_PRINT)) {
            val lut = load(st.id, false, fin)
            lut.sample(0f, 0f, 0f, f)
            // 1.4.7: B&W reversal (Tri-X 7266) has a lower maximum density than the colour slides.
            for (c in 0..2) assertTrue("${st.id} black ${f[c]}", f[c] < if (st.id in BW_STOCKS) 0.06f else 0.04f)
            val w = Lut.encodeIn(0.18f * 8f)
            lut.sample(w, w, w, f)
            // 1.5.189: Kodachrome 25 has the longer shoulder of the two (0.896 at +3).
            assertTrue("${st.id} white at +3 ${f[1]}", f[1] > if (st.id == "kodachrome25") 0.88f else 0.9f)
        }
    }

    /** 1.4.0: + print warmth makes the picture warmer on a negative and on a slide alike; push raises contrast. */
    @Test fun developmentMovesTheRightWay() {
        for (id in listOf("portra400", "velvia100")) {
            val l = load(id, false, Luts.FINISH_SCAN)
            val m = Lut.encodeIn(0.18f)
            val base = FloatArray(3); l.sample(m, m, m, base)
            val dv = l.develop(0f, 1f, 0f)!!
            val d = FloatArray(3); l.sampleOwn(m, m, m, d); l.applyDevelop(dv, d)
            val warm = FloatArray(3); l.print!!.sample(d[0], d[1], d[2], warm)
            assertTrue("$id warmer: ${warm.toList()} vs ${base.toList()}", warm[0] - warm[2] > base[0] - base[2] + 0.03f)
            fun spread(dv: FloatArray?): Float {
                val a = FloatArray(3); val b = FloatArray(3)
                val lo = Lut.encodeIn(0.18f / 4f); val hi = Lut.encodeIn(0.18f * 2f)
                l.sampleOwn(lo, lo, lo, a); l.sampleOwn(hi, hi, hi, b)
                if (dv != null) { l.applyDevelop(dv, a); l.applyDevelop(dv, b) }
                l.print!!.sample(a[0], a[1], a[2], a); l.print!!.sample(b[0], b[1], b[2], b)
                return b[1] - a[1]
            }
            assertTrue("$id push", spread(l.develop(1f, 0f, 0f)) > spread(null) + 0.02f)
            assertTrue("$id pull", spread(l.develop(-1f, 0f, 0f)) < spread(null) - 0.02f)
        }
    }

    @Test fun colourStocksAreTwoStage() {
        for (st in STOCKS.filter { it.id != "doublex" }) for (fin in listOf(Luts.FINISH_SCAN, Luts.FINISH_PRINT)) {
            val l = load(st.id, false, fin)
            org.junit.Assert.assertNotNull("${st.id} $fin", l.print)
            for (c in 0..2) org.junit.Assert.assertTrue(l.dMax!![c] > l.dMin!![c] + 1f)
            // Density rises with exposure on every channel (it's a negative).
            val lo = FloatArray(3); val hi = FloatArray(3)
            val d = l.data; val n = l.size; val top = ((n * n * n) - 1) * 3
            for (c in 0..2) { lo[c] = d[c]; hi[c] = d[top + c] }
            // (falls on a slide, a positive).
            for (c in 0..2) org.junit.Assert.assertTrue("${st.id} density", if (st.slide) lo[c] > hi[c] + 0.5f else hi[c] > lo[c] + 0.5f)
            // flattened() is the same chain as sample().
            val f = l.flattened(); val a = FloatArray(3); val b = FloatArray(3)
            val i = (16 + 16 * n + 16 * n * n) * 3
            l.sample(0.5f, 0.5f, 0.5f, a); f.sample(0.5f, 0.5f, 0.5f, b)
            for (c in 0..2) org.junit.Assert.assertEquals(a[c], b[c], 1e-4f)
            org.junit.Assert.assertEquals(f.data[i], b[0], 1e-4f)
        }
    }
}

/** 1.3.13: film grain in density gives about even grain from shadows to bright mid-tones, and none in burnt-out white. */
class FilmGrain113Test {
    private fun rms(lut: Lut, light: Float, grain: Float): Pair<Double, Double> {
        val w = 120; val h = 120
        val proc = LookProcessor(lut, Look(grain = grain, halation = 0f), 1234, 4000, 3000, null)
        val f = FloatArray(3); var s = 0.0; var s2 = 0.0; val n = w * h
        for (y in 0 until h) for (x in 0 until w) {
            val p = proc.shade(light, light, light, light, light, light, x, y, f)
            val g = ((p shr 8) and 0xFF).toDouble(); s += g; s2 += g * g
        }
        val m = s / n
        return m to kotlin.math.sqrt(kotlin.math.max(0.0, s2 / n - m * m))
    }

    @org.junit.Test fun grainIsEvenAcrossTonesAndFadesInWhite() {
        val lut = java.io.File("src/main/assets/" + Luts.assetPath("portra400", false, Luts.FINISH_SCAN)).inputStream().use { Lut.parseBin(it) }
        val out = StringBuilder()
        val r = HashMap<Int, Double>()
        for (st in -3..4) {
            val (m, sd) = rms(lut, 0.18f * Math.pow(2.0, st.toDouble()).toFloat(), 0.35f)
            val (_, sd0) = rms(lut, 0.18f * Math.pow(2.0, st.toDouble()).toFloat(), 0f)
            val g = kotlin.math.sqrt(kotlin.math.max(0.0, sd * sd - sd0 * sd0))
            r[st] = g; out.append("$st st: mean ${"%.0f".format(m)} grain ${"%.1f".format(g)}\n")
        }
        println(out)
        for (st in -2..1) org.junit.Assert.assertTrue("$st\n$out", r[st]!! in 2.5..7.0)
        org.junit.Assert.assertTrue("white\n$out", r[4]!! < 1.5)
    }
}
