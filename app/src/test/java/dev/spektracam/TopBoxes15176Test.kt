package dev.spektracam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 1.5.176: EV / S / ISO boxes close to the shutter row, in line with it when held sideways; renders to build/topboxes. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xxhdpi", sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TopBoxes15176Test {
    private val c = MainActivity::class.java
    private lateinit var a: MainActivity
    private fun set(name: String, v: Any) = c.getDeclaredField(name).apply { isAccessible = true }.set(a, v)
    private fun call(name: String, vararg args: Any?): Any? = c.declaredMethods.first { it.name == name }.apply { isAccessible = true }.invoke(a, *args)
    private fun texts(v: View): List<TextView> = if (v is TextView) listOf(v) else if (v is ViewGroup) (0 until v.childCount).flatMap { texts(v.getChildAt(it)) } else emptyList()

    /** The part under the preview, [heightDp] high, with the phone turned by [turn]. */
    private fun bottom(turn: Int, heightDp: Int, png: String, video: Boolean): Pair<ViewGroup, View> {
        a = Robolectric.buildActivity(c).get()
        a.setTheme(R.style.Safelight)
        a.setContentView(R.layout.activity_main)
        val store = Store(a)
        store.videoOn = video
        set("lib", store.loadLibrary())
        set("shutterValues", listOf("1/8000" to 125_000L)); set("isoValues", listOf(12800))
        val pinned = a.findViewById<LinearLayout>(R.id.pinned); val row = a.findViewById<ViewGroup>(R.id.shutterRow)
        set("pinnedBar", pinned); set("thumb", a.findViewById<ImageView>(R.id.thumb))
        set("deviceOrientation", turn)
        for ((f, id) in listOf("pad" to R.id.pad, "lockBtn" to R.id.lockBtn)) set(f, a.findViewById<View>(id))
        call("buildPad"); call("buildPinnedBar")
        // The longest values the boxes can show.
        val v = c.getDeclaredField("pinnedValues").apply { isAccessible = true }.get(a) as Map<*, *>
        (v["shutter"] as TextView).text = "A 1/8000"; (v["iso"] as TextView).text = "A 12800"
        (pinned.parent as ViewGroup).let { it.removeView(pinned); it.removeView(row) }
        val host = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; addView(pinned); addView(row) }
        repeat(4) {
            host.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(heightDp * 3, View.MeasureSpec.EXACTLY))
            host.layout(0, 0, 1080, heightDp * 3)
            // Posted in the app; a view outside a window doesn't run its posts.
            val (edge, gap) = call("bottomGaps", pinned.height + row.height) as Pair<*, *>
            call("setBottomGaps", row, edge, gap)
        }
        val bmp = Bitmap.createBitmap(1080, heightDp * 3, Bitmap.Config.ARGB_8888)
        Canvas(bmp).also { it.drawColor(0xFF0D0C0A.toInt()); host.draw(it) }
        File("build/topboxes").apply { mkdirs() }.resolve(png).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return pinned to row
    }

    private fun check(turn: Int, heightDp: Int, png: String, video: Boolean = false) {
        val (pinned, row) = bottom(turn, heightDp, png, video)
        pinned as ViewGroup
        assertEquals(3, pinned.childCount)
        for (i in 0 until 3) {
            val cell = pinned.getChildAt(i)
            val box = if (turn == 0) cell else (cell as ViewGroup).getChildAt(0)
            assertEquals("height as held", 180, box.height)
            if (turn != 0) assertEquals("width as held", if (video) 216 else 252, box.width)
            for (t in texts(box)) {
                assertEquals("${t.text} whole", 0, t.layout.getEllipsisCount(0))
                assertTrue("${t.text} inside its box", t.top >= 0 && t.bottom <= box.height && t.layout.height <= t.height)
            }
            assertTrue("the box fits the bar", cell.top >= 0 && cell.bottom <= pinned.height)
        }
        val shutter = row.findViewById<View>(R.id.shutter)
        assertTrue("room for the shutter", shutter.top >= 0 && shutter.bottom <= row.height)
        // Boxes to shutter: 12 dp, or a third of the free height; the same above the rows as below them.
        val above = pinned.getChildAt(0).top; val below = row.height - shutter.bottom
        val free = above + shutter.top + below
        assertEquals("rows close together", minOf(36, free / 3).toFloat(), shutter.top.toFloat(), 2f)
        assertEquals("in the middle", above.toFloat(), below.toFloat(), 2f)
        if (turn != 0) {
            val boxL = c.getDeclaredField("boxL").apply { isAccessible = true }.get(a) as View
            val boxR = c.getDeclaredField("boxR").apply { isAccessible = true }.get(a) as View
            for ((i, v) in listOf(boxL, shutter, boxR).withIndex()) {
                val cell = pinned.getChildAt(i)
                assertEquals("in line with the row below", (v.left + v.right) / 2f, (cell.left + cell.right) / 2f, 2f)
            }
        }
    }

    @Test fun upright() = check(0, 205, "upright.png")
    @Test fun sideways() { check(90, 205, "sideways.png"); check(270, 205, "sideways-other.png") }
    /** Video's taller preview leaves the least height under it. */
    @Test fun video() { check(0, 156, "video-upright.png", true); check(90, 156, "video-sideways.png", true) }
}
