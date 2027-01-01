package dev.spektracam

import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** 1.5.108 (Tom): a saved filter shown as a swipe view: where the looks come from, film type, light and colour. */
data class SmartView(val id: String, val name: String, val src: String, val type: String, val light: String, val chroma: String,
                     /** 1.5.109 (Tom): the view's colour mark; 0 = the default green. */
                     val colour: Int = 0)

/**
 * 1.5.108 (Tom picked D + E with smart views): the film strip's swipe views. Each of photo and video keeps its own
 * list (order + on/off). The views are the four built in (Film types, Base stocks, Favourites, Recent), each
 * visible top-level folder of yours, and your smart views. Views that appear later (a new folder, a new smart view)
 * join at the end, switched on; views that are gone drop out.
 */
object StripViews {
    const val SMART = "smart:"
    const val SRC_ALL = "all"

    data class Item(val id: String, val on: Boolean)

    private fun esc(s: String) = s.replace("|", "/").replace("\n", " ").replace(";", ",")
    fun serializeSmart(l: List<SmartView>) = l.joinToString(";") { "${it.id}|${esc(it.name)}|${it.src}|${it.type}|${it.light}|${it.chroma}|${Integer.toHexString(it.colour)}" }
    fun parseSmart(s: String?): List<SmartView> = s.orEmpty().split(";").mapNotNull { p ->
        val f = p.split("|"); if (f.size < 6 || f[0].isBlank()) null else SmartView(f[0], f[1], f[2], f[3], f[4], f[5], f.getOrNull(6)?.toLongOrNull(16)?.toInt() ?: 0)
    }
    fun serializeOrder(l: List<Item>) = l.joinToString(",") { "${it.id}|${if (it.on) 1 else 0}" }
    fun parseOrder(s: String?): List<Item> = s.orEmpty().split(",").mapNotNull { p ->
        val f = p.split("|"); if (f.size < 2 || f[0].isBlank()) null else Item(f[0], f[1] == "1")
    }

    /** Every view that exists now, in the default order. */
    fun all(lib: LookLibrary, smarts: List<SmartView>): List<String> =
        LookTypes.VIEWS + lib.visibleFolders().filter { !it.builtIn }.map { LookTypes.VIEW_FOLDER + it.id } + smarts.map { SMART + it.id }

    /** 1.5.205 (Tom's own set, now everyone's): film looks by kind. */
    val DEFAULT_SMARTS = listOf(
        SmartView(LookTypes.D_COLOUR, "Colour", SRC_ALL, LookTypes.ANY, LookTypes.ANY, LookTypes.CHROMA_COLOUR, 0xFF7FC8A0.toInt()),
        SmartView(LookTypes.D_SLIDE, "Slide", SRC_ALL, LookTypes.SLIDE, LookTypes.ANY, LookTypes.ANY, 0xFF5FC4C9.toInt()),
        SmartView(LookTypes.D_BW, "B&W", SRC_ALL, LookTypes.ANY, LookTypes.ANY, LookTypes.CHROMA_BW, 0xFFD9D4C7.toInt()),
        SmartView(LookTypes.D_CINE, "Cine", SRC_ALL, LookTypes.CINE, LookTypes.ANY, LookTypes.ANY, 0xFFA58BE0.toInt()))

    /** Folders that are on as views from the start; every other folder starts switched off. */
    private fun defaultFolders(lib: LookLibrary) = Store.VIEW_PACKS.mapNotNull { f ->
        lib.visibleFolders().firstOrNull { !it.builtIn && it.name == importFolderName(f) }?.let { LookTypes.VIEW_FOLDER + it.id }
    }

    /**
     * 1.5.205 (Tom): the views an install starts with, for photo and video alike: Favourites, Recent, Phone, Colour,
     * Slide, B&W, Cine, Infrared and odd films, Lab scans, Base stocks. Film types and the other folders wait, off.
     */
    fun defaults(lib: LookLibrary, smarts: List<SmartView>): List<Item> {
        val on = listOf(LookTypes.VIEW_FAV, LookTypes.VIEW_RECENT, LookTypes.VIEW_PHONE) + smarts.map { SMART + it.id } + defaultFolders(lib) + LookTypes.VIEW_BASE
        return on.map { Item(it, true) } + all(lib, smarts).filter { it !in on }.map { Item(it, false) }
    }

