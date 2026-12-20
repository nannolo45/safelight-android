package dev.spektracam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Draws a composition guide into [r]. */
object GuideDraw {
    fun draw(c: Canvas, r: RectF, guide: String, mirror: Boolean, p: Paint) {
        c.save()
        if (mirror) c.scale(-1f, 1f, r.centerX(), r.centerY())
        val w = r.width(); val h = r.height()
        fun x(f: Float) = r.left + f * w
        fun y(f: Float) = r.top + f * h
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) = c.drawLine(x(x1), y(y1), x(x2), y(y2), p)
        when (guide) {
            "thirds" -> { line(1 / 3f, 0f, 1 / 3f, 1f); line(2 / 3f, 0f, 2 / 3f, 1f); line(0f, 1 / 3f, 1f, 1 / 3f); line(0f, 2 / 3f, 1f, 2 / 3f) }
            "phi" -> { val a = 0.382f; val b = 0.618f; line(a, 0f, a, 1f); line(b, 0f, b, 1f); line(0f, a, 1f, a); line(0f, b, 1f, b) }
            "diag" -> { line(0f, 0f, 1f, 1f); line(1f, 0f, 0f, 1f) }
            "tri" -> {
                // The main diagonal and the perpendiculars to it from the two other corners (true right angles in the frame).
                c.drawLine(r.left, r.bottom, r.right, r.top, p)
                val k = (w * w) / (w * w + h * h)
                // foot of the perpendicular from the top-left corner onto the diagonal bottom-left → top-right
                val fx = r.left + w * k; val fy = r.bottom - h * k
                c.drawLine(r.left, r.top, fx, fy, p)
                c.drawLine(r.right, r.bottom, r.right - w * k, r.top + h * k, p)
            }
            "centre" -> { line(0.5f, 0.42f, 0.5f, 0.58f); line(0.44f, 0.5f, 0.56f, 0.5f); line(0f, 0.5f, 0.05f, 0.5f); line(0.95f, 0.5f, 1f, 0.5f); line(0.5f, 0f, 0.5f, 0.05f); line(0.5f, 0.95f, 0.5f, 1f) }
            "square" -> {
                val s = min(w, h)
                if (w >= h) { val o = (w - s) / 2f; c.drawLine(r.left + o, r.top, r.left + o, r.bottom, p); c.drawLine(r.right - o, r.top, r.right - o, r.bottom, p) }
                else { val o = (h - s) / 2f; c.drawLine(r.left, r.top + o, r.right, r.top + o, p); c.drawLine(r.left, r.bottom - o, r.right, r.bottom - o, p) }
            }
            "spiral" -> {
                // Cut squares off alternating sides and join them with quarter circles: a golden spiral for any frame shape.
                var X = r.left; var Y = r.top; var W = w; var H = h
                val order = if (w >= h) "LTRB" else "TRBL"
                val path = Path()
                for (i in 0 until 9) {
                    val s = min(W, H)
                    if (s < 2f) break
                    when (order[i % 4]) {
                        'L' -> { path.addArc(RectF(X, Y, X + 2 * s, Y + 2 * s), 180f, 90f); c.drawLine(X + s, Y, X + s, Y + H, p); X += s; W -= s }
                        'T' -> { path.addArc(RectF(X - s, Y, X + s, Y + 2 * s), 270f, 90f); c.drawLine(X, Y + s, X + W, Y + s, p); Y += s; H -= s }
                        'R' -> { path.addArc(RectF(X + W - 2 * s, Y - s, X + W, Y + s), 0f, 90f); c.drawLine(X + W - s, Y, X + W - s, Y + H, p); W -= s }
                        else -> { path.addArc(RectF(X, Y + H - 2 * s, X + 2 * s, Y + H), 90f, 90f); c.drawLine(X, Y + H - s, X + W, Y + H - s, p); H -= s }
                    }
                }
                c.drawPath(path, p)
            }
        }
        c.restore()
    }
}

