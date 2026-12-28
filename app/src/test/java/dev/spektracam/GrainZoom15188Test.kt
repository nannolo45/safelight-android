package dev.spektracam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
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

/** 1.5.188: from a photo to its crystals (renders to build/grainzoom). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GrainZoom15188Test {
    private fun lin(c: FloatArray) = CrystalField.Light { _, _, k -> c[k] }

    /** From afar the crystals look like the photo: the lit share of each colour follows its linear light. */
    @Test fun crystalsAddUpToThePicture() {
        val f = CrystalField(Emulsion.TABULAR, false, false, 5)
        for (want in listOf(floatArrayOf(0.5f, 0.18f, 0.02f), floatArrayOf(0f, 1f, 0.4f))) for (scale in listOf(2f, 8f)) {
            val w = 512; val h = 512; val px = IntArray(w * h); f.draw(1000f, 2000f, scale, w, h, lin(want), px)
            for (c in 0..2) { val on = px.count { it shr (16 - 8 * c) and 255 != 0 } / px.size.toFloat(); assertEquals("layer $c at $scale", want[c] * CrystalField.FULL, on, 0.05f) }
        }
        val bw = CrystalField(Emulsion.CUBIC_BW, true, false, 5); val px = IntArray(256 * 256); bw.draw(0f, 0f, 6f, 256, 256, lin(floatArrayOf(0.3f)), px)
        assertTrue("silver has no colour", px.all { it == 0xFF000000.toInt() || it == 0xFFFFFFFF.toInt() })
        assertEquals(1, bw.layers)
    }

    /** The same crystals in the same places, whatever part of the frame is asked for. */
    @Test fun everyCrystalKeepsItsPlace() {
        val f = CrystalField(Emulsion.TABULAR, false, false, 5); val l = lin(floatArrayOf(0.4f, 0.4f, 0.4f))
        fun inside(x0: Float, y0: Float, x1: Float, y1: Float) = HashSet<String>().also { s -> f.each(1, x0, y0, x1, y1, l) { x, y, d, h -> if (x in 100f..120f && y in 100f..120f) s += "$x $y $d $h" } }
        val a = inside(100f, 100f, 120f, 120f); assertTrue(a.size > 50); assertEquals(a, inside(40f, 60f, 300f, 200f))
        val other = CrystalField(Emulsion.TABULAR, false, false, 6); val b = HashSet<String>(); other.each(1, 100f, 100f, 120f, 120f, l) { x, y, d, h -> b += "$x $y $d $h" }
        assertTrue("another photo has others", a.intersect(b).isEmpty())
    }

    @Test fun layersFromTheBaseUp() {
        val f = CrystalField(Emulsion.TABULAR, false, false, 1)
        assertTrue(f.bottomOf(0) < f.bottomOf(1) && f.bottomOf(1) < f.bottomOf(2)); assertEquals(17f, f.height, 0f)
    }

    @Test fun theFilmFromTheName() {
        assertEquals("portra400", GrainZoomActivity.stockOf("SPK_20261228_130509_portra400.jpg")); assertEquals("doublex", GrainZoomActivity.stockOf("SPK_20261228_130509_2_doublex.jpg"))
        assertEquals("camera", GrainZoomActivity.stockOf("SPK_20261228_130509_camera.jpg")); assertNull(GrainZoomActivity.stockOf("SPK_20261228_130509.jpg"))
    }

    @Test fun offUntilSwitchedOn() = assertFalse(GrainZoomActivity.on(ApplicationProvider.getApplicationContext<Context>()))

    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> { out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out }

    @Test fun fromThePhotoTo3D() {
        val a = Robolectric.buildActivity(GrainZoomActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        // A drawn stand-in: sky, sun, field and a red shape.
        val w = 1500; val h = 2000
        val bmp = Bitmap.createBitmap(IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            when {
                (x - 1000) * (x - 1000) + (y - 500) * (y - 500) < 160 * 160 -> 0xFFFFF0B0.toInt()
                x in 640..860 && y in 900..1400 -> 0xFFC8402E.toInt()
                y < 1200 -> (0xFF shl 24) or ((60 + y / 12) shl 16) or ((110 + y / 14) shl 8) or 200
                else -> 0xFF4E7A35.toInt()
            }
        }, w, h, Bitmap.Config.ARGB_8888)
        a.show(GrainZoomActivity.Photo(bmp, 24000f / w, "SPK_20261228_130509_portra400.jpg"))
        val root = a.findViewById<View>(android.R.id.content) as ViewGroup
        val v = all(root).filterIsInstance<GrainZoomView>().single()
        fun shoot(name: String) {
            repeat(12) {
                root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY)); root.layout(0, 0, 1080, 2400)
                shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(60)
            }
            val b = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888); root.draw(Canvas(b))
            File("build/grainzoom").apply { mkdirs() }.resolve("$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        shoot("0"); assertEquals(1f, v.zoom, 0.01f)
        var n = 0
        while (!v.solid && n < 20) { v.step(1); n++; shoot("$n") }
        assertTrue("ends in 3D", v.solid); assertTrue("crystals: ${v.crystalsInBlock}", v.crystalsInBlock in 200..GrainZoomView.MAX_BLOCK)
        val texts = all(root).filterIsInstance<TextView>().map { it.text.toString() }
        assertTrue(texts.toString(), texts.any { it.endsWith("× · 3D") } && texts.any { "Red 0–5 µm" in it && "Blue 12–17 µm" in it })
        v.step(-1); assertFalse("and back", v.solid)
        v.zoomTo(0.1f); assertEquals("never smaller than the whole photo", 1f, v.zoom, 0.01f)
    }
}
