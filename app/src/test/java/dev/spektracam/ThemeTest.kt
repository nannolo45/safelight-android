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

    @Test fun twoDarkTwoLight() {
        // 1.5.130 (Tom): Darkroom and Leatherette are gone; camera finishes fill the dark list.
        assertEquals("m6", Themes.DARK.first().id)
        assertEquals(listOf("chart", "fixer"), Themes.LIGHT.take(2).map { it.id })
        assertEquals(22, Themes.DARK.size + Themes.LIGHT.size)
        assertTrue(Themes.DARK.all { it.dark } && Themes.LIGHT.none { it.dark })
    }

    @Test fun resolveModes() {
        assertEquals("m6", Themes.resolve("dark", null, null, false).id)
        assertEquals("m6", Themes.resolve("dark", "darkroom", null, false).id)   // old pick moves to the Leica M6
        assertEquals("chart", Themes.resolve("light", null, null, true).id)
        assertEquals("fm2-black", Themes.resolve("system", "fm2-black", "fixer", true).id)
        assertEquals("fixer", Themes.resolve("system", "fm2-black", "fixer", false).id)
        // a light id in the dark slot falls back to the default
        assertEquals("m6", Themes.resolve("dark", "chart", null, false).id)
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
