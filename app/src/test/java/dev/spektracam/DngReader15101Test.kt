package dev.spektracam

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 1.5.101: a DNG laid out like Android's DngCreator writes it reads back into the same RAW frame. */
class DngReader15101Test {

    private class Tag(val tag: Int, val type: Int, val count: Int, val bytes: ByteArray)

    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun shorts(vararg v: Int) = le(v.size * 2).apply { v.forEach { putShort(it.toShort()) } }.array()
    private fun longs(vararg v: Int) = le(v.size * 4).apply { v.forEach { putInt(it) } }.array()
    private fun rats(vararg v: Double, signed: Boolean = false) = le(v.size * 8).apply { v.forEach { putInt(Math.round(it * 10000).toInt()); putInt(10000) } }.array()

    private fun gainMapOps(rows: Int, cols: Int, value: (pos: Int, r: Int, c: Int) -> Float): ByteArray {
        val o = ByteArrayOutputStream()
        val be = { n: Int -> ByteBuffer.allocate(n).order(ByteOrder.BIG_ENDIAN) }
        o.write(be(4).putInt(4).array())
        for (pos in 0..3) {
            val params = be(76 + rows * cols * 4)
            params.putInt(pos / 2).putInt(pos % 2).putInt(H).putInt(W).putInt(0).putInt(1).putInt(2).putInt(2)
                .putInt(rows).putInt(cols).putDouble(1.0 / (rows - 1)).putDouble(1.0 / (cols - 1)).putDouble(0.0).putDouble(0.0).putInt(1)
            for (r in 0 until rows) for (c in 0 until cols) params.putFloat(value(pos, r, c))
            val p = params.array()
            o.write(be(16).putInt(9).putInt(0x01030000).putInt(1).putInt(p.size).array())
            o.write(p)
        }
        return o.toByteArray()
    }

    internal fun makeDng(samples: ShortArray): ByteArray {
        val tags = listOf(
            Tag(0x00FE, 4, 1, longs(0)),
            Tag(0x0100, 4, 1, longs(W)), Tag(0x0101, 4, 1, longs(H)),
            Tag(0x0102, 3, 1, shorts(16, 0)), Tag(0x0103, 3, 1, shorts(1, 0)), Tag(0x0106, 3, 1, shorts(32803, 0)),
            Tag(0x0111, 4, 1, longs(0)), // patched below
            Tag(0x0112, 3, 1, shorts(6, 0)),
            Tag(0x0117, 4, 1, longs(W * H * 2)),
            Tag(0x828D, 3, 2, shorts(2, 2)), Tag(0x828E, 1, 4, byteArrayOf(2, 1, 1, 0)),
            Tag(0x829A, 5, 1, rats(0.01)), Tag(0x8827, 3, 1, shorts(400, 0)),
            Tag(0xC61A, 5, 4, rats(64.0, 64.0, 64.0, 64.0)), Tag(0xC61D, 4, 1, longs(1023)),
            Tag(0xC621, 10, 9, rats(0.9, -0.3, -0.1, -0.4, 1.2, 0.2, -0.05, 0.2, 0.6)),
            Tag(0xC622, 10, 9, rats(1.1, -0.4, -0.2, -0.3, 1.3, 0.1, -0.1, 0.3, 0.8)),
            Tag(0xC628, 5, 3, rats(0.5, 1.0, 0.625)),
            Tag(0xC65A, 3, 1, shorts(17, 0)), Tag(0xC65B, 3, 1, shorts(21, 0)),
            Tag(0xC714, 10, 9, rats(0.7, 0.2, 0.1, 0.3, 0.8, -0.1, 0.0, -0.1, 0.9)),
            Tag(0xC715, 10, 9, rats(0.72, 0.18, 0.1, 0.28, 0.82, -0.1, 0.0, -0.12, 0.92)),
            Tag(0xC741, 7, 0, gainMapOps(3, 4) { pos, r, c -> 1f + pos * 0.1f + r * 0.01f + c * 0.001f }),
        ).sortedBy { it.tag }
        val ifdAt = 8
        val ifdSize = 2 + tags.size * 12 + 4
        var extra = ifdAt + ifdSize
        val out = le(extra + tags.sumOf { if (it.bytes.size > 4) it.bytes.size + 1 else 0 } + samples.size * 2 + 16)
        out.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(ifdAt)
        out.position(ifdAt); out.putShort(tags.size.toShort())
        val stripPos = ByteArray(0)
        var stripEntry = -1
        val blobs = ArrayList<Pair<Int, ByteArray>>()
        for ((i, t) in tags.withIndex()) {
            val e = ifdAt + 2 + i * 12
            val count = if (t.tag == 0xC741) t.bytes.size else t.count
            out.putShort(e, t.tag.toShort()).putShort(e + 2, t.type.toShort()).putInt(e + 4, count)
            if (t.bytes.size <= 4) { for (b in t.bytes.indices) out.put(e + 8 + b, t.bytes[b]) }
            else { out.putInt(e + 8, extra); blobs += extra to t.bytes; extra += t.bytes.size + (t.bytes.size and 1) }
            if (t.tag == 0x0111) stripEntry = e
        }
        for ((at, b) in blobs) { out.position(at); out.put(b) }
        out.putInt(stripEntry + 8, extra)
        out.position(extra)
        out.asShortBuffer().put(samples)
        assertTrue(stripPos.isEmpty())
        return out.array().copyOf(extra + samples.size * 2)
    }

    @Test fun readsDngCreatorLayout() {
        val samples = ShortArray(W * H) { (64 + (it * 7) % 900).toShort() }
        val dng = DngReader.read(makeDng(samples))
        val f = dng.frame
        assertEquals(W, f.w); assertEquals(H, f.h)
        assertArrayEquals(samples, f.data)
        assertArrayEquals(intArrayOf(2, 1, 1, 0), f.cfaColor)
        assertArrayEquals(floatArrayOf(64f, 64f, 64f, 64f), f.black, 1e-3f)
        assertEquals(1023f, f.white, 0f)
        // Gains: green-normalised inverse of the neutral, per CFA position (B, G, G, R).
        assertArrayEquals(floatArrayOf(1.6f, 1f, 1f, 2f), f.gains, 1e-3f)
        // Forward-matrix colour: rows sum to 1 (neutral stays neutral).
        for (r in 0..2) assertEquals(1f, f.ccm[r * 3] + f.ccm[r * 3 + 1] + f.ccm[r * 3 + 2], 1e-3f)
        val sh = assertNotNull(f.shading).let { f.shading!! }
        assertEquals(3, sh.rows); assertEquals(4, sh.cols)
        assertEquals(1.3f, sh.at(3, 0f, 0f), 1e-4f)
        assertEquals(1f + 0.1f + 0.02f + 0.003f, sh.at(1, 1f, 1f), 1e-4f)
        assertEquals(90, dng.rotation); assertEquals(false, dng.mirror)
        assertEquals(400, dng.iso)
        assertEquals(10_000_000L, dng.exposureNs)
    }

    @Test fun refusesWhatItCannotRead() {
        try { DngReader.read(ByteArray(64)); fail() } catch (e: DngReader.Unsupported) {}
        val jpegLike = ByteArray(64).also { it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte() }
        try { DngReader.read(jpegLike); fail() } catch (e: DngReader.Unsupported) {}
    }

    companion object { const val W = 64; const val H = 48 }
}
