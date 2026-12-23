package dev.spektracam

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import androidx.core.content.res.ResourcesCompat

/**
 * Safelight's themes: camera bodies in their real finishes (1.5.127–1.5.130). 1.5.161: each finish has a dark and a
 * light palette; the user picks a finish and a mode (dark / light / auto = the phone's).
 * The shoot screen is always dark: it uses the dark neutrals with the chosen theme's accent.
 */
data class ThemeTokens(
    val id: String, val name: String, val dark: Boolean,
    val app: Int, val card: Int, val c2: Int, val c3: Int,
    val ink: Int, val dim: Int, val mute: Int, val line: Int,
    val accent: Int, val onAccent: Int,
    /** Accent used on the always-dark shoot screen (lighter for the light themes). */
    val shootAccent: Int, val shootOnAccent: Int,
    // 1.5.127 (Tom, 19 Dec: themes after famous camera bodies that cover everything, corners and icons included).
    /** Corner radii in dp: controls (chips, boxes, buttons) and cards. */
    val rControl: Float = 6f, val rCard: Float = 10f,
    /** Satin-chrome "top plate" behind the shoot screen's top bar and the Settings header; 0 = none. */
    val plate: Int = 0, val plateInk: Int = 0,
    /** Fill of the photo shutter button (chrome, black, or the camera's own colour); 0 = the text colour. */
    val shutterFill: Int = 0,
    /** Typeface set (Fonts.SETS key) used when Typeface is "Theme's own"; null = IBM Plex. */
    val fonts: String? = null,
    /** Icon line weight: IconStroke style. */
    val iconStroke: Int = 15,
    /** Where it is listed: "classic" (the first four) or "body" (camera bodies). */
    val group: String = "classic",
    /** One line on what the theme comes from, shown under the picker. */
    val from: String = "",
    /**
     * 1.5.128/1.5.129 (Tom: true metal + black leather): the body covering behind screens (Ui.leather): "vulcanite",
     * "fine", "pebble", "coarse", "grain", "matte", "tan" or "titanium"; null = none. Appearance › Body texture: Plain turns it off.
     */
    val texture: String? = null,
    /** 1.5.129: a pentaprism hump drawn on the chrome top plate (width in dp; 0 = none). */
    val hump: Int = 0,
    /** 1.5.129: a thin line under the top bar and the Settings header (Nikon F3's red stripe); 0 = none. */
    val stripe: Int = 0,
    /** 1.5.129: the model's mark on the top bar and the Settings header: "dot" (Leica red dot), "F" (Pen F's gothic F), "zorki" (Cyrillic name). */
    val mark: String? = null,
    /** 1.5.129: detail on the shutter button: "socket" (cable release), "knurl", "stripe" (F3 red stripe), "gem" (T2 sapphire). */
    val shutterMark: String? = null,
    /** 1.5.130 (Tom): one camera, several real finishes: [family] groups them in the picker, [finish] names this one. */
    val family: String = id, val finish: String = "",
    /** 1.5.130: brass worn through the black paint at the top plate's edges (Leica black paint); 0 = none. */
    val wear: Int = 0,
    /**
     * 1.5.130 (Tom: the simulated metal must match the real body: no satin on a painted camera): how the top plate's
     * metal is finished: "satin" (satin chrome, fine brushing), "paint" (gloss black enamel), "blasted" (bead-blasted
     * titanium), "brushed" (SX-70's brushed chrome).
     */
    val metal: String = "satin",
    /** 1.5.161: the finish this palette belongs to; "" = itself. */
    val base: String = "",
    /** 1.5.163: on a light (metal) palette, the body's covering shown on the header plate (black leather on chrome). */
    val cover: String? = null,
) {
    /** Chrome-and-black body with a covering: satin-chrome edges, leather behind. */
    val leather: Boolean get() = texture != null
}

object Themes {
    private fun c(hex: Long) = hex.toInt()

