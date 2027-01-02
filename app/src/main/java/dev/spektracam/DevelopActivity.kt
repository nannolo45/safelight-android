package dev.spektracam

import android.graphics.SurfaceTexture
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 1.5.27: develop RAW video negatives (SFN_….mp4, see [NegativeRecorder]) with any look.
 * The clip is decoded into the same renderer as the live preview ([FilmRenderer]): the log curve is undone
 * ([CamDecode.NEGATIVE]), every frame is metered and exposed with its own recorded shutter and ISO, and the look runs
 * exactly as on the shoot screen. Play shows it; Develop draws every frame into a new film video (SFL_…_<look>.mp4) with
 * the negative's sound.
 */
class DevelopActivity : ComponentActivity() {

    /** [shot]: the look the clip was filmed with; [live]: the shoot screen's look as it is now. */
    private class Choice(val name: String, val recipe: Recipe, val live: Boolean = false, val shot: NegativeLook? = null)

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
    private lateinit var buttonRow: LinearLayout
    private val closeLooksOnBack = object : androidx.activity.OnBackPressedCallback(false) { override fun handleOnBackPressed() = showLooks(false) }
    private lateinit var playBtn: TextView
    private lateinit var devBtn: TextView
    private val prefs by lazy { getSharedPreferences("spektracam", MODE_PRIVATE) }
    private var clips = listOf<NegativeLook.Companion.Clip>()
    private var choices = listOf<Choice>()
    private var clip: NegativeLook.Companion.Clip? = null
    private lateinit var choice: Choice
    /** 1.5.211: every waiting clip is being developed as it was filmed ([quickDevelop]). */
    private var quick: kotlinx.coroutines.Job? = null
    private var quickHead = ""
    private var quickStop = false
    private var lutJob: kotlinx.coroutines.Job? = null
    private var job: kotlinx.coroutines.Job? = null
    private var developer: NegativeDeveloper? = null

    private fun dp(v: Float) = Ui.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Themes.apply(this)
        Luts.finish = Luts.finishFrom(prefs)
        FilmHues.mode = FilmHues.from(prefs)
        val lib = Store(this).loadLibrary()
        choices = listOf(Choice("Shoot screen's look" + (lib.active?.name?.let { " ($it)" } ?: ""), lib.working, live = true)) +
            lib.looks.map { Choice(it.name, it.recipe) } + LookLibrary.FILM_LOOKS.mapNotNull { f -> lib.byId(f.id)?.let { Choice(it.name, it.recipe) } }
        choice = choices[0]

