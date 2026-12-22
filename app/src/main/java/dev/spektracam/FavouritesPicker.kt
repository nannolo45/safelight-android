package dev.spektracam

import android.content.Context
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 1.5.150 (Tom: "tapping on favourites should let you add stocks from a filterable and sortable list/grid"):
 * every look as a grid of tiles; tap one to put it in Favourites (the Quick folder) or take it out. Search, film type,
 * colour and sort narrow and order the grid; ticked tiles are the favourites. Changes save as you tap.
 */
object FavouritesPicker {
    const val SORT_TYPE = "type"; const val SORT_NAME = "name"; const val SORT_SPEED = "speed"; const val SORT_RECENT = "recent"

    /** The looks the picker shows for these filters, in the chosen order ([type] ANY = all, PHONE = the phone look). */
    fun list(lib: LookLibrary, query: String, type: String, chroma: String, sort: String, favFirst: Boolean): List<LookEntry> {
        val q = query.trim().lowercase()
        val quick = lib.folderById(LookFolder.QUICK)
        val ls = StripViews.allLooks(lib).distinctBy { it.id }.map { it to LookTypes.kind(it) }.filter { (e, k) ->
            k.type != null && (q.isEmpty() || e.name.lowercase().contains(q)) &&
                (if (type == LookTypes.PHONE) k.phone else type == LookTypes.ANY || LookTypes.matches(k, type, LookTypes.ANY)) &&
                (k.phone || LookTypes.chromaOk(k, chroma))
        }
        val order: Comparator<Pair<LookEntry, LookTypes.Kind>> = when (sort) {
            SORT_NAME -> compareBy { it.first.name.lowercase() }
            SORT_SPEED -> compareBy<Pair<LookEntry, LookTypes.Kind>> { it.second.iso }.thenBy { it.first.name.lowercase() }
            SORT_RECENT -> compareByDescending<Pair<LookEntry, LookTypes.Kind>> { lib.lastUsed[it.first.id] ?: 0L }.thenBy { it.first.name.lowercase() }
            else -> compareBy<Pair<LookEntry, LookTypes.Kind>> { LookTypes.RAIL.indexOf(LookTypes.homeSet(it.second)).let { i -> if (i < 0) 99 else i } }
                .thenBy { it.second.iso }.thenBy { it.first.name.lowercase() }
        }
        val sorted = ls.sortedWith(order).map { it.first }
        return if (favFirst && quick != null) sorted.sortedBy { if (lib.inFolder(quick, it.id)) 0 else 1 } else sorted
    }

