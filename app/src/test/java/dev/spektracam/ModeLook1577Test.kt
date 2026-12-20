package dev.spektracam

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 1.5.77 (Tom): photo and video remember their own last look, edits included. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ModeLook1577Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun lib(): LookLibrary {
        val l = LookLibrary(mutableListOf(), mutableListOf(), null, Recipe.NONE)
        l.add("Warm", Recipe(strength = 80)); l.add("Cool", Recipe(strength = 60))
        return l
    }

    @Test fun eachModeGetsItsOwnLook() {
        ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE).edit().clear().apply()
        val s = Store(ctx); val l = lib()
        l.activate("l1")
        // Photo → video, first time: video has nothing stored, the photo look stays.
        s.saveModeLook(false, l)
        assertFalse(s.restoreModeLook(true, l))
        assertEquals("l1", l.activeId)
        // In video: pick Cool and edit it, then back to photo.
        l.activate("l2"); l.working = l.working.copy(strength = 33)
        s.saveModeLook(true, l)
        assertTrue(s.restoreModeLook(false, l))
        assertEquals("l1", l.activeId); assertEquals(80, l.working.strength)
        // And to video again: the edited Cool comes back.
        s.saveModeLook(false, l)
        assertTrue(s.restoreModeLook(true, l))
        assertEquals("l2", l.activeId); assertEquals(33, l.working.strength)
    }

    @Test fun deletedLookKeepsItsRecipe() {
        ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE).edit().clear().apply()
        val s = Store(ctx); val l = lib()
        l.activate("l2"); s.saveModeLook(true, l)
        l.looks.removeAll { it.id == "l2" }
        l.activate(null)
        assertTrue(s.restoreModeLook(true, l))
        assertNull(l.activeId); assertEquals(60, l.working.strength)
    }
}
