package dev.spektracam

import kotlin.math.roundToInt

/**
 * 1.5.82: what the makers publish about each stock's image structure, and how it sets the stock's grain and sharpness.
 * Every value has its source (docs/stock-physics-1.5.82.md has the full table and links).
 *
 * - [rms]: diffuse RMS granularity × 1000 at density 1.0, 48 µm aperture (the industry measure). Where Kodak publishes
 *   only a Print Grain Index (PGI) it is converted: PGI = 80·log10(σ) + b (Kodak's own definition, US5629769, E-58), so
 *   σ = σ_ref·10^((PGI − PGI_ref)/80), anchored on Portra 400 = Fuji Pro 400H (RMS 4). Vision3 values are read off
 *   Kodak's green-layer curves at mid-grey and scaled ×0.62 onto the stills scale (Vision3 50D = Ektar: both "world's
 *   finest grain", same technology).
 * - [mtfB], [mtfG], [mtfR]: frequency (cycles/mm) where each layer's MTF falls to 50 %, read off the makers' curves.
 *   A Gaussian blur of σ = 0.1874 / f50 mm has the same 50 % point. Stocks without a curve get the typical values of
 *   their kind ([typical] = true).
 * - [printSlope]: output brightness per unit of real density at mid-grey through the stock's own print or scan (measured
 *   from our LUTs; StockPhysics182Test checks it). Grain seen in the picture = density grain × this slope.
 */
