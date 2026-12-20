package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/** 1.5.79: layer-depth halation, inverted ("Impossible") halation, and the crystal grain of the Develop mode. */
class FilmPhysics1579Test {
    private fun lut(id: String) = File("src/main/assets/" + Luts.assetPath(id, false, Luts.FINISH_SCAN)).inputStream().use { Lut.parseBin(it) }
    private val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    @Test fun halationLayersRoundTrip() {
        val r = Recipe(base = "vision500t", halation = 60, halationLayers = 1)
        val code = r.encode()
        assertTrue(code, code.contains("hi=1"))
        val back = Recipe.decode(code)!!
        assertEquals(1, back.halationLayers)
        assertTrue(back.ownLook(0f).halInvert)
        assertTrue(!Recipe.decode(Recipe(base = "vision500t").encode())!!.ownLook(0f).halInvert)
    }

    @Test fun physicsPackParses() {
        val res = Recipe.parseShareCodes(File("src/main/assets/packs/Safelight-film-physics.txt").readText())
        assertEquals(listOf("Bare 500T", "Impossible 500T", "Impossible 800"), res.looks.map { it.first })
        assertEquals(listOf(0, 1, 1), res.looks.map { it.second.halationLayers })
        assertEquals("Film physics", importFolderName("Safelight-film-physics.txt"))
    }

    /** A point light: halation per layer at increasing distance. */
    private fun profile(inv: Boolean): List<FloatArray> {
        val n = 2000
        val m = FloatArray((n / 8) * (n / 8))
        m[(n / 16) * (n / 8) + n / 16] = 1f
        val map = Developer.blurHalo(m, n / 8, n / 8, 8, n, if (inv) Look.HAL_SPREAD_INV else Look.HAL_SPREAD)
        val tint = if (inv) Look.HAL_TINT_INV else Look.HAL_TINT
        return (0..100 step 10).map { d -> FloatArray(3).also { map.sample(n / 2f + d, n / 2f, it); for (c in 0..2) it[c] *= tint[c] } }
    }

    @Test fun realHalationTurnsRedFurtherOut() {
        val p = profile(false)
        // Next to the light the glow is orange (plenty of green), further out it is red.
        val near = p.first()[1] / p.first()[0]
        val far = p.last()[1] / p.last()[0]
        assertTrue("near G/R $near, far $far", near > far * 1.5f)
        for (v in p) assertTrue(v[0] >= v[1] && v[1] >= v[2])
    }

    @Test fun invertedHalationIsBlue() {
        val p = profile(true)
        for (v in p) assertTrue(v[2] >= v[1] && v[1] >= v[0])
        assertTrue(p.last()[1] / p.last()[2] < p.first()[1] / p.first()[2])
        val l = Look(halInvert = true)
        assertArrayEquals(Look.HAL_SRC_INV, l.halSrc, 0f)
    }

    private val emu = Emulsion(0.6f, 24000f / 3072f, 1f, Emulsion.CHROMA, 42)

    @Test fun exposureGivesTheFilmsDensity() {
        // The photon exposure chosen for a density code develops exactly the share that code asks for.
        for (c in 0..2) for (u in floatArrayOf(0.02f, 0.2f, 0.5f, 0.8f, 0.97f)) {
            val st = emu.exposureStep(c, emu.shareFor(u))
            var dyeDev = 0.0; var dyeAll = 0.0
            for (k in 0 until Emulsion.CLASSES) {
                val d = 0.6 * Emulsion.LAYER_SIZE[c] * Math.exp((emu.type.sizeSigma * floatArrayOf(-1.15f, -0.32f, 0.32f, 1.15f)[k]).toDouble())
                val m = Math.pow(d, emu.type.dyeExp.toDouble())
                dyeDev += emu.perPx[c][k] * m * emu.pDev(c, k, st); dyeAll += emu.perPx[c][k] * m
            }
            assertEquals("layer $c u $u", emu.shareFor(u).toDouble(), dyeDev / dyeAll, 0.004)
        }
    }

