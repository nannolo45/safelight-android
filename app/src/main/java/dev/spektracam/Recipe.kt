package dev.spektracam

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * The user-facing settings of a look, in the units the controls show. [toLook] turns them into
 * engine parameters. Camera settings (EV, shutter, ISO, WB preset) are not part of a recipe.
 */
data class Recipe(
    val base: String = "neutral",
    val strength: Int = 100,      // 0..100
    val contrast: Int = 0,        // -5..5
    val highlights: Int = 0,      // -5..5
    val shadows: Int = 0,         // -5..5
    val protect: Int = 0,         // 0..2 stops
    val warmth: Int = 0,          // -10..10
    val tint: Int = 0,            // -10..10
    val saturation: Int = 0,      // -5..5
    val mix: List<Int> = ZERO_MIX,// 12 × -5..5, red first, 30° apart
    val mixHue: List<Int> = ZERO_MIX, // 12 × -5..5 hue shift per colour (±5 = ±30°)
    val fade: Int = 0,            // 0..100 (→ 0..20 % black floor)
    val toneShadowHue: Int = 0,   // 0..11, colour-mix centres
    val toneShadow: Int = 0,      // 0..100
    val toneHighHue: Int = 0,     // 0..11
    val toneHigh: Int = 0,        // 0..100
    val toneBalance: Int = 0,     // -5..5
    val sharpen: Int = 30,        // 0..100
    val sharpenSize: Int = 1,     // 0 fine, 1 normal, 2 wide
    val nr: Int = 3,              // 0..10 (3 = standard)
    val grain: Int = 0,           // 0..100
    val grainSize: Int = 0,       // 0 fine, 1 medium, 2 coarse
    val halation: Int = 0,        // 0..100
    val vignette: Int = 0,        // -50..50
    // 1.4.0: film development (two-stage stocks): push/pull in stops and print filtration (Look.push, filtWarm, filtTint).
    val push: Int = 0,            // -2..2
    val printWarmth: Int = 0,     // -10..10
    val printTint: Int = 0,       // -10..10
    /** 1.5.79: halation layer order, 0 = film (red glow), 1 = inverted physics (blue glow) ([Look.halInvert]). */
    val halationLayers: Int = 0,  // 0..1
    /** 1.5.83: bleach bypass, % of the silver left in the film ([Look.bleach], [Lut.bleach]). */
    val bleach: Int = 0,          // 0..100
    /** 1.5.115: paper preflash, % ([Look.preflash], [Lut.preflash]). */
    val preflash: Int = 0,        // 0..100
    /** 1.5.116: film edge effects, % ([Look.edge], [EdgeEffects]). */
    val edge: Int = 40,           // 0..100
    /** 1.5.116: scanner glare, % ([Look.glare]). */
    val glare: Int = 0,           // 0..100
    /** 1.5.117: print paper, 0 = the film's own, else [PAPERS] index + 1 ([paperFor]). */
    val paper: Int = 0,
    /**
     * 1.5.83 (Tom): process settings a look can carry ("Save with this look" in Lab › Develop › Filters & process).
     * −1 = not saved (the shoot screen's own setting stays). Bloom / mist: 0 = off, else strength %. Grain type: 0 Fast,
     * 1 Crystals. A Q menu tap overrides the look's value until another look is picked (Store.setLookProcess).
     */
    val bloom: Int = -1,          // -1..100
    val mist: Int = -1,           // -1..100
    val grainType: Int = -1,      // -1..1
    /** 1.5.84 (Tom): white balance saved with the look: −1 not saved, else an index into MainActivity.AWB_MODES (0 Auto, 1 Daylight … 4 Tungsten, 6 Custom). */
    val wb: Int = -1,             // -1..6 (6 = Custom: [wbKelvin], [wbTint])
    /** 1.5.85: Custom white balance saved with the look: colour temperature (K, 0 = 5500) and tint (−50…50, + magenta). */
    val wbKelvin: Int = 0,        // 0 or 2000..12000
    val wbTint: Int = 0,          // -50..50
    /** 1.5.181: how the film's layers see colour, index into [FilmResponse.KINDS] (0 = normal), and its amount in %. */
    val response: Int = 0,
    val responseAmount: Int = 100, // 0..100
) {
    /** 1.5.149: the phone's own processing: its picture as it is, whatever the sliders and global adjustments say. */
    val phone get() = base == PHONE_BASE.id

    /** The look with Settings › Looks › All looks on top ([GlobalLook]; film stocks only). */
    fun toLook(ev: Float): Look = if (phone) PHONE_LOOK.copy(ev = ev) else FilmHues.apply(GlobalLook.apply(ownLook(ev), baseById(base).film), base).let { if (base in BW_STOCKS && it.bleach != 0f) it.copy(bleach = 0f) else it }
        .copy(filmBoxIso = stockIso(base))

    /**
     * 1.5.149: the look where there is no picture from the phone to show (a RAW, a merge, the RAW viewfinder):
     * [phone] looks are developed plainly there, as No look; every other look is itself.
     */
    fun simLook(ev: Float): Look = if (phone) NONE.toLook(ev) else toLook(ev)

    /** The recipe's own look, without the global adjustments. */
    fun ownLook(ev: Float): Look = Look(
        ev = ev,
        warm = warmth / 10f,
        tint = tint / 10f,
        strength = strength / 100f,
        grain = grain / 100f,
        halation = halation / 100f,
        contrast = contrast / 5f,
        saturation = saturation / 5f,
        shadows = shadows / 5f,
        highlights = highlights / 5f,
        protect = protect,
        mix = if (mix.all { it == 0 }) emptyList() else mix.map { it / 5f },
        mixHue = if (mixHue.all { it == 0 }) emptyList() else mixHue.map { it / 5f },
        vignette = vignette / 50f,
        fade = fade / 100f,
        toneShadowHue = toneShadowHue, toneShadow = toneShadow / 100f,
        toneHighHue = toneHighHue, toneHigh = toneHigh / 100f,
        toneBalance = toneBalance.toFloat(),
        grainSize = GRAIN_SIZES[grainSize.coerceIn(0, 2)],
        sharpen = sharpen / 100f * Sharpen.AMOUNT_MAX,
        sharpenRadius = Sharpen.RADIUS[sharpenSize.coerceIn(0, 2)],
        nr = nr / 3f,
        push = push.toFloat(),
        filtWarm = printWarmth / 10f,
        filtTint = printTint / 10f,
        halInvert = halationLayers == 1,
        // 1.5.83: a black-and-white image is silver already: nothing to leave in.
        bleach = if (base in BW_STOCKS) 0f else bleach / 100f,
        preflash = preflash / 100f,
        edge = edge / 100f,
        glare = glare / 100f,
        response = response,
        responseAmt = responseAmount / 100f,
        // 1.5.102: the stock's own share of grain between its layers (blue grainiest in colour film).
        grainLayerR = StockPhysics.of(base)?.layerGrain?.get(0) ?: 1f,
        grainLayerG = StockPhysics.of(base)?.layerGrain?.get(1) ?: 1f,
        grainLayerB = (StockPhysics.of(base)?.layerGrain?.get(2) ?: 1f) * FilmResponse.blueGrain(response, responseAmount / 100f),
    )

    /** Compact text form, used for storage and share codes: "b=rich;c=1;m=0.2.0…". Defaults are omitted. */
    fun encode(): String {
        val d = Recipe()
        val parts = ArrayList<String>()
        fun put(k: String, v: Int, dv: Int) { if (v != dv) parts += "$k=$v" }
        parts += "b=$base"
        put("st", strength, d.strength); put("c", contrast, d.contrast); put("h", highlights, d.highlights)
        put("s", shadows, d.shadows); put("p", protect, d.protect); put("w", warmth, d.warmth); put("t", tint, d.tint)
        put("sa", saturation, d.saturation); put("sh", sharpen, d.sharpen); put("ss", sharpenSize, d.sharpenSize)
        put("nr", nr, d.nr); put("g", grain, d.grain); put("gs", grainSize, d.grainSize); put("ha", halation, d.halation)
        put("v", vignette, d.vignette)
        put("hi", halationLayers, d.halationLayers)
        put("pu", push, d.push); put("fw", printWarmth, d.printWarmth); put("ft", printTint, d.printTint)
        put("bb", bleach, d.bleach); put("pf", preflash, d.preflash); put("ed", edge, d.edge); put("gl", glare, d.glare); put("pp", paper, d.paper); put("fb", bloom, d.bloom); put("fm", mist, d.mist); put("gt", grainType, d.grainType); put("wb", wb, d.wb); put("wk", wbKelvin, d.wbKelvin); put("wt", wbTint, d.wbTint)
        put("ir", response, d.response); put("ia", responseAmount, d.responseAmount)
        put("f", fade, d.fade); put("tb", toneBalance, d.toneBalance)
        if (toneShadowHue != 0 || toneShadow != 0) parts += "ts=$toneShadowHue.$toneShadow"
        if (toneHighHue != 0 || toneHigh != 0) parts += "tl=$toneHighHue.$toneHigh"
        if (mix.any { it != 0 }) parts += "m=" + mix.joinToString(".")
        if (mixHue.any { it != 0 }) parts += "mh=" + mixHue.joinToString(".")
        return parts.joinToString(";")
    }

    companion object {
        val ZERO_MIX: List<Int> = List(12) { 0 }
        val GRAIN_SIZES = floatArrayOf(1f, 1.8f, 3f)
        /** "No look": neutral base, nothing creative applied. */
        val NONE = Recipe()
        /** Strength 0 = the camera's picture untouched; nothing else may act on it. */
        private val PHONE_LOOK = Look(strength = 0f, grain = 0f, halation = 0f, sharpen = 0f, nr = 0f, edge = 0f)

        fun decode(s: String?): Recipe? {
            if (s.isNullOrBlank()) return null
            val m = HashMap<String, String>()
            for (kv in s.split(';')) {
                val i = kv.indexOf('=')
                if (i > 0) m[kv.substring(0, i).trim()] = kv.substring(i + 1).trim()
            }
            val b = m["b"] ?: return null
            fun i(k: String, dv: Int, lo: Int, hi: Int) = (m[k]?.toIntOrNull() ?: dv).coerceIn(lo, hi)
            val d = Recipe()
            val mix = m["m"]?.split('.')?.map { (it.toIntOrNull() ?: 0).coerceIn(-5, 5) }?.takeIf { it.size == 12 } ?: ZERO_MIX
            val mixHue = m["mh"]?.split('.')?.map { (it.toIntOrNull() ?: 0).coerceIn(-5, 5) }?.takeIf { it.size == 12 } ?: ZERO_MIX
            fun tone(k: String): Pair<Int, Int> {
                val p = m[k]?.split('.') ?: return 0 to 0
                return (p.getOrNull(0)?.toIntOrNull() ?: 0).coerceIn(0, 11) to (p.getOrNull(1)?.toIntOrNull() ?: 0).coerceIn(0, 100)
            }
            val ts = tone("ts"); val tl = tone("tl")
            return Recipe(
                base = baseById(b).id,
                strength = i("st", d.strength, 0, 100), contrast = i("c", 0, -5, 5), highlights = i("h", 0, -5, 5),
                shadows = i("s", 0, -5, 5), protect = i("p", 0, 0, 2), warmth = i("w", 0, -10, 10), tint = i("t", 0, -10, 10),
                saturation = i("sa", 0, -5, 5), mix = mix, mixHue = mixHue, sharpen = i("sh", d.sharpen, 0, 100), sharpenSize = i("ss", d.sharpenSize, 0, 2),
                nr = i("nr", d.nr, 0, 10), grain = i("g", 0, 0, 100), grainSize = i("gs", 0, 0, 2), halation = i("ha", 0, 0, 100),
                vignette = i("v", 0, -50, 50), fade = i("f", 0, 0, 100),
                toneShadowHue = ts.first, toneShadow = ts.second, toneHighHue = tl.first, toneHigh = tl.second,
                toneBalance = i("tb", 0, -5, 5),
                halationLayers = i("hi", 0, 0, 1),
                push = i("pu", 0, -2, 2), printWarmth = i("fw", 0, -10, 10), printTint = i("ft", 0, -10, 10),
                bleach = i("bb", 0, 0, 100),
                preflash = i("pf", 0, 0, 100),
                edge = i("ed", 40, 0, 100),
                glare = i("gl", 0, 0, 100),
                paper = i("pp", 0, 0, PAPERS.size),
                bloom = i("fb", -1, -1, 100), mist = i("fm", -1, -1, 100), grainType = i("gt", -1, -1, 1), wb = i("wb", -1, -1, 6), wbKelvin = i("wk", 0, 0, 12000).let { if (it in 1 until 2000) 2000 else it }, wbTint = i("wt", 0, -50, 50),
                response = i("ir", 0, 0, FilmResponse.KINDS.lastIndex), responseAmount = i("ia", 100, 0, 100),
            )
        }

        /** Share code: "sfl1:<url-encoded name>:<recipe>" (Safelight 1.0). Old "spk1:" codes are still read. */
        const val CODE_PREFIX = "sfl1:"
        private val PREFIXES = listOf("sfl1:", "spk1:")
        fun codeStart(line: String): Int = PREFIXES.map { line.indexOf(it) }.filter { it >= 0 }.minOrNull() ?: -1
        fun shareCode(name: String, r: Recipe): String = CODE_PREFIX + URLEncoder.encode(name, "UTF-8") + ":" + r.encode()

        fun parseShareCode(code: String): Pair<String, Recipe>? {
            val t = code.trim()
            val pre = PREFIXES.firstOrNull { t.startsWith(it) } ?: return null
            val rest = t.removePrefix(pre)
            val i = rest.indexOf(':')
            if (i < 0) return null
            val name = try { URLDecoder.decode(rest.substring(0, i), "UTF-8") } catch (e: Exception) { return null }
            val r = decode(rest.substring(i + 1)) ?: return null
            return name.ifBlank { "Imported look" } to r
        }

        /**
         * Result of reading a block of share codes: the looks found, how many non-blank, non-comment lines were skipped, and
         * for each look the section heading it came under (1.2.1; null before the first heading).
         */
        class ParsedCodes(val looks: List<Pair<String, Recipe>>, val skipped: Int, val sections: List<String?> = looks.map { null }) {
            val hasSections get() = sections.any { it != null }
        }

        /** A section heading: "# --- Name ---" (two or more dashes each side) or "## Name". Other # lines are plain comments. */
        private val SECTION = Regex("""^#\s*-{2,}\s*(.+?)\s*-{2,}\s*$|^##\s*([^#].*?)\s*$""")
        fun sectionOf(line: String): String? = SECTION.matchEntire(line.trim())?.let { m -> (m.groupValues[1].ifEmpty { m.groupValues[2] }).trim().ifEmpty { null } }

        /** [name], or "name (2)", "name (3)" … the first not in [taken] (case-insensitive). */
        fun uniqueName(name: String, taken: Collection<String>): String {
            val low = taken.map { it.lowercase() }.toSet()
            if (name.lowercase() !in low) return name
            var n = 2
            while ("$name ($n)".lowercase() in low) n++
            return "$name ($n)"
        }

        /**
         * Reads any number of share codes from pasted text or a file: one per line, from "sfl1:" (or the older "spk1:") to the end of the line;
         * blank lines and lines starting with # are ignored (a "# --- Heading ---" line starts a section); other lines that don't hold a
         * valid code count as skipped.
         * Names that repeat (within the text, or already in [existing]) get " (2)", " (3)" …
         */
        fun parseShareCodes(text: String, existing: Collection<String> = emptyList()): ParsedCodes {
            val taken = existing.toMutableList()
            val out = ArrayList<Pair<String, Recipe>>()
            val secs = ArrayList<String?>()
            var section: String? = null
            var skipped = 0
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if (line.startsWith("#")) { sectionOf(line)?.let { section = it }; continue }
                if (line.isEmpty()) continue
                val i = codeStart(line)
                val parsed = if (i < 0) null else parseShareCode(line.substring(i))
                if (parsed == null) { skipped++; continue }
                val name = uniqueName(parsed.first, taken)
                taken += name
                out += name to parsed.second
                secs += section
            }
            return ParsedCodes(out, skipped, secs)
        }
    }
}

