package dev.spektracam

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 1.5.213 (Tom, 2 Jan: a viewing app for photos and videos, since the stock one can't handle RAW, JPEG, HEVC and different
 * looks of one photo; he picked "one tile per shot"): everything on the phone as shots. A shot is all files of one press
 * of the shutter: its looks, its RAW, the phone's own picture, a film clip and its RAW negative, and the small files beside them.
 */
class GalleryFile(
    val uri: Uri, val name: String, val path: String, val mime: String, val kind: Kind, val takenAt: Long, val size: Long,
    val w: Int = 0, val h: Int = 0, val durationMs: Long = 0, /** Made by Safelight: it may change the file without asking. */ val own: Boolean = true,
    /** In Android's image or video collection (a question to Android about it is possible). */ val media: Boolean = true,
    /** In the bin: when Android deletes it for good (ms), 0 = not in the bin. */ val expires: Long = 0,
) {
    enum class Kind { LOOK, CLIP, PHONE, RAW, NEGATIVE, FRAME, SIDE }
    val isVideo get() = kind == Kind.CLIP || kind == Kind.NEGATIVE
    /** Something to look at (the single frames of a night shot and the side files aren't). */
    val viewable get() = kind != Kind.FRAME && kind != Kind.SIDE
    override fun equals(other: Any?) = other is GalleryFile && other.uri == uri
    override fun hashCode() = uri.hashCode()
}

class Shot(val key: String, val takenAt: Long, val files: List<GalleryFile>, /** Still to be developed: its folder in [ShotStore]. */ val waiting: File? = null) {
    /** What the viewer shows, in the order of its strip. */
    val versions = files.filter { it.viewable }
    val own get() = files.isEmpty() || files.any { it.own || GalleryShots.STAMP.find(it.name) != null }
    val hasRaw get() = files.any { it.kind == GalleryFile.Kind.RAW || it.kind == GalleryFile.Kind.NEGATIVE }
    val video get() = versions.firstOrNull { it.isVideo }
    val looks get() = versions.count { it.kind == GalleryFile.Kind.LOOK || it.kind == GalleryFile.Kind.CLIP }
    val size get() = files.sumOf { it.size }
}

object GalleryShots {
    private const val TAG = "GalleryShots"
    val STAMP = Regex("^(SPK|SFL|SFN)_(\\d{8}_\\d{6})")
    private val RAW_EXT = setOf("dng", "nef", "cr2", "cr3", "arw", "raf", "orf", "rw2")
    /** The film clip and the RAW negative of one recording start within this time of each other. */
    private const val PAIR_MS = 3000L
    /** Tests: in place of the media store. */
    var sourceForTest: ((trashed: Boolean) -> List<GalleryFile>)? = null
    /** The gallery's list as last shown, for the viewer's swipes. */
    @Volatile var session: List<Shot> = emptyList()

    /** Which of our names a file is. */
    fun kindOf(name: String, path: String, mime: String): GalleryFile.Kind {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (FRAMES.find(path) != null) return if (ext == "dng" || ext == "jpg") GalleryFile.Kind.FRAME else GalleryFile.Kind.SIDE
        val m = STAMP.find(name)
        if (m == null) return when {
            mime.startsWith("video/") -> GalleryFile.Kind.CLIP
            ext in RAW_EXT || mime == "image/x-adobe-dng" -> GalleryFile.Kind.RAW
            else -> GalleryFile.Kind.LOOK
        }
        return when {
            ext == "dng" -> GalleryFile.Kind.RAW
            ext == "mp4" -> if (m.groupValues[1] == "SFN") GalleryFile.Kind.NEGATIVE else GalleryFile.Kind.CLIP
            ext == "jpg" || ext == "jpeg" -> if (name.contains("_phone.")) GalleryFile.Kind.PHONE else GalleryFile.Kind.LOOK
            else -> GalleryFile.Kind.SIDE
        }
    }

    /** A merged photo's single frames lie in a folder named after the photo. */
    private val FRAMES = Regex("/Night/SPK_(\\d{8}_\\d{6})")

    private fun stampFormat() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    fun stampTime(s: String): Long? = try { stampFormat().parse(s)?.time } catch (e: java.text.ParseException) { null }

