package dev.spektracam

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File

/** 1.5.160: German and Russian. Every text the Italian dictionary has, the screens in each language, Russian counts. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Languages15160Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun tsv(code: String) = File("src/main/assets/i18n/$code.tsv").readText()
    private fun entries(code: String) = tsv(code).lines().filter { it.isNotBlank() && !it.startsWith("#") }
        .map { l -> l.split('\t').also { assertEquals("$code: $l", 2, it.size) } }

    @After fun off() { Tr.useForTest(null); SettingsActivity.unfoldAllForTest = false }

    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> {
        out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out
    }

    private fun draw(root: View, name: String, h: Int = 2400) {
        val w = root.resources.displayMetrics.widthPixels
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (pass in 0..1) {
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, w, h); Tr.walk(root)
        }
        root.draw(Canvas(bmp)); idle()
        File("build/lang").apply { mkdirs() }.resolve("$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Shown text with a word that only the English side of the dictionary has. */
    private fun untranslated(root: View, code: String, names: Set<String>): List<String> {
        val keys = HashSet<String>(); val vals = HashSet<String>()
        for ((k, v) in entries(code)) {
            Regex("[A-Za-z']{3,}").findAll(k).forEach { keys += it.value.lowercase() }
            Regex("[\\p{L}']{3,}").findAll(v).forEach { vals += it.value.lowercase() }
        }
        val english = keys - vals - setOf("safelight", "portra", "gold", "leica", "street", "night", "daily", "rich", "day", "quiet", "film", "english")
        return all(root).filter { it.isShown }.flatMap { v ->
            listOfNotNull((v as? TextView)?.takeIf { it !is EditText && it.text !is android.text.Spanned }?.text?.toString(), v.contentDescription?.toString())
        }.filter { s -> s !in names && Regex("[A-Za-z']{3,}").findAll(s).any { it.value.lowercase() in english } }.distinct()
    }

    private fun cutOff(root: View, names: Set<String>) = all(root).filterIsInstance<TextView>().filter { tv ->
        tv.isShown && tv.text.toString() !in names && tv.layout?.let { l -> (0 until l.lineCount).any { l.getEllipsisCount(it) > 0 } } == true
    }.map { it.text.toString() }

    @Test fun everyDictionaryHasTheSameTexts() {
        val keys = entries("it").map { it[0] }.toSet()
        for (code in Tr.CHOICES.map { it.first } - setOf("auto", "en", "it")) {
            val e = entries(code)
            assertEquals(code, emptySet<String>(), keys - e.map { it[0] }.toSet())
            for ((k, v) in e) {
                val ph = { s: String -> Regex("\\{\\d+\\}").findAll(s).map { it.value }.toSortedSet() }
                assertEquals("$code: $k", ph(k), ph(v)); assertTrue("$code: $k", v.isNotBlank())
                Regex("\\{(\\d+)#([^}]*)\\}").findAll(v).forEach { assertEquals("$code: $v", 3, it.groupValues[2].split('|').size); assertTrue("{${it.groupValues[1]}}" in ph(k)) }
            }
        }
    }

    @Test fun russianCounts() {
        Tr.useForTest(tsv("ru"), "ru")
        assertEquals("1 стиль", Tr.t("1 look")); assertEquals("3 стиля", Tr.t("3 looks")); assertEquals("5 стилей", Tr.t("5 looks"))
        assertEquals("11 стилей", Tr.t("11 looks")); assertEquals("21 стиль", Tr.t("21 looks")); assertEquals("112 стилей", Tr.t("112 looks"))
        assertEquals("3 стиля · 2 папки", Tr.t("3 looks · 2 folders"))
        assertEquals("КАЖДОЕ ФОТО", Tr.t("EACH PHOTO"))
        assertEquals("«Portra 400» перемещён → Быстрые", Tr.t("Moved “Portra 400” to Quick"))
    }

    @Test fun germanLookup() {
        Tr.useForTest(tsv("de"), "de")
        assertEquals("„Portra 400“ nach Schnell verschoben", Tr.t("Moved “Portra 400” to Quick"))
        assertEquals("Hell", Tr.t("Light", "theme")); assertEquals("Licht", Tr.t("Light"))
        assertEquals("Einstellungen › Filme", Tr.t("Settings › Film stocks"))
    }

    @Test fun automaticFollowsThePhone() {
        assertEquals("de", Tr.pick("auto", "de")); assertEquals("ru", Tr.pick("auto", "ru")); assertEquals("it", Tr.pick("auto", "it"))
        assertEquals("en", Tr.pick("auto", "fr")); assertEquals("en", Tr.pick("en", "de")); assertEquals("ru", Tr.pick("ru", "de"))
    }

    private fun screens(code: String) {
        prefs.edit().putString(Tr.PREF, code).apply()
        val names = Store(ctx).loadLibrary().names().toSet() + Tr.CHOICES.map { it.second }
        val missing = LinkedHashSet<String>(); val cut = LinkedHashSet<String>()
        SettingsActivity.unfoldAllForTest = true
        for (sec in listOf("home", "controls", "quick", "display", "looks", "capture", "more")) {
            val i = Intent(ctx, SettingsActivity::class.java); if (sec != "home") i.putExtra(SettingsActivity.EXTRA_SECTION, sec)
            val c = Robolectric.buildActivity(SettingsActivity::class.java, i).setup().also { idle() }
            val root = c.get().window.decorView; draw(root, "$code-$sec", if (sec == "home") 2400 else 9000)
            assertEquals(code, Tr.lang)
            missing += untranslated(root, code, names).map { "$sec: $it" }; if (sec != "home") cut += cutOff(root, names).map { "$sec: $it" }   // home rows: one-line summaries, cut by design
            c.pause().stop().destroy()
        }
        SettingsActivity.unfoldAllForTest = false
        val lab = Robolectric.buildActivity(LabActivity::class.java).setup().also { idle() }
        lab.get().window.decorView.let { draw(it, "$code-lab"); missing += untranslated(it, code, names).map { "lab: $it" }; cut += cutOff(it, names).map { "lab: $it" } }
        lab.pause().stop().destroy()
        for (p in 0 until IntroActivity.PAGES) {
            val c = Robolectric.buildActivity(IntroActivity::class.java, Intent(ctx, IntroActivity::class.java).putExtra(IntroActivity.EXTRA_PAGE, p)).setup().also { idle() }
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(3000))
            c.get().window.decorView.let { draw(it, "$code-intro$p"); missing += untranslated(it, code, names).map { "intro $p: $it" }; cut += cutOff(it, names).map { "intro $p: $it" } }
            c.pause().stop().destroy()
        }
        assertTrue("Untranslated:\n" + missing.joinToString("\n") + "\nCut off:\n" + cut.joinToString("\n"), missing.isEmpty() && cut.isEmpty())
    }

    @Test fun screensInGerman() = screens("de")
    @Test fun screensInRussian() = screens("ru")
}
