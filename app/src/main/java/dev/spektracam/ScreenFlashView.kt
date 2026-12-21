package dev.spektracam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout

/**
 * The front camera's light: slightly warm white. [hole] leaves a circle of preview open, for Torch and the video light;
 * the Auto / On flash is solid white (1.5.142, Tom).
 */
internal class ScreenFlashView(c: Context, private val hole: Boolean) : View(c) {
    // 1.5.39: a white shape with a round hole (even-odd path), no offscreen layer or CLEAR blending.
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = WHITE; style = Paint.Style.FILL }
    private val path = Path()

    init { isClickable = !hole; setWillNotDraw(false) }

    override fun onDraw(cv: Canvas) {
        if (!hole) { cv.drawColor(WHITE); return }
        val w = width.toFloat(); val h = height.toFloat()
        val r = HOLE * minOf(w, h)
        path.reset(); path.fillType = Path.FillType.EVEN_ODD
        path.addRect(0f, 0f, w, h, Path.Direction.CW)
        path.addCircle(w / 2f, maxOf(h * 0.36f, r + w * 0.04f), r, Path.Direction.CW)
        cv.drawPath(path, paint)
    }

    companion object {
        const val WHITE = 0xFFFFF6EC.toInt()
        /** Radius of the preview circle, as a part of the width (0.30 until 1.5.141). */
        const val HOLE = 0.38f

        /** Lays [v] over all of [host], also over the padding [SystemBars] keeps for the camera cutout and navigation bar. */
        fun cover(host: ViewGroup, v: View) {
            host.clipToPadding = false
            host.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                setMargins(-host.paddingLeft, -host.paddingTop, -host.paddingRight, -host.paddingBottom)
            })
            v.bringToFront(); v.elevation = 1000f
        }
    }
}

/** Keeps the strip beside the camera cutout black, as it was before the window reached up there for the screen flash. */
internal class CutoutStrip(private val host: View) : Drawable() {
    private val paint = Paint().apply { color = Color.BLACK }
    override fun draw(cv: Canvas) { cv.drawRect(0f, 0f, host.width.toFloat(), host.paddingTop.toFloat(), paint) }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(cf: ColorFilter?) {}
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
