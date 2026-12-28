package dev.spektracam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 1.5.186: the develop strip's steps, its states, and where it sits on the shoot screen (renders to build/strip). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xxhdpi", sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DevelopStrip15186Test {
    @After fun off() = DevelopProgress.clear()

    @Test fun theBarOnlyMovesForward() {
        for (crystal in listOf(false, true)) {
            DevelopProgress.start(crystal)
            var last = -1f
            val steps = if (crystal) listOf(DevelopStep.READ, DevelopStep.LIGHT, DevelopStep.NOISE, DevelopStep.CRYSTALS, DevelopStep.SAVE)
                else listOf(DevelopStep.READ, DevelopStep.LIGHT, DevelopStep.NOISE, DevelopStep.FILM, DevelopStep.SAVE)
            for (s in steps) {
                DevelopProgress.at(s)
                for (f in listOf(0f, 0.5f, 0.3f, 1f)) { DevelopProgress.part(f); assertTrue("$crystal $s", DevelopProgress.done >= last - 1e-5f); last = DevelopProgress.done }
            }
            assertEquals(1f, last, 1e-5f)
        }
    }

    @Test fun whatATapDoes() {
        assertNull(DevelopStrip.State(true, 3, false).action)
        assertEquals("start", DevelopStrip.State(false, 3, true).action)
        assertEquals("pause", DevelopStrip.State(true, 3, true).action)
        assertNull(DevelopStrip.State(true, 3, true, stopping = true).action)
        assertFalse(DevelopStrip.State(false, 0, true).shown); assertTrue(DevelopStrip.State(true, 0, false).shown)
    }

    @Test fun onTheShootScreen() {
        android.opengl.EGL14.EGL_NO_SURFACE = android.opengl.EGLSurface::class.java.getDeclaredConstructor(Long::class.javaPrimitiveType).apply { isAccessible = true }.newInstance(0L)
        val c = Robolectric.buildActivity(MainActivity::class.java)
        try { c.create() } catch (e: NoClassDefFoundError) {}
        val a = c.get()
        fun call(n: String, vararg x: Any?) = MainActivity::class.java.declaredMethods.first { it.name == n }.apply { isAccessible = true }.invoke(a, *x)
        val strip = MainActivity::class.java.getDeclaredField("strip").apply { isAccessible = true }.get(a) as DevelopStrip
        val root = (a.findViewById<View>(android.R.id.content) as android.view.ViewGroup).getChildAt(0)
        val pinned = a.findViewById<View>(R.id.pinned); val row = a.findViewById<View>(R.id.shutterRow)
        call("sizePreview"); call("buildPad"); call("buildPinnedBar")
        for ((name, st) in listOf("developing" to DevelopStrip.State(true, 0, false), "queue" to DevelopStrip.State(true, 7, false),
            "waiting" to DevelopStrip.State(false, 25, true), "running" to DevelopStrip.State(true, 24, true))) {
            DevelopProgress.start(true); DevelopProgress.at(DevelopStep.CRYSTALS); DevelopProgress.part(0.4f)
            strip.state = st; strip.visibility = View.VISIBLE
            repeat(4) {
                root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, 1080, 2400)
                val (edge, gap) = call("bottomGaps", pinned.height + row.height) as Pair<*, *>
                call("setBottomGaps", row, edge, gap)
            }
            strip.state = st; strip.visibility = View.VISIBLE
            val boxes = pinned.top + pinned.paddingTop
            assertTrue("$name: strip ${strip.top}-${strip.bottom}, preview to ${a.findViewById<View>(R.id.previewFrame).bottom}, boxes from $boxes", strip.top >= a.findViewById<View>(R.id.previewFrame).bottom && strip.bottom <= boxes + 3)
            val bmp = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
            root.draw(Canvas(bmp).also { it.drawColor(0xFF0D0C0A.toInt()) })
            File("build/strip").apply { mkdirs() }.resolve("$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
