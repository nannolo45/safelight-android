package dev.spektracam

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import android.widget.TextView
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import android.os.Looper
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 1.5.74 (Tom): GND, bloom and mist stack with each other and with one mode. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Filters1574Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE)

    @Test fun oldFilterModeMovesToFilters() {
        prefs.edit().putString("creative", "bloom").remove("creativeFilters").apply()
        val s = Store(ctx)
        assertEquals("off", s.creative)
        assertEquals(listOf("bloom"), s.filters)
    }

    @Test fun filtersStackWithAMode() {
        val s = Store(ctx)
        s.creative = "hdr"
        s.setFilter("mist", true); s.setFilter("gnd", true); s.setFilter("bloom", true)
        assertEquals("hdr", s.creative)
        assertEquals(listOf("gnd", "bloom", "mist"), s.filters)
        s.setFilter("bloom", false)
        assertEquals(listOf("gnd", "mist"), s.filters)
        s.creative = "fs"
        assertEquals(listOf("gnd", "mist"), s.filters)
    }

    @Test fun twoMapsShareTheOriginalLight() {
        val b = Diffuse("bloom", 0.5f, 1); val m = Diffuse("mist", 0.5f, 1)
        fun flat(d: Diffuse) = Diffuse.map(d, 20, 20, 2, 40, 40) { _, _, o -> o.fill(0.3f) }
        val c = floatArrayOf(0.3f, 0.3f, 0.3f)
        DiffMap.apply(listOf(flat(b), flat(m)), 10, 10, c)
        val want = 0.3f * (1f - b.loss - m.loss) + 0.3f * (b.weight(0.3f) * (b.ka + b.kb) + m.weight(0.3f) * (m.ka + m.kb))
        assertEquals(want, c[0], 1e-4f)
    }

    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> {
        out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out
    }

    /** Tom (1.5.73): moving a filter's strength crashed. The Settings card's sliders, moved end to end. */
    @Test fun strengthSlidersInSettings() {
        Store(ctx).apply { setFilter("bloom", true); setFilter("mist", true) }
        val a = Robolectric.buildActivity(SettingsActivity::class.java,
            Intent(ctx, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, "capture")).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        val root = a.window.decorView
        // open folded cards
        all(root).filterIsInstance<TextView>().firstOrNull { it.text.toString() == "Creative modes" }?.let { var c: View? = it; while (c != null && !c.hasOnClickListeners()) c = c.parent as? View; c?.performClick() }
        shadowOf(Looper.getMainLooper()).idle()
        val bars = all(a.window.decorView).filterIsInstance<SeekBar>()
        for (b in bars) for (p in listOf(0, b.max / 2, b.max)) { b.progress = p; shadowOf(Looper.getMainLooper()).idle() }
        val s = Store(ctx)
        println("sliders: ${bars.size} bloom ${s.bloom} mist ${s.mist}")
    }
}