    val DARKROOM = ThemeTokens("darkroom", "Darkroom", true,
        c(0xFF0F0807), c(0xFF180D0B), c(0xFF221311), c(0xFF2E1A17),
        c(0xFFF2E2DC), c(0xFFA88A82), c(0xFF73574F), c(0xFF2A1714),
        c(0xFFC4402F), c(0xFFFFF0EC), c(0xFFC4402F), c(0xFFFFF0EC))
    val LEATHERETTE = ThemeTokens("leatherette", "Leatherette", true,
        c(0xFF141211), c(0xFF1C1A18), c(0xFF26231F), c(0xFF322E29),
        c(0xFFEFEAE3), c(0xFFA79F95), c(0xFF736B62), c(0xFF2D2925),
        // 1.5.2: a brass accent (was the paper white E6E0D6, which made active controls look like any other light text: Tom, 9 Dec).
        c(0xFFD9A043), c(0xFF1A1206), c(0xFFD9A043), c(0xFF1A1206))
    // ---- 1.5.127: camera bodies (mockups picked by Tom, 19 Dec: serious, accurate, chrome and black) ----
    private const val CHROME = 0xFFC9C9C5
    private const val CHROME_FILL = 0xFFCDCDC9
    private const val BLACK_FILL = 0xFF1B1B1C
    /** Quiet text (descriptions, notes). 1.5.166 (Tom: hard to read): nearer the secondary text (82 %, was 62 %). */
    private fun mute(dim: Int, app: Int): Int {
        fun ch(sh: Int) = ((((dim shr sh) and 0xFF) * 0.82f + ((app shr sh) and 0xFF) * 0.18f).toInt())
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }
    private fun mid(a: Int, b: Int, t: Float): Int {
        fun ch(sh: Int) = ((((a shr sh) and 0xFF) * t + ((b shr sh) and 0xFF) * (1 - t)).toInt())
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }
    /** A camera-body theme. Light ones give a lighter [shootAcc] for the always-dark shoot screen. */
    private fun body(
        id: String, name: String, dark: Boolean, app: Long, card: Long, c2: Long, line: Long, ink: Long, dim: Long,
        accent: Long, onAccent: Long, rControl: Float, rCard: Float, plate: Long, plateInk: Long, shutter: Long,
        fonts: String, stroke: Int, from: String, shootAcc: Long = accent, shootOn: Long = onAccent,
        texture: String? = null, hump: Int = 0, stripe: Long = 0, mark: String? = null, shutterMark: String? = null,
    ) = ThemeTokens(id, name, dark, c(app), c(card), c(c2), mid(c(c2), c(ink), 0.9f), c(ink), c(dim), mute(c(dim), c(app)),
        // 1.5.128: on chrome-and-leatherette bodies the edges of boxes and cards are dull satin chrome, like the bezels.
        if (dark && plate != 0L) mid(c(plate), c(app), 0.40f) else c(line),
        c(accent), c(onAccent), c(shootAcc), c(shootOn), rControl, rCard, if (plate == 0L) 0 else c(plate), if (plate == 0L) 0 else c(plateInk),
        c(shutter), fonts, stroke, "body", from, texture, hump, if (stripe == 0L) 0 else c(stripe), mark, shutterMark)