    @Test fun bigCrystalsDevelopFirst() {
        val low = emu.exposureStep(1, emu.shareFor(0.05f)); val high = emu.exposureStep(1, emu.shareFor(0.9f))
        println("low: " + (0 until 4).map { emu.pDev(1, it, low) } + " high: " + (0 until 4).map { emu.pDev(1, it, high) })
        assertTrue(emu.pDev(1, 3, low) > 5 * emu.pDev(1, 0, low))
        // In the highlights the small crystals join in (and the big ones are all developed).
        assertTrue(emu.pDev(1, 0, high) > 100 * emu.pDev(1, 0, low) && emu.pDev(1, 3, high) > 0.99f)
        // Hundreds to thousands of crystals per pixel per layer (a fine-grained film).
        assertTrue(emu.perPx[1].sum() > 500f)
    }

    @Test fun crystalsFollowTheStock() {
        assertEquals("tabular", Emulsion.typeFor("portra400").id)
        assertEquals("tabular", Emulsion.typeFor("vision500t").id)
        assertEquals("cubic", Emulsion.typeFor("kodachrome64").id)
        assertEquals("cubicBw", Emulsion.typeFor("trix").id)
        // Same amount of grain at mid-grey for both kinds (the look's Grain), different structure.
        val look = Recipe(base = "portra400", grain = 40).ownLook(0f)
        val mid = floatArrayOf(0.45f, 0.45f, 0.45f)
        val tab = Emulsion.forLook(look, 3072, 1, false, mid, 1f, Emulsion.TABULAR)!!
        val cub = Emulsion.forLook(look, 3072, 1, false, mid, 1f, Emulsion.CUBIC)!!
        assertEquals(tab.sigma(1, 0.45f), cub.sigma(1, 0.45f), tab.sigma(1, 0.45f) * 0.02f)
        assertTrue(tab.d0 != cub.d0)
    }

    @Test fun deeperLayersSpreadMore() {
        assertTrue(emu.scatterSigma[0] > emu.scatterSigma[1] && emu.scatterSigma[1] > emu.scatterSigma[2])
        val inv = Emulsion(0.6f, 24000f / 3072f, 1f, Emulsion.CHROMA, 42, inverted = true)
        assertTrue(inv.scatterSigma[2] > inv.scatterSigma[0])
    }

    @Test fun emulsionStripsDoNotShow() {
        val w = 60; val h = 80
        val u = FloatArray(w * h * 3) { i -> 0.2f + 0.6f * ((i / 3) % w) / w }
        val a = FloatArray(40 * w * 3); emu.render(u, w, 0, h, 20, 60, a)
        val b1 = FloatArray(20 * w * 3); val b2 = FloatArray(20 * w * 3)
        emu.render(u, w, 0, h, 20, 40, b1); emu.render(u, w, 0, h, 40, 60, b2)
        assertArrayEquals(a.copyOfRange(0, 20 * w * 3), b1, 1e-6f)
        assertArrayEquals(a.copyOfRange(20 * w * 3, 40 * w * 3), b2, 1e-6f)
    }

    @Test fun grainMatchesTheModelAndBwIsOneLayer() {
        val w = 160; val h = 120; val u0 = 0.45f
        val u = FloatArray(w * h * 3) { u0 }
        val ind = Emulsion(0.6f, 24000f / 3072f, 1f, 1f, 5)
        val d = FloatArray(w * h * 3); ind.render(u, w, 0, h, 0, h, d)
        var s2 = 0.0; var n = 0
        for (y in 10 until h - 10) for (x in 10 until w - 10) { val v = d[(y * w + x) * 3 + 1].toDouble(); s2 += v * v; n++ }
        val sd = Math.sqrt(s2 / n)
        assertEquals("sampled vs model", ind.sigma(1, u0).toDouble(), sd, ind.sigma(1, u0) * 0.12)
        val bw = Emulsion(0.6f, 24000f / 3072f, 1f, 0f, 5)
        bw.render(u, w, 0, h, 0, h, d)
        for (i in 0 until w * h) { assertEquals(d[i * 3], d[i * 3 + 1], 0f); assertEquals(d[i * 3], d[i * 3 + 2], 0f) }
    }

