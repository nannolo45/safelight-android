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
