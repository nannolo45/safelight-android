package dev.spektracam

/** The quick menu (0.9.5): 12 tiles chosen in Settings › Quick menu, each cycling or toggling one setting. Pure data, unit-tested. */
object QuickMenu {
    /** [photo] / [video]: which of the two quick menus (photo mode, video mode) can show the tile. */
    class Tile(val id: String, val label: String, val group: String, val photo: Boolean = true, val video: Boolean = true)

    const val SLOTS = 12

    /** Everything a slot can show, in picker order. */
    val TILES: List<Tile> = listOf(
        Tile("focus", "Focus", "Focus"), Tile("eye", "Eye AF", "Focus"), Tile("face", "Face AF", "Focus"), Tile("meter", "Metering", "Focus"), Tile("minss", "Min shutter", "Focus", video = false), Tile("afsize", "AF point size", "Focus"),
        Tile("aelock", "AE lock", "Focus"), Tile("aflock", "AF lock", "Focus"), Tile("peaking", "Peaking", "Focus"),
        Tile("drive", "Drive", "Capture", video = false), Tile("creative", "Creative", "Capture", video = false),
        // 1.5.47 (Tom): each creative mode as its own tile.
        Tile("c_nd", "Live ND", "Creative", video = false), Tile("c_multi", "Multi exposure", "Creative", video = false), Tile("c_hdr", "HDR bracket", "Creative", video = false),
        Tile("c_lc", "Live composite", "Creative", video = false), Tile("c_fs", "Focus stack", "Creative", video = false), Tile("c_gnd", "Graduated ND", "Creative", video = false), Tile("c_bloom", "Bloom filter", "Creative"), Tile("c_mist", "Mist filter", "Creative"), Tile("c_ir", "Infrared filter", "Creative"), Tile("timer", "Timer", "Capture", video = false), Tile("frame", "Frame", "Capture", video = false),
        Tile("format", "Format", "Capture", video = false), Tile("colour", "Colour", "Capture", video = false),
        // 1.5.2: Lab scan / Print (Tom).
        Tile("finish", "Film finish", "Capture"),
        // 1.5.15 (Tom): Global adjustments' Grain, on every film look.
        Tile("grain", "Grain", "Capture", video = false),
        // 1.5.186: photos wait for "Develop now".
        Tile("later", "Develop later", "Capture", video = false),
        // 1.5.83 (Tom): bleach bypass, the look's own or 25 % steps / off for every film look (photo and video).
        Tile("bleach", "Bleach bypass", "Capture"),
        Tile("flash", "Flash", "Capture", video = false), Tile("torch", "Light", "Video", photo = false),
        Tile("wb", "WB", "Capture"), Tile("look", "Look", "Capture"), Tile("lab", "Editor", "Capture"),
        Tile("video", "Photo / Video", "Video"), Tile("vformat", "Format (all)", "Video"),
        Tile("vsize", "Resolution", "Video", photo = false), Tile("vfps", "Frame rate", "Video", photo = false),
        Tile("vquality", "Quality", "Video", photo = false), Tile("vcodec", "Codec", "Video", photo = false),
        Tile("vsound", "Sound", "Video", photo = false), Tile("vstab", "Stabilisation", "Video", photo = false),
        Tile("vslow", "Slow motion", "Video", photo = false),
        Tile("vneg", "RAW negative", "Video", photo = false),
        Tile("vnr", "Noise reduction", "Video", photo = false), Tile("vgrain", "Film grain", "Video", photo = false),
        Tile("grid", "Grid", "Display"), Tile("level", "Level", "Display"), Tile("histogram", "Histogram", "Display"), Tile("clipping", "Clipping", "Display"), Tile("badges", "Badges", "Display"),
    )
    val GROUPS: List<String> = TILES.map { it.group }.distinct()
    val DEFAULT: List<String> = listOf("focus", "eye", "face", "aelock", "drive", "timer", "frame", "format", "grid", "level", "histogram", "clipping")

    /** The video quick menu (1.1.2): what decides the clip first, then the aids that matter while filming. */
    val DEFAULT_VIDEO: List<String> = listOf("vsize", "vfps", "vquality", "vcodec", "vsound", "vstab", "vslow", "focus", "meter", "wb", "histogram", "clipping")

