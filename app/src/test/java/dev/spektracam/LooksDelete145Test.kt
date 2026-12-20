package dev.spektracam

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog

/** 1.4.5: Tom couldn't delete looks or folders, multi-select lagged, and the menus were stock Android popups. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class LooksDelete145Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private fun res(n: String) = javaClass.classLoader!!.getResource("packs/$n")!!.readText()
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> {
        out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out
    }
    private fun draw(root: View) {
        root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 1080, 2400); idle()
    }
    private fun desc(root: View, d: String) = all(root).first { it.contentDescription?.toString()?.startsWith(d) == true }
    private fun text(root: View, t: String) = all(root).filterIsInstance<TextView>().firstOrNull { it.text.toString() == t && it.isShown }

    private fun seed() {
        val store = Store(ctx)
        val lib = store.loadLibrary()
        val p = Recipe.parseShareCodes(res("Safelight-film-pack-3.txt"), lib.names())
        lib.addImportFolder("Film pack 3", p.looks.map { (n, r) -> lib.add(n, r).id }, p.sections)
        store.saveLibrary(lib)
    }
    private fun open() = Robolectric.buildActivity(SettingsActivity::class.java,
        Intent(ctx, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, "looks")).setup().also { idle() }

    @Test fun folderMenuIsThemedAndDeletes() {
        seed()
        val c = open(); val root = c.get().window.decorView; draw(root)
        desc(root, "Options for Film pack 3").performClick(); idle()
        val pm = ThemedPopup.last
        assertNotNull(pm)
        assertTrue(pm!!.titles().toString(), pm.titles().contains("Delete folder…"))
        assertTrue(pm.choose("Delete folder…")); idle()
        val d = ShadowAlertDialog.getLatestAlertDialog() as AlertDialog
        assertEquals(ThemedPopup.DANGER, d.getButton(AlertDialog.BUTTON_POSITIVE).currentTextColor)
        val msg = shadowOf(d).message.toString()
        assertTrue(msg, msg.contains("subfolders") && msg.contains("31 looks"))
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle()
        val lib = Store(ctx).loadLibrary()
        assertTrue(lib.folders.none { it.name == "Film pack 3" || it.name == "Colour negative" || it.name.startsWith("Slide") })
        assertTrue("pack looks gone", lib.looks.none { it.name == "Kodak ColorPlus 200" || it.name == "Fomapan 100" })
        // A built-in folder says why it has no Delete.
        draw(root)
        desc(root, "Options for Film stocks").performClick(); idle()
        assertTrue(ThemedPopup.last!!.titles().any { it.startsWith("Built-in folder") })
    }

    @Test fun multiSelectIsInstantAndDeleteIsInSight() {
        seed()
        val c = open(); val root = c.get().window.decorView; draw(root)
        desc(root, "Folder Film pack 3").performClick(); idle(); draw(root)
        desc(root, "Folder Colour negative").performClick(); idle(); draw(root)
        val a = desc(root, "Kodak ColorPlus 200"); val b = desc(root, "Kodak Pro Image 100"); val e = desc(root, "Fuji Pro 160NS")
        a.performLongClick(); idle(); draw(root)
        val a2 = desc(root, "Kodak ColorPlus 200"); val b2 = desc(root, "Kodak Pro Image 100"); val e2 = desc(root, "Fuji Pro 160NS")
        b2.performClick(); idle()
        e2.performClick(); idle()
        assertTrue("no rebuild on a tap", b2.isAttachedToWindow && a2.isAttachedToWindow)
        draw(root)
        val del = text(root, "Delete")
        assertNotNull("Delete shown", del)
        val loc = IntArray(2); del!!.getLocationOnScreen(loc)
        assertTrue("Delete on screen at ${loc[0]}", loc[0] + del.width <= 1080 && loc[0] >= 0)
        assertTrue(text(root, "3 selected") != null)
        del.performClick(); idle()
        (ShadowAlertDialog.getLatestAlertDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle()
        val lib = Store(ctx).loadLibrary()
        assertFalse(lib.looks.any { it.name == "Kodak ColorPlus 200" || it.name == "Fuji Pro 160NS" || it.name == "Kodak Pro Image 100" })
        assertTrue(lib.looks.any { it.name == "Fuji Industrial 100" })
        assertTrue(a != a2 || b != b2 || e != e2)
    }

    /** Looks also filed in another folder of yours stay; the rest of the tree goes. */
    @Test fun treeDeleteKeepsLooksFiledElsewhere() {
        val lib = Store(ctx).loadLibrary()
        val top = lib.addFolder("Top"); val sub = lib.addFolder("Sub").also { it.parent = top.id }
        val other = lib.addFolder("Other")
        val a = lib.add("A", Recipe(base = "portra400")); val b = lib.add("B", Recipe(base = "portra400")); val c = lib.add("C", Recipe(base = "portra400"))
        top.lookIds += a.id; sub.lookIds += b.id; sub.lookIds += c.id; other.lookIds += c.id
        val (tree, gone, stay) = lib.folderDeletePlan(top.id)
        assertEquals(2, tree.size); assertEquals(setOf(a.id, b.id), gone.toSet()); assertEquals(listOf(c.id), stay)
        assertTrue(lib.folderDeleteMessage(top.id).contains("1 subfolder and 2 looks"))
        assertTrue(lib.deleteFolderTree(top.id))
        assertTrue(lib.folders.none { it.id == top.id || it.id == sub.id })
        assertTrue(lib.looks.none { it.id == a.id || it.id == b.id }); assertTrue(lib.looks.any { it.id == c.id })
        assertFalse(lib.deleteFolderTree(LookFolder.MINE))
    }

    /** 1.4.9: one library view: no Folders, Add looks or shoot-screen menu cards; + Add has every way of adding. */
    @Test fun oneLibraryViewWithAddMenu() {
        seed()
        val c = open(); val root = c.get().window.decorView; draw(root)
        val texts = all(root).filterIsInstance<TextView>().map { it.text.toString() }
        assertFalse(texts.contains("Folders")); assertFalse(texts.contains("Add looks")); assertFalse(texts.contains("Looks menu on the shoot screen"))
        // 1.5.2: + Folder at the top, the accent + Add looks under the looks (Tom).
        assertTrue(texts.contains("+  Folder")); assertTrue(texts.contains("+  Add looks"))
        desc(root, "Add looks").performClick(); idle()
        val t = ThemedPopup.last!!.titles()
        assertTrue(t.toString(), t.containsAll(listOf("New look from the one in use…", "Paste look codes…", "Import a file of codes…")))
        assertFalse(t.contains("New folder…"))
        // A folder tile picks up on hold (drag), and its ⋯ has the options.
        assertTrue(desc(root, "Folder Film pack 3").hasOnLongClickListeners())
        desc(root, "Options for Film pack 3").performClick(); idle()
        assertTrue(ThemedPopup.last!!.titles().contains("Delete folder…"))
    }
}
