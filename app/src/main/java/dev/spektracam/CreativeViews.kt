package dev.spektracam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/**
 * 1.5.47 (mockup): a ring around the shutter while a creative mode is on. Faint track = a mode is set;
 * the accent arc = how far the series has got; [stop] draws the square core of a run the shutter stops.
 */
class ShutterRing(c: Context) : View(c) {
    var fraction = -1f
        set(v) { if (field != v) { field = v; invalidate() } }
    var stop = false
        set(v) { if (field != v) { field = v; invalidate() } }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val r = RectF()

    /**
     * 1.5.131 (Tom: night mode gave no cue for how long to keep steady): a hold-still sweep. A thin arc goes round the
     * shutter over the burst's expected time (or the frames that have arrived, whichever is further), its track
     * breathes softly, and the ring closes and fades when the last frame is in.
     */
    private var holdStart = 0L
    private var holdMs = 0L
    private var holdFrames = 0f
    private var holdEnd = 0L
    val holding get() = holdStart != 0L && holdEnd == 0L

    fun startHold(expectedMs: Long) {
        holdStart = android.os.SystemClock.uptimeMillis(); holdMs = expectedMs.coerceAtLeast(300L); holdFrames = 0f; holdEnd = 0L
        postInvalidateOnAnimation()
    }
    /** Share of the burst's frames that have arrived (0–1). */
    fun holdProgress(f: Float) { if (holding) holdFrames = f.coerceIn(0f, 1f) }
    fun endHold() {
        if (holdStart == 0L || holdEnd != 0L) return
        holdEnd = android.os.SystemClock.uptimeMillis(); postInvalidateOnAnimation()
    }

    init { isClickable = false; isFocusable = false; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    private fun drawHold(cv: Canvas): Boolean {
        if (holdStart == 0L) return false
        val now = android.os.SystemClock.uptimeMillis()
        val sw = Ui.dp(context, 2.5f).toFloat()
        p.strokeWidth = sw; p.style = Paint.Style.STROKE
        r.set(sw, sw, width - sw, height - sw)
        val base = Ui.ACCENT and 0x00FFFFFF
        if (holdEnd != 0L) {
            // Done: the closed ring fades out over 400 ms.
            val t = (now - holdEnd) / 400f
            if (t >= 1f) { holdStart = 0L; holdEnd = 0L; return false }
            p.color = base or (((1f - t) * 255).toInt() shl 24)
            cv.drawOval(r, p)
            postInvalidateOnAnimation(); return true
        }
        // Track: a soft breath (1.6 s), never brighter than a third.
        val breath = 0.5f - 0.5f * kotlin.math.cos((now - holdStart) / 1600.0 * 2 * Math.PI).toFloat()
        p.color = base or ((0x22 + (0x30 * breath)).toInt() shl 24)
        cv.drawOval(r, p)
        // Sweep: time-based, held just short of closing until the last frame is in.
        val f = maxOf((now - holdStart) / holdMs.toFloat(), holdFrames).coerceAtMost(0.96f)
        p.color = base or (0xE6 shl 24)
        cv.drawArc(r, -90f, 360f * f, false, p)
        postInvalidateOnAnimation()
        return true
    }

    override fun onDraw(cv: Canvas) {
        if (drawHold(cv)) return
        if (fraction < 0f) return
        val sw = Ui.dp(context, 3f).toFloat()
        p.strokeWidth = sw
        r.set(sw, sw, width - sw, height - sw)
        p.style = Paint.Style.STROKE
        p.color = (Ui.ACCENT and 0x00FFFFFF) or 0x55000000
        cv.drawOval(r, p)
        if (fraction > 0f) {
            p.color = Ui.ACCENT
            cv.drawArc(r, -90f, 360f * fraction.coerceIn(0f, 1f), false, p)
        }
        if (stop) {
            p.style = Paint.Style.FILL
            p.color = 0xFFE0463A.toInt()
            val s = width * 0.16f
            cv.drawRoundRect(width / 2f - s, height / 2f - s, width / 2f + s, height / 2f + s, s * 0.25f, s * 0.25f, p)
        }
    }
}

/**
 * 1.5.47 (mockup): focus stack range: near on the left, infinity on the right, a tick for each step and a
 * marker where the lens is now. Positions in dioptres over the lens's closest focus.
 */
class FocusRuler(c: Context) : View(c) {
    /** Lens positions to mark (dioptres). */
    var steps: FloatArray = FloatArray(0)
        set(v) { field = v; invalidate() }
    /** The closest the lens focuses (dioptres); the left end of the scale. */
    var closest = 10f
        set(v) { field = v; invalidate() }
    /** 1.5.64: the range's ends as places on the scale, 0 = closest … 1 = infinity. */
    var near = 0f
    var far = 1f
    var onChange: ((Float, Float) -> Unit)? = null
    var onDone: (() -> Unit)? = null
    private var grab = 0 // 1 near, 2 far
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pad get() = Ui.dp(context, 26f).toFloat()

