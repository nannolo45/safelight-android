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

/** 1.5.128: leatherette + chrome bodies, theme accents, Appearance kept open, the looks page in two sections. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Themes15128Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> {
        out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out
    }
    private fun draw(root: View, png: String) {
        val w = 1080; val h = 2400
        repeat(2) {
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, w, h)
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        File("build/themes").apply { mkdirs() }.resolve(png).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        idle()
    }
    private fun use(t: ThemeTokens, accent: String = "theme") {
        prefs.edit().clear().putBoolean("introSeen", true).putString("themeMode", "dark").putString(Themes.THEME_PREF, t.id)
            .putString(Themes.ACCENT_PREF, accent).commit()
    }

    @Test fun chromeBodiesWearLeather() {
        assertTrue(Themes.BODIES.all { it.leather })
        // Their edges are satin chrome, lighter than the plain bodies' lines.
        val lum = { c: Int -> ((c shr 16) and 255) + ((c shr 8) and 255) + (c and 255) }
        assertTrue(lum(Themes.M6.line) > lum(Themes.F3.line) + 60)
    }

    @Test fun pickingAThemeKeepsAppearanceOpenAndTakesItsAccent() {
        use(Themes.M6, accent = "blue")
        val c = Robolectric.buildActivity(SettingsActivity::class.java, Intent(ctx, SettingsActivity::class.java)
            .putExtra(SettingsActivity.EXTRA_SECTION, "more").putExtra(SettingsActivity.EXTRA_GROUP, "appearance")).setup()
        val a = c.get()
        idle()
        draw(a.window.decorView, "appearance-m6.png")
        val chip = all(a.window.decorView).filterIsInstance<TextView>().first { it.text.toString() == "Nikon FM2" }
        (chip.parent as View).performClick(); idle()
        assertEquals("fm2", prefs.getString(Themes.THEME_PREF, null))
        assertEquals("theme", prefs.getString(Themes.ACCENT_PREF, null))
        // Rebuilt in the new theme with Appearance still open (its theme chips showing).
        val b = c.recreate().get()
        if (b !== a) idle()
        val shown = all(b.window.decorView).filter { it.isShown }.filterIsInstance<TextView>().map { it.text.toString() }
        assertEquals("fm2-black", Themes.current.id)   // 1.5.163: Dark shows the black FM2
        assertTrue(shown.toString(), "Nikon FM2" in shown && "Mode" in shown)
    }

    @Test fun looksPageHasTwoSectionsAndTheEditorFolds() {
        use(Themes.M6)
        val a = Robolectric.buildActivity(SettingsActivity::class.java, Intent(ctx, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, "looks")).setup().get()
        idle()
        draw(a.window.decorView, "looks-m6.png")
        val shown = all(a.window.decorView).filter { it.isShown }.filterIsInstance<TextView>().map { it.text.toString() }
        assertTrue(shown.toString(), "LOOKS" in shown && "DEVELOP" in shown)
        assertTrue(shown.toString(), "Look editor" in shown)
        assertFalse(shown.toString(), "Open in Look editor" in shown)
    }
}
