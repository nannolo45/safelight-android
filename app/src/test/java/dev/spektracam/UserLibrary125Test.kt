package dev.spektracam

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/**
 * Settings › Looks opened for real (Robolectric) with a library like the user's: starter looks, old imports unfiled,
 * both packs imported into folders with sections, an extra empty folder. 1.2.6: the folder browser.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [33, 34])
@LooperMode(LooperMode.Mode.PAUSED)
class UserLibrary125Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private fun res(n: String) = javaClass.classLoader!!.getResource("packs/$n")!!.readText()
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun seed(): LookLibrary {
        val store = Store(ctx)
        val lib = store.loadLibrary()
        lib.addFolder("Leica old")
        for (f in listOf("Safelight-film-pack-2.txt", "Safelight-Leica-looks-v2.txt")) {
            Recipe.parseShareCodes(res(f), lib.names()).looks.forEach { (n, r) -> lib.add(n, r) }
        }
        for ((f, name) in listOf("Film-simulations.txt" to "Film simulations", "Leica.txt" to "Leica")) {
            val p = Recipe.parseShareCodes(res(f), lib.names())
            lib.addImportFolder(name, p.looks.map { (n, r) -> lib.add(n, r).id }, p.sections)
        }
        store.saveLibrary(lib)
        return lib
    }

    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> {
        out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out
    }
    private fun texts(root: View) = all(root).filterIsInstance<TextView>().map { it.text.toString() }
    private fun textView(root: View, t: String) = all(root).filterIsInstance<TextView>().firstOrNull { it.text.toString() == t }

    private fun click(root: View, t: String): Boolean {
        // Text that is itself tappable first (the path's "Library", not the card's title).
        val tvs = all(root).filterIsInstance<TextView>().filter { it.text.toString() == t && it.isShown }
        var cur: View? = tvs.firstOrNull { it.hasOnClickListeners() } ?: tvs.firstOrNull { tv ->
            var p: View? = tv; while (p != null && !p.hasOnClickListeners()) p = p.parent as? View; p != null
        } ?: return false
        while (cur != null && !cur.hasOnClickListeners()) cur = cur.parent as? View
        cur?.performClick(); idle(); return cur != null
    }
    private fun clickDesc(root: View, d: String): Boolean {
        val v = all(root).firstOrNull { it.contentDescription?.toString()?.startsWith(d) == true } ?: return false
        v.performClick(); idle(); return true
    }

    private fun draw(root: View) {
        val w = 1080; val h = 2400
        root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, w, h)
        root.draw(android.graphics.Canvas(android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)))
        idle()
    }

    /** No text the library shows is cut short with "…". */
    private fun assertNothingCut(root: View, what: String) {
        draw(root)
        val cut = all(root).filterIsInstance<TextView>().filter { tv -> tv.isShown && tv.layout?.let { l -> (0 until l.lineCount).any { l.getEllipsisCount(it) > 0 } } == true }
            .map { it.text.toString() }.filter { t -> t.isNotBlank() && !t.startsWith("Name") && !t.startsWith("Manual") }
        assertTrue("$what: cut off: $cut", cut.isEmpty())
    }

    private fun open(section: String) = Robolectric.buildActivity(SettingsActivity::class.java,
        Intent(ctx, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, section)
            .apply { if (section == "looks") putExtra(SettingsActivity.EXTRA_GROUP, "library") }).setup().also { idle() }

    /** 1.5.85 (Tom: deep folders are hard to get through): search and All looks reach any look without opening folders. */
    @Test fun searchAndAllLooks() {
        seed()
        val c = open("looks"); val root = c.get().window.decorView; draw(root)
        val input = all(root).filterIsInstance<android.widget.EditText>().first { it.hint?.toString()?.startsWith("Search looks") == true }
        input.setText("velvia"); idle(); draw(root)
        assertTrue(texts(root).any { it.startsWith("Fuji Velvia 50") })
        assertTrue("path shown", texts(root).any { it.startsWith("Film simulations › Slide (reversal)") })
        assertFalse("folder page hidden", all(root).filterIsInstance<TextView>().any { it.isShown && it.text.toString().equals("Not in a folder", ignoreCase = true) })
        input.setText(""); idle(); draw(root)
        assertTrue(texts(root).any { it.equals("Not in a folder", ignoreCase = true) })
        assertTrue(clickDesc(root, "All looks in one list")); draw(root)
        assertTrue(texts(root).contains("Everything"))
        assertTrue(texts(root).any { it.startsWith("Kodak Tri-X 400 push 1600") })
        assertTrue(click(root, "Leica")); draw(root)
        assertFalse(texts(root).any { it.startsWith("Kodak Tri-X 400 push 1600") && all(root).filterIsInstance<TextView>().first { t -> t.text == it }.isShown })
        assertNothingCut(root, "All looks")
    }

    @Test fun browseFoldersBackAndPath() {
        seed()
        val c = open("looks"); val root = c.get().window.decorView; draw(root)
        // Top level: every folder, then the looks that aren't in one.
        for (t in listOf("Quick", "All mine", "Film stocks", "Film simulations", "Leica", "Leica old", "Not in a folder")) assertTrue(t, texts(root).any { it.equals(t, ignoreCase = true) })
        assertNothingCut(root, "top level, grid")
        assertTrue(click(root, "Film simulations")); draw(root)
        for (t in listOf("Colour negative", "Slide (reversal)", "Black & white", "Library", "+  Add looks")) assertTrue(t, texts(root).contains(t))
        assertTrue(click(root, "Slide (reversal)")); draw(root)
        assertTrue(texts(root).any { it.startsWith("Fuji Velvia 50") })
        assertNothingCut(root, "Slide, grid")
        // ‹ goes up one level; the phone's Back too; the path jumps.
        assertTrue(clickDesc(root, "Back to Film simulations")); draw(root)
        assertTrue(texts(root).contains("Colour negative"))
        assertTrue(click(root, "Black & white")); draw(root)
        assertTrue(texts(root).any { it.startsWith("Kodak Tri-X 400 push 1600") })
        assertNothingCut(root, "Black & white, grid")
        c.get().onBackPressedDispatcher.onBackPressed(); idle(); draw(root)
        assertTrue(texts(root).contains("Slide (reversal)"))
        assertTrue(click(root, "Colour negative")); draw(root)
        assertTrue(click(root, "Library")); draw(root)
        assertTrue(texts(root).contains("All folders"))
        assertFalse(c.get().isFinishing)
        c.get().onBackPressedDispatcher.onBackPressed(); idle()
        // 1.5.31: Back at the top of a page goes to the Settings home, then leaves.
        assertFalse(c.get().isFinishing)
        assertTrue(texts(root).contains("Looks, editor & develop"))
        c.get().onBackPressedDispatcher.onBackPressed(); idle()
        assertTrue("Back on the home page leaves Settings", c.get().isFinishing)
    }

    @Test fun listViewShowsFoldersAsRowsToo() {
        seed()
        val c = open("looks"); val root = c.get().window.decorView
        assertTrue(clickDesc(root, "List")); draw(root)
        assertTrue(all(root).any { it.contentDescription?.toString()?.startsWith("Folder Film simulations") == true })
        assertNothingCut(root, "top level, list")
        assertTrue(click(root, "Film simulations")); assertTrue(click(root, "Colour negative")); draw(root)
        assertNothingCut(root, "Colour negative, list")
    }

    @Test fun builtInFoldersLookLikeYourFolders() {
        seed()
        val c = open("looks"); val root = c.get().window.decorView
        // Film stocks mixes colour and B&W: two plain sections, as a folder of yours would have.
        assertTrue(click(root, "Film stocks")); draw(root)
        assertTrue(texts(root).contains("Colour")); assertTrue(texts(root).contains("B&W"))
        assertTrue(clickDesc(root, "Back to the top level")); draw(root)
        assertTrue(click(root, "Quick")); draw(root)
        assertTrue(texts(root).contains("Daily Neg"))
        assertNothingCut(root, "Quick")
        // Every sort and filter still builds.
        val sortBtn = all(root).first { it.contentDescription?.toString()?.startsWith("Sort and filter") == true }
        sortBtn.performClick(); idle(); draw(root)
        for (t in listOf("Name", "Film stock", "Recently used", "Manual", "B&W", "Colour", "All")) { assertTrue(t, click(root, t)); draw(root) }
    }

    @Test fun fromAnotherTabToLooks() {
        seed()
        for (start in listOf("controls", "quick", "display", "capture", "more")) {
            val c = open(start); val root = c.get().window.decorView; draw(root)
            // 1.5.31: pages are reached from the Settings home (‹), not bottom tabs.
            assertTrue(start, clickDesc(root, "Back to Settings")); draw(root)
            assertTrue(start, click(root, "Looks, editor & develop")); draw(root)
            assertTrue(start, texts(root).contains("Library"))
            c.pause().stop().destroy()
        }
    }

    @Test fun aSavedCrashIsShownWithCopyAndDismiss() {
        seed()
        CrashLog.record(ctx, IllegalStateException("boom"), "test")
        val c = open("looks"); val root = c.get().window.decorView; draw(root)
        assertTrue(texts(root).contains("Safelight closed unexpectedly"))
        assertTrue(texts(root).any { it.contains("IllegalStateException: boom") })
        assertTrue(click(root, "Copy details"))
        assertTrue(click(root, "Dismiss"))
        assertTrue(CrashLog.read(ctx) == null)
        // After a crash Settings opens on App; Looks, editor & develop is one step away through the home page (1.5.31).
        assertTrue(clickDesc(root, "Back to Settings")); assertTrue(click(root, "Looks, editor & develop")); draw(root)
        assertTrue(texts(root).contains("Library"))
    }

    @Test fun mixUndoKeepsOneHistoryPerLook() {
        val u = MixUndo(limit = 3)
        u.forLook("a")
        val z = List(12) { 0 }
        u.push(z to z); u.push(z to z)                 // the same state twice is one step
        u.push(z.toMutableList().also { it[0] = 2 } to z)
        assertEquals(2, generateSequence { u.pop() }.count())
        u.push(z to z); u.forLook("b")
        assertFalse(u.canUndo)
        repeat(5) { i -> u.push(z.toMutableList().also { it[1] = i } to z) }
        assertEquals(3, generateSequence { u.pop() }.count())
    }

    @Test fun folderCountsIncludeSubfolders() {
        seed()
        val c = open("looks"); val root = c.get().window.decorView; draw(root)
        assertTrue(all(root).any { it.contentDescription?.toString() == "Folder Film simulations, 26 looks · 3 folders" })
        assertTrue(all(root).any { it.contentDescription?.toString() == "Folder Leica, 20 looks · 3 folders" })
        // Tiles fill the row: the right edge of the second folder tile reaches the right edge of the first row's space.
        val tiles = all(root).filter { it.contentDescription?.toString()?.startsWith("Folder ") == true && it.parent is ViewGroup }
        val row = tiles.first().parent as ViewGroup
        val last = (0 until row.childCount).map { row.getChildAt(it) }.last()
        assertEquals(row.width - row.paddingRight, last.right)
    }

    @Test fun unrolledShowsEveryFolderInPlace() {
        seed()
        val c = open("looks"); val root = c.get().window.decorView
        assertTrue(clickDesc(root, "Show what's inside folders")); draw(root)
        // Folder headings with their looks under them, subfolders inside, Colour / B&W where a folder mixes them.
        for (t in listOf("Quick", "Film stocks", "Film simulations", "Colour negative", "Slide (reversal)", "Black & white", "Leica", "Core", "Daily Neg", "Colour", "B&W"))
            assertTrue(t, texts(root).contains(t))
        assertTrue(texts(root).any { it.startsWith("Fuji Velvia 50") })
        assertNothingCut(root, "unrolled, grid")
        // Fold one folder, then collapse all and expand all.
        // The old import of Velvia sits unfiled at the top level; the copy in Film simulations goes when it folds.
        assertEquals(4, texts(root).count { it.startsWith("Fuji Velvia 50") })  // unfiled, All mine ×2, Film simulations
        assertTrue(click(root, "Film simulations")); draw(root)
        assertEquals(3, texts(root).count { it.startsWith("Fuji Velvia 50") })
        // (Daily Neg is the look in use, named in the Lab card above, so check another quick look.)
        assertTrue(texts(root).contains("Mono Street"))
        assertTrue(click(root, "Collapse")); draw(root)
        assertFalse(texts(root).contains("Mono Street"))
        assertTrue(click(root, "Expand")); draw(root)
        assertTrue(texts(root).contains("Mono Street"))
        // List view and inside a folder too.
        assertTrue(clickDesc(root, "List")); draw(root)
        assertNothingCut(root, "unrolled, list")
        assertTrue(clickDesc(root, "Show what's inside folders")); draw(root)
        assertTrue(texts(root).contains("All folders"))
    }
}