    // 1.5.129 (Tom picked round 4, 19 Dec): ten iconic bodies; accents from each camera's own markings.
    val M6 = body("m6", "Leica M6", true, 0xFF151515, 0xFF1C1C1D, 0xFF262627, 0, 0xFFEDECE8, 0xFFA3A29D,
        0xFFD7262E, 0xFFFFFFFF, 3f, 4f, 0xFFD2D3CF, 0xFF161616, CHROME_FILL, "m6", 15,
        "Leica M6: silver chrome over vulcanite; the red dot.", texture = "vulcanite", mark = "dot", shutterMark = "socket")
    val PEN_F = body("penf", "Olympus Pen F", true, 0xFF161616, 0xFF1C1C1D, 0xFF262627, 0, 0xFFEDECE8, 0xFFA3A29D,
        0xFFC9CCCF, 0xFF141414, 4f, 4f, 0xFFD5D6D3, 0xFF161616, CHROME_FILL, "penf", 15,
        "Olympus Pen F: flat chrome top over black, half frame; the gothic F. The camera has no colour: the accent is its chrome.",
        texture = "fine", mark = "F", shutterMark = "knurl")
    val FM2 = body("fm2", "Nikon FM2", true, 0xFF141414, 0xFF1C1C1D, 0xFF262627, 0, 0xFFEDECE8, 0xFFA3A29D,
        0xFFE8731F, 0xFF1C0C02, 2f, 2f, 0xFFCBCCC8, 0xFF141414, CHROME_FILL, "fm2", 175,
        "Nikon FM2: chrome prism over pebbled black; the orange smallest aperture of AI-S Nikkors.", texture = "pebble", hump = 92)
    val AE1P = body("ae1p", "Canon AE-1 Program", true, 0xFF151515, 0xFF1C1C1D, 0xFF262627, 0, 0xFFEDECE8, 0xFFA3A29D,
        0xFF2FA05A, 0xFF04170A, 3f, 3f, 0xFFCDCECA, 0xFF141414, CHROME_FILL, "ae1", 175,
        "Canon AE-1 Program: chrome and black; the green A of FD lenses.", texture = "grain", hump = 104)
    val T2 = body("t2", "Contax T2", false, 0xFFCFC5AE, 0xFFF4F0E6, 0xFFE9E3D5, 0xFFB9AE95, 0xFF221F1A, 0xFF4F493D,
        0xFF2F55B5, 0xFFFFFFFF, 8f, 10f, 0xFFE6DFCF, 0xFF2A261E, 0xFF2F55B5, "t2", 15,
        "Contax T2: champagne titanium; the sapphire shutter release.", 0xFF7D97E0, 0xFF0B1430, texture = "titanium", shutterMark = "gem")
    val ZORKI = body("zorki4", "Zorki 4", true, 0xFF17140F, 0xFF1D1B17, 0xFF27241F, 0, 0xFFECE7DC, 0xFFA9A397,
        0xFFC0392B, 0xFFFFFFFF, 3f, 3f, 0xFFCCC7BC, 0xFF17130E, CHROME_FILL, "zorki", 15,
        "Zorki 4: Soviet chrome and coarse black leatherette; the red П of a coated lens.", texture = "coarse", mark = "zorki")
    val HASSELBLAD = body("hb500", "Hasselblad 500C/M", true, 0xFF131313, 0xFF1C1C1D, 0xFF262627, 0, 0xFFEDECE8, 0xFFA3A29D,
        0xFFD8343F, 0xFFFFFFFF, 0f, 0f, 0xFFD0D1CD, 0xFF141414, CHROME_FILL, "hb", 15,
        "Hasselblad 500C/M: satin chrome and black leatherette, all square; the red T* of its Zeiss lenses.", texture = "fine")
    val OM1 = body("om1", "Olympus OM-1", true, 0xFF141416, 0xFF1C1C1E, 0xFF262628, 0, 0xFFECEBE7, 0xFFA5A6A9,
        0xFF5BAF74, 0xFF05170A, 3f, 3f, 0xFFCDCECB, 0xFF141414, CHROME_FILL, "om1", 15,
        "Olympus OM-1: small chrome prism over black; Zuiko green (focal length).", texture = "pebble-s", hump = 64)
    val F3 = body("f3", "Nikon F3", true, 0xFF0F0F10, 0xFF19191B, 0xFF232326, 0xFF3A3A3E, 0xFFEDEDEB, 0xFFA2A3A6,
        0xFFE1261C, 0xFFFFFFFF, 2f, 2f, 0, 0, BLACK_FILL, "f3", 175,
        "Nikon F3: all black, no chrome; Giugiaro's thin red stripe.", texture = "matte", stripe = 0xFFE1261C, shutterMark = "stripe")
    val SX70 = body("sx70", "Polaroid SX-70", false, 0xFFC8A585, 0xFFE2E2DE, 0xFFD8D8D4, 0xFF8E8F8A, 0xFF1C1A18, 0xFF45413B,
        0xFFC23126, 0xFFFFFFFF, 5f, 6f, 0xFFE8E8E4, 0xFF1C1A18, 0xFFD2382B, "sx70", 175,
        "Polaroid SX-70: brushed chrome on tan leather; the red shutter button.", 0xFFE0483C, 0xFFFFFFFF, texture = "tan")

    // ---- 1.5.130 (Tom): each camera in the finishes it really came in. The base above is the chrome one (or the only one). ----
    private const val BLACK_PLATE = 0xFF34353A
    /** Black chrome or black paint: dark plate, white engraving, black shutter. */
    private fun black(t: ThemeTokens, suffix: String, finish: String, from: String, plate: Long = BLACK_PLATE, ink: Long = 0xFFE4E4E0, wear: Long = 0,
                      metal: String = "paint") = t.copy(
        id = t.id + suffix, finish = finish, from = from, plate = c(plate), plateInk = c(ink), line = mid(c(plate), t.app, 0.40f),
        shutterFill = c(BLACK_FILL), wear = if (wear == 0L) 0 else c(wear), metal = metal)
    private fun fin(t: ThemeTokens, finish: String) = t.copy(finish = finish)

