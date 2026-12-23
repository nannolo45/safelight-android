package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeTest {
    private fun lum(c: Int): Double {
        fun ch(v: Int): Double { val x = v / 255.0; return if (x <= 0.03928) x / 12.92 else Math.pow((x + 0.055) / 1.055, 2.4) }
        return 0.2126 * ch((c shr 16) and 255) + 0.7152 * ch((c shr 8) and 255) + 0.0722 * ch(c and 255)
    }
    private fun contrast(a: Int, b: Int): Double { val x = lum(a); val y = lum(b); return (maxOf(x, y) + 0.05) / (minOf(x, y) + 0.05) }

    @Test fun blackBodiesAreDarkMetalBodiesLight() {
        // 1.5.163 (Tom): a camera's black body is its dark theme, its chrome / steel / titanium body its light theme.
        assertTrue(Themes.ALL.none { it.id == "chart" || it.id == "fixer" })
        for (fam in Themes.BODIES.map { it.family }.distinct()) {
            val f = Themes.BODIES.first { it.family == fam }
            assertTrue(fam, Themes.side(f, true).dark && !Themes.side(f, false).dark)
        }
        for (id in listOf("m6-chrome", "penf", "fm2", "ae1p", "zorki4", "hb500", "om1", "f3-titanium", "t2", "sx70")) assertTrue(id, !Themes.byId(id)!!.dark)
        for (id in listOf("m6", "m6-brass", "penf-black", "fm2-black", "ae1p-black", "hb500-black", "om1-black", "f3", "t2-black", "sx70-black")) assertTrue(id, Themes.byId(id)!!.dark)
        // Chrome pages: the plate is the body's black covering; the shoot screen draws the chrome body dark.
        val fm2 = Themes.byId("fm2")!!
        assertEquals("leather", fm2.metal); assertEquals("pebble", fm2.cover); assertEquals("chrome", fm2.texture)
        val s = Themes.shoot(fm2); assertTrue(s.dark); assertEquals("satin", s.metal); assertEquals("pebble", s.texture)
        // The Zorki came in chrome only: Dark draws it on its black leatherette.
        assertEquals("zorki4-dark", Themes.side(Themes.byId("zorki4")!!, true).id)
    }

    @Test fun resolveModes() {
        assertEquals("m6", Themes.resolve("dark", null, false).id)
        assertEquals("m6-chrome", Themes.resolve("light", null, false).id)
        assertEquals("m6", Themes.resolve("dark", "darkroom", false).id)   // old pick moves to the Leica M6
        assertEquals("m6-brass", Themes.resolve("dark", "m6-brass", false).id)
        assertEquals("m6-chrome", Themes.resolve("light", "m6-brass", false).id)
        assertEquals("fm2-black", Themes.resolve("system", "fm2", true).id)
        assertEquals("fm2", Themes.resolve("system", "fm2-black", false).id)
        assertEquals("fm2", Themes.resolve("light", "fm2-light", false).id)   // 1.5.162's generated palette
        assertEquals("t2-black", Themes.resolve("dark", "t2", false).id)
        assertEquals("om1-black", Themes.resolve("dark", null, false, "om1", "chart").id)
        assertEquals("om1", Themes.resolve("light", null, false, "om1", "fixer").id)
    }

    @Test fun shootScreenIsAlwaysDark() {
        for (t in Themes.ALL) {
            val s = Themes.shoot(t)
            assertTrue(t.id, s.dark && lum(s.app) < 0.02)
            assertEquals(t.shootAccent, s.accent)
        }
    }

    @Test fun textReadsOnEveryTheme() {
        for (t in Themes.ALL) {
            assertTrue("${t.id} ink", contrast(t.ink, t.app) >= 7.0)
            assertTrue("${t.id} on-accent", contrast(t.onAccent, t.accent) >= 3.0)
            assertTrue("${t.id} accent on card", contrast(t.accent, t.card) >= 3.0)
            // 1.5.166 (Tom: descriptions hard to read): quiet text reads on the cards.
            assertTrue("${t.id} muted on card ${contrast(t.mute, t.card)}", contrast(t.mute, t.card) >= 4.5)
        }
    }
}
