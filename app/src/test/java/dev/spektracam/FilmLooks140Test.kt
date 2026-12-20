package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.4.0 (film-realism phase 4): looks rebuilt on film controls. */
class FilmLooks140Test {
    private fun res(n: String) = javaClass.classLoader!!.getResource("packs/$n")!!.readText()

    @Test fun pack3ImportsAndUsesFilmControlsOnly() {
        val p = Recipe.parseShareCodes(res("Safelight-film-pack-3.txt"))
        assertEquals(0, p.skipped)
        assertEquals(31, p.looks.size)
        p.looks.forEachIndexed { i, (name, r) ->
            assertTrue("$name stock", baseById(r.base).film)
            // Round trip, new keys included.
            assertEquals(name, r, Recipe.decode(r.encode()))
            if (p.sections[i] != "Stylised (approximations with digital finishing)") {
                assertTrue("$name: no colour mix / toning / fade", r.mix.all { it == 0 } && r.mixHue.all { it == 0 } && r.toneShadow == 0 && r.toneHigh == 0 && r.fade == 0)
            }
            if (p.sections[i]?.startsWith("Slide") == true) assertTrue("$name on a real slide stock", isSlide(r.base))
        }
    }

    @Test fun oldCodesStillImport() {
        for (f in listOf("Safelight-film-pack-2.txt", "Film-simulations.txt", "Leica.txt")) {
            val p = Recipe.parseShareCodes(res(f))
            assertEquals(f, 0, p.skipped)
            assertTrue(f, p.looks.isNotEmpty() && p.looks.all { it.second.push == 0 && it.second.printWarmth == 0 })
        }
    }

    @Test fun builtInFilmLooksAreTheFilmItself() {
        for (e in LookLibrary.FILM_LOOKS) {
            val r = e.recipe
            assertTrue(e.name, r.grain in 6..45 && r.contrast == 0 && r.saturation == 0 && r.fade == 0 && r.mix.all { it == 0 })
        }
        assertTrue(LookLibrary.FILM_LOOKS.any { it.id == "film:velvia100" })
    }

    @Test fun developmentReachesTheLook() {
        val l = Recipe(base = "portra400", push = 1, printWarmth = 5, printTint = -3, grain = 20).toLook(0f)
        assertEquals(1f, l.push); assertEquals(0.5f, l.filtWarm); assertEquals(-0.3f, l.filtTint, 1e-6f)
        assertTrue(l.grainDev > l.grain * 1.3f)
    }
}