    // Leica M6: black chrome is the default (Tom: "the M6 is all black"); black paint worn to brass; silver chrome.
    val M6_BLACK = black(M6, "", "Black chrome", "Leica M6: black chrome over vulcanite, white engraving; the red dot.", metal = "satin")
    val M6_BRASS = black(M6, "-brass", "Black paint, worn", "Leica M6 in black paint, worn through to the brass at the edges; the red dot.", 0xFF1E1E20, 0xFFE4E4E0, 0xFFC9A25A)
    val M6_CHROME = M6.copy(id = "m6-chrome", finish = "Silver chrome")
    val PEN_F_BLACK = black(PEN_F, "-black", "Black paint", "Olympus Pen F in black: black top over black, half frame; the gothic F.")
    val FM2_BLACK = black(FM2, "-black", "Black paint", "Nikon FM2 in black; the orange smallest aperture of AI-S Nikkors.")
    val AE1P_BLACK = black(AE1P, "-black", "Black paint", "Canon AE-1 Program in black; the green A of FD lenses.")
    val T2_BLACK = T2.copy(id = "t2-black", finish = "Black titanium", metal = "blasted", dark = true, app = c(0xFF161616), card = c(0xFF1E1E1F), c2 = c(0xFF28282A),
        c3 = mid(c(0xFF28282A), c(0xFFEDECE8), 0.9f), ink = c(0xFFEDECE8), dim = c(0xFFA3A29D), mute = mute(c(0xFFA3A29D), c(0xFF161616)),
        line = mid(c(0xFF3A3A3C), c(0xFF161616), 0.6f), accent = c(0xFF7D97E0), onAccent = c(0xFF0B1430),
        plate = c(0xFF3A3A3C), plateInk = c(0xFFE4E4E0), shutterFill = c(0xFF2F55B5),
        from = "Contax T2 in black titanium; the sapphire shutter release.")
    val HASSELBLAD_BLACK = black(HASSELBLAD, "-black", "Black", "Hasselblad 500C/M in black, all square; the red T* of its Zeiss lenses.", metal = "satin")
    val OM1_BLACK = black(OM1, "-black", "Black paint", "Olympus OM-1 in black; Zuiko green (focal length).")
    val F3_T = F3.copy(id = "f3-titanium", finish = "Titanium (F3/T)", metal = "blasted", plate = c(0xFFD9CFB8), plateInk = c(0xFF2A261E), stripe = 0,
        line = mid(c(0xFFD9CFB8), c(0xFF0F0F10), 0.40f), from = "Nikon F3/T: champagne titanium over black; Giugiaro's thin red stripe.")
    val SX70_BLACK = SX70.copy(id = "sx70-black", finish = "Chrome and black", metal = "brushed", dark = true, app = c(0xFF141414), card = c(0xFF1E1E1F), c2 = c(0xFF28282A),
        c3 = mid(c(0xFF28282A), c(0xFFEDECE8), 0.9f), ink = c(0xFFEDECE8), dim = c(0xFFA3A29D), mute = mute(c(0xFFA3A29D), c(0xFF141414)),
        line = mid(c(0xFFE8E8E4), c(0xFF141414), 0.40f), accent = c(0xFFE0483C), onAccent = c(0xFFFFFFFF), texture = "pebble",
        from = "Polaroid SX-70 Alpha 1: brushed chrome on black leather; the red shutter button.")

    /** The dark drawing of each metal finish (chrome plate on black leather): its shoot screen, and the Zorki's Dark. */
    private val DARK_TWIN = HashMap<String, ThemeTokens>()
    /** Accent on light pages: the camera's colour, deep enough to read on metal (Pen F: graphite, it has no colour). */
    private val LIGHT_ACCENT = mapOf("m6" to 0xFFC21F27, "penf" to 0xFF3A3D42, "fm2" to 0xFFB54F0B, "ae1p" to 0xFF1C7540,
        "zorki4" to 0xFFA93224, "hb500" to 0xFFB82733, "om1" to 0xFF2B7546, "f3" to 0xFFC81E15, "t2" to 0xFF2F55B5, "sx70" to 0xFFC23126)

    /**
     * 1.5.163 (Tom: "the black version could be the dark theme, while the aluminium/steel or titanium version could be the
     * light theme. Then all the interface has to follow"): a chrome or titanium body as a light palette. The page is the
     * metal itself (satin chrome, or champagne titanium), the header plate is the body's black covering, the text is the
     * black of its engraving. [d] is the same body drawn dark (chrome plate on black leather), kept for the shoot screen.
     */
    private fun metal(d: ThemeTokens, finish: String, page: String, from: String = d.from): ThemeTokens {
        val ti = page == "titanium"; val warm = d.family == "zorki4"
        val app = c(when { ti -> 0xFFCFC5AD; warm -> 0xFFC7C2B6; else -> 0xFFC9C9C5 })
        val card = c(when { ti -> 0xFFF2EDE2; warm -> 0xFFEEEAE2; else -> 0xFFEDEDEA })
        val c2 = c(when { ti -> 0xFFE6DFD0; warm -> 0xFFE2DDD2; else -> 0xFFE0E0DC })
        val ink = c(0xFF151515); val dim = c(0xFF46484C)
        val acc = c(LIGHT_ACCENT[d.family] ?: 0xFFC21F27)
        return d.copy(finish = finish, from = from, dark = false, app = app, card = card, c2 = c2, c3 = mid(c2, ink, 0.86f), ink = ink, dim = dim,
            mute = mute(dim, app), line = c(when { ti -> 0xFFA59B84; warm -> 0xFFA19B8E; else -> 0xFFA2A29E }),
            accent = acc, onAccent = onColor(acc), shootAccent = d.accent, shootOnAccent = d.onAccent,
            plate = c(if (d.family == "f3") 0xFF141415 else 0xFF1E1E1F), plateInk = c(0xFFE4E4E0), metal = "leather",
            cover = d.texture ?: "matte", texture = page, wear = 0, stripe = 0).also { DARK_TWIN[d.id] = d }
    }

