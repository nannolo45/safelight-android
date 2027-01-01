package dev.spektracam

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile

/**
 * 1.5.146 (Tom: "save in rapid succession and develop later"): every photo is written to the app's own storage the moment
 * the camera has delivered it (RAW samples, the phone's JPEG, the look and everything else development needs), and is
 * developed from there. A photo that is still waiting when Android closes the app is developed at the next start.
 *
 * One folder per photo, named after its file stamp:
 * - `raw.dng`: the DNG; its last w × h × 2 bytes are the RAW samples (or `raw.bin`, the bare samples, without a DNG)
 * - `phone.jpg`: the phone's JPEG (missing if the camera never sent it)
 * - `meta.bin`: see [write]
 * - `side.done`: the DNG and the other side files are already in the user's folders
 * - `entry.try`, `entry`: a quick picture of it was started, and its gallery entry (1.5.147)
 * - `developed`: the finished photo is in the gallery
 * - `lab`: how it is to be developed, chosen in the lab ([LabPlan]); `order`: sent off from there, so Develop later doesn't hold it
 * - `tries`: how often development was started
 * The folder is written as `<stamp>.tmp` and renamed when complete, so a half-written photo is never developed; it is
 * deleted once the finished photo is in the gallery.
 */
object ShotStore {
    /** What development used to read from the live app, frozen at the shutter: the camera may have been switched since. */
    class Conditions(
        val fNumber: Float, val sensorOrientation: Int, val autoWb: Boolean, val wbName: String,
        val frame: String, val crystal: Boolean, val border: String,
    )

    /** A saved photo: the shot, its look, and the file settings it was taken with. */
    class Job(
        val shot: CameraController.Shot, val recipe: Recipe, val title: String, val look: Look, val evThirds: Int,
        val saveOrig: Boolean, val keepDng: Boolean, val saveSample: Boolean,
        val p3: Boolean, val quality: Int, val calKey: String, val frameRatio: Float, val cond: Conditions,
    )

    private const val MAGIC = 0x53464C4A // "SFLJ"
    private const val FORMAT = 1
    private const val TMP = ".tmp"
    /** Development starts of one photo before it is given up as it is (its RAW and phone JPEG go to the user's folders). */
    const val MAX_TRIES = 4

    fun root(ctx: android.content.Context) = File(ctx.noBackupFilesDir, "shots")

    /** Photos waiting, oldest first. */
    fun list(root: File): List<File> =
        root.listFiles { f -> f.isDirectory && !f.name.endsWith(TMP) }?.sortedBy { it.name } ?: emptyList()

    /** Photos whose saving was cut off (they can't be developed). */
    fun unfinished(root: File): List<File> = root.listFiles { f -> f.name.endsWith(TMP) }?.toList() ?: emptyList()

    /** The photo's file stamp. */
    fun stampOf(dir: File): String = dir.name
    fun dngOf(dir: File): File? = File(dir, "raw.dng").takeIf { it.exists() }
    fun jpegOf(dir: File): File? = File(dir, "phone.jpg").takeIf { it.exists() }

    fun sideDone(dir: File) = File(dir, "side.done").exists()
    fun markSideDone(dir: File) { File(dir, "side.done").createNewFile() }

    /** The gallery entry that shows the quick picture and takes the finished photo, made in [file] first. */
    class Entry(val uri: String, val file: File)

    fun entry(dir: File): Entry? = File(dir, "entry").takeIf { it.exists() }?.readText()?.takeIf { it.isNotEmpty() }?.let { Entry(it, File(dir, "film.jpg")) }
    /** True once per photo: a quick picture that closed the app isn't tried again. */
    fun startEntry(dir: File) = File(dir, "entry.try").createNewFile()
    fun setEntry(dir: File, uri: String) = File(dir, "entry").writeText(uri)
    fun clearEntry(dir: File) { File(dir, "entry").delete() }
    fun developed(dir: File) = File(dir, "developed").exists()
    fun markDeveloped(dir: File) { File(dir, "developed").createNewFile() }

