package dev.spektracam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.After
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File

/** 1.5.69: the first-run intro. 1.5.134: four pages (welcome, access, the phone check, choices), then the walk. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Intro1569Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private val tsv = File("src/main/assets/i18n/it.tsv").readText()

    @After fun off() { Tr.useForTest(null); Lenses.useForTest(null); PhoneCheck.useForTest(null, null) }

    private fun cam(id: String, front: Boolean, focal: Float, diag: Float, mp: Float, minFocus: Float = 10f, manual: Boolean = true) =
        Lenses.Cam(id, front, focal, diag, (mp * 1e6).toLong(), minFocus, true, manual, !front, true, false, false, 1f, 10f)

    private fun facts(raw: Boolean = true, fps: Float = 30f, focus: Float = 10f, manual: Boolean = true, flash: Boolean = true) =
        PhoneCheck.CamFacts(raw, if (raw) 10 else 0, if (raw) 4080 else 0, if (raw) 3072 else 0, if (raw) fps else 0f,
            if (manual) 12_000L else 0L, if (manual) 32_000_000_000L else 0L, if (manual) 100 else 0, if (manual) 6400 else 0,
            focus, raw, flash, true, 1)

    private val phone = PhoneCheck.PhoneFacts("Oppo CPH2207", "QTI SM8250", 8f, "3.2", "Android 13", 62f, "4K 60", true, true, true)

    /** Tom's Find X3 Neo: one camera per side, the other lenses locked. */
    private fun tomsPhone() {
        val tomHidden = listOf(cam("2", false, 1.9f, 6.2f, 16.3f), cam("3", false, 6.3f, 4.9f, 13.1f), cam("4", false, 1.77f, 4f, 1.9f, 0f))
        Lenses.useForTest(Lenses.build(listOf(cam("0", false, 4.71f, 7.4f, 50f), cam("1", true, 3.3f, 5.6f, 32f, 0f)), tomHidden, tomHidden.associate { it.id to false }))
        PhoneCheck.useForTest(mapOf("0" to facts(), "1" to facts(focus = 0f, flash = false)), phone)
    }


    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> {
        out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out
    }

    private fun draw(root: View, png: String? = null) {
        val w = 1080; val h = 2400
        repeat(2) {
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, w, h)
            Tr.walk(root)
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        if (png != null) File("build/intro").apply { mkdirs() }.resolve(png).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        idle()
    }

    private fun shown(root: View) = all(root).filter { it.isShown }.filterIsInstance<TextView>().map { it.text.toString() }

    private fun click(root: View, t: String) {
        val v = all(root).filterIsInstance<TextView>().first { it.text.toString() == t && it.isShown }
        v.performClick(); idle()
        // Let the page slide finish.
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(400))
    }

    @Test fun walksThroughAllPagesAndIsRememberedOnce() {
        tomsPhone()
        prefs.edit().putString(Tr.PREF, "en").remove(IntroActivity.PREF).remove(ShootTour.PREF_PENDING).apply()
        assertTrue(IntroActivity.needed(ctx))
        val c = Robolectric.buildActivity(IntroActivity::class.java).setup().also { idle() }
        val root = c.get().window.decorView
        val titles = listOf("Safelight", "Access", "Your phone", "A few choices")
        for ((i, t) in titles.withIndex()) {
            draw(root, "en-$i.png")
            assertTrue("page $i shows $t: ${shown(root)}", t in shown(root))
            if (i < titles.lastIndex) click(root, if (i == 0) "Set up" else "Next")
        }
        assertTrue("Show me around" in shown(root))
        click(root, "Show me around")
        assertTrue(c.get().isFinishing)
        assertFalse(IntroActivity.needed(ctx))
        assertTrue(prefs.getBoolean("tutorial08", false))
        assertTrue("the walk follows setup", prefs.getBoolean(ShootTour.PREF_PENDING, false))
    }

    @Test fun skipTheTourLeavesItOut() {
        tomsPhone()
        prefs.edit().putString(Tr.PREF, "en").remove(IntroActivity.PREF).putBoolean(ShootTour.PREF_PENDING, true).apply()
        val c = Robolectric.buildActivity(IntroActivity::class.java, android.content.Intent(ctx, IntroActivity::class.java).putExtra(IntroActivity.EXTRA_PAGE, IntroActivity.PAGES - 1)).setup().also { idle() }
        val root = c.get().window.decorView; draw(root, "choices.png")
        click(root, "Skip the tour and start shooting")
        assertTrue(c.get().isFinishing)
        assertFalse(IntroActivity.needed(ctx))
        assertFalse(prefs.getBoolean(ShootTour.PREF_PENDING, true))
    }

    @Test fun rawChoiceWritesTheFormatPrefs() {
        tomsPhone()
        prefs.edit().putString(Tr.PREF, "en").putBoolean("keepDng", true).apply()
        val c = Robolectric.buildActivity(IntroActivity::class.java, android.content.Intent(ctx, IntroActivity::class.java).putExtra(IntroActivity.EXTRA_PAGE, IntroActivity.PAGES - 1)).setup().also { idle() }
        val root = c.get().window.decorView; draw(root)
        all(root).filterIsInstance<TextView>().first { it.text.toString() == "JPEG only" }.performClick(); idle()
        assertFalse(prefs.getBoolean("keepDng", true))
    }

    /** 1.5.134: the phone check, for Tom's phone, a phone with three back lenses, and one without RAW. */
    @Test fun phoneCheckPage() {
        prefs.edit().putString(Tr.PREF, "en").apply()
        fun open(png: String): Pair<org.robolectric.android.controller.ActivityController<IntroActivity>, View> {
            val c = Robolectric.buildActivity(IntroActivity::class.java, android.content.Intent(ctx, IntroActivity::class.java).putExtra(IntroActivity.EXTRA_PAGE, 2)).setup().also { idle() }
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(3000))
            val root = c.get().window.decorView
            // The page is a scroll: draw it all, as a tall picture.
            val sv = all(root).filterIsInstance<android.widget.ScrollView>().first()
            draw(root)
            val col = sv.getChildAt(0)
            val bmp = Bitmap.createBitmap(1080, col.height + 40, Bitmap.Config.ARGB_8888)
            Canvas(bmp).apply { drawColor(Ui.INK); col.draw(this) }
            File("build/intro").apply { mkdirs() }.resolve(png).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            return c to root
        }
        tomsPhone()
        var (c, root) = open("phone-tom.png")
        var t = shown(root)
        assertTrue(t.toString(), "Your phone" in t && "Main camera" in t && "Front camera" in t && "Kept for the phone's own camera app" in t)
        assertTrue(t.toString(), "Smooth, 30 fps" in t && "Set up for this phone" in t)
        assertTrue(t.toString(), t.any { it.startsWith("The viewfinder and film video are developed live") })
        c.pause().stop().destroy()

        Lenses.useForTest(Lenses.build(listOf(cam("0", false, 6.3f, 9.8f, 50f), cam("1", true, 3f, 5f, 12f), cam("2", false, 2.2f, 6.1f, 12f, 0f, false), cam("3", false, 7f, 3.6f, 10f)), emptyList(), null))
        PhoneCheck.useForTest(mapOf("0" to facts(), "1" to facts(focus = 0f, flash = false), "2" to facts(raw = false, focus = 0f, manual = false), "3" to facts(fps = 15f)), phone)
        open("phone-three.png").let { c = it.first; root = it.second }
        t = shown(root)
        assertTrue(t.toString(), "Ultra-wide camera" in t && "Tele camera" in t && "3×" in t && "0.6×" in t)
        assertTrue(t.toString(), t.any { it.startsWith("A lens button (1×)") })
        c.pause().stop().destroy()

        // No RAW: setup turns RAW photos and the RAW viewfinder off, but only where nothing was chosen yet.
        prefs.edit().remove("useRaw").remove("keepDng").remove("viewfinder").putString("videoSource", "raw").apply()
        Lenses.useForTest(Lenses.build(listOf(cam("0", false, 4f, 7f, 12f), cam("1", true, 3f, 5f, 8f, 0f)), emptyList(), null))
        PhoneCheck.useForTest(mapOf("0" to facts(raw = false, manual = false), "1" to facts(raw = false, manual = false, focus = 0f, flash = false)), phone)
        open("phone-noraw.png").let { c = it.first; root = it.second }
        t = shown(root)
        assertTrue(t.toString(), t.any { it.startsWith("Photos develop from the phone's image") })
        assertFalse(prefs.getBoolean("useRaw", true)); assertFalse(prefs.getBoolean("keepDng", true))
        assertEquals("phone", prefs.getString("viewfinder", null))
        assertEquals("a choice already made stays", "raw", prefs.getString("videoSource", null))
        c.pause().stop().destroy()
        val c2 = Robolectric.buildActivity(IntroActivity::class.java, android.content.Intent(ctx, IntroActivity::class.java).putExtra(IntroActivity.EXTRA_PAGE, 3)).setup().also { idle() }
        assertTrue(shown(c2.get().window.decorView).any { it.startsWith("This phone gives apps no sensor data") })
        assertFalse("JPEG only" in shown(c2.get().window.decorView))
    }

    @Test fun everyPageIsItalian() {
        tomsPhone()
        prefs.edit().putString(Tr.PREF, "it").apply()
        val english = tsv.substringAfter("# 1.5.69").lines().mapNotNull { l -> l.split('\t').takeIf { it.size == 2 && it[0] != it[1] }?.get(0)?.replace("\\n", "\n") }.toSet()
        for (p in 0 until IntroActivity.PAGES) {
            val c = Robolectric.buildActivity(IntroActivity::class.java, android.content.Intent(ctx, IntroActivity::class.java).putExtra(IntroActivity.EXTRA_PAGE, p)).setup().also { idle() }
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(3000))
            val root = c.get().window.decorView; draw(root, "it-$p.png")
            val left = shown(root).filter { it in english }
            assertTrue("page $p untranslated: $left", left.isEmpty())
            c.pause().stop().destroy()
        }
    }
}
