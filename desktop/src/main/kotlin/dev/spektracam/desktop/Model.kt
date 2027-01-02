package dev.spektracam.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
import java.awt.image.BufferedImage
import java.io.File
import java.util.Properties
import javax.imageio.ImageIO

/** What the window shows, and the work behind it. State is written from the worker and read by Compose. */
class Model(private val home: File, val version: String, private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)) {
    private val props = Properties().apply { File(home, "settings.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }
    private fun put(k: String, v: String) { props[k] = v; home.mkdirs(); File(home, "settings.properties").outputStream().use { props.store(it, "Safelight") } }

    /** The computer's name on the NAS: its own plus a few letters, as two may have the same name. */
    val name: String = props.getProperty("name") ?: run {
        val host = try { java.net.InetAddress.getLocalHost().hostName } catch (e: Exception) { "computer" }
        (host.substringBefore('.').replace(Regex("[^A-Za-z0-9-]"), "").take(24).ifEmpty { "computer" } + "-" + List(4) { ('a'..'z').random() }.joinToString("")).also { put("name", it) }
    }

    var folder by mutableStateOf(props.getProperty("folder")?.let { File(it) }); private set
    var paused by mutableStateOf(props.getProperty("paused") == "true"); private set
    var online by mutableStateOf(false); private set
    var items by mutableStateOf(listOf<Station.Item>()); private set
    var current by mutableStateOf<Station.Item?>(null); private set
    class Done(val title: String, val at: Long, val thumb: BufferedImage?, val error: String?)
    var finished by mutableStateOf(listOf<Done>()); private set

    private var station: Station? = null
    private var jobs: Job? = null

    fun start() { loadFinished(); folder?.let { run(it) } }

    fun choose(f: File) { put("folder", f.path); folder = f; items = emptyList(); run(f) }

    fun pause(on: Boolean) { paused = on; put("paused", "$on"); station?.stop = on }

    private fun run(f: File) {
        station?.stop = true; val before = jobs
        jobs = scope.launch {
            before?.cancelAndJoin()
            val s = Station(f, name, { p -> Model::class.java.getResourceAsStream("/$p") ?: error("$p is missing") })
            station = s; s.stop = paused
            s.onProgress = { current = it }; s.onFinished = { addFinished(it) }
            launch(Dispatchers.IO) { while (isActive) { s.alive(); s.rescue(); delay(Station.BEAT_MS) } }
            launch(Dispatchers.IO) { while (isActive) { look(s); delay(2000) } }
            while (isActive) {
                var worked = false
                if (!paused && online) try { worked = s.developNext() } catch (e: Station.Stopped) {} catch (e: CancellationException) { throw e } catch (e: Exception) { /* the folder went away: look() shows it, and it is tried again */ }
                current = null
                if (worked) look(s) else delay(2000)
            }
        }
    }

    private fun look(s: Station) { val ok = try { s.ready() } catch (e: Exception) { false }; online = ok; items = if (ok) try { s.waiting() } catch (e: Exception) { items } else emptyList() }

    fun close() { station?.stop = true; runBlocking { withTimeoutOrNull(3000) { jobs?.cancelAndJoin() } } }

    // ---------- finished today: small pictures kept on this computer, since the phone takes the photos away ----------

    private val thumbs = File(home, "finished")
    private fun today(t: Long) = java.time.Instant.ofEpochMilli(t).atZone(java.time.ZoneId.systemDefault()).toLocalDate() == java.time.LocalDate.now()

    @Synchronized private fun addFinished(f: Station.Finished) {
        val t = f.photo?.let { Pictures.thumb(it, 240) }
        try {
            thumbs.mkdirs()
            if (t != null) ImageIO.write(t, "jpg", File(thumbs, "${f.at}.jpg"))
            File(thumbs, "${f.at}.txt").writeText(f.title + "\n" + (f.error ?: ""))
        } catch (e: java.io.IOException) {}
        finished = (listOf(Done(f.title, f.at, t, f.error)) + finished).filter { today(it.at) }
    }

    private fun loadFinished() {
        finished = thumbs.listFiles { f -> f.name.endsWith(".txt") }.orEmpty().mapNotNull { f ->
            val at = f.name.removeSuffix(".txt").toLongOrNull() ?: return@mapNotNull null
            val pic = File(thumbs, "$at.jpg")
            if (!today(at)) { f.delete(); pic.delete(); return@mapNotNull null }
            val l = f.readLines()
            Done(l.getOrElse(0) { "" }, at, if (pic.exists()) ImageIO.read(pic) else null, l.getOrNull(1)?.takeIf { it.isNotEmpty() })
        }.sortedByDescending { it.at }
    }
}