    private fun xu(u: Float): Float = pad + (width - 2 * pad) * u.coerceIn(0f, 1f)
    private fun x(d: Float): Float = xu(if (closest > 0f) 1f - (d / closest).coerceIn(0f, 1f) else 1f)
    private fun dist(u: Float) = Creative.fsDistance(closest * (1f - u))

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        val u = ((e.x - pad) / (width - 2 * pad).coerceAtLeast(1f)).coerceIn(0f, 1f)
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                grab = if (Math.abs(u - near) <= Math.abs(u - far)) 1 else 2
                if (near == far) grab = if (u < near) 1 else 2
            }
            android.view.MotionEvent.ACTION_MOVE -> {}
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> { grab = 0; invalidate(); onDone?.invoke(); return true }
            else -> return true
        }
        val gap = 0.03f
        if (grab == 1) near = u.coerceAtMost(far - gap).coerceAtLeast(0f) else far = u.coerceAtLeast(near + gap).coerceAtMost(1f)
        onChange?.invoke(near, far)
        invalidate()
        return true
    }

    override fun onDraw(cv: Canvas) {
        val dp = Ui.dp(context, 1f).toFloat()
        val mid = height * 0.68f
        p.style = Paint.Style.FILL
        p.textSize = 10f * resources.displayMetrics.scaledDensity
        p.strokeWidth = 2 * dp
        p.color = Ui.LINE
        cv.drawLine(xu(0f), mid, xu(1f), mid, p)
        p.color = Ui.ACCENT
        p.strokeWidth = 3 * dp
        cv.drawLine(xu(near), mid, xu(far), mid, p)
        p.strokeWidth = 1.5f * dp
        for (d in steps) cv.drawLine(x(d), mid - 5 * dp, x(d), mid + 5 * dp, p)
        // Handles with their distance above them.
        for ((i, u) in listOf(near, far).withIndex()) {
            val hx = xu(u)
            p.color = if (grab == i + 1) Ui.ACCENT else Ui.PAPER
            cv.drawCircle(hx, mid, (if (grab == i + 1) 9 else 7) * dp, p)
            p.color = Ui.PAPER
            p.textAlign = when { hx < pad * 1.5f -> Paint.Align.LEFT; hx > width - pad * 1.5f -> Paint.Align.RIGHT; else -> Paint.Align.CENTER }
            val tx = when (p.textAlign) { Paint.Align.LEFT -> 0f; Paint.Align.RIGHT -> width.toFloat(); else -> hx }
            cv.drawText(dist(u), tx, mid - 12 * dp, p)
        }
    }
}

/** 1.5.50: a vertical scroller no taller than [maxPx] (menus held sideways). */
class MaxHeightScroll(c: Context, private val maxPx: Int) : android.widget.ScrollView(c) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val avail = MeasureSpec.getSize(heightMeasureSpec)
        val cap = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) maxPx else minOf(maxPx, avail)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
    }
}
