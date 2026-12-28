package dev.spektracam

data class Stock(val id: String, val name: String, val print: String, /** 1.5.88: box speed (EI the maker rates it at). */ val iso: Int = 400) {
    /** 1.4.0: a reversal film: its density falls with exposure and it is viewed (scanned) itself, never printed. */
    val slide get() = print == "slide"
}

fun isSlide(id: String) = STOCKS.any { it.id == id && it.slide }

/** 1.5.88: the stock's box speed, or [Look.DEFAULT_FILM_ISO] for a base that isn't a film (No look). */
fun stockIso(id: String): Float = STOCKS.firstOrNull { it.id == id }?.iso?.toFloat() ?: Look.DEFAULT_FILM_ISO

/** Film + print pairings. 1.3.11: colour stocks are two-stage (negative → density, then print or scan; SFL4). 1.3.9: baked with spektrafilm 0.3.4 (tools/lutbake): log input −7…+6 stops, 33³, print and scan finish, sRGB and P3 out. 1.4.7: Double-X and Tri-X are the experimental branch's single-channel B&W profiles, two-stage too. */
val STOCKS = listOf(
    Stock("portra160", "Portra 160", "Portra Endura", 160),
    Stock("portra400", "Portra 400", "Portra Endura", 400),
    Stock("portra800", "Portra 800", "Portra Endura", 800),
    // 1.4.7: spektrafilm's own measured push-processed Portra 800 (not our push control on the normal profile).
    Stock("portra800p1", "Portra 800 push 1", "Portra Endura", 1600),
    Stock("portra800p2", "Portra 800 push 2", "Portra Endura", 3200),
    Stock("ektar100", "Ektar 100", "Supra Endura", 100),
    Stock("gold200", "Gold 200", "Supra Endura", 200),
    Stock("ultramax400", "UltraMax 400", "Supra Endura", 400),
    Stock("c200", "Fuji C200", "Crystal Archive II", 200),
    Stock("pro400h", "Fuji Pro 400H", "Crystal Archive II", 400),
    Stock("xtra400", "Superia X-TRA 400", "Crystal Archive II", 400),
    Stock("vision50d", "Vision3 50D", "2383 print", 50),
    Stock("vision250d", "Vision3 250D", "2383 print", 250),
    Stock("vision200t", "Vision3 200T", "2383 print", 200),
    Stock("vision500t", "Vision3 500T", "2383 print", 500),
    Stock("verita200d", "Verita 200D", "2383 print", 200),
    // 1.4.0: real reversal profiles (spektrafilm 0.3.4, tools/lutbake/bake_slide.py): the slide itself, scanned.
    Stock("provia100f", "Provia 100F", "slide", 100),
    Stock("velvia100", "Velvia 100", "slide", 100),
    Stock("ektachrome100", "Ektachrome E100", "slide", 100),
    Stock("kodachrome64", "Kodachrome 64", "slide", 64),
    // 1.4.7: real B&W profiles from spektrafilm's experimental branch (tools/lutbake/bake_bw.py): Double-X 5222 printed
    // on 2302 (replaces the resampled 0.3.3 bake), and Tri-X 7266 reversal.
    Stock("doublex", "Double-X B&W", "2302 print", 250),
    Stock("trix", "Tri-X B&W reversal", "slide", 200),
    // 1.5.189: films that were imitated on a neighbouring stock before (tools/lutbake/bake_negs.py): profiles from the
    // makers' data sheets by Fotufilm (MUAStudio) and Negs (Noah Haasis), CC BY-SA 4.0. B&W negatives on Ilford Multigrade.
    Stock("pro160s", "Fuji Pro 160S", "Crystal Archive II", 160),
    Stock("superia1600", "Superia 1600", "Crystal Archive II", 1600),
    Stock("portra400vc", "Portra 400VC", "Portra Endura", 400),
    Stock("velvia50", "Velvia 50", "slide", 50),
    Stock("astia100f", "Astia 100F", "slide", 100),
    Stock("kodachrome25", "Kodachrome 25", "slide", 25),
    Stock("trix400", "Tri-X 400 B&W", "Multigrade", 400),
    Stock("hp5", "HP5 Plus B&W", "Multigrade", 400),
    Stock("fp4", "FP4 Plus B&W", "Multigrade", 125),
    Stock("delta3200", "Delta 3200 B&W", "Multigrade", 3200),
    Stock("tmax100", "T-Max 100 B&W", "Multigrade", 100),
    Stock("acros100", "Acros 100 B&W", "Multigrade", 100),
)

