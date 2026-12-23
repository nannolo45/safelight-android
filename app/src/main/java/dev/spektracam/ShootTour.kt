package dev.spektracam

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.min
import kotlin.math.sin

/**
 * 1.5.134 (Tom, 20 Dec: "guides the user after the setup to show them around the app"; idea from Unspektrawesome's
 * camera guide): a walk over the real shoot screen. Everything but the control being explained is dimmed, a card
 * says what it does, and gestures are drawn as a finger moving over the live view. The steps are built by the shoot
 * screen from the person's own boxes, gestures and lenses ([MainActivity.startTour]); a step whose control isn't on
 * screen is passed over.
 *
 * Nothing in the camera reacts while the walk is on (the overlay takes every touch), except what a step's own button
 * does (opening the looks to show the film strip). Back (the shoot screen passes it on), Skip or the last step end it.
 */
class ShootTour(private val activity: Activity, private val steps: List<Step>, private val onEnd: () -> Unit) : FrameLayout(activity) {

    /** A finger gesture drawn over [Step.target]: [dir] u r d l, or t = tap, 2 = double tap; [fingers] 1 or 2. */
    class Gesture(val dir: Char, val fingers: Int, val caption: String)

    data class Step(
        val title: String,
        val body: String,
        /** The control to point at (null = none: the card alone, in the middle). */
        val target: (() -> View?)? = null,
        /** Drawn over the target in turn, with their captions under the body. */
        val gestures: List<Gesture> = emptyList(),
        val next: String = "Next",
        /** Runs when Next is pressed on this step (before moving on). */
        val onNext: (() -> Unit)? = null,
        /** Runs when the walk leaves this step, either way. */
        val onLeave: (() -> Unit)? = null,
        /** Must be on screen, or the step is passed over. */
        val required: Boolean = true,
        /** 1.5.135 (Tom: "each part of the tutorial should be skippable"): the part this step belongs to. */
        val part: String = "",
        /** Runs when the walk arrives at this step, before the control is looked for (open a page, scroll to it). */
        val onEnter: (() -> Unit)? = null,
        /** 1.5.161: remembered once shown, so a later update's walk of new steps ([WhatsNew]) leaves it out. */
        val key: String = "",
        /** 1.5.168 (Tom: "a bit too wall of text"): a short list under the body, each with a picture, name and a few words. */
        val rows: List<Row> = emptyList(),
    )

    class Row(val icon: android.graphics.drawable.Drawable?, val name: String, val line: String, val iconPad: Float = 0f)

