package dev.spektracam

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** 1.5.203 (Tom: a section with a few battery saving measures, off by default). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BatterySaving15203Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> { out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out }

    @Test fun everythingIsOffUntilChosen() {
        ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE).edit().clear().putInt("introSeen", IntroActivity.VERSION).commit()
        val store = Store(ctx)
        assertFalse(store.slowWhenHot); assertFalse(store.viewNoNr); assertEquals(120, store.restAfter)
        val a = Robolectric.buildActivity(SettingsActivity::class.java, Intent(ctx, SettingsActivity::class.java)
            .putExtra(SettingsActivity.EXTRA_SECTION, "more").putExtra(SettingsActivity.EXTRA_GROUP, "battery")).setup()
        shadowOf(Looper.getMainLooper()).idle()
        val root = a.get().window.decorView
        repeat(2) {
            root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 1080, 2400); shadowOf(Looper.getMainLooper()).idle()
        }
        val bmp = android.graphics.Bitmap.createBitmap(1080, 2400, android.graphics.Bitmap.Config.ARGB_8888)
        root.draw(android.graphics.Canvas(bmp))
        java.io.File("build/battery").mkdirs(); java.io.FileOutputStream("build/battery/more.png").use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        fun switch(start: String) = all(root).filterIsInstance<android.widget.Switch>().first { it.text.startsWith(start) }
        assertFalse(switch("Slower live picture").isChecked)
        switch("Slower live picture").performClick(); switch("Live picture without").performClick()
        assertTrue(store.slowWhenHot); assertTrue(store.viewNoNr)
        // 1.5.204 (Tom): Develop later and the viewfinder live here too, the same settings as in Photo › Development.
        switch("Develop later").performClick(); assertTrue(store.developLater)
        all(root).filterIsInstance<android.widget.TextView>().first { it.text.toString() == "Phone stream" }.performClick()
        assertEquals("phone", ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE).getString("viewfinder", "raw"))
        a.pause().stop().destroy()
    }
}