    /**
     * Files → shots, newest first. [links] = developed clip's name → its negative's name; [waiting] = the folders of photos
     * still to be developed; [covers] = shot key → the chosen cover's name.
     */
    fun group(files: List<GalleryFile>, links: Map<String, String> = emptyMap(), waiting: List<File> = emptyList(), covers: (String) -> String? = { null }): List<Shot> {
        val negatives = files.filter { it.kind == GalleryFile.Kind.NEGATIVE }.mapNotNull { f -> STAMP.find(f.name)?.groupValues?.get(2)?.let { s -> stampTime(s)?.let { Triple(f.name, s, it) } } }
        fun keyOf(f: GalleryFile): String {
            FRAMES.find(f.path)?.let { return "S:" + it.groupValues[1] }
            val m = STAMP.find(f.name) ?: return "F:" + f.path + f.name.substringBeforeLast('.').lowercase()
            val s = m.groupValues[2]
            if (m.groupValues[1] != "SFL") return "S:$s"
            (links[f.name] ?: links[f.name.substringBeforeLast('.') + ".mp4"])?.let { n -> STAMP.find(n)?.let { return "S:" + it.groupValues[2] } }
            val t = stampTime(s) ?: return "S:$s"
            // A developed clip carries its look in its name; only the clip filmed with the negative is paired by time.
            val neg = negatives.filter { kotlin.math.abs(it.third - t) <= PAIR_MS }.minByOrNull { kotlin.math.abs(it.third - t) }
            return "S:" + (neg?.second ?: s)
        }
        val wait = waiting.associateBy { "S:" + ShotStore.stampOf(it) }
        val groups = files.groupBy { keyOf(it) }
        return ((groups.keys + wait.keys).distinct().map { k ->
            val l = groups[k].orEmpty().sortedWith(compareBy({ it.kind.ordinal }, { idOf(it.uri) }))
            val cover = covers(k)
            val sorted = l.firstOrNull { it.name == cover && it.viewable }?.let { c -> listOf(c) + (l - c) } ?: l
            val t = (if (k.startsWith("S:")) stampTime(k.removePrefix("S:")) else null) ?: l.minOfOrNull { it.takenAt } ?: 0L
            Shot(k, t, sorted, wait[k])
        }).filter { it.versions.isNotEmpty() || it.waiting != null }.sortedByDescending { it.takenAt }
    }

    private fun idOf(u: Uri) = u.lastPathSegment?.toLongOrNull() ?: 0L

    /** The same file, whichever of the media store's lists it was found in. */
    fun same(a: Uri, b: Uri) = a == b || (a.authority == MediaStore.AUTHORITY && b.authority == MediaStore.AUTHORITY && idOf(a) != 0L && idOf(a) == idOf(b))