/** A small preview of a guide over a sunset gradient (Settings › Display). */
class GuideThumb(c: Context, var guide: String, var mirror: Boolean) : View(c) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = Ui.dp(c, 1f).toFloat(); color = 0xD9FFFFFF.toInt() }
    private val bg = Paint()
    override fun onDraw(canvas: Canvas) {
        val r = RectF(0f, 0f, width.toFloat(), height.toFloat())
        bg.shader = LinearGradient(0f, 0f, 0f, r.bottom, intArrayOf(0xFFF0C48E.toInt(), 0xFFD98D62.toInt(), 0xFF3A3438.toInt()), null, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(r, Ui.dp(context, 4f).toFloat(), Ui.dp(context, 4f).toFloat(), bg)
        GuideDraw.draw(canvas, r, guide, mirror, p)
    }
}

/**
 * Value controls (1.0): the same values set with a slider, a ruler or a dial (Settings › Controls › Feel).
 * [labels] are the stop names, [index] the current one.
 */
object ValueControl {
    /** Double-tapping the dial, the ruler or the value goes back to [resetIndex] (0 EV or Auto). */
    fun make(c: Context, style: String, name: String, labels: List<String>, index: Int, major: (Int) -> Boolean, valueText: (Int) -> String,
             haptics: Boolean, onChange: (Int) -> Unit, onDone: (Int) -> Unit = {}, resetIndex: Int = 0,
             /** 1.5.50 (Tom: sideways the controls took too much of the view): a dial becomes a ruler, the ruler one low row. */
             compact: Boolean = false): View = when (if (compact && style == "dial") "ruler" else style) {
        "ruler" -> if (compact) compactRuler(c, name, valueText(index)) { head ->
            RulerView(c, labels, major, index, haptics, resetIndex) { i, done -> head.text = valueText(i); onChange(i); if (done) onDone(i) }.also { r -> DoubleTap.on(head) { r.reset() } }
        } else withHead(c, name, valueText(index)) { head ->
            RulerView(c, labels, major, index, haptics, resetIndex) { i, done -> head.text = valueText(i); onChange(i); if (done) onDone(i) }.also { r -> DoubleTap.on(head) { r.reset() } }
        }
        "dial" -> DialRow(c, name, labels, major, index, haptics, valueText, onChange, onDone, resetIndex)
        else -> Ui.slider(c, name, 0, labels.lastIndex, index, -1, fmt = { valueText(it) }, labelWidthDp = 0f, step = 1, onDone = onDone) { onChange(it) }
    }

    private fun compactRuler(c: Context, name: String, value: String, body: (TextView) -> View): View {
        val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val head = TextView(c).apply { text = value; textSize = 15f; typeface = Ui.mono; setTextColor(Ui.ACCENT); maxLines = 1 }
        row.addView(Ui.vstack(c, 0f).apply {
            addView(TextView(c).apply { text = name; textSize = 11f; setTextColor(Ui.SOFT) })
            addView(head)
        }, LinearLayout.LayoutParams(Ui.dp(c, 78f), ViewGroup.LayoutParams.WRAP_CONTENT))
        row.addView(body(head), LinearLayout.LayoutParams(0, Ui.dp(c, 44f), 1f))
        return row
    }