    /** 1.5.206: sent off from the lab. */
    fun ordered(dir: File) = File(dir, "order").exists()
    fun order(dir: File, on: Boolean) { File(dir, "order").let { if (on) it.createNewFile() else it.delete() } }

    fun tries(dir: File): Int = File(dir, "tries").length().toInt()
    fun addTry(dir: File) = File(dir, "tries").appendBytes(byteArrayOf(1))
    /** 1.5.195: a start that was stopped to make room for new shots ([MakeRoom]) doesn't count. */
    fun undoTry(dir: File) { val n = tries(dir); if (n > 0) File(dir, "tries").writeBytes(ByteArray(n - 1) { 1 }) }

    /**
     * Saves [job] under [root] and returns its folder; throws (leaving nothing behind) if it can't.
     * [claim] is told the folder just before it appears in [list]. [dng] writes the photo's DNG; null = no DNG metadata, the bare samples are saved.
     */
    fun write(root: File, job: Job, dng: ((OutputStream) -> Unit)?, claim: (File) -> Unit = {}): File {
        root.mkdirs()
        val stamp = job.shot.stamp ?: error("shot without a stamp")
        var n = 1
        var dir = File(root, stamp)
        while (dir.exists() || File(root, dir.name + TMP).exists()) dir = File(root, "${stamp}_c${++n}")
        // Two photos with one stamp (the clock was set back): the files of the second get its own name too.
        job.shot.stamp = dir.name
        val tmp = File(root, dir.name + TMP)
        check(tmp.mkdir()) { "couldn't make ${tmp.name}" }
        try {
            val raw = job.shot.raw
            var rawName = ""
            var rawAt = 0L
            if (raw != null) {
                if (dng != null) try {
                    val f = File(tmp, "raw.dng")
                    save(f, dng)
                    val at = f.length() - raw.data.size * 2L
                    if (samplesAt(f, at, raw.data)) { rawName = f.name; rawAt = at }
                } catch (e: Exception) { File(tmp, "raw.dng").delete() }
                // No DNG, or its samples aren't where they should be: the bare samples as well.
                if (rawName.isEmpty()) {
                    rawName = "raw.bin"
                    save(File(tmp, rawName)) { out ->
                        val bb = java.nio.ByteBuffer.allocate(raw.data.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        bb.asShortBuffer().put(raw.data)
                        out.write(bb.array())
                    }
                }
            }
            if (job.shot.jpeg.isNotEmpty()) save(File(tmp, "phone.jpg")) { it.write(job.shot.jpeg) }
            save(File(tmp, "meta.bin")) { out -> DataOutputStream(out.buffered()).also { writeMeta(it, job, rawName, rawAt) }.flush() }
            claim(dir)
            check(tmp.renameTo(dir)) { "couldn't finish ${dir.name}" }
            return dir
        } catch (t: Throwable) {
            tmp.deleteRecursively()
            throw t
        }
    }

    /** Written through to the storage, so a flat battery right after the shot doesn't lose it either. */
    private fun save(f: File, write: (OutputStream) -> Unit) = FileOutputStream(f).use { write(it); it.flush(); it.fd.sync() }

    /** Are [data]'s first and last samples at [at] in [f]? */
    private fun samplesAt(f: File, at: Long, data: ShortArray): Boolean {
        if (at < 0) return false
        val n = minOf(data.size, 4096)
        RandomAccessFile(f, "r").use { r ->
            for (from in intArrayOf(0, data.size - n)) {
                val b = ByteArray(n * 2)
                r.seek(at + from * 2L); r.readFully(b)
                for (i in 0 until n) if (((b[2 * i].toInt() and 0xFF) or (b[2 * i + 1].toInt() shl 8)).toShort() != data[from + i]) return false
            }
        }
        return true
    }

    /** Reads a saved photo. The RAW samples stay on disk until development takes them ([RawFrame.take]). */
    fun read(dir: File): Job = DataInputStream(File(dir, "meta.bin").inputStream().buffered()).use { readMeta(it, dir) }

    private fun writeMeta(o: DataOutputStream, j: Job, rawName: String, rawAt: Long) {
        val s = j.shot
        o.writeInt(MAGIC); o.writeInt(FORMAT)
        o.text(s.stamp!!); o.writeLong(s.takenAt)
        o.writeInt(s.rotation); o.writeBoolean(s.mirror)
        o.writeLong(s.exposureNs ?: -1L); o.writeInt(s.iso ?: -1)
        o.writeFloat(s.exposureRatio); o.writeFloat(s.compEv)
        o.text(s.decode?.serialize() ?: "")
        o.writeFloat(s.warm ?: Float.NaN); o.writeBoolean(s.ownStillNr); o.writeFloat(s.meterBias); o.writeBoolean(s.flashLit)
        val g = s.gnd
        o.floats(if (g == null) FloatArray(0) else floatArrayOf(g.stops, g.angle, g.cu, g.cv, g.soft))
        o.writeInt(s.diffuse.size)
        for (d in s.diffuse) { o.text(d.kind); o.writeFloat(d.strength); o.writeInt(d.size) }
        o.text(j.recipe.encode()); o.text(j.title); o.writeInt(j.evThirds)
        // The look as it was, with the global adjustments of the moment. An app update may change what a Look holds:
        // then it can't be read back, and [readMeta] makes it from the recipe again.
        val look = try { java.io.ByteArrayOutputStream().also { b -> ObjectOutputStream(b).use { it.writeObject(j.look) } }.toByteArray() } catch (e: java.io.IOException) { ByteArray(0) }
        o.writeInt(look.size); o.write(look)
        o.writeBoolean(j.saveOrig); o.writeBoolean(j.keepDng); o.writeBoolean(j.saveSample)
        o.writeBoolean(j.p3); o.writeInt(j.quality); o.text(j.calKey); o.writeFloat(j.frameRatio)
        val c = j.cond
        o.writeFloat(c.fNumber); o.writeInt(c.sensorOrientation); o.writeBoolean(c.autoWb); o.text(c.wbName)
        o.text(c.frame); o.writeBoolean(c.crystal); o.text(c.border)
        val r = s.raw
        o.text(rawName)
        if (r != null) {
            o.writeLong(rawAt); o.writeInt(r.w); o.writeInt(r.h)
            o.writeInt(r.cfaColor.size); for (v in r.cfaColor) o.writeInt(v)
            o.floats(r.black); o.writeFloat(r.white); o.floats(r.gains); o.floats(r.ccm)
            val sh = r.shading
            o.writeInt(sh?.rows ?: 0)
            if (sh != null) { o.writeInt(sh.cols); o.floats(sh.gains) }
            o.writeFloat(r.noiseS); o.writeFloat(r.noiseO); o.writeBoolean(r.wbRebalanced); o.text(r.diag)
        }
    }

    private fun readMeta(i: DataInputStream, dir: File): Job {
        check(i.readInt() == MAGIC && i.readInt() == FORMAT) { "not a photo this version can read" }
        val stamp = i.text(); val takenAt = i.readLong()
        val rotation = i.readInt(); val mirror = i.readBoolean()
        val exp = i.readLong().takeIf { it >= 0 }; val iso = i.readInt().takeIf { it >= 0 }
        val ratio = i.readFloat(); val comp = i.readFloat()
        val decode = i.text().takeIf { it.isNotEmpty() }?.let { CamDecode.parse(it) }
        val warm = i.readFloat().takeIf { !it.isNaN() }; val ownNr = i.readBoolean(); val bias = i.readFloat(); val flashLit = i.readBoolean()
        val g = i.floats().let { if (it.size == 5) Gnd(it[0], it[1], it[2], it[3], it[4]) else null }
        val diffuse = List(i.readInt()) { Diffuse(i.text(), i.readFloat(), i.readInt()) }
        val recipe = Recipe.decode(i.text()) ?: error("unreadable look")
        val title = i.text(); val ev = i.readInt()
        val lb = ByteArray(i.readInt()).also { i.readFully(it) }
        val look = try { ObjectInputStream(lb.inputStream()).use { it.readObject() as Look } } catch (e: Exception) { recipe.toLook(ev / 3f) }
        val saveOrig = i.readBoolean(); val keepDng = i.readBoolean(); val sample = i.readBoolean()
        val p3 = i.readBoolean(); val quality = i.readInt(); val calKey = i.text(); val frameRatio = i.readFloat()
        val cond = Conditions(i.readFloat(), i.readInt(), i.readBoolean(), i.text(), i.text(), i.readBoolean(), i.text())
        val rawName = i.text()
        val raw = if (rawName.isEmpty()) null else {
            val at = i.readLong(); val w = i.readInt(); val h = i.readInt()
            val cfa = IntArray(i.readInt()) { i.readInt() }
            val black = i.floats(); val white = i.readFloat(); val gains = i.floats(); val ccm = i.floats()
            val rows = i.readInt()
            val shading = if (rows > 0) { val cols = i.readInt(); RawFrame.Shading(rows, cols, i.floats()) } else null
            RawFrame(w, h, ShortArray(0), cfa, black, white, gains, ccm, shading).also {
                it.onDisk(File(dir, rawName), at)
                it.noiseS = i.readFloat(); it.noiseO = i.readFloat(); it.wbRebalanced = i.readBoolean(); it.diag = i.text()
            }
        }
        val shot = CameraController.Shot(jpegOf(dir)?.readBytes() ?: ByteArray(0), raw, null, rotation, mirror, exp, iso, ratio, comp, decode, takenAt)
        shot.stamp = stamp; shot.warm = warm; shot.ownStillNr = ownNr; shot.meterBias = bias; shot.flashLit = flashLit
        shot.gnd = g; shot.diffuse = diffuse
        return Job(shot, recipe, title, look, ev, saveOrig, keepDng, sample, p3, quality, calKey, frameRatio, cond)
    }

    // Not writeUTF: the RAW diagnostics may pass its 64 KB limit.
    private fun DataOutputStream.text(s: String) { val b = s.toByteArray(Charsets.UTF_8); writeInt(b.size); write(b) }
    private fun DataInputStream.text(): String = ByteArray(readInt()).also { readFully(it) }.toString(Charsets.UTF_8)
    private fun DataOutputStream.floats(a: FloatArray) { writeInt(a.size); for (v in a) writeFloat(v) }
    private fun DataInputStream.floats() = FloatArray(readInt()).also { for (k in it.indices) it[k] = readFloat() }
}

/** 1.5.195: thrown inside a development that gives its memory back to a running series; it starts again afterwards. */
class MakeRoom : RuntimeException("stopped for new shots")

/** 1.5.125: photo development outlives the shoot screen (one queue for the whole app). */
object DevelopJobs {
    val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
    /** Photos are developed one at a time. */
    val queue = kotlinx.coroutines.sync.Mutex()
    /** 1.5.146: photos are saved one at a time, independent of [queue]. */
    val saving = kotlinx.coroutines.sync.Mutex()