    /** A list someone arranged, kept as it is, with the folders that aren't on by default switched off. */
    fun foldersOff(items: List<Item>, lib: LookLibrary): List<Item> {
        val keep = defaultFolders(lib)
        val out = items.map { if (it.id.startsWith(LookTypes.VIEW_FOLDER) && it.id !in keep) it.copy(on = false) else it }
        return if (out.any { it.on }) out else items
    }

    /** The stored list brought up to date: gone views out, new ones added at the end, switched on. */
    fun effective(stored: List<Item>, lib: LookLibrary, smarts: List<SmartView>): List<Item> {
        val all = all(lib, smarts)
        val kept = stored.filter { it.id in all }.distinctBy { it.id }
        return kept + all.filter { id -> kept.none { it.id == id } }.map { Item(it, true) }
    }

    fun smartOf(id: String, smarts: List<SmartView>) = if (id.startsWith(SMART)) smarts.firstOrNull { SMART + it.id == id } else null

    fun name(id: String, lib: LookLibrary, smarts: List<SmartView>): String = when {
        id.startsWith(LookTypes.VIEW_FOLDER) -> lib.folderById(id.removePrefix(LookTypes.VIEW_FOLDER))?.name ?: ""
        // 1.5.205: the built-in smart views follow the app's language until renamed.
        id.startsWith(SMART) -> smartOf(id, smarts)?.let { v -> if (DEFAULT_SMARTS.any { it.id == v.id && it.name == v.name }) Tr.t(v.name) else v.name } ?: ""
        else -> Tr.t(LookTypes.viewName(id))
    }

    /** Colour mark of a view (the same in Settings, the deck and the strip). */
    /** Colours a smart view can wear (the first is the default). */
    val SMART_COLOURS = intArrayOf(0xFF7FC8A0.toInt(), 0xFFE8B04A.toInt(), 0xFFE07A5F.toInt(), 0xFFD46A8C.toInt(),
        0xFFA58BE0.toInt(), 0xFF6FA8DC.toInt(), 0xFF5FC4C9.toInt(), 0xFFB5C95A.toInt(), 0xFFC9A27E.toInt(), 0xFFD9D4C7.toInt())

    fun colour(id: String, smarts: List<SmartView> = emptyList()): Int = when {
        id == LookTypes.VIEW_TYPES -> LookTypes.colour(LookTypes.COLOUR)
        id == LookTypes.VIEW_BASE -> LookTypes.colour(LookTypes.BASE)
        id == LookTypes.VIEW_FAV -> LookTypes.colour(LookTypes.STYLED)
        id == LookTypes.VIEW_RECENT -> LookTypes.colour(LookTypes.SLIDE)
        id == LookTypes.VIEW_PHONE -> LookTypes.colour(LookTypes.PHONE)
        id.startsWith(SMART) -> smartOf(id, smarts)?.colour?.takeIf { it != 0 } ?: SMART_COLOURS[0]
        else -> 0xFFA88A82.toInt()
    }

    fun allLooks(lib: LookLibrary): List<LookEntry> = lib.looks + LookLibrary.PHONE_ENTRY + LookLibrary.FILM_LOOKS.mapNotNull { lib.byId(it.id) }

    private fun bySpeed(ls: List<LookEntry>) = ls.map { it to LookTypes.kind(it) }
        .sortedWith(compareBy({ it.second.iso }, { it.first.name.lowercase() })).map { it.first }

