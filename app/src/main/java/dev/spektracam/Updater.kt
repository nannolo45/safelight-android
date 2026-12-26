package dev.spektracam

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 1.5.133 (Tom: "pull updates from GitHub without downloading and installing the APK by hand").
 *
 * Builds are published as GitHub releases (tag `android-<versionName>`, asset `Safelight-<versionName>.apk`)
 * on [DEFAULT_REPO]. The app asks the GitHub API for the newest release, downloads its APK, checks that it is
 * Safelight, newer, and signed with the same key as the installed app, then hands it to Android's
 * PackageInstaller. A private repository needs a read-only access token (Settings › App › Updates).
 *
 * Nothing here ever pops up on the shoot screen: checks run from Settings, and the result shows there.
 */
object Updater {
    const val DEFAULT_REPO = "nannolo45/safelight-android"
    const val TAG_PREFIX = "android-"
    private const val PREFS = "updater"
    private const val K_REPO = "repo"
    private const val K_TOKEN = "token"
    private const val K_AUTO = "autoCheck"
    private const val K_LAST = "lastCheck"
    private const val K_LATEST = "latestJson"
    const val AUTO_EVERY_MS = 60L * 60 * 1000  // 1.5.140 (Tom): once an hour, said in the Updates card

    /** A build to install: either one release asset ([assetApiUrl]) or, from the [BRANCH] branch, [parts] joined in order. */
    class Release(val version: String, val tag: String, val notes: String, val assetName: String,
                  val assetApiUrl: String, val assetBrowserUrl: String, val size: Long, val published: String,
                  val parts: List<String> = emptyList(), val sha256: String = "") {
        fun toJson() = JSONObject().put("v", version).put("tag", tag).put("notes", notes).put("an", assetName)
            .put("api", assetApiUrl).put("web", assetBrowserUrl).put("size", size).put("pub", published)
            .put("parts", JSONArray(parts)).put("sha", sha256)
        companion object {
            fun fromJson(o: JSONObject) = Release(o.getString("v"), o.getString("tag"), o.optString("notes"), o.getString("an"),
                o.getString("api"), o.optString("web"), o.optLong("size"), o.optString("pub"),
                o.optJSONArray("parts")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty(), o.optString("sha"))
        }
    }

    /**
     * Builds also live on the `apk` branch (GitHub Actions can't always run, and these sessions can't make releases):
     * `latest.json` = {"version", "versionCode", "notes", "size", "sha256", "parts": ["Safelight-x.apk.001", ...]},
     * the APK split into parts under GitHub's 100 MB file limit. The branch is rewritten for every build.
     */
    const val BRANCH = "apk"

    fun fromManifest(json: String, repo: String): Release? {
        val o = JSONObject(json)
        val v = o.optString("version").takeIf { it.isNotBlank() } ?: return null
        val parts = o.optJSONArray("parts") ?: return null
        if (parts.length() == 0) return null
        val urls = List(parts.length()) { "https://api.github.com/repos/$repo/contents/${parts.getString(it)}?ref=$BRANCH" }
        return Release(v, TAG_PREFIX + v, o.optString("notes").trim(), "Safelight-$v.apk", urls[0], "", o.optLong("size"),
            o.optString("published"), urls, o.optString("sha256"))
    }

    sealed class Check {
        class Available(val release: Release) : Check()
        class UpToDate(val newest: String?) : Check()
        class Failed(val message: String) : Check()
    }

