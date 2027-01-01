package dev.spektracam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.Matrix

/** 1.5.206: pictures of a saved photo ([ShotStore]), for the gallery, the lab and development alike (taken out of MainActivity). */
object ShotPicture {
    private val SRGB = ColorSpace.get(ColorSpace.Named.SRGB)
    private val P3 = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)

    fun upright(src: Bitmap, rotation: Int, mirror: Boolean): Bitmap {
        if (rotation == 0 && !mirror) return src
        val m = Matrix().apply {
            postRotate(rotation.toFloat())
            if (mirror) postScale(-1f, 1f)
        }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true).also { if (it !== src) src.recycle() }
    }

    /** Centre-crop an upright bitmap to the chosen frame shape (the RAW/DNG and Lab sample stay full-frame). */
    fun crop(src: Bitmap, ratio: Float): Bitmap {
        val r = Frames.cropRect(src.width, src.height, ratio)
        if (r[2] == src.width && r[3] == src.height) return src
        return Bitmap.createBitmap(src, r[0], r[1], r[2], r[3]).also { if (it !== src) src.recycle() }
    }

    fun bitmap(pixels: IntArray, w: Int, h: Int, p3: Boolean): Bitmap =
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888, false, if (p3) P3 else SRGB).apply { setPixels(pixels, 0, w, 0, 0, w, h) }

    /** How bright the scene was (from the metered exposure, before any manual change), EV. */
    fun sceneEv(shot: CameraController.Shot, fNumber: Float): Float = shot.exposureNs?.let { e -> shot.iso?.let { i ->
        AutoExposure.sceneEv((e / shot.exposureRatio.toDouble().coerceAtLeast(1e-6)).toLong(), i, fNumber) + shot.compEv } } ?: Float.NaN

    /** One RAW frame through the film: the finished photo, or a small one of it ([quick]) with the same settings. */
    suspend fun raw(
        raw: RawFrame, shot: CameraController.Shot, recipe: Recipe, lk: Look, dk: Look, lut: Lut, seed: Int, sceneEv: Float,
        p3: Boolean, autoWb: Boolean, sensorTurn: Int,
        effective: Float, match: Boolean, crystal: Boolean, drop: Boolean, report: Boolean = true,
    ): RawDeveloper.Result {
        // 1.5.146: no phone JPEG (the camera never sent it): nothing to match the brightness against.
        val small = if (!match || shot.jpeg.isEmpty()) null else BitmapFactory.decodeByteArray(shot.jpeg, 0, shot.jpeg.size, BitmapFactory.Options().apply {
            inSampleSize = 8
            inPreferredColorSpace = SRGB
        })
        val jw = small?.width ?: 0
        val jh = small?.height ?: 0
        val jpx = IntArray(jw * jh).also { px -> small?.getPixels(px, 0, jw, 0, 0, jw, jh); small?.recycle() }
        val lum = FloatArray(jpx.size) { i ->
            val p = jpx[i]
            val dl = (shot.decode ?: CamDecode.SRGB).lin
            0.2126f * dl[0][(p shr 16) and 0xFF] + 0.7152f * dl[1][(p shr 8) and 0xFF] + 0.0722f * dl[2][p and 0xFF]
        }
        val iso = ((shot.iso ?: 100) / effective).toFloat()
        return RawDeveloper.develop(raw, lut, dk, seed, if (small == null) null else lum, jw, jh, p3 = p3, rotation = shot.rotation, mirror = shot.mirror,
            autoExposure = true, exposureRatio = shot.exposureRatio * shot.meterBias, sceneEv = sceneEv, autoWb = autoWb, warmOverride = shot.warm,
            sharpen = lk.sharpen * Sharpen.rawIsoScale(iso), nrKeep = LumaDenoise.keepForIso(iso), iso = iso,
            gnd = shot.gnd, gndRotation = sensorTurn, diffuse = shot.diffuse,
            crystal = crystal, crystalBw = recipe.base in BW_STOCKS, crystalStock = recipe.base,
            progress = if (report) DevelopProgress::part else null, step = if (report) DevelopProgress::at else null, dropSamples = drop,
            check = if (drop && report) DevelopJobs::checkStop else null)
    }

    /** The phone's JPEG as a picture: with the shot's filters, upright, in the chosen frame, in its own colours; [sample] shrinks it. */
    fun phone(shot: CameraController.Shot, frameRatio: Float, sensorTurn: Int, sample: Int, look: Look): Bitmap {
        val bm = BitmapFactory.decodeByteArray(shot.jpeg, 0, shot.jpeg.size, BitmapFactory.Options().apply { inSampleSize = sample; inMutable = true }) ?: error("Couldn't decode capture")
        return crop(upright(PhoneFilters.apply(bm, shot.gnd, sensorTurn, shot.diffuse, look.response, look.responseAmt), shot.rotation, shot.mirror), frameRatio)
    }

    /**
     * 1.5.147 (Tom: "show the raws in the gallery until they are developed", to check framing and exposure): the photo at
     * 1/[bin] size, developed from its RAW like the finished one but without the slow crystal grain and the film border.
     * Call it with [DevelopJobs.queue] held: beside a development it doesn't fit in memory.
     */
    suspend fun quick(ctx: Context, job: ShotStore.Job, bin: Int = 2): Bitmap {
        val shot = job.shot; val recipe = job.recipe; val turn = job.cond.sensorOrientation
        if (recipe.phone && shot.jpeg.isNotEmpty()) return phone(shot, job.frameRatio, turn, bin, job.look)
        val lk = if (recipe.phone) recipe.simLook(job.look.ev).copy(response = job.look.response, responseAmt = job.look.responseAmt) else job.look
        val lut = Luts.get(ctx, recipe.base, job.p3, recipe.paper)
        val dk = lk.copy(grain = lk.grain * Look.isoGrain((shot.iso ?: 100).toFloat(), lk.filmIso))
        val ev = sceneEv(shot, job.cond.fNumber)
        val raw = shot.raw
        if (raw != null) {
            val small = DngReader.binned(raw.take(), bin); raw.drop()
            val res = raw(small, shot, recipe, lk, dk, lut, 1, ev, job.p3, job.cond.autoWb, turn, 1f, match = true, crystal = false, drop = true, report = false)
            return crop(bitmap(res.pixels, res.width, res.height, job.p3), job.frameRatio)
        }
        val small = BitmapFactory.decodeByteArray(shot.jpeg, 0, shot.jpeg.size, BitmapFactory.Options().apply {
            inSampleSize = bin; inPreferredConfig = Bitmap.Config.ARGB_8888; inPreferredColorSpace = SRGB }) ?: error("Couldn't decode capture")
        val w = small.width; val h = small.height
        val cal = Calibration.parse(ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE).getString(job.calKey, null))
        val px = Developer.develop(small, lut, dk, 1, cal, job.p3, shot.exposureRatio * shot.meterBias, ev,
            autoWb = job.cond.autoWb, decode = shot.decode ?: CamDecode.SRGB, warmOverride = shot.warm, iso = shot.iso ?: 0,
            gnd = shot.gnd, gndRotation = turn, diffuse = shot.diffuse)
        small.recycle()
        return crop(upright(bitmap(px, w, h, job.p3), shot.rotation, shot.mirror), job.frameRatio)
    }
}
