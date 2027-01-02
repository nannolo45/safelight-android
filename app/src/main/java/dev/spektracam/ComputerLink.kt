package dev.spektracam

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import java.io.File
import java.io.InputStream
import javax.crypto.Cipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Photos that are developed on a computer (Tom, 2 Jan 2027). When such a photo's turn comes, its folder moves from
 * [ShotStore] to [root] ([give]); from there it is copied to the NAS ([WorkFolder]), and the finished photo takes the
 * place of its quick picture in the gallery. The phone keeps everything until then; "Develop here" ([takeBack]), or a
 * computer that couldn't develop it, moves the folder back to [ShotStore].
 */
object ComputerLink {
    private const val TAG = "ComputerLink"
    /** In a photo's folder: its EXIF as a small JPEG, its gallery name, "on the NAS", and "develop on the phone whatever the setting". */
    const val EXIF = "exif.jpg"; const val NAME = "name"; const val SENT = "sent"; private const val HERE = "here"

    fun root(c: Context) = File(c.noBackupFilesDir, "away")
    private fun prefs(c: Context) = c.getSharedPreferences("spektracam", Context.MODE_PRIVATE)

    // ---------- settings ----------

    fun on(c: Context) = prefs(c).getBoolean("pcOn", false)
    fun setOn(c: Context, v: Boolean) = prefs(c).edit().putBoolean("pcOn", v).apply()
    fun address(c: Context) = prefs(c).getString("pcAddress", "")!!
    fun setAddress(c: Context, v: String) = prefs(c).edit().putString("pcAddress", v.trim()).apply()
    fun folder(c: Context) = prefs(c).getString("pcFolder", "")!!
    fun setFolder(c: Context, v: String) = prefs(c).edit().putString("pcFolder", v.trim()).apply()
    fun user(c: Context) = prefs(c).getString("pcUser", "")!!
    fun setUser(c: Context, v: String) = prefs(c).edit().putString("pcUser", v.trim()).apply()
    fun charging(c: Context) = prefs(c).getBoolean("pcCharging", false)
    fun setCharging(c: Context, v: Boolean) = prefs(c).edit().putBoolean("pcCharging", v).apply()
    fun keep(c: Context) = prefs(c).getBoolean("pcKeep", true)
    fun setKeep(c: Context, v: Boolean) = prefs(c).edit().putBoolean("pcKeep", v).apply()
    fun place(c: Context) = NasPlace.of(address(c), folder(c))

