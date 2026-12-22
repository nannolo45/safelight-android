package dev.spektracam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 1.5.156: the shoot screen's top bar: one height, one gap, one middle line, the boxes' margins; renders to build/topbar. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xxhdpi", sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TopBar15156Test {
    private val c = MainActivity::class.java
    private lateinit var a: MainActivity
    private val before = Themes.current
    @After fun restore() = Themes.set(before)
    private fun set(name: String, v: Any) = c.getDeclaredField(name).apply { isAccessible = true }.set(a, v)
    private fun call(name: String, vararg args: Any?): Any? = c.declaredMethods.first { it.name == name }.apply { isAccessible = true }.invoke(a, *args)

    /** The bar as on Tom's phone (360 dp wide), in [theme], with [look] as the look's name. */
    private fun bar(theme: ThemeTokens, look: String, label: String = "LOOK"): ViewGroup {
        a = Robolectric.buildActivity(c).get()
        a.setTheme(R.style.Safelight)
        Themes.set(theme)
        a.setContentView(R.layout.activity_main)
        val name = a.findViewById<TextView>(R.id.lookName)
        set("lookName", name); set("lookLabel", a.findViewById<TextView>(R.id.lookLabel))
        a.findViewById<View>(R.id.lab).visibility = View.GONE
        call("applyTopPlate"); call("styleTopBar"); call("buildModeSwitch")
        name.setTextColor(call("topInk") as Int)
        name.text = look; a.findViewById<TextView>(R.id.lookLabel).text = label
        val bar = name.parent.parent as ViewGroup
        repeat(2) {
            bar.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(192, View.MeasureSpec.EXACTLY))
            bar.layout(0, 0, 1080, 192)
            shadowOf(android.os.Looper.getMainLooper()).idle()
        }
        return bar
    }

    private fun draw(v: View, bg: Int) = Bitmap.createBitmap(1080, 192, Bitmap.Config.ARGB_8888).also { b -> Canvas(b).also { it.drawColor(bg); v.draw(it) } }

    @Test fun render() {
        val looks = listOf("Standard camera" to "LOOK", "Portra 400" to "LOOK · KODAK PORTRA 400", "Cinestill 800T night street  •" to "LOOK · KODAK VISION3 500T")
        val out = File("build/topbar").apply { mkdirs() }
        for (t in Themes.ALL) {
            val sheet = Bitmap.createBitmap(1080, 192 * looks.size, Bitmap.Config.ARGB_8888); val cv = Canvas(sheet)
            looks.forEachIndexed { i, (n, l) -> cv.drawBitmap(draw(bar(t, n, l), t.app), 0f, 192f * i, null) }
            out.resolve("${t.id}.png").outputStream().use { sheet.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    /** What is drawn of a control, in the bar: x from, to, and its middle line. */
    private fun shown(bar: ViewGroup, v: View): Triple<Float, Float, Float> {
        val air = if (v.id == R.id.flip || v.id == R.id.info) 12f else 0f
        assertEquals("height", 108f, v.height - 2 * air, 0f)
        return Triple(v.left + air, v.right - air, (v.top + v.bottom) / 2f)
    }

    @Test fun oneHeightOneGapOneLine() {
        for (t in Themes.ALL) {
            val bar = bar(t, "Standard camera")
            val switch = bar.getChildAt(1)
            val s = listOf(switch, bar.findViewById(R.id.flip), bar.findViewById<View>(R.id.info)).map { shown(bar, it) }
            assertEquals(t.id, 24f, s[1].first - s[0].second, 0f)      // 8 dp
            assertEquals(t.id, 24f, s[2].first - s[1].second, 0f)
            assertEquals(t.id, 1080f - 54f, s[2].second, 0f)           // 18 dp, as the boxes below
            assertEquals(t.id, 1, s.map { it.third }.distinct().size)
            // The name (and its mark) stops short of the switch, whole on Tom's M6 theme.
            val name = bar.findViewById<TextView>(R.id.lookName)
            assertTrue(t.id, (name.parent as View).right <= switch.left - 24)
            if (t.mark == "dot") assertEquals(t.id, 0, name.layout.getEllipsisCount(0))
        }
    }

    /** 1.5.157: the drawn capitals of the name sit on the buttons' middle line; the label clears the name and the bar's top. */
    @Test fun nameIsCentredOnTheButtons() {
        for (t in Themes.ALL) for (look in listOf("HHH", "HHHHHHHHHHHHHHHHHHHHHHH")) {
            val bar = bar(t, look)
            val name = bar.findViewById<TextView>(R.id.lookName); val label = bar.findViewById<TextView>(R.id.lookLabel)
            val switch = bar.getChildAt(1); val mid = (switch.top + switch.bottom) / 2f
            val cap = android.graphics.Rect().also { name.paint.getTextBounds("H", 0, 1, it) }
            val box = (name.parent as View).top
            val base = box + name.top + name.translationY + name.baseline
            assertEquals("${t.id} $look", mid, base + (cap.top + cap.bottom) / 2f, 1.01f)
            val lc = android.graphics.Rect().also { label.paint.getTextBounds("H", 0, 1, it) }
            val lb = box + label.top + label.translationY + label.baseline
            assertTrue("${t.id} label over the name", lb <= base + cap.top - 15)
            assertTrue("${t.id} label off the top", lb + lc.top >= bar.paddingTop + 12)
        }
    }

    @Test fun longNamesShrinkThenEnd() {
        val name = bar(Themes.current, "Cinestill 800T night street long exposure").findViewById<TextView>(R.id.lookName)
        assertEquals(48f, name.textSize, 0.01f)
        assertTrue(name.layout.getEllipsisCount(0) > 0)
        name.text = "Portra 400"
        name.measure(View.MeasureSpec.makeMeasureSpec(456, View.MeasureSpec.AT_MOST), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        assertEquals(60f, name.textSize, 0.01f)                        // back to full size
    }
}
