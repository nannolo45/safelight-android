package dev.spektracam

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Safelight 1.0: the five on-screen boxes (top bar 1/2/3, L and R beside the shutter).
 * Every box takes any item. Pure data, unit-tested.
 */
object Boxes {
    class Item(val id: String, val label: String, val short: String)

    /** 1.5.47 (Tom): a Q box opens one chosen quick menu and is labelled with its number (Q1, Q2…): "q" = 1, "q3" = 3. */
    fun qBoxId(k: Int) = if (k == 1) "q" else "q$k"
    fun qBoxNum(id: String): Int? = if (id == "q") 1 else if (id.startsWith("q") && !id.startsWith("quick")) id.removePrefix("q").toIntOrNull()?.takeIf { it >= 2 } else null
    private val qItems: List<Item> get() = Controls.quickMenus.mapNotNull { (qid, name) ->
        val k = Controls.quickNum(qid) ?: return@mapNotNull null
        Item(qBoxId(k), "Q$k · $name", "Q$k")
    }
    val ITEMS: List<Item> get() = STATIC_ITEMS.flatMap { if (it.id == "q") qItems else listOf(it) }
    private val STATIC_ITEMS: List<Item> = listOf(
        Item("ev", "Exposure", "EV"), Item("shutter", "Shutter speed", "S"), Item("iso", "ISO", "ISO"),
        Item("wb", "White balance", "WB"), Item("look", "Look", "LOOK"), Item("strength", "Strength", "STR"),
        Item("cycle", "AE/AF lock (cycles)", "LOCK"), Item("lock", "AE/AF lock", "AE/AF"), Item("ael", "AE lock", "AE"), Item("afl", "AF lock", "AF"),
        Item("pad", "D-pad", "PAD"), Item("disp", "DISP", "DISP"), Item("q", "Q button", "Q"),
        Item("creative", "Creative modes", "CRTV"), Item("mode", "Photo / Video switch", "MODE"), Item("flash", "Flash / video light", "FLASH"), Item("vformat", "Video format", "VIDEO"), Item("none", "Nothing", "—"),
    )
    /** Items that only make sense on the video screen. */
    val VIDEO_ONLY = setOf("vformat")
    /** The video screen starts as a copy of the photo one, with the format where DISP was (or in the first free box). */
    fun defaultVideo(photo: List<String>): List<String> {
        if ("vformat" in photo) return photo
        val out = photo.map { if (it in VIDEO_ONLY) "none" else it }.toMutableList()
        val at = listOf(out.indexOf("disp"), out.indexOf("none")).firstOrNull { it >= 0 } ?: return out
        out[at] = "vformat"
        return out
    }
    fun itemsFor(video: Boolean) = ITEMS.filter { video || it.id !in VIDEO_ONLY }
    const val COUNT = 6
    /**
     * Box keys in order: top bar 1, 2, 3, then L and R beside the shutter, then E at the far right (1.3.11), a small
     * square that mirrors the last-photo thumbnail at the far left so the bottom row is balanced.
     */
    val NAMES = listOf("1", "2", "3", "L", "R", "E")
    val DEFAULT = listOf("ev", "shutter", "iso", "disp", "cycle", "q")
    /** The far-right box is a 48-dp square: no d-pad or photo/video switch there. */
    const val SMALL = 5
    val NOT_SMALL = setOf("pad", "mode")
    fun itemsForBox(video: Boolean, box: Int) = itemsFor(video).filter { box != SMALL || it.id !in NOT_SMALL }
    /** What a layout saved before 1.3.11 (five boxes) gets in E: the quick menu, else the first of these not shown yet. */
    fun fillSmall(b: List<String>): String = listOf("q", "flash", "disp", "look").firstOrNull { it !in b } ?: "none"
    val VALUES = setOf("ev", "shutter", "iso", "wb", "look", "strength")
    val LOCKS = setOf("cycle", "lock", "ael", "afl")

    fun isItem(id: String?) = ITEMS.any { it.id == id }
    fun label(id: String) = ITEMS.firstOrNull { it.id == id }?.label ?: "Nothing"
    fun short(id: String) = ITEMS.firstOrNull { it.id == id }?.short ?: "—"

    fun encode(b: List<String>) = b.joinToString(",")

    /** Stored text → exactly [COUNT] ids; unknown → "none"; repeats (other than "none") are dropped to "none". */
    fun decode(s: String?): List<String>? {
        if (s.isNullOrBlank()) return null
        val raw = s.split(',').map { it.trim() }
        val out = ArrayList<String>()
        for (i in 0 until COUNT) {
            val id = raw.getOrNull(i)?.takeIf { isItem(it) && !(i == SMALL && it in NOT_SMALL) } ?: "none"
            out += if (id != "none" && id in out) "none" else id
        }
        if (raw.size == COUNT - 1) out[SMALL] = fillSmall(out.take(COUNT - 1))
        return out
    }

