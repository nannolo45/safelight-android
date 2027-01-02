package dev.spektracam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 1.5.211: quick develop for RAW videos: the look a negative was filmed with, which ones wait, and the strip (renders to build/strip). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xxhdpi", sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QuickVideo15211Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun theLookComesBack() {
        val l = NegativeLook(Recipe(base = "gold200", paper = 3, push = 1), "My look", 2, 0.6f, listOf(Diffuse("bloom", 0.4f, 1), Diffuse("mist", 0.25f, 2)))
        NegativeLook.save(ctx, "SFN_1.mp4", l); assertEquals(l, NegativeLook.of(ctx, "SFN_1.mp4"))
        assertEquals(2, l.look().response); assertEquals(0.6f, l.look().responseAmt, 0f)
        val plain = NegativeLook(Recipe(base = "portra400"), "Portra 400")
        assertEquals(plain, NegativeLook.decode(plain.encode())); assertEquals(plain.recipe.simLook(0f), plain.look())
        assertNull(NegativeLook.decode("rubbish")); assertNull(NegativeLook.decode("1\n${Recipe().encode()}\nx\n-\nbloom")); assertNull(NegativeLook.of(ctx, "SFN_old.mp4"))
    }

    @Test fun waitsUntilDeveloped() {
        assertFalse("an older negative without its look", NegativeLook.waits(ctx, "SFN_2.mp4"))
        NegativeLook.save(ctx, "SFN_2.mp4", NegativeLook(Recipe(), "x")); assertTrue(NegativeLook.waits(ctx, "SFN_2.mp4"))
        NegativeLook.developed(ctx, "SFN_2.mp4"); assertFalse(NegativeLook.waits(ctx, "SFN_2.mp4"))
    }

    @Test fun stripOnTheVideoPicture() {
        android.opengl.EGL14.EGL_NO_SURFACE = android.opengl.EGLSurface::class.java.getDeclaredConstructor(Long::class.javaPrimitiveType).apply { isAccessible = true }.newInstance(0L)
        Store(ctx).apply { videoOn = true; videoNegative = true }
        val c = Robolectric.buildActivity(MainActivity::class.java)
        try { c.create() } catch (e: NoClassDefFoundError) {}
        val a = c.get()
        fun field(n: String) = MainActivity::class.java.getDeclaredField(n).apply { isAccessible = true }
        fun call(n: String) = MainActivity::class.java.declaredMethods.first { it.name == n }.apply { isAccessible = true }.invoke(a)
        val strip = field("videoStrip").get(a) as DevelopStrip
        call("updateStrip"); assertEquals("nothing waits", View.GONE, strip.visibility)
        field("negWaiting").set(a, 2); call("sizePreview"); call("buildPad"); call("buildPinnedBar"); call("updateStrip")
        assertEquals(View.VISIBLE, strip.visibility); assertEquals("start", strip.state.action)
        assertTrue(strip.contentDescription.toString(), strip.contentDescription.startsWith("2 RAW videos"))
        val root = (a.findViewById<View>(android.R.id.content) as android.view.ViewGroup).getChildAt(0)
        repeat(3) { root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY)); root.layout(0, 0, 1080, 2400) }
        val bmp = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888); root.draw(Canvas(bmp).also { it.drawColor(0xFF606870.toInt()) })
        File("build/strip").apply { mkdirs() }.resolve("video.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        strip.performClick()
        val i = org.robolectric.Shadows.shadowOf(a).nextStartedActivity
        assertEquals(DevelopActivity::class.java.name, i.component!!.className); assertTrue(i.getBooleanExtra(DevelopActivity.EXTRA_QUICK, false))
        Store(ctx).videoNegative = false; call("updateStrip"); assertEquals(View.GONE, strip.visibility)
    }
}