    /** Looks a source gives: all, base stocks, favourites (the Quick folder), recent, or a folder. */
    fun source(lib: LookLibrary, src: String): List<LookEntry> = when {
        src == LookTypes.VIEW_BASE -> bySpeed(LookLibrary.FILM_LOOKS.mapNotNull { lib.byId(it.id) })
        src == LookTypes.VIEW_FAV -> lib.folderById(LookFolder.QUICK)?.let { lib.folderLooks(it) }.orEmpty()
        src == LookTypes.VIEW_PHONE -> allLooks(lib).filter { it.recipe.phone }
        src == LookTypes.VIEW_RECENT -> lib.lastUsed.entries.sortedByDescending { it.value }.mapNotNull { lib.byId(it.key) }.take(24)
        src.startsWith(LookTypes.VIEW_FOLDER) -> lib.folderById(src.removePrefix(LookTypes.VIEW_FOLDER))?.let { bySpeed(lib.subtreeLooks(it)) }.orEmpty()
        else -> bySpeed(allLooks(lib))
    }

    /** 1.5.132 (Tom): a smart view filter can hold several values ("M+S"); none (or ANY / all) = any. */
    fun multi(f: String): Set<String> = f.split("+").filter { it.isNotBlank() && it != LookTypes.ANY && it != SRC_ALL }.toCollection(LinkedHashSet())
    fun joinMulti(vs: Collection<String>, none: String) = if (vs.isEmpty()) none else vs.joinToString("+")

    /** A smart view's looks (before the strip's own light and colour buttons): a look passes a filter when it matches any of its values. */
    fun smartLooks(lib: LookLibrary, v: SmartView): List<LookEntry> {
        val srcs = multi(v.src)
        val all = if (srcs.isEmpty()) source(lib, SRC_ALL) else srcs.flatMap { source(lib, it) }.distinctBy { it.id }
        val types = multi(v.type).toMutableSet(); val lights = multi(v.light); val chromas = multi(v.chroma).toMutableSet()
        // Before 1.5.132, B&W was a film type: it is the colour filter now.
        if (types.remove(LookTypes.BW)) chromas += LookTypes.CHROMA_BW
        // 1.5.150 (Tom): the phone look only when asked for: Phone in Film type, or the Phone view as a source.
        val phoneOk = LookTypes.PHONE in types || LookTypes.VIEW_PHONE in srcs
        return all.filter { e ->
            val k = LookTypes.kind(e)
            if (k.phone) return@filter phoneOk && (types.isEmpty() || LookTypes.PHONE in types) && (lights.isEmpty() || lights.any { LookTypes.lightOk(k, it) })
            k.type != null && (lights.isEmpty() || lights.any { LookTypes.lightOk(k, it) }) &&
                (chromas.isEmpty() || chromas.any { LookTypes.chromaOk(k, it) }) &&
                (types.isEmpty() || types.any { t -> if (t == LookTypes.STYLED || t == LookTypes.ODD) k.source == t else k.sub == t })
        }
    }

    /**
     * 1.5.120 (Tom): the standard order inside every view, a chain of two links: colour vs B&W, and Auto WB vs
     * daylight (sun) vs tungsten (moon). [chromaFirst] says which link sorts first; each link lists its groups in order.
     * Within a group the view keeps its own order (slow to fast, or by use in Recent).
     */
    data class Chain(val chromaFirst: Boolean = true, val chroma: List<String> = CHROMAS, val light: List<String> = LIGHTS) {
        fun rank(k: LookTypes.Kind): Int {
            val c = chroma.indexOf(if (k.type == LookTypes.BW) LookTypes.CHROMA_BW else LookTypes.CHROMA_COLOUR).coerceAtLeast(0)
            val l = light.indexOf(lightOf(k)).coerceAtLeast(0)
            return if (chromaFirst) c * 3 + l else l * 2 + c
        }
        fun serialize() = (if (chromaFirst) "c" else "l") + "|" + chroma.joinToString(",") + "|" + light.joinToString(",")
        companion object {
            val CHROMAS = listOf(LookTypes.CHROMA_COLOUR, LookTypes.CHROMA_BW)
            val LIGHTS = listOf(LookTypes.ANY, LookTypes.DAY, LookTypes.TUNGSTEN)
            fun parse(s: String?): Chain {
                val f = s.orEmpty().split("|"); if (f.size < 3) return Chain()
                val c = f[1].split(",").filter { it in CHROMAS }.distinct(); val l = f[2].split(",").filter { it in LIGHTS }.distinct()
                return Chain(f[0] != "l", if (c.size == CHROMAS.size) c else CHROMAS, if (l.size == LIGHTS.size) l else LIGHTS)
            }
        }
    }
    /** A look's light group: ANY = Auto WB (no badge), DAY = sun, TUNGSTEN = moon. */
    fun lightOf(k: LookTypes.Kind) = when { k.tungsten -> LookTypes.TUNGSTEN; k.daylight -> LookTypes.DAY; else -> LookTypes.ANY }

