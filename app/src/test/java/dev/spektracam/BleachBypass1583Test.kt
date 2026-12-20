package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 1.5.83: bleach bypass (retained silver in the film, Lut.bleach). */
class BleachBypass1583Test {
    private fun load(id: String) = File("src/main/assets/" + Luts.assetPath(id, false, Luts.FINISH_SCAN)).inputStream().use { Lut.parseBin(it) }

    private fun out(l: Lut, bb: FloatArray?, r: Float, g: Float, b: Float): FloatArray {
        val f = FloatArray(3)
        l.sampleOwn(Lut.encodeIn(r), Lut.encodeIn(g), Lut.encodeIn(b), f)
        if (bb != null) l.applyBleach(bb, f)
        l.print!!.sample(f[0], f[1], f[2], f)
        return f
    }
    private fun sat(f: FloatArray) = maxOf(f[0], f[1], f[2]) - minOf(f[0], f[1], f[2])

    @Test fun recipeRoundTrip() {
        val r = Recipe(base = "portra400", bleach = 60)
        assertTrue(r.encode().contains("bb=60"))
        assertEquals(60, Recipe.decode(r.encode())!!.bleach)
        assertEquals(0.6f, r.ownLook(0f).bleach, 1e-6f)
        assertEquals(0, Recipe.decode("b=portra400")!!.bleach)
    }

    @Test fun lessColourMoreContrastSameMidGrey() {
        val patches = listOf(floatArrayOf(0.30f, 0.08f, 0.05f), floatArrayOf(0.06f, 0.20f, 0.07f), floatArrayOf(0.05f, 0.09f, 0.30f), floatArrayOf(0.25f, 0.18f, 0.08f))
        for (st in STOCKS.filter { it.id !in BW_STOCKS }) {
            val l = load(st.id)
            val bb = l.bleach(1f)!!
            val m0 = out(l, null, 0.18f, 0.18f, 0.18f); val m1 = out(l, bb, 0.18f, 0.18f, 0.18f)
            assertEquals("${st.id} mid-grey", m0[1], m1[1], 0.02f)
            val s0 = patches.map { sat(out(l, null, it[0], it[1], it[2])) }.sum()
            val s1 = patches.map { sat(out(l, bb, it[0], it[1], it[2])) }.sum()
            fun spread(b: FloatArray?) = out(l, b, 0.72f, 0.72f, 0.72f)[1] - out(l, b, 0.045f, 0.045f, 0.045f)[1]
            println("%-12s mid %.3f→%.3f  colour %.3f→%.3f (%.0f%%)  ±2 st spread %.3f→%.3f  black %.3f→%.3f".format(st.id, m0[1], m1[1], s0, s1, 100 * (s1 / s0 - 1),
                spread(null), spread(bb), out(l, null, 0.01f, 0.01f, 0.01f)[1], out(l, bb, 0.01f, 0.01f, 0.01f)[1]))
            assertTrue("${st.id} less colour $s0 → $s1", s1 < s0 * 0.9f)
            assertTrue("${st.id} more contrast", spread(bb) > spread(null) + 0.02f)
            // Half the silver sits in between.
            val sh = patches.map { sat(out(l, l.bleach(0.5f), it[0], it[1], it[2])) }.sum()
            assertTrue("${st.id} half", sh < s0 && sh > s1)
        }
    }

    @Test fun blackAndWhiteAndOffDoNothing() {
        assertEquals(0f, Recipe(base = "doublex", bleach = 100).toLook(0f).bleach, 0f)
        assertNull(load("portra400").bleach(0f))
    }

    @Test fun quickMenuOverrideWins() {
        try {
            GlobalLook.bleachOverride = 100
            assertEquals(1f, Recipe(base = "portra400").toLook(0f).bleach, 0f)
            GlobalLook.bleachOverride = 0
            assertEquals(0f, Recipe(base = "portra400", bleach = 70).toLook(0f).bleach, 0f)
            GlobalLook.bleachOverride = -1
            assertEquals(0.7f, Recipe(base = "portra400", bleach = 70).toLook(0f).bleach, 1e-6f)
            assertTrue(QuickMenu.isTile("bleach"))
        } finally { GlobalLook.bleachOverride = null }
    }

    /** The photo path (Developer) applies it: a red patch comes out less saturated. */
    @Test fun photoPathApplies() = kotlinx.coroutines.runBlocking {
        val l = load("portra400")
        val px = intArrayOf(0xFFC03020.toInt(), 0xFF808080.toInt())
        val lk = Recipe(base = "portra400").ownLook(0f).copy(grain = 0f, halation = 0f)
        val a = px.copyOf(); Developer.processPixels(a, 2, 1, l, lk, 1, gainOverride = 1f)
        val c = px.copyOf(); Developer.processPixels(c, 2, 1, l, lk.copy(bleach = 1f), 1, gainOverride = 1f)
        fun s(p: Int) = maxOf(p shr 16 and 255, p shr 8 and 255, p and 255) - minOf(p shr 16 and 255, p shr 8 and 255, p and 255)
        assertTrue("${s(a[0])} → ${s(c[0])}", s(c[0]) < s(a[0]) - 10); Unit
    }
}