    /**
     * 0.9.x prefs → boxes. [pinned] = up to 3 pinned ids (0.9 names: ev shutter iso wb look strength ael afl);
     * [lockMode] off/both/ae/af; [rightSlot] pad/lock; [swap]; [padEnabled] the on-screen d-pad.
     */
    fun migrate(pinned: List<String>, lockMode: String, rightSlot: String, swap: Boolean, padEnabled: Boolean): List<String> {
        val top = pinned.filter { isItem(it) }.take(3)
        val out = (top + List(3 - top.size) { "none" }).toMutableList()
        val lockItem = when (lockMode) { "ae" -> "ael"; "af" -> "afl"; "off" -> "none"; else -> "lock" }
        val layout = BottomRow.decide(lockMode, rightSlot, swap, padEnabled)
        fun slot(s: BottomRow.Slot) = when (s) { BottomRow.Slot.PAD -> "pad"; BottomRow.Slot.LOCK -> lockItem; else -> "none" }
        out += slot(layout.left)
        out += slot(layout.right)
        out += fillSmall(out)
        // A lock pinned in the top bar and also beside the shutter: keep only one.
        return out.mapIndexed { i, id -> if (id != "none" && out.indexOf(id) < i) "none" else id }
    }

    /** Swap the contents of boxes [a] and [b]. */
    fun swap(boxes: List<String>, a: Int, b: Int): List<String> {
        if (a !in boxes.indices || b !in boxes.indices || a == b) return boxes
        if ((a == SMALL && boxes[b] in NOT_SMALL) || (b == SMALL && boxes[a] in NOT_SMALL)) return boxes
        val out = boxes.toMutableList(); val t = out[a]; out[a] = out[b]; out[b] = t
        return out
    }

    /** Put [id] in [slot]; if it already sits in another box the two swap ("none" may repeat). */
    fun place(boxes: List<String>, slot: Int, id: String): List<String> {
        if (slot !in boxes.indices || !isItem(id)) return boxes
        if (slot == SMALL && id in NOT_SMALL) return boxes
        val from = boxes.indexOf(id)
        if (from == SMALL && boxes[slot] in NOT_SMALL) return boxes
        val out = boxes.toMutableList()
        val other = if (id == "none") -1 else out.indexOf(id)
        if (other >= 0 && other != slot) out[other] = out[slot]
        out[slot] = id
        return out
    }

    /** Which box (name) [id] sits in, for "swaps with N"; null if none. */
    fun whereIs(boxes: List<String>, id: String, except: Int): String? =
        if (id == "none") null else boxes.indices.firstOrNull { it != except && boxes[it] == id }?.let { NAMES[it] }
}

/** DISP views (1.0): each press of DISP steps to the next view. Pure data, unit-tested. */
object DispViews {
    val OVERLAYS = listOf("grid", "level", "histogram", "clipping", "badges")
    private val NAMES = mapOf("grid" to "Grid", "level" to "Level", "histogram" to "Histogram", "clipping" to "Clipping", "badges" to "Badges")
    const val MAX = 5
    val DEFAULT: List<Set<String>> = listOf(emptySet(), setOf("grid", "level"), setOf("histogram", "clipping", "badges"), OVERLAYS.toSet())

    fun encode(v: List<Set<String>>) = v.joinToString("|") { s -> OVERLAYS.filter { it in s }.joinToString("+").ifEmpty { "-" } }
    fun decode(s: String?): List<Set<String>> {
        if (s.isNullOrBlank()) return DEFAULT
        val out = s.split('|').take(MAX).map { part -> part.split('+').filter { it in OVERLAYS }.toSet() }
        return out.ifEmpty { DEFAULT }
    }
    fun name(v: Set<String>): String = when {
        v.isEmpty() -> "Clean"
        v.size == OVERLAYS.size -> "Everything"
        else -> OVERLAYS.filter { it in v }.joinToString(" + ") { NAMES.getValue(it) }
    }
    fun next(index: Int, count: Int) = if (count <= 0) 0 else (index + 1).mod(count)
    fun toggle(v: List<Set<String>>, i: Int, overlay: String): List<Set<String>> =
        v.mapIndexed { j, s -> if (j != i) s else if (overlay in s) s - overlay else s + overlay }
    fun move(v: List<Set<String>>, from: Int, to: Int): List<Set<String>> {
        if (from !in v.indices || to !in v.indices) return v
        val out = v.toMutableList(); val x = out.removeAt(from); out.add(to, x); return out
    }
}

/** Composition guides (1.0), drawn in a unit square by [lines]; the overlay scales them to the frame. */
object Guides {
    val ALL = listOf("thirds" to "Thirds", "phi" to "Phi grid", "spiral" to "Golden spiral", "diag" to "Diagonals",
        "tri" to "Golden triangles", "centre" to "Centre cross", "square" to "Square")
    fun isGuide(id: String?) = ALL.any { it.first == id }
    fun name(id: String) = ALL.firstOrNull { it.first == id }?.second ?: "Thirds"
    fun mirrorable(id: String) = id == "spiral" || id == "tri"
}