    /** How views order their looks: the standard [chain], and per view a custom (dragged) order of look ids. */
    data class Ordering(val chain: Chain = Chain(), val custom: Map<String, List<String>> = emptyMap()) {
        fun isCustom(view: String) = custom.containsKey(view)
        fun serializeCustom() = custom.entries.joinToString("\u001E") { (k, v) -> k + "\u001F" + v.joinToString("\u001F") }
        companion object {
            fun parseCustom(s: String?): Map<String, List<String>> = s.orEmpty().split("\u001E").mapNotNull { p ->
                val f = p.split("\u001F"); if (f.isEmpty() || f[0].isBlank()) null else f[0] to f.drop(1).filter { it.isNotBlank() }
            }.toMap()
        }
    }

    /** [ls] in the standard order (stable: the view's own order inside each group). */
    fun standard(ls: List<LookEntry>, chain: Chain = Chain()): List<LookEntry> =
        ls.withIndex().sortedWith(compareBy({ chain.rank(LookTypes.kind(it.value)) }, { it.index })).map { it.value }

    /** [ls] in the view's order: standard, or the dragged order with looks it doesn't know yet after it, in standard order. */
    fun ordered(ls: List<LookEntry>, view: String, o: Ordering): List<LookEntry> {
        val std = standard(ls, o.chain)
        val order = o.custom[view] ?: return std
        val pos = HashMap<String, Int>(); order.forEachIndexed { i, id -> pos.putIfAbsent(id, i) }
        return std.withIndex().sortedBy { pos[it.value.id] ?: (order.size + it.index) }.map { it.value }
    }

    /** Every look a view can show, no strip filters, in its order (Film types: type after type). */
    fun viewLooks(lib: LookLibrary, smarts: List<SmartView>, view: String, o: Ordering): List<LookEntry> =
        looks(lib, smarts, view, LookTypes.ANY, LookTypes.ANY, LookTypes.ANY, o)

    /** A custom order after moving the looks of [subset] (in their new order) into the places they held. */
    fun reorderSubset(full: List<String>, subset: List<String>): List<String> {
        val set = subset.toHashSet(); val it = subset.iterator(); val out = ArrayList<String>(full.size)
        for (id in full) out += if (id in set && it.hasNext()) it.next() else id
        return out
    }

    /** What the strip shows for [view]: [set] is the film type in Film types; [light] and [chroma] are the strip's buttons. */
    fun looks(lib: LookLibrary, smarts: List<SmartView>, view: String, set: String, light: String, chroma: String, o: Ordering = Ordering()): List<LookEntry> {
        fun ok(e: LookEntry) = LookTypes.kind(e).let { it.type != null && LookTypes.lightOk(it, light) && (it.phone || LookTypes.chromaOk(it, chroma)) }
        return ordered(when {
            view == LookTypes.VIEW_TYPES -> LookTypes.set(allLooks(lib), set, light).filter(::ok)
            view.startsWith(SMART) -> smartOf(view, smarts)?.let { smartLooks(lib, it) }.orEmpty().filter(::ok)
            else -> source(lib, view).filter(::ok)
        }, view, o)
    }

    /** "12 looks" (or "5 types") for a view, with no strip filters on. */
    fun countLabel(id: String, lib: LookLibrary, smarts: List<SmartView>): String =
        if (id == LookTypes.VIEW_TYPES) Tr.t("5 types") else looks(lib, smarts, id, LookTypes.COLOUR, LookTypes.ANY, LookTypes.ANY).size.let { Tr.t(if (it == 1) "1 look" else "$it looks") }

