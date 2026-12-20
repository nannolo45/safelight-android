package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecipeTest {
    @Test fun encodeDecodeRoundTrip() {
        val r = Recipe(base = "ektar100", strength = 80, contrast = 2, highlights = -3, shadows = 1, protect = 2, warmth = -4, tint = 3,
            saturation = -1, mix = listOf(1, 2, 0, -2, -5, 5, 0, 0, 3, 0, 0, -1), mixHue = listOf(0, 5, -5, 2, 0, 0, 0, 0, -1, 0, 3, 0), sharpen = 55, sharpenSize = 2, nr = 6,
            grain = 40, grainSize = 1, halation = 25, vignette = -20)
        assertEquals(r, Recipe.decode(r.encode()))
    }

    @Test fun defaultsAreOmittedAndValuesClamped() {
        assertEquals("b=neutral", Recipe.NONE.encode())
        val r = Recipe.decode("b=mono;c=99;g=-4;m=9.9.9")!!
        assertEquals(5, r.contrast)
        assertEquals(0, r.grain)
        assertEquals(Recipe.ZERO_MIX, r.mix) // wrong length → ignored
        assertEquals(Recipe.ZERO_MIX, Recipe.decode("b=mono;mh=1.2")!!.mixHue)
        assertEquals(5, Recipe.decode("b=mono;mh=9.0.0.0.0.0.0.0.0.0.0.-9")!!.mixHue[0])
        assertEquals("b=neutral", Recipe(mixHue = Recipe.ZERO_MIX).encode()) // omitted when zero
        assertTrue(Recipe(mixHue = List(12) { if (it == 1) 2 else 0 }).encode().contains(";mh=0.2.0"))
        assertEquals(Recipe.ZERO_MIX, Recipe.decode("b=mono;m=1.0.0.0.0.0.0.0.0.0.0.0")!!.mixHue) // old codes still decode
        assertNull(Recipe.decode("c=1"))
        assertEquals("neutral", Recipe.decode("b=nonsense")!!.base)
    }

    @Test fun generatedBasesFrom080MapToFilmStocks() {
        assertEquals("gold200", Recipe.decode("b=warmneg;c=1")!!.base)
        assertEquals("doublex", Recipe.decode("b=mono")!!.base)
        assertEquals("neutral", Recipe.decode("b=neutral")!!.base)   // No look keeps its neutral base
        assertTrue(FILM_BASES.all { it.film } && FILM_BASES.size == STOCKS.size)
        assertTrue(LookLibrary.defaults().all { baseById(it.second.base).film })
    }

    @Test fun shareCodeRoundTrip() {
        val r = Recipe(base = "portra400", grain = 20, mix = List(12) { it % 3 - 1 })
        val code = Recipe.shareCode("Late: light | 2", r)
        assertTrue(code.startsWith("sfl1:"))
        val (name, back) = Recipe.parseShareCode("  $code \n")!!
        assertEquals("Late: light | 2", name)
        assertEquals(r, back)
        assertNull(Recipe.parseShareCode("hello"))
    }

    @Test fun recipeMapsToEngineUnits() {
        val lk = Recipe(contrast = 5, saturation = -5, protect = 1, mix = List(12) { if (it == 0) 5 else 0 }, vignette = 50, grainSize = 2).toLook(0f)
        assertEquals(1f, lk.contrast, 1e-6f)
        assertEquals(-1f, lk.saturation, 1e-6f)
        assertEquals(1f, lk.mix[0], 1e-6f)
        assertEquals(1f, lk.vignette, 1e-6f)
        assertEquals(Recipe.GRAIN_SIZES[2], lk.grainSize, 1e-6f)
        assertTrue(lk.mixOn)
        assertFalse(Recipe.NONE.toLook(0f).mixOn)
        val hl = Recipe(mixHue = List(12) { if (it == 3) 5 else 0 }).toLook(0f)
        assertTrue(hl.mixOn); assertEquals(1f, hl.mixHue[3], 1e-6f); assertTrue(hl.mix.isEmpty())
        // protecting one stop halves the light into the base
        assertEquals(Recipe.NONE.toLook(0f).lutGain() / 2f, lk.lutGain(), 1e-6f)
    }
}