    /**
     * The finishes, one per real body colour. 1.5.163: black bodies are the dark palettes, chrome / titanium / tan ones
     * the light palettes; Dark / Light / Auto picks between a camera's finishes (Themes.resolve).
     */
    val BODIES = listOf(M6_BLACK, M6_BRASS, metal(M6_CHROME, "Silver chrome", "chrome"),
        metal(fin(PEN_F, "Chrome"), "Chrome", "chrome"), PEN_F_BLACK,
        metal(fin(FM2, "Chrome"), "Chrome", "chrome"), FM2_BLACK,
        metal(fin(AE1P, "Chrome"), "Chrome", "chrome"), AE1P_BLACK,
        fin(T2, "Titanium").copy(metal = "blasted"), T2_BLACK,
        metal(fin(ZORKI, "Chrome"), "Chrome", "chrome"),
        metal(fin(HASSELBLAD, "Chrome"), "Chrome", "chrome"), HASSELBLAD_BLACK,
        metal(fin(OM1, "Chrome"), "Chrome", "chrome"), OM1_BLACK,
        fin(F3, "Black paint"), metal(F3_T, "Titanium (F3/T)", "titanium"),
        fin(SX70, "Chrome and tan").copy(metal = "brushed"), SX70_BLACK)

    /** [b]'s palette in light ([dark] false) or dark, for a camera with no real finish on that side. */
    fun variant(b: ThemeTokens, dark: Boolean): ThemeTokens {
        if (b.dark == dark) return b.copy(base = b.id)
        DARK_TWIN[b.id]?.takeIf { dark }?.let { return it.copy(id = b.id + "-dark", base = b.id, finish = b.finish) }
        if (!dark) {
            val app = c(0xFFE3E3DF); val card = c(0xFFF6F6F3); val c2 = c(0xFFECECE8); val ink = c(0xFF171716); val dim = c(0xFF53555A)
            val acc = c(LIGHT_ACCENT[b.family] ?: 0xFFC21F27)
            return b.copy(id = b.id + "-light", dark = false, base = b.id, app = app, card = card, c2 = c2, c3 = mid(c2, ink, 0.86f),
                ink = ink, dim = dim, mute = mute(dim, app), line = c(0xFFC8C8C3),
                accent = acc, onAccent = onColor(acc), shootAccent = b.accent, shootOnAccent = b.onAccent)
        }
        // Dark palettes of the light finishes: Contax T2 titanium (titanium plate over charcoal), SX-70 tan (dark tan leather).
        val tan = b.family == "sx70"
        val app = c(if (tan) 0xFF1D1712 else 0xFF161616); val card = c(if (tan) 0xFF261F19 else 0xFF1E1E1F)
        val c2 = c(if (tan) 0xFF302821 else 0xFF28282A); val ink = c(if (tan) 0xFFEFE9E1 else 0xFFEDECE8); val dim = c(if (tan) 0xFFB0A597 else 0xFFA3A29D)
        return b.copy(id = b.id + "-dark", dark = true, base = b.id, app = app, card = card, c2 = c2, c3 = mid(c2, ink, 0.9f),
            ink = ink, dim = dim, mute = mute(dim, app), line = mid(b.plate, app, 0.40f),
            accent = b.shootAccent, onAccent = b.shootOnAccent)
    }

    /** The palette a finish shows in a mode: the finish itself, the camera's finish on that side, or (Zorki: chrome only) a drawing of it. */
    fun side(f: ThemeTokens, dark: Boolean): ThemeTokens =
        if (f.dark == dark) f else BODIES.firstOrNull { it.family == f.family && it.dark == dark } ?: variant(f, dark)

    /** Every palette that can show: the real finishes, and the drawn side of cameras that came in one colour. */
    val ALL = BODIES + BODIES.distinctBy { it.family }.flatMap { f -> listOf(true, false).filter { d -> BODIES.none { it.family == f.family && it.dark == d } }.map { variant(f, it) } }
    val DARK = ALL.filter { it.dark }
    val LIGHT = ALL.filter { !it.dark }