    /** 1.5.195: copies for the user's folders (DNG, phone JPEG) are made one photo at a time. */
    val publishing = kotlinx.coroutines.sync.Mutex()

    /** 1.5.147: quick gallery pictures are made one at a time, also while a photo develops. */
    val previews = kotlinx.coroutines.sync.Mutex()

    /** 1.5.146: folders in [ShotStore] this process is working on, so a reopened screen doesn't take them up twice. */
    private val claimed = java.util.Collections.synchronizedSet(HashSet<String>())
    fun claim(dir: File) = claimed.add(dir.name)
    fun release(dir: File) { claimed.remove(dir.name) }
    fun claimed(dir: File) = dir.name in claimed
    /** 1.5.206: the shoot screen takes up the photos the lab sent off ([ShotStore.order]); null while there is no shoot screen (they are taken up when it opens). */
    @Volatile var takeOrders: (() -> Unit)? = null
    /** No saved photo is being worked on or queued. */
    fun idle(): Boolean = claimed.isEmpty()
    /** Saved photos nobody is working on: the ones Develop later keeps (or whose development failed). */
    fun waiting(root: File): Int = ShotStore.list(root).count { it.name !in claimed }

    /**
     * 1.5.186 Develop later: while this is true a saved photo is left in its folder instead of being developed. Nothing
     * is held in memory; "Develop now" takes the folders up as after a restart (MainActivity.resumeShots).
     */
    @Volatile var hold = false
    /** "Develop now" was tapped: the waiting photos are developed until none is left, then [hold] is back. */
    @Volatile var running = false

