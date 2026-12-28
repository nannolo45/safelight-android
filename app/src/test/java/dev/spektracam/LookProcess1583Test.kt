package dev.spektracam

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 1.5.83 (Tom): a look can carry bloom / mist and the grain type; Q menu taps override until another look is picked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LookProcess1583Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    @After fun clear() = Store.setLookProcess(null, true)

    @Test fun recipeKeepsProcessSettings() {
        val r = Recipe(base = "portra400", bloom = 55, mist = 0, grainType = 1, bleach = 40)
        val d = Recipe.decode(r.encode())!!
        assertEquals(55, d.bloom); assertEquals(0, d.mist); assertEquals(1, d.grainType); assertEquals(40, d.bleach)
        val n = Recipe.decode("b=portra400")!!
        assertEquals(-1, n.bloom); assertEquals(-1, n.mist); assertEquals(-1, n.grainType)
    }

    @Test fun lookSetsFiltersAndQuickMenuOverridesUntilTheLookChanges() {
        val s = Store(ctx)
        s.setFilter("bloom", false); s.setFilter("mist", true); s.mist = s.mist.copy(strength = 0.35f)
        // The look turns bloom on at 60 % and mist off; the own settings stay underneath.
        Store.setLookProcess(Recipe(base = "portra400", bloom = 60, mist = 0), newLook = true)
        assertTrue(s.filterOn("bloom")); assertFalse(s.filterOn("mist"))
        assertEquals(0.60f, s.bloom.strength, 1e-3f)
        assertTrue(s.filterFromLook("bloom"))
        // Q menu tap: bloom off for now, the look still says 60.
        s.setFilter("bloom", false)
        assertFalse(s.filterOn("bloom")); assertFalse(s.filterFromLook("bloom"))
        // Edits to the same look keep the tap.
        Store.setLookProcess(Recipe(base = "portra400", bloom = 70, mist = 0), newLook = false)
        assertFalse(s.filterOn("bloom"))
        // Another look that saves nothing: the own settings come back.
        Store.setLookProcess(Recipe(base = "portra400"), newLook = true)
        assertFalse(s.filterOn("bloom")); assertTrue(s.filterOn("mist"))
        assertEquals(0.35f, s.mist.strength, 1e-3f)
    }

    @Test fun grainTypeFromTheLook() {
        val s = Store(ctx)
        ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE).edit().putBoolean("crystalGrain", false).apply()
        assertFalse(s.crystalGrain(Recipe(base = "portra400")))
        assertTrue(s.crystalGrain(Recipe(base = "portra400", grainType = 1)))
    }
}

