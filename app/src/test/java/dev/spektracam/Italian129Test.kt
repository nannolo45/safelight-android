package dev.spektracam

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Insets
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File

/** 1.2.9: the Italian UI, and the screens kept clear of the 3-button navigation bar. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [33, 34])
@LooperMode(LooperMode.Mode.PAUSED)
class Italian129Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private val tsv = File("src/main/assets/i18n/it.tsv").readText()

    @After fun off() { Tr.useForTest(null) }

    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> {
        out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out
    }

    private fun draw(root: View, settle: Boolean = true) {
        // 1.5.131: the screen's own width (1176 px here): Settings wraps its chip rows for it, so a narrower draw squeezed row ends.
        val w = root.resources.displayMetrics.widthPixels; val h = 2400
        root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, w, h)
        Tr.walk(root)
        root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, w, h)
        root.draw(android.graphics.Canvas(android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)))
        if (settle) idle()
    }

    // Words that only English text has: every word of the dictionary's English side that its Italian side never uses.
    private val english: Set<String> by lazy {
        val keys = HashSet<String>(); val vals = HashSet<String>()
        for (l in tsv.lines()) { val t = l.indexOf('\t'); if (t < 0 || l.startsWith("#")) continue
            Regex("[A-Za-z']{3,}").findAll(l.substring(0, t)).forEach { keys += it.value.lowercase() }
            Regex("[A-Za-zÀ-ÿ']{3,}").findAll(l.substring(t + 1)).forEach { vals += it.value.lowercase() } }
        keys - vals - setOf("safelight", "spektra", "spektrafilm", "sfl", "spk", "lightroom", "darktable", "sequator", "pictures", "documents",
            "movies", "night", "nomedia", "xmp", "andrea", "volpato", "ibm", "plex", "sans", "mono", "sil", "open", "font", "license", "hevc", "dng",
            "jpeg", "jpegs", "raw", "neg", "daily", "rich", "day", "quiet", "street", "portra", "gold", "leica", "film", "english")
    }

    private val names: Set<String> by lazy { Store(ctx).loadLibrary().names().toSet() }
    private val seen = File("build/it-screens.txt")

    /** Shown text (and TalkBack labels) that still reads as English. Everything shown is also written to build/it-screens.txt for review. */
    private fun untranslated(root: View): List<String> {
        val out = ArrayList<String>()
        val shown = ArrayList<String>()
        for (v in all(root)) {
            if (!v.isShown) continue
            val ts = ArrayList<String>()
            if (v is TextView && v !is EditText && v.text !is android.text.Spanned) ts += v.text.toString()
            v.contentDescription?.let { ts += it.toString() }
            shown += ts
            for (s in ts) if (s !in names && Regex("[A-Za-z']{3,}").findAll(s).any { it.value.lowercase() in english }) out += s
        }
        seen.appendText(shown.distinct().joinToString("\n", postfix = "\n----\n"))
        return out.distinct()
    }

    /** Italian is longer: nothing may end in "…" (look names in narrow tiles excepted). */
    private fun cutOff(root: View) = all(root).filterIsInstance<TextView>().filter { tv ->
        tv.isShown && tv.text.toString() !in names && tv.layout?.let { l -> (0 until l.lineCount).any { l.getEllipsisCount(it) > 0 } } == true
    }.map { it.text.toString() }

    private fun open(section: String) = Robolectric.buildActivity(SettingsActivity::class.java,
        Intent(ctx, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, section)
            .apply { if (section == "looks") putExtra(SettingsActivity.EXTRA_GROUP, "library") }).setup().also { idle() }

    private fun click(root: View, t: String): Boolean {
        val v = all(root).filterIsInstance<TextView>().firstOrNull { it.text.toString() == t && it.isShown } ?: return false
        var cur: View? = v; while (cur != null && !cur.hasOnClickListeners()) cur = cur.parent as? View
        cur?.performClick(); idle(); return cur != null
    }

    @Test fun dictionaryIsWellFormed() {
        for (l in tsv.lines()) {
            if (l.isBlank() || l.startsWith("#")) continue
            val p = l.split('\t'); assertEquals(l, 2, p.size)
            val ph = { s: String -> Regex("\\{\\d+\\}").findAll(s).map { it.value }.toSortedSet() }
            assertEquals("placeholders: $l", ph(p[0]), ph(p[1]))
        }
    }

    @Test fun lookupRules() {
        Tr.useForTest(tsv)
        assertEquals("Esposizione", Tr.t("Exposure"))
        assertEquals("OGNI FOTO", Tr.t("EACH PHOTO"))                                  // caps()
        assertEquals("“Portra 400” spostato in Rapidi", Tr.t("Moved “Portra 400” to Quick"))  // template, captured folder translated
        assertEquals("Torna a Leica", Tr.t("Back to Leica"))                            // user names stay
        assertEquals("Torna al livello principale", Tr.t("Back to the top level"))
        assertEquals("Ordine: Nome  ✓", Tr.t("Sort: Name  ✓"))                         // symbols around a word
        assertEquals("LOOK · PORTRA 400", Tr.t("LOOK · PORTRA 400"))
        assertEquals("Impostazioni › Pellicole", Tr.t("Settings › Film stocks"))
        assertEquals("‹  Look", Tr.t("‹  Looks"))
        assertEquals("3 look · 2 cartelle", Tr.t("3 looks · 2 folders"))
        assertEquals("Leica old", Tr.t("Leica old"))
        assertEquals("Chiaro", Tr.t("Light", "theme")); assertEquals("Luce", Tr.t("Light"))
        Tr.useForTest(null)
        assertEquals("Exposure", Tr.t("Exposure"))
    }

    @Test fun everySettingsTabIsItalian() {
        prefs.edit().putString(Tr.PREF, "it").apply()
        Store(ctx).let { s -> val lib = s.loadLibrary(); lib.addFolder("Leica"); s.saveLibrary(lib) }
        val missing = LinkedHashSet<String>(); val cut = LinkedHashSet<String>()
        // 1.3.11: Settings groups fold; read every group's text.
        SettingsActivity.unfoldAllForTest = true
        for (sec in listOf("controls", "quick", "display", "looks", "capture", "more")) {
            val c = open(sec); val root = c.get().window.decorView; draw(root)
            assertTrue(Tr.active)
            missing += untranslated(root).map { "$sec: $it" }
            cut += cutOff(root).map { "$sec: $it" }
            c.pause().stop().destroy()
        }
        SettingsActivity.unfoldAllForTest = false
        // Deeper in the library: a folder, the sort menu, list view.
        val c = open("looks"); val root = c.get().window.decorView; draw(root)
        assertTrue(click(root, "Pellicole")); draw(root); missing += untranslated(root).map { "film stocks: $it" }
        all(root).firstOrNull { it.contentDescription?.toString()?.startsWith("Ordina e filtra") == true }?.performClick(); idle(); draw(root)
        missing += untranslated(root).map { "sort: $it" }
        assertTrue("Untranslated:\n" + missing.joinToString("\n"), missing.isEmpty())
        assertTrue("Cut off in Italian:\n" + cut.joinToString("\n"), cut.isEmpty())
    }

    @Test fun labIsItalian() {
        prefs.edit().putString(Tr.PREF, "it").apply()
        val c = Robolectric.buildActivity(LabActivity::class.java).setup().also { idle() }
        val root = c.get().window.decorView; draw(root)
        val missing = untranslated(root)
        assertTrue("Untranslated:\n" + missing.joinToString("\n"), missing.isEmpty())
    }

    @Test fun englishStaysEnglish() {
        prefs.edit().putString(Tr.PREF, "en").apply()
        val c = open("more"); val root = c.get().window.decorView; draw(root)
        assertTrue(all(root).filterIsInstance<TextView>().any { it.text.toString() == "Appearance" })
        assertTrue(all(root).filterIsInstance<TextView>().any { it.text.toString() == "Italiano" })
    }

    // ---------- navigation bar ----------

    private fun threeButtons(content: View, bottomPx: Int) {
        val ins = WindowInsets.Builder().setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, bottomPx)).build()
        content.dispatchApplyWindowInsets(ins)
    }

    /** Where [v] ends, in window coordinates. */
    private fun bottomOf(v: View): Int { val p = IntArray(2); v.getLocationInWindow(p); return p[1] + v.height }

    class Host : Activity()

    @Test fun shootControlsSitAboveTheButtonBar() {
        val c = Robolectric.buildActivity(Host::class.java).setup()
        val a = c.get()
        Themes.apply(a, shoot = true)
        a.setContentView(R.layout.activity_main)
        idle()
        val content = a.findViewById<View>(android.R.id.content)
        val nav = 144                                         // 48 dp at xxhdpi
        threeButtons(content, nav)
        assertEquals(nav, content.paddingBottom)
        draw(a.window.decorView, settle = false)
        val h = a.window.decorView.height
        val shutter = a.findViewById<View>(R.id.shutter); val row = a.findViewById<View>(R.id.shutterRow)
        assertTrue("shutter row ends ${bottomOf(row)}, bar starts ${h - nav}", bottomOf(row) <= h - nav)
        assertTrue(bottomOf(shutter) <= h - nav)
        assertEquals(h - nav, SystemBars.usableHeight(a))
        // Gesture navigation: just the handle's strip.
        threeButtons(content, 48); assertEquals(48, content.paddingBottom)
    }

    @Test fun settingsScrollEndsAboveTheButtonBar() {
        val c = open("more"); val a = c.get()
        val content = a.findViewById<View>(android.R.id.content)
        threeButtons(content, 144); draw(a.window.decorView, settle = false)
        assertEquals(144, content.paddingBottom)
        val h = a.window.decorView.height
        for (i in 0 until (content as ViewGroup).childCount) assertTrue(bottomOf(content.getChildAt(i)) <= h - 144)
    }
}