    /**
     * 1.5.195 (Tom: "no more than 3 photos at once in the pipeline"): one photo develops and at most two more have
     * anything in memory for it; the others are only files until their turn.
     */
    const val PIPELINE = 3

    /** A development that can be stopped and started again is running / was asked to stop. */
    @Volatile var stoppable = false
    @Volatile var stop = false
    fun checkStop() { if (stop) throw MakeRoom() }

    /** True once per process: leftovers of an earlier one may be cleared. */
    private val fresh = java.util.concurrent.atomic.AtomicBoolean(true)
    fun firstStart() = fresh.compareAndSet(true, false)

    @Volatile private var lastPress = 0L
    @Volatile private var pressBefore = 0L
    fun pressed(now: Long) {
        pressBefore = lastPress; lastPress = now
        // 1.5.195 (Tom: capturing comes first, development can be resumed later): a series stops the one that is running.
        if (stoppable && waitMs(now) > 0L) stop = true
    }

    /**
     * How long development should still wait at [now]: during a series (presses under [SERIES_MS] apart) the next photo
     * isn't started until [CALM_MS] after the last press, so the phone's processor is free for shooting. 0 = go ahead.
     */
    fun waitMs(now: Long): Long =
        if (pressBefore > 0 && lastPress - pressBefore < SERIES_MS) (lastPress + CALM_MS - now).coerceIn(0L, CALM_MS) else 0L

