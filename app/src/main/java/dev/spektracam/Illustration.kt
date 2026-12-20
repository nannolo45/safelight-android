package dev.spektracam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader

/**
 * 1.5.52 (Tom: settings previews shouldn't use real photos): a clean drawn scene for previews in Settings.
 * Sky, sun, two ranges of hills, a lake, a red boat, greenery and a six-step grey wedge, so colour, contrast
 * and the film finish all show.
 */
object Illustration {
    fun scene(w: Int, h: Int): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        fun x(f: Float) = f * w
        fun y(f: Float) = f * h
        val horizon = y(0.58f)
        p.shader = LinearGradient(0f, 0f, 0f, horizon, intArrayOf(0xFF3B5F9C.toInt(), 0xFFE3956A.toInt(), 0xFFF7C47B.toInt()), floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, x(1f), horizon, p); p.shader = null
        p.color = 0xFFFFE6AD.toInt(); c.drawCircle(x(0.68f), y(0.44f), y(0.07f), p)
        fun poly(color: Int, vararg pts: Float) {
            val path = Path(); path.moveTo(x(pts[0]), y(pts[1]))
            var i = 2; while (i < pts.size) { path.lineTo(x(pts[i]), y(pts[i + 1])); i += 2 }
            path.close(); p.color = color; c.drawPath(path, p)
        }
        poly(0xFF6E5878.toInt(), 0f, 0.5f, 0.18f, 0.36f, 0.37f, 0.47f, 0.62f, 0.3f, 0.83f, 0.45f, 1f, 0.4f, 1f, 0.6f, 0f, 0.6f)
        poly(0xFF3E4C3C.toInt(), 0f, 0.57f, 0.3f, 0.49f, 0.55f, 0.56f, 0.8f, 0.5f, 1f, 0.55f, 1f, 0.62f, 0f, 0.62f)
        p.shader = LinearGradient(0f, y(0.6f), 0f, y(0.78f), 0xFFD9A27C.toInt(), 0xFF2A3552.toInt(), Shader.TileMode.CLAMP)
        c.drawRect(0f, y(0.6f), x(1f), y(0.8f), p); p.shader = null
        poly(0xFFC63B2C.toInt(), 0.2f, 0.7f, 0.38f, 0.7f, 0.35f, 0.74f, 0.23f, 0.74f)
        poly(0xFFF2E6D6.toInt(), 0.29f, 0.7f, 0.29f, 0.62f, 0.34f, 0.69f)
        poly(0xFF30401F.toInt(), 0f, 0.8f, 0.5f, 0.76f, 1f, 0.8f, 1f, 0.88f, 0f, 0.88f)
        p.color = 0xFF2C4A2A.toInt(); c.drawCircle(x(0.86f), y(0.5f), y(0.09f), p)
        p.color = 0xFF3C5E32.toInt(); c.drawCircle(x(0.91f), y(0.55f), y(0.065f), p)
        // Grey wedge along the bottom: black to white in six steps.
        val steps = 6; val top = y(0.88f)
        for (i in 0 until steps) { val v = (i * 255 / (steps - 1)); p.color = (0xFF shl 24) or (v shl 16) or (v shl 8) or v; c.drawRect(x(i / steps.toFloat()), top, x((i + 1) / steps.toFloat()), y(1f), p) }
        return b
    }

    /** [steps] flat grey steps from black to white, side by side ([w] by [h]). */
    fun ramp(w: Int, steps: Int, h: Int): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b); val p = Paint()
        for (i in 0 until steps) { val v = i * 255 / (steps - 1); p.color = (0xFF shl 24) or (v shl 16) or (v shl 8) or v; c.drawRect(i * w / steps.toFloat(), 0f, (i + 1) * w / steps.toFloat(), h.toFloat(), p) }
        return b
    }
}