    /** 1.5.131 (Tom): a small outline of the camera's body beside its name; null for anything else. */
    fun bodyIcon(family: String): Int? = when (family) {
        "m6" -> R.drawable.ic_cam_m6; "penf" -> R.drawable.ic_cam_penf; "fm2" -> R.drawable.ic_cam_fm2; "ae1p" -> R.drawable.ic_cam_ae1p
        "t2" -> R.drawable.ic_cam_t2; "zorki4" -> R.drawable.ic_cam_zorki; "hb500" -> R.drawable.ic_cam_hb; "om1" -> R.drawable.ic_cam_om1
        "f3" -> R.drawable.ic_cam_f3; "sx70" -> R.drawable.ic_cam_sx70; else -> null
    }

    /** 1.5.129: bodies dropped from the first fifteen open as the nearest one kept; 1.5.161: Chart and Fixer too. */
    private val RETIRED = mapOf("fx3" to "ae1p", "trip35" to "om1", "p67" to "f3", "rollei" to "hb500", "holga" to "f3",
        "darkroom" to "m6", "leatherette" to "m6", "chart" to "m6", "fixer" to "m6")
    /** The finish (a [BODIES] entry) named by [id]: a finish id, one of its palettes' ids, or a retired id. */
    fun finish(id: String?): ThemeTokens? {
        val k = RETIRED[id] ?: id ?: return null
        return BODIES.firstOrNull { it.id == k } ?: ALL.firstOrNull { it.id == k }?.let { v -> BODIES.firstOrNull { it.id == v.base } }
            ?: BODIES.firstOrNull { it.id == k.removeSuffix("-light").removeSuffix("-dark") }   // 1.5.162's generated palettes
    }
    fun byId(id: String?) = (RETIRED[id] ?: id).let { k -> ALL.firstOrNull { it.id == k } ?: finish(k)?.let { f -> variant(f, f.dark) } }
    /** Preference keys: the chosen finish, and Dark / Light / Auto ("system"). */
    const val THEME_PREF = "theme"
    const val MODE_PREF = "themeMode"

    /**
     * The palette for a finish and mode. [mode] = "dark", "light" or "system" (Auto: the phone's dark mode, [systemDark]).
     * 1.5.161: before, Settings kept a dark pick and a light pick ([oldDark], [oldLight]); they are read when no finish is saved.
     */
    fun resolve(mode: String, finishId: String?, systemDark: Boolean, oldDark: String? = null, oldLight: String? = null): ThemeTokens {
        val dark = when (mode) { "light" -> false; "system" -> systemDark; else -> true }
        val f = finish(finishId) ?: finish(if (mode == "light") oldLight else oldDark)?.takeIf { RETIRED[if (mode == "light") oldLight else oldDark] == null }
            ?: finish(oldDark) ?: M6_BLACK
        return side(f, dark)
    }

    /** The always-dark palette of the shoot screen, carrying the theme's accent. */
    fun shoot(t: ThemeTokens): ThemeTokens {
        // 1.5.163: a metal body's shoot screen is that body drawn dark: chrome top plate over its black covering.
        DARK_TWIN[t.id]?.let { d -> return d.copy(id = t.id + "-shoot", accent = t.shootAccent, onAccent = t.shootOnAccent) }
        // 1.5.161: other light palettes take their finish's dark palette (same body, plate, type and covering).
        val n = if (t.dark) t else variant(finish(t.id) ?: M6_BLACK, true)
        return t.copy(id = t.id + "-shoot", dark = true, app = n.app, card = n.card, c2 = n.c2, c3 = n.c3, ink = n.ink, dim = n.dim,
            mute = n.mute, line = n.line, accent = t.shootAccent, onAccent = t.shootOnAccent)
    }

    // ---- current palette, read by Ui's colour getters ----
    @Volatile var current: ThemeTokens = M6_BLACK
        private set

    fun set(t: ThemeTokens) { current = t }