    fun show(c: Context, store: Store, lib: LookLibrary, done: () -> Unit) {
        fun dp(v: Float) = Ui.dp(c, v)
        val quick = lib.folderById(LookFolder.QUICK) ?: return
        var query = ""; var type = LookTypes.ANY; var chroma = LookTypes.ANY; var sort = SORT_TYPE; var favFirst = false
        val col = Ui.vstack(c, 8f).apply { setPadding(dp(18f), dp(8f), dp(18f), dp(8f)) }
        val search = EditText(c).apply {
            setSingleLine(); hint = Tr.t("Search looks or film stocks"); textSize = 14f
            setTextColor(Ui.PAPER); setHintTextColor(Ui.MUTED)
            background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f)); setPadding(dp(12f), 0, dp(12f), 0)
        }
        col.addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40f)))
        val count = Ui.label(c, "", 12f, Ui.SOFT)
        val grid = FlowLayout(c, dp(6f), dp(6f))
        val rows = ArrayList<() -> Unit>()
        fun fill() {
            grid.removeAllViews()
            val ls = list(lib, query, type, chroma, sort, favFirst)
            count.text = "${lib.folderLooks(quick).size} " + Tr.t("in Favourites") + " · ${ls.size} " + Tr.t(if (ls.size == 1) "look shown" else "looks shown")
            for (e in ls) {
                val tile = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(3f), dp(6f), dp(3f), dp(4f)) }
                val tick = TextView(c).apply { text = "✓"; textSize = 12f; gravity = Gravity.CENTER; setTextColor(Ui.ON); background = Ui.rounded(Ui.ACCENT, dp(9f).toFloat()) }
                val frame = FrameLayout(c)
                frame.addView(ImageView(c).apply { setImageDrawable(Canister.drawable(e)); scaleType = ImageView.ScaleType.FIT_CENTER }, FrameLayout.LayoutParams(dp(40f), dp(52f), Gravity.CENTER))
                frame.addView(tick, FrameLayout.LayoutParams(dp(18f), dp(18f), Gravity.TOP or Gravity.END))
                tile.addView(frame, LinearLayout.LayoutParams(dp(56f), dp(54f)))
                tile.addView(TextView(c).apply { text = e.name; textSize = 10.5f; gravity = Gravity.CENTER; setTextColor(Ui.PAPER); maxLines = 2; minLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END },
                    LinearLayout.LayoutParams(dp(64f), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2f) })
                fun paint() {
                    val on = lib.inFolder(quick, e.id)
                    tile.background = Ui.rounded(if (on) Ui.SEL_FILL else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else Ui.LINE, dp(1f))
                    tick.visibility = if (on) android.view.View.VISIBLE else android.view.View.INVISIBLE
                    tile.contentDescription = e.name + ", " + Tr.t(if (on) "in Favourites" else "not in Favourites")
                }
                paint()
                tile.setOnClickListener {
                    // Restyle in place (no rebuild), so the grid keeps its place.
                    if (lib.inFolder(quick, e.id)) lib.removeFromFolder(LookFolder.QUICK, e.id) else lib.addToFolder(LookFolder.QUICK, e.id)
                    store.saveLibrary(lib); paint()
                    count.text = "${lib.folderLooks(quick).size} " + Tr.t("in Favourites") + " · ${ls.size} " + Tr.t(if (ls.size == 1) "look shown" else "looks shown")
                }
                grid.addView(tile, ViewGroup.LayoutParams(dp(72f), ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }
        fun chipRow(label: String, opts: List<Pair<String, String>>, get: () -> String, set: (String) -> Unit) {
            col.addView(Ui.caps(c, label))
            val flow = FlowLayout(c, dp(6f), dp(6f))
            fun paint() {
                flow.removeAllViews()
                for ((k, t) in opts) flow.addView(Ui.chip(c, t, get() == k, 32f) { set(k); rows.forEach { it() }; fill() }.apply {
                    textSize = 12f; layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32f))
                })
            }
            rows += ::paint; paint()
            col.addView(flow)
        }
        chipRow("Film type", (LookTypes.TYPES + LookTypes.PHONE).map { it to Tr.t(LookTypes.railName(it)) }, { type }) { type = it }
        chipRow("Colour", listOf(LookTypes.ANY to Tr.t("C/B&W"), LookTypes.CHROMA_COLOUR to Tr.t("Colour"), LookTypes.CHROMA_BW to Tr.t("B&W")), { chroma }) { chroma = it }
        chipRow("Sort by", listOf(SORT_TYPE to Tr.t("Type"), SORT_NAME to Tr.t("Name"), SORT_SPEED to Tr.t("Speed"), SORT_RECENT to Tr.t("Recently used")), { sort }) { sort = it }
        col.addView(LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(count, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(Ui.chip(c, Tr.t("Favourites first"), favFirst, 32f) { favFirst = !favFirst; fill() }.also { ch ->
                ch.setOnClickListener {
                    favFirst = !favFirst
                    ch.background = Ui.rounded(if (favFirst) Ui.SEL_FILL else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (favFirst) Ui.ACCENT else Ui.LINE, dp(1f))
                    fill()
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32f)))
        })
        col.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { query = s?.toString().orEmpty(); fill() }
        })
        fill()
        val sv = android.widget.ScrollView(c).apply { addView(col) }
        TrAlert(c).setTitle("Favourites")
            .setView(FrameLayout(c).apply { addView(sv) })
            .setPositiveButton("Done") { _, _ -> done() }
            .setOnCancelListener { done() }
            .show()
    }
}