    private const val KEY = "safelight_nas"
    private fun key(): java.security.Key {
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        ks.getKey(KEY, null)?.let { return it }
        return javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(android.security.keystore.KeyGenParameterSpec.Builder(KEY, android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
        }.generateKey()
    }
    /** The password is stored encrypted, with a key that never leaves this phone. False if the phone can't do that. */
    fun setPassword(c: Context, v: String): Boolean = try {
        if (v.isEmpty()) prefs(c).edit().remove("pcSecret").apply() else {
            val x = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
            prefs(c).edit().putString("pcSecret", Base64.encodeToString(x.iv + x.doFinal(v.toByteArray()), Base64.NO_WRAP)).apply()
        }
        true
    } catch (e: Exception) { Log.w(TAG, "password not stored", e); false }
    fun hasPassword(c: Context) = prefs(c).contains("pcSecret")
    private fun password(c: Context): String = try {
        prefs(c).getString("pcSecret", null)?.let { Base64.decode(it, Base64.NO_WRAP) }?.let { b ->
            String(Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), javax.crypto.spec.GCMParameterSpec(128, b, 0, 12)) }.doFinal(b, 12, b.size - 12))
        } ?: ""
    } catch (e: Exception) { Log.w(TAG, "password not readable", e); "" }

    /** Opens the shared folder; tests put their own here. */
    @Volatile var connect: (Context) -> Nas = { c -> SmbNas(place(c) ?: error("no NAS"), user(c), password(c)) }

    /** Connects, tries to write, and says what it found (English, for [Tr]; the computers' names after a colon). */
    fun test(c: Context): Pair<Boolean, String> = try {
        connect(c).use { n ->
            n.makeFolders(WorkFolder.INBOX)
            n.write("phone-test.txt", "ok".byteInputStream()); n.delete("phone-test.txt")
            val pcs = n.folders(WorkFolder.WORK)
            lastError = null
            true to if (pcs.isEmpty()) Tr.t("Connected. No computer has opened this folder yet.") else Tr.t("Connected. Computers:") + " " + pcs.joinToString()
        }
    } catch (e: Throwable) { Log.w(TAG, "test", e); false to Tr.t(SmbNas.why(e)) }

    // ---------- photos ----------

    fun waiting(c: Context): List<File> = ShotStore.list(root(c))
    fun stayHere(dir: File) = File(dir, HERE).exists()
    /** Should this photo, whose turn has come, go to a computer? */
    fun wants(c: Context, dir: File, job: ShotStore.Job) = on(c) && place(c) != null && !stayHere(dir) && ComputerExport.possible(job)

    /** Hands the photo in [dir] over, with everything the computer and the gallery need. [fill] writes its EXIF. */
    fun give(c: Context, dir: File, job: ShotStore.Job, app: String, seed: Int, name: String, fill: (File) -> Unit) {
        // For the computer's list: the quick picture is the one already in the gallery.
        ShotStore.entry(dir)?.let { e -> try { c.contentResolver.openInputStream(Uri.parse(e.uri))?.use { i -> File(dir, WorkFolder.QUICK).outputStream().use { i.copyTo(it) } } } catch (x: Exception) { Log.w(TAG, "no quick picture", x) } }
        val exif = File(dir, EXIF)
        val dot = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        exif.outputStream().use { dot.compress(Bitmap.CompressFormat.JPEG, 90, it) }; dot.recycle()
        fill(exif)
        File(dir, NAME).writeText(name)
        File(dir, ComputerJob.FILE).writeText(ComputerExport.of(c, dir, job, app, seed, keep(c)).encode())
        val to = File(root(c).apply { mkdirs() }, dir.name)
        check(dir.renameTo(to)) { "couldn't hand over ${dir.name}" }
    }

    /** "Develop here": every photo that isn't finished yet comes back to the phone's own queue, and is developed now. */
    fun takeBack(c: Context) { synchronized(moving) { for (d in waiting(c)) back(c, d) }; lastFailure = null; DevelopJobs.takeOrders?.invoke() }

    private val moving = Any()
    private fun back(c: Context, d: File) {
        if (File(d, SENT).exists()) prefs(c).let { p -> p.edit().putStringSet("pcDrop", p.getStringSet("pcDrop", emptySet())!! + d.name).apply() }
        File(d, SENT).delete(); File(d, HERE).createNewFile(); ShotStore.order(d, true)
        check(d.renameTo(File(ShotStore.root(c), d.name))) { "couldn't take back ${d.name}" }
    }

    /** Why the last round didn't get through (English), and why a computer last gave a photo back. */
    @Volatile var lastError: String? = null
    @Volatile var lastFailure: String? = null
    /** The gallery picture of a photo was replaced: its address and a small picture (any thread). */
    @Volatile var onPhoto: ((Uri, Bitmap) -> Unit)? = null

    private val missing = HashMap<String, Int>()

    /**
     * One visit to the NAS: fetches what is finished, then sends what is new ([send] = allowed now). Every step can be
     * cut off and is repeated by the next visit.
     */
    fun round(c: Context, n: Nas, send: Boolean = true, calm: () -> Unit = {}) {
        val done = n.folders(WorkFolder.DONE).toSet()
        // Photos taken back meanwhile: what a computer made of them (or would) isn't needed.
        val drop = prefs(c).getStringSet("pcDrop", emptySet())!!
        if (drop.isNotEmpty()) {
            val left = drop.filterNot { s ->
                if (s in done) { n.delete("${WorkFolder.DONE}/$s"); true }
                else if (n.move("${WorkFolder.INBOX}/$s", "${WorkFolder.INBOX}/$s${WorkFolder.TMP}")) { n.delete("${WorkFolder.INBOX}/$s${WorkFolder.TMP}"); true }
                else n.folders(WorkFolder.WORK).none { n.isFolder("${WorkFolder.WORK}/$it/$s") }
            }.toSet()
            prefs(c).edit().putStringSet("pcDrop", left).apply()
        }
        val sent = waiting(c).filter { File(it, SENT).exists() }
        for (d in sent.filter { it.name in done }) { calm(); fetch(c, n, d) }
        // A sent photo that is nowhere any more (the folder was emptied) is sent again; asked twice, as it may just be on its way.
        val rest = sent.filter { it.name !in done && it.exists() }
        if (rest.isNotEmpty()) {
            val there = HashSet(n.folders(WorkFolder.INBOX))
            for (pc in n.folders(WorkFolder.WORK)) there += n.folders("${WorkFolder.WORK}/$pc")
            for (d in rest) if (d.name in there) missing.remove(d.name) else {
                val times = (missing[d.name] ?: 0) + 1; missing[d.name] = times
                if (times >= 3) { missing.remove(d.name); File(d, SENT).delete() }
            }
        }
        if (!send) return
        for (d in waiting(c).filter { !File(it, SENT).exists() }) { calm(); send(n, d, calm) }
    }

    private fun send(n: Nas, d: File, calm: () -> Unit) {
        val to = "${WorkFolder.INBOX}/${d.name}"; val tmp = to + WorkFolder.TMP
        val job = File(d, ComputerJob.FILE).readText()
        val raw = Regex("(?m)^raw\\.file=(.+)$").find(job)?.groupValues?.get(1) ?: error("no RAW in ${d.name}")
        n.delete(tmp); n.makeFolders(tmp)
        for (f in listOf(WorkFolder.QUICK, ComputerJob.FILE, WorkFolder.JPEG, raw).map { File(d, it) }) if (f.exists()) f.inputStream().use { n.write("$tmp/${f.name}", Calm(it, calm)) }
        synchronized(moving) {
            if (!d.exists()) { n.delete(tmp); return }  // taken back meanwhile
            File(d, SENT).createNewFile()
            // Not renamed: an earlier visit got this far and was cut off, so the photo is there already.
            if (!n.move(tmp, to)) { if (n.isFolder(to)) n.delete(tmp) else { File(d, SENT).delete(); error("couldn't rename ${d.name} on the NAS") } }
        }
    }

    /** Shooting comes first: copying pauses during a series. */
    private class Calm(private val from: InputStream, private val calm: () -> Unit) : InputStream() {
        override fun read() = from.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int { calm(); return from.read(b, off, len) }
    }

    private fun fetch(c: Context, n: Nas, d: File) {
        val from = "${WorkFolder.DONE}/${d.name}"
        val error = WorkFolder.errorIn(n.text("$from/${WorkFolder.RESULT}"))
        if (error != null) {
            Log.w(TAG, "${d.name} not developed on the computer: $error")
            n.delete(from); File(d, SENT).delete()
            synchronized(moving) { if (d.exists()) back(c, d) }
            lastFailure = error
            DevelopJobs.takeOrders?.invoke()
            return
        }
        val got = File(d, "computer.jpg"); got.outputStream().use { n.read("$from/${WorkFolder.PHOTO}", it) }
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeFile(got.path, it) }
        check(size.outWidth > 0 && whole(got)) { "the finished photo of ${d.name} is cut off" }
        synchronized(moving) {
            if (!d.exists()) return
            if (!ShotStore.developed(d)) { toGallery(c, d, got); ShotStore.markDeveloped(d) }
            // Its DNG still has to reach the user's folder: the shoot screen does that, and clears the folder.
            if (ShotStore.sideDone(d)) d.deleteRecursively() else { File(d, SENT).delete(); d.renameTo(File(ShotStore.root(c), d.name)) }
        }
        n.delete(from)
    }

    private fun whole(f: File) = java.io.RandomAccessFile(f, "r").use { r -> r.length() > 4 && run { r.seek(r.length() - 2); r.read() == 0xFF && r.read() == 0xD9 } }

    /** The finished photo, with the EXIF the phone made for it, takes its quick picture's place in the gallery. */
    private fun toGallery(c: Context, d: File, photo: File) {
        val film = File(d, "film.jpg"); film.outputStream().use { o -> withExif(photo, File(d, EXIF), o) }
        val name = File(d, NAME).readText(); val cr = c.contentResolver
        fun put(u: Uri) = cr.openOutputStream(u, "wt")!!.use { o -> film.inputStream().use { it.copyTo(o, 1 shl 20) } }
        val old = ShotStore.entry(d)?.uri
        val state = old?.let { galleryState(c, it) }
        // Thrown away in the gallery while it was away: it stays away (its DNG is in the user's folder if those are kept).
        if (state == IN_BIN) return
        val uri = if (old != null && state == null) Uri.parse(old).also { u ->
            put(u); runCatching { cr.update(u, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) }, null, null) }
        } else {
            if (state == GONE && ShotStore.dngOf(d) != null && ShotStore.sideDone(d)) return
            val u = cr.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Safelight"); put(MediaStore.MediaColumns.IS_PENDING, 1)
                put(MediaStore.MediaColumns.DATE_TAKEN, ComputerJob.titleOf(File(d, ComputerJob.FILE).readText()).second)
            }) ?: error("MediaStore insert failed")
            ShotStore.setEntry(d, u.toString())
            put(u); cr.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null); u
        }
        onPhoto?.let { f ->
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(photo.path, o)
            val b = BitmapFactory.decodeFile(photo.path, BitmapFactory.Options().apply { inSampleSize = maxOf(1, o.outWidth / 240) })
            if (b != null) f(uri, b)
        }
    }

    /** [photo] with its EXIF block replaced by [exif]'s; its pixels and colour profile are copied as they are. */
    fun withExif(photo: File, exif: File, out: java.io.OutputStream) {
        val e = segments(exif.readBytes()).firstOrNull { it.third }
        val b = photo.readBytes(); val x = exif.readBytes()
        val s = segments(b)
        out.write(b, 0, 2)
        if (e != null) out.write(x, e.first, e.second)
        var at = 2
        for ((from, n, isExif) in s) { if (!(isExif && e != null)) out.write(b, from, n); at = from + n }
        out.write(b, at, b.size - at)
    }

    /** The header blocks of a JPEG before its picture data: where, how long, and whether it is the EXIF one. */
    private fun segments(b: ByteArray): List<Triple<Int, Int, Boolean>> {
        val l = ArrayList<Triple<Int, Int, Boolean>>(); var i = 2
        while (i + 10 < b.size && b[i] == 0xFF.toByte() && b[i + 1] != 0xDA.toByte()) {
            val n = 2 + ((b[i + 2].toInt() and 255) shl 8 or (b[i + 3].toInt() and 255))
            l += Triple(i, n, b[i + 1] == 0xE1.toByte() && String(b, i + 4, 4, Charsets.ISO_8859_1) == "Exif"); i += n
        }
        return l
    }

    const val IN_BIN = "bin"; const val GONE = "gone"
    /** Whether a gallery entry is still there, [IN_BIN] or [GONE]; null = there, or no clear answer. */
    fun galleryState(c: Context, uri: String): String? = try {
        val q = android.os.Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE) }
        c.contentResolver.query(Uri.parse(uri), arrayOf(MediaStore.MediaColumns.IS_TRASHED), q, null)?.use { r ->
            if (!r.moveToFirst()) GONE else if (r.getInt(0) == 1) IN_BIN else null }
    } catch (e: Exception) { null }

    // ---------- when ----------

    private fun athome(c: Context): Boolean {
        val m = c.getSystemService(ConnectivityManager::class.java) ?: return false
        val n = m.getNetworkCapabilities(m.activeNetwork ?: return false) ?: return false
        return listOf(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_ETHERNET, NetworkCapabilities.TRANSPORT_VPN).any { n.hasTransport(it) }
    }

    /** Is there anything to do on the NAS? */
    private fun work(c: Context) = place(c) != null && (waiting(c).isNotEmpty() || prefs(c).getStringSet("pcDrop", emptySet())!!.isNotEmpty())

    /** One visit if there is something to do; true = it went through. */
    private fun visit(c: Context): Boolean = synchronized(visiting) { try {
        if (athome(c)) connect(c).use { n ->
            val send = !charging(c) || c.getSystemService(BatteryManager::class.java)?.isCharging == true
            round(c, n, send) { while (true) { val w = DevelopJobs.waitMs(android.os.SystemClock.uptimeMillis()); if (w <= 0) break; Thread.sleep(w) } }
            lastError = null; true
        } else false
    } catch (e: Throwable) { Log.w(TAG, "visit", e); lastError = SmbNas.why(e); false } }
    private val visiting = Any()

    private var running: Job? = null
    /** Keeps visiting while Safelight is open and photos are away; afterwards Android calls [ComputerLinkJob]. */
    @Synchronized fun start(ctx: Context) {
        val c = ctx.applicationContext
        if (running?.isActive == true || !work(c)) return
        running = DevelopJobs.scope.launch(Dispatchers.IO) {
            var pause = FIRST_MS
            while (work(c) && Updater.inForeground) {
                pause = if (visit(c)) FIRST_MS else (pause * 2).coerceAtMost(LAST_MS)
                delay(pause)
            }
        }
    }

    fun schedule(c: Context) {
        if (!work(c)) return
        val js = c.getSystemService(JobScheduler::class.java) ?: return
        val charge = charging(c) && waiting(c).none { File(it, SENT).exists() }
        runCatching { js.schedule(JobInfo.Builder(JOB_ID, ComponentName(c, ComputerLinkJob::class.java)).setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .setRequiresCharging(charge).setBackoffCriteria(60_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL).setPersisted(true).build()) }
    }

    /** For [ComputerLinkJob]: up to [n] visits; true = nothing left. */
    internal suspend fun visits(c: Context, n: Int): Boolean {
        for (k in 0 until n) { if (!work(c)) return true; if (!visit(c)) return false; if (k < n - 1 && work(c)) delay(FIRST_MS) }
        return !work(c)
    }

    private const val JOB_ID = 7107
    private const val FIRST_MS = 10_000L
    private const val LAST_MS = 120_000L
}

/** Sends and fetches photos while Safelight is closed, when Android allows (on Wi-Fi). */
class ComputerLinkJob : JobService() {
    private var job: Job? = null
    override fun onStartJob(p: JobParameters): Boolean {
        job = DevelopJobs.scope.launch(Dispatchers.IO) { val done = ComputerLink.visits(applicationContext, 30); jobFinished(p, !done) }
        return true
    }
    override fun onStopJob(p: JobParameters): Boolean { job?.cancel(); return true }
}
