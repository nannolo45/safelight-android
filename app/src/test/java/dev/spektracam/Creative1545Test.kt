package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class Creative1545Test {
    private val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    private fun raw(w: Int, h: Int, v: (Int, Int) -> Int): RawFrame =
        RawFrame(w, h, ShortArray(w * h) { v(it % w, it / w).coerceIn(0, 1023).toShort() }, RawFrame.cfaColors(0), FloatArray(4) { 64f }, 1023f, floatArrayOf(1f, 1f, 1f, 1f), identity, null)

    /** A scene with structure (so alignment has something to hold on to): brightness 0..1 of white above black. */
    private fun scene(x: Int, y: Int) = 0.1f + 0.35f * (((x / 8) + (y / 8)) % 2) + 0.2f * (x % 32) / 32f + if (x in 60..90 && y in 20..40) 2.5f else 0f

    @Test fun ndKeepsTheLightAndLowersIso() {
        val f = Creative.ndFrames(4, 2_000_000L, 400, 100, 1_000_000_000L)
        assertEquals(16, f.size)
        val (e, i) = f[0]
        assertEquals(8_000_000L, e)          // 1/500 at ISO 400 → 1/125 at ISO 100
        assertEquals(100, i)
        // Already slower than a stream frame: unchanged.
        assertEquals(50_000_000L to 800, Creative.ndFrames(1, 50_000_000L, 800, 100, 1_000_000_000L)[0])
        // Never longer than one stream frame.
        assertTrue(Creative.ndFrames(2, 20_000_000L, 3200, 100, 1_000_000_000L)[0].first <= Creative.ND_FRAME_NS)
    }

    @Test fun hdrFramesSpreadAroundTheReference() {
        val f = Creative.hdrFrames(3, 2, 10_000_000L, 200, 100, 6400, 10_000L, 1_000_000_000L)
        assertEquals(10_000_000L to 200, f[0])
        assertEquals(2_500_000L, f[1].first)
        assertEquals(40_000_000L, f[2].first)
        val five = Creative.hdrEvs(5, 2)
        assertEquals(listOf(0f, -1f, 1f, -2f, 2f), five.toList())
        // Past the longest frame the ISO goes up instead.
        val long = Creative.hdrFrames(3, 2, 400_000_000L, 100, 100, 6400, 10_000L, 1_000_000_000L)[2]
        assertEquals(Creative.HDR_MAX_NS, long.first)
        assertEquals(320, long.second)
    }

    @Test fun multiAddAveragesLightenKeepsBrighter() = runBlocking {
        val a = raw(64, 64) { x, _ -> if (x < 32) 564 else 64 }
        val b = raw(64, 64) { x, _ -> if (x < 32) 64 else 364 }
        val add = MultiStack(a, "add"); add.add(b, 0.0)
        val m = add.merged()
        val k = m.white / 1023f
        assertEquals((64 + 250) * k, (m.data[0].toInt() and 0xFFFF).toFloat(), 2f * k)
        assertEquals((64 + 150) * k, (m.data[40].toInt() and 0xFFFF).toFloat(), 2f * k)
        val li = MultiStack(a, "lighten"); li.add(b, 0.0)
        val l = li.merged()
        val kl = l.white / 1023f
        assertEquals(564 * kl, (l.data[0].toInt() and 0xFFFF).toFloat(), 2f * kl)
        assertEquals(364 * kl, (l.data[40].toInt() and 0xFFFF).toFloat(), 2f * kl)
        val dk = MultiStack(a, "darken"); dk.add(b, 0.0)
        val d = dk.merged()
        assertEquals(64f * d.white / 1023f, (d.data[0].toInt() and 0xFFFF).toFloat(), 2f * d.white / 1023f)
    }

    @Test fun hdrRecoversClippedHighlightsFromTheDarkFrame() = runBlocking {
        val w = 128; val h = 64
        val range = 1023f - 64f
        fun at(g: Float) = raw(w, h) { x, y -> (64 + scene(x, y) * g * range).toInt() }
        val ref = at(1f)
        val st = HdrStack(ref, 100.0)
        assertTrue(st.add(at(0.25f), 25.0))
        assertTrue(st.add(at(4f), 400.0))
        val m = st.merged()
        assertEquals(4f, st.dngWhite!!.let { (it - 64f) / range }, 0.01f)
        val rng = m.white - m.black[0]
        // The lamp (2.6 × white at the reference) comes from the −2 EV frame: about 2.6 / 4 of the new white.
        val lamp = ((m.data[30 * w + 76].toInt() and 0xFFFF) - m.black[0]) / rng
        assertEquals(scene(76, 30) / 4f, lamp, 0.03f)
        // Mid-tones stay where the reference had them (÷ headroom).
        val mid = ((m.data[10 * w + 10].toInt() and 0xFFFF) - m.black[0]) / rng
        assertEquals(scene(10, 10) / 4f, mid, 0.02f)
    }

    @Test fun motionStackAveragesFrames() = runBlocking {
        val a = raw(128, 64) { x, y -> (64 + scene(x, y).coerceAtMost(1f) * 500).toInt() }
        val st = MotionStack(a)
        repeat(3) { assertTrue(st.add(a, 0.0)) }
        assertEquals(4, st.frames)
        assertEquals(4f, st.effectiveFrames(), 0.01f)
        val m = st.merged()
        assertEquals((a.data[100].toInt() and 0xFFFF) * m.white / 1023f, (m.data[100].toInt() and 0xFFFF).toFloat(), m.white / 1023f)
    }

    @Test fun whiteLevelIsPatchedInline() {
        // Minimal little-endian TIFF: IFD0 at 8 with one WhiteLevel LONG entry.
        val b = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        b.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
        b.putShort(1).putShort(0xC61D.toShort()).putShort(4).putInt(1).putInt(1023).putInt(0)
        val bytes = b.array()
        assertTrue(DngPatch.setWhiteLevel(bytes, 4000))
        assertEquals(4000, ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(8 + 2 + 8))
    }

    @Test fun creativeMenuIsAnAssignableAction() {
        assertTrue(Controls.isAction("creative"))
        assertTrue(Controls.isMenu("creative"))
        assertTrue(Boxes.isItem("creative"))
        assertTrue(QuickMenu.isTile("creative"))
    }
}
