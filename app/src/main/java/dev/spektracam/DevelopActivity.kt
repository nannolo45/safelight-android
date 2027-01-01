package dev.spektracam

import android.content.ContentUris
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.ViewGroup
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.io.File
import java.nio.ByteBuffer

/**
 * 1.5.27: develop RAW video negatives (SFN_….mp4, see [NegativeRecorder]) with any look.
 * The clip is decoded into the same renderer as the live preview ([FilmRenderer]): the log curve is undone
 * ([CamDecode.NEGATIVE]), every frame is metered and exposed with its own recorded shutter and ISO, and the look runs
 * exactly as on the shoot screen. Play shows it; Develop draws every frame into a new film video (SFL_…_<look>.mp4) with
 * the negative's sound.
 */
class DevelopActivity : ComponentActivity() {

    private class Clip(val uri: Uri, val name: String, val durationMs: Long)
    private class Choice(val name: String, val recipe: Recipe)

    private lateinit var view: GLSurfaceView
    private lateinit var renderer: FilmRenderer
    private var texture: SurfaceTexture? = null
    private lateinit var status: TextView
    /** 1.5.98 (Tom: no sign the video was being developed): frames done / total while developing. */
    private lateinit var progress: android.widget.ProgressBar
    private lateinit var clipList: LinearLayout
    private lateinit var lookRow: TextView
    private lateinit var films: LabPickers.Film
    private lateinit var picker: LinearLayout
    private var below = listOf<View>()
    private val closeLooksOnBack = object : androidx.activity.OnBackPressedCallback(false) { override fun handleOnBackPressed() = showLooks(false) }
    private lateinit var playBtn: TextView
    private lateinit var devBtn: TextView
    private val prefs by lazy { getSharedPreferences("spektracam", MODE_PRIVATE) }
    private var clips = listOf<Clip>()
    private var choices = listOf<Choice>()
    private var clip: Clip? = null
    private var choice = 0
    @Volatile private var job: Job? = null
    private val drawLock = Object()
    @Volatile private var lastDrawn = Long.MIN_VALUE

    private fun dp(v: Float) = Ui.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Themes.apply(this)
        Luts.finish = Luts.finishFrom(prefs)
        FilmHues.mode = FilmHues.from(prefs)
        val lib = Store(this).loadLibrary()
        choices = listOf(Choice("Shoot screen's look" + (lib.active?.name?.let { " ($it)" } ?: ""), lib.working)) +
            lib.looks.map { Choice(it.name, it.recipe) } + LookLibrary.FILM_LOOKS.mapNotNull { f -> lib.byId(f.id)?.let { Choice(it.name, it.recipe) } }

