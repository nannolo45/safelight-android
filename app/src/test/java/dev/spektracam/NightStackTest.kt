package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.sin
import kotlin.math.sqrt

/** Night mode (1.1): alignment and robust merging of a handheld burst. */
class NightStackTest {
    private val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    private val black = 64f
    private val white = 1023f

    /** Scene brightness 0..1 at world position (x, y): smooth texture plus hard edges. */
    private fun scene(x: Int, y: Int): Float {
        val t = 0.3f + 0.12f * sin(x * 0.13f) * sin(y * 0.09f) + 0.08f * sin((x + 2 * y) * 0.05f)
        val edge = if (((x / 23) + (y / 17)) % 2 == 0) 0.15f else 0f
        return t + edge
    }

    /** A RAW frame showing the scene moved by (ox, oy) pixels, with Gaussian noise of [sigma] (0..1 units). */
    private fun raw(w: Int, h: Int, ox: Int, oy: Int, sigma: Float, seed: Long, extra: (Int, Int) -> Float? = { _, _ -> null }): RawFrame {
        val rnd = Random(seed)
        val data = ShortArray(w * h) { i ->
            val x = i % w; val y = i / w
            val v = (extra(x, y) ?: scene(x + ox, y + oy)) + sigma * rnd.nextGaussian().toFloat()
            Math.round(black + v.coerceIn(0f, 1f) * (white - black)).toShort()
        }
        return RawFrame(w, h, data, RawFrame.cfaColors(0), FloatArray(4) { black }, white, floatArrayOf(1f, 1f, 1f, 1f), identity, null)
            .also { it.noiseS = 0f; it.noiseO = sigma * sigma } // 1.5.121: the model matches the noise added (the frequency merge relies on it)
    }

    /** RMS error (0..1 units) of a RAW frame against the unmoved scene, away from the borders. */
    private fun rms(f: RawFrame, margin: Int = 24): Float {
        var acc = 0.0; var n = 0
        val range = f.white - f.black[0]
        for (y in margin until f.h - margin) for (x in margin until f.w - margin) {
            val v = ((f.data[y * f.w + x].toInt() and 0xFFFF) - f.black[0]) / range
            val d = v - scene(x, y)
            acc += d * d; n++
        }
        return sqrt(acc / n).toFloat()
    }

    @Test fun globalShiftIsFound() {
        val rnd = Random(3)
        val w = 160; val h = 120
        val base = FloatArray((w + 20) * (h + 20)) { rnd.nextFloat() }
        fun grid(ox: Int, oy: Int) = NightAlign.Grid(w, h, FloatArray(w * h) { i -> base[(i / w + 10 + oy) * (w + 20) + i % w + 10 + ox] })
        val ref = NightAlign.pyramid(grid(0, 0))
        val cur = NightAlign.pyramid(grid(5, -3))
        // cur(x + s) = ref(x)  ⇒  s = −(5, −3)
        assertArrayEquals(intArrayOf(-5, 3), NightAlign.global(ref, cur))
    }

    @Test fun mergingShiftedFramesLowersNoise() = runBlocking {
        val w = 256; val h = 192; val sigma = 0.04f
        val ref = raw(w, h, 0, 0, sigma, 1)
        val stack = BayerStack(ref)
        val moves = listOf(4 to -2, -6 to 2, 2 to 6, -4 to -4, 8 to 0, 0 to -8, 6 to 4)
        moves.forEachIndexed { k, (ox, oy) ->
            val plan = stack.add(raw(w, h, ox, oy, sigma, 10L + k))!!
            assertEquals("global x for move $ox", -ox / 2, plan.globalX)
            assertEquals("global y for move $oy", -oy / 2, plan.globalY)
            assertTrue("frame ${k + 2} mostly used (${plan.meanWeight})", plan.meanWeight > 0.85f)
        }
        val merged = stack.merged()
        val single = rms(ref)
        val after = rms(merged)
        assertEquals(8, stack.frames)
        assertTrue("noise $single → $after", after < single / 2.2f)
        assertTrue(stack.effectiveFrames() > 6.5f)
        // Noise model follows the averaging; levels carry the extra precision.
        assertEquals(ref.noiseS / stack.effectiveFrames(), merged.noiseS, 1e-7f)
        assertEquals(white * 16, merged.white, 0f)
        assertEquals(black * 16, merged.black[0], 0f)
        // The DNG samples stay on the camera's own scale.
        val dng = stack.dngSamples()
        val i = 100 * w + 120
        assertEquals((merged.data[i].toInt() and 0xFFFF) / 16f, (dng[i].toInt() and 0xFFFF).toFloat(), 1f)
    }

