package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.pow

/** 1.5.82: per-stock grain and sharpness from the makers' data sheets. */
class StockPhysics182Test {
    private fun lut(id: String) = File("src/main/assets/" + Luts.assetPath(id, false, Luts.FINISH_SCAN)).inputStream().use { Lut.parseBin(it) }

    @Test fun everyStockHasData() {
        for (s in STOCKS) assertNotNull(s.id, StockPhysics.of(s.id))
    }

    /** The print slope in the table is the one of our LUTs (output brightness per real density at mid-grey). */
    @Test fun printSlopeMatchesTheLuts() {
        for (s in STOCKS) {
            val l = lut(s.id); val f = FloatArray(3); val t = FloatArray(3)
            val e = Lut.encodeIn(0.18f); l.sampleOwn(e, e, e, f)
            val pr = l.print!!
            pr.sample(f[0], f[1], f[2], t); val y0 = 0.2126f * t[0] + 0.7152f * t[1] + 0.0722f * t[2]
            pr.sample(f[0] + 0.01f, f[1] + 0.01f, f[2] + 0.01f, t); val y1 = 0.2126f * t[0] + 0.7152f * t[1] + 0.0722f * t[2]
            val slope = abs(y1 - y0) / 0.01f / (l.dMax!![1] - l.dMin!![1])
            val want = StockPhysics.of(s.id)!!.printSlope
            assertTrue("${s.id}: $slope vs $want", abs(slope - want) / want < 0.03f)
        }
    }

    /** Kodak's Print Grain Index is 80·log10(σ) + b: Portra 800 (PGI 48) vs Portra 400 (37, RMS 4). */
    @Test fun printGrainIndexConversion() {
        assertEquals(4f * 10f.pow(11f / 80f), StockPhysics.of("portra800")!!.rms, 0.02f)
        assertEquals(4f * 10f.pow(-9f / 80f), StockPhysics.of("portra160")!!.rms, 0.02f)
    }

    @Test fun grainFollowsTheDataSheets() {
        fun g(id: String) = LookLibrary.filmDefault(id).grain
        assertTrue(g("portra160") < g("portra400") && g("portra400") < g("portra800") && g("portra800") < g("portra800p1") && g("portra800p1") < g("portra800p2"))
        assertTrue(g("vision50d") < g("vision250d") && g("vision250d") < g("vision500t"))
        assertTrue(g("ektar100") <= g("portra160"))
        assertTrue(g("doublex") > g("trix"))
        for (s in STOCKS) assertTrue(s.id, g(s.id) in 8..50)   // Delta 3200 (RMS 19): 49
    }

    /** Sharpness: the red (bottom) layer is the softest, and the crystal emulsion's light spread follows the stock. */
    @Test fun layerSharpnessFromMtf() {
        val p = StockPhysics.of("portra400")!!.blurUm
        assertTrue(p[2] > p[1] && p[1] > p[0])
        val e = Emulsion(0.8f, 8f, 1f, Emulsion.CHROMA, 1, blurUm = p)
        assertTrue(e.scatterSigma[0] > e.scatterSigma[1] && e.scatterSigma[1] > e.scatterSigma[2])
        val soft = Emulsion(0.8f, 8f, 1f, Emulsion.CHROMA, 1, blurUm = StockPhysics.of("ektachrome100")!!.blurUm)
        assertTrue(soft.scatterSigma[1] > e.scatterSigma[1])
    }
}
