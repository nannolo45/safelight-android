package dev.spektracam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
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

/** 1.5.110: renders the shoot screen's looks strip (Film types and Base stocks) to look at (build/filmstrip/strip-*.png). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RenderStrip15110Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    @Test fun render() {
        // The shoot screen can't start here (no GL); attached but not created is enough to build its menus.
        val a = Robolectric.buildActivity(MainActivity::class.java).get()
        a.setTheme(R.style.Safelight)
        val store = Store(ctx)
        MainActivity::class.java.getDeclaredField("lib").apply { isAccessible = true }.set(a, store.loadLibrary())
        for (v in listOf(LookTypes.VIEW_TYPES, LookTypes.VIEW_BASE)) {
            store.stripView = v
            val m = MainActivity::class.java.getDeclaredMethod("looksMenu").apply { isAccessible = true }
            val menu = m.invoke(a) as View
            val w = 1080
            menu.measure(View.MeasureSpec.makeMeasureSpec(w - 96, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            menu.layout(0, 0, w - 96, menu.measuredHeight)
            val bmp = Bitmap.createBitmap(w, menu.measuredHeight + 96, Bitmap.Config.ARGB_8888)
            val cv = Canvas(bmp); cv.drawColor(0xFF0E0C0B.toInt()); cv.translate(48f, 48f); menu.draw(cv)
            File("build/filmstrip").apply { mkdirs() }.resolve("strip-${v}.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        // The intro's picture (tools/intro/stockify.py pastes it into a screenshot at x 54, y 1210): Film types,
        // Slide, canister tiles, Ektachrome E100 on and centred (the screenshot's title bar names it), exactly the tray's width on Tom's phone.
        store.stripView = LookTypes.VIEW_TYPES; store.stripSet = LookTypes.SLIDE; store.lookTiles = "canister"
        val lib = MainActivity::class.java.getDeclaredField("lib").apply { isAccessible = true }.get(a) as LookLibrary
        val ls = StripViews.looks(lib, store.smartViews, LookTypes.VIEW_TYPES, LookTypes.SLIDE, store.stripLight, store.stripChroma)
        val at = ls.indexOfFirst { it.name == "Ektachrome E100" }.coerceAtLeast(0)
        lib.activate(ls[at].id)
        val menu = MainActivity::class.java.getDeclaredMethod("looksMenu").apply { isAccessible = true }.invoke(a) as View
        val w = 984
        menu.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        menu.layout(0, 0, w, menu.measuredHeight)
        fun find(v: View): StripScroller? = if (v is StripScroller) v else if (v is android.view.ViewGroup) (0 until v.childCount).firstNotNullOfOrNull { find(v.getChildAt(it)) } else null
        val sc = find(menu)!!; val row = sc.getChildAt(0) as android.view.ViewGroup
        sc.scrollTo(at * (row.getChildAt(2).left - row.getChildAt(1).left), 0)
        val bmp = Bitmap.createBitmap(w, menu.measuredHeight, Bitmap.Config.ARGB_8888)
        Canvas(bmp).also { it.drawColor(0xFF0D0C0A.toInt()); menu.draw(it) }
        File("build/filmstrip").resolve("intro-strip.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