    fun selected(context: Context): ThemeTokens {
        val p = context.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
        val night = (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        return resolve(p.getString(MODE_PREF, "dark") ?: "dark", p.getString(THEME_PREF, null), night, p.getString("darkTheme", null), p.getString("lightTheme", null))
    }

    /**
     * 1.5.3: Tom wanted to pick the accent colour. A preset has a tone for dark themes (and the shoot screen) and a
     * deeper one for light themes; "theme" keeps the theme's own.
     */
    class Accent(val id: String, val name: String, val dark: Int, val light: Int)
    val ACCENTS = listOf(
        Accent("theme", "Theme's own", 0, 0),
        Accent("red", "Safelight red", c(0xFFC4402F), c(0xFFB8361F)),
        Accent("brass", "Brass", c(0xFFD9A043), c(0xFF9A6A12)),
        Accent("orange", "Orange", c(0xFFE07A3A), c(0xFFD9470F)),
        Accent("green", "Green", c(0xFF7FB069), c(0xFF3D7A35)),
        Accent("teal", "Teal", c(0xFF4FB3A6), c(0xFF1C756B)),
        Accent("blue", "Blue", c(0xFF6A9FE0), c(0xFF2C67B0)),
        Accent("violet", "Violet", c(0xFFA98BE3), c(0xFF6A49B5)),
        Accent("paper", "Paper", c(0xFFE6E0D6), c(0xFF2A2A28)),
    )
    const val ACCENT_PREF = "accentColor"

    /** Dark text on a light accent, white on a dark one. */
    fun onColor(accent: Int): Int {
        fun ch(sh: Int) = ((accent shr sh) and 0xFF) / 255f
        val y = 0.2126f * ch(16) + 0.7152f * ch(8) + 0.0722f * ch(0)
        return if (y > 0.42f) c(0xFF14100C) else c(0xFFFFFFFF)
    }

    /** [t] with the accent preset [id] (shoot accent from the preset's dark tone). */
    fun withAccent(t: ThemeTokens, id: String?): ThemeTokens {
        val a = ACCENTS.firstOrNull { it.id == id && it.id != "theme" } ?: return t
        val main = if (t.dark) a.dark else a.light
        return t.copy(accent = main, onAccent = onColor(main), shootAccent = a.dark, shootOnAccent = onColor(a.dark))
    }

    /** Call at the start of onCreate (before building views). [shoot] = the camera screen. */
    fun apply(a: Activity, shoot: Boolean = false) {
        val p = a.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
        GlobalLook.init(a)
        val t = withAccent(selected(a), p.getString(ACCENT_PREF, "theme"))
        Fonts.choose(p.getString(Fonts.PREF, "theme"), t.fonts)
        when (Fonts.chosen) {
            "system" -> a.setTheme(R.style.Safelight_System)
            "condensed" -> a.setTheme(R.style.Safelight_Condensed)
            "serif" -> a.setTheme(R.style.Safelight_Serif)
            "mono" -> a.setTheme(R.style.Safelight_Mono)
            else -> Fonts.SETS[Fonts.chosen]?.let { a.setTheme(it.style) }
        }
        // 1.5.127: the theme's icon line weight (drawables read ?attr/iconStroke).
        a.theme.applyStyle(when (t.iconStroke) {
            125 -> R.style.IconStroke_Thin; 175 -> R.style.IconStroke_Medium; 20 -> R.style.IconStroke_Bold; else -> R.style.IconStroke_Regular
        }, true)
        set(if (shoot) shoot(t) else t)
        Ui.loadFonts(a)
        a.window.decorView.background = Ui.leather(a) ?: android.graphics.drawable.ColorDrawable(current.app)
        // 1.2.9: content kept clear of the navigation buttons, and the Italian translation.
        SystemBars.apply(a)
        Tr.attach(a)
        // 1.5.163: platform widgets (text fields, check boxes, progress bars, links) in the accent, not android's fixed red.
        a.window.decorView.viewTreeObserver.addOnGlobalLayoutListener { Ui.accentize(a.window.decorView) }
    }
}

/**
 * IBM Plex, bundled in res/font (SIL OFL). 1.5.3: Settings › Appearance › Typeface swaps the text face (Tom); values
 * (EV, shutter, ISO) stay in Plex Mono so numbers keep their columns.
 */
object Fonts {
    var sans: Typeface = Typeface.SANS_SERIF; private set
    var sansMedium: Typeface = Typeface.SANS_SERIF; private set
    var sansSemi: Typeface = Typeface.DEFAULT_BOLD; private set
    var mono: Typeface = Typeface.MONOSPACE; private set
    var monoMedium: Typeface = Typeface.MONOSPACE; private set
    private var loaded: String? = null
    private var wanted = "plex"

    const val PREF = "typeface"
    /** id to name, in the order shown. 1.5.127: "theme" (the default) = the theme's own type, Plex for the first four. */
    val CHOICES = listOf("theme" to "Theme's own", "plex" to "Plex Sans", "system" to "Phone's own", "condensed" to "Condensed", "serif" to "Serif", "mono" to "Plex Mono")

