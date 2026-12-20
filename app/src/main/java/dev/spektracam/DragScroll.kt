package dev.spektracam

import android.content.Context
import android.view.DragEvent
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import kotlin.math.min

/**
 * Scrolling while something is dragged (1.2.1): Android's drag and drop doesn't scroll a list for you, so a look couldn't be
 * dragged past the part of the library or tray that was on screen. These scroll views watch the drag as it passes through
 * them and scroll when the finger is near an edge, faster the closer it gets.
 */
class DragEdgeScroller(private val view: View, private val vertical: Boolean) {
    private var speed = 0
    private val tick = object : Runnable {
        override fun run() {
            if (speed == 0) return
            if (vertical) view.scrollBy(0, speed) else view.scrollBy(speed, 0)
            view.postOnAnimation(this)
        }
    }

    fun onDrag(e: DragEvent) {
        when (e.action) {
            DragEvent.ACTION_DRAG_LOCATION -> {
                val pos = if (vertical) e.y else e.x
                val size = (if (vertical) view.height else view.width).toFloat()
                set(speedFor(pos, size, Ui.dp(view.context, 56f).toFloat(), Ui.dp(view.context, 18f).toFloat()))
            }
            DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DROP, DragEvent.ACTION_DRAG_ENDED -> set(0)
        }
    }

    private fun set(s: Int) {
        val was = speed
        speed = s
        if (s != 0 && was == 0) view.postOnAnimation(tick)
    }

    companion object {
        /** Pixels per frame for a finger at [pos] in a view [size] long: 0 in the middle, up to ±[max] at the edges. */
        fun speedFor(pos: Float, size: Float, zonePx: Float, max: Float): Int {
            if (size <= 0f) return 0
            val zone = min(zonePx, size * 0.2f)
            return when {
                pos < zone -> -(max * (1f - pos / zone).coerceIn(0f, 1f)).toInt().coerceAtLeast(1)
                pos > size - zone -> (max * (1f - (size - pos) / zone).coerceIn(0f, 1f)).toInt().coerceAtLeast(1)
                else -> 0
            }
        }
    }
}

open class DragScrollView(c: Context) : ScrollView(c) {
    private val edge = DragEdgeScroller(this, true)
    override fun dispatchDragEvent(event: DragEvent): Boolean { edge.onDrag(event); return super.dispatchDragEvent(event) }
}

open class DragHScrollView(c: Context) : HorizontalScrollView(c) {
    private val edge = DragEdgeScroller(this, false)
    override fun dispatchDragEvent(event: DragEvent): Boolean { edge.onDrag(event); return super.dispatchDragEvent(event) }
}