class LookLibraryTest {
    private fun lib(): LookLibrary {
        val l = LookLibrary(mutableListOf(), mutableListOf(), null, Recipe.NONE)
        l.add("A", Recipe(base = "ektar100")); l.add("B", Recipe(base = "doublex", grain = 30)); l.add("C|x", Recipe())
        l.pin("l1"); l.pin("l2")
        l.activate("l2")
        return l
    }

    @Test fun serializeRoundTrip() {
        val a = lib()
        a.working = a.working.copy(contrast = 2)
        val b = LookLibrary.parse(a.serializeLooks(), a.serializeSlots(), a.activeId, a.working.encode())
        assertEquals(3, b.looks.size)
        assertEquals("C/x", b.looks[2].name) // separator escaped
        assertEquals(listOf("l1", "l2"), b.slots.toList())
        assertEquals("l2", b.activeId)
        assertEquals(2, b.working.contrast)
        assertTrue(b.modified)
    }

    @Test fun pinRemoveAndActivate() {
        val l = lib()
        l.pin("l2")
        assertEquals(listOf("l1", "l2"), l.slots.toList()) // a look sits in one place only
        l.remove("l2")
        assertNull(l.activeId)
        assertEquals(listOf("l1"), l.slots.toList())
        l.activate(null)
        assertEquals(Recipe.NONE, l.working)
        assertFalse(l.modified)
        assertEquals("l4", l.add("D", Recipe()).id)
    }

    @Test fun moreThanFourQuickLooksKeepOrder() {
        val l = LookLibrary(mutableListOf(), mutableListOf(), null, Recipe.NONE)
        for (n in 1..7) l.pin(l.add("L$n", Recipe(grain = n)).id)
        assertEquals(7, l.slots.size)
        assertEquals(6, l.slotOf("l7"))
        l.move("l7", -2)
        assertEquals(listOf("l1", "l2", "l3", "l4", "l7", "l5", "l6"), l.slots.toList())
        l.move("l1", -1) // already first
        l.move("l6", 1)  // already last
        assertEquals("l1", l.slots.first()); assertEquals("l6", l.slots.last())
        l.unpin("l3")
        val b = LookLibrary.parse(l.serializeLooks(), l.serializeSlots(), null, null)
        assertEquals(listOf("l1", "l2", "l4", "l7", "l5", "l6"), b.slots.toList())
    }

    @Test fun oldFourEntrySlotsLoadWithoutEmpties() {
        val b = LookLibrary.parse("l1|A|b=ektar100\nl2|B|b=doublex", "l1,,l2,", null, null)
        assertEquals(listOf("l1", "l2"), b.slots.toList())
        assertEquals(listOf("l2"), LookLibrary.parse("l2|B|b=doublex", ",gone,l2,l2", null, null).slots.toList())
    }

    @Test fun filmStocksAreBuiltInLooks() {
        assertEquals(FILM_BASES.size, LookLibrary.FILM_LOOKS.size)
        val l = lib()
        val e = l.byId("film:portra400")!!
        assertEquals("Portra 400", e.name)
        assertEquals(LookLibrary.filmDefault("portra400"), e.recipe)   // 1.4.0: with the stock's grain and halation
        assertTrue(e.builtIn)
        assertFalse(l.looks[0].builtIn)
        // activating one sets the working recipe
        l.activate("film:ektar100")
        assertEquals("film:ektar100", l.activeId)
        assertEquals("ektar100", l.working.base)
        assertFalse(l.modified)
        // can be pinned, but not renamed or deleted
        l.pin("film:gold200")
        assertEquals(listOf("l1", "l2", "film:gold200"), l.slots.toList())
        l.replace("film:gold200", name = "X", recipe = Recipe(grain = 9))
        l.remove("film:gold200")
        assertEquals("Gold 200", l.byId("film:gold200")!!.name)
        assertEquals(3, l.slots.size)
        assertNull(l.byId("film:nope")); l.pin("film:nope"); assertEquals(3, l.slots.size)
    }

