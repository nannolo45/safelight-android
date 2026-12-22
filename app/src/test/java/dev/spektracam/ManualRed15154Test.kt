package dev.spektracam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 1.5.154: EV, S and ISO are red while set by hand, in the boxes and in the Exposure menu; renders to build/manualred. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xxhdpi", sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ManualRed15154Test {
    private val c = MainActivity::class.java
    private lateinit var a: MainActivity
    private fun set(name: String, v: Any) = c.getDeclaredField(name).apply { isAccessible = true }.set(a, v)
    private fun call(name: String, vararg args: Any?): Any? = c.declaredMethods.first { it.name == name }.apply { isAccessible = true }.invoke(a, *args)
    private fun texts(v: View): List<TextView> = if (v is TextView) listOf(v) else if (v is ViewGroup) (0 until v.childCount).flatMap { texts(v.getChildAt(it)) } else emptyList()

    private fun render(png: String, v: View) {
        v.measure(View.MeasureSpec.makeMeasureSpec(984, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        v.layout(0, 0, 984, v.measuredHeight)
        val bmp = Bitmap.createBitmap(984, v.measuredHeight, Bitmap.Config.ARGB_8888)
        Canvas(bmp).also { it.drawColor(0xFF0D0C0A.toInt()); v.draw(it) }
        File("build/manualred").apply { mkdirs() }.resolve(png).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun redOnlyWhileSetByHand() {
        // The shoot screen can't start here (no GL); attached but not created is enough to build its boxes and menus.
        a = Robolectric.buildActivity(c).get()
        a.setTheme(R.style.Safelight)
        set("lib", Store(a).loadLibrary())
        set("shutterValues", listOf("1/60" to 16_666_667L, "1/125" to 8_000_000L)); set("isoValues", listOf(100, 200, 400))
        val row = LinearLayout(a)
        val boxes = listOf("ev", "shutter", "iso").map { id ->
            (call("boxView", id, 300, 168, true) as View).also { row.addView(it, LinearLayout.LayoutParams(0, 168, 1f).apply { marginEnd = 12 }) }
        }
        fun check(ev: Int, shutter: Int, iso: Int, png: String) {
            set("evThirds", ev); set("shutterIdx", shutter); set("isoIdx", iso)
            call("refreshPinnedValues")
            val menu = call("exposureMenu") as ViewGroup
            render("$png-boxes.png", row); render("$png-menu.png", menu)
            val tiles = menu.getChildAt(0) as ViewGroup
            for ((i, on) in listOf(ev != 0, shutter != 0, iso != 0).withIndex()) for (box in listOf(boxes[i], tiles.getChildAt(i))) {
                val (label, value) = texts(box)
                assertEquals(if (on) Ui.MANUAL else Ui.MUTED, label.currentTextColor)
                assertEquals(if (on) Ui.MANUAL else if (i == 0) Ui.PAPER else Ui.MUTED, value.currentTextColor)
            }
        }
        check(0, 0, 0, "auto")
        check(-2, 2, 3, "manual")
        check(1, 0, 2, "mixed")
        check(0, 0, 0, "auto")
    }
}
