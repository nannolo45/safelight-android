package dev.spektracam

import android.view.MotionEvent
import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 1.5.194: the camera rests after two minutes without use, and any touch wakes it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RestCamera15194Test {
    private lateinit var a: MainActivity
    private fun field(n: String) = MainActivity::class.java.getDeclaredField(n).apply { isAccessible = true }
    private fun call(n: String): Any? = MainActivity::class.java.getDeclaredMethod(n).apply { isAccessible = true }.invoke(a)
    private fun staysOn() = a.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
    private fun touch(action: Int) = MotionEvent.obtain(0L, 0L, action, 5f, 5f, 0).let { e -> a.dispatchTouchEvent(e).also { e.recycle() } }

    @Test fun restsAndWakes() {
        android.opengl.EGL14.EGL_NO_SURFACE = android.opengl.EGLSurface::class.java.getDeclaredConstructor(Long::class.javaPrimitiveType).apply { isAccessible = true }.newInstance(0L)
        val c = Robolectric.buildActivity(MainActivity::class.java)
        try { c.create() } catch (e: NoClassDefFoundError) {}
        a = c.get()
        assertEquals(true, staysOn()); assertEquals(false, call("inUse"))
        field("pending").setInt(a, 1)
        assertEquals("photos still developing keep it awake", true, call("inUse"))
        field("pending").setInt(a, 0)
        call("rest")
        assertEquals(false, staysOn()); assertNotNull(field("restNote").get(a))
        assertEquals("the waking touch does nothing else", true, touch(MotionEvent.ACTION_DOWN))
        assertEquals(true, touch(MotionEvent.ACTION_UP))
        assertEquals(true, staysOn()); assertNull(field("restNote").get(a)); assertEquals(false, field("resting").getBoolean(a))
    }
}
