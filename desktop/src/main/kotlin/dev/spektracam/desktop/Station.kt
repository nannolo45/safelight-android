package dev.spektracam.desktop

import dev.spektracam.*
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** One computer's work on the shared folder ([WorkFolder]): take a photo, develop it, hand it back. Runs on one thread. */
class Station(
    val root: File, val name: String,
    private val open: (String) -> InputStream,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    enum class State { COPYING, WAITING, NEXT, DEVELOPING, UPDATE }
    /** A photo in the list: [dir] holds its pictures. */
    data class Item(val stamp: String, val title: String, val takenAt: Long, val state: State, val dir: File, val step: DevelopStep? = null, val done: Float = 0f, val by: String? = null)
    class Finished(val stamp: String, val title: String, val at: Long, val photo: File?, val error: String?)

    private val inbox = File(root, WorkFolder.INBOX); private val work = File(root, WorkFolder.WORK)
    private val mine = File(work, name); private val done = File(root, WorkFolder.DONE); private val photos = File(root, WorkFolder.PHOTOS)

    /** Told whenever the developing photo moves on. */
    @Volatile var onProgress: (Item) -> Unit = {}
    /** Called with the finished JPEG while it is still there (the phone may take it away at any time). */
    @Volatile var onFinished: (Finished) -> Unit = {}
    /** Set to stop the running development; its photo stays this computer's and is developed again later. */
    @Volatile var stop = false
    class Stopped : RuntimeException("stopped")

    /** Is the folder there and writable? Makes the folders inside it on the first visit. */
    fun ready(): Boolean = root.isDirectory && listOf(inbox, mine, done, photos).all { it.isDirectory || it.mkdirs() }

    private fun folders(d: File) = d.listFiles { f -> f.isDirectory }?.sortedBy { it.name } ?: emptyList()
    private fun text(d: File): String? = try { File(d, ComputerJob.FILE).readText() } catch (e: java.io.IOException) { null }

    /** Every photo that isn't finished, in the order they are developed. */
    fun waiting(): List<Item> {
        val out = ArrayList<Item>()
        for (pc in folders(work)) for (d in folders(pc)) { val (t, at) = ComputerJob.titleOf(text(d) ?: continue); out += Item(d.name, t, at, if (pc.name == name) State.WAITING else State.DEVELOPING, d, by = pc.name.takeIf { it != name }) }
        for (d in folders(inbox)) {
            val s = text(d)
            if (d.name.endsWith(WorkFolder.TMP)) { val (t, at) = ComputerJob.titleOf(s ?: ""); out += Item(d.name.removeSuffix(WorkFolder.TMP), t, at, State.COPYING, d) }
            else if (s != null) { val (t, at) = ComputerJob.titleOf(s); out += Item(d.name, t, at, if (ComputerJob.tooNew(s)) State.UPDATE else State.WAITING, d) }
        }
        val first = out.indexOfFirst { it.state == State.WAITING }
        if (first >= 0) out[first] = out[first].copy(state = State.NEXT)
        return out
    }

    /** The next photo, moved to this computer: one left from last time first. Null = nothing to do. */
    private fun take(): File? {
        folders(mine).firstOrNull()?.let { return it }
        for (d in folders(inbox)) {
            if (d.name.endsWith(WorkFolder.TMP)) continue
            if (ComputerJob.tooNew(text(d) ?: continue)) continue
            val to = File(mine, d.name)
            if (move(d, to)) return to
        }
        return null
    }

    /** A rename that fails when the target exists or someone else was faster. */
    private fun move(a: File, b: File): Boolean = try { if (b.exists()) false else { Files.move(a.toPath(), b.toPath(), StandardCopyOption.ATOMIC_MOVE); true } } catch (e: java.io.IOException) { false }

    /** Develops one photo; false = there was none. Throws only [Stopped] and when the folder is gone. */
    suspend fun developNext(): Boolean {
        val d = take() ?: return false
        if (File(done, d.name).exists()) { d.deleteRecursively(); return true } // finished last time, just not cleaned up
        val tries = File(d, "tries")
        var title = d.name; var error: String? = null; var picture: File? = null; var job: ComputerJob? = null
        try {
            if (tries.length() >= MAX_TRIES) error("gave up after $MAX_TRIES tries")
            tries.appendBytes(byteArrayOf(1))
            val j = ComputerJob.decode(File(d, ComputerJob.FILE).readText(), d).also { job = it }; title = j.title
            fun item(s: DevelopStep, f: Float) = Item(d.name, j.title, j.takenAt, State.DEVELOPING, d, s, f)
            onProgress(item(DevelopStep.READ, 0f))
            val lut = LutFiles.load(j.recipe.base, j.p3, j.recipe.paper, j.finish, open)
            val small = Pictures.eighth(File(d, WorkFolder.JPEG))
            val p = ComputerDevelop.develop(j, lut, small?.let { ComputerDevelop.luminance(it.px, j.decode) }, small?.w ?: 0, small?.h ?: 0, { s, f -> onProgress(item(s, f)) }) { if (stop) throw Stopped() }
            picture = File(d, WorkFolder.PHOTO).also { Pictures.write(p, j, it) }
        } catch (e: Stopped) { tries.delete(); throw e }
        catch (e: kotlinx.coroutines.CancellationException) { tries.delete(); throw e }
        catch (e: Throwable) {
            // The folder itself is gone (network, sleep): not the photo's fault.
            if (!d.isDirectory) return false
            if (tries.length() < MAX_TRIES && e !is IllegalStateException) { Thread.sleep(500); return true }
            error = e.message ?: e.javaClass.simpleName
        }
        // Another computer took it over while this one slept: theirs counts.
        if (!d.isDirectory) return true
        val out = File(done, d.name + WorkFolder.TMP).also { it.deleteRecursively(); it.mkdirs() }
        val j = job
        if (picture != null && j != null) {
            if (j.keep) {
                picture.copyTo(File(photos, WorkFolder.photoName(d.name, j.recipe.base)), overwrite = true)
                if (j.rawName.endsWith(".dng")) File(d, j.rawName).copyTo(File(photos, "SPK_${d.name}.dng"), overwrite = true)
            }
            picture.copyTo(File(out, WorkFolder.PHOTO), overwrite = true)
        }
        File(out, WorkFolder.RESULT).writeText(WorkFolder.result(error, name))
        onFinished(Finished(d.name, title, System.currentTimeMillis(), picture, error))
        check(move(out, File(done, d.name)) || File(done, d.name).exists()) { "couldn't hand back ${d.name}" }
        d.deleteRecursively()
        return true
    }

    // ---------- computers that were switched off ----------

    private var beat = 0L
    /** Every [BEAT_MS]: shows the others that this computer still works on its photos. */
    fun alive() { try { if (mine.isDirectory) File(mine, WorkFolder.ALIVE).writeText("${++beat} ${System.currentTimeMillis()}") } catch (e: java.io.IOException) {} }

    private val seen = HashMap<String, Pair<String, Long>>()
    /** Puts photos of computers that show no sign of life for [GONE_MS] back into the inbox. Measured on this computer's own clock. */
    fun rescue() {
        for (pc in folders(work)) {
            if (pc.name == name) continue
            val sign = try { File(pc, WorkFolder.ALIVE).readText() } catch (e: java.io.IOException) { "" }
            val was = seen[pc.name]
            if (was == null || was.first != sign) { seen[pc.name] = sign to now(); continue }
            if (now() - was.second < GONE_MS) continue
            for (d in folders(pc)) move(d, File(inbox, d.name))
        }
    }

    companion object { const val MAX_TRIES = 2; const val BEAT_MS = 20_000L; const val GONE_MS = 5 * 60_000L }
}
