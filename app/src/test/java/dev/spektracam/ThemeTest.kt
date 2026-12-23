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

    @Test fun everyFinishIsDarkAndLight() {
        // 1.5.161 (Tom): Chart and Fixer are gone; every camera finish has a dark and a light palette.
        assertEquals("m6", Themes.DARK.first().id)
        assertEquals(Themes.BODIES.size, Themes.DARK.size)
        assertEquals(Themes.BODIES.size, Themes.LIGHT.size)
        assertTrue(Themes.ALL.none { it.id == "chart" || it.id == "fixer" })
        for (b in Themes.BODIES) {
            val d = Themes.variant(b, true); val l = Themes.variant(b, false)
            assertTrue(b.id, d.dark && !l.dark && d.family == l.family && d.plate == l.plate && d.fonts == l.fonts)
            assertEquals(b.id, Themes.finish(d.id)?.id); assertEquals(b.id, Themes.finish(l.id)?.id)
        }
    }

    @Test fun resolveModes() {
        assertEquals("m6", Themes.resolve("dark", null, false).id)
        assertEquals("m6-light", Themes.resolve("light", null, false).id)
        assertEquals("m6", Themes.resolve("dark", "darkroom", false).id)   // old pick moves to the Leica M6
        assertEquals("fm2-black", Themes.resolve("system", "fm2-black", true).id)
        assertEquals("fm2-black-light", Themes.resolve("system", "fm2-black", false).id)
        assertEquals("t2-dark", Themes.resolve("dark", "t2", false).id)
        // Before 1.5.161: a dark pick and a light pick. The light one wins in Light mode unless it was Chart/Fixer.
        assertEquals("om1", Themes.resolve("dark", null, false, "om1", "chart").id)
        assertEquals("om1-light", Themes.resolve("light", null, false, "om1", "fixer").id)
        assertEquals("t2", Themes.resolve("light", null, false, "om1", "t2").id)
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
        }
    }
}