/** Dial maths (1.0): angle accumulates step by step; hard stops at both ends; half-step hysteresis. Unit-tested. */
class DialMath(private val count: Int, private val stepDeg: Float, private val start: Int) {
    var acc = 0f; private set
    var index = start; private set
    /** Feed one angle change in degrees (wrapped to ±180). Returns true when the dial hit a stop on this move. */
    fun turn(deltaDeg: Float): Boolean {
        var d = deltaDeg
        while (d > 180f) d -= 360f
        while (d < -180f) d += 360f
        // Turning clockwise brings lower values under the mark.
        val lo = (start - (count - 1)) * stepDeg
        val hi = start * stepDeg
        val want = acc + d
        acc = want.coerceIn(lo, hi)
        val f = start - acc / stepDeg
        if (abs(f - index) > 0.6f) index = f.roundToInt().coerceIn(0, count - 1)
        return want != acc
    }
}

/** Colour / B&W per look (1.0), set by hand; defaults to B&W for black-and-white stocks. */
object LookKinds {
    private val BW_BASES = BW_STOCKS
    fun isBw(id: String, baseId: String, overrides: Map<String, Boolean>): Boolean = overrides[id] ?: (baseId in BW_BASES)
    fun encode(m: Map<String, Boolean>) = m.entries.joinToString(",") { "${it.key}=${if (it.value) "bw" else "c"}" }
    fun decode(s: String?): Map<String, Boolean> = s.orEmpty().split(',').mapNotNull { e ->
        val p = e.split('='); if (p.size == 2 && p[0].isNotBlank()) p[0] to (p[1] == "bw") else null
    }.toMap()
}

/** Icons and short labels for actions and box items (shoot screen and Settings). */
object ActionIcons {
    private val ICONS = mapOf(
        "quick" to R.drawable.ic_m_quick, "quick2" to R.drawable.ic_m_quick, "creative" to R.drawable.ic_m_creative, "q" to R.drawable.ic_m_quick, "looks" to R.drawable.ic_m_looks, "recipe" to R.drawable.ic_m_looks, "base" to R.drawable.ic_m_looks,
        "look" to R.drawable.ic_m_looks, "wb" to R.drawable.ic_m_wb, "exp" to R.drawable.ic_m_exp, "ev" to R.drawable.ic_m_exp, "focus" to R.drawable.ic_m_single,
        "drive" to R.drawable.ic_m_drive, "frame" to R.drawable.ic_m_frame, "display" to R.drawable.ic_m_display, "disp" to R.drawable.ic_m_display,
        "format" to R.drawable.ic_m_format, "lock" to R.drawable.ic_lock, "cycle" to R.drawable.ic_lock, "lockcycle" to R.drawable.ic_lock, "ael" to R.drawable.ic_m_lock_exp, "afl" to R.drawable.ic_m_lock_focus,
        "flip" to R.drawable.ic_flip, "lens" to R.drawable.ic_c_lens, "timer" to R.drawable.ic_m_timer, "shutter" to R.drawable.ic_a_shutter, "raw" to R.drawable.ic_m_raw,
        "grid" to R.drawable.ic_m_thirds, "level" to R.drawable.ic_m_level, "histogram" to R.drawable.ic_m_histogram, "clipping" to R.drawable.ic_m_clipping,
        "peaking" to R.drawable.ic_m_peaking, "flash" to R.drawable.ic_m_flash, "video" to R.drawable.ic_m_video, "vformat" to R.drawable.ic_m_video, "mode" to R.drawable.ic_m_video, "lab" to R.drawable.ic_s_lab, "afcentre" to R.drawable.ic_m_centre, "afsize" to R.drawable.ic_m_afsize, "afbigger" to R.drawable.ic_m_afsize, "afsmaller" to R.drawable.ic_m_afsize, "eyeaf" to R.drawable.ic_m_eye, "faceaf" to R.drawable.ic_m_face, "pad" to R.drawable.ic_s_controls,
        // 1.5.53: every action has an icon (pickers show them next to the names).
        "next" to R.drawable.ic_a_next, "prev" to R.drawable.ic_a_prev, "nexttype" to R.drawable.ic_a_next, "prevtype" to R.drawable.ic_a_prev, "nolook" to R.drawable.ic_a_nolook, "compare" to R.drawable.ic_a_compare,
        "reset" to R.drawable.ic_a_reset, "none" to R.drawable.ic_a_none, "iso" to R.drawable.ic_a_iso, "strength" to R.drawable.ic_a_strength,
        "torch" to R.drawable.ic_m_torch,
    )
    private val SHORT = mapOf("creative" to "CRTV", "eyeaf" to "EYE", "faceaf" to "FACE", "next" to "NEXT", "prev" to "PREV", "nexttype" to "TYPE+", "prevtype" to "TYPE−", "nolook" to "NONE", "compare" to "A|B",
        "reset" to "RST", "none" to "—", "iso" to "ISO", "strength" to "STR", "afcentre" to "AF·C")
    fun icon(id: String): Int? = ICONS[id] ?: if (Controls.quickNum(id) != null || Boxes.qBoxNum(id) != null) R.drawable.ic_m_quick else null
    fun short(id: String): String = Controls.quickNum(id)?.let { "Q$it" } ?: SHORT[id] ?: Boxes.short(id).takeIf { it != "—" } ?: id.take(4).uppercase()
}
