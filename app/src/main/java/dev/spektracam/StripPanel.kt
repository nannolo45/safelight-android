package dev.spektracam

import android.content.Context
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/** 1.5.103: which way a finger travelled on the film strip. */
object StripPanel {
    /** [dx], [dy] px → (next look, next type), or null when too short. dx = +1 next look (finger moving left), dy = +1 next type (finger moving up). */
    fun swipeOf(dx: Float, dy: Float, min: Float): Pair<Int, Int>? = when {
        abs(dx) < min && abs(dy) < min -> null
        abs(dx) >= abs(dy) -> (if (dx < 0) 1 else -1) to 0
        else -> 0 to (if (dy < 0) 1 else -1)
    }
}

/**
 * 1.5.104 (Tom: "a more fluid swipe… momentum"): the film strip as a carousel. It flings with momentum like any
 * sideways list; when it comes to rest (finger up, no movement) [onSettle] gets the scroll position so the caller
 * can snap to the nearest look and put it on. A mostly vertical swipe is not scrolled: it goes to [onType]
 * (+1 = up = next film type).
 */
class StripScroller(c: Context) : HorizontalScrollView(c) {
    var onSettle: ((Int) -> Unit)? = null
    var onType: ((Int) -> Unit)? = null
    private val slop = ViewConfiguration.get(c).scaledTouchSlop
    private val minSwipe = 36 * c.resources.displayMetrics.density
    private var x0 = 0f; private var y0 = 0f
    private var vertical = false
    private var touching = false
    private var lastX = -1
    private val check = object : Runnable {
        override fun run() {
            if (touching) return
            if (scrollX == lastX) onSettle?.invoke(scrollX) else { lastX = scrollX; postDelayed(this, 60) }
        }
    }

    init { isHorizontalScrollBarEnabled = false; overScrollMode = OVER_SCROLL_NEVER }

    private fun armSettle() { removeCallbacks(check); lastX = -1; postDelayed(check, 60) }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        if (!touching) armSettle()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { touching = true; vertical = false; x0 = ev.x; y0 = ev.y; removeCallbacks(check) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { touching = false; armSettle() }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun isVertical(ev: MotionEvent): Boolean {
        if (!vertical && ev.actionMasked == MotionEvent.ACTION_MOVE) {
            val dx = abs(ev.x - x0); val dy = abs(ev.y - y0)
            if (dy > slop && dy > dx * 1.3f) { vertical = true; parent?.requestDisallowInterceptTouchEvent(true) }
        }
        return vertical
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = isVertical(ev) || super.onInterceptTouchEvent(ev)

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (isVertical(ev)) {
            if (ev.actionMasked == MotionEvent.ACTION_UP) StripPanel.swipeOf(0f, ev.y - y0, minSwipe)?.let { (_, dy) -> if (dy != 0) onType?.invoke(dy) }
            return true
        }
        return super.onTouchEvent(ev)
    }
}

/** 1.5.182: the film type buttons. Each is as wide as its word; when they don't all fit (long words, large system font) the words shrink together instead of being cut. */
class TypeRail(c: Context) : LinearLayout(c) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val words = (0 until childCount).mapNotNull { i -> (getChildAt(i) as? ViewGroup)?.let { it.getChildAt(it.childCount - 1) as? TextView } }
        val room = MeasureSpec.getSize(widthMeasureSpec)
        val any = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        var size = 12f
        while (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            words.forEach { it.textSize = size }
            val need = (0 until childCount).sumOf { i -> getChildAt(i).let { it.measure(any, any); it.measuredWidth + ((it.layoutParams as? MarginLayoutParams)?.marginStart ?: 0) } }
            if (need <= room || size <= 8f) break
            size -= 0.5f
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/**
 * 1.5.110: the colour filter's icon, drawn so it reads at a glance: a colour and a grey disc overlapping (both),
 * three colour wedges (colour only), black and white halves (B&W only).
 */
class ChromaIcon(private val mode: String, private val edge: Int) : android.graphics.drawable.Drawable() {
    private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    override fun draw(c: android.graphics.Canvas) {
        val b = bounds; val r = minOf(b.width(), b.height()) / 2f - 1f
        val o = android.graphics.RectF(b.exactCenterX() - r, b.exactCenterY() - r, b.exactCenterX() + r, b.exactCenterY() + r)
        p.style = android.graphics.Paint.Style.FILL
        fun arc(start: Float, sweep: Float, col: Int) { p.color = col; c.drawArc(o, start, sweep, true, p) }
        when (mode) {
            LookTypes.CHROMA_COLOUR -> { arc(-90f, 120f, 0xFFE0705A.toInt()); arc(30f, 120f, 0xFF6FB98A.toInt()); arc(150f, 120f, 0xFF6F9FD8.toInt()) }
            LookTypes.CHROMA_BW -> { arc(90f, 180f, 0xFFEDEBE6.toInt()); arc(-90f, 180f, 0xFF222222.toInt()) }
            else -> {
                // 1.5.113: both = a colour disc and a grey disc overlapping (two kinds together).
                val q = r * 0.68f; val cy = b.exactCenterY(); val dx = r - q
                p.color = 0xFF9A9894.toInt(); c.drawCircle(b.exactCenterX() + dx, cy, q, p)
                p.color = 0xFFE0A050.toInt(); p.alpha = 230; c.drawCircle(b.exactCenterX() - dx, cy, q, p); p.alpha = 255
                p.style = android.graphics.Paint.Style.STROKE; p.strokeWidth = 1.5f; p.color = edge
                c.drawCircle(b.exactCenterX() + dx, cy, q, p); c.drawCircle(b.exactCenterX() - dx, cy, q, p)
                return
            }
        }
        p.style = android.graphics.Paint.Style.STROKE; p.strokeWidth = 1.5f; p.color = edge
        c.drawOval(o, p)
    }
    override fun setAlpha(a: Int) { p.alpha = a }
    override fun setColorFilter(f: android.graphics.ColorFilter?) { p.colorFilter = f }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
