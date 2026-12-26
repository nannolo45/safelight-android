package dev.spektracam

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable

/** 1.5.149: [ev] as the camera's exposure compensation: whole steps of [step] EV inside [lo]..[hi]. */
fun compSteps(ev: Float, step: Float, lo: Int, hi: Int): Int =
    if (step <= 0f || lo > hi) 0 else Math.round(ev / step).coerceIn(lo, hi)

/**
 * 1.5.149: whether the phone's JPEG can be the finished photo byte for byte (its orientation only a tag): the whole frame
 * is kept, and it isn't mirrored (galleries disagree about mirrored orientation tags). Otherwise it is turned and cut.
 */
fun phoneJpegAsIs(w: Int, h: Int, ratio: Float, mirror: Boolean): Boolean {
    if (mirror || w <= 0 || h <= 0) return false
    val r = Frames.cropRect(w, h, ratio)
    return r[2] == w && r[3] == h
}

/** The tile of the phone's own look where film looks show their canister: a phone's back with its lenses. */
class PhoneTileDrawable(private val typeColour: Int) : Drawable() {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun draw(cv: Canvas) {
        val b = bounds; val w = b.width().toFloat(); val h = b.height().toFloat()
        if (w <= 0 || h <= 0) return
        cv.save(); cv.translate(b.left.toFloat(), b.top.toFloat())
        p.color = 0xFF1A1312.toInt(); cv.drawRect(0f, 0f, w, h, p)
        val ph = h * 0.78f; val pw = ph * 0.52f
        val x = (w - pw) / 2f; val y = (h - ph) / 2f + h * 0.03f
        p.color = 0xFF4E626B.toInt(); cv.drawRoundRect(x, y, x + pw, y + ph, pw * 0.16f, pw * 0.16f, p)
        val m = pw * 0.12f; val iw = pw * 0.46f; val ih = ph * 0.42f
        p.color = 0xFF33424A.toInt(); cv.drawRoundRect(x + m, y + m, x + m + iw, y + m + ih, iw * 0.25f, iw * 0.25f, p)
        for (k in 0..1) {
            val cx = x + m + iw / 2f; val cy = y + m + ih * (0.29f + 0.42f * k); val r = iw * 0.3f
            p.color = 0xFF0E1214.toInt(); cv.drawCircle(cx, cy, r, p)
            p.color = 0xFF8FB7C9.toInt(); cv.drawCircle(cx, cy, r * 0.38f, p)
        }
        p.color = typeColour; cv.drawRect(0f, 0f, w, maxOf(3f, h * 0.05f), p)
        cv.restore()
    }
    override fun setAlpha(alpha: Int) { p.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { p.colorFilter = cf }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.OPAQUE
}

/**
 * 1.5.167 (Tom: only bleach bypass has to be off with Standard camera): graduated ND, bloom and mist on the phone's own
 * finished picture. That picture is display light with its highlights already squeezed under white, so the filters work
 * on an estimate of the scene's light: [expand] opens the highlights again (white counts as one stop over, as in
 * [Developer.highlights]), the filters act there with the film looks' own rules, and [compress] takes the result back.
 * Where a filter changes nothing the pixel stays as it was. FilmRenderer (uPhoneFx) does the same on the preview.
 */
object PhoneFilters {
    private const val KNEE = 0.6f
    private const val BEND = 6.25f

    /** Factor from display light to scene light for a pixel whose brightest channel is [m]. */
    fun expand(m: Float): Float { if (m <= KNEE) return 1f; val d = m - KNEE; return (m + BEND * d * d) / m }

    /** The way back: the factor for a pixel whose brightest channel is [m] in scene light. */
    fun compress(m: Float): Float = if (m <= KNEE) 1f else (KNEE + (kotlin.math.sqrt(1f + 4f * BEND * (m - KNEE)) - 1f) / (2f * BEND)) / m

    private const val ENC_N = 16384
    private val ENC = FloatArray(ENC_N + 1) { i -> val l = i / ENC_N.toFloat(); 255f * (if (l <= 0.0031308f) l * 12.92f else 1.055f * Math.pow(l.toDouble(), 1 / 2.4).toFloat() - 0.055f) }

    private fun scene(p: Int, out: FloatArray) {
        val d = Developer.DEC
        val r = d[(p shr 16) and 0xFF]; val g = d[(p shr 8) and 0xFF]; val b = d[p and 0xFF]
        val k = expand(maxOf(r, g, b))
        out[0] = r * k; out[1] = g * k; out[2] = b * k
    }

