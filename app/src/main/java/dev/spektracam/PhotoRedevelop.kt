package dev.spektracam

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.random.Random

/**
 * 1.5.101 (Tom: develop older photos again with another look): a DNG Safelight kept, developed again through
 * [RawDeveloper] with any look, white balance and exposure, and saved as a new JPEG next to the original. The original
 * JPEG and the DNG are never changed.
 */
object PhotoRedevelop {
    private const val TAG = "PhotoRedevelop"

    /** One saved DNG and what belongs to it. */
    class Item(
        val dng: Uri, val name: String, val stamp: String, val takenAt: Long,
        /** The photo Safelight saved at capture (for "as shot" and the thumbnail), if it is still there. */
        val jpeg: Uri?, val jpegW: Int, val jpegH: Int,
        /** The .xmp sidecar beside the DNG, if any. */
        val xmp: Uri?,
    ) {
        /** Look the photo was taken with (from the sidecar), read on demand. */
        @Volatile var shotLook: String? = null
        /** 1.5.206: that look's settings. */
        @Volatile var shotRecipe: Recipe? = null
    }

    /** White balance for the new development. [kelvin] only for [KELVIN]. */
    data class Wb(val mode: Int, val kelvin: Int = 5500) {
        companion object {
            const val AS_SHOT = 0
            const val AUTO = 1
            const val KELVIN = 2
        }
    }

    /** As at capture: Auto, Custom first, then the presets with their nominal Kelvin (MainActivity.presetKelvin). */
    val WB_CHOICES: List<Pair<String, Wb>> = listOf(
        "As shot" to Wb(Wb.AS_SHOT), "Auto" to Wb(Wb.AUTO), "Custom" to Wb(Wb.KELVIN, 5500),
        "Tungsten" to Wb(Wb.KELVIN, 3200), "Fluorescent" to Wb(Wb.KELVIN, 4000), "Daylight" to Wb(Wb.KELVIN, 5500),
        "Cloudy" to Wb(Wb.KELVIN, 6500), "Shade" to Wb(Wb.KELVIN, 7500),
    )

    private val STAMP = Regex("SPK_(\\d{8}_\\d{6})")

