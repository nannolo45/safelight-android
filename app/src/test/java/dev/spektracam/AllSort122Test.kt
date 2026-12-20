package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.2.2: "Not in a folder" and the All view's own sort. */
class AllSort122Test {
    private fun lib(): LookLibrary {
        val l = LookLibrary(mutableListOf(), mutableListOf(), null, Recipe.NONE)
        l.add("zeta", Recipe(base = "portra400")); l.add("Alpha", Recipe(base = "ektar100")); l.add("mid", Recipe(base = "doublex"))
        return l
    }

    @Test fun unfiledMeansSavedLooksOutsideQuickAndYourFolders() {
        val l = lib()
        val a = l.addFolder("A"); val b = l.addFolder("B", a.id)
        l.pin("l1")
        l.addToFolder(b.id, "l2")
        assertFalse(l.unfiled("l1"))                    // a quick look counts as filed (1.2.3)
        assertFalse(l.unfiled("l2"))                    // so does a subfolder
        assertTrue(l.unfiled("l3"))
        assertFalse(l.unfiled("film:${FILM_BASES[0].id}"))  // film stocks are never strays
        l.unpin("l1"); assertTrue(l.unfiled("l1"))
        l.deleteFolder(b.id)
        assertTrue(l.unfiled("l2"))
        assertFalse(l.unfiled("nope"))
    }

    @Test fun viewSortLeavesFoldersAlone() {
        val l = lib()
        val mine = l.folderById("mine")!!
        val list = l.folderLooks(mine)
        assertEquals(listOf("zeta", "Alpha", "mid"), list.map { it.name })
        assertEquals(listOf("Alpha", "mid", "zeta"), l.sortLooks(list, LookFolder.SORT_NAME).map { it.name })
        assertEquals(list, l.sortLooks(list, LookFolder.SORT_MANUAL))
        val byStock = l.sortLooks(list, LookFolder.SORT_STOCK).map { baseById(it.recipe.base).name.lowercase() }
        assertEquals(byStock.sorted(), byStock)
        l.activate("l3", now = 5); l.activate("l1", now = 9)
        assertEquals(listOf("l1", "l3", "l2"), l.sortLooks(list, LookFolder.SORT_RECENT).map { it.id })
        assertEquals(LookFolder.SORT_MANUAL, mine.sort)
        assertEquals(listOf("zeta", "Alpha", "mid"), l.folderLooks(mine).map { it.name })
    }
}
