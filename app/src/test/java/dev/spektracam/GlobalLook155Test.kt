package dev.spektracam

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** 1.5.5: Settings › Looks › All looks acts on film looks only, on top of each look's own values. */
class GlobalLook155Test {
    @After fun clear() { GlobalLook.override = null }

    @Test fun defaultsAreZeroAndNoLookIsUntouched() {
        val film = Recipe(base = "portra400", saturation = 1)
        assertEquals(film.ownLook(0f), film.toLook(0f))
        GlobalLook.SLIDERS.forEach { assertEquals(it.key, if (it.key == "gGrainPct") 100 else 0, it.default) }
        assertEquals(Recipe.NONE.ownLook(0f), Recipe.NONE.toLook(0f))
    }

    @Test fun slidersStackOnTheLook() {
        GlobalLook.override = mapOf("gSat" to 20, "gCon" to 1, "gWarm" to -2, "gExp" to 3, "gGrainPct" to 50, "gHal" to 100, "gVib" to 25, "gSharp" to 50)
        val r = Recipe(base = "portra400", contrast = 1, grain = 40, halation = 20)
        val own = r.ownLook(0f); val l = r.toLook(0f)
        assertEquals((1f + own.saturation) * 1.2f - 1f, l.saturation, 1e-5f)
        assertEquals(own.contrast + 0.2f, l.contrast, 1e-5f)
        assertEquals(own.warm - 0.2f, l.warm, 1e-5f)
        assertEquals(1f, l.ev, 1e-5f)
        assertEquals(own.grain * 0.5f, l.grain, 1e-5f)
        assertEquals(own.halation * 2f, l.halation, 1e-5f)
        assertEquals(0.5f, l.vibrance, 1e-5f)
        assertEquals(own.sharpen * 1.5f, l.sharpen, 1e-5f)
    }
}
