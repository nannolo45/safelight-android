package dev.spektracam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.text.TextPaint
import android.text.TextUtils
import android.view.View

/** 1.5.186: the steps of developing a photo, and where each sits on the bar (share of the whole, without and with crystal grain). */
enum class DevelopStep(val label: String, val from: Float, val to: Float, val crystalFrom: Float = from, val crystalTo: Float = to) {
    READ("Reading the RAW", 0f, 0.08f, 0f, 0.05f),
    LIGHT("Measuring the light", 0.08f, 0.16f, 0.05f, 0.10f),
    NOISE("Cleaning the noise", 0.16f, 0.52f, 0.10f, 0.28f),
    FILM("Developing the film", 0.52f, 0.90f),
    CRYSTALS("Developing the crystals", 0.28f, 0.94f),
    SAVE("Saving the photo", 0.90f, 1f, 0.94f, 1f),
}

/** 1.5.186: what the photo being developed is at. One photo is developed at a time ([DevelopJobs.queue]); written by its threads, read by the strip. */
object DevelopProgress {
    @Volatile var step: DevelopStep? = null
        private set
    /** 0 … 1 over the whole photo. */
    @Volatile var done = 0f
        private set
    @Volatile var crystal = false
        private set

    fun start(crystal: Boolean) { this.crystal = crystal; done = 0f; at(DevelopStep.READ) }
    fun at(s: DevelopStep) { step = s; done = if (crystal) s.crystalFrom else s.from }
    /** [f] 0 … 1 of the current step. */
    fun part(f: Float) {
        val s = step ?: return
        val a = if (crystal) s.crystalFrom else s.from; val b = if (crystal) s.crystalTo else s.to
        done = maxOf(done, a + (b - a) * f.coerceIn(0f, 1f))
    }
    fun clear() { step = null; done = 0f }
}

/**
 * 1.5.186 (Tom, after AaronFilm's camera): the bar in the free height between the picture and the boxes: which step the
 * photo is at and how many wait. With Develop later it also starts and pauses the waiting photos (a tap).
 */
class DevelopStrip(c: Context) : View(c) {
    /** [busy]: a photo is being developed; [waiting]: photos after it; [later]: Develop later is on; [stopping]: paused, the last photo is being finished; [video] (1.5.211): RAW videos wait, not photos. */
    class State(val busy: Boolean, val waiting: Int, val later: Boolean, val stopping: Boolean = false, val video: Boolean = false) {
        val shown get() = busy || (later && waiting > 0)
        /** What a tap does: "start", "pause" or null. */
        val action: String? get() = when {
            !later || waiting <= 0 || stopping -> null
            busy -> "pause"
            else -> "start"
        }
    }

    var state = State(false, 0, false)
        set(v) {
            field = v
            isClickable = v.action != null
            contentDescription = listOfNotNull(left(), right().ifEmpty { null }).joinToString(". ")
            invalidate()
        }

    /** 1.5.206: while photos wait, the left half opens the lab (choose how each is developed), the right half develops them as they are. */
    val lab get() = state.action == "start"
    /** The last tap was on the lab's half. */
    val labTapped get() = lab && downX in 0f..width / 2f
    private var downX = -1f
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) downX = e.x
        return super.onTouchEvent(e)
    }
    /** A tap without a finger (TalkBack) develops. */
    override fun performAccessibilityAction(action: Int, args: android.os.Bundle?): Boolean { downX = -1f; return super.performAccessibilityAction(action, args) }

    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = Ui.dp(c, 11.5f).toFloat() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private fun d(v: Float) = Ui.dp(context, v).toFloat()

    private fun count(n: Int) = Tr.t("$n waiting")
    private fun videos(n: Int) = if (n == 1) Tr.t("1 RAW video") else Tr.t("{0} RAW videos").replace("{0}", "$n")
    private fun left(): String = if (state.video) videos(state.waiting) + " · " + Tr.t("Lab") + " ›" else if (state.busy) Tr.t((DevelopProgress.step ?: DevelopStep.READ).label) else count(state.waiting) + if (lab) " · " + Tr.t("Lab") + " ›" else ""
    private fun right(): String = when {
        state.action == "start" -> Tr.t("Develop now")
        state.waiting > 0 && state.busy -> count(state.waiting)
        else -> ""
    }

    override fun onDraw(cv: Canvas) {
        val pad = d(18f); val w = width - 2 * pad
        val lineH = d(2f); val lineY = (height + d(H)) / 2f - d(4f)
        val base = lineY - d(5f)
        tp.typeface = Fonts.sansSemi
        var end = width - pad
        // Start or pause, at the right end.
        val act = state.action
        if (act != null) {
            val s = d(9f); val top = base - s + d(0.5f)
            p.color = Ui.ACCENT_TEXT
            if (act == "start") cv.drawPath(android.graphics.Path().apply { moveTo(end - s, top); lineTo(end, top + s / 2); lineTo(end - s, top + s); close() }, p)
            else { cv.drawRect(end - s, top, end - s * 0.62f, top + s, p); cv.drawRect(end - s * 0.38f, top, end, top + s, p) }
            end -= s + d(6f)
        }
        val r = right()
        if (r.isNotEmpty()) {
            tp.color = if (act == "start") Ui.ACCENT_TEXT else Ui.SOFT
            val rw = tp.measureText(r)
            cv.drawText(r, end - rw, base, tp); end -= rw + d(10f)
        }
        tp.color = Ui.PAPER
        cv.drawText(TextUtils.ellipsize(left(), tp, end - pad, TextUtils.TruncateAt.END).toString(), pad, base, tp)
        p.color = Ui.LINE
        cv.drawRect(pad, lineY, pad + w, lineY + lineH, p)
        if (state.busy) {
            p.color = Ui.ACCENT
            cv.drawRect(pad, lineY, pad + w * DevelopProgress.done.coerceIn(0f, 1f), lineY + lineH, p)
            // The numbers come from the developing threads: look again a few times a second while it is on screen.
            postInvalidateDelayed(120)
        }
    }

    companion object {
        /** Height it needs, dp. */
        const val H = 25f
    }
}
