package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LookFoldersTest {
    private fun lib(): LookLibrary {
        val l = LookLibrary(mutableListOf(), mutableListOf(), null, Recipe.NONE)
        l.add("Zeta", Recipe(base = "portra400")); l.add("alpha", Recipe(base = "ektar100")); l.add("Mid", Recipe(base = "gold200"))
        l.pin("l2"); l.pin("l1")
        return l
    }

    @Test fun migrationFromOldDataGivesThreeVisibleFolders() {
        val l = LookLibrary.parse("l1|A|b=gold200", "l1", "", null)
        assertEquals(listOf("quick", "mine", "film"), l.folders.map { it.id })
        assertTrue(l.folders.all { it.visible && it.sort == "manual" })
        assertEquals(listOf("l1"), l.manualIds(l.folderById("quick")!!))
        assertEquals(FILM_BASES.size + 1, l.manualIds(l.folderById("film")!!).size)  // 1.5.149: and Standard camera
    }

    @Test fun encodeDecodeRoundTrip() {
        val l = lib()
        val f = l.addFolder("Trip | 1"); l.addToFolder(f.id, "l3"); l.addToFolder(f.id, "l1")
        l.setSort(f.id, "name"); l.setFolderVisible("film", false); l.moveFolder(f.id, -3)
        l.moveInFolder("mine", "l3", -2)
        l.activate("l2", now = 500L)
        val p = LookLibrary.parse(l.serializeLooks(), l.serializeSlots(), l.activeId, l.working.encode(), l.serializeFolders(), l.serializeLastUsed())
        assertEquals(l.folders.map { it.id }, p.folders.map { it.id })
        assertEquals(l.folders.map { it.visible }, p.folders.map { it.visible })
        assertEquals("Trip / 1", p.folderById(f.id)!!.name)
        assertEquals("name", p.folderById(f.id)!!.sort)
        assertEquals(l.manualIds(l.folderById("mine")!!), p.manualIds(p.folderById("mine")!!))
        assertEquals(500L, p.lastUsed["l2"])
    }

    @Test fun multiMembershipAndRemoval() {
        val l = lib()
        val a = l.addFolder("A"); val b = l.addFolder("B")
        l.addToFolder(a.id, "l1"); l.addToFolder(b.id, "l1"); l.addToFolder(a.id, "l1")
        assertEquals(listOf("l1"), l.manualIds(a)); assertEquals(listOf("l1"), l.manualIds(b))
        assertTrue(l.inFolder(l.folderById("quick")!!, "l1"))
        assertTrue(l.removeFromFolder(a.id, "l1")); assertFalse(l.inFolder(a, "l1")); assertTrue(l.inFolder(b, "l1"))
        assertFalse(l.removeFromFolder("mine", "l1"))
        l.remove("l1")
        assertTrue(l.manualIds(b).isEmpty())
        assertTrue(l.deleteFolder(b.id)); assertFalse(l.deleteFolder("quick"))
    }

    @Test fun quickFolderFollowsSlotsAndMoves() {
        val l = lib()
        val q = l.folderById("quick")!!
        assertEquals(listOf("l2", "l1"), l.manualIds(q))
        l.moveInFolder("quick", "l1", -1)
        assertEquals(listOf("l1", "l2"), l.manualIds(q)); assertEquals(listOf("l1", "l2"), l.slots)
        l.addToFolder("quick", "film:${FILM_BASES[0].id}")
        assertEquals(3, l.manualIds(q).size)
        l.removeFromFolder("quick", "l1"); assertEquals(-1, l.slotOf("l1"))
    }

    @Test fun sorts() {
        val l = lib()
        val m = l.folderById("mine")!!
        assertEquals(listOf("Zeta", "alpha", "Mid"), l.folderLooks(m).map { it.name })
        m.sort = "name"
        assertEquals(listOf("alpha", "Mid", "Zeta"), l.folderLooks(m).map { it.name })
        m.sort = "stock"
        val stocks = l.folderLooks(m).map { baseById(it.recipe.base).name.lowercase() }
        assertEquals(stocks.sorted(), stocks)
        m.sort = "recent"
        l.activate("l3", now = 10); l.activate("l1", now = 20)
        assertEquals(listOf("l1", "l3", "l2"), l.folderLooks(m).map { it.id })
        m.sort = "manual"
        l.moveInFolder("mine", "l3", -2)
        assertEquals(listOf("l3", "l1", "l2"), l.folderLooks(m).map { it.id })
    }

    @Test fun atLeastOneFolderVisible() {
        val l = lib()
        assertTrue(l.setFolderVisible("quick", false)); assertTrue(l.setFolderVisible("film", false))
        assertFalse(l.setFolderVisible("mine", false))
        assertEquals(listOf("mine"), l.visibleFolders().map { it.id })
        val f = l.addFolder("X"); l.setFolderVisible("mine", false); l.deleteFolder(f.id)
        assertEquals(1, l.visibleFolders().size)
        // stored data with everything hidden recovers
        val p = LookFolder.parse("quick|Quick|0|manual|\nmine|All|0|manual|\nfilm|Film|0|manual|")
        assertTrue(p.any { it.visible })
    }

    @Test fun builtInsRestoredAndBadDataTolerated() {
        val p = LookFolder.parse("f1|Mine|1|bogus|a,b,a\ngarbage")
        assertEquals(listOf("f1", "quick", "mine", "film"), p.map { it.id })
        assertEquals("manual", p[0].sort); assertEquals(listOf("a", "b"), p[0].lookIds)
    }

    @Test fun importFolderHelper() {
        val l = lib()
        val f = l.addFolderWith("Imported", listOf("l1", "l2", "nope"))
        assertEquals(listOf("l1", "l2"), l.manualIds(f))
    }
}
