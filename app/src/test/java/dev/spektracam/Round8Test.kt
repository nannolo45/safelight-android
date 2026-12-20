package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.9.4: the action list and its migration, lock-button defaults, folder paging. */
class Round8Test {
    @Test fun actionIdsAreUniqueAndGrouped() {
        val ids = Controls.ACTIONS.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(listOf("Menus", "Camera", "Looks", "Display", "Other"), Controls.GROUPS)
        for (a in listOf("looks", "exp", "wb", "focus", "drive", "frame", "display", "format", "recipe", "base",
            "lock", "ael", "afl", "flip", "timer", "raw", "next", "prev", "nolook", "compare",
            "grid", "level", "histogram", "clipping", "peaking", "none")) assertTrue(a, Controls.isAction(a))
    }

    @Test fun oldValuesMigrate() {
        // 0.9.3 stored menu ids for the d-pad and compare / lab / reset / none for the double tap.
        for (old in listOf("looks", "recipe", "wb", "exp", "base", "focus", "drive", "frame", "display", "format", "none", "compare", "lab", "reset"))
            assertEquals(old, Controls.migrate(old, "x"))
        assertEquals("looks", Controls.migrate("bogus", "looks"))
        assertEquals("compare", Controls.migrate(null, Controls.DEFAULT_DOUBLE_TAP))
        assertEquals(setOf('u', 'l', 'r', 'd'), Controls.DEFAULT_DPAD.keys)
        Controls.DEFAULT_DPAD.values.forEach { assertTrue(Controls.isMenu(it)) }
    }

    @Test fun menusAreActionsToo() {
        for ((id, _) in Controls.MENUS) if (id != "none") assertTrue(id, Controls.isAction(id) && Controls.isMenu(id))
        assertFalse(Controls.isMenu("lock"))
        assertEquals("Nothing", Controls.actionName("none"))
        assertEquals("AE + AF lock", Controls.actionName("lock"))
    }

    @Test fun lockDefaults() {
        assertEquals("both", Controls.DEFAULT_LOCK_BUTTON)
        assertEquals("pad", Controls.DEFAULT_LOCK_SLOT)
        assertEquals(listOf("off", "both", "ae", "af"), Controls.LOCK_BUTTONS.map { it.first })
        assertEquals(listOf("pad", "lock"), Controls.LOCK_SLOTS.map { it.first })
        assertEquals("AE·AF", Controls.lockLabel("both"))
        assertEquals("AE", Controls.lockLabel("ae"))
        assertEquals("AF", Controls.lockLabel("af"))
    }

    @Test fun lockPinnablesExist() {
        val ids = Controls.PINNABLE.map { it.first }
        assertTrue("ael" in ids && "afl" in ids)
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test fun pagingColumnsStopAtTheEnd() {
        assertEquals(0, LooksPaging.columns(0, 2))
        assertEquals(1, LooksPaging.columns(1, 2))
        assertEquals(3, LooksPaging.columns(5, 2))
        assertEquals(5, LooksPaging.columns(5, 1))
        assertEquals(2, LooksPaging.columns(7, 4))
        assertEquals(0 until 2, LooksPaging.column(5, 2, 0))
        assertEquals(4 until 5, LooksPaging.column(5, 2, 2))
        assertTrue(LooksPaging.column(5, 2, 3).isEmpty())
        // every look lands in exactly one column
        val all = (0 until LooksPaging.columns(11, 3)).flatMap { LooksPaging.column(11, 3, it).toList() }
        assertEquals((0 until 11).toList(), all)
    }

    @Test fun pagingCardWidthAndInitialFolder() {
        assertEquals(90, LooksPaging.cardWidth(380, 6, 4))
        assertEquals(55, LooksPaging.cardWidth(380, 10, 6))
        assertEquals(1, LooksPaging.initialFolder(listOf("quick", "mine", "film")) { it == "mine" })
        assertEquals(0, LooksPaging.initialFolder(listOf("quick", "mine")) { false })
    }
}
