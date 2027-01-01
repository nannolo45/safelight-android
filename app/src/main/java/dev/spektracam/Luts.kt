package dev.spektracam

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Loads base LUTs (film from assets, others generated) and renders small previews of a recipe. */
object Luts {
    /** 1.5.194: only the stocks used last stay in memory (about 1 MB each; browsing the looks used to keep every one). */
    private const val KEEP = 12
    private val cache = object : LinkedHashMap<String, Lut>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Lut>?) = size > KEEP
    }

    /** 1.3.9 film finish: "scan" (a lab scan: paper black and white set by the scanner) or "print" (the optical print as is). */
    const val FINISH_SCAN = "scan"
    const val FINISH_PRINT = "print"
    @Volatile var finish = FINISH_SCAN

    fun finishFrom(prefs: android.content.SharedPreferences): String =
        if (prefs.getString("filmFinish", FINISH_SCAN) == FINISH_PRINT) FINISH_PRINT else FINISH_SCAN

    /** Asset path of a film stock's LUT (baked by tools/lutbake). */
    fun assetPath(id: String, p3: Boolean, fin: String = finish) = "film/$fin/${if (p3) "p3" else "srgb"}/$id.lut"

    /** 1.5.117: asset path of a stock's print table on another paper ([paperFor]). */
    fun paperPath(id: String, paper: String, p3: Boolean, fin: String = finish) = "film/$fin/${if (p3) "p3" else "srgb"}/paper/$paper/$id.lut"

    suspend fun get(context: Context, baseId: String, p3: Boolean = false, paper: Int = 0): Lut = withContext(Dispatchers.IO) {
        val base = baseById(baseId)
        val fin = finish
        val alt = if (base.film) paperFor(base.id, paper) else null
        val key = base.id + (if (p3) "_p3" else "") + (if (base.film) "_$fin" else "") + (if (alt != null) "_$alt" else "")
        val lut = synchronized(cache) { cache[key] } ?: run {
            if (alt != null) {
                // 1.5.117: the stock's own negative, printed on [alt].
                val own = get(context, base.id, p3, 0)
                val pr = context.assets.open(paperPath(base.id, alt, p3, fin)).use { Lut.parsePaper(it) }
                Lut(own.size, own.data, film = true, print = pr, dMin = own.dMin, dMax = own.dMax)
            } else if (base.film) context.assets.open(assetPath(base.id, p3, fin)).use { Lut.parseBin(it) }
            else BaseLuts.generate(base.id, p3)
        }.also { synchronized(cache) { cache[key] = it } }
        lut
    }

    /**
     * Develop [src] (a phone JPEG decoded as sRGB) through [recipe] exactly like the JPEG path of a
     * capture, at the bitmap's size. Sharpening is scaled to the size (it was tuned for full resolution).
     */
    suspend fun render(context: Context, src: Bitmap, recipe: Recipe, ev: Float, cal: Calibration, fullWidth: Int, sceneEv: Float = Float.NaN, decode: CamDecode = CamDecode.SRGB): IntArray =
        renderWithGain(context, src, recipe, ev, cal, fullWidth, sceneEv = sceneEv, decode = decode).first

    /**
     * As [render], also returning the exposure gain used. Pass [gain] and [fullShortSide] to render a
     * full-resolution crop exactly like the whole photo (same exposure and grain size, no vignette).
     */
    suspend fun renderWithGain(
        context: Context, src: Bitmap, recipe: Recipe, ev: Float, cal: Calibration, fullWidth: Int,
        gain: Float? = null, fullShortSide: Int? = null,
        /** How bright the photo's scene was (EV at ISO 100), so a dim scene renders as dim as the photo did. */
        sceneEv: Float = Float.NaN,
        /** A crop rendered like its full image: the full image's white balance correction. */
        warm: Float? = null,
        /** 1.3.7: how the source's codes decode (a Lab sample's saved camera curve), else sRGB. */
        decode: CamDecode = CamDecode.SRGB,
        /** 1.5.0: highlight compression: read with [gain], else written ([AutoExposure.compress]). */
        compIo: FloatArray? = null,
    ): Triple<IntArray, Float, Float> {
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val look = recipe.toLook(ev).let { if (fullShortSide != null) it.copy(vignette = 0f) else it }
        val warmOut = FloatArray(1)
        val lut = get(context, recipe.base, paper = recipe.paper)
        val g = Developer.processPixels(px, w, h, lut, look, 7, cal, false, autoExposure = true,
            gainOverride = gain, grainShortSide = fullShortSide ?: minOf(w, h), sceneEv = sceneEv,
            autoWb = true, warmOverride = warm, warmOut = warmOut, decode = decode, compIo = compIo)
        val scale = w / fullWidth.toFloat().coerceAtLeast(1f)
        Sharpen.apply(px, w, h, look.sharpen * minOf(1f, scale * 2f), maxOf(1f, look.sharpenRadius * scale))
        return Triple(px, g, warmOut[0])
    }
}