/** 1.5.189: the stocks added with this version. */
val STOCKS_15189 = setOf("pro160s", "superia1600", "portra400vc", "velvia50", "astia100f", "kodachrome25",
    "trix400", "hp5", "fp4", "delta3200", "tmax100", "acros100")

/** 1.4.7: the black-and-white stocks (Colour/B&W default, no print filtration). */
val BW_STOCKS = setOf("doublex", "trix", "trix400", "hp5", "fp4", "delta3200", "tmax100", "acros100")

/** Stock indices in old (spk1/0.8) recipes were positions in the list as it stood before 1.4.7's additions (later ones are left out too). */
val LEGACY_STOCK_IDS: List<String> = STOCKS.map { it.id } - setOf("portra800p1", "portra800p2", "verita200d", "trix") - STOCKS_15189

/**
 * 1.5.117 (Tom, from the Unspektrawesome comparison: "add all 7 papers"): the print papers spektrafilm models. Each
 * colour negative ships with its own paper ([Stock.print], index 0 = "the film's own" in [Recipe.paper]) and the others
 * as print tables only (tools/lutbake/bake_paper.py, 25³): the same negative, printed on another paper.
 */
data class Paper(val id: String, val name: String, val note: String)

val PAPERS = listOf(
    Paper("portraendura", "Portra Endura", "Kodak's portrait paper: soft contrast, gentle colour, kind to skin."),
    Paper("supra", "Supra Endura", "Kodak's punchier portrait paper: more contrast and colour than Portra Endura."),
    Paper("ultra", "Ultra Endura", "Kodak's most saturated colour paper: vivid, contrasty prints."),
    Paper("premier", "Endura Premier", "Kodak's newer all-round paper: rich colour, deep blacks."),
    Paper("edge", "Ektacolor Edge", "Kodak's everyday lab paper: bright, a little warm."),
    Paper("crystal", "Crystal Archive II", "Fujifilm's paper: cooler greens and blues, crisp whites."),
    Paper("p2383", "2383 cinema print", "Kodak's cinema release print: deep blacks, warm highlights, the film-theatre look."),
    Paper("p2393", "2393 cinema print", "Kodak's premier cinema print: richer blacks and more saturation than 2383."),
    // 1.5.190: not papers but a minilab scanner reading the negative itself (tools/lutbake/bake_labscan.py). Our own tuning
    // from how labs describe the machines. New entries go at the end: [Recipe.paper] is an index.
    Paper("frontier", "Frontier style scan", "Like a Fujifilm Frontier lab scan: contrasty and vivid, deep blacks that lean blue, golden skin."),
    Paper("noritsu", "Noritsu style scan", "Like a Noritsu lab scan: flatter and softer, open shadows, warm mid-tones, peach skin."),
)

/** 1.5.190: the entries of [PAPERS] that are lab scanners, not papers. */
val SCANNERS = setOf("frontier", "noritsu")

/** The paper a stock is baked with (its own), or null: slides and B&W have none to change. */
fun ownPaper(stockId: String): Paper? {
    val s = STOCKS.firstOrNull { it.id == stockId } ?: return null
    if (s.slide || stockId in BW_STOCKS) return null
    return when (s.print) {
        "Portra Endura" -> PAPERS[0]
        "Supra Endura" -> PAPERS[1]
        "Crystal Archive II" -> PAPERS[5]
        "2383 print" -> PAPERS[6]
        else -> null
    }
}

/** The paper id to load for [stockId] with recipe paper index [paper] (0 = own), or null for the stock's own table. */
fun paperFor(stockId: String, paper: Int): String? {
    val own = ownPaper(stockId) ?: return null
    val p = PAPERS.getOrNull(paper - 1) ?: return null
    return if (p.id == own.id) null else p.id
}
