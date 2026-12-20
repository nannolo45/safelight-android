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

/** 1.5.69: the first-run intro. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Intro1569Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private val tsv = File("src/main/assets/i18n/it.tsv").readText()

    @After fun off() { Tr.useForTest(null) }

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
        prefs.edit().putString(Tr.PREF, "en").remove(IntroActivity.PREF).apply()
        assertTrue(IntroActivity.needed(ctx))
        val c = Robolectric.buildActivity(IntroActivity::class.java).setup().also { idle() }
        val root = c.get().window.decorView
        val titles = listOf("Safelight", "Access", "Your cameras", "The shoot screen", "Gestures", "The film strip", "Views and the Look editor", "Exposure and creative modes", "A few choices")
        for ((i, t) in titles.withIndex()) {
            draw(root, "en-$i.png")
            assertTrue("page $i shows $t: ${shown(root)}", t in shown(root))
            if (i < titles.lastIndex) click(root, if (i == 0) "Set up" else "Next")
        }
        assertTrue("Start shooting" in shown(root))
        click(root, "Start shooting")
        assertTrue(c.get().isFinishing)
        assertFalse(IntroActivity.needed(ctx))
        assertTrue(prefs.getBoolean("tutorial08", false))
    }

    @Test fun gesturesPageShowsTheUsersOwnGestures() {
        prefs.edit().putString(Tr.PREF, "en").putString("dpad_u", "looks").apply()
        val c = Robolectric.buildActivity(IntroActivity::class.java, android.content.Intent(ctx, IntroActivity::class.java).putExtra(IntroActivity.EXTRA_PAGE, 4)).setup().also { idle() }
        val root = c.get().window.decorView; draw(root)
        assertTrue(shown(root).toString(), "Swipe up: Looks" in shown(root))
        all(root).filterIsInstance<ShotView>().first().jumpTo(4); draw(root)
        assertTrue(shown(root).toString(), "Two fingers sideways: Flip camera" in shown(root))
        assertTrue("5 / 7" in shown(root))
    }

    @Test fun rawChoiceWritesTheFormatPrefs() {
        prefs.edit().putString(Tr.PREF, "en").putBoolean("keepDng", true).apply()
        val c = Robolectric.buildActivity(IntroActivity::class.java, android.content.Intent(ctx, IntroActivity::class.java).putExtra(IntroActivity.EXTRA_PAGE, IntroActivity.PAGES - 1)).setup().also { idle() }
        val root = c.get().window.decorView; draw(root)
        all(root).filterIsInstance<TextView>().first { it.text.toString() == "JPEG only" }.performClick(); idle()
        assertFalse(prefs.getBoolean("keepDng", true))
    }

    /** 1.5.71: the "Your cameras" page, for a phone with three back lenses and for Tom's (locked lenses). */
    @Test fun camerasPageListsTheLenses() {
        prefs.edit().putString(Tr.PREF, "en").apply()
        fun cam(id: String, front: Boolean, focal: Float, diag: Float, mp: Float, minFocus: Float = 10f, manual: Boolean = true) =
            Lenses.Cam(id, front, focal, diag, (mp * 1e6).toLong(), minFocus, true, manual, !front, true, false, false, 1f, 10f)
        try {
            Lenses.useForTest(Lenses.build(listOf(cam("0", false, 6.3f, 9.8f, 50f), cam("1", true, 3f, 5f, 12f), cam("2", false, 2.2f, 6.1f, 12f, 0f, false), cam("3", false, 7f, 3.6f, 10f)), emptyList(), null))
            var c = Robolectric.buildActivity(IntroActivity::class.java, android.content.Intent(ctx, IntroActivity::class.java).putExtra(IntroActivity.EXTRA_PAGE, 2)).setup().also { idle() }
            var root = c.get().window.decorView; draw(root, "cameras-three.png")
            assertTrue(shown(root).toString(), "Ultra-wide" in shown(root) && "3×" in shown(root) && "0.6×" in shown(root))
            c.pause().stop().destroy()
            val tomHidden = listOf(cam("2", false, 1.9f, 6.2f, 16.3f), cam("3", false, 6.3f, 4.9f, 13.1f), cam("4", false, 1.77f, 4f, 1.9f, 0f))
            Lenses.useForTest(Lenses.build(listOf(cam("0", false, 4.71f, 7.4f, 50f), cam("1", true, 3.3f, 5.6f, 32f, 0f)), tomHidden, tomHidden.associate { it.id to false }))
            c = Robolectric.buildActivity(IntroActivity::class.java, android.content.Intent(ctx, IntroActivity::class.java).putExtra(IntroActivity.EXTRA_PAGE, 2)).setup().also { idle() }
            root = c.get().window.decorView; draw(root, "cameras-tom.png")
            assertTrue(shown(root).toString(), "Kept for the phone's own camera app" in shown(root))
            c.pause().stop().destroy()
            prefs.edit().putString(Tr.PREF, "it").apply()
            c = Robolectric.buildActivity(IntroActivity::class.java, android.content.Intent(ctx, IntroActivity::class.java).putExtra(IntroActivity.EXTRA_PAGE, 2)).setup().also { idle() }
            root = c.get().window.decorView; draw(root, "cameras-tom-it.png")
            c.pause().stop().destroy()
        } finally { Lenses.useForTest(null) }
    }

    @Test fun screenshotsAreBundled() {
        for (n in listOf("shoot", "exposure", "strip", "views", "lab", "settings", "multi")) {
            val b = ShotView.load(ctx, n); assertNotNull(n, b); assertEquals(540, b!!.width)
        }
    }

    @Test fun everyPageIsItalian() {
        prefs.edit().putString(Tr.PREF, "it").apply()
        val english = tsv.substringAfter("# 1.5.69").lines().mapNotNull { l -> l.split('\t').takeIf { it.size == 2 && it[0] != it[1] }?.get(0)?.replace("\\n", "\n") }.toSet()
        for (p in 0 until IntroActivity.PAGES) {
            val c = Robolectric.buildActivity(IntroActivity::class.java, android.content.Intent(ctx, IntroActivity::class.java).putExtra(IntroActivity.EXTRA_PAGE, p)).setup().also { idle() }
            val root = c.get().window.decorView; draw(root, "it-$p.png")
            val left = shown(root).filter { it in english || it.startsWith("Swipe ") || it.startsWith("Two fingers") }
            assertTrue("page $p untranslated: $left", left.isEmpty())
            c.pause().stop().destroy()
        }
    }
}
