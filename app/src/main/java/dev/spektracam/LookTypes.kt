package dev.spektracam

/**
 * 1.5.103 (Tom picked mockup C, 18 Dec): every look sorted by itself from its film stock, for the shoot screen's
 * film strip. Nothing is filed by hand: type from the base stock, light from a T stock or the white balance the
 * look saves, source from where the look comes from (a bare spektrafilm stock, a film look, or one with digital
 * finishing such as toning, colour mix or fade).
 */
object LookTypes {
    /** The rail of the film strip, in order. Colour, Cine, Slide and B&W hold film looks and base stocks; Styled and Base are sets of their own. */
    const val COLOUR = "C"; const val CINE = "M"; const val SLIDE = "S"; const val BW = "B"; const val STYLED = "y"; const val BASE = "s"
    /** 1.5.182 (Tom): films that see colours their own way (a colour response: Aerochrome, infrared, LomoChrome, redscale) are a set of their own. */
    const val ODD = "o"
    /** 1.5.149: the phone's own processing: no film type, so it shows under All only. */
    const val PHONE = "p"
    val RAIL = listOf(COLOUR, CINE, SLIDE, BW, STYLED, ODD, BASE)
    /**
     * 1.5.132 (Tom: "colour should include everything that has colours, and B&W anything that doesn't, then the
     * others are subtypes"): colour vs B&W is the strip's C/B&W button; the rail holds the subtypes, for both alike:
     * All, Negative (COLOUR's id, kept so saved choices stay valid), Cine, Slide, Styled. Double-X is a B&W cine
     * stock, Tri-X reversal a B&W slide.
     */
    val TYPES = listOf(ANY, COLOUR, CINE, SLIDE, STYLED, ODD)
    /** 1.5.106 (Tom): swipe up / down on the strip switches view: film types, base stocks, favourites (the Quick folder), recent. */
    const val VIEW_TYPES = "types"; const val VIEW_BASE = "base"; const val VIEW_FAV = "fav"; const val VIEW_RECENT = "recent"
    /**
     * 1.5.150 (Tom): the Standard camera look (the phone's own processing) has a view of its own, "Phone", and
     * stays out of the film views (Film types, Base stocks, and smart views unless their Film type filter picks Phone).
     */
    const val VIEW_PHONE = "phone"
    val VIEWS = listOf(VIEW_TYPES, VIEW_BASE, VIEW_FAV, VIEW_RECENT, VIEW_PHONE)
    fun viewName(v: String) = when (v) { VIEW_BASE -> "Base stocks"; VIEW_FAV -> "Favourites"; VIEW_RECENT -> "Recent"; VIEW_PHONE -> "Phone"; else -> "Film types" }
    /** 1.5.107 (Tom): each visible top-level folder of yours is a view too, after Recent ("folder:<id>"). */
    const val VIEW_FOLDER = "folder:"
    /** 1.5.205 (Tom): the smart views every install starts with (StripViews.DEFAULT_SMARTS), by id. */
    const val D_COLOUR = "dcol"; const val D_SLIDE = "dslide"; const val D_BW = "dbw"; const val D_CINE = "dcine"
    /** 1.5.107 (Tom): colour / black-and-white filter (ANY = both). */
    const val CHROMA_COLOUR = "col"; const val CHROMA_BW = "bw"
    fun chromaOk(k: Kind, chroma: String) = when (chroma) { CHROMA_COLOUR -> k.type != null && k.type != BW && k.type != PHONE; CHROMA_BW -> k.type == BW; else -> true }
    fun lightOk(k: Kind, light: String) = when (light) { DAY -> k.daylight; TUNGSTEN -> k.tungsten; else -> true }

    fun railName(k: String) = when (k) { ANY -> "All"; COLOUR -> "Negative"; CINE -> "Cine"; SLIDE -> "Slide"; BW -> "B&W"; STYLED -> "Styled"; ODD -> "Odd"; PHONE -> "Phone"; else -> "Base" }
    fun longName(k: String) = when (k) { ANY -> "All film types"; COLOUR -> "Negative film"; CINE -> "Cinema film"; SLIDE -> "Slide film"; BW -> "Black & white"; STYLED -> "Styled looks"; ODD -> "Infrared and odd films"; PHONE -> "Standard camera"; else -> "Spektrafilm stocks" }

    /** Light filter: any, daylight-balanced only (1.5.105: saved Daylight WB, not Auto), tungsten only. */
    const val ANY = "any"; const val DAY = "day"; const val TUNGSTEN = "t"

    private val CINE_BASES = setOf("vision50d", "vision250d", "vision200t", "vision500t", "verita200d")
    /** 1.5.132: B&W stocks by subtype (Double-X 5222 is motion-picture film). */
    private val CINE_BW = setOf("doublex")
    private val T_BASES = setOf("vision200t", "vision500t")
    /** 1.5.119 (Tom): only stocks balanced for one light by name (D / T) save a white balance; the rest use Auto. */
    val D_BASES = setOf("vision50d", "vision250d", "verita200d")

    /** [type]: C, M, S or B (B&W whatever its subtype); [sub]: the subtype C (negative), M (cine) or S (slide), for colour and B&W alike. */
    data class Kind(val type: String?, val tungsten: Boolean, val source: String, val iso: Int, val daylight: Boolean = false, val sub: String? = type?.takeIf { it != BW }) {
        val bw get() = type == BW
        val phone get() = type == PHONE
        /** Styled looks and odd films have a set of their own, outside Negative, Cine, Slide and B&W. */
        val apart get() = source == STYLED || source == ODD
    }