    @Test fun filmEntriesAreNeverSerialised() {
        val l = lib()
        l.pin("film:gold200"); l.activate("film:portra160")
        val text = l.serializeLooks()
        assertFalse(text.contains("film:"))
        assertEquals(3, text.lines().size)
        // the pin and the active look survive a round trip, resolved from the built-in list
        val b = LookLibrary.parse(text, l.serializeSlots(), l.activeId, l.working.encode())
        assertEquals(listOf("l1", "l2", "film:gold200"), b.slots.toList())
        assertEquals("film:portra160", b.activeId)
        // a stray film line in stored data is ignored
        assertEquals(3, LookLibrary.parse(text + "\nfilm:gold200|Hacked|b=ektar100", null, null, null).looks.size)
    }

    @Test fun migratesOldQuickSlots() {
        // 0.7 slot: stock 3 (Ektar), contrast +40 → +2, saturation −20 → −1, warm +30 → +3
        val old = listOf("stock=3;ev=9;warm=130;tint=100;strength=90;contrast=140;saturation=80;shadows=100;highlights=100;grain=10;halation=0", null, "stock=11;contrast=100", null)
        val l = LookLibrary.migrate(old, "stock=3;contrast=160", 2)
        assertEquals(2, l.looks.size)
        val ektar = l.looks[0].recipe
        assertEquals("ektar100", ektar.base); assertEquals(2, ektar.contrast); assertEquals(-1, ektar.saturation)
        assertEquals(3, ektar.warmth); assertEquals(90, ektar.strength); assertEquals(10, ektar.grain)
        assertEquals("Ektar 100", l.looks[0].name)
        assertEquals(listOf(l.looks[0].id, l.looks[1].id), l.slots.toList().take(2))
        assertEquals(l.looks[1].id, l.activeId)        // old active slot C3 → its look
        assertEquals(3, l.working.contrast)            // current settings become the working recipe
    }

    @Test fun freshInstallGetsDefaults() {
        val l = LookLibrary.migrate(List(4) { null }, null, -1)
        assertEquals(LookLibrary.defaults().size, l.looks.size)
        assertEquals(4, l.slots.size)
        assertNotNull(l.activeId)
    }
}

class BaseAndColourTest {
    private fun midIn() = Lut.encodeIn(0.18f)

    @Test fun neutralBaseKeepsMidGrey() {
        val lut = BaseLuts.generate("neutral", false)
        val f = FloatArray(3)
        lut.sample(midIn(), midIn(), midIn(), f)
        assertEquals(Lut.srgbEncode(0.18f), f[1], 0.01f)
        // monotonic along the grey axis
        var prev = -1f
        for (i in 0..32) { lut.sample(i / 32f, i / 32f, i / 32f, f); assertTrue(f[1] >= prev - 1e-5f); prev = f[1] }
    }

    @Test fun monoIsGreyAndEveryBaseLoads() {
        val f = FloatArray(3)
        BaseLuts.generate("mono", false).sample(0.8f, 0.2f, 0.4f, f)
        assertEquals(f[0], f[1], 1e-4f); assertEquals(f[1], f[2], 1e-4f)
        assertEquals(33, BaseLuts.generate("neutral", true).size)
    }

    @Test fun mixFactorInterpolatesBetweenCentres() {
        val mix = MutableList(12) { 0f }.also { it[0] = 1f; it[1] = -1f }
        assertEquals(1f + Look.MIX_AMT, Look.mixFactor(0f, mix), 1e-5f)
        assertEquals(1f, Look.mixFactor(15f, mix), 1e-5f)          // halfway red ↔ orange
        assertEquals(1f - Look.MIX_AMT, Look.mixFactor(30f, mix), 1e-5f)
        assertEquals(1f, Look.mixFactor(-1f, mix), 0f)             // greys untouched
        assertEquals(0f, Look.hueOf(1f, 0f, 0f), 1e-4f)
        assertEquals(240f, Look.hueOf(0f, 0f, 1f), 1e-4f)
    }