    @Test fun somethingThatMovedComesFromTheReferenceOnly() = runBlocking {
        val w = 256; val h = 192; val sigma = 0.01f
        // A bright square walks across the frame: in the reference it sits at x 40..80.
        fun square(at: Int) = { x: Int, y: Int -> if (x in at until at + 40 && y in 70 until 110) 0.95f else null }
        val ref = raw(w, h, 0, 0, sigma, 1, square(40))
        val stack = BayerStack(ref)
        for (k in 1..5) stack.add(raw(w, h, 0, 0, sigma, 20L + k, square(40 + 30 * k)))
        val merged = stack.merged()
        val range = merged.white - merged.black[0]
        fun at(x: Int, y: Int) = ((merged.data[y * w + x].toInt() and 0xFFFF) - merged.black[0]) / range
        // Where only the reference had the square, it stays fully bright (no fading ghost).
        assertEquals(0.95f, at(60, 90), 0.03f)
        // Where later frames had the square but the reference didn't: background, no ghost.
        assertEquals(scene(150, 90), at(150, 90), 0.04f)
        assertEquals(scene(200, 90), at(200, 90), 0.04f)
    }

    @Test fun framesOfAnotherSizeAreSkipped() = runBlocking {
        val stack = BayerStack(raw(64, 48, 0, 0, 0.01f, 1))
        assertNull(stack.add(raw(48, 64, 0, 0, 0.01f, 2)))
        assertEquals(1, stack.frames)
    }

    @Test fun precisionScale() {
        assertEquals(16, BayerStack.scaleFor(1023f))
        assertEquals(16, BayerStack.scaleFor(4095f))
        assertEquals(4, BayerStack.scaleFor(16383f))
        assertEquals(1, BayerStack.scaleFor(65535f))
    }

    @Test fun jpegFramesMergeToo() = runBlocking {
        val w = 200; val h = 150; val sigma = 12.0
        fun frame(ox: Int, oy: Int, seed: Long): IntArray {
            val rnd = Random(seed)
            return IntArray(w * h) { i ->
                val x = i % w; val y = i / w
                val v = (scene(x + ox, y + oy) * 255 + sigma * rnd.nextGaussian()).toInt().coerceIn(0, 255)
                (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        fun err(px: IntArray): Double {
            var acc = 0.0; var n = 0
            for (y in 20 until h - 20) for (x in 20 until w - 20) {
                val d = (px[y * w + x] and 0xFF) - scene(x, y) * 255.0
                acc += d * d; n++
            }
            return sqrt(acc / n)
        }
        val ref = frame(0, 0, 1)
        val stack = RgbStack(ref, w, h)
        listOf(2 to 2, -4 to 0, 0 to -6, 6 to -2, -2 to 4, 4 to 4).forEachIndexed { k, (ox, oy) -> stack.add(frame(ox, oy, 30L + k), w, h) }
        val out = stack.merged()
        assertEquals(7, stack.frames)
        assertTrue("jpeg noise ${err(ref)} → ${err(out)}", err(out) < err(ref) / 2.0)
        assertEquals(0xFF, out[0] ushr 24)
    }

    @Test fun weightRamp() {
        assertEquals(1f, NightAlign.weightFor(0f), 0f)
        assertEquals(1f, NightAlign.weightFor(NightAlign.K_FULL), 0f)
        assertEquals(0.5f, NightAlign.weightFor((NightAlign.K_FULL + NightAlign.K_ZERO) / 2), 1e-6f)
        assertEquals(0f, NightAlign.weightFor(9f), 0f)
    }

    @Test fun sharpeningFadesWithIso() {
        assertEquals(1f, Sharpen.isoScale(100f), 0f)
        assertEquals(1f, Sharpen.isoScale(400f), 0f)
        assertEquals(0.625f, Sharpen.isoScale(400f * 2.828427f), 1e-3f)
        assertEquals(0.25f, Sharpen.isoScale(3200f), 1e-6f)
        assertEquals(0.25f, Sharpen.isoScale(6400f), 0f)
    }

    @Test fun nightSettings() {
        assertEquals(listOf(4, 6, 8, 12), Store.NIGHT_FRAMES)
        assertTrue(Store.DRIVES.contains("night"))
    }
}