data class StockPhysics(
    val rms: Float,
    val rmsSource: String,
    val mtfB: Float,
    val mtfG: Float,
    val mtfR: Float,
    val mtfSource: String,
    val printSlope: Float,
    val typical: Boolean = false,
    /**
     * 1.5.102: density grain of the red- and blue-sensitive layers relative to the green one, from the makers'
     * granularity curves (traced in Alchemy Color's analog-medium-creator, CC BY-SA 4.0). Colour negatives: blue ≈ 2×,
     * red ≈ 0.85× the green. One layer (black and white): 1, 1.
     */
    val grainR: Float = NEG_GR,
    val grainB: Float = NEG_GB,
    val grainSource: String = NEG_GRAIN,
) {
    /** Grain the stock shows in the picture (RMS × print slope). */
    val seenGrain get() = rms * printSlope

    /** The look's default Grain amount (0–100): [seenGrain] × [GRAIN_PER_SEEN]. */
    val defaultGrain get() = (seenGrain * GRAIN_PER_SEEN).roundToInt()

    /**
     * 1.5.102: grain weight of each layer (R, G, B), scaled so that a luminance mix (Rec.709) of the three stays 1: the
     * overall grain the Grain slider sets doesn't change, only how it is shared between the layers.
     */
    val layerGrain: FloatArray get() {
        val n = 0.2126f * grainR + 0.7152f + 0.0722f * grainB
        return floatArrayOf(grainR / n, 1f / n, grainB / n)
    }

    /** Total blur σ (µm) of the top, middle and bottom layer (blue, green, red in normal order). */
    val blurUm get() = floatArrayOf(UM_PER_INV_F50 / mtfB, UM_PER_INV_F50 / mtfG, UM_PER_INV_F50 / mtfR)

    companion object {
        /** σ (µm) of a Gaussian whose MTF is 50 % at 1 cycle/mm: √(ln 2 / 2) / π mm. */
        const val UM_PER_INV_F50 = 187.4f
        /**
         * Grain amount per unit of [seenGrain]. One number for every stock: fitted (least squares) so the overall amount
         * stays where 1.3.13–1.5.81 set it against Tom's scans; only the relation between stocks changed.
         */
        const val GRAIN_PER_SEEN = 2.62f

        private const val PGI = "Kodak PGI → RMS (×10^(ΔPGI/80), Portra 400 = 4)"
        private const val V3 = "read off Kodak's green granularity curve at mid-grey, ×0.62 onto the stills scale"
        // Typical layer sharpness of the kinds, from the curves that were read (C-41: Portra 160/400/800, Ektar; slides: E100).
        private const val NEG_B = 67f; private const val NEG_G = 57f; private const val NEG_R = 37f
        private const val TYP = "no maker's curve: typical of colour negatives (Portra/Ektar curves)"
        // 1.5.102: Alchemy Color's analog-medium-creator traces of the makers' MTF charts (checked: within ~10 % of our own
        // reads of Portra 160/400 and E100). Fuji prints one curve: taken as green, blue/red spread as the colour-negative
        // typical (×1.175, ×0.65) or, for slides, as E100 (×1.2, ×0.75).
        private const val AMC = "analog-medium-creator trace of"
        // Layer grain (red / green, blue / green): median of the colour-negative granularity curves (Kodak and Fuji
        // stills, Vision3); Vision3 50D, 250D and 200T and Ektachrome 100D have their own sheet curves.
        const val NEG_GR = 0.85f
        const val NEG_GB = 2f
        private const val NEG_GRAIN = "colour-negative median of the makers' layer granularity curves (blue ≈2×, red ≈0.85× green)"
        private const val SLIDE_GRAIN = "Kodak Ektachrome 100D 5285 layer granularity curves (sheet)"

        val ALL: Map<String, StockPhysics> = mapOf(
            "portra160" to StockPhysics(3.09f, "$PGI; PGI 28 (Kodak E-4051)", 57f, 68f, 37f, "Kodak E-4051", 1.574f),
            "portra400" to StockPhysics(4f, "PGI 37 (Kodak E-4050); anchor = Fuji Pro 400H RMS 4", 80f, 62f, 40f, "Kodak E-4050", 1.635f),
            "portra800" to StockPhysics(5.49f, "$PGI; PGI 48 (Kodak E-4040)", 75f, 48f, 32f, "Kodak E-4040", 1.585f),
            "portra800p1" to StockPhysics(6.55f, "Portra 800 × 1.19 (negative contrast of spektrafilm's push-1 profile)", 75f, 48f, 32f, "Kodak E-4040", 1.573f),
            "portra800p2" to StockPhysics(7.35f, "Portra 800 × 1.34 (negative contrast of spektrafilm's push-2 profile)", 75f, 48f, 32f, "Kodak E-4040", 1.596f),
            "ektar100" to StockPhysics(2.8f, "$PGI; PGI under 25 (Kodak E-4046)", 57f, 50f, 33f, "Kodak E-4046", 1.609f),
            "gold200" to StockPhysics(4.89f, "$PGI; PGI 44 (Kodak E-7022)", NEG_B, NEG_G, NEG_R, "$TYP (Kodak E-7022 prints none)", 1.674f, true),
            "ultramax400" to StockPhysics(5.19f, "$PGI; PGI 46 (Kodak E-7023)", NEG_B, NEG_G, NEG_R, "$TYP (Kodak E-7023 prints none)", 1.684f, true),
            "c200" to StockPhysics(4f, "RMS 4: Fuji Superia 200 (Fujifilm Professional Data Guide); C200 is its consumer twin", 67f, 57f, 37f, "$AMC Fujifilm C200 data sheet (one curve, 57 = green)", 1.635f),
            "pro400h" to StockPhysics(4f, "RMS 4 (Fujifilm Professional Data Guide)", 62f, 53f, 34f, "$AMC Fujifilm Pro 400H data sheet (one curve, 53 = green)", 1.764f),
            "xtra400" to StockPhysics(4f, "RMS 4 (Fujifilm Professional Data Guide)", 68f, 58f, 38f, "$AMC Fujifilm Superia X-TRA 400 data sheet (one curve, 58 = green)", 1.671f),
            "vision50d" to StockPhysics(2.8f, "4.5 $V3 (Kodak 5203 brochure)", NEG_B, NEG_G, NEG_R, "$TYP (the 5203 trace looks wrong: softer than 250D)", 1.611f, true, 0.93f, 1.85f, "Kodak 5203 layer granularity curves (sheet)"),
            "vision250d" to StockPhysics(4.67f, "7.5 $V3 (Kodak 5207 data)", 63f, 52f, 34f, "$AMC Kodak 5207 data", 1.615f, false, 0.89f, 1.8f, "Kodak 5207 layer granularity curves (sheet)"),
            "vision200t" to StockPhysics(3.73f, "6 $V3 (Kodak 5213 brochure)", 65f, 56f, 38f, "$AMC Kodak 5213 brochure", 1.654f, false, 0.87f, 2.45f, "Kodak 5213 layer granularity curves (sheet)"),
            "vision500t" to StockPhysics(5.29f, "8.5 $V3 (Kodak 5219 data)", NEG_B, NEG_G, NEG_R, "$TYP (the 5219 trace looks wrong: blue and red seem swapped)", 1.738f, true),
            "verita200d" to StockPhysics(3.98f, "6.4 $V3 (Kodak 5206 data)", 37f, 44f, 30f, "$AMC Kodak 5206 data", 1.565f),
            "provia100f" to StockPhysics(8f, "RMS 8 (Fujifilm Provia 100F data sheet)", 43f, 36f, 27f, "Fujifilm data sheet (one curve = green; B/R spread as E100)", 0.652f, false, 1.32f, 1.65f, SLIDE_GRAIN),
            "velvia100" to StockPhysics(8f, "RMS 8 (Fujifilm Velvia 100 data sheet)", 53f, 44f, 33f, "$AMC Fujifilm Velvia 100 data sheet (one curve, 44 = green)", 0.558f, false, 1.32f, 1.65f, SLIDE_GRAIN),
            "ektachrome100" to StockPhysics(8f, "RMS 8 (Kodak E-4000)", 48f, 40f, 30f, "Kodak E-4000", 0.656f, false, 1.32f, 1.65f, SLIDE_GRAIN),
            "kodachrome64" to StockPhysics(10f, "RMS 10 (Kodak E-55, via cacreeks.com film table)", 43f, 36f, 27f, "$AMC Kodak E-55 (one curve, 36 = green)", 0.587f, false, 1.32f, 1.65f, SLIDE_GRAIN),
            "doublex" to StockPhysics(14f, "RMS 14 (Kodak Double-X 5222 data)", 43f, 43f, 43f, "Kodak 5222 data (one layer)", 1.014f, false, 1f, 1f, "one layer"),
            "trix" to StockPhysics(8f, "≈8 at density 1.0, read off Kodak's 7266 reversal curve", 55f, 55f, 55f, "Kodak 7266 data (one layer)", 0.578f, false, 1f, 1f, "one layer"),
            // 1.5.189
            "pro160s" to StockPhysics(3f, "RMS 3 (Fujifilm Professional Data Guide)", 82f, 70f, 45f, "$AMC Fujifilm Pro 160S data sheet (one curve, 70 = green)", 1.562f),
            "superia1600" to StockPhysics(7f, "RMS 7 (Fujifilm Professional Data Guide)", 61f, 52f, 34f, "$AMC Fujifilm Superia 1600 data sheet (one curve, 52 = green)", 1.446f),
            "portra400vc" to StockPhysics(4.5f, "RMS 4.5 (Negs' grain table, from Kodak's PGI)", 68f, 44f, 27f, "$AMC Kodak E-190", 1.370f),
            "velvia50" to StockPhysics(9f, "RMS 9 (Fujifilm Velvia 50 data sheet)", 56f, 47f, 35f, "$AMC Fujifilm Velvia 50 data sheet (one curve, 47 = green)", 0.588f, false, 1.32f, 1.65f, SLIDE_GRAIN),
            "astia100f" to StockPhysics(7f, "RMS 7 (Fujifilm Astia 100F data sheet)", 44f, 37f, 28f, "$AMC Fujifilm Astia 100F data sheet (one curve, 37 = green)", 0.472f, false, 1.32f, 1.65f, SLIDE_GRAIN),
            "kodachrome25" to StockPhysics(9f, "RMS 9 (Kodak E-55)", 49f, 41f, 31f, "$AMC Kodak E-55 (one curve, 41 = green)", 0.482f, false, 1.32f, 1.65f, SLIDE_GRAIN),
            "trix400" to StockPhysics(17f, "RMS 17 (Kodak F-4017)", 53f, 53f, 53f, "$AMC Kodak F-4017 (one layer)", 0.975f, false, 1f, 1f, "one layer"),
            "hp5" to StockPhysics(16f, "RMS 16 (Negs' grain table; Ilford prints none)", 47f, 47f, 47f, "analog-medium-creator, borrowed curve (Ilford prints none)", 0.973f, true, 1f, 1f, "one layer"),
            "fp4" to StockPhysics(10f, "RMS 10 (Negs' grain table; Ilford prints none)", 41f, 41f, 41f, "analog-medium-creator, borrowed curve (Ilford prints none)", 0.97f, true, 1f, 1f, "one layer"),
            "delta3200" to StockPhysics(19f, "RMS 19 (Negs' grain table; Ilford prints none)", 51f, 51f, 51f, "analog-medium-creator, borrowed curve (Ilford prints none)", 0.988f, true, 1f, 1f, "one layer"),
            "tmax100" to StockPhysics(8f, "RMS 8 (Kodak F-4016)", 126f, 126f, 126f, "$AMC Kodak F-4016 (one layer)", 0.999f, false, 1f, 1f, "one layer"),
            "acros100" to StockPhysics(7f, "RMS 7 (Fujifilm Acros data sheet)", 80f, 80f, 80f, "analog-medium-creator, borrowed curve", 0.978f, true, 1f, 1f, "one layer"),
        )

        fun of(stock: String): StockPhysics? = ALL[stock]
    }
}
