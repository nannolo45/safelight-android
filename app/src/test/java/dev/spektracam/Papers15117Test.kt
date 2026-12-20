package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 1.5.117: the same negative printed on spektrafilm's other papers (PAPERS, tools/lutbake/bake_paper.py). */
class Papers15117Test {
    private fun own(id: String, fin: String) = File("src/main/assets/" + Luts.assetPath(id, false, fin)).inputStream().use { Lut.parseBin(it) }

    @Test fun everyColourNegativeHasEveryOtherPaper() {
        for (st in STOCKS) {
            val o = ownPaper(st.id) ?: continue
            for (fin in listOf(Luts.FINISH_SCAN, Luts.FINISH_PRINT)) for (p3 in listOf(false, true)) for (p in PAPERS) {
                val f = File("src/main/assets/" + Luts.paperPath(st.id, p.id, p3, fin))
                if (p.id == o.id) continue
                assertTrue("${f.path}", f.exists())
            }
        }
        assertNull(ownPaper("provia100f")); assertNull(ownPaper("doublex"))
    }

    @Test fun midGreyPrintsAsAGreyOnEveryPaper() {
        val f = FloatArray(3)
        for (fin in listOf(Luts.FINISH_SCAN, Luts.FINISH_PRINT)) for (id in listOf("portra400", "vision250d", "c200")) {
            val neg = own(id, fin)
            val g = Lut.encodeIn(0.18f); val d = FloatArray(3); neg.sampleOwn(g, g, g, d)
            for (p in PAPERS) {
                if (p.id == ownPaper(id)!!.id) continue
                val pr = File("src/main/assets/" + Luts.paperPath(id, p.id, false, fin)).inputStream().use { Lut.parsePaper(it) }
                pr.sample(d[0], d[1], d[2], f)
                println("%-6s %-10s %-14s %.3f %.3f %.3f".format(fin, id, p.id, f[0], f[1], f[2]))
                assertTrue("$fin $id ${p.id} mid-grey ${f[1]}", f[1] in 0.2f..0.8f)
            }
        }
    }

    @Test fun recipeKeyAndLookup() {
        assertEquals(0, Recipe.decode("b=portra400")!!.paper)
        val r = Recipe(base = "portra400", paper = 7)
        assertEquals(7, Recipe.decode(r.encode())!!.paper)
        assertEquals("p2383", paperFor("portra400", 7))
        assertNull(paperFor("portra400", 1))   // its own
        assertNull(paperFor("portra400", 0))
        assertNull(paperFor("velvia100", 7))   // slides have no paper
    }
}
