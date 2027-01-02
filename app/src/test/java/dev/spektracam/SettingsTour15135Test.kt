package dev.spektracam

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File

/** 1.5.135: the part of the walk in Settings finds every group it points at, page by page. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsTour15135Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private fun idle(ms: Long = 500) = shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ms))
    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> {
        out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out
    }
    private fun shown(root: View) = all(root).filter { it.isShown }.filterIsInstance<TextView>().map { it.text.toString() }

    private fun draw(root: View, png: String) {
        val w = 1080; val h = 2400
        repeat(3) {
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, w, h)
            if (it < 2) idle(400)
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        File("build/tour").apply { mkdirs() }.resolve(png).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun walksEveryGroup() {
        ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE).edit().putString(Tr.PREF, "en").apply()
        android.animation.ValueAnimator::class.java.getMethod("setDurationScale", Float::class.javaPrimitiveType).invoke(null, 0f)
        val c = Robolectric.buildActivity(SettingsActivity::class.java, Intent(ctx, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_TOUR, true)).setup()
        idle()
        val a = c.get()
        a.startTour(); idle()
        val root = a.window.decorView
        val expected = listOf("Settings", "Your screen", "Gestures", "Quick menus", "Feel", "DISP views", "Appearance", "The Look editor", "Library",
            "Swipe views", "Global adjustments", "Develop again", "Development", "Develop on a computer", "Files", "Creative modes", "Video", "Tutorial", "Battery saving", "Updates", "Safelight", "That's it")
        val seen = ArrayList<String>()
        for ((k, t) in expected.withIndex()) {
            draw(root, "settings-%02d.png".format(k))
            val tour = all(root).filterIsInstance<ShootTour>().first()
            val title = shown(tour).let { s -> expected.firstOrNull { it in s } }
            seen += title ?: "?"
            if (t == "That's it") break
            all(tour).filterIsInstance<TextView>().first { it.text.toString() == "Next" && it.isShown }.performClick(); idle()
        }
        assertEquals(expected, seen)
        all(root).filterIsInstance<TextView>().first { it.text.toString() == "Back to the camera" && it.isShown }.performClick(); idle()
        assertTrue(a.isFinishing)
    }

    /** 1.5.174 (Tom: "Put the tutorial in App and rename the section App & Tutorial"): the first group there, not on the home page. */
    @Test fun tutorialIsFirstInAppAndTutorial() {
        val p = ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
        p.edit().putString(Tr.PREF, "en").putInt(IntroActivity.PREF, IntroActivity.VERSION).apply()
        val home = Robolectric.buildActivity(SettingsActivity::class.java).setup().get(); idle()
        assertTrue(all(home.window.decorView).none { it.tag == "tourCard" })
        assertTrue(shown(home.window.decorView).contains("App & Tutorial"))
        val a = Robolectric.buildActivity(SettingsActivity::class.java, Intent(ctx, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, "more")).setup().get()
        idle()
        val root = a.window.decorView
        val heads = all(root).filter { it.tag == "head" && it.isShown }.map { ((it as ViewGroup).getChildAt(0) as TextView).text.toString() }
        assertEquals("Tutorial", heads.first())
        // Groups start folded (Tom: none opens on its own): open it.
        all(root).first { it.tag == "head" && it.isShown }.performClick(); idle()
        draw(root, "settings-app.png")
        val texts = shown(root)
        assertTrue(texts.toString(), texts.containsAll(listOf("Show me around", "Set up again")))
        all(root).filterIsInstance<TextView>().first { it.text.toString() == "Show me around" && it.isShown }.performClick(); idle()
        assertTrue(p.getBoolean(ShootTour.PREF_PENDING, false))
        assertTrue(a.isFinishing)
    }
}
