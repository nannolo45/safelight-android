package dev.spektracam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File

/** 1.5.187: Redscale 3900K swings with the light, and new looks are shown in the looks menu by the walk of new steps. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NewLooks15187Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    /** Red over green, stops, that reach the film from a grey of [level] in a light of [r], [g], [b]. */
    private fun lean(r: Float, g: Float, b: Float, level: Float = 0.18f): Float {
        val c = floatArrayOf(r * level, g * level, b * level)
        FilmResponse.apply(FilmResponse.REDSCALE_NEON, 1f, c)
        return kotlin.math.log2(c[0] / c[1])
    }

    @Test fun theLightDecides() {
        // Gains of each light over the look's 3900 K.
        val lamp = lean(1.37f, 0.94f, 0.46f); val day = lean(0.76f, 1.01f, 1.62f); val green = lean(0.55f, 1.14f, 0.95f)
        assertTrue("lamplight goes red: $lamp", lamp > 1.4f)
        assertTrue("green light goes green: $green", green < -1.3f)
        assertTrue("daylight in between: $day", day < -0.2f && day > green + 0.5f)
        // More in the shadows than in the highlights, both ways.
        assertTrue(lean(1.37f, 0.94f, 0.46f, 0.02f) > lean(1.37f, 0.94f, 0.46f, 0.8f) + 0.1f)
        assertTrue(lean(0.55f, 1.14f, 0.95f, 0.03f) < lean(0.55f, 1.14f, 0.95f, 0.8f) - 0.1f)
        // The same scene always gives the same photo.
        assertEquals(lamp, lean(1.37f, 0.94f, 0.46f), 0f)
    }

    @Test fun theOldRedscaleIsUntouched() {
        val m = FilmResponse.KINDS[FilmResponse.REDSCALE].m
        val c = floatArrayOf(0.3f, 0.2f, 0.1f); FilmResponse.apply(FilmResponse.REDSCALE, 1f, c)
        assertEquals(m[0] * 0.3f, c[0], 1e-6f); assertEquals(m[4] * 0.3f + m[5] * 0.2f, c[1], 1e-6f)
    }

    @Test fun everyAddedLookIsInTheWalk() {
        for ((_, file, names) in Store.ADDED_LOOKS) {
            val inPack = Recipe.parseShareCodes(ctx.assets.open("packs/$file").bufferedReader().readText()).looks.map { it.first }
            for (n in names) { assertTrue(n, n in inPack); assertTrue("$n has its line in the walk", n in WhatsNew.NEW_LOOKS); assertTrue(WhatsNew.LOOK + n in WhatsNew.STEPS) }
        }
    }

    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> { out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out }

    private fun walk(layout: String) {
        ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE).edit().putInt("introSeen", IntroActivity.VERSION).commit()
        android.opengl.EGL14.EGL_NO_SURFACE = android.opengl.EGLSurface::class.java.getDeclaredConstructor(Long::class.javaPrimitiveType).apply { isAccessible = true }.newInstance(0L)
        Store(ctx).let { it.seedBundledPacks(); it.looksLayout = layout; it.stripSet = LookTypes.SLIDE; it.menuFit = false }
        WhatsNew.STEPS.keys.filter { !it.startsWith(WhatsNew.LOOK) }.forEach { WhatsNew.markSeen(ctx, it) }
        val c = Robolectric.buildActivity(MainActivity::class.java)
        try { c.create() } catch (e: NoClassDefFoundError) {}
        c.visible()   // only a window makes its views count as shown
        val a = c.get()
        fun field(n: String) = MainActivity::class.java.getDeclaredField(n).apply { isAccessible = true }.get(a)
        val before = (field("lib") as LookLibrary).activeId
        try { android.animation.ValueAnimator::class.java.getMethod("setDurationScale", Float::class.javaPrimitiveType).invoke(null, 0f) } catch (e: Exception) {}
        val root = a.findViewById<View>(android.R.id.content) as ViewGroup
        fun lay() = repeat(3) {
            root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY)); root.layout(0, 0, 1080, 2400)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(400))
        }
        lay()
        a.startTour(onlyNew = true); lay()
        fun press(t: String) { all(root).filterIsInstance<TextView>().first { it.text.toString() == t && it.isShown }.performClick(); lay() }
        press("Next")
        val texts = all(root).filterIsInstance<TextView>().filter { it.isShown }.map { it.text.toString() }
        assertTrue(texts.toString(), "New film: Redscale 3900K" in texts)
        val tray = field("tray") as View
        assertTrue("the looks are open", tray.isShown)
        val tile = tray.findViewWithTag<View>("sel")
        assertTrue("its tile is marked", (tile.contentDescription ?: "").startsWith("Redscale 3900K"))
        val at = IntArray(2); tile.getLocationInWindow(at)
        assertTrue("on screen: ${at[0]}..${at[0] + tile.width}", at[0] >= 0 && at[0] + tile.width <= 1080)
        val box = IntArray(2).also { tray.getLocationInWindow(it) }
        assertTrue("inside the menu: ${at[1]}..${at[1] + tile.height} of ${box[1]}..${box[1] + tray.height}", at[1] >= box[1] && at[1] + tile.height <= box[1] + tray.height)
        val bmp = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp).also { it.drawColor(0xFF0D0C0A.toInt()) })
        File("build/newlooks").apply { mkdirs() }.resolve("$layout.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertEquals("the look in use stays", before, (field("lib") as LookLibrary).activeId)
        press("Done")
        assertFalse("the looks close again", tray.isShown)
        assertEquals(LookTypes.SLIDE, Store(ctx).stripSet)
        assertTrue(WhatsNew.unseen(ctx).isEmpty())
    }

    @Test fun shownInTheFilmStrip() = walk("strip")
    @Test fun shownInTheList() = walk("list")
    @Test fun shownInTheGrid() = walk("grid")
}