    /** 1.5.127: a camera theme's type: text regular / medium, and the face for titles. Google Fonts, SIL OFL. */
    class FontSet(val regular: Int, val medium: Int, val title: Int, val style: Int)
    val SETS = mapOf(
        "m6" to FontSet(R.font.barlow_regular, R.font.barlow_medium, R.font.barlow_sc_semibold, R.style.Safelight_T_m6),
        "fm2" to FontSet(R.font.plex_sans_regular, R.font.plex_sans_medium, R.font.plex_cond_semibold, R.style.Safelight_T_fm2),
        "zorki" to FontSet(R.font.ptsans_regular, R.font.ptsans_bold, R.font.ptsans_narrow_bold, R.style.Safelight_T_zorki),
        "fx3" to FontSet(R.font.archivo_regular, R.font.archivo_medium, R.font.archivo_semibold, R.style.Safelight_T_fx3),
        "t2" to FontSet(R.font.manrope_regular, R.font.manrope_medium, R.font.manrope_semibold, R.style.Safelight_T_t2),
        "penf" to FontSet(R.font.figtree_regular, R.font.figtree_medium, R.font.cormorant_bold, R.style.Safelight_T_penf),
        "om1" to FontSet(R.font.redhat_text_regular, R.font.redhat_text_medium, R.font.redhat_display_semibold, R.style.Safelight_T_om1),
        "hb" to FontSet(R.font.jost_regular, R.font.jost_medium, R.font.jost_semibold, R.style.Safelight_T_hb),
        "ae1" to FontSet(R.font.chakra_regular, R.font.chakra_medium, R.font.chakra_semibold, R.style.Safelight_T_ae1),
        "f3" to FontSet(R.font.titillium_regular, R.font.titillium_semibold, R.font.titillium_bold, R.style.Safelight_T_f3),
        "sx70" to FontSet(R.font.albert_regular, R.font.albert_medium, R.font.albert_semibold, R.style.Safelight_T_sx70),
        "trip" to FontSet(R.font.lexend_regular, R.font.lexend_medium, R.font.lexend_semibold, R.style.Safelight_T_trip),
        "p67" to FontSet(R.font.archivo_regular, R.font.archivo_medium, R.font.archivo_narrow_semibold, R.style.Safelight_T_p67),
        "rollei" to FontSet(R.font.sourcesans_regular, R.font.sourcesans_medium, R.font.caslon_bold, R.style.Safelight_T_rollei),
        "holga" to FontSet(R.font.nunito_regular, R.font.nunito_semibold, R.font.nunito_bold, R.style.Safelight_T_holga),
    )

    /** [id] = the Typeface setting; [themeFonts] = the active theme's set, used when it is "theme". */
    fun choose(id: String?, themeFonts: String? = null) {
        val pick = CHOICES.firstOrNull { it.first == id }?.first ?: "theme"
        wanted = if (pick == "theme") (themeFonts?.takeIf { it in SETS } ?: "plex") else pick
    }
    val chosen get() = wanted

    fun load(c: Context) {
        if (loaded == wanted) return
        fun f(id: Int, fallback: Typeface) = try { ResourcesCompat.getFont(c, id) ?: fallback } catch (e: Exception) { fallback }
        mono = f(R.font.plex_mono_regular, Typeface.MONOSPACE)
        monoMedium = f(R.font.plex_mono_medium, mono)
        fun sys(family: String, style: Int) = Typeface.create(family, style)
        when (wanted) {
            "system" -> { sans = sys("sans-serif", Typeface.NORMAL); sansMedium = sys("sans-serif-medium", Typeface.NORMAL); sansSemi = sys("sans-serif", Typeface.BOLD) }
            "condensed" -> { sans = sys("sans-serif-condensed", Typeface.NORMAL); sansMedium = sys("sans-serif-condensed-medium", Typeface.NORMAL); sansSemi = sys("sans-serif-condensed", Typeface.BOLD) }
            "serif" -> { sans = sys("serif", Typeface.NORMAL); sansMedium = sys("serif", Typeface.NORMAL); sansSemi = sys("serif", Typeface.BOLD) }
            "mono" -> { sans = mono; sansMedium = monoMedium; sansSemi = f(R.font.plex_mono_semibold, monoMedium) }
            in SETS -> SETS.getValue(wanted).let { fs ->
                sans = f(fs.regular, Typeface.SANS_SERIF); sansMedium = f(fs.medium, sans); sansSemi = f(fs.title, Typeface.DEFAULT_BOLD)
            }
            else -> {
                sans = f(R.font.plex_sans_regular, Typeface.SANS_SERIF)
                sansMedium = f(R.font.plex_sans_medium, sans)
                sansSemi = f(R.font.plex_sans_semibold, Typeface.DEFAULT_BOLD)
            }
        }
        loaded = wanted
    }

}