/** 1.5.84: bundled looks get their new recipes (bleach bypass, filters, WB) unless edited; WB key round trip. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PackUpdate1584Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun oldBundledLooksUpdateEditedOnesStay() {
        val s = Store(ctx)
        val lib = s.loadLibrary()
        val a = lib.add("L · Bleach", Recipe.decode(Store.PACK_UPDATES_1584[0].second)!!)
        val b = lib.add("CineStill 800T", Recipe.decode(Store.PACK_UPDATES_1584[3].second)!!.copy(grain = 50))
        s.saveLibrary(lib)
        s.prefs.edit().remove("packUpd1584").apply()
        s.updateBundledLooks()
        val l2 = s.loadLibrary()
        assertEquals(100, l2.byId(a.id)!!.recipe.bleach)
        assertEquals(-1, l2.byId(b.id)!!.recipe.wb)
    }

    @Test fun editedLooksGetTheFilmsWb() {
        val s = Store(ctx)
        val lib = s.loadLibrary()
        val fid = LookLibrary.FILM_LOOKS.first { it.recipe.base == "portra400" }.id
        lib.replace(fid, recipe = LookLibrary.filmDefault("portra400").copy(grain = 3, wb = -1))
        val t = LookLibrary.FILM_LOOKS.first { it.recipe.base == "vision500t" }.id
        lib.replace(t, recipe = LookLibrary.filmDefault("vision500t").copy(grain = 3, wb = -1))
        val own = LookLibrary.FILM_LOOKS.first { it.recipe.base == "ektar100" }.id
        lib.replace(own, recipe = LookLibrary.filmDefault("ektar100").copy(grain = 3, wb = 2))
        val p = lib.add("CineStill 50D", Recipe(base = "vision50d", grain = 77))
        s.saveLibrary(lib)
        s.prefs.edit().remove("lookWb1594").apply()
        s.updateBundledLooks()
        val l2 = s.loadLibrary()
        assertEquals(0, l2.byId(fid)!!.recipe.wb)   // 1.5.119: Daylight from 1.5.94, then back to Auto
        assertEquals(3, l2.byId(fid)!!.recipe.grain)
        assertEquals(4, l2.byId(t)!!.recipe.wb)
        assertEquals(2, l2.byId(own)!!.recipe.wb)
        assertEquals(1, l2.byId(p.id)!!.recipe.wb)
        assertEquals(77, l2.byId(p.id)!!.recipe.grain)
    }

    @Test fun everyUpdateMatchesItsPack() {
        val packs = java.io.File("src/main/assets/packs").listFiles()!!.flatMap { Recipe.parseShareCodes(it.readText()).looks }
        // 1.5.93 updates run after 1.5.84's, so a look in both chains from the 1.5.84 result to the 1.5.93 one.
        val later = Store.PACK_UPDATES_1593.associate { it.first to it }
        // 1.5.119: Daylight only on D / T stocks, Auto on the rest (Store.autoWb15119).
        fun now(r: Recipe?) = r?.let { if (it.wb == 1 && it.base !in LookTypes.D_BASES && it.base != "vision200t" && it.base != "vision500t") it.copy(wb = 0) else it }
        for ((name, _, new) in Store.PACK_UPDATES_1584) {
            val l = later[name]
            if (l != null) assertEquals(name, Recipe.decode(new), Recipe.decode(l.second))
            assertEquals(name, now(Recipe.decode(l?.third ?: new)), packs.first { it.first == name }.second)
        }
        // 1.5.189: thirteen looks move onto their film's own data, from what 1.5.93 / 1.5.119 left them at.
        val films = Store.PACK_UPDATES_15189.associate { it.first to it }
        for ((name, _, new) in Store.PACK_UPDATES_1593) assertEquals(name, now(Recipe.decode(new)), Recipe.decode(films[name]?.second) ?: packs.first { it.first == name }.second)
        for ((name, _, new) in Store.PACK_UPDATES_15189) {
            val r = Recipe.decode(new)!!
            assertEquals(name, r, packs.first { it.first == name }.second)
            assertTrue(name, r.base in STOCKS_15189)
        }
        // Daylight film saves Daylight, tungsten film Tungsten, B&W nothing.
        assertEquals(1, packs.first { it.first == "CineStill 50D" }.second.wb)
        assertEquals(4, packs.first { it.first == "Night Alley" }.second.wb)
        assertEquals(-1, packs.first { it.first == "Kodak Tri-X 400" }.second.wb)
        assertEquals(4, LookLibrary.filmDefault("vision500t").wb)
        assertEquals(0, LookLibrary.filmDefault("portra400").wb)
        assertEquals(1, LookLibrary.filmDefault("vision250d").wb)
        assertEquals(-1, LookLibrary.filmDefault("doublex").wb)
        val bb = Recipe.parseShareCodes(java.io.File("src/main/assets/packs/Safelight-bleach-bypass.txt").readText()).looks
        assertEquals(5, bb.size)
        assertEquals(4, bb.first { it.first == "Bleach bypass 500T" }.second.wb)
        assertEquals(4, Recipe.decode(Recipe(base = "vision500t", wb = 4).encode())!!.wb)
    }
}