    /** A smart view's sources: all, base, favourites, recent, then each visible top-level folder of yours. */
    fun sources(lib: LookLibrary): List<Pair<String, String>> =
        listOf(SRC_ALL to Tr.t("All looks"), LookTypes.VIEW_BASE to Tr.t("Base stocks"), LookTypes.VIEW_FAV to Tr.t("Favourites"), LookTypes.VIEW_RECENT to Tr.t("Recent"), LookTypes.VIEW_PHONE to Tr.t("Phone")) +
            lib.visibleFolders().filter { !it.builtIn }.map { (LookTypes.VIEW_FOLDER + it.id) to it.name }

    /** A name made from the filters ("Night colour", "B&W cine + slide favourites") for a smart view left unnamed. */
    fun autoName(lib: LookLibrary, src: String, type: String, light: String, chroma: String): String {
        val parts = ArrayList<String>()
        fun add(names: List<String>) { if (names.isNotEmpty()) parts += names.joinToString(" + ") }
        add(multi(light).map { Tr.t(if (it == LookTypes.DAY) "Daylight" else "Night") })
        add(multi(chroma).map { Tr.t(if (it == LookTypes.CHROMA_BW) "B&W" else "Colour") })
        add(multi(type).map { Tr.t(LookTypes.railName(it)) })
        val srcNames = sources(lib).toMap()
        add(multi(src).mapNotNull { srcNames[it]?.lowercase() })
        return parts.joinToString(" ").replaceFirstChar { it.uppercase() }.ifBlank { Tr.t("All looks") }
    }
}

/** Views laid out in rows that wrap (chips that never run off the side). */
class FlowLayout(c: Context, private val hGap: Int, private val vGap: Int) : ViewGroup(c) {
    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val maxW = MeasureSpec.getSize(wSpec).takeIf { MeasureSpec.getMode(wSpec) != MeasureSpec.UNSPECIFIED } ?: Int.MAX_VALUE
        var x = 0; var y = 0; var rowH = 0; var widest = 0
        for (i in 0 until childCount) {
            val ch = getChildAt(i); if (ch.visibility == GONE) continue
            measureChild(ch, MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            if (x > 0 && x + ch.measuredWidth > maxW) { x = 0; y += rowH + vGap; rowH = 0 }
            x += ch.measuredWidth + hGap; rowH = maxOf(rowH, ch.measuredHeight); widest = maxOf(widest, x - hGap)
        }
        setMeasuredDimension(if (maxW == Int.MAX_VALUE) widest else maxW, y + rowH)
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxW = r - l; var x = 0; var y = 0; var rowH = 0
        for (i in 0 until childCount) {
            val ch = getChildAt(i); if (ch.visibility == GONE) continue
            if (x > 0 && x + ch.measuredWidth > maxW) { x = 0; y += rowH + vGap; rowH = 0 }
            ch.layout(x, y, x + ch.measuredWidth, y + ch.measuredHeight)
            x += ch.measuredWidth + hGap; rowH = maxOf(rowH, ch.measuredHeight)
        }
    }
    override fun generateDefaultLayoutParams() = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
}

/**
 * Rows reordered by dragging their handle (≡): the row follows the finger and swaps places with a neighbour once
 * it is past half of it. [onMoved] gets each swap; [onDropped] runs when the finger lifts.
 */
