package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 1.5.116: film edge effects (EdgeEffects): crisper edges with a rim each side, even areas untouched. */
class EdgeEffects15116Test {
    private fun load(id: String) = File("src/main/assets/" + Luts.assetPath(id, false, Luts.FINISH_SCAN)).inputStream().use { Lut.parseBin(it) }

    private val w = 1800; private val h = 1200
    /** A dark left half, a bright right half (scene light). */
    private fun scene(x: Int) = if (x < w / 2) 0.04f else 0.5f

    private fun render(id: String, edge: Float): Array<FloatArray> {
        val lut = load(id)
        val proc = LookProcessor(lut, Look(grain = 0f, halation = 0f, edge = edge), 1, w, h, null).also { it.clipNeutral = false }
        if (proc.edgeP != null) proc.edge = runBlocking {
            EdgeEffects.build(w, h) { x, y, out -> val s = scene(x); proc.light(s, s, s, s, s, s, x, y, out); proc.edgeDensityOfLight(out) }
        }
        val f = FloatArray(3)
        val y = h / 2
        return Array(w) { x -> val s = scene(x); val p = proc.shade(s, s, s, s, s, s, x, y, f)
            floatArrayOf(((p shr 16) and 0xFF).toFloat(), ((p shr 8) and 0xFF).toFloat(), (p and 0xFF).toFloat()) }
    }

    @Test fun edgeGetsARimEachSideEvenAreasStay() {
        for (id in listOf("portra400", "vision250d", "provia100f", "doublex")) {
            val on = render(id, 0.4f); val off = render(id, 0f)
            val farDark = 200; val farBright = w - 200
            for (c in 0..2) {
                assertEquals("$id far dark", off[farDark][c], on[farDark][c], 1f)
                assertEquals("$id far bright", off[farBright][c], on[farBright][c], 1f)
            }
            val g = 1
            // Same pixel with and without (the 8-bit dither is fixed per pixel).
            val dk = (w / 2 - 3 until w / 2).map { on[it][g] - off[it][g] }.sum()
            val br = (w / 2 until w / 2 + 3).map { on[it][g] - off[it][g] }.sum()
            println("%-12s dark %.0f, rim %+.0f | rim %+.0f, bright %.0f".format(id, off[farDark][g], dk, br, off[farBright][g]))
            assertTrue("$id dark side darker at the edge: $dk", dk < -1.5f)
            assertTrue("$id bright side brighter at the edge: $br", br > 1.5f)
            if (id == "doublex") {
                // Black and white: every layer shifts alike, so no colour fringes.
                val p = EdgeEffects.params(load(id), 0.4f)!!
                val e = floatArrayOf(0.5f, 0.5f, 0.5f)
                EdgeEffects.shift(p, floatArrayOf(0.3f, 0.3f, 0.3f), floatArrayOf(0.6f, 0.6f, 0.6f), e)
                assertTrue(e[0] < 0.5f && e[0] == e[1] && e[1] == e[2])
            }
        }
    }

    @Test fun offForOneStageAndZero() {
        assertNull(EdgeEffects.params(load("portra400"), 0f))
        assertNotNull(EdgeEffects.params(load("portra400"), 0.4f))
        assertEquals(1f, EdgeEffects.params(load("portra400"), 0.4f)!![0])
        assertEquals(-1f, EdgeEffects.params(load("provia100f"), 0.4f)!![0])
        assertEquals(1f, EdgeEffects.params(load("doublex"), 0.4f)!![2])
    }

    @Test fun recipeDefaultAndRoundTrip() {
        assertEquals(40, Recipe.decode("b=portra400")!!.edge)
        assertEquals(0.4f, Recipe(base = "portra400").ownLook(0f).edge, 1e-6f)
        val r = Recipe(base = "portra400", edge = 0)
        assertEquals(0, Recipe.decode(r.encode())!!.edge)
        assertTrue(!Recipe(base = "portra400").encode().contains("ed="))
    }

    @Test fun shaderMatrixMatches() {
        val fs = File("src/main/java/dev/spektracam/FilmRenderer.kt").readText()
        val g = EdgeEffects.G
        val cols = (0..2).flatMap { k -> (0..2).map { c -> g[c * 3 + k] } }.joinToString(", ") { it.toString() }
        assertTrue("DIR_G = mat3($cols)", fs.contains("DIR_G = mat3($cols)"))
    }
}
