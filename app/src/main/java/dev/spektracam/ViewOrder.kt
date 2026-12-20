package dev.spektracam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 1.5.120 (Tom): how looks are ordered inside the film strip's views. Every view keeps either the standard order (a
 * chain set once in Settings › Swipe views: colour before B&W, then Auto WB, sun, moon, by default) or an order of its
 * own, dragged by hand.
 */
object ViewOrder {
    private fun dp(c: Context, v: Float) = Ui.dp(c, v)

    /** Icon of one chain group: colour / B&W discs, the WB icon for Auto, sun, moon. */
    fun icon(c: Context, g: String): Drawable? = when (g) {
        LookTypes.CHROMA_COLOUR, LookTypes.CHROMA_BW -> ChromaIcon(g, Ui.LINE)
        LookTypes.DAY -> c.getDrawable(R.drawable.ic_c_sun)?.mutate()?.apply { setTint(Ui.PAPER) }
        LookTypes.TUNGSTEN -> c.getDrawable(R.drawable.ic_c_moon)?.mutate()?.apply { setTint(Ui.PAPER) }
        else -> c.getDrawable(R.drawable.ic_c_awb)?.mutate()?.apply { setTint(Ui.PAPER) }
    }
    fun groupName(g: String) = when (g) {
        LookTypes.CHROMA_COLOUR -> "Colour"; LookTypes.CHROMA_BW -> "B&W"
        LookTypes.DAY -> "Daylight"; LookTypes.TUNGSTEN -> "Tungsten"; else -> "Auto WB"
    }

