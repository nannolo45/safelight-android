package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LooksSelectionTest {
    private fun lib(): LookLibrary {
        val l = LookLibrary(mutableListOf(), mutableListOf(), null, Recipe.NONE)
        l.add("A", Recipe(base = "portra400")); l.add("B", Recipe(base = "ektar100")); l.add("C", Recipe(base = "gold200")); l.add("D", Recipe(base = "gold200"))
        return l
    }

    @Test fun addToFolderIsIdempotentAndCounts() {
        val l = lib()
        val f = l.addFolder("F")
        assertEquals(2, l.addToFolder(listOf("l1", "l2", "l1"), f.id))
        assertEquals(0, l.addToFolder(listOf("l1", "l2"), f.id))
        assertEquals(1, l.addToFolder(listOf("l2", "l3", "nope"), f.id))
        assertEquals(listOf("l1", "l2", "l3"), l.manualIds(f))
        assertEquals(3, l.addToFolder(listOf("l1", "l4", "l3"), "quick"))
        assertEquals(listOf("l1", "l4", "l3"), l.slots)
        assertEquals(0, l.addToFolder(listOf("l1"), "mine"))
        assertEquals(0, l.addToFolder(listOf("l1"), "missing"))
    }

    @Test fun removeFromFolderOnlyWhereAllowed() {
        val l = lib()
        val f = l.addFolder("F"); l.addToFolder(listOf("l1", "l2"), f.id); l.addToFolder(listOf("l1", "l3"), "quick")
        assertEquals(2, l.removeFromFolder(listOf("l1", "l3", "l4"), "quick"))
        assertEquals(emptyList<String>(), l.slots)
        assertEquals(2, l.removeFromFolder(listOf("l1", "l2", "l4"), f.id))
        assertEquals(0, l.removeFromFolder(listOf("l1"), "mine"))
        assertEquals(4, l.looks.size)
    }

    @Test fun deleteLooksRemovesEverywhere() {
        val l = lib()
        val f = l.addFolder("F"); l.addToFolder(listOf("l1", "l2", "l3"), f.id); l.pin("l1"); l.pin("l2")
        l.activate("l2", now = 5)
        assertEquals(2, l.deleteLooks(listOf("l1", "l2", "film:${FILM_BASES[0].id}", "zzz")))
        assertEquals(listOf("l3", "l4"), l.looks.map { it.id })
        assertEquals(listOf("l3"), l.manualIds(f)); assertTrue(l.slots.isEmpty())
        assertNull(l.activeId); assertFalse(l.lastUsed.containsKey("l2"))
        assertEquals(0, l.deleteLooks(listOf("l1")))
    }

    @Test fun deleteKeepsWorkingRecipeWhenActiveSurvives() {
        val l = lib(); l.activate("l3"); l.working = l.working.copy(contrast = 10)
        l.deleteLooks(listOf("l1"))
        assertEquals("l3", l.activeId); assertEquals(10, l.working.contrast)
    }

    @Test fun reorderMovesDraggedLooksNextToTarget() {
        val l = lib()
        val f = l.addFolder("F"); l.addToFolder(listOf("l1", "l2", "l3", "l4"), f.id)
        assertTrue(l.reorderInFolder(f.id, listOf("l1"), "l3"))
        assertEquals(listOf("l2", "l3", "l1", "l4"), l.manualIds(f))
        assertTrue(l.reorderInFolder(f.id, listOf("l4"), "l2"))
        assertEquals(listOf("l4", "l2", "l3", "l1"), l.manualIds(f))
        assertTrue(l.reorderInFolder(f.id, listOf("l4", "l2"), "l1"))
        assertEquals(listOf("l3", "l1", "l4", "l2"), l.manualIds(f))
        assertFalse(l.reorderInFolder(f.id, listOf("l3"), "l3"))
        assertFalse(l.reorderInFolder(f.id, listOf("l3"), "nope"))
    }

    @Test fun shareCodesOnePerLineAndImportable() {
        val l = lib()
        val text = l.shareCodes(listOf("l2", "l1", "film:${FILM_BASES[0].id}"))
        assertEquals(2, text.lines().size)
        assertTrue(text.lines().all { it.startsWith("sfl1:") })
        val back = Recipe.parseShareCodes(text)
        assertEquals(listOf("B", "A"), back.looks.map { it.first })
        assertEquals("", l.shareCodes(emptyList()))
    }

    @Test fun densityIsClamped() {
        assertEquals(1, LooksDensity.gridRows(-3)); assertEquals(3, LooksDensity.gridRows(9)); assertEquals(2, LooksDensity.gridRows(2))
        assertEquals(3, LooksDensity.gridCols(0)); assertEquals(6, LooksDensity.gridCols(99)); assertEquals(4, LooksDensity.gridCols(4))
        assertEquals(3, LooksDensity.listRows(1)); assertEquals(8, LooksDensity.listRows(20)); assertEquals(5, LooksDensity.listRows(5))
        assertEquals(listOf(2, 4, 4), listOf(LooksDensity.DEF_GRID_ROWS, LooksDensity.DEF_GRID_COLS, LooksDensity.DEF_LIST_ROWS))
    }
}