class LookEntry(val id: String, val name: String, val recipe: Recipe) {
    /** Built-in film-stock look: never stored, can't be renamed or deleted. */
    val builtIn get() = id.startsWith(LookLibrary.FILM_PREFIX)
}

/**
 * The library of saved looks, the ordered quick looks (C1, C2, … by position, pointing at look ids),
 * the active look (null = No look) and the working recipe (what's on screen, possibly edited since it was saved).
 * Besides the saved looks there are built-in `film:<stockId>` looks, one per film stock; they are never serialised.
 * Stored as plain text so it can be unit-tested without Android.
 */
class LookLibrary(
    val looks: MutableList<LookEntry>,
    val slots: MutableList<String>,
    var activeId: String?,
    var working: Recipe,
) {
    /** Look folders (0.9.2), in display order, and when each look was last activated (ms). */
    val folders: MutableList<LookFolder> = LookFolder.defaults()
    val lastUsed: MutableMap<String, Long> = HashMap()
    /** Film stocks saved with the user's own settings (1.0.3); Restore default removes the entry. */
    val filmOverrides: MutableMap<String, Recipe> = HashMap()
    fun byId(id: String?): LookEntry? = looks.firstOrNull { it.id == id }
        ?: PHONE_ENTRY.takeIf { it.id == id }
        ?: FILM_LOOKS.firstOrNull { it.id == id }?.let { f -> filmOverrides[f.id]?.let { LookEntry(f.id, f.name, it) } ?: f }
    fun filmChanged(id: String) = id in filmOverrides
    /** Put the film stock [id] back to its built-in settings. */
    fun restoreFilm(id: String) {
        filmOverrides.remove(id)
        if (activeId == id) working = byId(id)?.recipe ?: working
    }
    /** Every look name in use (saved looks and film stocks), for name clashes. */
    fun names(): List<String> = looks.map { it.name } + PHONE_ENTRY.name + FILM_LOOKS.map { it.name }
    /** The look called [name] (case and spaces ignored), other than [except]. */
    fun byName(name: String, except: String? = null): LookEntry? {
        val n = name.trim().lowercase()
        return (looks + PHONE_ENTRY + FILM_LOOKS).firstOrNull { it.id != except && it.name.trim().lowercase() == n }?.let { byId(it.id) }
    }
    val active get() = byId(activeId)
    val modified get() = working != (active?.recipe ?: Recipe.NONE) && !(working.phone && active?.recipe?.phone == true)

    /** Puts another film stock under the working look; from the phone's own processing it goes to that stock's look. */
    fun changeStock(baseId: String) {
        if (working.phone) activate(FILM_PREFIX + baseId) else working = working.copy(base = baseId)
    }
    /** Position in the quick looks, or -1. */
    fun slotOf(id: String) = slots.indexOf(id)

    fun activate(id: String?, now: Long = System.currentTimeMillis()) {
        activeId = byId(id)?.id
        working = active?.recipe ?: Recipe.NONE
        activeId?.let { lastUsed[it] = now }
    }

    fun newId(): String {
        var n = looks.size + 1
        while (looks.any { it.id == "l$n" }) n++
        return "l$n"
    }

    fun add(name: String, r: Recipe): LookEntry = LookEntry(newId(), name, r).also { looks += it }

    /** Rename / re-save a look. Film stocks keep their name; their settings are saved as an override. */
    fun replace(id: String, name: String? = null, recipe: Recipe? = null) {
        if (id.startsWith(FILM_PREFIX)) {
            if (recipe != null && FILM_LOOKS.any { it.id == id }) {
                if (recipe == FILM_LOOKS.first { it.id == id }.recipe) filmOverrides.remove(id) else filmOverrides[id] = recipe
            }
            return
        }
        val i = looks.indexOfFirst { it.id == id }
        if (i < 0) return
        val o = looks[i]
        looks[i] = LookEntry(o.id, name ?: o.name, recipe ?: o.recipe)
    }

    /** Delete a saved look (built-in film looks stay; they can only be un-pinned). */
    fun remove(id: String) {
        if (looks.none { it.id == id }) return
        looks.removeAll { it.id == id }
        slots.removeAll { it == id }
        folders.forEach { it.lookIds.remove(id) }
        lastUsed.remove(id)
        if (activeId == id) activeId = null
    }

    /** Add [id] at the end of the quick looks (no-op if already there or unknown). */
    fun pin(id: String) {
        if (byId(id) != null && id !in slots) slots += id
    }

    fun unpin(id: String) { slots.remove(id) }

    /** Move a quick look earlier (−1) or later (+1) by [delta] places, clamped. */
    fun move(id: String, delta: Int) {
        val i = slots.indexOf(id)
        if (i < 0) return
        val j = (i + delta).coerceIn(0, slots.size - 1)
        if (j == i) return
        slots.removeAt(i); slots.add(j, id)
    }

    /** Saved looks only; built-in film looks are never written. */
    fun serializeLooks(): String = looks.filter { !it.builtIn }.joinToString("\n") { "${it.id}|${esc(it.name)}|${it.recipe.encode()}" }
    fun serializeSlots(): String = slots.joinToString(",")
    fun serializeFolders(): String = LookFolder.serialize(folders)
    fun serializeFilmOverrides(): String = filmOverrides.entries.joinToString("\n") { "${it.key}|${it.value.encode()}" }
    fun serializeLastUsed(): String = LookFolder.serializeLastUsed(lastUsed.filterKeys { byId(it) != null })

    companion object {
        const val FILM_PREFIX = "film:"
        /** 1.5.149 (Tom): "a look that's just the standard camera processing". Built in, can't be edited. */
        val PHONE_ENTRY = LookEntry(FILM_PREFIX + PHONE_BASE.id, PHONE_BASE.name, Recipe(base = PHONE_BASE.id, wb = 0))
        /** One built-in look per film stock: the stock with everything else at its default. */
        val FILM_LOOKS: List<LookEntry> = FILM_BASES.map { LookEntry(FILM_PREFIX + it.id, it.name, filmDefault(it.id)) }

        /**
         * 1.4.0 (phase 4): the built-in look of a stock is the film itself, with its own grain and halation and no
         * digital finishing. Grain comes from the maker's data (StockPhysics, 1.5.82); Vision3's
         * remjet backing stops almost all halation, the still films' anti-halation layer most of it).
         */
        fun filmDefault(id: String): Recipe {
            // 1.5.82: from the maker's published granularity and the stock's own print contrast (StockPhysics).
            val grain = StockPhysics.of(id)?.defaultGrain ?: 15
            val hal = when {
                id.startsWith("vision") || id == "verita200d" -> 3
                id in BW_STOCKS -> 0
                isSlide(id) -> 6
                else -> 10
            }
            // 1.5.93 (Tom): film is balanced for one light: daylight stocks save Daylight, tungsten (T) stocks Tungsten
            // (index in MainActivity.AWB_MODES); B&W saves none.
            // 1.5.119 (Tom): back to Auto for every stock that isn't explicitly daylight (D) or tungsten (T) balanced.
            val wb = when { id in BW_STOCKS -> -1; id == "vision200t" || id == "vision500t" -> 4; id in LookTypes.D_BASES -> 1; else -> 0 }
            return Recipe(base = id, grain = grain, halation = hal, wb = wb)
        }

        private fun esc(s: String) = s.replace("|", "/").replace("\n", " ")

        fun parse(looks: String?, slots: String?, activeId: String?, working: String?, folders: String? = null, lastUsed: String? = null, filmOverrides: String? = null): LookLibrary {
            val list = looks.orEmpty().lines().mapNotNull { line ->
                val p = line.split('|')
                if (p.size < 3 || p[0].startsWith(FILM_PREFIX)) return@mapNotNull null
                val r = Recipe.decode(p[2]) ?: return@mapNotNull null
                LookEntry(p[0], p[1], r)
            }.toMutableList()
            val lib = LookLibrary(list, mutableListOf(), null, Recipe.NONE)
            for (line in filmOverrides.orEmpty().lines()) {
                val p = line.split('|')
                if (p.size == 2 && FILM_LOOKS.any { it.id == p[0] }) Recipe.decode(p[1])?.let { lib.filmOverrides[p[0]] = it }
            }
            // Old data stored exactly four entries with empty ones for free slots: drop empties and unknown ids.
            for (v in slots.orEmpty().split(',')) if (v.isNotBlank() && lib.byId(v) != null && v !in lib.slots) lib.slots += v
            lib.activeId = lib.byId(activeId?.takeIf { it.isNotBlank() })?.id
            lib.working = Recipe.decode(working) ?: lib.active?.recipe ?: Recipe.NONE
            // 0.9.1 and older have no folders: Quick, All mine, Film stocks, nothing hidden.
            lib.folders.clear(); lib.folders += LookFolder.parse(folders)
            lib.lastUsed += LookFolder.parseLastUsed(lastUsed).filterKeys { lib.byId(it) != null }
            return lib
        }

        /** Looks every new library starts with. */
        fun defaults(): List<Pair<String, Recipe>> = listOf(
            "Daily Neg" to Recipe(base = "gold200", contrast = 1, highlights = -1, shadows = 1, saturation = -1, grain = 25, halation = 15),
            "Rich Day" to Recipe(base = "ektar100", contrast = 1, sharpen = 40),
            "Quiet" to Recipe(base = "pro400h", contrast = -1, shadows = 1, protect = 1, grain = 15),
            "Mono Street" to Recipe(base = "doublex", contrast = 2, grain = 40, grainSize = 1, vignette = 15),
            "Portra 400" to Recipe(base = "portra400", grain = 20, halation = 20),
        )

        /**
         * Builds the library from 0.7.x quick slots ("stock=1;ev=9;warm=100;…", values 0..200 centred on 100)
         * plus the current settings, adding the default looks when there's little to migrate.
         */
        fun migrate(oldSlots: List<String?>, current: String?, activeSlot: Int): LookLibrary {
            val lib = LookLibrary(mutableListOf(), mutableListOf(), null, Recipe.NONE)
            val bySlot = arrayOfNulls<String>(4)
            oldSlots.forEachIndexed { i, s ->
                val r = fromOld(s) ?: return@forEachIndexed
                val e = lib.add(baseById(r.base).name, r)
                if (i < 4) { bySlot[i] = e.id; lib.pin(e.id) }
            }
            if (lib.looks.size < 2) for ((n, r) in defaults()) {
                val e = lib.add(n, r)
                if (lib.slots.size < 4) lib.pin(e.id)
            }
            val act = if (activeSlot in 0..3) bySlot[activeSlot] else null
            lib.activate(act ?: lib.looks.firstOrNull()?.id)
            fromOld(current)?.let { lib.working = it }
            return lib
        }

        fun fromOld(s: String?): Recipe? {
            if (s.isNullOrBlank()) return null
            val m = s.split(';').mapNotNull { kv -> kv.split('=').takeIf { it.size == 2 }?.let { it[0] to (it[1].toIntOrNull() ?: return@mapNotNull null) } }.toMap()
            val stock = LEGACY_STOCK_IDS.getOrNull(m["stock"] ?: return null)?.let { id -> STOCKS.first { it.id == id } } ?: return null
            fun c(k: String, div: Int, lim: Int) = Math.round(((m[k] ?: 100) - 100) / div.toFloat()).coerceIn(-lim, lim)
            return Recipe(
                base = stock.id, strength = (m["strength"] ?: 100).coerceIn(0, 100),
                contrast = c("contrast", 20, 5), saturation = c("saturation", 20, 5), shadows = c("shadows", 20, 5), highlights = c("highlights", 20, 5),
                warmth = c("warm", 10, 10), tint = c("tint", 10, 10),
                grain = (m["grain"] ?: 20).coerceIn(0, 100), halation = (m["halation"] ?: 20).coerceIn(0, 100),
            )
        }
    }
}
