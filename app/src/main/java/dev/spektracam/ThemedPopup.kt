package dev.spektracam

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckedTextView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView

/**
 * 1.4.5: a popup menu in the app's theme. Tom: the stock Android popups ("Open / Hide from the Looks menu") didn't fit
 * the theme. Same calls as android.widget.PopupMenu (menu.add(group, id, order, title), setOnMenuItemClickListener,
 * show), so every menu in the app uses this one. Items whose title starts with "Delete" are drawn as destructive.
 */
class ThemedPopup(private val c: Context, private val anchor: View) {
    class Item(val groupId: Int, val itemId: Int, val order: Int, val title: CharSequence, var isEnabled: Boolean = true) {
        fun setEnabled(on: Boolean): Item { isEnabled = on; return this }
    }

    inner class Items {
        internal val list = mutableListOf<Item>()
        fun add(groupId: Int, itemId: Int, order: Int, title: CharSequence): Item = Item(groupId, itemId, order, title).also { list += it }
        fun add(title: CharSequence): Item = add(0, 0, list.size, title)
        fun size() = list.size
    }

    val menu = Items()
    private var listener: ((Item) -> Boolean)? = null
    private var popup: PopupWindow? = null
    fun setOnMenuItemClickListener(l: (Item) -> Boolean) { listener = l }
    fun dismiss() { popup?.dismiss() }

    /** For tests and TalkBack-free checks: the titles shown, and choosing one as a tap would. */
    fun titles(): List<String> = menu.list.sortedBy { it.order }.map { it.title.toString() }
    fun choose(title: String): Boolean {
        val it = menu.list.firstOrNull { i -> i.title.toString() == title && i.isEnabled } ?: return false
        popup?.dismiss(); return listener?.invoke(it) ?: false
    }