    /** One tile of the chain: icon over its name. */
    private fun tile(c: Context, g: String, small: Boolean = false): LinearLayout = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        background = Ui.rounded(Ui.CHIP, dp(c, 10f).toFloat(), Ui.LINE, dp(c, 1f))
        val s = if (small) 18f else 24f
        setPadding(dp(c, if (small) 6f else 10f), dp(c, 6f), dp(c, if (small) 6f else 10f), dp(c, 6f))
        addView(ImageView(c).apply { setImageDrawable(icon(c, g)) }, LinearLayout.LayoutParams(dp(c, s), dp(c, s)))
        if (!small) addView(TextView(c).apply { text = Tr.t(groupName(g)); textSize = 11f; setTextColor(Ui.SOFT); maxLines = 1; gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(c, 3f) })
        contentDescription = Tr.t(groupName(g))
    }

    /** A sideways list of tiles with a › drawn in each gap: the links of the chain. */
    private class ChainRow(c: Context, gap: Int, moved: (Int, Int) -> Unit, dropped: () -> Unit) : ReorderList(c, gap, moved, true, dropped) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.MUTED; textSize = Ui.dp(c, 16f).toFloat(); textAlign = Paint.Align.CENTER }
        init { setWillNotDraw(false); gravity = Gravity.CENTER_VERTICAL }
        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            for (i in 0 until childCount - 1) {
                val a = getChildAt(i); val b = getChildAt(i + 1)
                canvas.drawText("›", (a.right + b.left) / 2f, height / 2f + p.textSize / 3f, p)
            }
        }
    }

    /**
     * The chain for Settings: two links (colour · B&W, and Auto · sun · moon), ≡ swaps which link sorts first, tiles
     * are held and dragged sideways. Under it, the six groups in the order that results. [changed] runs after each drop.
     */
    fun chainEditor(c: Context, store: Store, changed: () -> Unit): View {
        val col = Ui.vstack(c, 8f)
        var chain = store.viewOrdering.chain
        val result = FlowLayout(c, 0, dp(c, 6f))
        fun save() { store.viewOrdering = store.viewOrdering.copy(chain = chain); paintResult(c, result, chain); changed() }
        val links = arrayListOf("c", "l").let { if (chain.chromaFirst) it else it.asReversed().toMutableList() }
        val outer = ReorderList(c, dp(c, 6f), { from, to -> links.add(to, links.removeAt(from)) }) { chain = chain.copy(chromaFirst = links.first() == "c"); save() }
        for (link in links.toList()) {
            val groups = (if (link == "c") chain.chroma else chain.light).toMutableList()
            val row = ChainRow(c, dp(c, 18f), { from, to -> groups.add(to, groups.removeAt(from)) }) {
                chain = if (link == "c") chain.copy(chroma = groups.toList()) else chain.copy(light = groups.toList()); save()
            }
            groups.forEach { g -> tile(c, g).let { row.addRow(it, it) } }
            val handle = TextView(c).apply { text = "≡"; textSize = 20f; gravity = Gravity.CENTER; setTextColor(Ui.SOFT); contentDescription = Tr.t("Drag to move") }
            val box = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = Ui.rounded(Ui.CARD, dp(c, 12f).toFloat(), Ui.LINE, dp(c, 1f)); setPadding(0, dp(c, 6f), dp(c, 6f), dp(c, 6f))
                addView(handle, LinearLayout.LayoutParams(dp(c, 36f), dp(c, 48f)))
                addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            outer.addRow(box, handle)
        }
        col.addView(outer, Ui.matchWrap())
        col.addView(Ui.caps(c, "Looks come in this order"))
        col.addView(result, Ui.matchWrap())
        paintResult(c, result, chain)
        col.addView(Ui.label(c, Tr.t("Within each group a view keeps its own order: slow to fast film, Recent by use."), 11f, Ui.MUTED))
        return col
    }

    /** The six groups in order: pairs of small tiles (colour/B&W + light), joined by ›. */
    private fun paintResult(c: Context, row: ViewGroup, chain: StripViews.Chain) {
        row.removeAllViews()
        val pairs = StripViews.Chain.CHROMAS.flatMap { ch -> StripViews.Chain.LIGHTS.map { l -> ch to l } }
            .sortedBy { (ch, l) -> chain.rank(LookTypes.Kind(if (ch == LookTypes.CHROMA_BW) LookTypes.BW else LookTypes.COLOUR, l == LookTypes.TUNGSTEN, "f", 0, l == LookTypes.DAY)) }
        pairs.forEachIndexed { i, (ch, l) ->
            if (i > 0) row.addView(TextView(c).apply { text = "›"; textSize = 15f; setTextColor(Ui.MUTED); gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(dp(c, 14f), ViewGroup.LayoutParams.WRAP_CONTENT))
            row.addView(LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
                background = Ui.rounded(Ui.CHIP, dp(c, 8f).toFloat(), Ui.LINE, dp(c, 1f)); setPadding(dp(c, 5f), dp(c, 4f), dp(c, 5f), dp(c, 4f))
                contentDescription = Tr.t(groupName(ch)) + " " + Tr.t(groupName(l))
                addView(ImageView(c).apply { setImageDrawable(icon(c, ch)) }, LinearLayout.LayoutParams(dp(c, 16f), dp(c, 16f)).apply { marginEnd = dp(c, 3f) })
                addView(ImageView(c).apply { setImageDrawable(icon(c, l)) }, LinearLayout.LayoutParams(dp(c, 16f), dp(c, 16f)))
            })
        }
    }

    /** "Standard order" or "Your order", for a view's row. */
    fun label(store: Store, view: String) = Tr.t(if (store.viewOrdering.isCustom(view)) "Your order" else "Standard order")

    /** The ⇅ button that opens a view's order. */
    fun button(c: Context, store: Store, lib: LookLibrary, view: String, done: () -> Unit): View = TextView(c).apply {
        text = "⇅"; textSize = 17f; gravity = Gravity.CENTER; setTextColor(Ui.PAPER)
        background = Ui.rounded(Ui.C3, dp(c, 17f).toFloat())
        contentDescription = Tr.t("Order of the looks in") + " " + StripViews.name(view, lib, store.smartViews)
        setOnClickListener { editor(c, store, lib, view, done) }
    }

    /**
     * A view's order: Standard (the chain) or Yours. Yours lists the view's looks to drag by ≡ (Film types: one type at
     * a time). Looks that join the view later come after yours, in the standard order.
     */
    fun editor(c: Context, store: Store, lib: LookLibrary, view: String, done: () -> Unit) {
        val smarts = store.smartViews
        val col = Ui.vstack(c, 10f).apply { setPadding(dp(c, 20f), dp(c, 8f), dp(c, 20f), 0) }
        var set = LookTypes.TYPES.first()
        fun build() {
            col.removeAllViews()
            val o = store.viewOrdering
            val custom = o.isCustom(view)
            col.addView(Ui.segmented(c, listOf(Tr.t("Standard order"), Tr.t("Your order")), if (custom) 1 else 0) { i ->
                val cur = store.viewOrdering
                store.viewOrdering = if (i == 1 && !cur.isCustom(view))
                    cur.copy(custom = cur.custom + (view to StripViews.viewLooks(lib, smarts, view, cur).map { it.id }))
                else if (i == 0) cur.copy(custom = cur.custom - view) else cur
                build()
            })
            if (!custom) {
                col.addView(Ui.label(c, Tr.t("The order set in Settings › Looks, editor & develop › Swipe views, the same in every view:"), 12f, Ui.SOFT))
                val row = FlowLayout(c, 0, dp(c, 6f))
                paintResult(c, row, o.chain)
                col.addView(row, Ui.matchWrap())
                return
            }
            col.addView(Ui.label(c, Tr.t("Drag ≡ to move a look. Looks added to this view later go after yours, in the standard order."), 12f, Ui.SOFT))
            if (view == LookTypes.VIEW_TYPES) {
                val flow = FlowLayout(c, dp(c, 6f), dp(c, 6f))
                LookTypes.TYPES.forEach { k ->
                    flow.addView(Ui.chip(c, Tr.t(LookTypes.railName(k)), k == set, 34f) { set = k; build() }.apply {
                        textSize = 12.5f; layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(c, 34f))
                    })
                }
                col.addView(flow)
            }
            val shown = (if (view == LookTypes.VIEW_TYPES) StripViews.looks(lib, smarts, view, set, LookTypes.ANY, LookTypes.ANY, o)
                else StripViews.viewLooks(lib, smarts, view, o)).toMutableList()
            val list = ReorderList(c, dp(c, 4f), { from, to -> shown.add(to, shown.removeAt(from)) }) {
                val cur = store.viewOrdering
                val full = StripViews.viewLooks(lib, smarts, view, cur).map { it.id }
                store.viewOrdering = cur.copy(custom = cur.custom + (view to StripViews.reorderSubset(full, shown.map { it.id })))
            }
            for (e in shown.toList()) {
                val k = LookTypes.kind(e)
                val handle = TextView(c).apply { text = "≡"; textSize = 20f; gravity = Gravity.CENTER; setTextColor(Ui.SOFT); contentDescription = Tr.t("Drag to move") + " " + e.name }
                val row = LinearLayout(c).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(c, 44f)
                    background = Ui.rounded(Ui.CHIP, dp(c, 10f).toFloat(), Ui.LINE, dp(c, 1f)); setPadding(0, dp(c, 2f), dp(c, 8f), dp(c, 2f))
                    addView(handle, LinearLayout.LayoutParams(dp(c, 36f), dp(c, 40f)))
                    addView(ImageView(c).apply { setImageDrawable(Canister.drawable(e)); scaleType = ImageView.ScaleType.FIT_XY },
                        LinearLayout.LayoutParams(dp(c, 20f), dp(c, 28f)).apply { marginEnd = dp(c, 10f) })
                    addView(TextView(c).apply { text = e.name; textSize = 13.5f; setTextColor(Ui.PAPER); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    val light = StripViews.lightOf(k)
                    if (light != LookTypes.ANY) addView(ImageView(c).apply { setImageDrawable(icon(c, light)) }, LinearLayout.LayoutParams(dp(c, 16f), dp(c, 16f)).apply { marginStart = dp(c, 6f) })
                    if (k.type == LookTypes.BW) addView(ImageView(c).apply { setImageDrawable(icon(c, LookTypes.CHROMA_BW)) }, LinearLayout.LayoutParams(dp(c, 16f), dp(c, 16f)).apply { marginStart = dp(c, 6f) })
                }
                list.addRow(row, handle)
            }
            col.addView(list, Ui.matchWrap())
            if (shown.isEmpty()) col.addView(Ui.label(c, Tr.t("No looks in this view yet."), 12f, Ui.MUTED))
            col.addView(Ui.chip(c, Tr.t("Start again from the standard order"), false, 36f) {
                val cur = store.viewOrdering
                val reset = cur.copy(custom = cur.custom - view)
                store.viewOrdering = reset.copy(custom = reset.custom + (view to StripViews.viewLooks(lib, smarts, view, reset).map { it.id })); build()
            }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(c, 36f)) })
        }
        build()
        val sv = android.widget.ScrollView(c).apply { addView(col) }
        TrAlert(c).setTitle(Tr.t("Order") + " · " + StripViews.name(view, lib, smarts))
            .setView(FrameLayout(c).apply { addView(sv) })
            .setPositiveButton("Done", null)
            .setOnDismissListener { done() }
            .show()
    }
}
