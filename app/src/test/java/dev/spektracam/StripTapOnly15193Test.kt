package dev.spektracam

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.time.Duration

/** 1.5.193 (Tom): scrolling the looks strip only moves it; a look goes on with a tap. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StripTapOnly15193Test {
    private lateinit var a: MainActivity
    private lateinit var lib: LookLibrary

    @Before fun setUp() {
        a = Robolectric.buildActivity(MainActivity::class.java).get()
        a.setTheme(R.style.Safelight)
        val store = Store(ApplicationProvider.getApplicationContext<Context>())
        store.stripView = LookTypes.VIEW_BASE
        lib = store.loadLibrary()
        MainActivity::class.java.getDeclaredField("lib").apply { isAccessible = true }.set(a, lib)
    }

    private fun strip(): StripScroller {
        val menu = MainActivity::class.java.getDeclaredMethod("looksMenu").apply { isAccessible = true }.invoke(a) as View
        // Attached, so posted work and flings run as on the phone.
        val host = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        host.setContentView(FrameLayout(host).apply { addView(menu, FrameLayout.LayoutParams(984, ViewGroup.LayoutParams.WRAP_CONTENT)) })
        settle()
        fun find(v: View): StripScroller? = if (v is StripScroller) v else if (v is ViewGroup) (0 until v.childCount).firstNotNullOfOrNull { find(v.getChildAt(it)) } else null
        return find(menu)!!
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))

    /** Drags through [pts], one point every 16 ms. */
    private fun drag(s: View, vararg pts: Pair<Float, Float>) {
        val t0 = SystemClock.uptimeMillis()
        fun send(action: Int, p: Pair<Float, Float>) {
            val e = MotionEvent.obtain(t0, SystemClock.uptimeMillis(), action, p.first, p.second, 0)
            s.dispatchTouchEvent(e); e.recycle()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        send(MotionEvent.ACTION_DOWN, pts.first())
        pts.drop(1).forEach { send(MotionEvent.ACTION_MOVE, it) }
        send(MotionEvent.ACTION_UP, pts.last())
    }

    @Test fun scrollingKeepsTheLook() {
        val s = strip()
        val look = lib.activeId; val from = s.scrollX
        drag(s, 900f to 60f, 800f to 60f, 650f to 60f, 450f to 60f, 200f to 60f)
        settle()
        assertTrue("the strip moved", s.scrollX > from + 300)
        assertEquals(look, lib.activeId)
        // A rebuild of the open menu keeps the strip where it was left.
        val left = s.scrollX
        assertEquals(left, strip().scrollX)
    }

    @Test fun sidewaysSwipeDoesNotTurnIntoAViewChange() {
        val s = strip()
        var views = 0
        s.onType = { views++ }
        drag(s, 500f to 60f, 400f to 60f, 440f to 160f, 490f to 300f)
        settle()
        assertEquals(0, views)
        drag(s, 500f to 300f, 500f to 200f, 500f to 60f)
        settle()
        assertEquals(1, views)
    }

    @Test fun tappingPutsTheLookOn() {
        val s = strip()
        val look = lib.activeId
        val row = s.getChildAt(0) as ViewGroup
        // The first and last children are the end spaces. The camera isn't running here, so what follows the switch may throw.
        runCatching { row.getChildAt(row.childCount - 2).performClick() }
        assertNotEquals(look, lib.activeId)
    }
}
