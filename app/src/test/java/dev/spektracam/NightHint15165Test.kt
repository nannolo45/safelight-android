package dev.spektracam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.opengl.GLSurfaceView
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

/** 1.5.165 (Tom: "I also tapped on the suggestion night and nothing happened"): real touches on the preview. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NightHint15165Test {
    private lateinit var a: MainActivity
    private lateinit var store: Store

    @Before fun open() {
        // There is no GL here: onCreate stops where it sets it up, just before the gestures.
        android.opengl.EGL14.EGL_NO_SURFACE = android.opengl.EGLSurface::class.java.getDeclaredConstructor(Long::class.javaPrimitiveType).apply { isAccessible = true }.newInstance(0L)
        val c = Robolectric.buildActivity(MainActivity::class.java)
        try { c.create() } catch (e: NoClassDefFoundError) {}
        a = c.get(); store = Store(ApplicationProvider.getApplicationContext<Context>())
        call("setupPreviewGestures")
        overlay.previewRect = { intArrayOf(0, 0, 1176, 1568) }
    }

    private fun f(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun field(name: String): Any? = f(name).get(a)
    private fun call(name: String, vararg v: Any): Any? = MainActivity::class.java.declaredMethods.first { it.name == name && it.parameterCount == v.size }.apply { isAccessible = true }.invoke(a, *v)
    private val overlay get() = field("overlay") as OverlayView

    /** The dim scene is there for more than 2 s; then the overlay is drawn as the phone is held ([turn]). */
    private fun suggest(turn: Int = 0) {
        store.drive = "single"; f("nightHint").set(a, false)
        f("dimSince").set(a, System.currentTimeMillis() - 3000)
        call("updateNightHint", 40_000_000L, 3200)
        shadowOf(Looper.getMainLooper()).idle()
        overlay.uiRotation = turn
        overlay.layout(0, 0, 1176, 1568)
        overlay.draw(Canvas(Bitmap.createBitmap(1176, 1568, Bitmap.Config.ARGB_8888)))
        assertTrue(field("nightHint") as Boolean)
    }

    @Suppress("UNCHECKED_CAST") private fun chip(label: String): RectF =
        (OverlayView::class.java.getDeclaredField("badgeRects").apply { isAccessible = true }.get(overlay) as List<Pair<String, RectF>>).first { it.first == label }.second

    /** Where the suggestion's middle is on the screen, turned as drawn. */
    private fun middle(turn: Int): FloatArray = chip(MainActivity.NIGHT_HINT).let { r -> floatArrayOf(r.centerX(), r.centerY()) }.also {
        android.graphics.Matrix().apply { setRotate(turn.toFloat(), 588f, 784f) }.mapPoints(it)
    }

    private fun touch(x: Float, y: Float, between: () -> Unit = {}) {
        val v = field("glView") as GLSurfaceView
        val t = SystemClock.uptimeMillis()
        v.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0))
        between()
        v.dispatchTouchEvent(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x, y, 0))
    }

    @Test fun answersAtOnceWithEveryLookHoweverHeld() {
        val lib = field("lib") as LookLibrary
        for (look in listOf("film:portra400", LookLibrary.PHONE_ENTRY.id)) for (turn in listOf(0, 90, 180, 270)) {
            lib.activate(look); suggest(turn)
            val p = middle(turn); touch(p[0], p[1])
            assertEquals("$look at $turn°", "night", store.drive)
        }
    }

    @Test fun answersWithAMenuOpenWhichStaysOpen() {
        MainActivity::class.java.getDeclaredMethod("toggleMenu", String::class.java, Char::class.javaObjectType, String::class.java).apply { isAccessible = true }.invoke(a, "quick", 'u', null); suggest()
        val open = field("openMenu"); assertTrue(open != null)
        val p = middle(0); touch(p[0], p[1])
        assertEquals("night", store.drive); assertEquals(open, field("openMenu"))
    }

    @Test fun countsWhatWasThereWhenTheFingerCameDown() {
        suggest()
        val p = middle(0)
        touch(p[0], p[1]) { call("updateNightHint", 10_000_000L, 200) }
        assertEquals("night", store.drive)
    }

    @Test fun aNearMissCountsAndTheRestOfThePictureDoesNot() {
        suggest(); val r = chip(MainActivity.NIGHT_HINT)
        touch(r.centerX(), r.bottom + 30f); assertEquals("night", store.drive)
        suggest(); touch(588f, 900f); assertEquals("single", store.drive)
        assertNull(overlay.badgeAt(588f, 900f))
    }
}