    /** One step of noise before rounding, so a soft fade over a plain sky doesn't show bands. */
    private fun dither(x: Int, y: Int): Float { var h = x * 374761393 + y * 668265263; h = (h xor (h ushr 13)) * 1274126177; return ((h xor (h ushr 16)) and 0xFFFF) / 65536f }

    /** Puts the filters into [px] (ARGB, sRGB-coded, [w]×[h], as the sensor lies; [rotation] = the sensor's, for the ND's line). */
    fun apply(px: IntArray, w: Int, h: Int, gnd: Gnd?, rotation: Int, diffuse: List<Diffuse>, response: Int = 0, responseAmt: Float = 1f) {
        val maps = diffuse.filter { it.on }.map { Diffuse.map(it, (w + 1) / 2, (h + 1) / 2, 2, w, h) { cx, cy, out -> scene(px[cy * 2 * w + cx * 2], out) } }
        val nd = gnd?.mapper(w, h, rotation)
        val resp = response > 0 && responseAmt > 0.001f
        if (maps.isEmpty() && nd == null && !resp) return
        java.util.stream.IntStream.range(0, h).parallel().forEach { y ->
            val c = FloatArray(3)
            for (x in 0 until w) {
                val i = y * w + x
                val k = nd?.invoke(x, y) ?: 1f
                if (maps.isEmpty() && k == 1f && !resp) continue
                scene(px[i], c)
                c[0] *= k; c[1] *= k; c[2] *= k
                if (maps.isNotEmpty()) DiffMap.apply(maps, x, y, c)
                if (resp) FilmResponse.apply(response, responseAmt, c)
                val s = compress(maxOf(c[0], c[1], c[2])) * ENC_N
                val n = dither(x, y)
                fun code(v: Float) = (ENC[(v * s + 0.5f).toInt().coerceIn(0, ENC_N)] + n).toInt().coerceIn(0, 255)
                px[i] = (px[i] and 0xFF000000.toInt()) or (code(c[0]) shl 16) or (code(c[1]) shl 8) or code(c[2])
            }
        }
    }

    /** The same on a bitmap, in its own colour space (the phone's JPEGs can be Display P3, which has sRGB's curve). */
    fun apply(bm: android.graphics.Bitmap, gnd: Gnd?, rotation: Int, diffuse: List<Diffuse>, response: Int = 0, responseAmt: Float = 1f): android.graphics.Bitmap {
        if (gnd == null && diffuse.none { it.on } && (response == 0 || responseAmt <= 0.001f)) return bm
        val w = bm.width; val h = bm.height
        // getPixels would convert to sRGB and cut the wider colours: the raw bytes (R, G, B, A) keep them.
        val buf = java.nio.ByteBuffer.allocateDirect(w * h * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val argb = if (bm.config == android.graphics.Bitmap.Config.ARGB_8888) bm else bm.copy(android.graphics.Bitmap.Config.ARGB_8888, true).also { bm.recycle() }
        argb.copyPixelsToBuffer(buf); buf.rewind()
        val px = IntArray(w * h)
        buf.asIntBuffer().get(px)
        swapRb(px); apply(px, w, h, gnd, rotation, diffuse, response, responseAmt); swapRb(px)
        buf.asIntBuffer().put(px); buf.rewind()
        val out = if (argb.isMutable) argb else android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888, false, argb.colorSpace ?: android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)).also { argb.recycle() }
        out.copyPixelsFromBuffer(buf)
        return out
    }

    private fun swapRb(px: IntArray) { for (i in px.indices) { val p = px[i]; px[i] = (p and 0xFF00FF00.toInt()) or ((p and 0xFF) shl 16) or ((p shr 16) and 0xFF) } }
}

/**
 * 1.5.167: Min shutter with the phone's own exposure: what the phone chose ([exp], [iso]) taken at [minNs] instead, with
 * the ISO making up for it; only at the top ISO the shutter stays slower. Null: the phone's choice is fast enough.
 */
fun minShutterSplit(exp: Long, iso: Int, minNs: Long, isoMax: Int, minExpNs: Long): Pair<Long, Int>? {
    val s = maxOf(minNs, minExpNs)
    if (minNs <= 0L || iso <= 0 || iso >= isoMax || exp <= s * 1.03) return null
    val p = exp.toDouble() * iso
    return if (p <= s.toDouble() * isoMax) s to Math.round(p / s).toInt() else (p / isoMax).toLong() to isoMax
}
