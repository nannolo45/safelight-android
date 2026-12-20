package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.2.1: subfolders, dropping looks on folders and looks, import sections, drag auto-scroll. */
class Subfolders121Test {
    private fun lib(): LookLibrary {
        val l = LookLibrary(mutableListOf(), mutableListOf(), null, Recipe.NONE)
        for (n in listOf("A", "B", "C", "D")) l.add(n, Recipe(base = "portra400"))
        return l
    }

    private fun reparse(l: LookLibrary) =
        LookLibrary.parse(l.serializeLooks(), l.serializeSlots(), l.activeId, l.working.encode(), l.serializeFolders(), l.serializeLastUsed())

    @Test fun oldFolderDataHasNoParents() {
        val l = LookLibrary.parse("l1|A|b=gold200", "", "", null, "quick|Quick|1|manual|\nf4|Trips|1|name|l1\nmine|All mine|1|manual|\nfilm|Film stocks|1|manual|")
        assertTrue(l.folders.all { it.parent == null })
        assertEquals(listOf("l1"), l.manualIds(l.folderById("f4")!!))
    }

    @Test fun parentsRoundTripAndTreeOrder() {
        val l = lib()
        val pack = l.addFolder("Pack"); val neg = l.addFolder("Negative", pack.id); val slide = l.addFolder("Slide", pack.id)
        val fuji = l.addFolder("Fuji", slide.id)
        l.addFolder("Other")
        val p = reparse(l)
        assertEquals(pack.id, p.folderById(neg.id)!!.parent)
        assertEquals(slide.id, p.folderById(fuji.id)!!.parent)
        assertEquals(listOf("quick", "mine", "film", "Pack", "Negative", "Slide", "Fuji", "Other"),
            p.tree().map { (f, _) -> if (f.builtIn) f.id else f.name })
        assertEquals(listOf(0, 0, 0, 0, 1, 1, 2, 0), p.tree().map { it.second })
        assertEquals("Pack › Slide › Fuji", p.path(p.folderById(fuji.id)!!))
        assertEquals(pack.id, p.topOf(p.folderById(fuji.id)!!).id)
        // Tabs are the top level only.
        assertEquals(listOf("quick", "mine", "film", pack.id, p.folders.last { it.name == "Other" }.id), p.visibleFolders().map { it.id })
    }

    @Test fun badParentsAreDropped() {
        val s = "quick|Quick|1|manual||f9\nf1|One|1|manual||f2\nf2|Two|1|manual||f1\nf3|Three|1|manual||nope\nf4|Four|1|manual||film\nmine|All mine|1|manual|\nfilm|Film stocks|1|manual|"
        val l = LookLibrary.parse("", "", "", null, s)
        assertNull(l.folderById("quick")!!.parent)
        assertNull(l.folderById("f3")!!.parent)
        assertNull(l.folderById("f4")!!.parent)
        // The loop is broken: at least one of the two ends up at the top, and the tree visits every folder once.
        assertTrue(l.folderById("f1")!!.parent == null || l.folderById("f2")!!.parent == null)
        assertEquals(l.folders.size, l.tree().size)
    }

    @Test fun nestingRules() {
        val l = lib()
        val a = l.addFolder("A"); val b = l.addFolder("B", a.id); val c = l.addFolder("C", b.id)
        assertFalse(l.moveFolderTo(a.id, c.id))                 // not into its own subfolder
        assertFalse(l.moveFolderTo(a.id, a.id))
        assertFalse(l.moveFolderTo("quick", a.id))              // built-ins stay at the top
        assertFalse(l.moveFolderTo(a.id, "film"))               // nothing goes inside a built-in
        assertTrue(l.moveFolderTo(c.id, null))                  // out to the top, last
        assertNull(c.parent); assertEquals(c.id, l.children(null).last().id)
        assertTrue(l.moveFolderTo(c.id, a.id, b.id))            // inside A, before B
        assertEquals(listOf(c.id, b.id), l.children(a.id).map { it.id })
        assertTrue(l.moveFolderTo(a.id, null, "quick"))         // top level, first; B and C come along
        assertEquals(a.id, l.children(null).first().id)
        assertEquals(listOf(c.id, b.id), l.children(a.id).map { it.id })
    }

