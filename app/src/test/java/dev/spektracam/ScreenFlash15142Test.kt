package dev.spektracam

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 1.5.142: the Auto / On screen flash fills the whole screen; Torch keeps a circle of preview open. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xxhdpi", sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenFlash15142Test {
    private val room = 0xFF203040.toInt()

    private fun draw(v: View, w: Int, h: Int): Bitmap {
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, w, h)
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { v.draw(Canvas(it)) }
    }

    @Test fun flashCoversEverythingIncludingBarsAndCutout() {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val host = FrameLayout(a).apply { setBackgroundColor(room); setPadding(0, 110, 0, 130) }
        host.addView(View(a))
        val v = ScreenFlashView(a, hole = false)
        ScreenFlashView.cover(host, v)
        val b = draw(host, 1080, 2400)
        for (y in 0 until 2400 step 7) for (x in 0 until 1080 step 7) assertEquals("$x,$y", ScreenFlashView.WHITE, b.getPixel(x, y))
        assertEquals(ScreenFlashView.WHITE, b.getPixel(1079, 2399))
        assertTrue(v.isClickable)
    }

    @Test fun torchLeavesACircleThatFitsThePreview() {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        for (h in listOf(1080, 1440, 1920)) {
            val host = FrameLayout(a).apply { setBackgroundColor(room) }
            val v = ScreenFlashView(a, hole = true)
            host.addView(v)
            val b = draw(host, 1080, h)
            val open = (0 until 1080).count { x -> b.getPixel(x, maxOf(h * 0.36f, 1080 * 0.42f).toInt()) == room }
            assertEquals(821f, open.toFloat(), 4f)
            for (x in 0 until 1080 step 5) { assertEquals(ScreenFlashView.WHITE, b.getPixel(x, 0)); assertEquals(ScreenFlashView.WHITE, b.getPixel(x, h - 1)) }
            assertFalse(v.isClickable)
        }
    }
}
