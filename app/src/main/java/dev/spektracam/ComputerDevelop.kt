package dev.spektracam

/** Developing a [ComputerJob]: the steps of a single RAW photo on the phone (MainActivity.developAndSave), without Android. */
object ComputerDevelop {
    class Picture(val pixels: IntArray, val w: Int, val h: Int)

    /**
     * The finished, upright and cropped picture. [lum]: linear brightness of the phone's JPEG at 1/8 size ([luminance]), or
     * null without one. [progress]: the step and how far the whole photo is, 0 … 1. [check] may throw to stop.
     */
    suspend fun develop(job: ComputerJob, lut: Lut, lum: FloatArray?, lumW: Int, lumH: Int, progress: (DevelopStep, Float) -> Unit = { _, _ -> }, check: (() -> Unit)? = null): Picture {
        job.switches.set()
        val lk = job.look; val recipe = job.recipe
        val dk = lk.copy(grain = lk.grain * Look.isoGrain((job.iso ?: 100).toFloat(), lk.filmIso))
        val iso = (job.iso ?: 100).toFloat()
        var at = DevelopStep.READ
        fun tell(s: DevelopStep, f: Float) { val a = if (job.crystal) s.crystalFrom else s.from; val b = if (job.crystal) s.crystalTo else s.to; progress(s, a + (b - a) * f.coerceIn(0f, 1f)) }
        tell(at, 0f)
        val res = RawDeveloper.develop(job.raw.take(), lut, dk, job.seed, lum, lumW, lumH, p3 = job.p3, rotation = job.rotation, mirror = job.mirror,
            autoExposure = true, exposureRatio = job.exposureRatio * job.meterBias, sceneEv = job.sceneEv, autoWb = job.autoWb, warmOverride = job.warm,
            sharpen = lk.sharpen * Sharpen.rawIsoScale(iso), nrKeep = LumaDenoise.keepForIso(iso), iso = iso,
            gnd = job.gnd, gndRotation = job.sensorOrientation, diffuse = job.diffuse,
            crystal = job.crystal, crystalBw = recipe.base in BW_STOCKS, crystalStock = recipe.base,
            progress = { tell(at, it) }, step = { at = it; tell(it, 0f) }, dropSamples = true, check = check)
        if (!res.lumaSharpened) Sharpen.apply(res.pixels, res.width, res.height, lk.sharpen * Sharpen.isoScale(iso), lk.sharpenRadius)
        val pic = crop(Picture(res.pixels, res.width, res.height), job.frameRatio)
        val out = border(job, pic, lut, dk)
        tell(DevelopStep.SAVE, 0f)
        return out
    }

    fun crop(p: Picture, ratio: Float): Picture {
        val r = Frames.cropRect(p.w, p.h, ratio)
        if (r[2] == p.w && r[3] == p.h) return p
        val o = IntArray(r[2] * r[3])
        for (y in 0 until r[3]) System.arraycopy(p.pixels, (r[1] + y) * p.w + r[0], o, y * r[2], r[2])
        return Picture(o, r[2], r[3])
    }

    private suspend fun border(job: ComputerJob, p: Picture, lut: Lut, dk: Look): Picture {
        if (job.border == FilmBorder.OFF) return p
        val s = FilmBorder.size(job.border, p.w, p.h)
        val proc = LookProcessor(lut, dk.copy(vignette = 0f, halation = 0f), job.seed, s[0], s[1], null, job.p3, minOf(p.w, p.h))
        val scratch = ThreadLocal.withInitial { FloatArray(3) }
        val out = FilmBorder.apply(p.pixels, p.w, p.h, job.border, FilmBorder.label(job.recipe.base), job.frameNo, isSlide(job.recipe.base)) { l, x, y -> proc.shade(l, l, l, l, l, l, x, y, scratch.get()!!) }
        return Picture(out, s[0], s[1])
    }

    /** Linear brightness of sRGB pixels with the camera's decode, as [ShotPicture.raw] measures the phone's JPEG. */
    fun luminance(px: IntArray, decode: CamDecode?): FloatArray {
        val dl = (decode ?: CamDecode.SRGB).lin
        return FloatArray(px.size) { i -> val p = px[i]; 0.2126f * dl[0][(p shr 16) and 0xFF] + 0.7152f * dl[1][(p shr 8) and 0xFF] + 0.0722f * dl[2][p and 0xFF] }
    }
}
