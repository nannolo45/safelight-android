package dev.spektracam

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The film look applied per pixel to scene-linear light. Shared by the JPEG and RAW development
 * paths, and mirrored by the preview shader in FilmRenderer:
 * look WB → halation → exposure into LUT → film LUT → grain → strength blend with the unprocessed image.
 */
/** 1.3.18: camera level where clipped white starts to lose its WB tint (shader CLIP_LO). */
private const val CLIP_LO = 0.9f

class LookProcessor(
    private val lut: Lut,
    look: Look,
    private val seed: Int,
    width: Int,
    height: Int,
    private val halo: Developer.HaloMap?,
    /** Output Display P3 instead of sRGB (the LUT must then be a P3-output LUT too). */
    private val p3: Boolean = false,
    /** Short side of the whole photo, so a crop gets the same grain size as the full image. */
    grainShortSide: Int = min(width, height),
) {
    private val contrast = look.contrast
    private val saturation = Look.effSaturation(look.saturation, lut.film)
    private val vibrance = look.vibrance
    private val shadows = look.shadows
    private val highlights = look.highlights
    val wb = look.wbGains()
    private val gain = look.lutGain()
    private val strength = look.strength
    private val halAmt = look.halation * Look.HAL_SCALE
    private val halTint = look.halTint
    private val haloTmp = ThreadLocal.withInitial { FloatArray(3) }
    private val grainOn = look.grain > 0.001f
    private val cell = max(1f, grainShortSide / Look.GRAIN_CELLS) * look.grainSize
    private val prot = lut.protect(look.protect)
    private val mix = look.mix
    private val mixHue = look.mixHue
    private val mixOn = look.mixOn
    private val fade = look.fade
    private val toneOn = look.toneOn
    private val toneSDir = Look.toneDir(look.toneShadowHue)
    private val toneHDir = Look.toneDir(look.toneHighHue)
    private val toneS = look.toneShadow
    private val toneH = look.toneHigh
    private val toneBal = look.toneBalance
    private val vig = look.vignette
    private val cx = (width - 1) * 0.5f
    private val cy = (height - 1) * 0.5f
    private val invR2 = 1f / (cx * cx + cy * cy).coerceAtLeast(1f)
    // Interpolated value-noise has lower variance than per-pixel noise: compensate.
    private val grainAmp = look.grainDev * Look.GRAIN_AMP * (if (cell > 1.5f) 1.6f else 1f)
    private val pushLog = if (lut.print == null) Look.pushLog(look.push) else 1f
    /** 1.5.0: stops of highlight compression ([AutoExposure.compress]), from the metering; 0 = none. */
    var comp = 0f
    /** 1.5.3: exposure match to No look ([LookMatch]), applied with the white balance (before compression). */
    var match = 1f
    private val compTmp = ThreadLocal.withInitial { FloatArray(3) }
    private val filmGrainT = look.grainDev * Look.GRAIN_T
    /** 1.5.102: grain weight per layer (R, G, B), [Look.grainLayerR]… */
    private val gl0 = look.grainLayerR; private val gl1 = look.grainLayerG; private val gl2 = look.grainLayerB
    private val dev = lut.develop(look.push, look.filtWarm, look.filtTint)
    /** 1.5.83: bleach bypass ([Lut.bleach]), applied after the development. */
    private val bb = lut.bleach(look.bleach)
    /** 1.5.115: paper preflash ([Lut.preflash]), after the bleach. */
    private val pf = lut.preflash(look.preflash)
    /** 1.5.116: scanner glare ([Look.glare]). */
    private val glareK = look.glare * Look.GLARE_MAX
    private fun develop(f: FloatArray) {
        if (dev != null) lut.applyDevelop(dev, f)
        afterDevelop(f)
    }
    private fun afterDevelop(f: FloatArray) {
        if (bb != null) lut.applyBleach(bb, f)
        if (pf != null) lut.applyPreflash(pf, f)
    }
    /** 1.5.116: film edge effects ([EdgeEffects]); [edge] is the picture's density grid, built with [edgeDensity]. */
    val edgeP = EdgeEffects.params(lut, look.edge)
    var edge: EdgeEffects.Map? = null
    private val edgeTmp = ThreadLocal.withInitial { FloatArray(6) }
    /** The developed negative density (before bleach and preflash) of scene light [f] as [light] gives it; in place. */
    fun edgeDensityOfLight(f: FloatArray) {
        lut.sampleOwn(Lut.encodeIn(f[0] * gain), Lut.encodeIn(f[1] * gain), Lut.encodeIn(f[2] * gain), f)
        if (dev != null) lut.applyDevelop(dev, f)
    }
    /** Negative density code of scene light [lr]…[lb] (after [light]) at pixel ([x], [y]), with the edge effect; into [f]. */
    private fun negative(lr: Float, lg: Float, lb: Float, x: Int, y: Int, f: FloatArray) {
        val e0 = Lut.encodeIn(lr * gain); val e1 = Lut.encodeIn(lg * gain); val e2 = Lut.encodeIn(lb * gain)
        lut.sampleOwn(e0, e1, e2, f)
        if (dev != null) lut.applyDevelop(dev, f)
        val em = edge; val ep = edgeP
        if (em != null && ep != null) {
            val t = edgeTmp.get()!!
            em.sample(x, y, t)
            val e = floatArrayOf(e0, e1, e2)
            EdgeEffects.shift(ep, f, t, e)
            lut.sampleOwn(e[0], e[1], e[2], f)
            if (dev != null) lut.applyDevelop(dev, f)
        }
        afterDevelop(f)
    }
    private val tmp = ThreadLocal.withInitial { FloatArray(3) }

    /** lr/lg/lb: scene-linear light before the look's WB. olr/olg/olb: the unprocessed image, linear sRGB. */
    /**
     * 1.3.18: where the camera clipped (olr/olg/olb near 1) there is no colour left, and the WB gains tinted that white
     * (a lamp shade came out cyan under tungsten). Near clip the gains fade to their neutral mean; the shader does the
     * same (uClipN). Off for RAW, whose highlights keep real colour.
     */
    var clipNeutral = true
    private val wbN = 0.2126f * wb[0] + 0.7152f * wb[1] + 0.0722f * wb[2]

    /** 1.5.48: graduated ND, light factor per pixel (x, y of this image), see [Gnd.mapper]. */
    var gnd: ((Int, Int) -> Float)? = null
    /** 1.5.72: bloom / mist filter maps of this picture ([Diffuse.map]), added to the scene light before halation. */
    var diff: List<DiffMap> = emptyList()
    private val diffTmp = ThreadLocal.withInitial { FloatArray(3) }

    private val lookRef = look
    private val respOn = look.responseOn
    private val respKind = look.response
    private val respAmt = look.responseAmt
    private val respTmp = ThreadLocal.withInitial { FloatArray(3) }

    /**
     * 1.5.80: the physical emulsion ([Emulsion]) for this look on a photo with short side [shortSide], or null (no grain,
     * or a one-stage base). Its crystal size is set so its grain at mid-grey matches this processor's own grain.
     */
    fun emulsion(shortSide: Int, bw: Boolean, type: Emulsion.Type = Emulsion.TABULAR, blurUm: FloatArray? = null): Emulsion? {
        val pr = lut.print ?: return null
        if (!grainOn) return null
        val f = FloatArray(3)
        val e = Lut.encodeIn(0.18f * gain)
        lut.sampleOwn(e, e, e, f)
        develop(f)
        val t = FloatArray(3)
        pr.sample(f[0], f[1], f[2], t)
        val y0 = 0.2126f * t[0] + 0.7152f * t[1] + 0.0722f * t[2]
        pr.sample(f[0] + Look.GRAIN_DD, f[1] + Look.GRAIN_DD, f[2] + Look.GRAIN_DD, t)
        val y1 = 0.2126f * t[0] + 0.7152f * t[1] + 0.0722f * t[2]
        val slope = kotlin.math.abs(y1 - y0) / Look.GRAIN_DD
        return Emulsion.forLook(lookRef, shortSide, seed, bw, f, slope, type, blurUm)
    }

    /**
     * 1.5.125: the crystal grain's strength across density, per layer, relative to mid-grey ([n] steps of density code
     * 0..1, R G B interleaved), for the live picture: it keeps its fast grain but shaped like the photo's crystals
     * (coarser in the shadows, finer in the highlights). Null when there is no grain.
     */
    fun crystalCurve(n: Int, shortSide: Int, bw: Boolean, type: Emulsion.Type, blurUm: FloatArray?): FloatArray? {
        val em = emulsion(shortSide, bw, type, blurUm) ?: return null
        val f = FloatArray(3)
        val e = Lut.encodeIn(0.18f * gain)
        lut.sampleOwn(e, e, e, f)
        develop(f)
        return FloatArray(3 * n) { i ->
            val c = if (bw) 1 else i % 3
            val mid = em.sigma(c, f[c]).coerceAtLeast(1e-6f)
            (em.sigma(c, (i / 3).toFloat() / (n - 1)) / mid).coerceIn(0f, 4f)
        }
    }

    /** 1.5.79: scene light of this pixel after WB, filters, halation and highlight compression (into [f]); returns the GND factor. */
    fun light(lr0: Float, lg0: Float, lb0: Float, olr0: Float, olg0: Float, olb0: Float, x: Int, y: Int, f: FloatArray): Float {
        val gk = gnd?.invoke(x, y) ?: 1f
        val olr = olr0 * gk; val olg = olg0 * gk; val olb = olb0 * gk
        var w0 = wb[0]; var w1 = wb[1]; var w2 = wb[2]
        if (clipNeutral) {
            val t = ((max(olr, max(olg, olb)) - CLIP_LO) / (1f - CLIP_LO)).coerceIn(0f, 1f)
            val cw = t * t * (3f - 2f * t)
            if (cw > 0f) { w0 += (wbN - w0) * cw; w1 += (wbN - w1) * cw; w2 += (wbN - w2) * cw }
        }
        var lr = lr0 * w0 * match * gk
        var lg = lg0 * w1 * match * gk
        var lb = lb0 * w2 * match * gk
        val dm = diff
        if (dm.isNotEmpty()) {
            val t = diffTmp.get()!!
            t[0] = lr; t[1] = lg; t[2] = lb
            DiffMap.apply(dm, x, y, t)
            lr = t[0]; lg = t[1]; lb = t[2]
        }
        // 1.5.181: the film's own colour response (infrared, purple…): which light reaches which layer. Before halation,
        // which happens inside the film.
        if (respOn) {
            val t = respTmp.get()!!
            t[0] = lr; t[1] = lg; t[2] = lb
            FilmResponse.apply(respKind, respAmt, t)
            lr = t[0]; lg = t[1]; lb = t[2]
        }
        if (halo != null) {
            val hv = haloTmp.get()!!
            halo.sample(x.toFloat(), y.toFloat(), hv)
            lr += hv[0] * halAmt * halTint[0]; lg += hv[1] * halAmt * halTint[1]; lb += hv[2] * halAmt * halTint[2]
        }
        if (comp > 0f) {
            val k = compTmp.get()!!
            k[0] = lr; k[1] = lg; k[2] = lb
            AutoExposure.compress(k, comp)
            lr = k[0]; lg = k[1]; lb = k[2]
        }
        f[0] = lr; f[1] = lg; f[2] = lb
        return gk
    }

    /** 1.5.80: the negative's density (two-stage stocks), before grain, from scene light [f] as [light] gives it; in place. */
    fun densityOfLight(f: FloatArray, x: Int = 0, y: Int = 0) = negative(f[0], f[1], f[2], x, y, f)

    /** 1.5.79: the picture from a (grained) density [d0]…[d2], as [shade] finishes it. */
    fun fromDensity(d0: Float, d1: Float, d2: Float, olr0: Float, olg0: Float, olb0: Float, x: Int, y: Int, f: FloatArray): Int {
        val gk = gnd?.invoke(x, y) ?: 1f
        lut.print!!.sample(d0, d1, d2, f)
        return finish(f, x, y, olr0 * gk, olg0 * gk, olb0 * gk)
    }

    /**
     * 1.5.80: the picture from a density [d0]…[d2] plus the emulsion's grain [g0]…[g2] (density code), evened out over
     * the print's slope as the regular grain is.
     */
    fun fromEmulsion(e: Emulsion, d0: Float, d1: Float, d2: Float, g0: Float, g1: Float, g2: Float, olr0: Float, olg0: Float, olb0: Float, x: Int, y: Int, f: FloatArray): Int {
        val pr = lut.print!!
        pr.sample(d0, d1, d2, f)
        val y0 = 0.2126f * f[0] + 0.7152f * f[1] + 0.0722f * f[2]
        pr.sample(d0 + Look.GRAIN_DD, d1 + Look.GRAIN_DD, d2 + Look.GRAIN_DD, f)
        val y1 = 0.2126f * f[0] + 0.7152f * f[1] + 0.0722f * f[2]
        val sc = e.midSlope / max(kotlin.math.abs(y1 - y0) / Look.GRAIN_DD, Look.GRAIN_MIN_SLOPE)
        return fromDensity(d0 + g0 * sc, d1 + g1 * sc, d2 + g2 * sc, olr0, olg0, olb0, x, y, f)
    }

    fun shade(lr0: Float, lg0: Float, lb0: Float, olr0: Float, olg0: Float, olb0: Float, x: Int, y: Int, f: FloatArray): Int {
        val gk = light(lr0, lg0, lb0, olr0, olg0, olb0, x, y, f)
        val lr = f[0]; val lg = f[1]; val lb = f[2]
        val pr = lut.print
        if (pr != null && !grainOn) {
            negative(lr, lg, lb, x, y, f)
            pr.sample(f[0], f[1], f[2], f)
        } else if (pr != null) {
            // 1.3.13: grain in the negative's density, between the two stages (Look.GRAIN_T).
            negative(lr, lg, lb, x, y, f)
            val d0 = f[0]; val d1 = f[1]; val d2 = f[2]
            val t = tmp.get()!!
            pr.sample(d0, d1, d2, t)
            val y0 = 0.2126f * t[0] + 0.7152f * t[1] + 0.0722f * t[2]
            pr.sample(d0 + Look.GRAIN_DD, d1 + Look.GRAIN_DD, d2 + Look.GRAIN_DD, t)
            val y1 = 0.2126f * t[0] + 0.7152f * t[1] + 0.0722f * t[2]
            val slope = max(kotlin.math.abs(y1 - y0) / Look.GRAIN_DD, Look.GRAIN_MIN_SLOPE)
            val sig = filmGrainT / slope * GRAIN_NORM_CPU
            val gx = x / cell; val gy = y / cell
            val n = Developer.valueNoise(gx, gy, seed) + Look.GRAIN_CLUMP_W * Developer.valueNoise(gx / Look.GRAIN_CLUMP_SIZE, gy / Look.GRAIN_CLUMP_SIZE, seed + 5)
            // 1.5.102: each layer's own share of the grain (StockPhysics.layerGrain; FilmRenderer uLayerGrain).
            f[0] = d0 + sig * gl0 * (n + Look.GRAIN_CHROMA * Developer.valueNoise(gx, gy, seed + 17))
            f[1] = d1 + sig * gl1 * (n + Look.GRAIN_CHROMA * Developer.valueNoise(gx, gy, seed + 41))
            f[2] = d2 + sig * gl2 * (n + Look.GRAIN_CHROMA * Developer.valueNoise(gx, gy, seed + 73))
            pr.sample(f[0], f[1], f[2], f)
        } else if (pushLog != 1f) {
            val m = 7f / 13f
            lut.sample((m + (Lut.encodeIn(lr * gain) - m) * pushLog).coerceIn(0f, 1f), (m + (Lut.encodeIn(lg * gain) - m) * pushLog).coerceIn(0f, 1f),
                (m + (Lut.encodeIn(lb * gain) - m) * pushLog).coerceIn(0f, 1f), f)
        } else lut.sample(Lut.encodeIn(lr * gain), Lut.encodeIn(lg * gain), Lut.encodeIn(lb * gain), f)
        return finish(f, x, y, olr0 * gk, olg0 * gk, olb0 * gk)
    }

    /** Everything after the film: protect, contrast, curve, fade, colour, toning, vignette, one-stage grain, strength, 8 bits. */
    private fun finish(f: FloatArray, x: Int, y: Int, olr: Float, olg: Float, olb: Float): Int {
        val pr = lut.print
        if (pr != null && glareK > 0f) for (c in 0..2) f[c] = Look.applyGlare(f[c], glareK)
        if (prot[0] != 0f) for (c in 0..2) f[c] = Look.applyProtect(f[c].coerceIn(0f, 1f), prot[0], prot[1])
        if (contrast != 0f) for (c in 0..2) f[c] = Look.applyContrast(f[c], contrast)
        if (shadows != 0f || highlights != 0f) for (c in 0..2) f[c] = Look.applyCurve(f[c], shadows, highlights)
        if (fade > 0f) for (c in 0..2) f[c] = Look.applyFade(f[c].coerceIn(0f, 1f), fade)
        Look.applySaturation(f, saturation)
        Look.applyVibrance(f, vibrance)
        if (mixOn) Look.applyMix(f, mix, mixHue)
        if (toneOn) Look.applyTone(f, toneSDir, toneS, toneHDir, toneH, toneBal)
        if (vig != 0f) {
            val dx = x - cx; val dy = y - cy
            val k = Look.vignetteFactor((dx * dx + dy * dy) * invR2, vig)
            for (c in 0..2) f[c] *= k
        }
        if (grainOn && pr == null) {
            val lum = 0.2126f * f[0] + 0.7152f * f[1] + 0.0722f * f[2]
            val wgt = Look.grainWeight(lum.coerceIn(0f, 1f)) * grainAmp
            val gx = x / cell
            val gy = y / cell
            val n = Developer.valueNoise(gx, gy, seed) * 0.8f
            f[0] += wgt * (n + Developer.valueNoise(gx, gy, seed + 17) * 0.35f)
            f[1] += wgt * (n + Developer.valueNoise(gx, gy, seed + 41) * 0.35f)
            f[2] += wgt * (n + Developer.valueNoise(gx, gy, seed + 73) * 0.35f)
        }
        val s = strength
        val or: Float; val og: Float; val ob: Float
        if (s >= 1f) { or = 0f; og = 0f; ob = 0f }
        else if (p3) {
            val m = SRGB_TO_P3
            or = Developer.encode(m[0] * olr + m[1] * olg + m[2] * olb)
            og = Developer.encode(m[3] * olr + m[4] * olg + m[5] * olb)
            ob = Developer.encode(m[6] * olr + m[7] * olg + m[8] * olb)
        } else { or = Developer.encode(olr); og = Developer.encode(olg); ob = Developer.encode(olb) }
        // 1.1.8: dithered to 8 bits. Plain rounding turned smooth dark gradients (a black T-shirt turning away from
        // the light) into steps, and because R, G and B step at slightly different places, into coloured bands.
        // The original's share (strength < 1) is already 8-bit: the dither scales with the look's share, so strength 0
        // still gives back the original exactly.
        val ds = s.coerceIn(0f, 1f)
        val r = ((or + (f[0].coerceIn(0f, 1f) - or) * s) * 255f + 0.5f + Developer.dither(x, y, 0) * ds).toInt().coerceIn(0, 255)
        val g = ((og + (f[1].coerceIn(0f, 1f) - og) * s) * 255f + 0.5f + Developer.dither(x, y, 1) * ds).toInt().coerceIn(0, 255)
        val b = ((ob + (f[2].coerceIn(0f, 1f) - ob) * s) * 255f + 0.5f + Developer.dither(x, y, 2) * ds).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    companion object {
        /**
         * Unit-variance scale of the CPU film grain: bilinear value noise has std 0.289 × 2/3 = 0.192 at a random
         * position; clump octave × [Look.GRAIN_CLUMP_W] and colour part × [Look.GRAIN_CHROMA] add in quadrature.
         */
        val GRAIN_NORM_CPU = 1f / kotlin.math.sqrt(0.192f * 0.192f * (1f + Look.GRAIN_CLUMP_W * Look.GRAIN_CLUMP_W + Look.GRAIN_CHROMA * Look.GRAIN_CHROMA))
        /** Linear sRGB → linear Display P3 (both D65). */
        val SRGB_TO_P3 = floatArrayOf(
            0.8224621f, 0.1775380f, 0.0000000f,
            0.0331941f, 0.9668058f, 0.0000000f,
            0.0170827f, 0.0723974f, 0.9105199f,
        )
    }
}

/** Full-resolution "development" of a processed (JPEG) capture on the CPU. */
object Developer {

    /** Returns ARGB pixels (sRGB or P3-encoded, per [p3]). */
    suspend fun develop(src: Bitmap, lut: Lut, look: Look, seed: Int, cal: Calibration, p3: Boolean, exposureRatio: Float, sceneEv: Float = Float.NaN, autoWb: Boolean = false, decode: CamDecode = CamDecode.SRGB, warmOverride: Float? = null, iso: Int = 0, compOut: FloatArray? = null, gnd: Gnd? = null, gndRotation: Int = 0, diffuse: List<Diffuse> = emptyList()): IntArray {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        processPixels(pixels, w, h, lut, look, seed, cal, p3, autoExposure = true, exposureRatio = exposureRatio, sceneEv = sceneEv, autoWb = autoWb, decode = decode,
            warmOverride = if (autoWb) warmOverride else null, iso = iso, compIo = compOut, gnd = gnd, gndRotation = gndRotation, diffuse = diffuse)
        return pixels
    }

    // ---------- shared helpers ----------

    private const val ENC_N = 8192
    val DEC = FloatArray(256) { Lut.srgbDecode(it / 255f) }
    private val ENC = FloatArray(ENC_N + 1) { Lut.srgbEncode(it / ENC_N.toFloat()) }

    /**
     * Triangular dither, −1…+1 step, independent per channel ([c]), fixed per pixel. Added before rounding to 8 bits:
     * a smooth gradient then rounds to a fine, invisible grain of neighbouring levels instead of visible steps.
     */
    fun dither(x: Int, y: Int, c: Int): Float {
        var h = x * 1664525 + y * 1013904223 + c * -1640531535
        h = h xor (h ushr 16); h *= -2048144777; h = h xor (h ushr 13); h *= -1028477379; h = h xor (h ushr 16)
        return (h and 0xFFFF) / 65536f + ((h ushr 16) and 0xFFFF) / 65536f - 1f
    }

    /**
     * Dither of the 8-bit source, in steps (TPDF −1…+1 step × this). 1.3.0: a full step (was half): half a step left
     * faint contours in very dark frames stretched by several stops. The preview shader uses the same (FilmRenderer).
     */
    const val DITHER_IN = 1f

    /**
     * An 8-bit sRGB value [v] decoded to linear with dither [d] (−1…+1, × [DITHER_IN] steps): developing from the phone's
     * 8-bit JPEG stretches its levels (dark scenes by several stops), and undithered they show as steps.
     */
    fun decodeDithered(v: Int, d: Float): Float {
        val x = (v + d * DITHER_IN).coerceIn(0f, 255f)
        val i = min(x.toInt(), 254)
        return DEC[i] + (DEC[i + 1] - DEC[i]) * (x - i)
    }

    /** 1.3.9: highlights of a phone source start here (linear, brightest channel) and its white ends at [HL_WHITE]. */
    const val HL_T = 0.6f
    const val HL_WHITE = 2f
    private const val HL_A = (HL_WHITE - 1f) / ((1f - HL_T) * (1f - HL_T))
    /** Fading towards white starts at this level of the brightest channel. */
    const val HL_DESAT = 0.85f

    /**
     * 1.3.9: the phone's preview and JPEG stop at their white, where a film negative still has stops to go. For film looks,
     * near that white the colour fades towards white (film desaturates as it overexposes, and a pixel with one channel
     * clipped has the wrong hue anyway), and the top of the range is stretched so the phone's white lands one stop higher:
     * the film's shoulder, not the phone's clip, then ends the highlights. Not used for RAW, which has real headroom.
     * Same as `hl` in the preview shader.
     */
    fun highlights(r: Float, g: Float, b: Float, out: FloatArray) {
        val m = max(r, max(g, b))
        if (m <= HL_T) { out[0] = r; out[1] = g; out[2] = b; return }
        val t = ((m - HL_DESAT) / (1f - HL_DESAT)).coerceIn(0f, 1f)
        val w = t * t * (3f - 2f * t)
        val k = w * w
        val d = m - HL_T
        val s = (m + HL_A * d * d) / m
        out[0] = (r + (m - r) * k) * s
        out[1] = (g + (m - g) * k) * s
        out[2] = (b + (m - b) * k) * s
    }

    fun encode(l: Float): Float {
        val x = l.coerceIn(0f, 1f) * ENC_N
        val i = min(x.toInt(), ENC_N - 1)
        val f = x - i
        return ENC[i] + (ENC[i + 1] - ENC[i]) * f
    }

    suspend fun parallelRows(h: Int, body: (y0: Int, y1: Int) -> Unit) = coroutineScope {
        val threads = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val rowsPer = (h + threads - 1) / threads
        (0 until threads).map { t ->
            async(Dispatchers.Default) {
                val y0 = t * rowsPer
                val y1 = min(h, y0 + rowsPer)
                if (y0 < y1) body(y0, y1)
            }
        }.awaitAll()
    }

    // ---------- JPEG path ----------

    suspend fun processPixels(
        pixels: IntArray, w: Int, h: Int, lut: Lut, look: Look, seed: Int,
        cal: Calibration = Calibration.identity(), p3: Boolean = false,
        autoExposure: Boolean = false, exposureRatio: Float = 1f,
        /** Use this exposure gain instead of metering (e.g. a crop rendered like its full image). */
        gainOverride: Float? = null,
        grainShortSide: Int = min(w, h),
        /** Scene brightness (EV at ISO 100), see [AutoExposure.sceneEv]; NaN = unknown. */
        sceneEv: Float = Float.NaN,
        /** Refine the white balance (AutoWb) as the preview does; [warmOverride] uses a known correction instead. */
        autoWb: Boolean = false,
        warmOverride: Float? = null,
        /** Receives the white balance correction used ([0]). */
        warmOut: FloatArray? = null,
        /** 1.3.6: how to decode the source's codes: the inverse of the curve the camera reported for it, else sRGB. */
        decode: CamDecode = CamDecode.SRGB,
        /** 1.4.2: the camera's ISO for [Look.darkChromaT] (0 = off). */
        iso: Int = 0,
        /** 1.5.0: highlight compression in stops ([AutoExposure.compress]): [0] is used with [gainOverride], else metered and written back. */
        compIo: FloatArray? = null,
        /** 1.5.48: graduated ND, as the preview showed it, and the turn from these pixels to the preview's frame. */
        gnd: Gnd? = null, gndRotation: Int = 0,
        /** 1.5.72: bloom / mist filters, as on screen. */
        diffuse: List<Diffuse> = emptyList(),
    ): Float {
        val dl = decode.lin; val de = decode.enc
        val calibrate0 = !cal.isIdentity
        val wbShift = warmOverride ?: if (!autoWb || AutoWb.strength <= 0f) 0f else {
            val step = 8
            val rgb = ArrayList<Float>()
            val c = FloatArray(3)
            for (y in 0 until h step step) for (x in 0 until w step step) {
                val p = pixels[y * w + x]
                val ri = (p shr 16) and 0xFF; val gi = (p shr 8) and 0xFF; val bi = p and 0xFF
                if (calibrate0) cal.apply(dl[0][ri], dl[1][gi], dl[2][bi], de[0][ri], de[1][gi], de[2][bi], c)
                else { c[0] = dl[0][ri]; c[1] = dl[1][gi]; c[2] = dl[2][bi] }
                rgb += c[0]; rgb += c[1]; rgb += c[2]
            }
            AutoWb.warmShift(rgb.toFloatArray(), rgb.size / 3, true)
        }
        warmOut?.set(0, wbShift)
        @Suppress("NAME_SHADOWING") val look = AutoWb.apply(look, wbShift)
        val wb = look.wbGains()
        val calibrate = !cal.isIdentity
        // Same metering as the preview: log-average of the (calibrated) linear image → middle grey.
        // 1.3.14: and the same noise floor taken out of a pushed dark frame (AutoExposure.blackFloor).
        var floor = FloatArray(3)
        val cmp = FloatArray(1)
        var evUsed = sceneEv
        if (gainOverride != null && compIo != null) cmp[0] = compIo[0]
        val gain = if (gainOverride != null) gainOverride else if (autoExposure) {
            val step = 8
            val rgbS = ArrayList<Float>()
            val c = FloatArray(3)
            for (y in 0 until h step step) for (x in 0 until w step step) {
                val p = pixels[y * w + x]
                val ri = (p shr 16) and 0xFF; val gi = (p shr 8) and 0xFF; val bi = p and 0xFF
                if (calibrate) cal.apply(dl[0][ri], dl[1][gi], dl[2][bi], de[0][ri], de[1][gi], de[2][bi], c)
                else { c[0] = dl[0][ri]; c[1] = dl[1][gi]; c[2] = dl[2][bi] }
                rgbS += c[0]; rgbS += c[1]; rgbS += c[2]
            }
            val rgb = rgbS.toFloatArray(); val n = rgb.size / 3
            var ev = sceneEv
            var g0 = AutoExposure.gainFromRgb(rgb, n, exposureRatio, ev, compOut = cmp)
            if (g0 / exposureRatio > 1f) { ev = AutoExposure.effectiveEv(sceneEv, g0 / exposureRatio); g0 = AutoExposure.gainFromRgb(rgb, n, exposureRatio, ev, compOut = cmp) }
            evUsed = ev
            floor = AutoExposure.blackFloor(rgb, n, g0 / exposureRatio)
            if (floor[0] > 0f || floor[1] > 0f || floor[2] > 0f) {
                for (i in 0 until n) for (k in 0..2) rgb[i * 3 + k] = max(rgb[i * 3 + k] - floor[k], 0f)
                AutoExposure.gainFromRgb(rgb, n, exposureRatio, ev, compOut = cmp)
            } else g0
        } else 1f
        val fl0 = floor[0]; val fl1 = floor[1]; val fl2 = floor[2]
        // 1.5.3: the look's exposure match to No look (LookMatch), as the preview's.
        val match = LookMatch.gain(lut, look, LookMatch.level(evUsed))
        val halo = if (look.halation > 0.001f) halationMap(pixels, w, h, FloatArray(3) { wb[it] * gain * match }, decode, look) else null
        if (gainOverride == null) compIo?.set(0, cmp[0])
        val hlOn = lut.film
        val dmap = diffuse.filter { it.on }.map { diffusionMap(it, pixels, w, h, decode, cal, floor, FloatArray(3) { k -> wb[k] * gain * match }, hlOn) }
        val proc = LookProcessor(lut, look, seed, w, h, halo, p3, grainShortSide).also { it.comp = cmp[0]; it.match = match; it.gnd = gnd?.mapper(w, h, gndRotation); it.diff = dmap }
        val darkT = Look.darkChromaT(iso)
        if (proc.edgeP != null) proc.edge = EdgeEffects.build(w, h) { x, y, out ->
            val p = pixels[y * w + x]
            val ri = (p shr 16) and 0xFF; val gi = (p shr 8) and 0xFF; val bi = p and 0xFF
            val c = FloatArray(3)
            var lr = decode.decode(0, ri.toFloat()); var lg = decode.decode(1, gi.toFloat()); var lb = decode.decode(2, bi.toFloat())
            if (darkT > 0f) {
                val yy = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb
                val k = Look.darkChroma(yy, darkT)
                if (k < 1f) { lr = yy + (lr - yy) * k; lg = yy + (lg - yy) * k; lb = yy + (lb - yy) * k }
            }
            if (hlOn) { highlights(lr, lg, lb, c); lr = c[0]; lg = c[1]; lb = c[2] }
            if (calibrate) { cal.apply(lr, lg, lb, de[0][ri], de[1][gi], de[2][bi], c); lr = c[0]; lg = c[1]; lb = c[2] }
            proc.light(max(lr - fl0, 0f) * gain, max(lg - fl1, 0f) * gain, max(lb - fl2, 0f) * gain, dl[0][ri], dl[1][gi], dl[2][bi], x, y, out)
            proc.edgeDensityOfLight(out)
        }
        parallelRows(h) { y0, y1 ->
            val f = FloatArray(3)
            val c = FloatArray(3)
            for (y in y0 until y1) {
                var idx = y * w
                for (x in 0 until w) {
                    val p = pixels[idx]
                    val ri = (p shr 16) and 0xFF
                    val gi = (p shr 8) and 0xFF
                    val bi = p and 0xFF
                    // Linear values from the 8-bit source, dithered by half a step (only matters once the gain stretches them).
                    var lr = decode.decode(0, ri + dither(x + 7, y + 3, 3) * DITHER_IN)
                    var lg = decode.decode(1, gi + dither(x + 7, y + 3, 4) * DITHER_IN)
                    var lb = decode.decode(2, bi + dither(x + 7, y + 3, 5) * DITHER_IN)
                    if (darkT > 0f) {
                        val y = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb
                        val k = Look.darkChroma(y, darkT)
                        if (k < 1f) { lr = y + (lr - y) * k; lg = y + (lg - y) * k; lb = y + (lb - y) * k }
                    }
                    if (hlOn) {
                        highlights(lr, lg, lb, c)
                        lr = c[0]; lg = c[1]; lb = c[2]
                    }
                    // The original side of a strength blend stays exactly the source pixel.
                    val or0 = dl[0][ri]; val og0 = dl[1][gi]; val ob0 = dl[2][bi]
                    pixels[idx] = if (calibrate) {
                        cal.apply(lr, lg, lb, de[0][ri], de[1][gi], de[2][bi], c)
                        proc.shade(max(c[0] - fl0, 0f) * gain, max(c[1] - fl1, 0f) * gain, max(c[2] - fl2, 0f) * gain, or0, og0, ob0, x, y, f)
                    } else proc.shade(max(lr - fl0, 0f) * gain, max(lg - fl1, 0f) * gain, max(lb - fl2, 0f) * gain, or0, og0, ob0, x, y, f)
                    idx++
                }
            }
        }
        return gain
    }

    // ---------- grain ----------

    private fun hash(ix: Int, iy: Int, seed: Int): Float {
        var h = ix * 374761393 + iy * 668265263 + seed * 1274126177
        h = (h xor (h ushr 13)) * 1274126177
        h = h xor (h ushr 16)
        return (h and 0xFFFFFF) / 16777216f - 0.5f
    }

    fun valueNoise(x: Float, y: Float, seed: Int): Float {
        val ix = x.toInt()
        val iy = y.toInt()
        val fx = x - ix
        val fy = y - iy
        val a = hash(ix, iy, seed)
        val b = hash(ix + 1, iy, seed)
        val c = hash(ix, iy + 1, seed)
        val d = hash(ix + 1, iy + 1, seed)
        val top = a + (b - a) * fx
        val bot = c + (d - c) * fx
        return top + (bot - top) * fy
    }

    // ---------- 1.5.72: diffusion filters ----------

    /** Bloom / mist maps from 8-bit pixels: every 2nd pixel, decoded, highlight-stretched and calibrated as the main loop, then × [wbGain]. */
    fun diffusionMap(d: Diffuse, pixels: IntArray, w: Int, h: Int, decode: CamDecode, cal: Calibration, floor: FloatArray, wbGain: FloatArray, hlOn: Boolean): DiffMap {
        val dl = decode.lin; val de = decode.enc
        val calibrate = !cal.isIdentity
        val c = FloatArray(3)
        return Diffuse.map(d, (w + 1) / 2, (h + 1) / 2, 2, w, h) { cx, cy, out ->
            val p = pixels[(cy * 2) * w + cx * 2]
            val ri = (p shr 16) and 0xFF; val gi = (p shr 8) and 0xFF; val bi = p and 0xFF
            var lr = dl[0][ri]; var lg = dl[1][gi]; var lb = dl[2][bi]
            if (hlOn) { highlights(lr, lg, lb, c); lr = c[0]; lg = c[1]; lb = c[2] }
            if (calibrate) { cal.apply(lr, lg, lb, de[0][ri], de[1][gi], de[2][bi], c); lr = c[0]; lg = c[1]; lb = c[2] }
            out[0] = max(lr - floor[0], 0f) * wbGain[0]
            out[1] = max(lg - floor[1], 0f) * wbGain[1]
            out[2] = max(lb - floor[2], 0f) * wbGain[2]
        }
    }

    // ---------- halation ----------

    /**
     * 1.5.79: one blurred map per film layer (R, G, B), each with its own spread ([Look.halSpread]); [data] holds the
     * three planes one after another.
     */
    class HaloMap(val data: FloatArray, val mw: Int, val mh: Int, val factor: Int) {
        private val plane = mw * mh
        fun sample(x: Float, y: Float, out: FloatArray) {
            val fx = ((x + 0.5f) / factor - 0.5f).coerceIn(0f, (mw - 1).toFloat())
            val fy = ((y + 0.5f) / factor - 0.5f).coerceIn(0f, (mh - 1).toFloat())
            val x0 = min(fx.toInt(), mw - 2).coerceAtLeast(0)
            val y0 = min(fy.toInt(), mh - 2).coerceAtLeast(0)
            val tx = fx - x0
            val ty = fy - y0
            val x1 = if (mw > 1) 1 else 0
            val y1 = if (mh > 1) mw else 0
            for (c in 0..2) {
                val i = c * plane + y0 * mw + x0
                val top = data[i] + (data[i + x1] - data[i]) * tx
                val bot = data[i + y1] + (data[i + y1 + x1] - data[i + y1]) * tx
                out[c] = top + (bot - top) * ty
            }
        }
    }

    /** Thresholded highlight luminance from 8-bit pixels, downsampled ×8, then blurred. */
    fun halationMap(pixels: IntArray, w: Int, h: Int, wb: FloatArray, decode: CamDecode = CamDecode.SRGB, look: Look = Look()): HaloMap {
        val dl = decode.lin
        val f = 8
        val mw = (w + f - 1) / f
        val mh = (h + f - 1) / f
        val m = FloatArray(mw * mh)
        val cnt = IntArray(mw * mh)
        for (y in 0 until h step 2) {
            val my = y / f
            for (x in 0 until w step 2) {
                val p = pixels[y * w + x]
                val hs = look.halSrc
                val lum = hs[0] * dl[0][(p shr 16) and 0xFF] * wb[0] +
                    hs[1] * dl[1][(p shr 8) and 0xFF] * wb[1] +
                    hs[2] * dl[2][p and 0xFF] * wb[2]
                val k = my * mw + x / f
                m[k] += max(min(lum, Look.HAL_CLIP) - Look.HAL_THRESHOLD, 0f)
                cnt[k]++
            }
        }
        for (i in m.indices) if (cnt[i] > 0) m[i] /= cnt[i]
        return blurHalo(m, mw, mh, f, min(w, h), look.halSpread)
    }

    /** Box radius (map cells) of each layer's blur; the preview uses the same ([FilmRenderer]). */
    fun haloRadii(shortSide: Int, factor: Int, spread: FloatArray): IntArray =
        IntArray(3) { max(1, (Look.HAL_SIGMA * spread[it] * shortSide / factor).roundToInt()) }

    /**
     * Gaussian-ish blur (3 box passes) of a thresholded highlight map sampled every [factor] pixels, once per film layer
     * with that layer's spread (1.5.79, [Look.halSpread]).
     */
    fun blurHalo(m: FloatArray, mw: Int, mh: Int, factor: Int, shortSide: Int, spread: FloatArray = Look.HAL_SPREAD): HaloMap {
        val radii = haloRadii(shortSide, factor, spread)
        val n = m.size
        val out = FloatArray(3 * n)
        val a = FloatArray(n)
        val tmp = FloatArray(n)
        for (c in 0..2) {
            m.copyInto(a)
            repeat(3) {
                boxH(a, tmp, mw, mh, radii[c])
                boxV(tmp, a, mw, mh, radii[c])
            }
            a.copyInto(out, c * n)
        }
        return HaloMap(out, mw, mh, factor)
    }

    internal fun boxH(src: FloatArray, dst: FloatArray, w: Int, h: Int, r: Int) {
        val norm = 1f / (2 * r + 1)
        for (y in 0 until h) {
            val o = y * w
            var acc = 0f
            for (k in -r..r) acc += src[o + k.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                dst[o + x] = acc * norm
                acc += src[o + (x + r + 1).coerceAtMost(w - 1)] - src[o + (x - r).coerceAtLeast(0)]
            }
        }
    }

    internal fun boxV(src: FloatArray, dst: FloatArray, w: Int, h: Int, r: Int) {
        val norm = 1f / (2 * r + 1)
        for (x in 0 until w) {
            var acc = 0f
            for (k in -r..r) acc += src[k.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                dst[y * w + x] = acc * norm
                acc += src[(y + r + 1).coerceAtMost(h - 1) * w + x] - src[(y - r).coerceAtLeast(0) * w + x]
            }
        }
    }
}
