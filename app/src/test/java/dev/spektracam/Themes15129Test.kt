package dev.spektracam

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

/** 1.5.129: the ten round-4 bodies, their textures with a Plain option, plates, marks; renders to build/themes/r4-*.png. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Themes15129Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> {
        out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out
    }
    private fun draw(root: View, png: String, w: Int = 1080, h: Int = 2400) {
        repeat(2) {
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, w, h)
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        File("build/themes").apply { mkdirs() }.resolve(png).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        idle()
    }
    private fun use(t: ThemeTokens, texture: String = "on") {
        prefs.edit().clear().putBoolean("introSeen", true).putString("themeMode", if (t.dark) "dark" else "light")
            .putString(Themes.THEME_PREF, Themes.finish(t.id)!!.id).putString(Ui.TEXTURE_PREF, texture).commit()
    }

    @Test fun tenBodiesWithTheirAccents() {
        assertEquals(listOf("m6", "penf", "fm2", "ae1p", "t2", "zorki4", "hb500", "om1", "f3", "sx70"), Themes.BODIES.map { it.family }.distinct())
        // 1.5.130: every finish keeps the leather option (Tom: also on black metal).
        assertTrue(Themes.BODIES.all { it.texture != null })
        assertEquals(listOf("Leica M6", "Olympus Pen F", "Nikon FM2", "Canon AE-1 Program", "Contax T2", "Zorki 4", "Hasselblad 500C/M", "Olympus OM-1", "Nikon F3", "Polaroid SX-70"), Themes.BODIES.distinctBy { it.family }.map { it.name })
        assertEquals(0xFFD7262E.toInt(), Themes.M6.accent)          // the red dot, not the lens yellow
        assertEquals(0xFF2FA05A.toInt(), Themes.AE1P.accent)        // FD green A
        assertEquals(0, Themes.F3.plate); assertTrue(Themes.F3.stripe != 0)
        // Retired bodies open as the nearest kept one.
        assertEquals("ae1p", Themes.byId("fx3")?.id); assertEquals("f3", Themes.byId("holga")?.id)
    }

    @Test fun plainTurnsTheLeatherOff() {
        use(Themes.M6)
        val a = Robolectric.buildActivity(SettingsActivity::class.java, Intent(ctx, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, "more").putExtra(SettingsActivity.EXTRA_GROUP, "appearance")).setup().get()
        idle()
        assertNotNull(Ui.leather(a))
        val shown = all(a.window.decorView).filter { it.isShown }.filterIsInstance<TextView>().map { it.text.toString() }
        assertTrue(shown.toString(), "Body texture" in shown && "Leather" in shown && "Plain" in shown)
        draw(a.window.decorView, "r4-appearance-m6.png")
        prefs.edit().putString(Ui.TEXTURE_PREF, "plain").commit()
        assertNull(Ui.leather(a))
    }

    /** 1.5.161: every finish in its dark and its light palette (Appearance page), for review. */
    @Test fun rendersEveryPalette() {
        for (t in Themes.ALL) {
            use(t)
            assertEquals(t.id, Themes.selected(ctx).id)
            val c = Robolectric.buildActivity(SettingsActivity::class.java, Intent(ctx, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, "more").putExtra(SettingsActivity.EXTRA_GROUP, "appearance")).setup()
            idle()
            draw(c.get().window.decorView, "v161-${t.id}.png")
            c.pause().stop().destroy()
        }
    }

    @Test fun rendersEachBody() {
        for (t in Themes.BODIES) for (tex in listOf("on", "plain")) {
            if (tex == "plain" && t.id != "m6") continue
            use(t, tex)
            val c = Robolectric.buildActivity(SettingsActivity::class.java, Intent(ctx, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, "more").putExtra(SettingsActivity.EXTRA_GROUP, "appearance")).setup()
            idle()
            draw(c.get().window.decorView, "r4-settings-${t.id}${if (tex == "plain") "-plain" else ""}.png")
            // The shoot screen's top bar: plate (with hump) + mark, on the shoot palette.
            Themes.set(Themes.shoot(t))
            val bar = LinearLayout(c.get()).apply {
                orientation = LinearLayout.HORIZONTAL; setPadding(40, 30, 30, 18); gravity = android.view.Gravity.CENTER_VERTICAL
                background = Ui.plate(c.get()) ?: Ui.stripeBar(c.get(), Themes.current.app)
                addView(TextView(c.get()).apply { text = "Portra 400"; textSize = 20f; setTextColor(if (Themes.current.plate != 0) Themes.current.plateInk else Ui.PAPER)
                    Ui.applyMark(this, Themes.current.plateInk) })
            }
            val frame = android.widget.FrameLayout(c.get()).apply { background = Ui.leather(c.get()) ?: android.graphics.drawable.ColorDrawable(Themes.current.app); addView(bar, android.widget.FrameLayout.LayoutParams(-1, 220)) }
            draw(frame, "r4-top-${t.id}.png", 1080, 400)
            c.pause().stop().destroy()
        }
    }
}
