package dev.spektracam

import android.content.Context
import android.text.TextPaint
import android.util.AttributeSet
import android.util.TypedValue
import android.widget.TextView

/**
 * 1.5.156: a one-line text that steps down from its own size to [MIN_SP] when it doesn't fit its room, and is only then
 * cut with "…" (the look's name in the shoot screen's top bar). Sized while measuring, so it never shows a wrong size first.
 */
class FitTextView @JvmOverloads constructor(c: Context, attrs: AttributeSet? = null) : TextView(c, attrs) {
    private val full = textSize

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        if (MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED) {
            val room = MeasureSpec.getSize(widthSpec) - compoundPaddingLeft - compoundPaddingRight
            val min = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, MIN_SP, resources.displayMetrics)
            val step = resources.displayMetrics.density / 2
            val p = TextPaint(paint)
            var size = full
            while (size > min) {
                p.textSize = size
                if (Math.ceil(p.measureText(text.toString()).toDouble()) <= room) break
                size = (size - step).coerceAtLeast(min)
            }
            if (size != textSize) setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
        }
        super.onMeasure(widthSpec, heightSpec)
    }

    private companion object { const val MIN_SP = 16f }
}
