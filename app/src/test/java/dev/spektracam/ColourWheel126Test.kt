package dev.spektracam

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.math.cos
import kotlin.math.sin

/** 1.2.6: the colour mix wheel only changes a colour when a dot is grabbed and dragged; the Lab panel around it builds. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class ColourWheel126Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun wheel(): ColorWheelView {
        val a = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val w = ColorWheelView(a)
        a.setContentView(w)
        w.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
        w.layout(0, 0, 600, 600)
        return w
    }

    /** Where dot [i] is drawn, at saturation [v] (the wheel's own geometry). */
    private fun dot(w: ColorWheelView, i: Int, v: Int): Pair<Float, Float> {
        val outer = 300f - Ui.dp(w.context, 2f); val r = outer * 0.59f + v * outer * 0.072f
        val a = Math.toRadians(i * 30.0 + w.hues[i] * ColorWheelView.DEG_PER_STEP)
        return (300 + r * sin(a)).toFloat() to (300 - r * cos(a)).toFloat()
    }

    private var t0 = SystemClock.uptimeMillis()
    private fun ev(w: View, action: Int, x: Float, y: Float, dt: Long = 0) {
        t0 += dt
        val e = MotionEvent.obtain(t0, t0, action, x, y, 0); w.dispatchTouchEvent(e); e.recycle()
    }

    @Test fun tapSelectsWithoutChanging() {
        val w = wheel()
        var changes = 0; w.onChange = { _, _, _ -> changes++ }
        // A tap a little off the dot (as fingers are): selected, nothing changed. Before 1.2.6 this set the dot to the finger.
        val (x, y) = dot(w, 4, 0)
        ev(w, MotionEvent.ACTION_DOWN, x + 12, y + 12); ev(w, MotionEvent.ACTION_UP, x + 12, y + 12, 60)
        assertEquals(4, w.selected); assertEquals(0, changes); assertEquals(0, w.values[4]); assertEquals(0, w.hues[4])
        // A tap on empty space near the hub: no change either.
        ev(w, MotionEvent.ACTION_DOWN, 300f, 250f); ev(w, MotionEvent.ACTION_UP, 300f, 250f, 60)
        assertEquals(0, changes)
    }

    @Test fun grabbedDotMovesByTheDragNotToTheFinger() {
        val w = wheel()
        var starts = 0; w.onDragStart = { starts++ }
        val (x, y) = dot(w, 0, 0)                      // red, at the top
        ev(w, MotionEvent.ACTION_DOWN, x + 15, y)      // grabbed off-centre
        // Up and outward by about three steps: saturation +3, hue unchanged (straight out).
        val step = (300f - Ui.dp(w.context, 2f)) * 0.072f
        for (k in 1..6) ev(w, MotionEvent.ACTION_MOVE, x + 15, y - step * 3 * k / 6, 16)
        ev(w, MotionEvent.ACTION_UP, x + 15, y - step * 3, 16)
        assertEquals(3, w.values[0]); assertEquals(0, w.hues[0]); assertEquals(1, starts)
    }

    @Test fun doubleTapOnADotRestoresIt() {
        val w = wheel()
        w.values = IntArray(12).also { it[2] = 4 }
        var restored = -1; w.onRestore = { restored = it }
        val (x, y) = dot(w, 2, 4)
        ev(w, MotionEvent.ACTION_DOWN, x, y); ev(w, MotionEvent.ACTION_UP, x, y, 50)
        ev(w, MotionEvent.ACTION_DOWN, x, y, 120); ev(w, MotionEvent.ACTION_UP, x, y, 50)
        assertEquals(2, restored); assertEquals(4, w.values[2])
    }

    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> {
        out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out
    }

    @Test fun labColourPanelBuildsAndUndoRestores() {
        val store = Store(ctx)
        val lib = store.loadLibrary()
        val e = lib.add("Mixed", Recipe(base = "portra400", mix = List(12) { if (it == 0) 2 else 0 }))
        lib.activate(e.id); store.saveLibrary(lib)
        // 1.5.31: the Lab opens on Essentials; the five tabs are under Everything.
        store.prefs.edit().putBoolean("labEssentials", false).apply()
        val c = Robolectric.buildActivity(LabActivity::class.java, Intent(ctx, LabActivity::class.java).putExtra(LabActivity.EXTRA_EDIT, true)).setup()
        idle()
        val root = c.get().window.decorView
        val tab = all(root).filterIsInstance<TextView>().first { it.text.toString().equals("Advanced", true) && it.hasOnClickListeners() }
        tab.performClick(); idle()
        root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 1080, 2400)
        root.draw(android.graphics.Canvas(android.graphics.Bitmap.createBitmap(1080, 2400, android.graphics.Bitmap.Config.ARGB_8888)))
        val texts = all(root).filterIsInstance<TextView>().map { it.text.toString() }
        for (t in listOf("Undo", "This colour: saved", "All: saved", "All: 0")) assertTrue(t, texts.contains(t))
        // Twelve boxes, one per colour; red shows its saved +2.
        assertTrue(texts.count { it.startsWith("S ") && it.contains("\nH ") } == 12)
        assertTrue(texts.contains("S +2\nH 0"))
        fun click(t: String) { all(root).filterIsInstance<TextView>().first { it.text.toString() == t }.performClick(); idle() }
        click("All: 0")
        assertTrue(all(root).filterIsInstance<TextView>().none { it.text.toString() == "S +2\nH 0" })
        click("Undo")
        assertTrue(all(root).filterIsInstance<TextView>().any { it.text.toString() == "S +2\nH 0" })
    }
}