    fun show() {
        last = this
        val dp = { v: Float -> Ui.dp(c, v) }
        val items = menu.list.withIndex().sortedWith(compareBy({ it.value.order }, { it.index })).map { it.value }
        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(4f), 0, dp(4f)) }
        var lastGroup = items.firstOrNull()?.groupId
        val pw = PopupWindow(c)
        for (it in items) {
            if (it.groupId != lastGroup) {
                col.addView(View(c).apply { setBackgroundColor(Ui.LINE) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f)).apply { setMargins(dp(12f), dp(4f), dp(12f), dp(4f)) })
                lastGroup = it.groupId
            }
            val danger = it.title.startsWith("Delete") || it.title.startsWith("Elimina")
            col.addView(TextView(c).apply {
                text = it.title; textSize = 15f; gravity = Gravity.CENTER_VERTICAL
                typeface = if (danger) Fonts.sansSemi else null
                setTextColor(if (danger) DANGER else Ui.PAPER)
                alpha = if (it.isEnabled) 1f else 0.4f
                minHeight = dp(46f); setPadding(dp(16f), dp(8f), dp(20f), dp(8f))
                background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(Ui.C3), null, ColorDrawable(Ui.C3))
                isEnabled = it.isEnabled
                setOnClickListener { _ -> pw.dismiss(); listener?.invoke(it) }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        Tr.attach(col)
        val maxW = (c.resources.displayMetrics.widthPixels * 0.8f).toInt()
        col.measure(View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.AT_MOST), View.MeasureSpec.UNSPECIFIED)
        val w = col.measuredWidth.coerceIn(dp(200f), maxW)
        pw.contentView = ScrollView(c).apply { addView(col); isVerticalScrollBarEnabled = false }
        // 1.5.3: Tom lost "Import a file of codes…": near the bottom of the screen the drop-down shrank to the room left
        // under its anchor and hid the last items in a scroll. Measure the menu, and open it upwards when it doesn't fit below.
        val gap = dp(4f)
        val loc = IntArray(2); anchor.getLocationOnScreen(loc)
        val frame = android.graphics.Rect(); anchor.getWindowVisibleDisplayFrame(frame)
        val pad = dp(10f) // the rounded background's inner padding
        val full = col.measuredHeight + pad
        val below = frame.bottom - (loc[1] + anchor.height) - gap - dp(8f)
        val above = loc[1] - frame.top - gap - dp(8f)
        val up = full > below && above > below
        val h = minOf(full, if (up) above else below).coerceAtLeast(dp(46f))
        pw.width = w; pw.height = h
        pw.setBackgroundDrawable(Ui.rounded(Ui.CHIP, dp(Ui.R_CARD).toFloat(), Ui.LINE, dp(1f)))
        pw.elevation = dp(8f).toFloat()
        pw.isOutsideTouchable = true; pw.isFocusable = true
        popup = pw
        if (up) pw.showAsDropDown(anchor, 0, -(anchor.height + h + gap)) else pw.showAsDropDown(anchor, 0, gap)
    }

    companion object {
        /** The popup shown last (tests). */
        @Volatile var last: ThemedPopup? = null

        /** Destructive actions (Delete): a muted red that reads on every theme. */
        const val DANGER = 0xFFE5735F.toInt()

        /** Dresses an AlertDialog in the app theme: card background, theme text, accent buttons, themed inputs and lists. */
        fun style(d: AlertDialog) {
            val c = d.context
            d.window?.setBackgroundDrawable(android.graphics.drawable.InsetDrawable(
                Ui.rounded(Ui.CARD, Ui.dp(c, Ui.R_CARD).toFloat(), Ui.LINE, Ui.dp(c, 1f)), Ui.dp(c, 16f), Ui.dp(c, 24f), Ui.dp(c, 16f), Ui.dp(c, 24f)))
            d.window?.decorView?.let { paint(it); Ui.accentize(it) }
            for (b in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) d.getButton(b)?.let { btn ->
                val t = btn.text?.toString() ?: ""
                btn.setTextColor(if (b == AlertDialog.BUTTON_POSITIVE && (t.startsWith("Delete") || t.startsWith("Elimina"))) DANGER
                    else if (b == AlertDialog.BUTTON_POSITIVE) Ui.ACCENT else Ui.SOFT)
                btn.typeface = Fonts.sansSemi; btn.isAllCaps = false
            }
            d.listView?.let { lv ->
                lv.divider = ColorDrawable(Ui.LINE); lv.dividerHeight = 0
                lv.selector = ColorDrawable(Ui.C3)
                lv.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
                    override fun onChildViewAdded(parent: View?, child: View?) { child?.let { paint(it) } }
                    override fun onChildViewRemoved(parent: View?, child: View?) {}
                })
            }
        }

        private fun paint(v: View) {
            when (v) {
                is Button -> {}
                is EditText -> {
                    v.setTextColor(Ui.PAPER); v.setHintTextColor(Ui.SOFT)
                    v.backgroundTintList = ColorStateList.valueOf(Ui.ACCENT)
                    v.highlightColor = Ui.C3
                }
                is CheckedTextView -> { v.setTextColor(Ui.PAPER); v.checkMarkTintList = ColorStateList.valueOf(Ui.ACCENT) }
                is TextView -> {
                    // Keep colours a screen set on purpose (e.g. accent hints); recolour only the platform's defaults.
                    val title = v.id == c("alertTitle", v)
                    if (title || v.id == android.R.id.message || isPlatformText(v.currentTextColor)) v.setTextColor(Ui.PAPER)
                    if (title) v.typeface = Fonts.sansSemi
                }
                is ViewGroup -> for (i in 0 until v.childCount) paint(v.getChildAt(i))
            }
            if (v is ListView) v.selector = ColorDrawable(Ui.C3)
        }

        private fun c(name: String, v: View) = v.resources.getIdentifier(name, "id", "android")

        /** The Material dark theme's default text colours (near-white / grey), which the theme replaces. */
        private fun isPlatformText(col: Int): Boolean {
            val r = (col shr 16) and 0xFF; val g = (col shr 8) and 0xFF; val b = col and 0xFF
            return kotlin.math.abs(r - g) < 12 && kotlin.math.abs(g - b) < 12 && r > 150
        }
    }
}
