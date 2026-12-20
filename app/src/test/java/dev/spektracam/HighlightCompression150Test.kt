package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.ln

/**
 * 1.5.0: highlight compression. A lamp in a dark room used to take the whole exposure down (up to 3 stops); now part of
 * that comes back to the room, and only the highlights are held where the full pull put them.
 */
class HighlightCompression150Test {
    private fun lum(c: FloatArray) = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2]

    @Test fun smallLampGivesCompressionBroadBrightAreaDoesNot() {
        val n = 3072
        val lamp = FloatArray(n * 3) { i -> if (i / 3 < n * 0.985f) 0.01f else 1f }
        val c = FloatArray(1)
        AutoExposure.gainFromRgb(lamp, n, sceneEv = 1.5f, compOut = c)
        assertTrue("lamp comp ${c[0]}", c[0] in 0.5f..AutoExposure.COMP_MAX)
        // An evenly lit scene: nothing to protect, nothing to compress.
        val flat = FloatArray(n * 3) { 0.05f }
        AutoExposure.gainFromRgb(flat, n, sceneEv = 8f, compOut = c)
        assertEquals(0f, c[0], 0f)
    }

    @Test fun curveLiftsShadowsKeepsProtectedHighlightsAndIsMonotonic() {
        val s = 1.2f
        // Deep shadow: the full lift.
        val d = floatArrayOf(0.01f, 0.01f, 0.01f); AutoExposure.compress(d, s)
        assertEquals(s, ln(d[1] / 0.01f) / ln(2f), 0.01f)
        // The protected level and above: unchanged.
        for (v in floatArrayOf(AutoExposure.COMP_TOP, AutoExposure.HI995, 2f, 8f)) {
            val h = floatArrayOf(v, v, v); AutoExposure.compress(h, s)
            assertEquals(v, h[1], v * 1e-3f)
        }
        // Monotonic in luminance, hue kept.
        var last = 0f
        var v = 1e-4f
        while (v < 16f) {
            val p = floatArrayOf(v * 1.3f, v, v * 0.7f); AutoExposure.compress(p, s)
            assertTrue("at $v", lum(p) >= last); last = lum(p)
            assertEquals(1.3f, p[0] / p[1], 1e-4f)
            v *= 1.05f
        }
    }

    @Test fun darkRoomComesUpLampStaysPut() = runBlocking {
        val lut = javaClass.classLoader!!.getResourceAsStream("portra400.cube").use { Lut.parseCube(it) }
        val w = 256; val h = 192
        fun px(code: Int) = (0xFF shl 24) or (code shl 16) or (code shl 8) or code
        // A room at code 40 with a small lamp (~1 % of the frame) clipped at code 250.
        val src = IntArray(w * h) { i -> if (i % w >= 240 && i / w < 32) px(250) else px(40) }
        val look = Look(grain = 0f, halation = 0f)
        fun run(on: Boolean): IntArray {
            AutoExposure.compressHighlights = on
            try {
                val a = src.copyOf(); val c = FloatArray(1)
                val g = runBlocking { Developer.processPixels(a, w, h, lut, look, 1, autoExposure = true, sceneEv = 3f, compIo = c) }
                if (on) assertTrue("comp ${c[0]}", c[0] > 0.5f) else assertEquals(0f, c[0], 0f)
                assertTrue("g $g", g < 2.5f)   // 1.5.115: the lamp pulls at most 1.5 stops (was 0.6 with the 3-stop pull)
                return a
            } finally { AutoExposure.compressHighlights = true }
        }
        val off = run(false); val on = run(true)
        val room = 120 * w + 40; val lamp = 10 * w + 250
        val g = { p: Int -> (p shr 8) and 0xFF }
        assertTrue("room ${g(off[room])} → ${g(on[room])}", g(on[room]) >= g(off[room]) + 4)
        assertTrue("lamp ${g(off[lamp])} → ${g(on[lamp])}", abs(g(on[lamp]) - g(off[lamp])) <= 4)
    }

    @Test fun shaderConstantsMatch() {
        val fs = File("src/main/java/dev/spektracam/FilmRenderer.kt").readText()
        val hi = Regex("COMP_TOP_LOG = (-?[0-9.]+)").find(fs)!!.groupValues[1].toFloat()
        assertEquals(ln(AutoExposure.COMP_TOP) / ln(2f), hi, 1e-5f)
        val wd = Regex("const float COMP_WIDTH = ([0-9.]+)").find(fs)!!.groupValues[1].toFloat()
        assertEquals(AutoExposure.COMP_WIDTH, wd, 0f)
    }
}