open class ReorderList(c: Context, private val gapPx: Int, private val onMoved: (from: Int, to: Int) -> Unit,
                       /** 1.5.120: tiles in a row, dragged sideways (the standard-order chain). */
                       private val horizontal: Boolean = false, private val onDropped: () -> Unit) : LinearLayout(c) {
    init { orientation = if (horizontal) HORIZONTAL else VERTICAL }
    private var start = 0f

    fun addRow(row: View, handle: View) {
        addView(row, if (horizontal) LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = gapPx }
            else LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = gapPx })
        fun size(v: View) = if (horizontal) v.width else v.height
        handle.setOnTouchListener { _, ev ->
            val pos = if (horizontal) ev.rawX else ev.rawY
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { start = pos; parent?.requestDisallowInterceptTouchEvent(true); row.elevation = 12f; row.alpha = 0.92f }
                MotionEvent.ACTION_MOVE -> {
                    val d = pos - start
                    val i = indexOfChild(row)
                    val down = getChildAt(i + 1); val up = getChildAt(i - 1)
                    // 1.5.110 (Tom: a held row only moved one place): move the NEIGHBOUR, never the held row. Taking
                    // the held row out of the list cancels its touch, which ended the drag after one step.
                    if (down != null && d > (size(down) + gapPx) / 2f) {
                        removeViewAt(i + 1); addView(down, i); start += size(down) + gapPx; onMoved(i, i + 1)
                    } else if (up != null && d < -(size(up) + gapPx) / 2f) {
                        removeViewAt(i - 1); addView(up, i); start -= size(up) + gapPx; onMoved(i, i - 1)
                    }
                    if (horizontal) row.translationX = pos - start else row.translationY = pos - start
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    row.animate().translationX(0f).translationY(0f).setDuration(120).start(); row.elevation = 0f; row.alpha = 1f
                    parent?.requestDisallowInterceptTouchEvent(false); onDropped()
                }
            }
            true
        }
    }
}

/**
 * 1.5.108 (Tom, mockup F): makes or edits a smart view. Chips for where the looks come from, film type, light and
 * colour; the matching looks show live as canisters with their count. [done] gets the saved view, or null when deleted.
 */