    private fun frame(w: Int, h: Int, rgb: (Int, Int) -> FloatArray): RawFrame {
        val colors = RawFrame.cfaColors(0)
        val black = 64f; val white = 1023f
        val data = ShortArray(w * h) { i ->
            val x = i % w; val y = i / w
            val v = rgb(x, y)[colors[(y and 1) * 2 + (x and 1)]].coerceIn(0f, 1f)
            Math.round(black + v * (white - black)).toShort()
        }
        return RawFrame(w, h, data, colors, FloatArray(4) { black }, white, floatArrayOf(1f, 1f, 1f, 1f), identity, null)
    }

    private fun lumStats(px: IntArray, w: Int, x0: Int, x1: Int, y0: Int, y1: Int): DoubleArray {
        var s = 0.0; var s2 = 0.0; var n = 0
        for (y in y0 until y1) for (x in x0 until x1) {
            val p = px[y * w + x]
            val l = 0.2126 * ((p shr 16) and 255) + 0.7152 * ((p shr 8) and 255) + 0.0722 * (p and 255)
            s += l; s2 += l * l; n++
        }
        val m = s / n
        return doubleArrayOf(m, sqrt(s2 / n - m * m))
    }

    /** A RAW development with crystal grain: same tones as the fast grain, grain of about the same strength at mid-grey. */
    @Test fun crystalDevelopMatchesFastGrain() = runBlocking {
        val w = 2048; val h = 1536
        // Four flat fields, dark to bright.
        val fr = frame(w, h) { x, _ -> val v = 0.02f + 0.1f * (x * 4 / w); floatArrayOf(v, v, v) }
        val look = Recipe(base = "portra400", grain = 40, sharpen = 0, nr = 0).ownLook(0f)
        val l = lut("portra400")
        val proc = LookProcessor(l, look, 1, w, h, null)
        val e = proc.emulsion(3072, false)
        assertNotNull(e)
        println("crystal median ${e!!.d0} µm, ${e.perPx[1].sum()} crystals per pixel per layer")
        val t0 = System.nanoTime()
        val fast = RawDeveloper.develop(fr, l, look, 5, normOverride = 1f)
        val t1 = System.nanoTime()
        val cry = RawDeveloper.develop(fr, l, look, 5, normOverride = 1f, crystal = true)
        val t2 = System.nanoTime()
        println("fast ${(t1 - t0) / 1e6} ms, crystal ${(t2 - t1) / 1e6} ms for ${w}×$h")
        val stats = (0 until 4).map { band ->
            val x0 = band * w / 4 + 8; val x1 = (band + 1) * w / 4 - 8
            val a = lumStats(fast.pixels, w, x0, x1, 8, h - 8); val b = lumStats(cry.pixels, w, x0, x1, 8, h - 8)
            println("band $band: fast mean %.1f sd %.2f, crystal mean %.1f sd %.2f".format(a[0], a[1], b[0], b[1]))
            a to b
        }
        for ((band, ab) in stats.withIndex()) {
            val (a, b) = ab
            assertEquals("band $band mean", a[0], b[0], 2.0)
            assertTrue("band $band crystal sd ${b[1]} vs fast ${a[1]}", b[1] > 0.4 * a[1] && b[1] < 2.5 * a[1])
        }
    }

    /** Lights glow per layer in the photo too: with inverted layers, blue around a bright spot. */
    @Test fun invertedHalationInThePhoto() = runBlocking {
        val w = 1024; val h = 768
        val fr = frame(w, h) { x, y -> val d = (x - 512) * (x - 512) + (y - 384) * (y - 384); if (d < 400) floatArrayOf(1f, 1f, 1f) else floatArrayOf(0.02f, 0.02f, 0.02f) }
        val l = lut("vision500t")
        suspend fun at(inv: Boolean): IntArray {
            val look = Recipe(base = "vision500t", halation = 80, halationLayers = if (inv) 1 else 0, sharpen = 0, nr = 0).ownLook(0f)
            val px = RawDeveloper.develop(fr, l, look, 5, normOverride = 1f).pixels
            val p = px[384 * w + 512 + 45]
            return intArrayOf((p shr 16) and 255, (p shr 8) and 255, p and 255)
        }
        val n = at(false); val i = at(true)
        assertTrue("normal ${n.toList()}", n[0] > n[2])
        assertTrue("inverted ${i.toList()}", i[2] > i[0])
        assertTrue(abs(n[1] - i[1]) < 40)
    }
}
