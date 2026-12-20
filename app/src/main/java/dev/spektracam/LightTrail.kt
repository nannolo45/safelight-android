package dev.spektracam

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/**
 * 1.5.35 (Tom: slow shutter + flash for a light trail; the phone's LED stays lit for the whole exposure, so one frame
 * can't do it): the room's long frame and the short flash frame are added up, as light adds on film. RAW samples are
 * added above black; the JPEGs are added in linear light.
 */
object LightTrail {
    /** [into] += [add] − black (row-contiguous Bayer samples, [w] wide), clipped at [white]. */
    fun addRaw(add: ShortArray, into: ShortArray, w: Int, black: FloatArray, white: Int) {
        val n = minOf(add.size, into.size)
        for (i in 0 until n) {
            val y = i / w; val x = i - y * w
            val bl = black[(y and 1) * 2 + (x and 1)]
            val a = (add[i].toInt() and 0xFFFF) - bl
            val v = (into[i].toInt() and 0xFFFF) + (if (a > 0f) a else 0f)
            into[i] = minOf(v, white.toFloat()).toInt().toShort()
        }
    }

    private val DEC = FloatArray(256) { Lut.srgbDecode(it / 255f) }
    private const val ENC_N = 4096
    private val ENC = IntArray(ENC_N + 1) { Math.round(Lut.srgbEncode(it / ENC_N.toFloat()) * 255f).coerceIn(0, 255) }

    /** The two JPEGs added in linear light, as one JPEG. */
    fun addJpeg(a: ByteArray, b: ByteArray): ByteArray {
        val opts = BitmapFactory.Options().apply { inMutable = true }
        val ba = BitmapFactory.decodeByteArray(a, 0, a.size) ?: return b
        val bb = BitmapFactory.decodeByteArray(b, 0, b.size, opts) ?: return b
        if (ba.width != bb.width || ba.height != bb.height) { ba.recycle(); return b }
        val w = bb.width
        val ra = IntArray(w); val rb = IntArray(w)
        for (y in 0 until bb.height) {
            ba.getPixels(ra, 0, w, 0, y, w, 1); bb.getPixels(rb, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val pa = ra[x]; val pb = rb[x]
                fun ch(s: Int): Int {
                    val v = DEC[(pa shr s) and 0xFF] + DEC[(pb shr s) and 0xFF]
                    return ENC[(v.coerceAtMost(1f) * ENC_N).toInt()]
                }
                rb[x] = (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
            }
            bb.setPixels(rb, 0, w, 0, y, w, 1)
        }
        ba.recycle()
        val out = java.io.ByteArrayOutputStream(b.size)
        bb.compress(Bitmap.CompressFormat.JPEG, 100, out)
        bb.recycle()
        return out.toByteArray()
    }
}