    @Test fun mixOnlyTouchesItsHue() {
        val mix = MutableList(12) { 0f }.also { it[8] = -1f }   // blues muted
        val blue = floatArrayOf(0.2f, 0.3f, 0.8f); Look.applyMix(blue, mix)
        val red = floatArrayOf(0.8f, 0.2f, 0.2f); val red0 = red.copyOf(); Look.applyMix(red, mix)
        assertEquals(0.6f * 0.6f, blue[2] - blue[0], 0.01f) // hue 230°: two thirds of the way to the blue centre
        assertEquals(red0.toList(), red.toList())
    }

    private fun hz(h: Int, hue: Int = 0) = MutableList(12) { 0f }.also { it[hue] = h / 5f }
    private fun ycc(f: FloatArray): Triple<Float, Float, Float> {
        val y = 0.2126f * f[0] + 0.7152f * f[1] + 0.0722f * f[2]
        return Triple(y, (f[2] - y) / 1.8556f, (f[0] - y) / 1.5748f)
    }
    private fun cbcrAngle(f: FloatArray) = Math.toDegrees(Math.atan2(ycc(f).third.toDouble(), ycc(f).second.toDouble()))

    @Test fun hueShiftIsIdentityAtZero() {
        for (px in listOf(floatArrayOf(0.7f, 0.2f, 0.2f), floatArrayOf(0.1f, 0.5f, 0.3f), floatArrayOf(0.3f, 0.3f, 0.9f))) {
            val a = px.copyOf(); Look.applyMix(a, emptyList(), emptyList())
            val b = px.copyOf(); Look.applyMix(b, MutableList(12) { 0f }, MutableList(12) { 0f })
            assertEquals(px.toList(), a.toList()); assertEquals(px.toList(), b.toList())
        }
    }

    @Test fun hueShiftPlusFiveTurnsRedsThirtyDegrees() {
        val red = floatArrayOf(0.6f, 0.2f, 0.2f)
        val before = cbcrAngle(red)
        Look.applyMix(red, emptyList(), hz(5))
        var d = cbcrAngle(red) - before
        assertEquals(30.0, d, 0.5)
        // towards orange/yellow: the green channel rises relative to blue
        assertTrue(red[1] > red[2] + 0.05f)
        val hex = Look.hueOf(red[0], red[1], red[2])
        assertTrue("hexcone hue $hex", hex in 15f..40f)
        val back = floatArrayOf(0.6f, 0.2f, 0.2f); Look.applyMix(back, emptyList(), hz(-5))
        d = cbcrAngle(back) - before
        assertEquals(-30.0, d, 0.5)
    }

    @Test fun hueShiftKeepsLumaAndChroma() {
        val mixHue = List(12) { (it % 3 - 1) * 0.8f }
        for (px in listOf(floatArrayOf(0.6f, 0.3f, 0.25f), floatArrayOf(0.3f, 0.55f, 0.35f), floatArrayOf(0.25f, 0.4f, 0.6f), floatArrayOf(0.5f, 0.45f, 0.2f))) {
            val o = px.copyOf(); Look.applyMix(px, emptyList(), mixHue)
            assertEquals(ycc(o).first, ycc(px).first, 2e-4f)
            val c0 = Math.hypot(ycc(o).second.toDouble(), ycc(o).third.toDouble()); val c1 = Math.hypot(ycc(px).second.toDouble(), ycc(px).third.toDouble())
            assertEquals(c0, c1, 2e-3)
        }
        // together with a saturation factor the luma still holds
        val p = floatArrayOf(0.6f, 0.2f, 0.2f); val y0 = ycc(p).first
        Look.applyMix(p, MutableList(12) { 0.5f }, hz(3))
        assertEquals(y0, ycc(p).first, 2e-4f)
    }