    private fun withHead(c: Context, name: String, value: String, body: (TextView) -> View): View {
        val col = Ui.vstack(c, 4f)
        val head = TextView(c).apply { text = value; textSize = 18f; typeface = Ui.mono; setTextColor(Ui.ACCENT); gravity = Gravity.END }
        col.addView(LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(TextView(c).apply { text = name; textSize = 13f; setTextColor(Ui.SOFT) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(head)
        })
        col.addView(body(head), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, 56f)))
        return col
    }

    @SuppressLint("ViewConstructor")
    class DialRow(c: Context, name: String, labels: List<String>, major: (Int) -> Boolean, index: Int, haptics: Boolean,
                  valueText: (Int) -> String, onChange: (Int) -> Unit, onDone: (Int) -> Unit, resetIndex: Int) : LinearLayout(c) {
        init {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            val v = TextView(c).apply { text = valueText(index); textSize = 26f; typeface = Ui.mono; setTextColor(Ui.ACCENT) }
            val dial = DialView(c, labels, major, index, haptics, resetIndex) { i, done -> v.text = valueText(i); onChange(i); if (done) onDone(i) }
            DoubleTap.on(v) { dial.reset() }
            addView(dial, LayoutParams(Ui.dp(c, 184f), Ui.dp(c, 184f)))
            addView(Ui.vstack(c, 2f).apply {
                setPadding(Ui.dp(c, 16f), 0, 0, 0)
                addView(TextView(c).apply { text = name; textSize = 13f; setTextColor(Ui.SOFT) })
                addView(v)
                addView(TextView(c).apply { text = "Double-tap to reset"; textSize = 11f; setTextColor(Ui.MUTED) })
            }, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }
}

/** A small dial seen from above, with hard stops (DialMath). [onPick] (index, finished). */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class DialView(c: Context, private val labels: List<String>, private val major: (Int) -> Boolean, start: Int, private val haptics: Boolean,
               private val resetIndex: Int, private val onPick: (Int, Boolean) -> Unit) : View(c) {
    private val taps = DoubleTap.Detector(c)
    fun reset() {
        index = resetIndex.coerceIn(0, labels.lastIndex.coerceAtLeast(0))
        if (haptics) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        invalidate(); onPick(index, true)
    }
    /** All stops fit in 320° (the rest is the hard-stop gap), never more than 36° apart. */
    private val step = if (labels.size <= 1) 36f else min(36f, 320f / (labels.size - 1))
    private var math = DialMath(labels.size, step, start.coerceIn(0, labels.lastIndex.coerceAtLeast(0)))
    private var index = start
    private var last = 0f
    private var bumped = false
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knurl = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = Ui.dp(c, 1.5f).toFloat() }
    private val face = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = Ui.dp(c, 1f).toFloat() }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Ui.mono; textAlign = Paint.Align.CENTER }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stop = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = Ui.dp(c, 4f).toFloat() }

    init { contentDescription = "Dial" }

    override fun onDraw(cv: Canvas) {
        val cx = width / 2f; val cy = height / 2f + Ui.dp(context, 5f)
        val R = min(width, height) / 2f - Ui.dp(context, 10f)
        rim.color = Ui.C3; knurl.color = Ui.CARD; face.color = Ui.CHIP; line.color = Ui.LINE
        text.color = Ui.PAPER; dot.color = Ui.SOFT; mark.color = Ui.ACCENT; stop.color = Ui.ACCENT; stop.alpha = 140
        // Index mark (fixed)
        val m = Path().apply { moveTo(cx - R * 0.07f, cy - R - Ui.dp(context, 9f)); lineTo(cx + R * 0.07f, cy - R - Ui.dp(context, 9f)); lineTo(cx, cy - R - Ui.dp(context, 1f)); close() }
        cv.drawPath(m, mark)
        cv.save()
        cv.rotate(-index * step, cx, cy)
        cv.drawCircle(cx, cy, R, rim)
        var a = 0f
        while (a < 360f) { val r1 = R; val r2 = R * 0.9f; val rad = Math.toRadians(a.toDouble()); cv.drawLine(cx + (r1 * sin(rad)).toFloat(), cy - (r1 * cos(rad)).toFloat(), cx + (r2 * sin(rad)).toFloat(), cy - (r2 * cos(rad)).toFloat(), knurl); a += 6f }
        cv.drawCircle(cx, cy, R * 0.89f, face); cv.drawCircle(cx, cy, R * 0.89f, line)
        // Hard-stop gap
        val gapStart = (labels.size - 1) * step + step * 0.6f; val gapEnd = 360f - step * 0.6f
        if (gapEnd > gapStart) { val rr = R * 0.78f; cv.drawArc(RectF(cx - rr, cy - rr, cx + rr, cy + rr), gapStart - 90f, gapEnd - gapStart, false, stop) }
        // Label the major stops only, and only as many as fit side by side around the ring; the rest are dots.
        text.textSize = R * 0.15f
        val rl = R * 0.66f
        // Greedy: walk the major stops in order and keep a label only if it clears the last one kept.
        val shown = HashSet<Int>()
        var lastAng = -1e9f; var lastHalf = 0f
        for (i in labels.indices) {
            if (!major(i)) continue
            val half = text.measureText(Tr.t(labels[i])) / 2f
            val need = Math.toDegrees(((lastHalf + half + R * 0.06f) / rl).toDouble()).toFloat()
            if (i * step - lastAng >= need) { shown += i; lastAng = i * step; lastHalf = half }
        }
        for (i in labels.indices) {
            cv.save(); cv.rotate(i * step, cx, cy)
            if (i in shown) cv.drawText(Tr.t(labels[i]), cx, cy - rl + text.textSize * 0.35f, text)
            else cv.drawCircle(cx, cy - rl, Ui.dp(context, if (major(i)) 2f else 1.2f).toFloat(), dot)
            cv.restore()
        }
        cv.restore()
        cv.drawCircle(cx, cy, R * 0.42f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.CARD })
        cv.drawCircle(cx, cy, R * 0.42f, line)
    }

    private fun angle(e: MotionEvent): Float {
        val cx = width / 2f; val cy = height / 2f
        return Math.toDegrees(atan2((e.x - cx).toDouble(), (cy - e.y).toDouble())).toFloat()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val cx = width / 2f; val cy = height / 2f
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { parent?.requestDisallowInterceptTouchEvent(true); last = angle(e); math = DialMath(labels.size, step, index); bumped = false; taps.down(e) }
            MotionEvent.ACTION_MOVE -> {
                if (hypot(e.x - cx, e.y - cy) < min(width, height) * 0.18f) return true // ignore the centre
                val a = angle(e); val hit = math.turn(a - last); last = a
                if (hit && !bumped) { bumped = true; if (haptics) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); animate().translationX(Ui.dp(context, 3f).toFloat()).setDuration(50).withEndAction { animate().translationX(0f).setDuration(80).start() }.start() }
                else if (!hit) bumped = false
                if (math.index != index) { index = math.index; if (haptics) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); invalidate(); onPick(index, false) }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (e.actionMasked == MotionEvent.ACTION_UP && taps.up(e)) reset() else onPick(index, true)
            }
        }
        return true
    }
}

