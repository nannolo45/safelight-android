package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Safelight101Test {

    // ---------- boxes ----------

    @Test fun boxesDefaultAndDecode() {
        assertEquals(6, Boxes.DEFAULT.size)
        assertNull(Boxes.decode(null))
        assertEquals(listOf("ev", "none", "iso", "none", "none", "none"), Boxes.decode("ev,bogus,iso"))
        // repeats are dropped
        // a five-box layout from before 1.3.11 gets the quick menu in box E
        assertEquals(listOf("ev", "none", "none", "none", "lock", "q"), Boxes.decode("ev,ev,none,none,lock"))
        assertEquals(listOf("q", "none", "none", "none", "lock", "flash"), Boxes.decode("q,none,none,none,lock"))
        // box E is too small for the d-pad
        assertEquals("none", Boxes.decode("ev,none,none,none,lock,pad")!![5])
        assertEquals(Boxes.DEFAULT, Boxes.decode(Boxes.encode(Boxes.DEFAULT)))
    }

    @Test fun boxesMigrateFrom09() {
        // pinned EV + shutter, lock on the left, d-pad on the right
        assertEquals(listOf("ev", "shutter", "none", "lock", "pad", "q"), Boxes.migrate(listOf("ev", "shutter"), "both", "pad", false, true))
        // lock button replaces the d-pad
        assertEquals(listOf("ev", "none", "none", "none", "ael", "q"), Boxes.migrate(listOf("ev"), "ae", "lock", false, true))
        // swapped
        assertEquals(listOf("none", "none", "none", "pad", "lock", "q"), Boxes.migrate(emptyList(), "both", "pad", true, true))
        // lock off, no pad
        assertEquals(List(5) { "none" } + "q", Boxes.migrate(emptyList(), "off", "pad", false, false))
        // AE lock pinned in the bar and as the lock button: kept once
        assertEquals(listOf("ael", "none", "none", "none", "none", "q"), Boxes.migrate(listOf("ael"), "ae", "lock", false, false))
    }

    @Test fun boxesSwapAndPlace() {
        val b = Boxes.DEFAULT
        assertEquals(listOf("cycle", "shutter", "iso", "disp", "ev", "q"), Boxes.swap(b, 0, 4))
        assertEquals(b, Boxes.swap(b, 2, 2))
        // placing an item used elsewhere swaps
        assertEquals(listOf("iso", "shutter", "ev", "disp", "cycle", "q"), Boxes.place(b, 0, "iso"))
        // emptying
        assertEquals(listOf("ev", "none", "iso", "disp", "cycle", "q"), Boxes.place(b, 1, "none"))
        assertEquals(listOf("ev", "none", "none", "disp", "cycle", "q"), Boxes.place(Boxes.place(b, 1, "none"), 2, "none"))
        // the d-pad can't go into box E, nor be swapped into it
        assertEquals(b, Boxes.place(b, Boxes.SMALL, "pad"))
        val withPad = Boxes.place(b, 3, "pad")
        assertEquals(withPad, Boxes.swap(withPad, 3, Boxes.SMALL))
        assertEquals("E", Boxes.whereIs(b, "q", 0))
        assertEquals("R", Boxes.whereIs(b, "cycle", 0))
        assertNull(Boxes.whereIs(b, "cycle", 4))
        assertNull(Boxes.whereIs(b, "none", 0))
    }

    // ---------- DISP views ----------

    @Test fun dispViews() {
        val d = DispViews.DEFAULT
        assertEquals(d, DispViews.decode(DispViews.encode(d)))
        assertEquals("-|grid+level|histogram+clipping+badges|grid+level+histogram+clipping+badges", DispViews.encode(d))
        assertEquals("Clean", DispViews.name(emptySet()))
        assertEquals("Everything", DispViews.name(DispViews.OVERLAYS.toSet()))
        assertEquals("Grid + Level", DispViews.name(setOf("level", "grid")))
        assertEquals(0, DispViews.next(3, 4)); assertEquals(1, DispViews.next(0, 4))
        assertEquals(setOf("grid"), DispViews.toggle(d, 1, "level")[1])
        assertEquals(setOf("grid", "level"), DispViews.move(d, 1, 0)[0])
        assertEquals(DispViews.DEFAULT, DispViews.decode(""))
        assertEquals(DispViews.MAX, DispViews.decode("-|-|-|-|-|-|-").size)
    }

    // ---------- dial ----------

    @Test fun dialStepsAndStops() {
        val m = DialMath(10, 30f, 5)
        assertFalse(m.turn(-15f)); assertEquals(5, m.index) // half a step: no change yet
        assertFalse(m.turn(-10f)); assertEquals(6, m.index) // turning anticlockwise brings higher values
        assertFalse(m.turn(60f)); assertEquals(4, m.index)
        // hard stop at the low end
        assertFalse(m.turn(100f)); assertTrue(m.turn(100f))
        assertEquals(0, m.index)
        assertTrue(m.turn(30f)); assertEquals(0, m.index)
        // back off the stop immediately
        assertFalse(m.turn(-30f)); assertEquals(1, m.index)
    }

    @Test fun dialWrapsAngles() {
        val m = DialMath(19, 15f, 9)
        // a jump across ±180 is a small turn, not a whole revolution
        m.turn(352f)   // = -8°, about half a step
        assertEquals(9, m.index)
        m.turn(-352f)  // = +8° → back to where it started
        assertEquals(9, m.index)
    }

    // ---------- guides and kinds ----------

    @Test fun guides() {
        assertEquals(7, Guides.ALL.size)
        assertTrue(Guides.isGuide("spiral")); assertFalse(Guides.isGuide("off"))
        assertTrue(Guides.mirrorable("tri")); assertFalse(Guides.mirrorable("thirds"))
    }

    @Test fun lookKinds() {
        val m = mapOf("l1" to true, "film:doublex" to false)
        assertEquals(m, LookKinds.decode(LookKinds.encode(m)))
        assertTrue(LookKinds.isBw("l2", "doublex", emptyMap()))
        assertFalse(LookKinds.isBw("film:doublex", "doublex", m))
        assertTrue(LookKinds.isBw("l1", "portra", m))
        assertFalse(LookKinds.isBw("l3", "portra", m))
        assertTrue(LookKinds.decode("junk,,=x").isEmpty())
    }

    // ---------- look codes ----------

    @Test fun oldCodesStillImport() {
        val r = Recipe(base = "portra400")
        val code = Recipe.shareCode("Warm", r)
        assertTrue(code.startsWith("sfl1:"))
        val old = "spk1:" + code.removePrefix("sfl1:")
        val p = Recipe.parseShareCode(old)
        assertNotNull(p); assertEquals("Warm", p!!.first); assertEquals(r, p.second)
        val many = Recipe.parseShareCodes("look one $code\n$old\nnothing here")
        assertEquals(2, many.looks.size)
        assertEquals(0, Recipe.codeStart(code)); assertEquals(4, Recipe.codeStart("see $old")); assertEquals(-1, Recipe.codeStart("none"))
    }

    // ---------- 1.0.3: film stocks keep your settings; name clashes ----------

    @Test fun filmOverrides() {
        val lib = LookLibrary(mutableListOf(), mutableListOf(), null, Recipe.NONE)
        val id = LookLibrary.FILM_PREFIX + "portra160"
        val mine = Recipe(base = "portra160", contrast = 2)
        lib.replace(id, recipe = mine)
        assertTrue(lib.filmChanged(id))
        assertEquals(mine, lib.byId(id)!!.recipe)
        assertEquals("Portra 160", lib.byId(id)!!.name)
        lib.activate(id); assertEquals(mine, lib.working)
        val back = LookLibrary.parse(lib.serializeLooks(), "", id, lib.working.encode(), null, null, lib.serializeFilmOverrides())
        assertEquals(mine, back.byId(id)!!.recipe)
        back.restoreFilm(id)
        assertFalse(back.filmChanged(id))
        assertEquals(LookLibrary.filmDefault("portra160"), back.byId(id)!!.recipe)
        // saving the stock's own settings is the same as restoring
        lib.replace(id, recipe = LookLibrary.filmDefault("portra160")); assertFalse(lib.filmChanged(id))
    }

    @Test fun nameClashes() {
        val lib = LookLibrary(mutableListOf(), mutableListOf(), null, Recipe.NONE)
        val a = lib.add("Daily Neg", Recipe.NONE)
        assertEquals(a.id, lib.byName("  daily neg ")!!.id)
        assertNull(lib.byName("Daily Neg", except = a.id))
        assertTrue(lib.byName("portra 160")!!.builtIn)
        assertEquals("Daily Neg (2)", Recipe.uniqueName("Daily Neg", lib.names()))
    }
}