    @Test fun moveFolderStaysAmongSiblings() {
        val l = lib()
        val p = l.addFolder("P"); val x = l.addFolder("X", p.id); val y = l.addFolder("Y", p.id); val z = l.addFolder("Z", p.id)
        l.moveFolder(z.id, -1)
        assertEquals(listOf(x.id, z.id, y.id), l.children(p.id).map { it.id })
        l.moveFolder(x.id, 1)
        assertEquals(listOf(z.id, x.id, y.id), l.children(p.id).map { it.id })
        l.moveFolder(y.id, 1)
        assertEquals(listOf(z.id, x.id, y.id), l.children(p.id).map { it.id })
        assertTrue(l.children(p.id).all { it.parent == p.id })
    }

    @Test fun deletingAFolderMovesItsSubfoldersUp() {
        val l = lib()
        val a = l.addFolder("A"); val b = l.addFolder("B", a.id); val c = l.addFolder("C", b.id)
        l.addToFolder(b.id, "l1")
        assertTrue(l.deleteFolder(b.id))
        assertEquals(a.id, c.parent)
        assertNotNull(l.byId("l1"))
    }

    private fun assertNotNull(x: Any?) = assertTrue(x != null)

    @Test fun hiddenParentHidesSubfolders() {
        val l = lib()
        val a = l.addFolder("A"); val b = l.addFolder("B", a.id)
        assertTrue(l.shown(b))
        assertTrue(l.setFolderVisible(a.id, false))
        assertFalse(l.shown(b)); assertTrue(b.visible)
        // Hiding every top-level folder is refused at the last one, even with subfolders still visible.
        for (f in l.visibleFolders().drop(1)) l.setFolderVisible(f.id, false)
        assertFalse(l.setFolderVisible(l.visibleFolders().single().id, false))
    }

    @Test fun subtreeLooksAndOwners() {
        val l = lib()
        val a = l.addFolder("A"); val b = l.addFolder("B", a.id); val c = l.addFolder("C", b.id)
        l.addToFolder(a.id, "l1"); l.addToFolder(b.id, "l2"); l.addToFolder(c.id, "l3"); l.addToFolder(c.id, "l1")
        assertEquals(listOf("l1", "l2", "l3"), l.subtreeLooks(a).map { it.id })
        assertEquals(listOf(a.id, b.id, c.id), l.subtreeLooksWithOwner(a).map { it.second.id })
        l.setFolderVisible(c.id, false)
        assertEquals(listOf("l1", "l2"), l.subtreeLooksWithOwner(a, onlyShown = true).map { it.first.id })
        assertEquals(listOf("l2", "l3", "l1").take(2), l.subtreeLooks(b).map { it.id }.take(2))
    }

    @Test fun droppingLooksOnFolders() {
        val l = lib()
        val a = l.addFolder("A"); val b = l.addFolder("B", a.id)
        l.addToFolder(a.id, "l1")
        assertEquals(DropResult.MOVED, l.dropLooks(listOf("l1"), a.id, b.id))     // your folder → your folder: moves
        assertFalse(l.inFolder(a, "l1")); assertTrue(l.inFolder(b, "l1"))
        assertEquals(DropResult.ADDED, l.dropLooks(listOf("l2"), "mine", b.id))   // from All mine: added
        assertEquals(DropResult.ADDED, l.dropLooks(listOf("l1"), b.id, "quick"))  // to Quick: pinned, stays in B
        assertTrue(l.slotOf("l1") >= 0); assertTrue(l.inFolder(b, "l1"))
        assertEquals(DropResult.ADDED, l.dropLooks(listOf("l1"), "quick", a.id))  // from Quick: added, stays pinned
        assertTrue(l.slotOf("l1") >= 0)
        assertEquals(DropResult.REFUSED, l.dropLooks(listOf("l3"), b.id, "mine"))
        assertEquals(DropResult.REFUSED, l.dropLooks(listOf("l3"), b.id, "film"))
        assertEquals(DropResult.NOTHING, l.dropLooks(listOf("l2"), b.id, b.id))
        val film = "film:${FILM_BASES[0].id}"
        assertEquals(DropResult.ADDED, l.dropLooks(listOf(film), "film", a.id))
    }