    suspend fun awaitCalm() {
        while (true) {
            val w = waitMs(android.os.SystemClock.uptimeMillis())
            if (w <= 0L) return
            kotlinx.coroutines.delay(w)
        }
    }

    const val SERIES_MS = 3000L
    const val CALM_MS = 3000L
    /** Shots that may be waiting to be written at once (each holds its RAW in memory), however much memory there is. */
    const val MAX_UNSAVED = 12

    /**
     * 1.5.194 (Tom: closed after five photos in a row, while they were queued): how many shots fit in memory at once
     * beside everything else, for the phone's heap limit [heap] and a RAW of [raw] bytes. Before, four were always
     * allowed, also while a photo developed: together more than the 512 MB Android gives the app. Measured with
     * 12.6 MP frames: a development needs about 9.5 × the RAW, 13.5 × with crystal grain. The viewfinder's two frames and
     * the DNG being written are 3 more; a shot is its RAW and the phone's JPEG.
     */
    fun maxUnsaved(heap: Long, raw: Long, developing: Boolean, crystal: Boolean): Int {
        val r = raw.coerceAtLeast(1L).toDouble()
        val left = heap - APP_HEAP - 3 * r - (if (!developing) 0.0 else if (crystal) 13.5 * r else 9.5 * r)
        return (left / (1.4 * r)).toInt().coerceIn(1, MAX_UNSAVED)
    }
    private const val APP_HEAP = 70L * 1024 * 1024
    /** The shutter stops with less free storage than this. */
    const val MIN_FREE = 600L * 1024 * 1024
}