        view = GLSurfaceView(this)
        renderer = FilmRenderer(view) { st -> texture = st }
        view.setEGLContextClientVersion(3)
        view.setEGLConfigChooser(FilmRenderer.configChooser())
        view.preserveEGLContextOnPause = true
        view.setRenderer(renderer)
        view.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        renderer.calibration = Calibration.identity()
        renderer.autoWbOn = false
        renderer.ownWb = true
        renderer.rotateCw = true
        renderer.ownNr = true
        renderer.nrBoost = 2.2f
        renderer.devTnr = FilmRenderer.DEV_TNR_K
        renderer.meterMode = "average"
        renderer.onDrawn = { ts -> synchronized(drawLock) { lastDrawn = ts; drawLock.notifyAll() } }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.INK)
            setPadding(dp(16f), dp(8f), dp(16f), dp(12f))
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(Ui.label(this, "Lab", 20f, Ui.PAPER), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(TextView(this).apply {
            text = "✕"; textSize = 18f; gravity = Gravity.CENTER; setTextColor(Ui.PAPER)
            contentDescription = "Close"
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(44f), dp(44f)))
        root.addView(header)
        // 1.5.101: one Develop page, Photos | Videos (Tom picked mockup C).
        root.addView(Ui.segmented(this, DevelopPhotosActivity.TABS, 2) {
            if (it < 2) { startActivity(android.content.Intent(this, DevelopPhotosActivity::class.java).putExtra(DevelopPhotosActivity.EXTRA_TAB, it)); overridePendingTransition(0, 0); finish() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8f) })
        root.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.3f))
        status = Ui.label(this, "", 12f, Ui.SOFT).apply { typeface = Ui.mono; setPadding(0, dp(6f), 0, dp(6f)) }
        root.addView(status)
        progress = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            visibility = View.GONE
            progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Ui.LINE)
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
        }
        root.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(10f)).apply { bottomMargin = dp(6f) })
        // 1.5.207 (Tom: pickers that look nice): the look opens as canisters under the picture, as in the photo lab.
        lookRow = TextView(this).apply {
            textSize = 15f; setTextColor(Ui.PAPER); gravity = Gravity.CENTER_VERTICAL; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(12f), 0, dp(12f), 0)
            background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f))
            setOnClickListener { showLooks(true) }
        }
        root.addView(lookRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f)).apply { topMargin = dp(4f) })
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8f), 0, dp(8f)) }
        playBtn = Ui.chip(this, "Play", false) { if (job != null) stopJob() else start(false) }
        devBtn = Ui.chip(this, "Develop", false) { if (job != null) stopJob() else start(true) }
        buttons.addView(playBtn, LinearLayout.LayoutParams(0, dp(40f), 1f).apply { marginEnd = dp(8f) })
        buttons.addView(devBtn, LinearLayout.LayoutParams(0, dp(40f), 1f))
        root.addView(buttons)
        val clipHead = Ui.caps(this, "RAW videos (newest first)"); root.addView(clipHead)
        clipList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val clipScroll = ScrollView(this).apply { addView(clipList) }
        root.addView(clipScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        films = LabPickers.Film(this, Store(this), lib, { listOf(LookEntry("lab:now", choices[0].name, lib.working)) }) { e ->
            choice = if (e.id == "lab:now") 0 else choices.indexOfLast { it.name == e.name && it.recipe == e.recipe }.coerceAtLeast(0); buildLooks()
        }
        picker = Ui.vstack(this, 8f).apply {
            visibility = View.GONE
            addView(LinearLayout(this@DevelopActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(Ui.label(context, "Look", 17f, Ui.PAPER))
                addView(films.search, LinearLayout.LayoutParams(0, dp(40f), 1f).apply { marginStart = dp(12f); marginEnd = dp(8f) })
                addView(Ui.chip(context, "Done", true, 40f) { showLooks(false) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40f)))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44f)))
            addView(ScrollView(this@DevelopActivity).apply { addView(films.content) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        root.addView(picker, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 2f))
        below = listOf(lookRow, buttons, clipHead, clipScroll)
        setContentView(root)
        onBackPressedDispatcher.addCallback(this, closeLooksOnBack)

        buildLooks()
        loadClips()
    }

    override fun onResume() { super.onResume(); view.onResume() }
    override fun onPause() { stopJob(); view.onPause(); super.onPause() }

    // ---------- lists ----------

    private fun buildLooks() {
        val c = choices.getOrNull(choice) ?: return
        val n = Tr.t("Look")
        lookRow.text = android.text.SpannableString(n + "\n" + c.name + "  ▾").apply {
            setSpan(android.text.style.RelativeSizeSpan(0.73f), 0, n.length, 0); setSpan(android.text.style.ForegroundColorSpan(Ui.SOFT), 0, n.length, 0)
        }
        films.select(c.name)
        applyLook()
    }

    private fun showLooks(on: Boolean) {
        if (on) { films.fill(); films.select(choices.getOrNull(choice)?.name) }
        else currentFocus?.let { (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(it.windowToken, 0) }
        for (v in below) v.visibility = if (on) View.GONE else View.VISIBLE
        picker.visibility = if (on) View.VISIBLE else View.GONE; closeLooksOnBack.isEnabled = on
    }

    private fun applyLook() {
        val r = choices.getOrNull(choice)?.recipe ?: return
        // 1.5.181: the shoot screen's look takes its Infrared filter along, as bloom and mist below.
        renderer.look = r.simLook(0f).let { if (choice == 0) Store(this).withInfrared(it) else it }
        // 1.5.96 (Tom): Settings › Video › "Film grain in video" also holds for developed RAW negatives.
        renderer.noGrain = !Store(this).videoGrain
        renderer.clipGrain = true
        // 1.5.97 (Tom): the bloom / mist filter as on the shoot screen: the shoot screen's look takes the filters that
        // were on there; another look its own saved filters (strength from the look, size from the filter's setting).
        val st = Store(this)
        renderer.diffuse = if (choice == 0) listOfNotNull(st.bloom.takeIf { st.filterOn("bloom") && it.on }, st.mist.takeIf { st.filterOn("mist") && it.on })
        else listOfNotNull(
            r.bloom.takeIf { it > 0 }?.let { Diffuse("bloom", it / 100f, st.prefs.getInt("bloomSize", 1).coerceIn(0, 2)) },
            r.mist.takeIf { it > 0 }?.let { Diffuse("mist", it / 100f, st.prefs.getInt("mistSize", 1).coerceIn(0, 2)) })
        lifecycleScope.launch { renderer.setLut(Luts.get(this@DevelopActivity, r.base, paper = r.paper)) }
        view.requestRender()
    }

    private fun loadClips() {
        val out = ArrayList<Clip>()
        try {
            contentResolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DURATION),
                "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ?", arrayOf(NegLog.PREFIX + "%"),
                "${MediaStore.Video.Media.DATE_ADDED} DESC")?.use { c ->
                while (c.moveToNext()) out += Clip(ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, c.getLong(0)), c.getString(1), c.getLong(2))
            }
        } catch (e: Exception) { Log.w(TAG, "query", e) }
        clips = out
        if (clip == null) clip = out.firstOrNull()
        buildClips()
        status.text = if (out.isEmpty()) "No RAW videos yet. Choose Settings › Video › Codec › HEVC + RAW or H.264 + RAW, then record." else "Tap a clip, choose a look, then Play or Develop."
    }

    private fun buildClips() {
        clipList.removeAllViews()
        for (c in clips) {
            val on = c.uri == clip?.uri
            val sec = c.durationMs / 1000
            val side = File(File(filesDir, "negatives"), c.name + ".txt").exists()
            clipList.addView(Ui.chip(this, "${c.name}  ·  ${sec / 60}:${"%02d".format(sec % 60)}" + if (side) "" else "  ·  no exposure data", on) {
                if (job == null) { clip = c; buildClips(); start(false) }
            }.apply { gravity = Gravity.CENTER_VERTICAL or Gravity.START }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40f)).apply { bottomMargin = dp(6f) })
        }
    }

    private fun setBusy(busy: Boolean, develop: Boolean) = runOnUiThread {
        playBtn.text = Tr.t(if (busy && !develop) "Stop" else "Play")
        devBtn.text = Tr.t(if (busy && develop) "Stop" else "Develop")
        playBtn.isEnabled = !busy || !develop
        devBtn.isEnabled = !busy || develop
        if (busy && develop) { progress.isIndeterminate = true; progress.progress = 0; progress.visibility = View.VISIBLE }
    }

    private fun showProgress(n: Int, total: Int) {
        if (total <= 0) { progress.isIndeterminate = true; return }
        progress.isIndeterminate = false
        progress.max = total
        progress.progress = minOf(n, total)
    }

    // ---------- play / develop ----------

    private fun start(develop: Boolean) {
        val c = clip ?: return
        val st = texture ?: run { status.text = Tr.t("Not ready yet, try again"); return }
        val ch = choices.getOrNull(choice) ?: return
        view.queueEvent { renderer.resetTemporal() }
        val j = Job(c, ch, develop, st)
        job = j
        setBusy(true, develop)
        j.start()
    }

    private fun stopJob() { job?.cancelled = true }

    /** Exposure per frame from the negative's side file: pts (µs) → exposure ns, ISO. */
    private class Exposures(val f: Float, val pts: LongArray, val exp: LongArray, val iso: IntArray) {
        fun at(ptsUs: Long): Int {
            if (pts.isEmpty()) return -1
            var lo = 0; var hi = pts.size - 1
            while (lo < hi) { val m = (lo + hi) / 2; if (pts[m] < ptsUs) lo = m + 1 else hi = m }
            return if (lo > 0 && kotlin.math.abs(pts[lo - 1] - ptsUs) < kotlin.math.abs(pts[lo] - ptsUs)) lo - 1 else lo
        }
        companion object {
            fun load(file: File): Exposures {
                val p = ArrayList<Long>(); val e = ArrayList<Long>(); val i = ArrayList<Int>()
                var f = 1.8f
                if (file.exists()) file.forEachLine { line ->
                    val t = line.trim().split(' ')
                    if (t[0] == "neg1") t.firstOrNull { it.startsWith("f=") }?.substring(2)?.toFloatOrNull()?.let { f = it }
                    else if (t.size >= 3) { p += t[0].toLong(); e += t[1].toLong(); i += t[2].toInt() }
                }
                return Exposures(f, p.toLongArray(), e.toLongArray(), i.toIntArray())
            }
        }
    }

    private inner class Job(val c: Clip, val look: Choice, val develop: Boolean, val st: SurfaceTexture) : Thread("develop") {
        @Volatile var cancelled = false

        override fun run() {
            var ex: MediaExtractor? = null
            var dec: MediaCodec? = null
            var surface: Surface? = null
            var rec: VideoRecorder? = null
            var result = ""
            try {
                val exps = Exposures.load(File(File(filesDir, "negatives"), c.name + ".txt"))
                val x = MediaExtractor().also { ex = it }
                x.setDataSource(this@DevelopActivity, c.uri, null)
                var vt = -1; var at = -1
                for (i in 0 until x.trackCount) {
                    val m = x.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                    if (vt < 0 && m.startsWith("video/")) vt = i
                    if (at < 0 && m.startsWith("audio/")) at = i
                }
                check(vt >= 0) { "no video in the file" }
                val fmt = x.getTrackFormat(vt)
                val w = fmt.getInteger(MediaFormat.KEY_WIDTH); val h = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                val rot = if (fmt.containsKey(MediaFormat.KEY_ROTATION)) fmt.getInteger(MediaFormat.KEY_ROTATION) else 90
                val fps = if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) fmt.getInteger(MediaFormat.KEY_FRAME_RATE) else 30
                val total = if (fmt.containsKey(MediaFormat.KEY_DURATION)) (fmt.getLong(MediaFormat.KEY_DURATION) * fps / 1_000_000L).toInt() else 0
                x.selectTrack(vt)
                val firstPts = x.sampleTime.coerceAtLeast(0L)
                renderer.setBufferSize(w, h)

                if (develop) {
                    val suffix = "_" + look.name.replace(Regex("[^A-Za-z0-9]+"), "").take(24)
                    val audio = if (at >= 0) VideoRecorder.AudioCopy(x.getTrackFormat(at)) { write -> copyAudio(c.uri, at, firstPts, write) } else null
                    val r = VideoRecorder(this@DevelopActivity, VideoMode(w, h, fps), Store(this@DevelopActivity).videoCodec == "hevc", "max",
                        false, false, rot, prefix = "SFL_", suffix = suffix, audioCopy = audio) { uri, err ->
                        runOnUiThread { progress.visibility = View.GONE; status.text = if (uri != null) Tr.t("Saved") + " → Movies/Safelight" else Tr.t("Development failed") + ": ${err ?: ""}" }
                    }
                    r.start()
                    rec = r
                    val attached = java.util.concurrent.CountDownLatch(1)
                    var ok = false
                    view.queueEvent { ok = renderer.attachRecorder(r); attached.countDown() }
                    attached.await(3, java.util.concurrent.TimeUnit.SECONDS)
                    check(ok) { "the encoder refused the surface" }
                }

                val d = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!).also { dec = it }
                surface = Surface(st)
                d.configure(fmt, surface, null, 0)
                d.start()
                val info = MediaCodec.BufferInfo()
                val base = System.nanoTime()
                val wall0 = System.nanoTime()
                var inEos = false
                var n = 0
                while (!cancelled) {
                    if (!inEos) {
                        val ii = d.dequeueInputBuffer(5_000)
                        if (ii >= 0) {
                            val buf = d.getInputBuffer(ii)!!
                            val sz = x.readSampleData(buf, 0)
                            if (sz < 0) { d.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true }
                            else { d.queueInputBuffer(ii, 0, sz, x.sampleTime, 0); x.advance() }
                        }
                    }
                    val oi = d.dequeueOutputBuffer(info, 5_000)
                    if (oi < 0) continue
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (info.size > 0 || !eos) {
                        val pts = info.presentationTimeUs
                        val ts = base + (pts - firstPts) * 1000
                        val k = exps.at(pts - firstPts)
                        if (k >= 0) {
                            renderer.noteFrame(ts, exps.exp[k].toDouble() * exps.iso[k], CamDecode.NEGATIVE)
                            renderer.sceneEv = AutoExposure.sceneEv(exps.exp[k], exps.iso[k], exps.f)
                            renderer.frameIso = exps.iso[k]
                        } else renderer.noteFrame(ts, 0.0, CamDecode.NEGATIVE)
                        if (!develop) {
                            val due = wall0 + (pts - firstPts) * 1000
                            val wait = (due - System.nanoTime()) / 1_000_000
                            if (wait > 0) sleep(minOf(wait, 200))
                        }
                        d.releaseOutputBuffer(oi, ts)
                        // Wait for this frame to be drawn (and, developing, encoded) before handing over the next.
                        synchronized(drawLock) {
                            val until = System.currentTimeMillis() + 600
                            while (lastDrawn != ts && System.currentTimeMillis() < until && !cancelled) drawLock.wait(50)
                        }
                        n++
                        if (n % 5 == 0) runOnUiThread {
                            val pct = if (develop && total > 0) " (${minOf(100, n * 100 / total)} %)" else ""
                            status.text = (if (develop) Tr.t("Developing") + " " else "") + "$n" + (if (total > 0) " / $total" else "") + pct + " · ${look.name}"
                            if (develop) showProgress(n, total)
                        }
                    } else d.releaseOutputBuffer(oi, false)
                    if (eos) break
                }
                result = if (cancelled) "stopped" else "done"
            } catch (t: Throwable) {
                Log.e(TAG, "develop", t)
                result = "failed: ${t.message}"
            } finally {
                try { dec?.stop() } catch (_: Exception) {}
                try { dec?.release() } catch (_: Exception) {}
                try { ex?.release() } catch (_: Exception) {}
                val r = rec
                if (r != null) {
                    val done = java.util.concurrent.CountDownLatch(1)
                    view.queueEvent { try { renderer.detachRecorder() } catch (_: Exception) {}; done.countDown() }
                    done.await(2, java.util.concurrent.TimeUnit.SECONDS)
                    r.stop()
                }
                surface?.release()
                job = null
                setBusy(false, develop)
                val msg = result
                runOnUiThread {
                    // Still writing the file: the bar runs on until it is saved (see the onDone callback).
                    if (r != null && msg == "done") progress.isIndeterminate = true else progress.visibility = View.GONE
                    if (r == null || msg != "done") status.text = when { msg == "done" -> Tr.t("End of clip"); msg == "stopped" -> Tr.t("Stopped"); else -> msg } else status.text = Tr.t("Finishing the file…")
                }
            }
        }
    }

    /** Every sound sample of [uri]'s track [track], timed from the first video frame. */
    private fun copyAudio(uri: Uri, track: Int, firstPts: Long, write: (ByteBuffer, MediaCodec.BufferInfo) -> Unit) {
        val ax = MediaExtractor()
        try {
            ax.setDataSource(this, uri, null)
            ax.selectTrack(track)
            val buf = ByteBuffer.allocateDirect(1 shl 20)
            while (true) {
                buf.clear()
                val n = ax.readSampleData(buf, 0)
                if (n < 0) break
                val t = ax.sampleTime - firstPts
                if (t >= 0) {
                    val flags = if (ax.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    write(buf, MediaCodec.BufferInfo().apply { set(0, n, t, flags) })
                }
                ax.advance()
            }
        } finally { ax.release() }
    }

    companion object { private const val TAG = "DevelopActivity" }
}
