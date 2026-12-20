package dev.spektracam

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * 1.5.12: Safelight's DNGs opened in darktable with a yellow-green cast (Tom, 9 Dec). The colour data comes from
 * Android's DngCreator, which copies AsShotNeutral (the white point raw editors balance to) from the HAL's
 * SENSOR_NEUTRAL_COLOR_POINT. Since 1.4.2 Safelight runs its own white balance with the phone's AWB off, so the HAL's
 * point is no longer the light Safelight balanced for. This stream rewrites AsShotNeutral to our own white balance
 * (the light's full neutral, without the warmth the "Natural" setting keeps on purpose).
 *
 * DngCreator writes the header and IFDs before the image data, so only the first [HEAD] bytes are held back, patched
 * and then passed on; anything unexpected is passed through untouched.
 */
class DngNeutralStream(private val out: OutputStream, private val neutral: FloatArray?, private val white: Float? = null) : OutputStream() {
    private var head: java.io.ByteArrayOutputStream? = java.io.ByteArrayOutputStream(HEAD)

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
    override fun write(b: ByteArray, off: Int, len: Int) {
        val h = head
        if (h == null) { out.write(b, off, len); return }
        val take = minOf(len, HEAD - h.size())
        h.write(b, off, take)
        if (h.size() >= HEAD) flushHead()
        if (len > take) out.write(b, off + take, len - take)
    }
    private fun flushHead() {
        val h = head ?: return
        head = null
        val bytes = h.toByteArray()
        if (neutral != null) try { if (!DngPatch.setAsShotNeutral(bytes, neutral)) android.util.Log.w("DngPatch", "AsShotNeutral not found; left as is") } catch (e: Exception) { android.util.Log.w("DngPatch", "left as is", e) }
        if (white != null) try { if (!DngPatch.setWhiteLevel(bytes, white.roundToInt())) android.util.Log.w("DngPatch", "WhiteLevel not found; left as is") } catch (e: Exception) { android.util.Log.w("DngPatch", "left as is", e) }
        out.write(bytes)
    }
    override fun flush() { out.flush() }
    override fun close() { flushHead(); out.flush() }

    companion object { const val HEAD = 1 shl 20 }
}

object DngPatch {
    const val AS_SHOT_NEUTRAL = 0xC628
    private const val RATIONAL = 5

    /** Rewrites IFD0's AsShotNeutral in place (RATIONAL × 3, stored out of line). Returns false if not found/reachable. */
    fun setAsShotNeutral(b: ByteArray, neutral: FloatArray): Boolean {
        if (b.size < 8) return false
        val order = when { b[0] == 'I'.code.toByte() && b[1] == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
            b[0] == 'M'.code.toByte() && b[1] == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN; else -> return false }
        val bb = ByteBuffer.wrap(b).order(order)
        if ((bb.getShort(2).toInt() and 0xFFFF) != 42) return false
        val ifd = bb.getInt(4)
        if (ifd < 8 || ifd + 2 > b.size) return false
        val n = bb.getShort(ifd).toInt() and 0xFFFF
        for (i in 0 until n) {
            val e = ifd + 2 + i * 12
            if (e + 12 > b.size) return false
            val tag = bb.getShort(e).toInt() and 0xFFFF
            if (tag != AS_SHOT_NEUTRAL) continue
            val type = bb.getShort(e + 2).toInt() and 0xFFFF
            val count = bb.getInt(e + 4)
            if (type != RATIONAL || count != 3) return false
            val at = bb.getInt(e + 8)
            if (at < 8 || at + 24 > b.size) return false
            for (c in 0..2) {
                bb.putInt(at + c * 8, Math.round(neutral[c].coerceIn(0.01f, 100f) * DEN).toInt())
                bb.putInt(at + c * 8 + 4, DEN)
            }
            return true
        }
        return false
    }
    private const val DEN = 1_000_000

    const val WHITE_LEVEL = 0xC61D
    private const val SUB_IFDS = 0x014A

    /**
     * 1.5.45 (HDR bracket): rewrites WhiteLevel (SHORT or LONG, any count) in IFD0 or its first SubIFD, so a merge with
     * headroom over the sensor's white isn't clipped by raw editors. Returns false if not found/reachable.
     */
    fun setWhiteLevel(b: ByteArray, white: Int): Boolean {
        if (b.size < 8) return false
        val order = when { b[0] == 'I'.code.toByte() && b[1] == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
            b[0] == 'M'.code.toByte() && b[1] == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN; else -> return false }
        val bb = ByteBuffer.wrap(b).order(order)
        if ((bb.getShort(2).toInt() and 0xFFFF) != 42) return false
        fun patchIfd(ifd: Int): Int? {   // true → patched; else the first SubIFD offset (or null)
            if (ifd < 8 || ifd + 2 > b.size) return null
            val n = bb.getShort(ifd).toInt() and 0xFFFF
            var sub: Int? = null
            for (i in 0 until n) {
                val e = ifd + 2 + i * 12
                if (e + 12 > b.size) return null
                val tag = bb.getShort(e).toInt() and 0xFFFF
                val type = bb.getShort(e + 2).toInt() and 0xFFFF
                val count = bb.getInt(e + 4)
                if (tag == SUB_IFDS && count >= 1) sub = if (count == 1) bb.getInt(e + 8) else bb.getInt(bb.getInt(e + 8))
                if (tag != WHITE_LEVEL) continue
                val size = when (type) { 3 -> 2; 4 -> 4; else -> return null }
                if (count < 1 || count > 4) return null
                val at = if (count * size <= 4) e + 8 else bb.getInt(e + 8)
                if (at < 8 || at + count * size > b.size) return null
                if (size == 2 && white > 65535) return null
                for (k in 0 until count) if (size == 2) bb.putShort(at + k * 2, white.toShort()) else bb.putInt(at + k * 4, white)
                return -1
            }
            return sub
        }
        val r = patchIfd(bb.getInt(4)) ?: return false
        if (r == -1) return true
        return patchIfd(r) == -1
    }
}