    @Test fun hueShiftLeavesGreysAlone() {
        for (g in listOf(0f, 0.25f, 0.5f, 1f)) {
            val px = floatArrayOf(g, g, g); Look.applyMix(px, List(12) { 1f }, List(12) { 1f })
            assertEquals(listOf(g, g, g), px.toList())
        }
    }

    @Test fun hueShiftOnlyTouchesItsHueAndInterpolates() {
        val blue = floatArrayOf(0.2f, 0.3f, 0.8f); val b0 = blue.copyOf()
        Look.applyMix(blue, emptyList(), hz(5, 0))          // only reds shifted
        assertEquals(b0.toList(), blue.toList())
        // halfway between red (shifted +1) and orange (0): half the angle
        assertEquals(0.5f * Look.MIX_HUE_RAD, Look.mixAngle(15f, hz(5, 0)), 1e-6f)
        assertEquals(0f, Look.mixAngle(-1f, hz(5, 0)), 0f)
        assertEquals(Look.MIX_HUE_RAD, Look.mixAngle(0f, hz(5, 0)), 1e-6f)
    }

    private fun shade(look: Look, lin: Float, x: Int = 50, y: Int = 50, w: Int = 101, h: Int = 101): FloatArray {
        val lut = BaseLuts.generate("neutral", false)
        val p = LookProcessor(lut, look, 1, w, h, null)
        val c = p.shade(lin, lin, lin, lin, lin, lin, x, y, FloatArray(3))
        return floatArrayOf(((c shr 16) and 0xFF) / 255f, ((c shr 8) and 0xFF) / 255f, (c and 0xFF) / 255f)
    }

    @Test fun protectKeepsMidGreyAndLowersHighlights() {
        val plain = Recipe().toLook(0f).copy(sharpen = 0f)
        for (p in 1..2) {
            val prot = plain.copy(protect = p)
            assertEquals(shade(plain, 0.18f)[1], shade(prot, 0.18f)[1], 0.04f)
            assertTrue(shade(prot, 1.2f)[1] < shade(plain, 1.2f)[1])
        }
    }

    @Test fun vignetteDarkensCornersOnly() {
        val lk = Recipe(vignette = 50).toLook(0f)
        val base = Recipe().toLook(0f)
        assertEquals(shade(base, 0.18f)[1], shade(lk, 0.18f)[1], 0.005f)
        assertTrue(shade(lk, 0.18f, 0, 0)[1] < shade(base, 0.18f, 0, 0)[1] - 0.1f)
    }

    @Test fun sharpenLeavesFlatAreasAndBoostsEdges() = runBlocking {
        val w = 32; val h = 8
        val flat = IntArray(w * h) { 0xFF808080.toInt() }
        Sharpen.apply(flat, w, h, 1f, 1.5f)
        assertTrue(flat.all { it == 0xFF808080.toInt() })
        val edge = IntArray(w * h) { i -> if (i % w < w / 2) 0xFF404040.toInt() else 0xFFC0C0C0.toInt() }
        Sharpen.apply(edge, w, h, 1f, 1.5f)
        val dark = edge[3 * w + w / 2 - 1] and 0xFF
        val light = edge[3 * w + w / 2] and 0xFF
        assertTrue(dark < 0x40 && light > 0xC0)
        assertEquals(0x40, edge[3 * w + 2] and 0xFF) // far from the edge: unchanged
    }

    @Test fun cubeExportParsesBack() {
        val lut = BaseLuts.generate("soft", false, 5)
        val back = Lut.parseCube(BaseLuts.toCube(lut, "soft").byteInputStream())
        assertEquals(5, back.size)
        for (i in lut.data.indices) assertEquals(lut.data[i], back.data[i], 1e-5f)
    }
}
