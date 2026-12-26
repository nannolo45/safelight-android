package dev.spektracam

import kotlin.math.asin
import kotlin.math.pow
import kotlin.math.sin

/**
 * The adjustable look. Shared by the GPU preview and the CPU "development" of captures,
 * so both use exactly the same constants.
 *
 * Exposure stage (before the film): ev, warm, tint — applied to scene-linear light.
 * Film stage: the baked spektrafilm LUT.
 * Finish stage (app effects): halation (added to the light, approximating scatter),
 * contrast (pivoted curve on the print), saturation (around print luma), grain (on the print), strength (blend with the unprocessed image).
 */
data class Look(
    val ev: Float = 0f,        // stops
    val warm: Float = 0f,      // -1 … 1  (+ = warmer)
    val tint: Float = 0f,      // -1 … 1  (+ = magenta)
    val strength: Float = 1f,  // 0 … 1
    val grain: Float = 0.2f,   // 0 … 1
    val halation: Float = 0.2f,// 0 … 1
    val contrast: Float = 0f,  // -1 … 1
    val saturation: Float = 0f,// -1 … 1  (-1 = monochrome, +1 = double)
    /** 1.5.10: vibrance, −1 … 1: like saturation but weighted to muted colours (saturated ones barely move). */
    val vibrance: Float = 0f,
    val shadows: Float = 0f,   // -1 … 1  (+ = lift)
    val highlights: Float = 0f,// -1 … 1  (+ = brighten)
    /** Protect highlights: 0, 1 or 2 stops less light into the base, lifted back by a gamma. */
    val protect: Int = 0,
    /** Colour mix: saturation per hue at 0°, 30°, … 330° (red first), each −1 … 1. Empty = off. */
    val mix: List<Float> = emptyList(),
    /** Hue shift per hue (same 12 centres), each −1 … 1; ±1 rotates that colour by ±30°. Empty = off. */
    val mixHue: List<Float> = emptyList(),
    /** Toning after the colour mix: hue index 0..11 (colour-mix centres) and amount 0 … 1 for shadows and highlights; balance −5 … 5. */
    val toneShadowHue: Int = 0,
    val toneShadow: Float = 0f,
    val toneHighHue: Int = 0,
    val toneHigh: Float = 0f,
    val toneBalance: Float = 0f,
    /** Fade: black floor 0 … 1 (1 = [FADE_MAX] output floor). */
    val fade: Float = 0f,
    /** Vignette −1 … 1 (+ = darker corners). */
    val vignette: Float = 0f,
    /** Grain cell size multiplier (1 = fine). */
    val grainSize: Float = 1f,
    /** 1.5.88: the base stock's box speed ([Stock.iso]); the ISO grain fade starts at [filmIso]. */
    val filmBoxIso: Float = DEFAULT_FILM_ISO,
    /** 1.5.102: grain weight per layer (R, G, B) of the base stock ([StockPhysics.layerGrain]); 1, 1, 1 = even. */
    val grainLayerR: Float = 1f,
    val grainLayerG: Float = 1f,
    val grainLayerB: Float = 1f,
    /** Unsharp-mask amount (0 = off) and radius in full-resolution pixels. */
    val sharpen: Float = 0f,
    val sharpenRadius: Float = 1.5f,
    /** Noise-reduction strength for RAW development (1 = the 0.7.6 default, 0 = off). */
    val nr: Float = 1f,
    /**
     * 1.4.0, film development (two-stage stocks only, applied to the negative's density between the stages):
     * push/pull in stops (−2 … 2: contrast of the density around the film's fog, and grain), and print filtration
     * (−1 … 1, warm = more red and yellow, tint + = magenta), as a lab dials CC filters on the enlarger.
     */
    val push: Float = 0f,
    val filtWarm: Float = 0f,
    val filtTint: Float = 0f,
    /**
     * 1.5.79: halation layer order. false = real film: the red-sensitive layer sits at the bottom, next to the base that
     * reflects the light back, so halation is red, widest in red and tighter in green. true = "inverted physics" (the
     * Impossible looks): the blue layer is at the bottom, so the light that reaches the base is blue and the glow is blue.
     */
    val halInvert: Boolean = false,
    /** 1.5.83: bleach bypass 0 … 1 (share of the developed silver left in the film, [Lut.bleach]); two-stage stocks. */
    val bleach: Float = 0f,
    /** 1.5.115: paper preflash 0 … 1 ([Lut.preflash]); negatives. */
    val preflash: Float = 0f,
    /** 1.5.116: film edge effects 0 … 1 ([EdgeEffects]); two-stage stocks. */
    val edge: Float = EdgeEffects.DEFAULT,
    /** 1.5.116: scanner / enlarger glare 0 … 1: an even veil of [GLARE_MAX] × white over the print or scan; two-stage stocks. */
    val glare: Float = 0f,
    /** 1.5.181: how the film's layers see colour ([FilmResponse.KINDS] index: infrared, purple, redscale…) and how much of it, 0 … 1. */
    val response: Int = 0,
    val responseAmt: Float = 1f,
) : java.io.Serializable {
    /** 1.5.79: light that reaches the base and comes back, per scene channel (R, G, B) ([HAL_SRC], reversed when inverted). */
    val halSrc: FloatArray get() = if (halInvert) HAL_SRC_INV else HAL_SRC
    /** 1.5.79: how much of the reflected light each layer (R, G, B) takes. */
    val halTint: FloatArray get() = if (halInvert) HAL_TINT_INV else HAL_TINT
    /** 1.5.79: spread per layer (R, G, B), × [HAL_SIGMA]: the deeper the layer, the closer to the base, the wider. */
    val halSpread: FloatArray get() = if (halInvert) HAL_SPREAD_INV else HAL_SPREAD

    /** Grain after push/pull: a push of one stop is ≈1.4× as grainy, a pull finer. */
    val grainDev get() = grain * 2f.pow(PUSH_GRAIN * push)
    /** 1.5.88: the film's speed as shot: the stock's box speed ([filmBoxIso], from its base) × 2^push. */
    val filmIso get() = filmBoxIso * 2f.pow(push)
    val responseOn get() = response in 1 until FilmResponse.KINDS.size && responseAmt > 0.001f
    val mixOn get() = (mix.size == 12 && mix.any { it != 0f }) || (mixHue.size == 12 && mixHue.any { it != 0f })
    val toneOn get() = toneShadow > 0f || toneHigh > 0f
    val protectGamma get() = PROTECT_GAMMA[protect.coerceIn(0, 2)]
    /** Luminance-normalised RGB gains for white balance and tint, applied to linear light. */
    fun wbGains(): FloatArray {
        val r = 2f.pow(0.6f * warm)
        val b = 2f.pow(-0.6f * warm)
        val g = 2f.pow(-0.35f * tint)
        val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
        return floatArrayOf(r / y, g / y, b / y)
    }

    /** Exposure gain into the LUT (1.3.9: the LUT takes scene light directly, mid-grey 0.18). */
    fun lutGain(): Float = 2f.pow(ev - protect.coerceIn(0, 2))

    companion object {
        /** 1.5.116: [glare] 1 adds this share of white as even stray light (linear) over the print or scan. */
        const val GLARE_MAX = 0.03f
        /** Scanner glare on an output value (sRGB- or P3-encoded, same curve): the preview's shader does the same. */
        fun applyGlare(v: Float, k: Float): Float = Lut.srgbEncode(Lut.srgbDecode(v.coerceIn(0f, 1f)) * (1f - k) + k)
        /**
         * 1.4.2: below this camera level (linear, at ISO 6400; in proportion to ISO) the camera's picture has no colour
         * left, only the bias of noise clipped at black through the phone's white balance gains and colour matrix: under
         * tungsten blue's gain is ~3× red's, and the matrix's negative terms push that into magenta. Colour fades out
         * from [DARK_T] down to a quarter of it, the same in preview and JPEG (not RAW).
         */
        const val DARK_T = 0.02f
        fun darkChromaT(iso: Int): Float = if (iso <= 0) 0f else DARK_T * (iso / 6400f).coerceAtMost(1.5f)
        fun darkChroma(y: Float, t: Float): Float {
            if (t <= 0f) return 1f
            val x = ((y - 0.25f * t) / (0.75f * t)).coerceIn(0f, 1f)
            return x * x * (3f - 2f * x)
        }
        /** 1.5.83: neutral silver density per unit of mean dye density above minimum, with all the silver retained. */
        const val BLEACH_K = 1.0f
        /** Density contrast per stop of push (≈ the 10–20 % gamma rise of a one-stop push). */
        const val PUSH_K = 0.15f
        const val PUSH_GRAIN = 0.5f
        /** 1.4.3: push/pull on a one-stage stock: log-exposure contrast around mid-grey, per stop. */
        fun pushLog(push: Float) = 1f + PUSH_K * push
        /** Print filtration at ±1: 0.15 density (15 CC) on the paper's exposure. */
        const val FILT_D = 0.15f
        const val HAL_THRESHOLD = 0.6f
        /**
         * Halation source is capped 3 stops above middle grey, so it doesn't depend on how much
         * highlight headroom the source has (RAW keeps more than the clipped preview stream).
         */
        const val HAL_CLIP = 1.44f
        const val HAL_SCALE = 1.5f
        val HAL_TINT = floatArrayOf(1.0f, 0.3f, 0.1f)
        val HAL_TINT_INV = floatArrayOf(0.1f, 0.3f, 1.0f)
        /**
         * 1.5.79 layer-depth halation: light reflected by the base re-exposes the red layer (bottom) over the widest area,
         * the green layer above it over a tighter one, the blue layer (top, behind the yellow filter) barely and tightest.
         * So the glow is orange next to a light and turns red further out, as on film, instead of one flat orange.
         * Red carries most of the glow, so its spread stays close to the old single one (1.0) and the glow keeps its size.
         */
        val HAL_SPREAD = floatArrayOf(1.2f, 0.75f, 0.45f)
        val HAL_SPREAD_INV = floatArrayOf(0.45f, 0.75f, 1.2f)
        /** Halation spread as a fraction of the image's short side (preview rings use 0.012 / 0.025). */
        const val HAL_SIGMA = 0.018f
        const val GRAIN_AMP = 0.10f
        /** Grain cell size: short side / this. ≈1 px on a 1080-px preview. */
        const val GRAIN_CELLS = 1100f
        /** Strongest contrast change at ±100. */
        const val CONTRAST_MAX = 0.7f

        fun grainWeight(y: Float) = 0.15f + 3.4f * y * (1f - y)

        /**
         * 1.5.86: share of the look's film grain added at sensor ISO [iso]. 1.5.88 (Tom: "tie it to the look's ISO"): up
         * to the look's film speed [filmIso] (box speed × 2^push, [Look.filmIso]) the grain is the look's own: the film
         * is shot at its rating. Above it, the sensor's leftover noise already reads as grain and more on top only
         * muddies the picture, so it backs off log-linearly to [GRAIN_ISO_MIN] [GRAIN_ISO_STOPS] stops above the film's
         * speed. Preview ([FilmRenderer], at the frame's ISO) and photo (at the shot's ISO) use the same curve.
         */
        fun isoGrain(iso: Float, filmIso: Float): Float {
            if (!grainAuto || iso <= filmIso || filmIso <= 0f) return 1f
            val t = (kotlin.math.ln(iso / filmIso) / (GRAIN_ISO_STOPS * kotlin.math.ln(2f))).coerceAtMost(1f)
            return 1f + (GRAIN_ISO_MIN - 1f) * t
        }
        /**
         * 1.5.88 (Tom): the Grain tile's Auto (this fade on, the tile shows the grain that results) or a manual amount
         * (gGrainPct, % of the look's own, the same at every ISO). Pref "grainAuto".
         */
        @JvmField @Volatile var grainAuto = true
        /** Manual Grain tile amounts, % of the look's own grain, in the order a tap steps through them (then Auto). */
        val GRAIN_STEPS = listOf(0, 25, 50, 75, 100)
        /** Grain actually added, in % of the look's own: the global amount [pct] (0…100) × the ISO fade. */
        fun grainPercent(pct: Int, iso: Float, filmIso: Float): Int = Math.round(pct.coerceIn(0, 100) * isoGrain(iso, filmIso))
        const val GRAIN_ISO_STOPS = 3f
        const val GRAIN_ISO_MIN = 0.25f
        /** Film speed of looks whose base has none (No look's neutral base). */
        const val DEFAULT_FILM_ISO = 400f

        /**
         * 1.3.13 film grain (two-stage stocks): grain is added to the negative's density, between the two LUTs, and
         * passes through the print like real grain. Its size in density is set from the print's local slope so the
         * picture's grain is about even from shadows to bright mid-tones, as in Tom's scans (RMS 3–9 levels), and
         * fades out where the print saturates (burnt-out whites, the deepest blacks). Output RMS in mid-tones
         * ≈ GRAIN_T × grain (grain 0.35 → 4.5 of 255).
         */
        const val GRAIN_T = 0.05f
        /** Density step for the print's local slope, and the floor on that slope (keeps shadows from exploding). */
        const val GRAIN_DD = 0.01f
        const val GRAIN_MIN_SLOPE = 0.5f
        /** Colour part of the grain relative to its brightness part (scans: ≈ 0.3 after the print). */
        const val GRAIN_CHROMA = 0.35f
        /** Second, coarser grain octave (clumps): relative size and weight. */
        const val GRAIN_CLUMP_SIZE = 2.3f
        const val GRAIN_CLUMP_W = 0.6f
        /** Halation starts in the red-sensitive layer: its source is mostly red light (1.3.13; was luminance). */
        val HAL_SRC = floatArrayOf(0.75f, 0.25f, 0f)
        val HAL_SRC_INV = floatArrayOf(0f, 0.25f, 0.75f)

        /**
         * Gamma that lifts mid-grey back after 1 or 2 stops of protection
         * (encode(0.18) ≈ 0.46 from encode(0.09) ≈ 0.33 / encode(0.045) ≈ 0.235). Endpoints stay fixed.
         */
        val PROTECT_GAMMA = floatArrayOf(1f, 0.70f, 0.54f)
        /** 1.4.4: [Lut.protect]'s lift, on one channel value (CPU and shader alike). */
        fun applyProtect(f: Float, k: Float, black: Float): Float {
            if (f < black) return f
            val t = ((f - black) / (1f - black)).coerceAtMost(1f)
            return black + (1f - black) * t * (1f + k) / (1f + k * t)
        }
        /** Colour mix at ±1 scales that hue's chroma by 1 ± MIX_AMT. */
        const val MIX_AMT = 0.6f
        /** Vignette at ±1 darkens/brightens the corners by this fraction. */
        const val VIG_AMT = 0.6f

        /** Hue in degrees (hexcone) of an encoded RGB triple, or -1 for greys. */
        fun hueOf(r: Float, g: Float, b: Float): Float {
            val mx = maxOf(r, g, b)
            val mn = minOf(r, g, b)
            val d = mx - mn
            if (d < 1e-4f) return -1f
            val h = when (mx) {
                r -> ((g - b) / d).let { if (it < 0f) it + 6f else it }
                g -> (b - r) / d + 2f
                else -> (r - g) / d + 4f
            }
            return h * 60f
        }

        /** Linear interpolation between the two neighbouring hue centres (30° apart, red at 0°). Mirrored in the shader. */
        private fun hueInterp(hue: Float, v: List<Float>): Float {
            if (v.size != 12) return 0f
            val p = hue / 30f
            val i0 = p.toInt() % 12
            val t = p - p.toInt()
            val i1 = (i0 + 1) % 12
            return v[i0] * (1f - t) + v[i1] * t
        }

        /** Per-hue chroma scale: linear between the 12 centres (30° apart, red at 0°). Mirrored in the shader. */
        fun mixFactor(hue: Float, mix: List<Float>): Float {
            if (hue < 0f) return 1f
            return 1f + hueInterp(hue, mix) * MIX_AMT
        }

        /** Per-hue rotation in radians (±1 = ±30°); positive turns red → orange → yellow. */
        fun mixAngle(hue: Float, mixHue: List<Float>): Float {
            if (hue < 0f) return 0f
            return hueInterp(hue, mixHue) * MIX_HUE_RAD
        }

        const val MIX_HUE_RAD = 0.5235988f // 30°
        const val CB_SCALE = 1.8556f       // Rec.709: Cb = (B − Y) / 1.8556
        const val CR_SCALE = 1.5748f       // Rec.709: Cr = (R − Y) / 1.5748

        /**
         * Colour mix on encoded print values, in place. From the pixel's ORIGINAL hue: scale chroma by the
         * interpolated saturation factor, then rotate it in the Rec.709 Cb/Cr plane by the interpolated hue
         * shift. Luma is kept exactly. Mirrored line by line in the shader.
         */
        fun applyMix(f: FloatArray, mix: List<Float>, mixHue: List<Float> = emptyList()) {
            val hue = hueOf(f[0], f[1], f[2])
            if (hue < 0f) return
            val k = mixFactor(hue, mix)
            val a = mixAngle(hue, mixHue)
            if (k == 1f && a == 0f) return
            val y = 0.2126f * f[0] + 0.7152f * f[1] + 0.0722f * f[2]
            val cb = (f[2] - y) / CB_SCALE * k
            val cr = (f[0] - y) / CR_SCALE * k
            val ca = kotlin.math.cos(a)
            val sa = sin(a)
            val cb2 = cb * ca - cr * sa
            val cr2 = cb * sa + cr * ca
            val r = y + CR_SCALE * cr2
            val b = y + CB_SCALE * cb2
            val g = (y - 0.2126f * r - 0.0722f * b) / 0.7152f
            f[0] = r.coerceIn(0f, 1f); f[1] = g.coerceIn(0f, 1f); f[2] = b.coerceIn(0f, 1f)
        }

        /** Highest black floor at fade = 1. */
        const val FADE_MAX = 0.2f
        /** Fade: lifts black to the floor, white stays 1. Mirrored in the shader. */
        fun applyFade(x: Float, fade: Float): Float {
            if (fade <= 0f) return x
            val floor = fade * FADE_MAX
            return floor + (1f - floor) * x
        }

        /** Toning strength: chroma offset (in Cb/Cr units) at amount 1. */
        const val TONE_K = 0.12f
        /** Balance step: shifts the shadow/highlight split in luma per balance unit. */
        const val TONE_BAL = 0.1f

        /** Unit (Cb, Cr) direction of hue [index] (0 red, 30° steps) at full saturation. Uploaded to the shader as is. */
        fun toneDir(index: Int): FloatArray {
            val p = (((index % 12) + 12) % 12) * 30f / 60f   // 0 … 6 on the hexcone
            val sector = p.toInt()
            val t = p - sector
            val up = t; val down = 1f - t
            val rgb = when (sector) {
                0 -> floatArrayOf(1f, up, 0f)
                1 -> floatArrayOf(down, 1f, 0f)
                2 -> floatArrayOf(0f, 1f, up)
                3 -> floatArrayOf(0f, down, 1f)
                4 -> floatArrayOf(up, 0f, 1f)
                else -> floatArrayOf(1f, 0f, down)
            }
            val y = 0.2126f * rgb[0] + 0.7152f * rgb[1] + 0.0722f * rgb[2]
            val cb = (rgb[2] - y) / CB_SCALE
            val cr = (rgb[0] - y) / CR_SCALE
            val n = kotlin.math.sqrt(cb * cb + cr * cr)
            return floatArrayOf(cb / n, cr / n)
        }

        /**
         * Split toning on encoded values, in place: weight of the highlight tint wh = smoothstep(0, 1, y + balance·0.1),
         * shadows get 1 − wh; adds that weight × amount × TONE_K × direction to (Cb, Cr). Luma is kept; clamped.
         * Mirrored line by line in the shader (the directions arrive as uniforms).
         */
        fun applyTone(f: FloatArray, sDir: FloatArray, sAmt: Float, hDir: FloatArray, hAmt: Float, balance: Float) {
            val y = 0.2126f * f[0] + 0.7152f * f[1] + 0.0722f * f[2]
            val t = (y + balance * TONE_BAL).coerceIn(0f, 1f)
            val wh = t * t * (3f - 2f * t)
            val ws = 1f - wh
            val ks = ws * sAmt * TONE_K
            val kh = wh * hAmt * TONE_K
            val cb = (f[2] - y) / CB_SCALE + ks * sDir[0] + kh * hDir[0]
            val cr = (f[0] - y) / CR_SCALE + ks * sDir[1] + kh * hDir[1]
            val r = y + CR_SCALE * cr
            val b = y + CB_SCALE * cb
            val g = (y - 0.2126f * r - 0.0722f * b) / 0.7152f
            f[0] = r.coerceIn(0f, 1f); f[1] = g.coerceIn(0f, 1f); f[2] = b.coerceIn(0f, 1f)
        }

        /** Brightness factor for vignette [v] at normalised squared radius [r2] (0 centre, 1 corner). */
        fun vignetteFactor(r2: Float, v: Float): Float = 1f - v * VIG_AMT * r2 * r2

        /**
         * Contrast on an encoded value, pivoting on 0.5 (≈ middle grey): blends toward a smoothstep
         * S-curve (more contrast) or its inverse (less). Monotonic; 0 and 1 stay fixed. Mirrored in the shader.
         */
        fun applyContrast(x: Float, c: Float): Float {
            if (c == 0f) return x
            val v = x.coerceIn(0f, 1f)
            val k = c * CONTRAST_MAX
            return if (k > 0f) {
                val s = v * v * (3f - 2f * v)
                v + (s - v) * k
            } else {
                val inv = 0.5f - sin(asin(1f - 2f * v) / 3f)
                v + (inv - v) * -k
            }
        }

        fun kelvinLabel(warm: Float): String = signed(warm)
        fun contrastLabel(c: Float): String = signed(c)

        /** Shadows / highlights shaping on an encoded value. Endpoints fixed, monotonic for |s|,|h| ≤ 1. */
        fun applyCurve(x: Float, shadows: Float, highlights: Float): Float {
            if (shadows == 0f && highlights == 0f) return x
            val v = x.coerceIn(0f, 1f)
            val u = 1f - v
            return (v + CURVE_AMT * (shadows * v * u * u * u + highlights * v * v * v * u)).coerceIn(0f, 1f)
        }
        const val CURVE_AMT = 0.9f

        /** Scale chroma around Rec.709 luma of the encoded print values, in place. Mirrored in the shader. */
        /**
         * 1.5.4: film stocks render a touch less saturated than the stock LUTs (Tom, 9 Dec: "all the looks are a tad too
         * saturated"). Multiplies the look's own saturation; No look is untouched.
         */
        /** 1.5.5: now the default of Settings › Looks › All looks › Saturation (GlobalLook, applied in Recipe.toLook). */
        @Suppress("unused") const val FILM_SAT = 0.9f
        /** The saturation offset actually applied ([applySaturation], shader uSat − 1). */
        @Suppress("UNUSED_PARAMETER") fun effSaturation(s: Float, film: Boolean): Float = s

        fun applySaturation(f: FloatArray, s: Float) {
            if (s == 0f) return
            val y = 0.2126f * f[0] + 0.7152f * f[1] + 0.0722f * f[2]
            val k = 1f + s
            for (c in 0..2) f[c] = (y + (f[c] - y) * k).coerceIn(0f, 1f)
        }
        /** 1.5.10: chroma scaled by 1 + v·(1 − c)², c = max − min of the pixel: muted colours move most. Mirrored in the shader. */
        fun applyVibrance(f: FloatArray, v: Float) {
            if (v == 0f) return
            val c = (maxOf(f[0], f[1], f[2]) - minOf(f[0], f[1], f[2])).coerceIn(0f, 1f)
            val k = 1f + v * (1f - c) * (1f - c)
            val y = 0.2126f * f[0] + 0.7152f * f[1] + 0.0722f * f[2]
            for (i in 0..2) f[i] = (y + (f[i] - y) * k).coerceIn(0f, 1f)
        }
        private fun signed(f: Float): String {
            val v = Math.round(f * 100f)
            return when { v > 0 -> "+$v"; v < 0 -> "−${-v}"; else -> "±0" }
        }
        fun tintLabel(tint: Float): String {
            val t = Math.round(tint * 100f)
            return when { t > 0 -> "M$t"; t < 0 -> "G${-t}"; else -> "0" }
        }
        fun evLabel(ev: Float): String {
            val thirds = Math.round(ev * 3f)
            if (thirds == 0) return "±0"
            val sign = if (thirds > 0) "+" else "−"
            val a = kotlin.math.abs(thirds)
            val whole = a / 3
            val frac = when (a % 3) { 1 -> "⅓"; 2 -> "⅔"; else -> "" }
            return sign + (if (whole == 0 && frac.isNotEmpty()) "" else whole.toString()) + frac
        }
    }
}