    /** 1.5.132: the subtype of a base stock (negative, cine or slide), B&W stocks included; null for No look. */
    fun subOfBase(base: String): String? = when {
        typeOfBase(base) == null || base == PHONE_BASE.id -> null
        base in CINE_BASES || base in CINE_BW -> CINE
        isSlide(base) -> SLIDE
        else -> COLOUR
    }

    /** Film type of a base stock: C, M, S, B, or null for No look. */
    fun typeOfBase(base: String): String? = when {
        base == PHONE_BASE.id -> PHONE
        base == "neutral" || STOCKS.none { it.id == base } -> null
        base in BW_STOCKS -> BW
        base in CINE_BASES -> CINE
        isSlide(base) -> SLIDE
        else -> COLOUR
    }

    /** Balanced for tungsten light: the look saves Tungsten (or a Custom white balance under 4200 K), or it is a T stock that saves no daylight balance. */
    fun tungsten(r: Recipe): Boolean = when {
        r.wb == 4 -> true
        r.wb == MainActivity.CUSTOM_WB -> r.wbKelvin in 1..4200
        r.wb in 1..3 || r.wb == 5 -> false
        else -> r.base in T_BASES
    }

    /** 1.5.105 (Tom): balanced for daylight only when the look saves it: Daylight white balance (about 5500 K) or a Custom one near it. Auto shows neither sun nor moon. */
    fun daylight(r: Recipe): Boolean = r.wb == 1 || (r.wb == MainActivity.CUSTOM_WB && r.wbKelvin in 4800..6500)

    /** Digital finishing on top of the film: toning, colour mix, hue shifts or fade. */
    fun styled(r: Recipe): Boolean = r.toneShadow > 0 || r.toneHigh > 0 || r.mix.any { it != 0 } || r.mixHue.any { it != 0 } || r.fade > 0

    /** 1.5.182: a film with a colour response of its own (infrared, redscale…); wins over [styled]. */
    fun odd(r: Recipe): Boolean = r.response > 0

    private val ISOS = setOf(12, 25, 50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1600, 3200, 6400)
    private val PUSH_STOPS = Regex("""push\s*\+?([1-3])\b""", RegexOption.IGNORE_CASE)

    /**
     * The speed the look shoots at. A look named after a film says it ("Tri-X push 1600", "CineStill 800T",
     * "Portra 800 push 1" = 1600); otherwise the base stock's box speed, doubled per stop of push.
     */
    fun iso(name: String, r: Recipe): Int {
        val nums = Regex("""\d+""").findAll(name).mapNotNull { m -> m.value.toIntOrNull()?.takeIf { it in ISOS }?.let { m.range.first to it } }.toList()
        val push = PUSH_STOPS.find(name)
        if (nums.isNotEmpty()) {
            if (push != null) nums.lastOrNull { it.first < push.range.first }?.let { return it.second shl push.groupValues[1].toInt() }
            return nums.last().second
        }
        val box = STOCKS.firstOrNull { it.id == r.base }?.iso ?: return 0
        val p = r.push.coerceIn(-2, 2)
        return if (p >= 0) box shl p else box shr -p
    }

    fun kind(e: LookEntry): Kind {
        val r = e.recipe
        val src = when { r.phone -> PHONE; e.builtIn -> BASE; odd(r) -> ODD; styled(r) -> STYLED; else -> "f" }
        return Kind(typeOfBase(r.base), tungsten(r), src, iso(e.name, r), daylight(r) && !tungsten(r), subOfBase(r.base))
    }

    /** Whether a look belongs to a rail set and passes the light filter. */
    fun matches(k: Kind, set: String, light: String): Boolean {
        if (k.type == null) return false
        val inSet = when (set) {
            ANY -> !k.phone // 1.5.150: the phone look lives in the Phone view
            STYLED, ODD -> k.source == set
            BASE -> k.source == BASE
            BW -> k.bw && !k.apart // a saved choice from before 1.5.132
            else -> k.sub == set && !k.apart
        }
        return inSet && lightOk(k, light)
    }

    /** The looks of one set, slow to fast, then by name. */
    fun set(all: List<LookEntry>, set: String, light: String): List<LookEntry> =
        all.map { it to kind(it) }.filter { matches(it.second, set, light) }
            .sortedWith(compareBy({ it.second.iso }, { it.first.name.lowercase() })).map { it.first }

    /** 1.5.132: the rail cell a look belongs to (its subtype, or Styled / Odd). */
    fun subSet(k: Kind): String? = when { k.type == null -> null; k.apart -> k.source; else -> k.sub }

    /** The set a look shows in first (its type, or Styled / Odd): its colour mark on tiles. */
    fun homeSet(k: Kind): String? = when { k.type == null -> null; k.apart -> k.source; else -> k.type }

    /** Colour of a type, the same on every tile and on the rail (shoot screen is always dark). */
    fun colour(set: String?): Int = when (set) {
        COLOUR -> 0xFFE3A24A.toInt(); CINE -> 0xFF5FC3B5.toInt(); SLIDE -> 0xFF9AA6F7.toInt(); BW -> 0xFFD9D1CD.toInt()
        STYLED -> 0xFFE592B0.toInt(); ODD -> 0xFFD6453F.toInt(); PHONE -> 0xFF8FB7C9.toInt(); BASE, ANY -> 0xFFF2E2DC.toInt(); else -> 0xFF73574F.toInt()
    }
}
