package dev.spektracam

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View

/**
 * 1.5.213: the picture in the gallery's viewer. Pinch or double-tap to zoom, drag to move; unzoomed, a swipe goes to the
 * next shot (sideways) or the next look (up and down). With [other] set, both pictures lie on top of each other, cut by
 * a line that can be dragged, and zoom together.
 */
@SuppressLint("ViewConstructor")
class GalleryPhotoView(c: Context) : View(c) {
    enum class Way { NEXT, PREVIOUS, UP, DOWN }
    var onSwipe: (Way) -> Unit = {}
    var onTap: () -> Unit = {}
    /** Zoomed in far enough that a finer picture is worth loading. */
    var onZoom: () -> Unit = {}
    /** Videos don't zoom; their moving picture lies above this view and follows [dragX]. */
    var zoomable = true
    var onMoved: () -> Unit = {}
    var bitmap: Bitmap? = null; private set
    var other: Bitmap? = null
        set(v) { field = v; splitAt = 0.5f; invalidate() }
    private var leftName = ""; private var rightName = ""
    private var splitAt = 0.5f

    /** Room taken by the bars above and below; the unzoomed picture stays between them. */
    private var padTop = 0f; private var padBottom = 0f
    private var zoom = 1f
    /** The point of the picture (0 … 1) in the middle of the view. */
    private var cx = 0.5f; private var cy = 0.5f
    var dragX = 0f; private set
    private var dragY = 0f
    private var anim: ValueAnimator? = null
    private val rect = RectF()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); strokeWidth = Ui.dp(c, 2f).toFloat() }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); textSize = Ui.dp(c, 13f).toFloat(); typeface = Fonts.sansSemi }
    private val tag = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC151515.toInt() }
    private val arrow = Path()

    val zoomed get() = zoom > 1.01f

    fun insets(top: Int, bottom: Int) { if (padTop == top.toFloat() && padBottom == bottom.toFloat()) return; padTop = top.toFloat(); padBottom = bottom.toFloat(); invalidate(); onMoved() }

    /** A new picture. [from]: the swipe it comes in with; null = in place. [keep]: the same one, finer, or another look: the zoom stays. */
    fun show(b: Bitmap?, from: Way? = null, keep: Boolean = false) {
        bitmap = b
        if (!keep) { zoom = 1f; cx = 0.5f; cy = 0.5f }
        anim?.cancel()
        when (from) {
            Way.NEXT -> slide(width.toFloat(), 0f); Way.PREVIOUS -> slide(-width.toFloat(), 0f)
            Way.UP -> slide(0f, height * 0.25f); Way.DOWN -> slide(0f, -height * 0.25f)
            null -> { if (!dragging) { dragX = 0f; dragY = 0f } }
        }
        clamp(); invalidate(); onMoved()
    }

    fun names(left: String, right: String) { leftName = left; rightName = right; invalidate() }

    private fun slide(x: Float, y: Float) {
        dragX = x; dragY = y
        anim = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 180; interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { dragX = x * (it.animatedValue as Float); dragY = y * (it.animatedValue as Float); invalidate(); onMoved() }
            start()
        }
    }

    /** Where the picture lies now, drag included. */
    fun place(w: Int, h: Int): RectF {
        val room = height - padTop - padBottom
        val fit = minOf(width / w.toFloat(), room / h)
        val s = fit * zoom
        // Zoomed in, the picture may also lie behind the bars.
        val mx = width / 2f; val my = padTop + room / 2f
        val l = mx - w * s * cx + dragX; val t = my - h * s * cy + dragY
        return RectF(l, t, l + w * s, t + h * s)
    }

    /** How many picture pixels of the shown bitmap a screen pixel covers: under 1 it looks soft. */
    fun sharpness(): Float = bitmap?.let { place(it.width, it.height).width() }?.let { bitmap!!.width / it } ?: 1f

    override fun onDraw(cv: Canvas) {
        val b = bitmap ?: return
        rect.set(place(b.width, b.height))
        cv.drawBitmap(b, null, rect, paint)
        val o = other ?: return
        val x = splitX()
        cv.save(); cv.clipRect(x, 0f, width.toFloat(), height.toFloat())
        cv.drawColor(Ui.INK); cv.drawBitmap(o, null, place(o.width, o.height), paint); cv.restore()
        cv.drawLine(x, maxOf(rect.top, 0f), x, minOf(rect.bottom, height.toFloat()), line)
        val r = Ui.dp(context, 18f).toFloat(); val y = knobY()
        cv.drawCircle(x, y, r, line)
        val k = r * 0.36f
        arrow.reset()
        for (d in listOf(-1f, 1f)) { arrow.moveTo(x + d * k * 1.7f, y); arrow.lineTo(x + d * k * 0.6f, y - k); arrow.lineTo(x + d * k * 0.6f, y + k); arrow.close() }
        cv.drawPath(arrow, tag.apply { alpha = 255 }); tag.alpha = 0xCC
        name(cv, leftName, false); name(cv, rightName, true)
    }

    private fun splitX() = width * splitAt
    private fun knobY() = padTop + (height - padTop - padBottom) * 0.72f

    private fun name(cv: Canvas, s: String, right: Boolean) {
        if (s.isEmpty()) return
        val p = Ui.dp(context, 8f).toFloat(); val m = Ui.dp(context, 10f).toFloat()
        val shown = android.text.TextUtils.ellipsize(s, android.text.TextPaint(text), width / 2f - m * 2 - p * 2, android.text.TextUtils.TruncateAt.END).toString()
        val w = text.measureText(shown); val top = padTop + m; val h = text.textSize + p * 1.5f
        val l = if (right) width - m - w - p * 2 else m
        cv.drawRoundRect(l, top, l + w + p * 2, top + h, p / 2, p / 2, tag); cv.drawText(shown, l + p, top + h - p * 0.95f, text)
    }

    // ---------- fingers ----------

    private var dragging = false
    private var sideways: Boolean? = null
    private var splitDrag = false
    private var pinched = false

    private fun clamp() {
        val b = bitmap ?: return
        if (zoom <= 1.01f) { zoom = 1f; cx = 0.5f; cy = 0.5f; return }
        val room = height - padTop - padBottom
        val fit = minOf(width / b.width.toFloat(), room / b.height)
        fun c(v: Float, size: Float, view: Float): Float { val half = view / 2f / size; return if (half >= 0.5f) 0.5f else v.coerceIn(half, 1f - half) }
        cx = c(cx, b.width * fit * zoom, width.toFloat()); cy = c(cy, b.height * fit * zoom, room)
    }

    /** Zooms to [z], the point under ([x], [y]) staying there. */
    fun zoomTo(z: Float, x: Float, y: Float) {
        val b = bitmap ?: return
        if (!zoomable) return
        val r = place(b.width, b.height); val px = (x - r.left) / r.width(); val py = (y - r.top) / r.height()
        zoom = z.coerceIn(1f, MAX)
        val n = place(b.width, b.height)
        cx += (n.left + px * n.width() - x) / n.width(); cy += (n.top + py * n.height() - y) / n.height()
        clamp(); invalidate(); onMoved()
        if (zoomed) onZoom()
    }

    private val scaler = ScaleGestureDetector(c, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean { pinched = true; dragX = 0f; dragY = 0f; zoomTo(zoom * d.scaleFactor, d.focusX, d.focusY); return true }
    })

    private val taps = GestureDetector(c, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { performClick(); return true }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            // To the picture's own pixels, at least 2.5 times.
            val b = bitmap ?: return true
            val from = zoom
            val to = if (zoomed) 1f else maxOf(2.5f, b.width / place(b.width, b.height).width())
            ValueAnimator.ofFloat(from, to).apply { duration = 200; addUpdateListener { zoomTo(it.animatedValue as Float, e.x, e.y) }; start() }
            return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (splitDrag || pinched) return true
            val b = bitmap ?: return true
            if (zoomed) { val r = place(b.width, b.height); cx += dx / r.width(); cy += dy / r.height(); clamp(); invalidate() }
            else if (other == null) {
                val w = sideways ?: (Math.abs(dx) > Math.abs(dy)).also { sideways = it }
                dragging = true
                if (w) dragX -= dx else dragY -= dy / 2
                invalidate(); onMoved()
            }
            return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (!dragging) return false
            val min = Ui.dp(c, 400f)
            if (sideways == true && Math.abs(vx) > min && vx * dragX > 0) { end(if (vx < 0) Way.NEXT else Way.PREVIOUS); return true }
            if (sideways == false && Math.abs(vy) > min && vy * dragY > 0) { end(if (vy < 0) Way.UP else Way.DOWN); return true }
            return false
        }
    })

    private fun end(w: Way?) {
        dragging = false; sideways = null
        if (w != null) onSwipe(w)
        // Nothing came in its place: back to the middle.
        if (anim?.isRunning != true && (dragX != 0f || dragY != 0f)) slide(dragX, dragY)
    }

    override fun performClick(): Boolean { super.performClick(); onTap(); return true }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            pinched = false
            splitDrag = other != null && Math.abs(e.x - splitX()) < Ui.dp(context, 32f) && (!zoomed || Math.abs(e.y - knobY()) < Ui.dp(context, 48f))
        }
        if (splitDrag) {
            if (e.actionMasked == MotionEvent.ACTION_MOVE) { splitAt = (e.x / width).coerceIn(0.03f, 0.97f); invalidate() }
            return true
        }
        scaler.onTouchEvent(e)
        val used = taps.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) if (dragging && !used) {
            val w = if (e.actionMasked == MotionEvent.ACTION_CANCEL) null else when {
                sideways == true && dragX < -width / 4f -> Way.NEXT; sideways == true && dragX > width / 4f -> Way.PREVIOUS
                sideways == false && dragY < -height / 12f -> Way.UP; sideways == false && dragY > height / 12f -> Way.DOWN
                else -> null
            }
            end(w)
        }
        return true
    }

    companion object { const val MAX = 16f }
}