    /**
     * 1.5.165 (Tom: "grain, and many other functions in the q menu, shouldnt be on while the standard camera is chosen"):
     * tiles that act on Safelight's film or its own exposure and noise reduction. Standard camera uses none of those, so
     * they are unavailable there; their settings are kept for the next film look.
     */
    val FILM_ONLY = setOf("grain", "later", "finish", "bleach", "colour", "vgrain", "vnr")
    fun available(id: String, phoneLook: Boolean) = !phoneLook || id !in FILM_ONLY

    fun isTile(id: String?) = TILES.any { it.id == id }
    /** Tiles the photo ([video] = false) or video quick menu can show. */
    fun tilesFor(video: Boolean) = TILES.filter { if (video) it.video else it.photo }
    fun defaultFor(video: Boolean) = if (video) DEFAULT_VIDEO else DEFAULT
    /** 1.5.43: Q menu 2 starts with the tiles Q menu 1 doesn't show. */
    fun default2For(video: Boolean): List<String> { val d = defaultFor(video); return (tilesFor(video).map { it.id }.filter { it !in d } + d).take(SLOTS) }
    private val ICONS = mapOf(
        "focus" to R.drawable.ic_m_single, "eye" to R.drawable.ic_m_eye, "face" to R.drawable.ic_m_face, "meter" to R.drawable.ic_m_average,
        "afsize" to R.drawable.ic_m_afsize, "aelock" to R.drawable.ic_m_lock_exp, "aflock" to R.drawable.ic_m_lock_focus, "peaking" to R.drawable.ic_m_peaking,
        "drive" to R.drawable.ic_m_drive, "creative" to R.drawable.ic_m_creative, "c_nd" to R.drawable.ic_cr_nd, "c_multi" to R.drawable.ic_cr_multi, "c_hdr" to R.drawable.ic_cr_hdr, "c_lc" to R.drawable.ic_cr_comp, "c_fs" to R.drawable.ic_cr_stack, "c_gnd" to R.drawable.ic_cr_gnd, "c_bloom" to R.drawable.ic_cr_bloom, "c_mist" to R.drawable.ic_cr_mist, "c_ir" to R.drawable.ic_cr_ir, "timer" to R.drawable.ic_m_timer, "frame" to R.drawable.ic_m_frame, "format" to R.drawable.ic_m_format, "flash" to R.drawable.ic_m_flash, "torch" to R.drawable.ic_m_torch, "video" to R.drawable.ic_m_video, "vformat" to R.drawable.ic_m_video,
        "vsize" to R.drawable.ic_m_vsize, "vfps" to R.drawable.ic_m_fps, "vquality" to R.drawable.ic_m_quality, "vcodec" to R.drawable.ic_m_codec,
        "vsound" to R.drawable.ic_m_sound, "vstab" to R.drawable.ic_m_stab, "vslow" to R.drawable.ic_m_slow, "vnr" to R.drawable.ic_m_nr, "vgrain" to R.drawable.ic_m_grain, "vneg" to R.drawable.ic_m_raw, "grain" to R.drawable.ic_m_grain,
        "bleach" to R.drawable.ic_m_bleach, "later" to R.drawable.ic_s_develop,
        "colour" to R.drawable.ic_m_p3, "finish" to R.drawable.ic_c_film, "wb" to R.drawable.ic_m_wb, "look" to R.drawable.ic_m_looks, "lab" to R.drawable.ic_s_lab, "grid" to R.drawable.ic_m_thirds,
        "level" to R.drawable.ic_m_level, "histogram" to R.drawable.ic_m_histogram, "clipping" to R.drawable.ic_m_clipping,
        "badges" to R.drawable.ic_m_display, "meter" to R.drawable.ic_m_average, "minss" to R.drawable.ic_m_exp,
    )
    fun icon(id: String): Int? = ICONS[id]
    fun label(id: String) = TILES.firstOrNull { it.id == id }?.label ?: id

    fun encode(ids: List<String>) = ids.joinToString(",")