    // ---- settings ----
    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun repo(c: Context) = prefs(c).getString(K_REPO, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_REPO
    fun setRepo(c: Context, v: String) = prefs(c).edit().putString(K_REPO, v.trim().removePrefix("https://github.com/").trim('/')).apply()
    fun token(c: Context) = prefs(c).getString(K_TOKEN, null)?.takeIf { it.isNotBlank() }
    fun setToken(c: Context, v: String?) = prefs(c).edit().putString(K_TOKEN, v?.trim()).apply()
    fun autoCheck(c: Context) = prefs(c).getBoolean(K_AUTO, true)
    fun setAutoCheck(c: Context, on: Boolean) { prefs(c).edit().putBoolean(K_AUTO, on).apply(); schedule(c) }
    fun lastCheck(c: Context) = prefs(c).getLong(K_LAST, 0L)
    /** The newer release found by the last check, if it is still newer than what is installed. */
    fun pending(c: Context): Release? = prefs(c).getString(K_LATEST, null)?.let { runCatching { Release.fromJson(JSONObject(it)) }.getOrNull() }
        ?.takeIf { isNewer(it.version, installedVersion(c)) }
    fun dueForAutoCheck(c: Context, now: Long = System.currentTimeMillis()) = autoCheck(c) && now - lastCheck(c) > AUTO_EVERY_MS

    fun installedVersion(c: Context): String =
        runCatching { c.packageManager.getPackageInfo(c.packageName, 0).versionName }.getOrNull() ?: MainActivity.VERSION

    // ---- pure helpers (unit-tested) ----
    /** Numeric parts of a version or tag: "android-1.5.133" → [1, 5, 133]. */
    fun parts(v: String): List<Int> = Regex("\\d+").findAll(v.substringAfter(TAG_PREFIX)).map { it.value.toIntOrNull() ?: 0 }.toList()

    fun isNewer(candidate: String, installed: String): Boolean {
        val a = parts(candidate); val b = parts(installed)
        if (a.isEmpty()) return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** The newest non-draft Android release that carries an APK, from the GitHub releases list. */
    fun newestFrom(json: String): Release? {
        val arr = JSONArray(json)
        var best: Release? = null
        for (i in 0 until arr.length()) {
            val r = arr.getJSONObject(i)
            if (r.optBoolean("draft")) continue
            val tag = r.optString("tag_name")
            if (!tag.startsWith(TAG_PREFIX)) continue
            val assets = r.optJSONArray("assets") ?: continue
            var apk: JSONObject? = null
            for (j in 0 until assets.length()) { val a = assets.getJSONObject(j); if (a.optString("name").endsWith(".apk")) { apk = a; break } }
            apk ?: continue
            val v = tag.removePrefix(TAG_PREFIX)
            val rel = Release(v, tag, r.optString("body").trim(), apk.getString("name"), apk.getString("url"),
                apk.optString("browser_download_url"), apk.optLong("size"), r.optString("published_at"))
            if (best == null || isNewer(v, best.version)) best = rel
        }
        return best
    }

    // ---- network (call off the main thread) ----
    private fun open(url: String, token: String?, accept: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000; readTimeout = 30000; instanceFollowRedirects = false
            setRequestProperty("Accept", accept)
            setRequestProperty("User-Agent", "Safelight-Android")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
        }

    private fun errorText(code: Int, c: Context) = when (code) {
        401 -> "GitHub refused the access token. Check it in Updates."
        403 -> "GitHub refused the request (rate limit or token without access)."
        404 -> if (token(c) == null) "Repository not found. A private repository needs an access token." else "Repository not found, or the token can't read it."
        else -> "GitHub answered $code."
    }

    private fun fetchText(url: String, token: String?, accept: String): Pair<Int, String?> {
        val conn = open(url, token, accept)
        return try { val code = conn.responseCode; code to (if (code == 200) conn.inputStream.bufferedReader().use { it.readText() } else null) }
        finally { conn.disconnect() }
    }

    fun check(c: Context): Check = try {
        val repo = repo(c); val tok = token(c)
        val (code, body) = fetchText("https://api.github.com/repos/$repo/releases?per_page=30", tok, "application/vnd.github+json")
        val (mCode, mBody) = fetchText("https://api.github.com/repos/$repo/contents/latest.json?ref=$BRANCH", tok, "application/vnd.github.raw+json")
        if (code != 200 && mCode != 200) Check.Failed(errorText(code, c))
        else {
            val fromReleases = body?.let { runCatching { newestFrom(it) }.getOrNull() }
            val fromBranch = mBody?.let { runCatching { fromManifest(it, repo) }.getOrNull() }
            val newest = listOfNotNull(fromReleases, fromBranch).reduceOrNull { a, b -> if (isNewer(b.version, a.version)) b else a }
            val p = prefs(c).edit().putLong(K_LAST, System.currentTimeMillis())
            if (newest != null && isNewer(newest.version, installedVersion(c))) {
                p.putString(K_LATEST, newest.toJson().toString()).apply(); Check.Available(newest)
            } else { p.remove(K_LATEST).apply(); Check.UpToDate(newest?.version) }
        }
    } catch (e: Exception) {
        Check.Failed("No connection to GitHub (${e.javaClass.simpleName}).")
    }

    /** Downloads the release's APK into the cache, reporting progress 0..1. Returns the file, or throws with a message. */
    fun download(c: Context, r: Release, progress: (Float) -> Unit): File {
        val dir = File(c.cacheDir, "updates").apply { mkdirs() }
        markReady(c, null)
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, r.assetName.replace('/', '_'))
        if (r.parts.isNotEmpty()) return downloadParts(c, r, out, progress)
        // The asset API answers with a redirect to a signed download address; that one must not get the token.
        var conn = open(r.assetApiUrl, token(c), "application/octet-stream")
        var hops = 0
        while (conn.responseCode in 300..399 && hops++ < 5) {
            val loc = conn.getHeaderField("Location") ?: break
            conn.disconnect()
            conn = open(loc, null, "application/octet-stream")
        }
        if (conn.responseCode != 200) { val code = conn.responseCode; conn.disconnect(); throw IllegalStateException(errorText(code, c)) }
        val total = conn.contentLengthLong.takeIf { it > 0 } ?: r.size
        conn.inputStream.use { inp ->
            out.outputStream().use { o ->
                val buf = ByteArray(256 * 1024); var done = 0L; var lastP = -1
                while (true) {
                    val n = inp.read(buf); if (n < 0) break
                    o.write(buf, 0, n); done += n
                    if (total > 0) { val pc = (done * 100 / total).toInt(); if (pc != lastP) { lastP = pc; progress(done.toFloat() / total) } }
                }
            }
        }
        conn.disconnect()
        if (r.size > 0 && out.length() != r.size) throw IllegalStateException("The download was cut short. Try again.")
        return out
    }

    private fun downloadParts(c: Context, r: Release, out: File, progress: (Float) -> Unit): File {
        val md = MessageDigest.getInstance("SHA-256")
        var done = 0L
        out.outputStream().use { o ->
            for (url in r.parts) {
                var conn = open(url, token(c), "application/vnd.github.raw+json")
                var hops = 0
                while (conn.responseCode in 300..399 && hops++ < 5) {
                    val loc = conn.getHeaderField("Location") ?: break
                    conn.disconnect(); conn = open(loc, null, "application/octet-stream")
                }
                if (conn.responseCode != 200) { val code = conn.responseCode; conn.disconnect(); throw IllegalStateException(errorText(code, c)) }
                conn.inputStream.use { inp ->
                    val buf = ByteArray(256 * 1024); var lastP = -1
                    while (true) {
                        val n = inp.read(buf); if (n < 0) break
                        o.write(buf, 0, n); md.update(buf, 0, n); done += n
                        if (r.size > 0) { val pc = (done * 100 / r.size).toInt(); if (pc != lastP) { lastP = pc; progress(done.toFloat() / r.size) } }
                    }
                }
                conn.disconnect()
            }
        }
        if (r.size > 0 && out.length() != r.size) throw IllegalStateException("The download was cut short. Try again.")
        if (r.sha256.isNotBlank() && md.digest().joinToString("") { "%02x".format(it) } != r.sha256.lowercase())
            throw IllegalStateException("The download was cut short. Try again.")
        return out
    }

    // ---- 1.5.159 (Tom: Install only once the update is downloaded; Download, then Downloading) ----
    private const val K_READY = "readyVersion"
    /** The downloaded and checked APK of [r], if it is still in the cache (survives leaving Settings). */
    fun readyFile(c: Context, r: Release): File? {
        if (prefs(c).getString(K_READY, null) != r.version) return null
        val f = File(File(c.cacheDir, "updates"), r.assetName.replace('/', '_'))
        return f.takeIf { it.exists() && (r.size <= 0 || it.length() == r.size) }
    }
    fun markReady(c: Context, version: String?) = prefs(c).edit().putString(K_READY, version).apply()

    /** The APK must be Safelight, newer than what is installed, and signed with the same key. Returns null when fine. */
    fun verify(c: Context, apk: File): String? {
        val pm = c.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val info = pm.getPackageArchiveInfo(apk.path, flags) ?: return "The download isn't a readable app package."
        if (info.packageName != c.packageName) return "The download is a different app (${info.packageName})."
        val mine = pm.getPackageInfo(c.packageName, flags)
        if (info.longVersionCode <= mine.longVersionCode) return "The download isn't newer than the installed version."
        fun certs(p: android.content.pm.PackageInfo) = p.signingInfo?.apkContentsSigners?.map { sha256(it.toByteArray()) }?.toSet().orEmpty()
        val a = certs(info); val b = certs(mine)
        if (a.isEmpty() || a != b) return "The download is signed with a different key; Android would refuse it."
        return null
    }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    /** Android asks once per app whether it may install apps; this is the page that allows it. */
    fun canInstall(c: Context) = c.packageManager.canRequestPackageInstalls()
    fun allowInstallsIntent(c: Context) = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${c.packageName}"))

    /** Hands the APK to PackageInstaller. Android shows its own confirmation unless it lets the app update itself silently. */
    private const val K_SELF = "selfUpdateAt"
    /** True once, right after an update that Safelight itself started (within 10 minutes). */
    fun consumeSelfUpdate(c: Context): Boolean {
        val at = prefs(c).getLong(K_SELF, 0L); prefs(c).edit().remove(K_SELF).apply()
        return at > 0 && System.currentTimeMillis() - at < 10 * 60 * 1000L
    }

    fun install(c: Context, apk: File) {
        prefs(c).edit().putLong(K_SELF, System.currentTimeMillis()).commit()
        val pi = c.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(c.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            apk.inputStream().use { inp -> s.openWrite("base.apk", 0, apk.length()).use { o -> inp.copyTo(o, 256 * 1024); s.fsync(o) } }
            // 1.5.138: back to a broadcast (1.5.136's activity answer was held by ColorOS until Safelight came back):
            // the receiver opens the confirmation when it may, and otherwise posts a notification that does.
            val intent = Intent(c, InstallReceiver::class.java).setPackage(c.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            s.commit(PendingIntent.getBroadcast(c, id, intent, flags).intentSender)
        }
    }

    // ---- 1.5.138: prompting from the background and reopening (Tom, on ColorOS) ----
    /**
     * Android lets an app open a screen from the background only in a few cases; "Display over other apps"
     * is the one a person can grant. With it, the install prompt and the reopened camera come up by themselves.
     * Without it, both arrive as a notification to tap.
     */
    fun mayOpenFromBackground(c: Context) = Settings.canDrawOverlays(c)
    fun overlayIntent(c: Context) = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${c.packageName}"))

    private var resumed = 0
    @Volatile private var watching = false
    val inForeground get() = resumed > 0
    /** Android's confirmation, held until Safelight is back in front (or the notification is tapped). */
    @Volatile var pendingConfirm: Intent? = null

    /** Counts Safelight's visible screens, and shows a held confirmation as soon as one comes back. */
    fun watch(c: Context) {
        if (watching) return
        watching = true
        (c.applicationContext as android.app.Application).registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: android.app.Activity) {
                resumed++
                pendingConfirm?.let { pendingConfirm = null; cancelNote(a, NOTE_CONFIRM); runCatching { a.startActivity(it) } }
            }
            override fun onActivityPaused(a: android.app.Activity) { resumed = (resumed - 1).coerceAtLeast(0) }
            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) {}
            override fun onActivityStarted(a: android.app.Activity) {}
            override fun onActivityStopped(a: android.app.Activity) {}
            override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
            override fun onActivityDestroyed(a: android.app.Activity) {}
        })
    }

    const val NOTE_CONFIRM = 7101
    const val NOTE_UPDATED = 7102
    private const val CHANNEL = "updates"

    fun needsNotificationPermission(c: Context) = Build.VERSION.SDK_INT >= 33 &&
        c.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

    fun note(c: Context, id: Int, title: String, text: String, tap: PendingIntent) {
        val nm = c.getSystemService(android.app.NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(android.app.NotificationChannel(CHANNEL, Tr.t("Updates"), android.app.NotificationManager.IMPORTANCE_HIGH))
        val n = android.app.Notification.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_update)
            .setContentTitle(Tr.t(title)).setContentText(Tr.t(text)).setContentIntent(tap).setAutoCancel(true)
            .setCategory(android.app.Notification.CATEGORY_STATUS).build()
        runCatching { nm.notify(id, n) }
    }
    fun cancelNote(c: Context, id: Int) { c.getSystemService(android.app.NotificationManager::class.java)?.cancel(id) }

    // ---- 1.5.143 (Tom: tell me when there's a new version, with what's new) ----
    const val NOTE_AVAILABLE = 7103
    private const val K_NOTIFY = "notifyNew"
    private const val K_NOTIFIED = "notifiedVersion"
    fun notifyNew(c: Context) = prefs(c).getBoolean(K_NOTIFY, true)
    fun setNotifyNew(c: Context, on: Boolean) { prefs(c).edit().putBoolean(K_NOTIFY, on).apply(); schedule(c) }

    /** The release notes as short points: the bullet lines, without the "Safelight x.y.z" heading. */
    fun whatsNew(notes: String, max: Int = 5): List<String> {
        val lines = notes.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") && !Regex("^Safelight \\d").containsMatchIn(it) }
        val bullets = lines.filter { it.startsWith("- ") || it.startsWith("* ") || it.startsWith("• ") }.map { it.drop(2).trim() }
        return (bullets.ifEmpty { lines }).map { if (it.length > 140) it.take(137).trimEnd() + "…" else it }.take(max)
    }

    /** A notification for a newer version, once per version: what's new, and a tap that starts the update. */
    fun notifyAvailable(c: Context, r: Release) {
        if (!notifyNew(c) || prefs(c).getString(K_NOTIFIED, null) == r.version) return
        val nm = c.getSystemService(android.app.NotificationManager::class.java) ?: return
        if (!nm.areNotificationsEnabled()) return
        if (nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(android.app.NotificationChannel(CHANNEL, Tr.t("Updates"), android.app.NotificationManager.IMPORTANCE_HIGH))
        val points = whatsNew(r.notes)
        val open = Intent(c, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, "more")
            .putExtra(SettingsActivity.EXTRA_GROUP, "updates").putExtra(EXTRA_INSTALL, r.version)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val tap = PendingIntent.getActivity(c, 3, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val title = Tr.t("Safelight ${r.version} is available")
        val body = points.joinToString("\n") { "• $it" }.ifEmpty { Tr.t("Tap to see it in Updates") }
        val n = android.app.Notification.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_update)
            .setContentTitle(title).setContentText(points.firstOrNull() ?: Tr.t("Tap to see it in Updates"))
            .setStyle(android.app.Notification.BigTextStyle().bigText(body + "\n" + Tr.t("Tap to see it in Updates")))
            .setContentIntent(tap).setAutoCancel(true).setCategory(android.app.Notification.CATEGORY_RECOMMENDATION).build()
        runCatching { nm.notify(NOTE_AVAILABLE, n); prefs(c).edit().putString(K_NOTIFIED, r.version).apply() }
    }
    const val EXTRA_INSTALL = "updaterInstall"

    /** The camera's quiet hourly look at GitHub: nothing on screen, only the notification when something's new. */
    fun quietCheck(c: Context) {
        val app = c.applicationContext
        schedule(app)
        if (!dueForAutoCheck(app)) return
        prefs(app).edit().putLong(K_LAST, System.currentTimeMillis()).apply()  // no second check while this one runs
        Thread {
            (runCatching { check(app) }.getOrNull() as? Check.Available)?.let { notifyAvailable(app, it.release) }
        }.apply { isDaemon = true; name = "update-check" }.start()
    }

    /** Seen in Settings › App › Updates already: no notification for it. */
    fun markNotified(c: Context, version: String) = prefs(c).edit().putString(K_NOTIFIED, version).apply()

    // ---- 1.5.177 (Tom: update notifications don't always show) ----
    // Until now Safelight only looked when the camera came to the front (and a check from Settings used up
    // the hour without notifying), so a version released while Safelight sat closed went unannounced.
    // Now Android also runs an hourly background job, whether or not Safelight is open.
    private const val JOB_ID = 7104
    fun schedule(c: Context) {
        val js = c.getSystemService(android.app.job.JobScheduler::class.java) ?: return
        if (!autoCheck(c) || !notifyNew(c)) { js.cancel(JOB_ID); return }
        if (js.getPendingJob(JOB_ID) != null) return
        val job = android.app.job.JobInfo.Builder(JOB_ID, android.content.ComponentName(c, UpdateJob::class.java))
            .setPeriodic(AUTO_EVERY_MS, 15L * 60 * 1000)
            .setRequiredNetworkType(android.app.job.JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .build()
        runCatching { js.schedule(job) }
    }

    /** The background job's look at GitHub: a notification if there's a version not announced yet. */
    fun backgroundCheck(c: Context) {
        if (!autoCheck(c) || !notifyNew(c)) return
        (runCatching { check(c) }.getOrNull() as? Check.Available)?.let { notifyAvailable(c, it.release) }
    }

    /** Last install outcome, shown in Settings › App › Updates. */
    @Volatile var lastInstallMessage: String? = null
}

/** 1.5.177: Android runs this about once an hour, Safelight open or not (Updater.schedule). */
class UpdateJob : android.app.job.JobService() {
    override fun onStartJob(p: android.app.job.JobParameters): Boolean {
        Thread {
            try { Updater.backgroundCheck(applicationContext) } finally { jobFinished(p, false) }
        }.apply { isDaemon = true; name = "update-job" }.start()
        return true
    }
    override fun onStopJob(p: android.app.job.JobParameters) = true
}

/** Opens the camera again: after an update Android has closed the old version. */
internal fun relaunchCamera(c: Context) {
    val i = Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    if (Updater.mayOpenFromBackground(c)) { runCatching { c.startActivity(i) }; return }
    Updater.note(c, Updater.NOTE_UPDATED, "Safelight updated to ${Updater.installedVersion(c)}", "Tap to open the camera",
        PendingIntent.getActivity(c, 2, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
}

/** Receives PackageInstaller's answer: opens Android's confirmation (or a notification for it), or says why it failed. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (val st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = (if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else i.getParcelableExtra(Intent.EXTRA_INTENT)) ?: return
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (Updater.inForeground || Updater.mayOpenFromBackground(c)) { runCatching { c.startActivity(confirm) }; return }
                // In the background: held for when Safelight comes back, and a notification opens it now.
                Updater.pendingConfirm = confirm
                Updater.note(c, Updater.NOTE_CONFIRM, "Safelight update downloaded", "Tap to install",
                    PendingIntent.getActivity(c, 1, confirm, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            }
            PackageInstaller.STATUS_SUCCESS -> Updater.lastInstallMessage = "Updated."
            else -> {
                val msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                Updater.lastInstallMessage = if (st == PackageInstaller.STATUS_FAILURE_ABORTED) "Update cancelled." else "Android didn't install the update" + (msg?.let { ": $it" } ?: ".")
                android.os.Handler(android.os.Looper.getMainLooper()).post { Tr.toast(c, Updater.lastInstallMessage!!, android.widget.Toast.LENGTH_LONG).show() }
            }
        }
    }
}

/** The new version gets this right after an update; it reopens the camera (or posts a notification that does). */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action == Intent.ACTION_MY_PACKAGE_REPLACED && Updater.consumeSelfUpdate(c)) relaunchCamera(c)
    }
}
