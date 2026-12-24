package dev.spektracam

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** 1.5.31 (mockup C): Settings opens on a home page with summaries; pages hold folded groups that show their values. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
class SettingsHome1531Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> {
        out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out
    }
    private fun shownTexts(root: View) = all(root).filterIsInstance<TextView>().filter { it.isShown }.map { it.text.toString() }
    private fun clickDesc(root: View, d: String): Boolean {
        val v = all(root).firstOrNull { it.contentDescription?.toString()?.startsWith(d) == true && it.hasOnClickListeners() } ?: return false
        v.performClick(); idle(); return true
    }
    private fun open(section: String?) = Robolectric.buildActivity(SettingsActivity::class.java,
        Intent(ctx, SettingsActivity::class.java).apply { if (section != null) putExtra(SettingsActivity.EXTRA_SECTION, section) }).setup().also { idle() }

    @Test fun homeListsEveryPageAndOpensThem() {
        val c = open(null); val root = c.get().window.decorView
        val t = shownTexts(root)
        for (p in listOf("Settings", "Controls", "Display", "Looks, editor & develop", "Photo", "Video", "App & Tutorial")) assertTrue("$p in $t", t.contains(p))
        assertTrue(clickDesc(root, "Photo"))
        val cap = shownTexts(root)
        assertTrue(cap.contains("Development")); assertTrue(cap.contains("Files"))
        assertTrue("video has its own page", !cap.contains("Video"))
        // Folded groups say what is set inside them.
        val sums = all(root).filterIsInstance<TextView>().filter { it.isShown && it.tag == "summary" }.map { it.text.toString() }
        assertTrue("folded groups show summaries: $sums", sums.isNotEmpty() && sums.all { it.isNotBlank() })
        c.get().onBackPressedDispatcher.onBackPressed(); idle()
        assertTrue(shownTexts(root).contains("Looks, editor & develop"))
    }

    @Test fun oldSectionNamesStillOpen() {
        val lab = open("lab"); val r = lab.get().window.decorView
        assertTrue(shownTexts(r).contains("Looks, editor & develop")); assertTrue(shownTexts(r).contains("Look editor")); assertTrue(shownTexts(r).contains("Library"))
        val v = open("video"); assertTrue(shownTexts(v.get().window.decorView).contains("Video"))
        val q = open("quick"); assertEquals(true, shownTexts(q.get().window.decorView).contains("Controls"))
    }
}
