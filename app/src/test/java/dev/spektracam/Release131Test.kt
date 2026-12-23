package dev.spektracam

import android.content.Context
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 1.5.131: night hold-still sweep on the shutter, camera icons, and the model mark centred on the look name. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class Release131Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun holdSweepStartsAndEnds() {
        val r = ShutterRing(ctx)
        assertFalse(r.holding)
        r.startHold(2000L); assertTrue(r.holding)
        r.holdProgress(0.5f); assertTrue(r.holding)
        // A frame of the sweep on a white shutter over black, for review.
        val bmp = android.graphics.Bitmap.createBitmap(258, 258, android.graphics.Bitmap.Config.ARGB_8888)
        val cv = android.graphics.Canvas(bmp); cv.drawColor(0xFF111111.toInt())
        cv.drawCircle(129f, 129f, 96f, android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFEDECE8.toInt() })
        r.measure(android.view.View.MeasureSpec.makeMeasureSpec(258, android.view.View.MeasureSpec.EXACTLY), android.view.View.MeasureSpec.makeMeasureSpec(258, android.view.View.MeasureSpec.EXACTLY))
        r.layout(0, 0, 258, 258); r.holdProgress(0.45f); r.draw(cv)
        java.io.File("build/themes").mkdirs(); java.io.FileOutputStream("build/themes/night-hold.png").use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        r.endHold(); assertFalse(r.holding)
        r.endHold() // twice is harmless
    }

    @Test fun everyBodyHasAnIcon() {
        for (t in Themes.BODIES) assertNotNull(t.family, Themes.bodyIcon(t.family))
        assertEquals(null, Themes.bodyIcon("nothing"))
    }

    @Test fun markSitsOnTheLookName() {
        Themes.set(Themes.shoot(Themes.M6_BLACK))
        val tv = TextView(ctx).apply { text = "Portra 400"; textSize = 20f }
        Ui.applyMark(tv, 0xFFFFFFFF.toInt())
        assertNotNull(tv.compoundDrawablesRelative[2])
    }
}
