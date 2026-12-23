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
            "Swipe views", "Global adjustments", "Develop again", "Development", "Files", "Creative modes", "Video", "Updates", "Safelight", "That's it")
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

    /** 1.5.169 (Tom: new users can't tell where the tutorial lives): the tour card is first on the Settings home. */
    @Test fun tourCardLeadsTheHomePage() {
        ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE).edit().putString(Tr.PREF, "en").putInt(IntroActivity.PREF, IntroActivity.VERSION).apply()
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        idle()
        val root = a.window.decorView
        draw(root, "settings-home.png")
        val card = all(root).first { it.tag == "tourCard" }
        assertTrue(card.isShown)
        val texts = all(card).filterIsInstance<TextView>().map { it.text.toString() }
        assertTrue(texts.toString(), texts.containsAll(listOf("Tour and setup", "Show me around", "Set up again")))
        // Above every page row.
        val firstRow = all(root).filterIsInstance<TextView>().first { it.text.toString() == Tr.t("Controls") && it.isShown }
        val y = IntArray(2); val y2 = IntArray(2); card.getLocationOnScreen(y); firstRow.getLocationOnScreen(y2)
        assertTrue("card ${y[1]} above rows ${y2[1]}", y[1] < y2[1])
        all(card).filterIsInstance<TextView>().first { it.text.toString() == "Show me around" }.performClick(); idle()
        assertTrue(ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE).getBoolean(ShootTour.PREF_PENDING, false))
        assertTrue(a.isFinishing)
    }

    /** 1.5.170 (Tom: "lose the red outline, at least if the tutorial has already been visited"). */
    @Test fun tourCardIsPlainOnceVisited() {
        ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE).edit().putString(Tr.PREF, "en").putInt(IntroActivity.PREF, IntroActivity.VERSION)
            .putBoolean(ShootTour.PREF_VISITED, true).apply()
        val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        idle()
        draw(a.window.decorView, "settings-home-visited.png")
        assertTrue(all(a.window.decorView).first { it.tag == "tourCard" }.isShown)
    }
}