object SmartViewEditor {
    fun show(c: Context, store: Store, lib: LookLibrary, existing: SmartView?, done: (SmartView?) -> Unit) {
        fun dp(v: Float) = Ui.dp(c, v)
        // 1.5.132 (Tom): several values per filter; tap a chip to add or remove it, "Any" clears the row.
        val srcSet = StripViews.multi(existing?.src ?: StripViews.SRC_ALL).toMutableSet()
        val typeSet = StripViews.multi(existing?.type ?: LookTypes.ANY).toMutableSet()
        val lightSet = StripViews.multi(existing?.light ?: LookTypes.ANY).toMutableSet()
        val chromaSet = StripViews.multi(existing?.chroma ?: LookTypes.ANY).toMutableSet()
        if (typeSet.remove(LookTypes.BW)) chromaSet += LookTypes.CHROMA_BW
        fun src() = StripViews.joinMulti(srcSet, StripViews.SRC_ALL)
        fun type() = StripViews.joinMulti((LookTypes.TYPES + LookTypes.PHONE).filter { it in typeSet }, LookTypes.ANY)
        fun light() = StripViews.joinMulti(listOf(LookTypes.DAY, LookTypes.TUNGSTEN).filter { it in lightSet }, LookTypes.ANY)
        fun chroma() = StripViews.joinMulti(listOf(LookTypes.CHROMA_COLOUR, LookTypes.CHROMA_BW).filter { it in chromaSet }, LookTypes.ANY)
        var colour = existing?.colour?.takeIf { it != 0 } ?: StripViews.SMART_COLOURS[(store.smartViews.size) % StripViews.SMART_COLOURS.size]
        val col = Ui.vstack(c, 10f).apply { setPadding(dp(20f), dp(8f), dp(20f), 0) }
        val nameIn = EditText(c).apply {
            setSingleLine(); hint = Tr.t("Name (optional)"); setText(existing?.name.orEmpty()); textSize = 15f
            setTextColor(Ui.PAPER); setHintTextColor(Ui.MUTED)
        }
        col.addView(nameIn)
        // 1.5.109 (Tom): pick the view's colour mark (the bar beside its name on the strip, the deck and Settings).
        col.addView(Ui.caps(c, "Colour mark"))
        val swatches = FlowLayout(c, dp(8f), dp(8f))
        fun paintSwatches() {
            swatches.removeAllViews()
            for (k in StripViews.SMART_COLOURS) swatches.addView(View(c).apply {
                val on = k == colour
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(k)
                    setStroke(dp(if (on) 3f else 1f), if (on) Ui.PAPER else Ui.LINE)
                }
                contentDescription = Tr.t("Colour mark") + if (on) ", " + Tr.t("selected") else ""
                setOnClickListener { colour = k; paintSwatches() }
                layoutParams = ViewGroup.LayoutParams(dp(32f), dp(32f))
            })
        }
        paintSwatches()
        col.addView(swatches)
        val count = Ui.label(c, "", 12f, Ui.SOFT)
        val preview = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
        fun refresh() {
            val ls = StripViews.smartLooks(lib, SmartView("", "", src(), type(), light(), chroma()))
            count.text = Tr.t(if (ls.size == 1) "1 look" else "${ls.size} looks") + if (nameIn.text.isNullOrBlank()) " · " + StripViews.autoName(lib, src(), type(), light(), chroma()) else ""
            preview.removeAllViews()
            ls.take(8).forEach { e ->
                preview.addView(ImageView(c).apply { setImageDrawable(Canister.drawable(e)); scaleType = ImageView.ScaleType.FIT_XY; contentDescription = e.name },
                    LinearLayout.LayoutParams(dp(30f), dp(40f)).apply { marginEnd = dp(3f) })
            }
        }
        val rows = ArrayList<() -> Unit>()
        /** A row of chips: [any] (on when nothing is picked; tap clears) then the values, each tapped on or off. */
        fun chipRow(label: String, any: String, opts: List<Pair<String, String>>, picked: MutableSet<String>) {
            col.addView(Ui.caps(c, label))
            val flow = FlowLayout(c, dp(6f), dp(6f))
            val chips = ArrayList<Pair<String?, android.widget.TextView>>()
            fun paint() = chips.forEach { (k, v) ->
                val on = if (k == null) picked.isEmpty() else k in picked
                v.isSelected = on
                v.background = Ui.rounded(if (on) Ui.SEL_FILL else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else Ui.LINE, dp(1f))
            }
            for ((k, t) in listOf<Pair<String?, String>>(null to any) + opts) {
                val chip = Ui.chip(c, t, false, 34f) {
                    if (k == null) picked.clear() else if (!picked.remove(k)) picked += k
                    if (opts.all { it.first in picked }) picked.clear() // every value = any
                    paint(); refresh()
                }.apply { textSize = 12.5f; layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34f)) }
                chips += k to chip; flow.addView(chip)
            }
            rows += { paint() }; paint()
            col.addView(flow)
        }
        chipRow("Looks from", Tr.t("All looks"), StripViews.sources(lib).filter { it.first != StripViews.SRC_ALL }, srcSet)
        chipRow("Colour", Tr.t("C/B&W"), listOf(LookTypes.CHROMA_COLOUR to Tr.t("Colour"), LookTypes.CHROMA_BW to Tr.t("B&W")), chromaSet)
        chipRow("Film type", Tr.t("All"), (LookTypes.TYPES.drop(1) + LookTypes.PHONE).map { it to Tr.t(LookTypes.railName(it)) }, typeSet)
        chipRow("Light", Tr.t("Day/Night"), listOf(LookTypes.DAY to "☀ " + Tr.t("Day"), LookTypes.TUNGSTEN to "☾ " + Tr.t("Night")), lightSet)
        col.addView(Ui.label(c, Tr.t("Pick as many as you like in each row."), 12f, Ui.MUTED))
        col.addView(count)
        col.addView(android.widget.HorizontalScrollView(c).apply { isHorizontalScrollBarEnabled = false; addView(preview) })
        nameIn.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { refresh() }
        })
        refresh()
        val sv = android.widget.ScrollView(c).apply { addView(col) }
        TrAlert(c).setTitle(if (existing == null) "New smart view" else "Smart view")
            .setView(FrameLayout(c).apply { addView(sv) })
            .setPositiveButton("Save") { _, _ ->
                val name = nameIn.text.toString().trim().ifBlank { StripViews.autoName(lib, src(), type(), light(), chroma()) }
                val id = existing?.id ?: ("s" + System.currentTimeMillis().toString(36))
                val v = SmartView(id, name, src(), type(), light(), chroma(), colour)
                store.smartViews = store.smartViews.filter { it.id != id } + v
                done(v)
            }
            .apply { if (existing != null) setNeutralButton("Delete") { _, _ -> store.smartViews = store.smartViews.filter { it.id != existing.id }; done(null) } }
            .setNegativeButton("Cancel", null).show()
    }
}