/** Double tap on any view, or as a detector for views that handle their own touches. */
object DoubleTap {
    class Detector(c: Context) {
        private val slop = android.view.ViewConfiguration.get(c).scaledTouchSlop * 2
        private val gap = android.view.ViewConfiguration.getDoubleTapTimeout().toLong()
        private var dx = 0f; private var dy = 0f; private var dt = 0L; private var lastTap = 0L
        fun down(e: MotionEvent) { dx = e.x; dy = e.y; dt = e.eventTime }
        /** True when this lift completes a second quick tap. */
        fun up(e: MotionEvent): Boolean {
            val tap = hypot(e.x - dx, e.y - dy) < slop && e.eventTime - dt < 250
            if (!tap) { lastTap = 0; return false }
            if (lastTap != 0L && e.eventTime - lastTap < gap) { lastTap = 0; return true }
            lastTap = e.eventTime; return false
        }
    }
    @SuppressLint("ClickableViewAccessibility")
    fun on(v: View, action: () -> Unit) {
        val d = Detector(v.context)
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) { MotionEvent.ACTION_DOWN -> d.down(e); MotionEvent.ACTION_UP -> if (d.up(e)) action() }
            true
        }
    }
}

/** A graduated strip that clicks in detents; drag sideways. */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class RulerView(c: Context, private val labels: List<String>, private val major: (Int) -> Boolean, start: Int, private val haptics: Boolean,
                private val resetIndex: Int, private val onPick: (Int, Boolean) -> Unit) : View(c) {
    private val taps = DoubleTap.Detector(c)
    fun reset() {
        index = resetIndex.coerceIn(0, labels.lastIndex.coerceAtLeast(0))
        if (haptics) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        invalidate(); onPick(index, true)
    }
    private var index = start
    private var x0 = 0f; private var i0 = 0
    private val sp = Ui.dp(c, if (labels.size > 15) 16f else 40f).toFloat()
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = Ui.dp(c, 1.5f).toFloat() }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Ui.mono; textAlign = Paint.Align.CENTER; textSize = Ui.dp(c, 11f).toFloat() }
    private val bg = Paint()
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(cv: Canvas) {
        bg.color = Ui.CHIP
        cv.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), Ui.dp(context, 4f).toFloat(), Ui.dp(context, 4f).toFloat(), bg)
        val cx = width / 2f
        for (i in labels.indices) {
            val x = cx + (i - index) * sp
            if (x < -sp || x > width + sp) continue
            val big = major(i)
            tick.color = if (i == index) Ui.ACCENT else if (big) Ui.SOFT else Ui.MUTED
            cv.drawLine(x, Ui.dp(context, 6f).toFloat(), x, Ui.dp(context, if (big) 24f else 16f).toFloat(), tick)
            if (big) { text.color = if (i == index) Ui.PAPER else Ui.SOFT; cv.drawText(Tr.t(labels[i]), x, height - Ui.dp(context, 8f).toFloat(), text) }
        }
        mark.color = Ui.ACCENT
        cv.drawPath(Path().apply { moveTo(cx - 6f * resources.displayMetrics.density, 0f); lineTo(cx + 6f * resources.displayMetrics.density, 0f); lineTo(cx, 7f * resources.displayMetrics.density); close() }, mark)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { parent?.requestDisallowInterceptTouchEvent(true); x0 = e.x; i0 = index; taps.down(e) }
            MotionEvent.ACTION_MOVE -> {
                val i = (i0 - ((e.x - x0) / sp).roundToInt()).coerceIn(0, labels.lastIndex)
                if (i != index) { index = i; if (haptics) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); invalidate(); onPick(i, false) }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (e.actionMasked == MotionEvent.ACTION_UP && taps.up(e)) reset() else onPick(index, true)
            }
        }
        return true
    }
}

