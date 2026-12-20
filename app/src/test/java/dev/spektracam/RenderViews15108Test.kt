package dev.spektracam

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.widget.ScrollView
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File

/** 1.5.108: renders Settings › Looks & Lab with the Swipe views card open, to look at (build/filmstrip/settings-views.png). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RenderViews15108Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    @Test fun render() {
        val store = Store(ctx)
        val lib = store.loadLibrary(); lib.addFolder("Street nights"); store.saveLibrary(lib)
        store.smartViews = listOf(SmartView("s1", "Night colour", StripViews.SRC_ALL, LookTypes.ANY, LookTypes.TUNGSTEN, LookTypes.CHROMA_COLOUR))
        SettingsActivity.unfoldAllForTest = true
        try {
            val a = Robolectric.buildActivity(SettingsActivity::class.java, Intent(ctx, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, "looks")).setup().get()
            shadowOf(Looper.getMainLooper()).idle()
            val root = a.window.decorView.rootView
            fun find(v: View): ScrollView? = if (v is ScrollView) v else if (v is android.view.ViewGroup) (0 until v.childCount).firstNotNullOfOrNull { find(v.getChildAt(it)) } else null
            val sv = find(root)!!
            val content = sv.getChildAt(0)
            val w = 1176
            content.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            content.layout(0, 0, w, content.measuredHeight)
            // The Swipe views card: from its title down.
            fun findText(v: View, t: String): View? = if (v is android.widget.TextView && v.text.toString() == t) v else if (v is android.view.ViewGroup) (0 until v.childCount).firstNotNullOfOrNull { findText(v.getChildAt(it), t) } else null
            var card = findText(content, "Swipe views")!!
            while (card.parent !== content) card = card.parent as View
            val bmp = Bitmap.createBitmap(w, card.height + 40, Bitmap.Config.ARGB_8888)
            val cv = Canvas(bmp); cv.drawColor(Ui.CARD); cv.translate(0f, 20f - card.top); content.draw(cv)
            File("build/filmstrip").apply { mkdirs() }.resolve("settings-views.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { SettingsActivity.unfoldAllForTest = false }
    }
}
