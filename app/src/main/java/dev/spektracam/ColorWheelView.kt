package dev.spektracam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Colour mix wheel: 12 dots at fixed hues (red at the top, clockwise, 30° apart). A dot's distance
 * from the centre is that colour's strength (−5…+5); the dashed ring is "unchanged". Its angle is the
 * colour's own angle plus its hue shift (6° per step, ±30°); a faint tick marks the colour's own angle.
 * Drag a dot in or out for saturation, around the ring for hue, or tap one to select it and use the
 * rows beside the wheel.
 *
 * 1.2.6: a tap only selects (it used to set the dot to where the finger lifted). A dot moves only when it is grabbed
 * (touch within reach of it) and dragged past the touch slop, and it moves by the finger's travel from where it was,
 * so it never jumps. The look's saved mix is drawn as a faint outline with hollow marks where a colour differs from
 * it; double-tap a dot to put that colour back to saved.
 */
class ColorWheelView(context: Context) : View(context) {
    var values = IntArray(12)
        set(v) { field = v.copyOf(); invalidate() }
    var hues = IntArray(12)
        set(v) { field = v.copyOf(); invalidate() }
    var selected = 1
        set(v) { field = v; invalidate() }
    /** The look's saved mix: drawn as a faint outline so edits show without touching anything. */
    var savedValues = IntArray(12)
        set(v) { field = v.copyOf(); invalidate() }
    var savedHues = IntArray(12)
        set(v) { field = v.copyOf(); invalidate() }
    /** Once per drag, before its first change (for undo). */
    var onDragStart: (Int) -> Unit = {}
    /** Double-tap on a dot: put that colour back to its saved setting. */
    var onRestore: (Int) -> Unit = {}
    /** Called with (index, saturation, hue shift) while dragging. */
    var onChange: (Int, Int, Int) -> Unit = { _, _, _ -> }
    var onSelect: (Int) -> Unit = {}

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF161412.toInt() }
    private val spoke = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2A2623.toInt(); strokeWidth = 2f }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF6A635A.toInt(); style = Paint.Style.STROKE; strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(8f, 10f), 0f)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x29E8A13A }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT; style = Paint.Style.STROKE; strokeWidth = 3f; strokeJoin = Paint.Join.ROUND }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 3f; strokeCap = Paint.Cap.ROUND }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()
    private val savedPath = Path()
    private val savedEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99D8CFC4.toInt(); style = Paint.Style.STROKE; strokeWidth = 2f; pathEffect = DashPathEffect(floatArrayOf(5f, 6f), 0f)
    }
    private val savedMark = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCD8CFC4.toInt(); style = Paint.Style.STROKE }

    private val cx get() = width / 2f
    private val cy get() = height / 2f
    private val outer get() = min(width, height) / 2f - Ui.dp(context, 2f)
    private val r0 get() = outer * 0.59f
    private val step get() = outer * 0.072f

    init {
        contentDescription = "Colour mix wheel"
        isFocusable = true
    }

    private fun pos(i: Int, v: Int, h: Int = 0): Pair<Float, Float> {
        val a = Math.toRadians(i * 30.0 + h * DEG_PER_STEP)
        val r = r0 + v * step
        return (cx + r * sin(a)).toFloat() to (cy - r * cos(a)).toFloat()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, w)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawCircle(cx, cy, outer, bg)
        for (i in 0 until 12) { val (x, y) = pos(i, 5); canvas.drawLine(cx, cy, x + (x - cx) * 0.05f, y + (y - cy) * 0.05f, spoke) }
        canvas.drawCircle(cx, cy, r0, ring)
        for (i in 0 until 12) {
            // Where this colour really sits; the dot moves away from here when its hue is shifted.
            val a = Math.toRadians(i * 30.0)
            val t0 = r0 - Ui.dp(context, 5f); val t1 = r0 + Ui.dp(context, 5f)
            tick.color = (Color.HSVToColor(floatArrayOf(i * 30f, 0.6f, 0.9f)) and 0x00FFFFFF) or 0x66000000
            canvas.drawLine((cx + t0 * sin(a)).toFloat(), (cy - t0 * cos(a)).toFloat(), (cx + t1 * sin(a)).toFloat(), (cy - t1 * cos(a)).toFloat(), tick)
        }
        path.reset()
        for (i in 0 until 12) { val (x, y) = pos(i, values[i], hues[i]); if (i == 0) path.moveTo(x, y) else path.lineTo(x, y) }
        path.close()
        canvas.drawPath(path, fill)
        // The saved mix, when the edit differs from it: a dashed outline, and a hollow mark where each changed colour was.
        val changed = (0 until 12).filter { values[it] != savedValues[it] || hues[it] != savedHues[it] }
        if (changed.isNotEmpty()) {
            savedPath.reset()
            for (i in 0 until 12) { val (x, y) = pos(i, savedValues[i], savedHues[i]); if (i == 0) savedPath.moveTo(x, y) else savedPath.lineTo(x, y) }
            savedPath.close()
            canvas.drawPath(savedPath, savedEdge)
            savedMark.strokeWidth = Ui.dp(context, 1.5f).toFloat()
            for (i in changed) { val (x, y) = pos(i, savedValues[i], savedHues[i]); canvas.drawCircle(x, y, Ui.dp(context, 6f).toFloat(), savedMark) }
        }
        canvas.drawPath(path, edge)
        val small = Ui.dp(context, 9f).toFloat()
        val big = Ui.dp(context, 12f).toFloat()
        for (i in 0 until 12) {
            val (x, y) = pos(i, values[i], hues[i])
            dot.color = Color.HSVToColor(floatArrayOf(i * 30f, 0.75f, 0.92f))
            val r = if (i == selected) big else small
            canvas.drawCircle(x, y, r, dot)
            outline.color = if (i == selected) Ui.PAPER else Ui.INK
            outline.strokeWidth = if (i == selected) Ui.dp(context, 3f).toFloat() else Ui.dp(context, 2f).toFloat()
            canvas.drawCircle(x, y, r, outline)
        }
    }

    private var dragging = -1
    /** The dot under the finger at touch-down (-1: none), whether it has been dragged yet, and where the touch started. */
    private var grabbed = -1
    private var moved = false
    private var downX = 0f
    private var downY = 0f
    /** Finger-to-dot offset at the grab, so the dot keeps its place under the finger instead of jumping to it. */
    private var offX = 0f
    private var offY = 0f
    private var lastTapAt = 0L
    private var lastTapDot = -1
    private val slop by lazy { android.view.ViewConfiguration.get(context).scaledTouchSlop.toFloat() }

    /** The dot nearest the point, if it is within reach (a fingertip's width). */
    private fun dotAt(x: Float, y: Float): Int {
        var best = -1; var bestD = Float.MAX_VALUE
        for (i in 0 until 12) {
            val (px, py) = pos(i, values[i], hues[i])
            val d = (px - x) * (px - x) + (py - y) * (py - y)
            if (d < bestD) { bestD = d; best = i }
        }
        val reach = Ui.dp(context, 26f).toFloat()
        return if (bestD <= reach * reach) best else -1
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val dx = e.x - cx; val dy = e.y - cy
        val dist = sqrt(dx * dx + dy * dy)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (dist > outer * 1.1f) return false
                downX = e.x; downY = e.y; moved = false; dragging = -1
                grabbed = dotAt(e.x, e.y)
                if (grabbed >= 0) {
                    // Holding a dot: the page mustn't scroll away under the drag.
                    parent?.requestDisallowInterceptTouchEvent(true)
                    val (px, py) = pos(grabbed, values[grabbed], hues[grabbed])
                    offX = px - e.x; offY = py - e.y
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (grabbed < 0) return true
                if (!moved && kotlin.math.hypot(e.x - downX, e.y - downY) < slop) return true
                if (!moved) {
                    moved = true; dragging = grabbed
                    if (dragging != selected) { selected = dragging; onSelect(dragging) }
                    onDragStart(dragging)
                }
                val x = e.x + offX - cx; val y = e.y + offY - cy
                setFromTouch(x, y, sqrt(x * x + y * y))
            }
            MotionEvent.ACTION_UP -> {
                if (!moved) {
                    // A tap: select only. On a dot that one; elsewhere the colour whose direction is closest.
                    val i = if (grabbed >= 0) grabbed else if (dist >= outer * 0.12f) {
                        val deg = (Math.toDegrees(atan2(dx.toDouble(), (-dy).toDouble())) + 360.0) % 360.0
                        (0 until 12).minByOrNull { kotlin.math.abs(angleDiff(deg, it * 30.0 + hues[it] * DEG_PER_STEP)) } ?: selected
                    } else selected
                    val now = e.eventTime
                    if (grabbed >= 0 && i == lastTapDot && now - lastTapAt < 320) { lastTapDot = -1; onRestore(i) }
                    else { lastTapDot = i; lastTapAt = now }
                    if (i != selected) { selected = i; onSelect(i) }
                    performClick()
                }
                grabbed = -1; dragging = -1; moved = false
            }
            MotionEvent.ACTION_CANCEL -> { grabbed = -1; dragging = -1; moved = false }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    /** Signed difference a − b in degrees, in (−180, 180]. */
    private fun angleDiff(a: Double, b: Double): Double {
        var d = (a - b) % 360.0
        if (d > 180.0) d -= 360.0 else if (d <= -180.0) d += 360.0
        return d
    }

    private fun setFromTouch(dx: Float, dy: Float, dist: Float) {
        val v = ((dist - r0) / step).roundToInt().coerceIn(-5, 5)
        var h = hues[dragging]
        // Near the hub the angle is meaningless: leave the hue alone there.
        if (dist > outer * 0.25f) {
            val deg = (Math.toDegrees(atan2(dx.toDouble(), (-dy).toDouble())) + 360.0) % 360.0
            h = (angleDiff(deg, dragging * 30.0) / DEG_PER_STEP).roundToInt().coerceIn(-5, 5)
        }
        if (v != values[dragging] || h != hues[dragging]) {
            values[dragging] = v
            hues[dragging] = h
            invalidate()
            onChange(dragging, v, h)
        }
    }

    companion object {
        const val DEG_PER_STEP = 6.0
    }
}

/**
 * Undo for the colour mix (1.2.6): the (saturation, hue) lists before each change, for one look at a time. Switching to
 * another look starts a fresh history, so Undo never puts one look's colours on another.
 */
class MixUndo(private val limit: Int = 50) {
    private val stack = ArrayList<Pair<List<Int>, List<Int>>>()
    private var lookId: String? = null
    val canUndo get() = stack.isNotEmpty()

    fun forLook(id: String?) { if (id != lookId) { lookId = id; stack.clear() } }

    fun push(state: Pair<List<Int>, List<Int>>) {
        if (stack.lastOrNull() == state) return
        stack += state.first.toList() to state.second.toList()
        while (stack.size > limit) stack.removeAt(0)
    }

    fun pop(): Pair<List<Int>, List<Int>>? = if (stack.isEmpty()) null else stack.removeAt(stack.lastIndex)
}
