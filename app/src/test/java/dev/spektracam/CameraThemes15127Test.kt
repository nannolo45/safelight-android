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

/** 1.5.127: themes after camera bodies (type, corners, icon weight, top plate, shutter), Develop with the looks, Look editor. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CameraThemes15127Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> {
        out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out
    }

    private fun draw(root: View, png: String? = null) {
        val w = 1080; val h = 2400
        repeat(2) {
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, w, h)
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        if (png != null) File("build/themes").apply { mkdirs() }.resolve(png).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        idle()
    }

    private fun use(t: ThemeTokens) {
        prefs.edit().clear().putBoolean("introSeen", true).putString("themeMode", if (t.dark) "dark" else "light")
            .putString(Themes.THEME_PREF, Themes.finish(t.id)!!.id).commit()
    }

    @Test fun fifteenBodiesListed() {
        assertEquals(10, Themes.BODIES.distinctBy { it.family }.size)
        assertEquals(Themes.ALL.size, Themes.ALL.map { it.id }.toSet().size)
        for (t in Themes.BODIES) {
            assertNotNull(t.name, Fonts.SETS[t.fonts])
            assertTrue(t.name, t.from.isNotEmpty())
            assertTrue(t.name, t.shutterFill != 0)
            assertEquals(t.name, t.plate == 0, t.plateInk == 0)
        }
        // The shoot screen stays dark for a light theme but keeps its corners, plate and shutter.
        val s = Themes.shoot(Themes.T2)
        assertTrue(s.dark); assertEquals(Themes.T2.rCard, s.rCard); assertEquals(Themes.T2.shutterFill, s.shutterFill)
    }

    @Test fun eachThemeBuildsSettings() {
        for (t in Themes.BODIES) {
            use(t)
            val c = Robolectric.buildActivity(SettingsActivity::class.java, Intent(ctx, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, "more")).setup()
            val a = c.get()
            assertEquals(t.id, Themes.current.id)
            assertEquals(t.rCard, Ui.R_CARD)
            assertEquals(t.fonts, Fonts.chosen)
            val stroke = android.util.TypedValue().also { a.theme.resolveAttribute(R.attr.iconStroke, it, true) }.float
            assertEquals(t.name, when (t.iconStroke) { 125 -> 1.25f; 175 -> 1.75f; 20 -> 2f; else -> 1.5f }, stroke, 0.001f)
            draw(a.window.decorView, "settings-${t.id}.png")
            c.pause().stop().destroy()
        }
    }

    @Test fun developSitsWithTheLooksAndTheLabIsTheLookEditor() {
        use(Themes.M6_BLACK)
        val home = Robolectric.buildActivity(SettingsActivity::class.java, Intent(ctx, SettingsActivity::class.java)).setup().get()
        draw(home.window.decorView, "home.png")
        val homeText = all(home.window.decorView).filter { it.isShown }.filterIsInstance<TextView>().map { it.text.toString() }
        assertTrue(homeText.toString(), "Looks, editor & develop" in homeText)
        assertFalse(homeText.toString(), "Develop" in homeText)
        assertFalse(homeText.toString(), homeText.any { Regex("\\bLab\\b(?! scan)").containsMatchIn(it) })
        SettingsActivity.unfoldAllForTest = true
        try {
            val looks = Robolectric.buildActivity(SettingsActivity::class.java, Intent(ctx, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, "looks")).setup().get()
            draw(looks.window.decorView, "looks.png")
            val text = all(looks.window.decorView).filterIsInstance<TextView>().map { it.text.toString() }
            assertTrue(text.toString(), "Photos in the lab" in text && "RAW videos" in text)
            assertTrue(text.toString(), "Open in Look editor" in text)
        } finally { SettingsActivity.unfoldAllForTest = false }
    }
}