        view = GLSurfaceView(this)
        renderer = FilmRenderer(view) { st -> texture = st }
        view.setEGLContextClientVersion(3)
        view.setEGLConfigChooser(FilmRenderer.configChooser())
        view.preserveEGLContextOnPause = true
        view.setRenderer(renderer)
        view.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        renderer.forNegatives(!Store(this).videoGrain)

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
        val buttons = LinearLayout(this).also { buttonRow = it }.apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8f), 0, dp(8f)) }
        playBtn = Ui.chip(this, "Play", false) { if (job != null) stopJob() else start(false) }
        devBtn = Ui.chip(this, "Develop", false) { if (job != null || quick != null) stopJob() else start(true) }
        buttons.addView(playBtn, LinearLayout.LayoutParams(0, dp(40f), 1f).apply { marginEnd = dp(8f) })
        buttons.addView(devBtn, LinearLayout.LayoutParams(0, dp(40f), 1f))
        root.addView(buttons)
        val clipHead = Ui.caps(this, "RAW videos (newest first)"); root.addView(clipHead)
        clipList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val clipScroll = ScrollView(this).apply { addView(clipList) }
        root.addView(clipScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        films = LabPickers.Film(this, Store(this), lib, { listOfNotNull(asShot()?.let { LookEntry("lab:shot", Tr.t("As shot"), it.recipe) }, LookEntry("lab:now", choices[0].name, lib.working)) }) { e ->
            choice = when (e.id) { "lab:shot" -> asShot() ?: choices[0]; "lab:now" -> choices[0]; else -> Choice(e.name, e.recipe) }
            buildLooks()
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
        if (intent.getBooleanExtra(EXTRA_QUICK, false)) { intent.removeExtra(EXTRA_QUICK); quickDevelop() }
    }

    /** The look [clip] was filmed with; null for clips from before 1.5.211. */
    private fun asShot(c: NegativeLook.Companion.Clip? = clip): Choice? = c?.let { NegativeLook.of(this, it.name) }?.let { Choice(it.title, it.recipe, shot = it) }

    /** Another clip: as it was filmed, unless a look was picked from the library. */
    private fun take(c: NegativeLook.Companion.Clip?) {
        clip = c
        if (choice.shot != null || choice.live) choice = asShot() ?: choices[0]
        buildLooks()
    }

    /**
     * 1.5.211 (Tom: quick develop, just like for photos): "Develop now" on the shoot screen: every waiting clip, oldest
     * first, with the look it was filmed with; then back to the camera. Stop, or leaving the page, ends it; a clip that
     * wasn't finished goes on waiting.
     */
    private fun quickDevelop() {
        val list = NegativeLook.waiting(this).reversed()
        if (list.isEmpty()) return
        val hidden = below.filter { it !== buttonRow }
        quick = lifecycleScope.launch {
            var ok = 0
            quickStop = false
            try {
                for (v in hidden) v.visibility = View.GONE
                playBtn.visibility = View.GONE; devBtn.text = Tr.t("Stop")
                var wait = 0
                while (texture == null && wait++ < 50) kotlinx.coroutines.delay(100)
                for ((i, c) in list.withIndex()) {
                    val shot = asShot(c) ?: continue
                    clip = c; choice = shot
                    quickHead = if (list.size > 1) Tr.t("Developing {0} of {1}").replace("{0}", "${i + 1}").replace("{1}", "${list.size}") + " · " else ""
                    status.text = quickHead + shot.name
                    applyLook(Luts.get(this@DevelopActivity, shot.recipe.base, paper = shot.recipe.paper))
                    if (quickStop) break
                    if (runClip(true)) ok++
                    if (quickStop) break
                }
            } finally {
                quick = null; quickHead = ""
                for (v in hidden) v.visibility = View.VISIBLE
                playBtn.visibility = View.VISIBLE; devBtn.text = Tr.t("Develop")
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            if (ok == list.size) {
                Tr.toast(this@DevelopActivity, if (ok == 1) Tr.t("1 RAW video developed: it's in your gallery") else Tr.t("{0} RAW videos developed: they're in your gallery").replace("{0}", "$ok"), android.widget.Toast.LENGTH_LONG).show()
                finish()
            } else { buildLooks(); buildClips(); if (quickStop) status.text = Tr.t("Stopped") }
        }
    }

    override fun onResume() { super.onResume(); view.onResume() }
    override fun onPause() { stopJob(); view.onPause(); super.onPause() }

    // ---------- lists ----------

    private fun buildLooks() {
        val n = Tr.t("Look")
        val name = if (choice.shot != null) Tr.t("As shot") + " · " + choice.name else choice.name
        lookRow.text = android.text.SpannableString(n + "\n" + name + "  ▾").apply {
            setSpan(android.text.style.RelativeSizeSpan(0.73f), 0, n.length, 0); setSpan(android.text.style.ForegroundColorSpan(Ui.SOFT), 0, n.length, 0)
        }
        films.select(tileName())
        applyLook()
    }

    private fun tileName() = if (choice.shot != null) Tr.t("As shot") else choice.name

    private fun showLooks(on: Boolean) {
        if (on) { films.fill(); films.select(tileName()) }
        else currentFocus?.let { (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(it.windowToken, 0) }
        for (v in below) v.visibility = if (on) View.GONE else View.VISIBLE
        picker.visibility = if (on) View.VISIBLE else View.GONE; closeLooksOnBack.isEnabled = on
    }

    /** [lut]: the look's table, when it is loaded already. */
    private fun applyLook(lut: Lut? = null) {
        val r = choice.recipe; val shot = choice.shot
        // 1.5.181: the shoot screen's look takes its Infrared filter along, as bloom and mist below.
        renderer.look = shot?.look() ?: r.simLook(0f).let { if (choice.live) Store(this).withInfrared(it) else it }
        // 1.5.96 (Tom): Settings › Video › "Film grain in video" also holds for developed RAW negatives.
        renderer.noGrain = !Store(this).videoGrain
        renderer.clipGrain = true
        // 1.5.97 (Tom): the bloom / mist filter as on the shoot screen: the shoot screen's look takes the filters that
        // were on there; another look its own saved filters (strength from the look, size from the filter's setting).
        val st = Store(this)
        renderer.diffuse = shot?.diffuse ?: if (choice.live) listOfNotNull(st.bloom.takeIf { st.filterOn("bloom") && it.on }, st.mist.takeIf { st.filterOn("mist") && it.on })
        else listOfNotNull(
            r.bloom.takeIf { it > 0 }?.let { Diffuse("bloom", it / 100f, st.prefs.getInt("bloomSize", 1).coerceIn(0, 2)) },
            r.mist.takeIf { it > 0 }?.let { Diffuse("mist", it / 100f, st.prefs.getInt("mistSize", 1).coerceIn(0, 2)) })
        // An older choice still loading must not land on top of this one.
        lutJob?.cancel()
        if (lut != null) renderer.setLut(lut) else lutJob = lifecycleScope.launch { renderer.setLut(Luts.get(this@DevelopActivity, r.base, paper = r.paper)) }
        view.requestRender()
    }

    private fun loadClips() {
        val out = NegativeLook.clips(this)
        clips = out
        if (clip == null) take(out.firstOrNull { it.name == intent.getStringExtra(EXTRA_CLIP) } ?: out.firstOrNull())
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
                if (job == null) { take(c); buildClips(); start(false) }
            }.apply { gravity = Gravity.CENTER_VERTICAL or Gravity.START }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40f)).apply { bottomMargin = dp(6f) })
        }
    }

    private fun setBusy(busy: Boolean, develop: Boolean) = runOnUiThread {
        playBtn.text = Tr.t(if (busy && !develop) "Stop" else "Play")
        devBtn.text = Tr.t(if (busy && develop) "Stop" else "Develop")
        playBtn.isEnabled = !busy || !develop
        devBtn.isEnabled = !busy || develop
        if (busy && develop) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else if (!busy && quick == null) window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (busy && develop) { progress.isIndeterminate = true; progress.progress = 0; progress.visibility = View.VISIBLE }
    }

    private fun showProgress(n: Int, total: Int) {
        if (total <= 0) { progress.isIndeterminate = true; return }
        progress.isIndeterminate = false
        progress.max = total
        progress.progress = minOf(n, total)
    }

    // ---------- play / develop ----------

    private fun start(develop: Boolean) { if (job == null) job = lifecycleScope.launch { try { runClip(develop) } finally { job = null } } }

    /** Plays or develops the chosen clip with the chosen look; true = it ran to its end (and the video is saved). */
    private suspend fun runClip(develop: Boolean): Boolean {
        val c = clip ?: return false
        val dev = developer ?: texture?.let { NegativeDeveloper(this, view, renderer, it) }?.also { developer = it } ?: run { status.text = Tr.t("Not ready yet, try again"); return false }
        val name = choice.name
        setBusy(true, develop)
        val res = try {
            dev.run(c.uri, c.name, name, develop) { n, total ->
                runOnUiThread {
                    val pct = if (develop && total > 0) " (${minOf(100, n * 100 / total)} %)" else ""
                    status.text = quickHead + (if (develop) Tr.t("Developing") + " " else "") + "$n" + (if (total > 0) " / $total" else "") + pct + " · $name"
                    if (develop) showProgress(n, total)
                }
            }
        } finally { setBusy(false, develop); progress.visibility = View.GONE }
        if (develop && res.done && res.uri != null) withContext(Dispatchers.IO) { NegativeLook.developed(this@DevelopActivity, c.name, res.uri) }
        // A quick development that didn't get to the end leaves no half clip behind; the negative goes on waiting.
        if (quick != null && !res.done && res.uri != null) try { contentResolver.delete(res.uri, null, null) } catch (e: Exception) { Log.w(TAG, "half clip", e) }
        status.text = when {
            res.stopped -> Tr.t("Stopped")
            res.error != null -> Tr.t("Development failed") + ": ${res.error}"
            develop -> Tr.t("Saved") + " → Movies/Safelight"
            else -> Tr.t("End of clip")
        }
        return res.done
    }

    private fun stopJob() { quickStop = true; developer?.cancel() }

    companion object {
        private const val TAG = "DevelopActivity"
        /** Start developing every waiting clip with the look it was filmed with. */
        const val EXTRA_QUICK = "quick"
        /** 1.5.213: the gallery opens the page on this clip (its file name). */
        const val EXTRA_CLIP = "clip"
    }
}