    /** May Safelight see other apps' photos and videos? */
    fun seesOthers(c: Context): Boolean = permissions().take(2).all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED } ||
        (Build.VERSION.SDK_INT >= 34 && c.checkSelfPermission(android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED)
    /** Android 14 and later can also let an app see only chosen photos. */
    fun permissions(): Array<String> = if (Build.VERSION.SDK_INT >= 34) arrayOf(android.Manifest.permission.READ_MEDIA_IMAGES, android.Manifest.permission.READ_MEDIA_VIDEO, android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        else if (Build.VERSION.SDK_INT >= 33) arrayOf(android.Manifest.permission.READ_MEDIA_IMAGES, android.Manifest.permission.READ_MEDIA_VIDEO)
        else arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE)

    /** All shots on the phone (its own, and other apps' where allowed), newest first; [trashed]: those in the bin. Not on the main thread. */
    fun load(c: Context, trashed: Boolean = false): List<Shot> {
        val files = sourceForTest?.invoke(trashed) ?: query(c, trashed)
        val p = c.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
        return group(files, NegativeLook.links(c), if (trashed) emptyList() else ShotStore.list(ShotStore.root(c))) { p.getString(COVER + it, null) }
    }

    private fun query(c: Context, trashed: Boolean): List<GalleryFile> {
        val out = ArrayList<GalleryFile>()
        val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.MEDIA_TYPE, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT, MediaStore.MediaColumns.DURATION, MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.DATE_EXPIRES, MediaStore.MediaColumns.ORIENTATION)
        val name = MediaStore.MediaColumns.DISPLAY_NAME
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.IS_PENDING} = 0 AND (${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE}, ${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO})" +
                " OR $name LIKE 'SPK%' OR $name LIKE 'SFL%' OR $name LIKE 'SFN%' OR ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE '${MainActivity.NIGHT_DIR}/%')")
            if (trashed) putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY)
        }
        try {
            c.contentResolver.query(files, cols, args, null)?.use { q ->
                while (q.moveToNext()) {
                    val n = q.getString(1) ?: continue
                    val path = q.getString(2) ?: ""; val mime = q.getString(3) ?: ""
                    // Ours by name but not a shot (diagnostics, training zips).
                    val stamped = STAMP.find(n) != null || FRAMES.find(path) != null; val type = q.getInt(4)
                    val isMedia = type == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE || type == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                    if (!isMedia && !stamped) continue
                    val base = when (type) { MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI; MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI; else -> files }
                    val turned = q.getInt(13) % 180 != 0
                    out += GalleryFile(ContentUris.withAppendedId(base, q.getLong(0)), n, path, mime, kindOf(n, path, mime), if (q.isNull(5)) q.getLong(6) * 1000 else q.getLong(5), q.getLong(7),
                        q.getInt(if (turned) 9 else 8), q.getInt(if (turned) 8 else 9), q.getLong(10), q.getString(11) == c.packageName, isMedia, if (trashed) q.getLong(12) * 1000 else 0)
                }
            }
        } catch (e: Exception) { Log.w(TAG, "query", e) }
        return out
    }

    // ---------- names ----------

    private const val COVER = "cover:"
    fun setCover(c: Context, shot: Shot, f: GalleryFile) = c.getSharedPreferences("spektracam", Context.MODE_PRIVATE).edit().putString(COVER + shot.key, f.name).apply()

    private val titles = java.util.concurrent.ConcurrentHashMap<Uri, String>()

    /** The film or look in a file's name (SPK_date_time_portra400.jpg), as good as the name tells. */
    private fun named(f: GalleryFile): String? = f.name.substringBeforeLast('.').split('_').drop(3).joinToString(" ").takeIf { it.isNotBlank() && STAMP.find(f.name) != null }
        ?.let { s -> BASES.firstOrNull { it.id == s }?.name ?: s.replaceFirstChar { it.uppercase() } }

    /** A picture taken out of a video: SFL_date_time_frame_12400.jpg, the place in ms. */
    private val FRAME_AT = Regex("_frame_(\\d+)\\.")
    fun frameName(video: GalleryFile, ms: Long) = video.name.substringBeforeLast('.').let { b -> (STAMP.find(b)?.value ?: b) + "_frame_$ms.jpg" }
    fun clock(ms: Long): String = (ms / 1000).let { s -> if (s >= 3600) "%d:%02d:%02d".format(Locale.US, s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(Locale.US, s / 60, s % 60) }

    /** The small files that belong to [f] alone (a RAW's settings, a clip's sound and movement files). */
    fun sidesOf(s: Shot, f: GalleryFile): List<GalleryFile> = s.files.filter { it.kind == GalleryFile.Kind.SIDE && (it.name.startsWith(f.name + ".") || it.name.substringBeforeLast('.') == f.name.substringBeforeLast('.')) }

    /** What a version is called under the picture. The look's real name once [readTitle] has read it. */
    fun label(f: GalleryFile): String = when (f.kind) {
        GalleryFile.Kind.RAW -> "RAW"
        GalleryFile.Kind.NEGATIVE -> Tr.t("RAW video")
        GalleryFile.Kind.PHONE -> Tr.t("Phone's own picture")
        GalleryFile.Kind.FRAME -> Tr.t("Single frames")
        GalleryFile.Kind.SIDE -> f.name.substringAfterLast('.').uppercase()
        GalleryFile.Kind.CLIP -> named(f) ?: if (STAMP.find(f.name) != null) Tr.t("Film video") else f.name
        GalleryFile.Kind.LOOK -> titles[f.uri] ?: FRAME_AT.find(f.name)?.let { Tr.t("Picture at {0}").replace("{0}", clock(it.groupValues[1].toLong())) } ?: named(f) ?: f.name
    }

    /** Safelight writes "look name · base …" into its photos. Reads the file: not on the main thread. */
    fun readTitle(c: Context, f: GalleryFile) {
        if (f.kind != GalleryFile.Kind.LOOK || STAMP.find(f.name) == null || titles.containsKey(f.uri)) return
        try {
            c.contentResolver.openInputStream(f.uri)?.use { s ->
                titleIn(ExifInterface(s).getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION))?.let { titles[f.uri] = it }
            }
        } catch (e: Exception) { Log.w(TAG, "title of ${f.name}", e) }
    }
    fun titleIn(description: String?): String? = description?.takeIf { " · base " in it }?.substringBefore(" · base ")?.trim()?.takeIf { it.isNotEmpty() }

    /** Words the search looks through. */
    fun matches(s: Shot, query: String, day: (Long) -> String): Boolean {
        val hay = (s.files.joinToString(" ") { label(it) + " " + it.name + " " + it.path } + " " + day(s.takenAt)).lowercase()
        return query.lowercase().split(' ').filter { it.isNotBlank() }.all { it in hay }
    }

    // ---------- pictures ----------

    /** A tile's small picture. Not on the main thread. */
    fun thumb(c: Context, s: Shot, px: Int): Bitmap? {
        for (f in s.versions) thumb(c, f, px)?.let { return it }
        val d = s.waiting ?: return null
        ShotStore.entry(d)?.let { e -> try { return c.contentResolver.loadThumbnail(Uri.parse(e.uri), Size(px, px), null) } catch (_: Exception) {} }
        return ShotStore.jpegOf(d)?.let { j -> try { decode(ImageDecoder.createSource(j), px * px * 2L) } catch (e: Exception) { null } }
    }
    /** Tests: pictures in place of the files'. */
    var picturesForTest: ((GalleryFile) -> Bitmap?)? = null
    fun thumb(c: Context, f: GalleryFile, px: Int): Bitmap? = picturesForTest?.let { return it(f) } ?: try { c.contentResolver.loadThumbnail(f.uri, Size(px, px), null) } catch (e: Exception) { null }

    /** At most [maxPx] pixels. */
    fun decode(src: ImageDecoder.Source, maxPx: Long): Bitmap = ImageDecoder.decodeBitmap(src) { d, info, _ ->
        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val k = kotlin.math.sqrt(maxPx.toDouble() / (info.size.width.toDouble() * info.size.height))
        if (k < 1.0) d.setTargetSize((info.size.width * k).toInt().coerceAtLeast(1), (info.size.height * k).toInt().coerceAtLeast(1))
    }

    /** A version as a picture: a photo, a video's first frame, or a RAW without any look. null = can't be read. */
    suspend fun picture(c: Context, f: GalleryFile, maxPx: Long): Bitmap? = withContext(Dispatchers.IO) {
        picturesForTest?.let { return@withContext it(f) }
        try {
            when {
                f.isVideo -> android.media.MediaMetadataRetriever().let { r -> try { r.setDataSource(c, f.uri); r.getScaledFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 1920, 1920) } finally { r.release() } }
                f.kind == GalleryFile.Kind.RAW -> raw(c, f) ?: decode(ImageDecoder.createSource(c.contentResolver, f.uri), maxPx)
                else -> decode(ImageDecoder.createSource(c.contentResolver, f.uri), maxPx)
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Throwable) { Log.w(TAG, "picture ${f.name}", e); null }
    }

    /** A RAW as it is: no film, no grain; half size. In turn with the developments, which need the memory. */
    private suspend fun raw(c: Context, f: GalleryFile): Bitmap? = try {
        DevelopJobs.queue.withLock {
            val dng = DngReader.read(c.contentResolver.openInputStream(f.uri)!!.use { it.readBytes() })
            withContext(Dispatchers.Default) {
                PhotoRedevelop.develop(c, dng, Recipe(base = NEUTRAL_BASE.id, grain = 0), 0f, PhotoRedevelop.Wb(PhotoRedevelop.Wb.AS_SHOT), 2, 0f, false, 1, 1, false)
            }
        }
    } catch (e: DngReader.Unsupported) { null }
}
