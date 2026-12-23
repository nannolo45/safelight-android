package dev.spektracam

import android.graphics.Bitmap
import android.graphics.ColorSpace
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot

/** 1.5.167 (Tom): graduated ND, bloom, mist and Min shutter with Standard camera. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneFilters15167Test {
    private val w = 600; private val h = 800

    /** A made-up street at dusk: bright sky, dark ground with colours, three lamps. */
    private fun scene() = IntArray(w * h) { i ->
        val x = i % w; val y = i / w
        val lamp = listOf(150 to 420, 300 to 470, 480 to 400).any { (lx, ly) -> hypot((x - lx).toFloat(), (y - ly).toFloat()) < 14f }
        val (r, g, b) = when {
            lamp -> Triple(255, 250, 235)
            y < 380 -> Triple(250 - y / 6, 240 - y / 5, 235 - y / 12)
            y > 620 && x < 200 -> Triple(170, 40, 35)
            y > 620 && x < 400 -> Triple(40, 120, 60)
            y > 620 -> Triple(45, 70, 160)
            else -> Triple(48, 46, 52)
        }
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
    private fun grey(v: Int) = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
    private fun luma(p: Int) = 0.2126f * ((p shr 16) and 0xFF) + 0.7152f * ((p shr 8) and 0xFF) + 0.0722f * (p and 0xFF)
    private val bloom = Diffuse("bloom", 0.5f, 1); private val mist = Diffuse("mist", 0.5f, 1)
    private val nd = Gnd(2f, 0f, 0.5f, 0.45f, 20f)

    @Test fun openingTheHighlightsAndBackChangesNothing() {
        var last = 0f
        for (i in 1..1000) {
            val m = i / 1000f; val s = m * PhoneFilters.expand(m)
            assertTrue(s > last); last = s
            assertEquals(m, s * PhoneFilters.compress(s), 1e-4f)
        }
        assertEquals(2f, last, 1e-4f)
    }

    @Test fun noFilterLeavesEveryPixel() {
        val a = scene(); val b = a.copyOf()
        PhoneFilters.apply(b, w, h, null, 90, emptyList()); assertArrayEquals(a, b)
        PhoneFilters.apply(b, w, h, null, 90, listOf(bloom.copy(strength = 0f))); assertArrayEquals(a, b)
    }

    @Test fun graduatedNdDarkensOneSideOnly() {
        val a = scene(); val b = a.copyOf()
        PhoneFilters.apply(b, w, h, nd, 0, emptyList())
        for (i in (h * 6 / 10) * w until h * w) assertEquals(a[i], b[i])
        // Mid-grey two stops down: a quarter of the light; white comes back from over white, not to a flat quarter.
        val g = IntArray(w * h) { grey(if (it % w < 300) 118 else 255) }
        PhoneFilters.apply(g, w, h, nd, 0, emptyList())
        assertEquals(Developer.DEC[118] / 4f, Developer.DEC[g[10 * w + 10] and 0xFF], 0.003f)
        assertEquals(0.5f, Developer.DEC[g[10 * w + 500] and 0xFF], 0.01f)
    }

    @Test fun lampsGlowAndMistLiftsTheDark() {
        val a = scene(); val bl = a.copyOf(); val mi = a.copyOf()
        PhoneFilters.apply(bl, w, h, null, 0, listOf(bloom)); PhoneFilters.apply(mi, w, h, null, 0, listOf(mist))
        fun at(p: IntArray, x: Int, y: Int) = luma(p[y * w + x])
        assertTrue(at(bl, 300, 490) > at(a, 300, 490) + 12)      // next to a lamp
        assertTrue(abs(at(bl, 100, 760) - at(a, 100, 760)) < 6)  // far from the lights
        assertTrue(at(mi, 300, 490) > at(a, 300, 490) + 25 && at(mi, 300, 560) > at(a, 300, 560) + 5)
        assertTrue(at(bl, 300, 470) > 245)                       // the lamp itself stays white
    }

    @Test fun displayP3KeepsItsColours() {
        val p3 = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
        fun redIn(cs: ColorSpace) = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888, false, cs).also { b ->
            val buf = java.nio.ByteBuffer.allocateDirect(64 * 64 * 4); repeat(64 * 64) { buf.put(200.toByte()).put(10).put(20).put(-1) }; buf.rewind(); b.copyPixelsFromBuffer(buf) }
        val out = PhoneFilters.apply(redIn(p3), Gnd(1f, 0f, 0.5f, 0.5f, 0f), 0, emptyList())
        assertEquals(p3, out.colorSpace)
        val buf = java.nio.ByteBuffer.allocateDirect(64 * 64 * 4); out.copyPixelsToBuffer(buf)
        fun at(y: Int) = List(3) { buf.get((y * 64 + 5) * 4 + it).toInt() and 0xFF }
        assertEquals(listOf(200, 10, 20), at(60))
        assertTrue(at(3)[0] in 140..150 && at(3)[2] in 11..15)
    }

    @Test fun minShutterOnlyStepsInWhenThePhoneIsSlower() {
        val s125 = 8_000_000L
        assertNull(minShutterSplit(30_000_000L, 1600, 0L, 6400, 10_000L))      // Auto
        assertNull(minShutterSplit(4_000_000L, 200, s125, 6400, 10_000L))      // already faster
        assertEquals(s125 to 1600, minShutterSplit(32_000_000L, 400, s125, 6400, 10_000L))
        assertEquals(16_000_000L to 6400, minShutterSplit(32_000_000L, 3200, s125, 6400, 10_000L)) // top ISO: slower again
        assertNull(minShutterSplit(32_000_000L, 6400, s125, 6400, 10_000L))
    }

    /** For looking at, and for comparing with the preview's shader. */
    @Test fun written() {
        val dir = File("build/phonefilters").apply { mkdirs() }
        for ((name, f) in listOf<Pair<String, Pair<Gnd?, List<Diffuse>>>>("in" to (null to emptyList()), "gnd" to (nd to emptyList()), "bloom" to (null to listOf(bloom)), "mist" to (null to listOf(mist)), "all" to (nd to listOf(bloom, mist)))) {
            val px = scene(); PhoneFilters.apply(px, w, h, f.first, 0, f.second)
            Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888).let { b -> File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        }
    }
}