    private fun dp(v: Float) = Ui.dp(activity, v)
    private var index = -1
    private val hole = RectF()
    private var hasHole = false
    private val dim = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB3000000.toInt() }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Ui.ACCENT; strokeWidth = Ui.dp(activity, 2f).toFloat() }
    private val finger = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val path = Path()
    private val card: LinearLayout
    private val eyebrow: TextView
    private val title: TextView
    private val body: TextView
    private val rowsBox: LinearLayout
    private val now: TextView
    private val backBtn: TextView
    private val nextBtn: TextView
    private val skipPart: TextView
    private var anim: ValueAnimator? = null
    private var phase = 0f
    private var gestureAt = -1

    init {
        setWillNotDraw(false)
        isClickable = true
        card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(14f), dp(18f), dp(10f))
            background = Ui.rounded(Ui.CARD, dp(Ui.R_CARD).toFloat(), Ui.LINE, dp(1f))
            elevation = dp(6f).toFloat()
            isClickable = true
        }
        eyebrow = TextView(activity).apply { textSize = 11f; setTextColor(Ui.ACCENT); typeface = Fonts.sansSemi; letterSpacing = 0.12f; Tr.skip(this) }
        title = TextView(activity).apply { textSize = 19f; setTextColor(Ui.PAPER); typeface = Fonts.sansSemi }
        body = TextView(activity).apply { textSize = 14f; setTextColor(Ui.SOFT); setLineSpacing(0f, 1.15f) }
        now = TextView(activity).apply {
            textSize = 14f; setTextColor(Ui.PAPER); setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
            background = Ui.rounded(Ui.SEL_FILL, dp(Ui.R_CONTROL).toFloat(), Ui.ACCENT, dp(1f))
            setOnClickListener { nextGesture() }
        }
        val topRow = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        topRow.addView(eyebrow, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topRow.addView(TextView(activity).apply {
            text = "End tour"; textSize = 13f; setTextColor(Ui.SOFT); typeface = Fonts.sansMedium; gravity = Gravity.CENTER
            setPadding(dp(10f), dp(6f), 0, dp(6f)); setOnClickListener { end() }
        })
        card.addView(topRow)
        card.addView(title, Ui.matchWrap().apply { topMargin = dp(4f) })
        card.addView(body, Ui.matchWrap().apply { topMargin = dp(6f) })
        rowsBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        card.addView(rowsBox, Ui.matchWrap().apply { topMargin = dp(4f) })
        card.addView(now, Ui.matchWrap().apply { topMargin = dp(10f) })
        val buttons = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        skipPart = TextView(activity).apply {
            text = "Skip this part"; textSize = 14f; setTextColor(Ui.SOFT); typeface = Fonts.sansMedium; gravity = Gravity.CENTER
            setPadding(0, 0, dp(12f), 0); setOnClickListener { skipPart() }
        }
        buttons.addView(skipPart, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44f)))
        buttons.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        backBtn = TextView(activity).apply {
            text = "Back"; textSize = 14f; setTextColor(Ui.SOFT); typeface = Fonts.sansMedium; gravity = Gravity.CENTER
            setPadding(dp(12f), 0, dp(12f), 0); setOnClickListener { go(-1) }
        }
        buttons.addView(backBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44f)))
        nextBtn = TextView(activity).apply {
            textSize = 14f; setTextColor(Ui.ON); typeface = Fonts.sansSemi; gravity = Gravity.CENTER
            setPadding(dp(20f), 0, dp(20f), 0)
            background = Ui.rounded(Ui.ACCENT, dp(Ui.R_CONTROL).toFloat())
            setOnClickListener { steps.getOrNull(index)?.onNext?.invoke(); if (index == steps.lastIndex) end() else go(1) }
        }
        buttons.addView(nextBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42f)).apply { marginStart = dp(4f) })
        card.addView(buttons, Ui.matchWrap().apply { topMargin = dp(10f) })
        addView(card, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    /** Puts the walk over [host] and shows the first step. */
    fun start(host: ViewGroup) {
        // 1.5.170: Settings' tour card stops standing out once the tour has been visited.
        activity.getSharedPreferences("spektracam", android.content.Context.MODE_PRIVATE).edit().putBoolean(PREF_VISITED, true).apply()
        host.addView(this, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (ValueAnimator.areAnimatorsEnabled()) { alpha = 0f; animate().alpha(1f).setDuration(220).start() }
        index = -1
        go(1)
        if (ValueAnimator.areAnimatorsEnabled()) anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1600; repeatCount = ValueAnimator.INFINITE
            addUpdateListener { phase = it.animatedValue as Float; invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationRepeat(a: android.animation.Animator) { nextGesture() }
            })
            start()
        }
    }

    val step: Int get() = index

    fun end() {
        if (parent == null) return
        steps.getOrNull(index)?.onLeave?.invoke()
        anim?.cancel(); anim = null
        (parent as? ViewGroup)?.removeView(this)
        onEnd()
    }

    private fun shown(s: Step): Boolean {
        val t = s.target ?: return true
        val v = t() ?: return !s.required
        // A control that hasn't been laid out yet (the walk starting with the screen) counts by its visibility.
        return v.isShown && (!v.isLaidOut || v.width > 0 && v.height > 0) || !s.required
    }

    /** Jumps to the first step of the next part (or ends the walk after the last part). */
    fun skipPart() {
        val part = steps.getOrNull(index)?.part ?: return
        val first = (index + 1..steps.lastIndex).firstOrNull { steps[it].part != part } ?: run { end(); return }
        go(1, from = first - 1)
    }

    /** Moves [dir] steps (±1) from [from], passing over steps whose control isn't on screen. */
    fun go(dir: Int, from: Int = index) {
        var i = from
        var old = steps.getOrNull(index)
        fun leave() { old?.onLeave?.invoke(); old = null }
        while (true) {
            i += dir
            if (i < 0) { if (old == null) show(index, enteredAlready = false); return }
            if (i > steps.lastIndex) { end(); return }
            // A step that opens its own page or scrolls first: let it, then look for its control.
            if (steps[i].onEnter != null && steps[i].target != null) {
                leave(); steps[i].onEnter?.invoke()
                if (shown(steps[i])) { show(i, enteredAlready = true); return }
                steps[i].onLeave?.invoke()
                continue
            }
            if (shown(steps[i])) break
        }
        leave()
        show(i, enteredAlready = false)
    }

    private fun show(i: Int, enteredAlready: Boolean) {
        index = i
        val s = steps[i]
        if (!enteredAlready) s.onEnter?.invoke()
        WhatsNew.markSeen(activity, s.key)
        val partSteps = steps.indices.filter { steps[it].part == s.part }
        val label = if (s.part.isEmpty()) Tr.t("SHOW ME AROUND") else Tr.t(s.part).uppercase()
        eyebrow.text = label + "  ·  ${partSteps.indexOf(i) + 1} / ${partSteps.size}"
        skipPart.visibility = if (s.part.isNotEmpty() && i < steps.lastIndex) View.VISIBLE else View.INVISIBLE
        title.text = s.title
        body.text = s.body
        body.visibility = if (s.body.isEmpty()) View.GONE else View.VISIBLE
        rowsBox.removeAllViews()
        for (r in s.rows) rowsBox.addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5f), 0, dp(5f))
            addView(android.widget.ImageView(activity).apply { setImageDrawable(r.icon); scaleType = android.widget.ImageView.ScaleType.FIT_CENTER; dp(r.iconPad).let { setPadding(it, it, it, it) } },
                LinearLayout.LayoutParams(dp(30f), dp(38f)).apply { rightMargin = dp(12f) })
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(activity).apply { text = r.name; textSize = 14f; setTextColor(Ui.PAPER); typeface = Fonts.sansSemi; Tr.skip(this) })
                addView(TextView(activity).apply { text = r.line; textSize = 13f; setTextColor(Ui.SOFT) })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }, Ui.matchWrap())
        rowsBox.visibility = if (s.rows.isEmpty()) View.GONE else View.VISIBLE
        nextBtn.text = if (i == steps.lastIndex && s.next == "Next") "Done" else s.next
        backBtn.visibility = if (i == 0) View.INVISIBLE else View.VISIBLE
        gestureAt = -1
        nextGesture()
        // Targets can move when a step opens something: place the card once the screen has settled.
        post { place() }
        postDelayed({ if (index == i) place() }, 320)
        if (ValueAnimator.areAnimatorsEnabled()) { card.alpha = 0f; card.animate().alpha(1f).setDuration(200).setInterpolator(DecelerateInterpolator()).start() }
    }

    private fun nextGesture() {
        val g = steps.getOrNull(index)?.gestures.orEmpty()
        if (g.isEmpty()) { now.visibility = View.GONE; return }
        gestureAt = (gestureAt + 1) % g.size
        now.visibility = View.VISIBLE
        now.text = g[gestureAt].caption + "   ${gestureAt + 1} / ${g.size}"
    }

    private fun targetRect(): Boolean {
        val v = steps.getOrNull(index)?.target?.invoke() ?: return false
        if (!v.isShown || v.width == 0) return false
        val a = IntArray(2); val b = IntArray(2)
        v.getLocationInWindow(a); getLocationInWindow(b)
        val r = Rect(a[0] - b[0], a[1] - b[1], a[0] - b[0] + v.width, a[1] - b[1] + v.height)
        val pad = dp(6f)
        // Kept inside the screen, so the ring shows all round a control at an edge.
        val inset = dp(2f)
        hole.set(maxOf(r.left - pad, inset).toFloat(), maxOf(r.top - pad, inset).toFloat(),
            minOf(r.right + pad, width - inset).toFloat(), minOf(r.bottom + pad, height - inset).toFloat())
        return true
    }

    /** The card goes where it covers the least: under a control in the top half, over one in the bottom half. */
    private fun place() {
        hasHole = targetRect()
        val lp = card.layoutParams as LayoutParams
        val m = dp(14f)
        lp.leftMargin = m; lp.rightMargin = m
        val big = hasHole && hole.height() > height * 0.45f
        lp.gravity = when {
            !hasHole -> Gravity.CENTER_VERTICAL
            big -> Gravity.TOP
            hole.centerY() < height / 2f -> Gravity.BOTTOM
            else -> Gravity.TOP
        }
        lp.topMargin = if (lp.gravity == Gravity.TOP) {
            if (big) dp(56f) else dp(44f)
        } else 0
        lp.bottomMargin = if (lp.gravity == Gravity.BOTTOM) dp(28f) else 0
        // A control in the top half: the card sits just under it rather than at the very bottom.
        if (hasHole && !big && hole.centerY() < height / 2f) { lp.gravity = Gravity.TOP; lp.topMargin = (hole.bottom + dp(16f)).toInt() }
        // A control in the bottom half: the card ends just above it.
        if (hasHole && !big && hole.centerY() >= height / 2f) {
            card.measure(MeasureSpec.makeMeasureSpec(width - 2 * m, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            lp.topMargin = (hole.top - dp(16f) - card.measuredHeight).toInt().coerceAtLeast(dp(36f))
        }
        card.layoutParams = lp
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); post { place() } }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        // A tap on the control being shown moves on, like Next; anything else is held back from the camera.
        if (e.actionMasked == MotionEvent.ACTION_UP && hasHole && hole.contains(e.x, e.y) && steps.getOrNull(index)?.gestures.isNullOrEmpty()) nextBtn.performClick()
        return true
    }

    override fun dispatchDraw(canvas: Canvas) {
        val s = steps.getOrNull(index)
        val gestures = s?.gestures.orEmpty()
        if (hasHole) targetRect()
        path.reset()
        path.fillType = Path.FillType.EVEN_ODD
        path.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
        val rad = dp(14f).toFloat()
        if (hasHole && gestures.isEmpty()) path.addRoundRect(hole, rad, rad, Path.Direction.CW)
        dim.alpha = if (gestures.isNotEmpty()) 0x80 else 0xB3
        canvas.drawPath(path, dim)
        if (hasHole && gestures.isEmpty()) {
            // One slow breath of the ring, so the eye finds it.
            ring.alpha = (150 + 105 * sin(phase * Math.PI * 2).toFloat().let { (it + 1f) / 2f }).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(hole, rad, rad, ring)
        }
        if (gestures.isNotEmpty() && gestureAt >= 0) drawGesture(canvas, gestures[gestureAt])
        super.dispatchDraw(canvas)
    }

    /** A finger (or two) drawing [g] in the middle of the target, as the gesture pages of 1.5.69 did on a screenshot. */
    private fun drawGesture(canvas: Canvas, g: Gesture) {
        val area = if (hasHole) hole else RectF(0f, 0f, width.toFloat(), height.toFloat())
        // The card covers part of the view: draw in the free part.
        val cardTop = card.top.toFloat(); val cardBottom = card.bottom.toFloat()
        val free = if (cardTop > area.centerY()) RectF(area.left, area.top, area.right, min(area.bottom, cardTop))
            else RectF(area.left, maxOf(area.top, cardBottom), area.right, area.bottom)
        val cx = free.centerX(); val cy = free.centerY()
        val len = min(free.width(), free.height()) * 0.32f
        val t = phase
        val (dx, dy) = when (g.dir) { 'u' -> 0f to -1f; 'd' -> 0f to 1f; 'l' -> -1f to 0f; 'r' -> 1f to 0f; else -> 0f to 0f }
        val tap = dx == 0f && dy == 0f
        val m = if (tap) 0f else DecelerateInterpolator().getInterpolation((t / 0.7f).coerceIn(0f, 1f))
        val fade = if (t < 0.75f) 1f else (1f - (t - 0.75f) / 0.25f).coerceIn(0f, 1f)
        val sx = cx - dx * len / 2; val sy = cy - dy * len / 2
        val gap = dp(26f).toFloat()
        val r = dp(15f).toFloat()
        for (k in 0 until g.fingers) {
            val ox = if (g.fingers == 2) (if (k == 0) -gap / 2 else gap / 2) * (if (dx == 0f) 1f else 0f) else 0f
            val oy = if (g.fingers == 2) (if (k == 0) -gap / 2 else gap / 2) * (if (dy == 0f) 1f else 0f) else 0f
            val x = sx + dx * len * m + ox; val y = sy + dy * len * m + oy
            if (!tap) {
                finger.alpha = (70 * fade).toInt()
                finger.strokeWidth = r * 1.2f; finger.strokeCap = Paint.Cap.ROUND; finger.style = Paint.Style.STROKE
                canvas.drawLine(sx + ox, sy + oy, x, y, finger)
                finger.style = Paint.Style.FILL
            }
            // A tap pulses; a double tap pulses twice.
            val pulse = if (!tap) 1f else {
                val n = if (g.dir == '2') 2 else 1
                val p = (t * n * 2f) % 1f
                1f - 0.25f * sin(p * Math.PI).toFloat()
            }
            finger.alpha = (220 * fade).toInt()
            canvas.drawCircle(x, y, r * pulse, finger)
            ring.alpha = (255 * fade).toInt()
            canvas.drawCircle(x, y, r * pulse + dp(3f), ring)
        }
    }

    companion object {
        /** Set by setup ("Show me around") or Settings; the shoot screen starts the walk once it is ready. */
        const val PREF_PENDING = "tourPending"
        const val PREF_VISITED = "tourVisited"
    }
}
