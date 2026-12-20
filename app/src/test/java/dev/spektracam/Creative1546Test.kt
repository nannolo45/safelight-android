package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class Creative1546Test {
    private val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    private fun raw(w: Int, h: Int, v: (Int, Int) -> Float): RawFrame =
        RawFrame(w, h, ShortArray(w * h) { Math.round(64 + v(it % w, it / w).coerceIn(0f, 1f) * 959).toShort() }, RawFrame.cfaColors(0), FloatArray(4) { 64f }, 1023f, floatArrayOf(1f, 1f, 1f, 1f), identity, null)

    @Test fun focusStepsRunTowardsInfinity() {
        // 1.5.64: the range set on the ruler (0 = closest focus, 1 = infinity), evenly spaced in dioptres.
        assertArrayEquals(floatArrayOf(10f, 7.5f, 5f, 2.5f, 0f), Creative.fsFocus(0f, 1f, 5, 10f), 1e-4f)
        assertArrayEquals(floatArrayOf(5f, 4f, 3f), Creative.fsFocus(0.5f, 0.7f, 3, 10f), 1e-4f)
        assertEquals(1, Creative.fsFocus(0.6f, 0.6f, 8, 10f).size)   // no range: nothing to stack
        assertEquals(0, Creative.fsFocus(0f, 1f, 8, 0f).size)        // fixed-focus lens
        assertEquals("∞", Creative.fsDistance(0f)); assertEquals("10 cm", Creative.fsDistance(10f)); assertEquals("2.0 m", Creative.fsDistance(0.5f))
    }

    @Test fun compositeIsoHoldsTheLight() {
        assertEquals(100, Creative.lcIso(50_000_000.0 * 2000, 1_000_000_000L, 100, 6400))
        assertEquals(800, Creative.lcIso(100_000_000.0 * 8000, 1_000_000_000L, 100, 6400))
    }

    /** Fine checkerboard, sharp where [sharpLeft] says, a flat grey (the blurred version) elsewhere. */
    private fun texture(sharpLeft: Boolean) = raw(128, 64) { x, _ ->
        val sharp = (x < 64) == sharpLeft
        if (sharp) (if (((x / 2) + 0) % 2 == 0) 0.7f else 0.2f) else 0.45f
    }

    @Test fun focusStackKeepsTheSharpPartOfEachFrame() = runBlocking {
        val a = texture(true); val b = texture(false)
        val st = FocusStack(a)
        assertTrue(st.add(b, 0.0))
        val m = st.merged()
        val rng = m.white - m.black[0]
        fun v(x: Int, y: Int) = ((m.data[y * 128 + x].toInt() and 0xFFFF) - m.black[0]) / rng
        // Both halves keep their contrast (|0.7 − 0.2| would be 0 if the flat frame won).
        assertTrue(abs(v(20, 30) - v(22, 30)) > 0.35f)
        assertTrue(abs(v(100, 30) - v(102, 30)) > 0.35f)
    }

    @Test fun boxBlurKeepsTheMean() {
        val v = FloatArray(100) { if (it == 55) 49f else 0f }
        val b = FocusStack.boxBlur(v, 10, 10, 3)
        assertEquals(1f, b[55], 1e-4f)
    }

    @Test fun compositePreviewBrightensWithAdd() = runBlocking {
        val a = raw(64, 64) { _, _ -> 0.2f }
        val st = MultiStack(a, "add")
        val (p1, w, h) = st.preview(4, 1f)
        val (p2, _, _) = st.preview(4, 2f)
        assertEquals(8, w); assertEquals(8, h)
        assertTrue((p2[0] and 0xFF) > (p1[0] and 0xFF))
    }

    @Test fun newModesAreListed() {
        assertTrue("lc" in Creative.IDS && "fs" in Creative.IDS)
        assertEquals("LC 1 s", Creative.short("lc", 3, 2, 0, 3, 2, 1_000_000_000L, 8))
    }
}
