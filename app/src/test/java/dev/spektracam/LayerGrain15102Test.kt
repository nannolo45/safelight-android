package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/** 1.5.102: grain shared between the layers as the makers' granularity curves show, and sharpness gaps filled. */
class LayerGrain15102Test {
    @Test fun weightsKeepTheLuminanceMix() {
        for (s in STOCKS) {
            val g = StockPhysics.of(s.id)!!.layerGrain
            assertEquals(s.id, 1f, 0.2126f * g[0] + 0.7152f * g[1] + 0.0722f * g[2], 1e-4f)
            if (s.id in BW_STOCKS) assertTrue(s.id, g[0] == g[1] && g[1] == g[2])
            else assertTrue(s.id, g[2] > g[1])
        }
        val p = StockPhysics.of("portra400")!!.layerGrain
        assertTrue(p[2] / p[1] in 1.9f..2.1f && p[0] / p[1] in 0.8f..0.9f)
    }

    @Test fun recipeCarriesTheStocksWeights() {
        val lk = LookLibrary.filmDefault("portra400").toLook(0f)
        val g = StockPhysics.of("portra400")!!.layerGrain
        assertEquals(g[0], lk.grainLayerR, 1e-6f); assertEquals(g[1], lk.grainLayerG, 1e-6f); assertEquals(g[2], lk.grainLayerB, 1e-6f)
        val bw = LookLibrary.filmDefault("doublex").toLook(0f)
        assertEquals(bw.grainLayerR, bw.grainLayerB, 1e-6f)
    }

    /** Crystals: the emulsion's grain per layer follows the weights (mid-grey, same crystals in every layer otherwise). */
    @Test fun crystalGrainFollowsTheWeights() {
        fun sds(lw: FloatArray?): FloatArray {
            val e = Emulsion(0.8f, 8f, 1f, Emulsion.CHROMA, 3, layerGrain = lw)
            val w = 96; val h = 96
            val u = FloatArray(w * h * 3) { 0.45f }
            val dev = FloatArray(w * h * 3)
            e.render(u, w, 0, h, 0, h, dev)
            return FloatArray(3) { c -> var s = 0.0; var s2 = 0.0; val n = w * h
                for (i in 0 until n) { val v = dev[i * 3 + c].toDouble(); s += v; s2 += v * v }
                sqrt(s2 / n - (s / n) * (s / n)).toFloat() }
        }
        val even = sds(null)
        val lw = StockPhysics.of("portra400")!!.layerGrain
        val got = sds(lw)
        for (c in 0..2) assertEquals("layer $c", lw[c], got[c] / even[c], 0.02f)
    }

    @Test fun sharpnessGapsFilled() {
        for (id in listOf("c200", "pro400h", "xtra400", "vision250d", "vision200t", "verita200d", "velvia100", "kodachrome64"))
            assertTrue(id, !StockPhysics.of(id)!!.typical)
        // Still on typical values: no maker's curve (Gold, UltraMax) or a trace that looks wrong (Vision3 50D, 500T).
        for (id in listOf("gold200", "ultramax400", "vision50d", "vision500t")) assertTrue(id, StockPhysics.of(id)!!.typical)
    }
}
