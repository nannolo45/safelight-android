package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 1.5.12: DNG AsShotNeutral = our own white balance (darktable showed the HAL's stale point as a yellow-green cast). */
class DngNeutral1512Test {
    private fun tiff(order: ByteOrder): ByteArray {
        val b = ByteBuffer.allocate(200).order(order)
        b.put(if (order == ByteOrder.LITTLE_ENDIAN) "II".toByteArray() else "MM".toByteArray())
        b.putShort(42); b.putInt(8)
        b.position(8); b.putShort(2)
        b.putShort(0x0100.toShort()); b.putShort(4); b.putInt(1); b.putInt(4000)          // ImageWidth
        b.putShort(DngPatch.AS_SHOT_NEUTRAL.toShort()); b.putShort(5); b.putInt(3); b.putInt(100)
        b.putInt(0)
        b.position(100); repeat(3) { b.putInt(1); b.putInt(1) }
        return b.array()
    }

    private fun read(b: ByteArray, order: ByteOrder): FloatArray {
        val bb = ByteBuffer.wrap(b).order(order)
        return FloatArray(3) { bb.getInt(100 + it * 8).toFloat() / bb.getInt(104 + it * 8) }
    }

    @Test fun patchesBothByteOrders() {
        for (o in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            val t = tiff(o)
            assertTrue(DngPatch.setAsShotNeutral(t, floatArrayOf(0.45f, 1f, 0.8f)))
            val n = read(t, o)
            assertEquals(0.45f, n[0], 1e-5f); assertEquals(1f, n[1], 1e-5f); assertEquals(0.8f, n[2], 1e-5f)
        }
    }

    @Test fun streamPatchesTheHeadAndPassesTheRest() {
        val t = tiff(ByteOrder.BIG_ENDIAN)
        val body = ByteArray(3 shl 20) { (it % 251).toByte() }
        val sink = java.io.ByteArrayOutputStream()
        DngNeutralStream(sink, floatArrayOf(0.5f, 1f, 0.6f)).use { it.write(t); it.write(body, 0, 1000); it.write(body, 1000, body.size - 1000) }
        val all = sink.toByteArray()
        assertEquals(t.size + body.size, all.size)
        assertEquals(0.5f, read(all, ByteOrder.BIG_ENDIAN)[0], 1e-5f)
        assertEquals(body[body.size - 1], all[all.size - 1])
    }

}