/**
 * The gestures editor (Settings › Controls): a round, matte camera d-pad. Keys: u r d l + centre (double tap).
 * Tap selects a key, double-tap opens its list, hold and drag onto another key swaps them.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class DpadView(c: Context, private val iconFor: (String) -> Drawable?, private val shortFor: (String) -> String,
               private val actions: () -> Map<Char, String>, private val listener: Listener) : View(c) {
    interface Listener { fun select(key: Char); fun open(key: Char); fun swap(a: Char, b: Char) }
    companion object { private var lastTap = 0L; private var lastTapKey: Char? = null }
    var selected = 'u'; set(v) { field = v; invalidate() }
    private val keys = listOf('u', 'r', 'd', 'l', 'c')
    private val rects = HashMap<Char, RectF>()
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = Ui.dp(c, 1f).toFloat() }
    private val keyP = Paint(Paint.ANTI_ALIAS_FLAG)
    private val keyLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val hi = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = Ui.dp(c, 1f).toFloat() }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = Ui.mono }
    private val arrow = Paint(Paint.ANTI_ALIAS_FLAG)
    private var dragKey: Char? = null
    private var dragX = 0f; private var dragY = 0f
    private var hoverKey: Char? = null
    // Kept across rebuilds: Settings redraws the page after the first tap, so the second tap lands on a new DpadView.
    private var downKey: Char? = null
    private var longTimer: Runnable? = null

    private fun layoutKeys() {
        val s = min(width, height).toFloat(); val ox = (width - s) / 2f; val oy = (height - s) / 2f
        fun r(l: Float, t: Float, w: Float, h: Float) = RectF(ox + l * s, oy + t * s, ox + (l + w) * s, oy + (t + h) * s)
        rects['u'] = r(0.33f, 0.09f, 0.34f, 0.23f); rects['d'] = r(0.33f, 0.68f, 0.34f, 0.23f)
        rects['l'] = r(0.09f, 0.33f, 0.23f, 0.34f); rects['r'] = r(0.68f, 0.33f, 0.23f, 0.34f)
        rects['c'] = r(0.36f, 0.36f, 0.28f, 0.28f)
    }

    override fun onDraw(cv: Canvas) {
        layoutKeys()
        val s = min(width, height).toFloat(); val cx = width / 2f; val cy = height / 2f
        ring.color = Ui.C3; cv.drawCircle(cx, cy, s / 2f - 2f, ring)
        ring.color = Ui.CHIP; cv.drawCircle(cx, cy, s * 0.4f, ring)
        ringLine.color = Ui.LINE; cv.drawCircle(cx, cy, s / 2f - 2f, ringLine); cv.drawCircle(cx, cy, s * 0.41f, ringLine)
        // printed arrows on the rim
        arrow.color = Ui.SOFT
        val a = s * 0.02f
        for ((dx, dy) in listOf(0f to -1f, 1f to 0f, 0f to 1f, -1f to 0f)) {
            val px = cx + dx * s * 0.455f; val py = cy + dy * s * 0.455f
            val p = Path()
            if (dx == 0f) { p.moveTo(px - a, py - dy * a); p.lineTo(px + a, py - dy * a); p.lineTo(px, py + dy * a) } else { p.moveTo(px - dx * a, py - a); p.lineTo(px - dx * a, py + a); p.lineTo(px + dx * a, py) }
            p.close(); cv.drawPath(p, arrow)
        }
        val acts = actions()
        for (k in keys) {
            val r = rects[k] ?: continue
            if (k == dragKey) continue
            drawKey(cv, k, r, acts[k] ?: "none", k == selected, k == hoverKey)
        }
        dragKey?.let { k -> val r = RectF(rects[k]); r.offsetTo(dragX - r.width() / 2, dragY - r.height() / 2); r.inset(-4f, -4f); drawKey(cv, k, r, acts[k] ?: "none", true, false) }
    }

    private fun drawKey(cv: Canvas, k: Char, r: RectF, action: String, sel: Boolean, hover: Boolean) {
        val rad = if (k == 'c') r.width() / 2 else Ui.dp(context, 8f).toFloat()
        keyP.color = if (k == 'c') Ui.CHIP else Ui.C3
        cv.drawRoundRect(r, rad, rad, keyP)
        // faint top highlight and bottom shade: matte, not glossy
        hi.color = 0x14FFFFFF; cv.drawLine(r.left + rad, r.top + 1.5f, r.right - rad, r.top + 1.5f, hi)
        hi.color = 0x2E000000; cv.drawLine(r.left + rad, r.bottom - 1.5f, r.right - rad, r.bottom - 1.5f, hi)
        keyLine.color = if (sel || hover) Ui.ACCENT else Ui.LINE; keyLine.strokeWidth = Ui.dp(context, if (sel || hover) 1.5f else 1f).toFloat()
        cv.drawRoundRect(r, rad, rad, keyLine)
        val tint = if (action == "none") Ui.MUTED else if (sel) Ui.ACCENT else Ui.PAPER
        val d = iconFor(action)
        if (d != null) {
            val sz = Ui.dp(context, 22f); val l = (r.centerX() - sz / 2).toInt(); val t = (r.centerY() - sz / 2).toInt()
            d.setBounds(l, t, l + sz, t + sz); d.setTint(tint); d.draw(cv)
        } else {
            txt.color = tint; txt.textSize = Ui.dp(context, 11f).toFloat()
            cv.drawText(Tr.t(shortFor(action)), r.centerX(), r.centerY() + txt.textSize * 0.35f, txt)
        }
    }

    private fun keyAt(x: Float, y: Float): Char? = keys.firstOrNull { rects[it]?.contains(x, y) == true }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                layoutKeys()
                downKey = keyAt(e.x, e.y) ?: return false
                parent?.requestDisallowInterceptTouchEvent(true)
                dragX = e.x; dragY = e.y
                longTimer = Runnable { dragKey = downKey; performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); invalidate() }.also { postDelayed(it, 320) }
            }
            MotionEvent.ACTION_MOVE -> {
                dragX = e.x; dragY = e.y
                if (dragKey != null) { hoverKey = keyAt(e.x, e.y)?.takeIf { it != dragKey }; invalidate() }
                else if (hypot(e.x - (rects[downKey]?.centerX() ?: e.x), e.y - (rects[downKey]?.centerY() ?: e.y)) > Ui.dp(context, 24f)) longTimer?.let { removeCallbacks(it) }
            }
            MotionEvent.ACTION_UP -> {
                longTimer?.let { removeCallbacks(it) }
                parent?.requestDisallowInterceptTouchEvent(false)
                val dk = dragKey
                if (dk != null) {
                    val target = keyAt(e.x, e.y)
                    dragKey = null; hoverKey = null
                    if (target != null && target != dk) { listener.swap(dk, target); selected = target }
                    invalidate()
                } else {
                    val k = downKey ?: return true
                    // Event time, not the clock: a slow page rebuild after the first tap must not eat the double tap.
                    val now = e.eventTime
                    if (lastTapKey == k && now - lastTap < 400) { lastTap = 0; listener.open(k) }
                    else { lastTap = now; lastTapKey = k; selected = k; listener.select(k) }
                }
            }
            MotionEvent.ACTION_CANCEL -> { longTimer?.let { removeCallbacks(it) }; dragKey = null; hoverKey = null; invalidate() }
        }
        return true
    }
}

/** Settings › Capture: where each file comes from. */
class FlowView(c: Context) : View(c) {
    var raw = true; var dng = true; var phone = false; var neutral = true
    private val box = Paint(Paint.ANTI_ALIAS_FLAG); private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val link = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    override fun onDraw(cv: Canvas) {
        val W = width.toFloat(); val H = height.toFloat(); val d = resources.displayMetrics.density
        fun X(f: Float) = f * W
        fun Y(f: Float) = f * H
        edge.strokeWidth = d; link.strokeWidth = 2f * d
        fun arrow(x1: Float, y1: Float, x2: Float, y2: Float, on: Boolean) {
            link.color = if (on) Ui.ACCENT else Ui.LINE
            link.pathEffect = if (on) null else android.graphics.DashPathEffect(floatArrayOf(4 * d, 4 * d), 0f)
            cv.drawLine(x1, y1, x2, y2, link)
            if (on) { val p = Path(); val a = Math.atan2((y2 - y1).toDouble(), (x2 - x1).toDouble()); val l = 6 * d
                p.moveTo(x2, y2); p.lineTo((x2 - l * cos(a - 0.5)).toFloat(), (y2 - l * sin(a - 0.5)).toFloat()); p.lineTo((x2 - l * cos(a + 0.5)).toFloat(), (y2 - l * sin(a + 0.5)).toFloat()); p.close()
                box.color = Ui.ACCENT; cv.drawPath(p, box) }
        }
        fun node(l: Float, t: Float, r: Float, b: Float, title: String, sub: String?, state: Int) {
            // state: 0 off, 1 normal, 2 develop, 3 file on
            val rect = RectF(X(l), Y(t), X(r), Y(b)); val rad = 4 * d
            box.color = when (state) { 3 -> Ui.ACCENT; 2 -> (Ui.ACCENT and 0x00FFFFFF) or 0x26000000; 1 -> Ui.CHIP; else -> Ui.CARD }
            cv.drawRoundRect(rect, rad, rad, box)
            edge.color = if (state == 2) Ui.ACCENT else Ui.LINE
            edge.pathEffect = if (state == 0) android.graphics.DashPathEffect(floatArrayOf(3 * d, 3 * d), 0f) else null
            cv.drawRoundRect(rect, rad, rad, edge)
            text.color = when (state) { 3 -> Ui.ON; 0 -> Ui.MUTED; else -> Ui.PAPER }
            text.textSize = 11.5f * d; text.typeface = Ui.condensed
            val cy = rect.centerY() + (if (sub == null) text.textSize * 0.35f else -1.5f * d)
            cv.drawText(Tr.t(title), rect.centerX(), cy, text)
            if (sub != null) { text.textSize = 9.5f * d; text.typeface = Fonts.sans; text.color = if (state == 3) Ui.ON else Ui.SOFT; cv.drawText(Tr.t(sub), rect.centerX(), cy + 12f * d, text) }
        }
        arrow(X(0.31f), Y(0.24f), X(0.39f), Y(0.43f), raw)
        arrow(X(0.31f), Y(0.80f), X(0.39f), Y(0.57f), !raw)
        arrow(X(0.66f), Y(0.5f), X(0.72f), Y(0.5f), true)
        arrow(X(0.31f), Y(0.15f), X(0.72f), Y(0.15f), raw && dng)
        arrow(X(0.31f), Y(0.86f), X(0.72f), Y(0.86f), phone)
        node(0.01f, 0.03f, 0.31f, 0.31f, "Sensor RAW", if (raw) "captured" else "not captured", if (raw) 1 else 0)
        node(0.01f, 0.66f, 0.31f, 0.97f, "Phone's processing", if (neutral) "neutral · preview" else "phone look · preview", 1)
        node(0.39f, 0.36f, 0.66f, 0.64f, "Develop", "+ your look", 2)
        node(0.72f, 0.39f, 0.99f, 0.61f, "Film JPEG", null, 3)
        node(0.72f, 0.04f, 0.99f, 0.26f, "DNG + XMP", null, if (raw && dng) 3 else 0)
        node(0.72f, 0.75f, 0.99f, 0.97f, "Phone's JPEG", null, if (phone) 3 else 0)
    }
}