    /** Stored text → exactly [SLOTS] unique valid ids for that menu. Unknown, repeated and wrong-mode ids are dropped; missing slots are filled from the defaults. */
    fun decode(s: String?, video: Boolean = false, second: Boolean = false): List<String> {
        val ok = tilesFor(video).map { it.id }
        val def = if (second) default2For(video) else defaultFor(video)
        val out = ArrayList<String>()
        for (id in s.orEmpty().split(',').map { it.trim() }) if (id in ok && id !in out && out.size < SLOTS) out += id
        if (out.isEmpty()) return def
        for (d in def + ok) { if (out.size >= SLOTS) break; if (d !in out) out += d }
        return out
    }

    /** Put [id] in [slot]; if it already sits in another slot the two swap, so every tile stays unique. */
    fun assign(ids: List<String>, slot: Int, id: String): List<String> {
        if (slot !in ids.indices || !isTile(id)) return ids
        val out = ids.toMutableList()
        val other = out.indexOf(id)
        if (other >= 0 && other != slot) out[other] = out[slot]
        out[slot] = id
        return out
    }
}

/** Reference photos for the Lab: pinned samples are never pushed out by new shots (names are sample file names). */
object RefPins {
    fun decode(s: String?): List<String> = s.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    fun encode(pins: List<String>) = pins.joinToString(",")
    fun toggle(pins: List<String>, name: String): List<String> = if (name in pins) pins - name else pins + name
    /** Pins whose file no longer exists are forgotten. */
    fun prune(pins: List<String>, existing: Collection<String>): List<String> = pins.filter { it in existing }
    /** Files to delete so that at most [keep] unpinned samples remain ([allNewestFirst] is the whole folder, newest first). */
    fun toDelete(allNewestFirst: List<String>, pins: Collection<String>, keep: Int): List<String> = allNewestFirst.filter { it !in pins }.drop(keep)
    /** The newest unpinned samples, at most [n]. */
    fun recent(allNewestFirst: List<String>, pins: Collection<String>, n: Int = 8): List<String> = allNewestFirst.filter { it !in pins }.take(n)
    /** The photo the Lab opens on: the first pinned reference, else the latest shot. */
    fun defaultPhoto(allNewestFirst: List<String>, pins: List<String>): String? =
        pins.firstOrNull { it in allNewestFirst } ?: allNewestFirst.firstOrNull()
    /** "Ref 2" for the second pin, "Shot 1" for the newest unpinned shot. */
    fun label(name: String, allNewestFirst: List<String>, pins: List<String>): String {
        val p = pins.indexOf(name)
        if (p >= 0) return "Ref ${p + 1}"
        val r = allNewestFirst.filter { it !in pins }.indexOf(name)
        return if (r >= 0) "Shot ${r + 1}" else "Photo"
    }
}

/** The Lab's A/B compare: A is a look on the left, B (the look being edited and saved) on the right. null = No look. */
class AbState(var a: String? = null, var b: String? = null) {
    /** Which side the next card tap goes to: 'A' or 'B'. */
    var target = 'B'
    /** SPLIT, ONLY_A or ONLY_B. */
    var cmp = SPLIT

    enum class Place { A, B, SAME }

    /** Tapping the A label arms A for the next card tap; tapping it again cancels. */
    fun tapA() { target = if (target == 'A') 'B' else 'A' }
    fun tapB() { target = 'B' }

    /**
     * A card was tapped. A is set here (the target then returns to B); for B the caller must switch looks (it may need to ask
     * about unsaved edits) and then set [b]. No look can only ever sit on A.
     */
    fun place(id: String?): Place {
        if (target == 'A') { a = id; target = 'B'; return Place.A }
        if (id == null) { a = null; return Place.A }
        return if (id == b) Place.SAME else Place.B
    }

    val canSwap get() = a != null
    /** Swap sides; false (nothing happens) while A is No look. */
    fun swap(): Boolean {
        val x = a ?: return false
        a = b; b = x
        return true
    }
    fun resetA() { a = null; if (target == 'A') target = 'B' }
    fun cycle() { cmp = (cmp + 1) % 3 }
    fun cmpLabel() = when (cmp) { ONLY_A -> "Only A"; ONLY_B -> "Only B"; else -> "Split" }

    companion object { const val SPLIT = 0; const val ONLY_A = 1; const val ONLY_B = 2 }
}