    @Test fun droppingOnALook() {
        val l = lib()
        val a = l.addFolder("A"); val b = l.addFolder("B")
        listOf("l1", "l2", "l3").forEach { l.addToFolder(a.id, it) }
        l.addToFolder(b.id, "l4")
        // Same folder: reorder (down: after the target; up: before it).
        assertTrue(l.dropOnLook(listOf("l1"), a.id, a.id, "l3"))
        assertEquals(listOf("l2", "l3", "l1"), l.manualIds(a))
        assertTrue(l.dropOnLook(listOf("l1"), a.id, a.id, "l2"))
        assertEquals(listOf("l1", "l2", "l3"), l.manualIds(a))
        // From another of your folders: moved in, next to the target.
        assertTrue(l.dropOnLook(listOf("l4"), b.id, a.id, "l2"))
        assertEquals(listOf("l1", "l4", "l2", "l3"), l.manualIds(a))
        assertTrue(l.manualIds(b).isEmpty())
        // A sorted folder becomes Manual when you place a look by hand.
        a.sort = LookFolder.SORT_NAME
        assertTrue(l.dropOnLook(listOf("l3"), a.id, a.id, "l1"))
        assertEquals(LookFolder.SORT_MANUAL, a.sort)
        // Into Quick at a spot.
        l.pin("l2"); l.pin("l3")
        assertTrue(l.dropOnLook(listOf("l1"), a.id, "quick", "l2"))
        assertEquals(listOf("l1", "l2", "l3"), l.slots)
        assertTrue(l.inFolder(a, "l1"))
    }

    @Test fun importSectionsBecomeSubfolders() {
        val text = """
            # Safelight film pack 2 - 26 film simulations
            # Import: Settings > Looks > Add looks > From file...

            # --- Colour negative ---
            sfl1:Neg+One:b=gold200
            sfl1:Neg+Two:b=portra400

            # --- Slide (reversal) ---
            sfl1:Slide+One:b=ektar100
            ## Black & white
            sfl1:Mono:b=doublex
            not a code
        """.trimIndent()
        val res = Recipe.parseShareCodes(text)
        assertEquals(4, res.looks.size); assertEquals(1, res.skipped)
        assertEquals(listOf("Colour negative", "Colour negative", "Slide (reversal)", "Black & white"), res.sections)
        assertTrue(res.hasSections)
        val l = lib()
        val ids = res.looks.map { (n, r) -> l.add(n, r).id }
        val top = l.addImportFolder("Film pack 2", ids, res.sections)
        assertEquals(listOf("Colour negative", "Slide (reversal)", "Black & white"), l.children(top.id).map { it.name })
        assertEquals(2, l.manualIds(l.children(top.id)[0]).size)
        assertTrue(l.manualIds(top).isEmpty())
        assertEquals(4, l.subtreeLooks(top).size)
        // No sections: everything in the one folder, and plain comments are not sections.
        val plain = Recipe.parseShareCodes("# just a note\nsfl1:X:b=gold200\nsfl1:Y:b=gold200")
        assertFalse(plain.hasSections)
        val ids2 = plain.looks.map { (n, r) -> l.add(n, r).id }
        val f = l.addImportFolder("Plain", ids2, plain.sections, top.id)
        assertEquals(top.id, f.parent); assertEquals(2, l.manualIds(f).size); assertTrue(l.children(f.id).isEmpty())
    }

    @Test fun sectionHeadings() {
        assertEquals("Slide", Recipe.sectionOf("# --- Slide ---"))
        assertEquals("Black & white", Recipe.sectionOf("#---- Black & white ----"))
        assertEquals("Mono", Recipe.sectionOf("## Mono"))
        assertNull(Recipe.sectionOf("# Import: Settings > Looks"))
        assertNull(Recipe.sectionOf("# Safelight film pack 2 - 26 film simulations (6 Dec 2026)"))
        assertNull(Recipe.sectionOf("### "))
    }

    @Test fun folderNameFromFile() {
        assertEquals("Film pack 2", importFolderName("Safelight-film-pack-2.txt"))
        assertEquals("Leica looks v2", importFolderName("Safelight-Leica-looks-v2.txt"))
        assertEquals("My_looks".replace('_', ' ').replaceFirstChar { it.uppercase() }, importFolderName("my_looks.txt"))
        assertEquals("Imported", importFolderName(null))
        assertEquals("Imported", importFolderName("Safelight.txt"))
    }

    @Test fun dragEdgeSpeed() {
        val zone = 100f; val max = 20f
        assertEquals(0, DragEdgeScroller.speedFor(500f, 1000f, zone, max))
        assertTrue(DragEdgeScroller.speedFor(0f, 1000f, zone, max) <= -19)
        assertTrue(DragEdgeScroller.speedFor(1000f, 1000f, zone, max) >= 19)
        assertTrue(DragEdgeScroller.speedFor(90f, 1000f, zone, max) < 0)
        assertTrue(DragEdgeScroller.speedFor(910f, 1000f, zone, max) > 0)
        // A short view keeps its middle still (zone at most a fifth of it).
        assertEquals(0, DragEdgeScroller.speedFor(50f, 100f, zone, max))
        assertEquals(0, DragEdgeScroller.speedFor(10f, 0f, zone, max))
    }
}