    /** Every DNG Safelight saved (Documents/Safelight, or Pictures/Safelight where the media store refused Documents), newest first. */
    fun list(ctx: Context): List<Item> {
        val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val dngs = ArrayList<Triple<Uri, String, Long>>()
        val xmps = HashMap<String, Uri>()
        try {
            ctx.contentResolver.query(files,
                arrayOf(MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.DISPLAY_NAME, MediaStore.Files.FileColumns.DATE_ADDED),
                "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE 'SPK%' AND (${MediaStore.Files.FileColumns.RELATIVE_PATH} = ? OR ${MediaStore.Files.FileColumns.RELATIVE_PATH} = ?)",
                arrayOf("Documents/Safelight/", "Pictures/Safelight/"), "${MediaStore.Files.FileColumns.DATE_ADDED} DESC")?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    val uri = ContentUris.withAppendedId(files, c.getLong(0))
                    when {
                        name.endsWith(".dng.xmp", true) -> xmps[name.dropLast(4).lowercase()] = uri
                        name.endsWith(".dng", true) -> dngs += Triple(uri, name, c.getLong(2))
                    }
                }
            }
        } catch (e: Exception) { Log.w(TAG, "DNG query", e) }
        // The photos saved with them: SPK_<stamp>_<base>.jpg (not the phone's own _phone.jpg).
        val jpegs = HashMap<String, Triple<Uri, Int, Int>>()
        try {
            val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            ctx.contentResolver.query(images,
                arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.WIDTH, MediaStore.Images.Media.HEIGHT),
                "${MediaStore.Images.Media.DISPLAY_NAME} LIKE 'SPK%' AND ${MediaStore.Images.Media.RELATIVE_PATH} = ?", arrayOf("Pictures/Safelight/"),
                "${MediaStore.Images.Media.DATE_ADDED} ASC")?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    if (!name.endsWith(".jpg", true) || name.contains("_phone")) continue
                    val st = STAMP.find(name)?.groupValues?.get(1) ?: continue
                    // The first one saved for a stamp is the capture's own (redeveloped copies come later).
                    if (st !in jpegs) jpegs[st] = Triple(ContentUris.withAppendedId(images, c.getLong(0)), c.getInt(2), c.getInt(3))
                }
            }
        } catch (e: Exception) { Log.w(TAG, "JPEG query", e) }
        val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        return dngs.map { (uri, name, added) ->
            val st = STAMP.find(name)?.groupValues?.get(1) ?: ""
            val taken = try { fmt.parse(st)?.time } catch (_: Exception) { null } ?: added * 1000
            val j = jpegs[st]
            Item(uri, name, st, taken, j?.first, j?.second ?: 0, j?.third ?: 0, xmps[name.lowercase()])
        }
    }

    /** The look name in the sidecar (spk:LookName), or null. */
    fun shotLook(ctx: Context, item: Item): String? {
        item.shotLook?.let { return it }
        val u = item.xmp ?: return null
        return try {
            val text = ctx.contentResolver.openInputStream(u)?.use { String(it.readBytes(), Charsets.UTF_8) } ?: return null
            Regex("spk:LookName=\"([^\"]*)\"").find(text)?.groupValues?.get(1)
                ?.replace("&quot;", "\"")?.replace("&lt;", "<")?.replace("&gt;", ">")?.replace("&apos;", "'")?.replace("&amp;", "&")
                ?.also { item.shotLook = it; item.shotRecipe = Recipe.decode(Regex("spk:Recipe=\"([^\"]*)\"").find(text)?.groupValues?.get(1)) }
        } catch (e: Exception) { null }
    }

    fun readDng(ctx: Context, item: Item): DngReader.Dng {
        val bytes = ctx.contentResolver.openInputStream(item.dng)?.use { it.readBytes() } ?: throw DngReader.Unsupported("Can't open ${item.name}")
        return DngReader.read(bytes)
    }

    /** The neutral (camera RGB, G = 1) the chosen white balance develops for. */
    fun neutralFor(dng: DngReader.Dng, frame: RawFrame, wb: Wb): FloatArray = when (wb.mode) {
        Wb.AUTO -> RawNeutral.estimate(frame, dng.neutral)
        Wb.KELVIN -> SensorColor.neutralFor(dng.cm1, dng.cm2, dng.ill1, dng.ill2, wb.kelvin.toFloat(), 0f) ?: dng.neutral
        else -> dng.neutral
    }

    /**
     * Develops [dng] with [recipe] at [ev] (stops on the metered exposure) and [wb]. [bin] 1 = full size (saving), 2 or 4 =
     * quick preview, 8 = for measuring brightness. [ratio] crops to the original photo's shape (long:short), 0 = keep the sensor's 4:3.
     */
    suspend fun develop(
        ctx: Context, dng: DngReader.Dng, recipe: Recipe, ev: Float, wb: Wb, bin: Int, ratio: Float, p3: Boolean,
        bloomSize: Int, mistSize: Int, crystalPref: Boolean, progress: ((Float) -> Unit)? = null,
    ): Bitmap {
        val src = DngReader.binned(dng.frame, bin)
        val frame = dng.withNeutral(neutralFor(dng, src, wb), src)
        val lk = recipe.simLook(ev)
        val iso = (dng.iso ?: 100).toFloat()
        val dk = lk.copy(grain = lk.grain * Look.isoGrain(iso, lk.filmIso))
        val lut = Luts.get(ctx, recipe.base, p3, recipe.paper)
        val sceneEv = dng.exposureNs?.let { e -> dng.iso?.let { i -> AutoExposure.sceneEv(e, i, dng.fNumber ?: 2.2f) } } ?: Float.NaN
        val diffuse = listOfNotNull(
            recipe.bloom.takeIf { it > 0 }?.let { Diffuse("bloom", it / 100f, bloomSize) },
            recipe.mist.takeIf { it > 0 }?.let { Diffuse("mist", it / 100f, mistSize) })
        // Crystals are slow (minutes at full size): the quick preview uses the fast grain.
        val crystal = crystalPref && bin <= 1
        val res = RawDeveloper.develop(frame, lut, dk, Random.nextInt(), null, 0, 0,
            autoExposure = true, exposureRatio = 1f, p3 = p3, rotation = dng.rotation, mirror = dng.mirror, sceneEv = sceneEv,
            autoWb = wb.mode != Wb.KELVIN,
            sharpen = lk.sharpen * Sharpen.rawIsoScale(iso), nrKeep = LumaDenoise.keepForIso(iso), iso = iso,
            diffuse = diffuse, crystal = crystal, crystalBw = recipe.base in BW_STOCKS, crystalStock = recipe.base, progress = progress)
        if (!res.lumaSharpened) Sharpen.apply(res.pixels, res.width, res.height, lk.sharpen * Sharpen.isoScale(iso), lk.sharpenRadius)
        val bm = Bitmap.createBitmap(res.width, res.height, Bitmap.Config.ARGB_8888, false,
            ColorSpace.get(if (p3) ColorSpace.Named.DISPLAY_P3 else ColorSpace.Named.SRGB))
        bm.setPixels(res.pixels, 0, res.width, 0, 0, res.width, res.height)
        if (ratio <= 0f) return bm
        val r = Frames.cropRect(bm.width, bm.height, ratio)
        if (r[2] == bm.width && r[3] == bm.height) return bm
        return Bitmap.createBitmap(bm, r[0], r[1], r[2], r[3]).also { if (it !== bm) bm.recycle() }
    }

    /**
     * 1.5.191: the exposure at which [recipe] comes out as bright as the photo Safelight saved ([BrightnessMatch]), or null
     * when there is none to compare with, or it shows another part of the picture (zoomed: far fewer pixels than the RAW).
     */
    suspend fun matchEv(ctx: Context, item: Item, dng: DngReader.Dng, recipe: Recipe, wb: Wb): Float? {
        val u = item.jpeg ?: return null
        if (maxOf(item.jpegW, item.jpegH) < 0.8f * maxOf(dng.frame.w, dng.frame.h)) return null
        val ref = try {
            ctx.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 8; inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB) }) }
        } catch (e: Exception) { null } ?: return null
        val tones = BrightnessMatch.tones(ref); ref.recycle()
        val plain = recipe.copy(grain = 0, bloom = 0, mist = 0)
        return BrightnessMatch.solve(tones) { ev ->
            val bm = develop(ctx, dng, plain, ev, wb, 8, ratioOf(item), false, 1, 1, false)
            BrightnessMatch.tones(bm).also { bm.recycle() }
        }
    }

    /** Long:short of the original photo, so the new one has the same frame (0 = unknown, keep 4:3). */
    fun ratioOf(item: Item): Float =
        if (item.jpegW > 0 && item.jpegH > 0) maxOf(item.jpegW, item.jpegH).toFloat() / minOf(item.jpegW, item.jpegH) else 0f

    /** File-name part for a look: letters and digits only, lower case. */
    fun slug(name: String): String = name.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "").take(24).ifEmpty { "look" }

    /** Saves [bm] as SPK_<stamp>_<look>.jpg in Pictures/Safelight, dated like the original. */
    fun save(ctx: Context, item: Item, dng: DngReader.Dng, bm: Bitmap, lookName: String, recipe: Recipe, wbName: String, evThirds: Int, quality: Int, matched: Float? = null): Uri {
        val name = "SPK_${item.stamp.ifEmpty { "photo" }}_${slug(lookName)}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Safelight")
            put(MediaStore.Images.Media.IS_PENDING, 1)
            put(MediaStore.Images.Media.DATE_TAKEN, item.takenAt)
        }
        val cr = ctx.contentResolver
        val uri = cr.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values) ?: error("MediaStore insert failed")
        try {
            cr.openOutputStream(uri)!!.use { bm.compress(Bitmap.CompressFormat.JPEG, quality, it) }
            try {
                cr.openFileDescriptor(uri, "rw")!!.use { pfd ->
                    val ex = ExifInterface(pfd.fileDescriptor)
                    dng.iso?.let { ex.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it.toString()) }
                    dng.exposureNs?.let { ex.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (it / 1e9).toString()) }
                    dng.fNumber?.let { ex.setAttribute(ExifInterface.TAG_F_NUMBER, it.toString()) }
                    val dt = dng.dateTime ?: SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(java.util.Date(item.takenAt))
                    ex.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, dt)
                    ex.setAttribute(ExifInterface.TAG_DATETIME, dt)
                    ex.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                    ex.setAttribute(ExifInterface.TAG_SOFTWARE, "Safelight ${MainActivity.VERSION} (spektrafilm 0.3.4 film data)")
                    val base = baseById(recipe.base)
                    ex.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, "$lookName · base ${base.name} · redeveloped from ${item.name} · " +
                        "EV ${Look.evLabel(evThirds / 3f)}${matched?.let { " (matched ${Look.evLabel(it)})" } ?: ""} · WB $wbName · ${Recipe.shareCode(lookName, recipe)}" +
                        if (base.film) " — simulated with spektrafilm by Andrea Volpato (CC BY-SA 4.0)" else "")
                    ex.saveAttributes()
                }
            } catch (e: Exception) { Log.w(TAG, "EXIF", e) }
            cr.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            try { cr.delete(uri, null, null) } catch (_: Exception) {}
            throw e
        }
        return uri
    }
}
