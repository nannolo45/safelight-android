package dev.spektracam

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 1.5.101 (Tom: develop older photos again with another look; picked mockup C, plus white balance and exposure):
 * the Develop page's Photos side. A grid of the RAW photos Safelight kept (newest first); tick one or many, pick a
 * look, white balance and exposure, and Develop saves a new JPEG for each next to the original. Tapping a photo shows
 * it big: as shot on the left, the new development on the right (drag the divider). Videos → [DevelopActivity].
 *
 * 1.5.207 (Tom: "developing as a separate process, like film"): this is the lab. To develop = the photos that wait in
 * [ShotStore] (Develop later); Developed = the ones with a kept RAW, as before. Every photo has its own settings
 * ([LabPlan]: look, paper, push, white balance, exposure): a change goes to all ticked photos at once, or to the one
 * shown big when none is ticked, so a roll is set group by group and then developed in one go. 1.5.207 (Tom picked the
 * light table, with the contact sheet's controls): the waiting photos lie as a strip of film under the big picture, and
 * the looks, papers and light open as pictures ([LabPickers]) while the photo stays in view.
 */
class DevelopPhotosActivity : ComponentActivity() {

    private class Choice(val name: String, val recipe: Recipe)

    /** A photo in the grid: a waiting one ([dir]) or one with a kept RAW ([item]). */
    private class Pic(val dir: java.io.File?, val item: PhotoRedevelop.Item?) {
        val key: String get() = dir?.name ?: item!!.dng.toString()
        val name: String get() = item?.name ?: dir!!.name
        /** How it was shot. */
        var shot: LabPlan? = null
        /** How it is to be developed; null = as it was shot. */
        var plan: LabPlan? = null
        var takenAt = item?.takenAt ?: 0L
        var iso: Int? = null; var exposureNs: Long? = null
        var hasDng = true
        /** Its picture in the gallery. */
        var picture: android.net.Uri? = item?.jpeg
        var loaded = false
        override fun equals(other: Any?) = other is Pic && other.key == key
        override fun hashCode() = key.hashCode()
    }

    private val prefs by lazy { getSharedPreferences("spektracam", MODE_PRIVATE) }
    private val store by lazy { Store(this) }
    private lateinit var split: SplitView
    private lateinit var info: TextView
    private lateinit var progress: ProgressBar
    private lateinit var lookRow: TextView
    private lateinit var wbRow: TextView
    private lateinit var grid: LinearLayout
    private lateinit var devBtn: TextView
    private lateinit var allBtn: TextView

    private lateinit var paperRow: TextView
    private lateinit var tuneBox: LinearLayout
    private lateinit var gridHead: TextView
    private lateinit var sheet: LinearLayout
    private lateinit var settings: LinearLayout
    /** An open picker (look, paper, white balance) with its title: it takes the place of everything under the photo. */
    private lateinit var panel: LinearLayout
    private lateinit var panelTitle: TextView
    /** What the open picker shows, null = none open. */
    private var open: View? = null
    private lateinit var panelBody: ScrollView
    private lateinit var films: LabPickers.Film
    private lateinit var papers: LabPickers.Papers
    private lateinit var light: LabPickers.Light
    private val closePanelOnBack = object : androidx.activity.OnBackPressedCallback(false) { override fun handleOnBackPressed() = closePanel() }
    private var tab = WAITING
    private var items = listOf<Pic>()
    private var choices = listOf<Choice>()
    /** 1.5.191: as bright as the original photo ([PhotoRedevelop.matchEv]); the exposure set for it comes on top. */
    private var match = true
    private lateinit var matchRow: Switch
    /** The matched exposures found so far (null = no match), for the photo, look and white balance they belong to. */
    private val matches = java.util.concurrent.ConcurrentHashMap<Triple<PhotoRedevelop.Item, Recipe, PhotoRedevelop.Wb>, java.util.Optional<Float>>()
    private var current: Pic? = null
    private val picked = LinkedHashSet<Pic>()
    private val done = HashSet<Pic>()
    private var shown = PAGE
    private val thumbs = HashMap<String, Bitmap?>()
    /** Waiting photos' small pictures with their chosen settings. */
    private val proofs = HashMap<String, Pair<LabPlan, Bitmap>>()
    private var proofJob: Job? = null
    /** Photos sent off in this visit, for the progress line. */
    private var sent = 0
    private var wasBusy = false

    /** The DNG of the photo shown big (kept while it stays shown). */
    private var currentDng: Pair<PhotoRedevelop.Item, DngReader.Dng>? = null
    private var previewJob: Job? = null
    private var batch: Job? = null

    private fun dp(v: Float) = Ui.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Themes.apply(this)
        MainActivity.applyProcessingPrefs(prefs)
        val lib = store.loadLibrary()
        // Standard camera is the phone's own picture: nothing to develop with.
        choices = (listOf(Choice(lib.active?.name ?: Tr.t("Shoot screen's look"), lib.working)) + lib.looks.map { Choice(it.name, it.recipe) } +
            LookLibrary.FILM_LOOKS.mapNotNull { f -> lib.byId(f.id)?.let { Choice(it.name, it.recipe) } }).filter { !it.recipe.phone }

        tab = intent.getIntExtra(EXTRA_TAB, -1).takeIf { it in WAITING..DEVELOPED } ?: if (ShotStore.list(ShotStore.root(this)).isNotEmpty()) WAITING else DEVELOPED

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.INK)
            setPadding(dp(16f), dp(8f), dp(16f), dp(12f))
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(Ui.label(this, "Lab", 20f, Ui.PAPER), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        // 1.5.188: the grain zoom, when it is switched on.
        if (GrainZoomActivity.on(this)) header.addView(Ui.chip(this, "Grain", false, 36f) {
            current?.picture?.let { GrainZoomActivity.open(this, it) } ?: Tr.toast(this, "This photo has no saved picture", android.widget.Toast.LENGTH_SHORT).show()
        }.apply { contentDescription = Tr.t("Zoom into the grain") }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36f)).apply { marginEnd = dp(4f) })
        header.addView(TextView(this).apply {
            text = "✕"; textSize = 18f; gravity = Gravity.CENTER; setTextColor(Ui.PAPER)
            contentDescription = Tr.t("Close")
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(44f), dp(44f)))
        root.addView(header)
        root.addView(Ui.segmented(this, TABS, tab) {
            if (it != 2) { if (it != tab) { startActivity(Intent(this, DevelopPhotosActivity::class.java).putExtra(EXTRA_TAB, it)); overridePendingTransition(0, 0); finish() } } else { startActivity(Intent(this, DevelopActivity::class.java)); overridePendingTransition(0, 0); finish() }
        }, Ui.matchWrap().apply { bottomMargin = dp(8f) })

        split = SplitView(this).apply { setMessage(if (tab == WAITING) "Pick a photo below" else "Pick a RAW photo below") }
        root.addView(split, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        info = Ui.label(this, "", 12f, Ui.SOFT).apply { typeface = Ui.mono; setPadding(0, dp(6f), 0, dp(4f)) }
        root.addView(info)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            visibility = View.GONE; max = 1000
            progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Ui.LINE)
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
        }
        root.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8f)).apply { bottomMargin = dp(4f) })

        // The light table (the kept photos, of which there can be hundreds: a contact sheet).
        val headRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        gridHead = Ui.caps(this, if (tab == WAITING) "To develop · tick to set several together" else "RAW photos · tick to develop several")
        headRow.addView(gridHead, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        allBtn = Ui.label(this, "Select all", 13f, Ui.SOFT).apply {
            gravity = Gravity.CENTER; setPadding(dp(8f), 0, 0, 0)
            setOnClickListener {
                if (busy()) return@setOnClickListener
                if (picked.isNotEmpty()) picked.clear() else picked.addAll(items)
                buildGrid(); settingsChanged(); updateButtons()
            }
        }
        headRow.addView(allBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40f)))
        grid = if (tab == WAITING) LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = LabPickers.FilmStripDrawable(dp(1f).toFloat())
            setPadding(dp(4f), dp(LabPickers.FilmStripDrawable.HOLES.toFloat()), dp(4f), 0)
        } else Ui.vstack(this, 4f)
        sheet = Ui.vstack(this, 0f).apply {
            addView(headRow, Ui.matchWrap())
            if (tab == WAITING) addView(FrameLayout(this@DevelopPhotosActivity).apply {
                background = Ui.rounded(LabPickers.FilmStripDrawable.GLOW, dp(4f).toFloat()); setPadding(0, dp(7f), 0, dp(7f))
                addView(android.widget.HorizontalScrollView(this@DevelopPhotosActivity).apply { isHorizontalScrollBarEnabled = false; isFillViewport = true; addView(grid) })
            }, Ui.matchWrap())
            else addView(ScrollView(this@DevelopPhotosActivity).apply { addView(grid) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        root.addView(sheet, if (tab == WAITING) Ui.matchWrap() else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // The settings of the ticked photos.
        val col = Ui.vstack(this, 0f).apply { setPadding(0, dp(8f), 0, 0) }; settings = col
        lookRow = dropRow("Look") { openPanel("Look", films.content, films.search) }
        col.addView(lookRow, rowLp())
        paperRow = dropRow("Paper") { openPanel("Paper", papers.content) }
        wbRow = dropRow("White balance") { openPanel("White balance", light.content) }
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(paperRow, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = dp(6f) })
            addView(wbRow, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }, rowLp())
        tuneBox = Ui.vstack(this, 2f)
        col.addView(tuneBox, Ui.matchWrap())
        match = prefs.getBoolean("developMatch", true)
        matchRow = Switch(this).apply {
            text = Tr.t("As bright as the original photo"); setTextColor(Ui.PAPER); textSize = 14f; isChecked = match
            val st = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = android.content.res.ColorStateList(st, intArrayOf(Ui.ACCENT, Ui.SOFT))
            trackTintList = android.content.res.ColorStateList(st, intArrayOf((Ui.ACCENT and 0x00FFFFFF) or 0x88000000.toInt(), Ui.C3))
            setOnCheckedChangeListener { _, on -> match = on; prefs.edit().putBoolean("developMatch", on).apply(); refreshPreview() }
        }
        if (tab == DEVELOPED) col.addView(matchRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44f)))
        root.addView(col, Ui.matchWrap())

        devBtn = TextView(this).apply {
            gravity = Gravity.CENTER; textSize = 15f; typeface = Fonts.sansSemi; setTextColor(Ui.ON)
            background = Ui.rounded(Ui.ACCENT, dp(Ui.R_CONTROL).toFloat())
            setOnClickListener { if (busy()) stopBatch() else if (tab == WAITING) sendOff() else startBatch() }
        }
        root.addView(devBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f)).apply { topMargin = dp(8f) })
        films = LabPickers.Film(this, store, lib, ::firstLooks) { e -> if (e.id == AS_SHOT) asShot() else edit { it.withLook(e.name, e.recipe) } }
        papers = LabPickers.Papers(this, lifecycleScope) { i ->
            // Slides and B&W among the ticked photos have no paper to change.
            edit { l -> ownPaper(l.recipe.base)?.let { own -> l.copy(recipe = l.recipe.copy(paper = if (own == PAPERS[i]) 0 else i + 1)) } ?: l }
        }
        light = LabPickers.Light(this, { name, w -> edit { it.copy(wb = if (name == "Custom") CUSTOM else w) } }) { k -> edit { it.copy(wb = PhotoRedevelop.Wb(PhotoRedevelop.Wb.KELVIN, k)) } }
        panelTitle = Ui.label(this, "", 17f, Ui.PAPER)
        panelBody = ScrollView(this)
        panel = Ui.vstack(this, 8f).apply {
            visibility = View.GONE; setPadding(0, dp(6f), 0, 0)
            addView(LinearLayout(this@DevelopPhotosActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44f)))
            addView(panelBody, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        root.addView(panel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.7f))
        setContentView(root)
        onBackPressedDispatcher.addCallback(this, closePanelOnBack)

        settingsChanged()
        loadItems()
        // The waiting photos are developed by the shoot screen's queue: this page looks at where it is.
        if (tab == WAITING) lifecycleScope.launch { while (isActive) { delay(400); watch() } }
    }

    override fun onDestroy() { batch?.cancel(); previewJob?.cancel(); proofJob?.cancel(); super.onDestroy() }

    private fun rowLp() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f)).apply { bottomMargin = dp(6f) }

    /** 1.5.89 pattern: one row with the current choice and ▾; tap opens the list under it. */
    private fun dropRow(name: String, onClick: () -> Unit) = TextView(this).apply {
        textSize = 15f; setTextColor(Ui.PAPER); gravity = Gravity.CENTER_VERTICAL; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(12f), 0, dp(12f), 0)
        background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f))
        tag = name
        setOnClickListener { onClick() }
    }

    private fun openPanel(name: String, content: View, beside: View? = null) {
        open = content
        if (content === films.content) films.fill()
        settingsChanged()
        panelTitle.text = Tr.t(name)
        (panel.getChildAt(0) as LinearLayout).apply {
            removeAllViews()
            addView(panelTitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(beside ?: View(context), LinearLayout.LayoutParams(0, dp(40f), 1f).apply { marginStart = dp(12f); marginEnd = dp(8f) })
            addView(Ui.chip(context, Tr.t("Done"), true, 40f) { closePanel() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40f)))
        }
        panelBody.removeAllViews(); panelBody.addView(content); panelBody.scrollTo(0, 0)
        for (v in listOf(sheet, settings, devBtn)) v.visibility = View.GONE
        panel.visibility = View.VISIBLE; closePanelOnBack.isEnabled = true
    }

    private fun closePanel() {
        currentFocus?.let { (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(it.windowToken, 0) }
        for (v in listOf(sheet, settings, devBtn)) v.visibility = View.VISIBLE
        open = null; panel.visibility = View.GONE; closePanelOnBack.isEnabled = false
    }

    /** As shot, and the shoot screen's look while it has changes that aren't saved. */
    private fun firstLooks(): List<LookEntry> {
        val shot = targets().firstNotNullOfOrNull { it.shot }
        return listOfNotNull(shot?.let { LookEntry(AS_SHOT, Tr.t("As shot"), it.recipe) },
            choices[0].takeIf { c -> !c.recipe.phone && choices.drop(1).none { it.name == c.name && it.recipe == c.recipe } }?.let { LookEntry("lab:now", it.name, it.recipe) })
    }

    // ---------- settings of the ticked photos ----------

    /** The photos a change goes to: the ticked ones, else the one shown big. */
    private fun targets(): List<Pic> = items.filter { it in picked }.ifEmpty { listOfNotNull(current) }

    private fun planOf(p: Pic): LabPlan = p.plan ?: p.shot ?: LabPlan(choices[0].recipe, choices[0].name)

    /** Changes the settings of every target; a waiting photo keeps them in its folder. */
    private fun edit(f: (LabPlan) -> LabPlan) = editEach { _, l -> f(l) }

    private fun editEach(f: (Pic, LabPlan) -> LabPlan) {
        if (busy()) { Tr.toast(this, "Wait until the photos are developed, or tap Stop", android.widget.Toast.LENGTH_SHORT).show(); return }
        val t = targets()
        if (t.isEmpty()) { Tr.toast(this, "Tick a photo first", android.widget.Toast.LENGTH_SHORT).show(); return }
        for (p in t) {
            val n = f(p, planOf(p))
            p.plan = n.takeIf { it != p.shot }
            p.dir?.let { d -> try { if (d.exists()) LabPlan.set(d, p.plan) } catch (e: Exception) { Log.w(TAG, "settings of ${d.name}", e) } }
        }
        settingsChanged(); buildGrid(); updateButtons()
        if (current in t) refreshPreview() else show(t[0])
        freshProofs()
    }

    /** One text for all targets, or "Different" when they don't agree. */
    private fun <T> same(t: List<LabPlan>, f: (LabPlan) -> T): T? = t.map(f).distinct().singleOrNull()

    private fun settingsChanged() {
        val t = targets().map { planOf(it) }.ifEmpty { listOf(LabPlan(choices[0].recipe, choices[0].name)) }
        lookRow.text = setting("Look", same(t) { it.title })
        // Paper: only where the film is printed (not slides and B&W).
        val printed = t.filter { ownPaper(it.recipe.base) != null }
        paperRow.visibility = if (printed.isEmpty()) View.GONE else View.VISIBLE
        if (printed.isEmpty() && open === papers.content) closePanel()
        films.select(t.takeIf { targets().isNotEmpty() && targets().all { p -> p.shot != null && planOf(p).let { l -> l.recipe == p.shot!!.recipe && l.title == p.shot!!.title } } }?.let { Tr.t("As shot") } ?: same(t) { it.title })
        paperRow.text = setting("Paper", same(printed) { paperOf(it.recipe)?.name }?.let { Tr.t(it) })
        // Only worth its small prints when it is on screen.
        if (printed.isNotEmpty() && open === papers.content) papers.show(printed[0].recipe.base, same(printed) { paperOf(it.recipe) })
        val wb = same(t) { it.wb }
        wbRow.text = setting("White balance", wb?.let { wbText(it, current.takeIf { c -> targets() == listOf(c) }) })
        light.show(wb?.let { wbName0(it) }, wb?.takeIf { it.mode == PhotoRedevelop.Wb.KELVIN }?.kelvin ?: 5500)
        tuneBox.removeAllViews()
        val push = same(t) { it.recipe.push }; val ev = same(t) { it.ev }
        tuneBox.addView(Ui.slider(this, "Push / pull", -2, 2, push ?: 0, 0, valueWidthDp = 60f, fmt = { if (it == 0) Tr.t("Normal") else Look.evLabel(it.toFloat()) }, step = 1,
            onDone = { v -> edit { it.copy(recipe = it.recipe.copy(push = v)) } }) {}, Ui.matchWrap())
        tuneBox.addView(Ui.slider(this, "Exposure", -6, 6, ev ?: 0, 0, valueWidthDp = 60f, fmt = { Look.evLabel(it / 3f) }, step = 1,
            onDone = { v -> edit { it.copy(ev = v) } }) {}, Ui.matchWrap())
    }

    /** A settings button: its name small, the value of the ticked photos under it ([value] null: they don't agree). */
    private fun setting(name: String, value: String?): CharSequence = android.text.SpannableString(Tr.t(name) + "\n" + (value ?: Tr.t("Different")) + "  ▾").apply {
        val n = Tr.t(name).length
        setSpan(android.text.style.RelativeSizeSpan(0.73f), 0, n, 0); setSpan(android.text.style.ForegroundColorSpan(Ui.SOFT), 0, n, 0)
    }

    private fun paperOf(r: Recipe): Paper? = PAPERS.getOrNull(r.paper - 1) ?: ownPaper(r.base)

    private fun customWb(wb: PhotoRedevelop.Wb) = wb.mode == PhotoRedevelop.Wb.KELVIN && PhotoRedevelop.WB_CHOICES.none { it.first != "Custom" && it.second == wb } || wb == CUSTOM

    /** The choice [wb] belongs to in [PhotoRedevelop.WB_CHOICES]. */
    private fun wbName0(wb: PhotoRedevelop.Wb) = if (customWb(wb)) "Custom" else PhotoRedevelop.WB_CHOICES.first { it.first != "Custom" && (it.second == wb || it.second.mode == wb.mode && wb.mode != PhotoRedevelop.Wb.KELVIN) }.first

    private fun wbText(wb: PhotoRedevelop.Wb, one: Pic?): String {
        val name = wbName0(wb)
        // As shot shows the Kelvin of the DNG's own light; Auto is measured when developing.
        val k = when (wb.mode) {
            PhotoRedevelop.Wb.KELVIN -> wb.kelvin
            PhotoRedevelop.Wb.AS_SHOT -> currentDng?.takeIf { it.first == one?.item }?.second?.let { d -> d.kelvinOf(d.neutral).takeIf { !it.isNaN() }?.toInt() }
            else -> null
        }
        return Tr.t(name) + (k?.let { "  ${(it / 50) * 50} K" } ?: "")
    }

    private fun wbName(wb: PhotoRedevelop.Wb): String = if (customWb(wb)) "${wb.kelvin} K" else PhotoRedevelop.WB_CHOICES.first { it.second.mode == wb.mode && (wb.mode != PhotoRedevelop.Wb.KELVIN || it.second == wb) }.first

    /** Back to the look each photo was shot with. */
    private fun asShot() = editEach { p, l -> p.shot?.let { l.withLook(it.title, it.recipe) } ?: l }

    // ---------- photos ----------

    private fun loadItems() {
        lifecycleScope.launch {
            items = withContext(Dispatchers.IO) { if (tab == WAITING) waiting() else PhotoRedevelop.list(this@DevelopPhotosActivity).map { Pic(null, it) } }
            // 1.5.213: photos chosen in the gallery: ticked when there are several, and the first one shown big.
            val asked = intent.getStringArrayListExtra(EXTRA_STAMPS).orEmpty().let { a -> items.filter { p -> a.any { it in p.name } } }
            if (asked.size > 1) { picked.addAll(asked); shown = maxOf(shown, items.indexOf(asked.last()) + 1) }
            if (items.isEmpty()) emptyPage() else show(asked.firstOrNull() ?: items[0])
            buildGrid(); updateButtons(); freshProofs()
        }
    }

    private fun emptyPage() {
        current = null; split.before = null; split.after = null
        split.setMessage(if (tab == WAITING) "No photos waiting" else "No RAW photos yet")
        info.text = Tr.t(if (tab == WAITING) "Turn on Develop later (Settings › Photo › Development): your next photos wait here until you develop them."
            else "Turn on Settings › Photo › Files › DNG + XMP; photos taken with it can be developed again here.")
        settingsChanged()
    }

    /** The photos still to be developed, oldest first like a roll. */
    private fun waiting(): List<Pic> = ShotStore.list(ShotStore.root(this)).mapNotNull { dir ->
        try {
            val job = ShotStore.read(dir)
            // The phone's own picture has nothing to develop.
            if (job.recipe.phone && job.shot.raw == null && job.shot.jpeg.isEmpty()) return@mapNotNull null
            Pic(dir, null).apply {
                shot = LabPlan(job.recipe, job.title); plan = LabPlan.of(dir); loaded = true
                takenAt = job.shot.takenAt; iso = job.shot.iso; exposureNs = job.shot.exposureNs; hasDng = job.shot.raw != null && ShotStore.dngOf(dir) != null
                picture = ShotStore.entry(dir)?.let { android.net.Uri.parse(it.uri) }
            }
        } catch (e: Exception) { Log.w(TAG, "waiting photo ${dir.name}", e); null }
    }

    /** A kept photo's look and settings from its sidecar, read once. */
    private fun load(p: Pic) {
        val it = p.item ?: return
        if (p.loaded) return
        val n = PhotoRedevelop.shotLook(this, it)
        p.shot = it.shotRecipe?.takeIf { r -> !r.phone }?.let { r -> LabPlan(r, n ?: Tr.t("As shot")) }
        p.loaded = true
    }

    private fun buildGrid() {
        grid.removeAllViews()
        val list = items.take(shown)
        if (tab == WAITING) { buildStrip(list); return }
        val cols = 4
        val size = (resources.displayMetrics.widthPixels - dp(32f) - dp(4f) * (cols - 1)) / cols
        for (r in list.indices step cols) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until cols) {
                val it = list.getOrNull(r + c)
                val lp = LinearLayout.LayoutParams(0, size, 1f).apply { if (c > 0) marginStart = dp(4f) }
                row.addView(if (it == null) View(this) else tile(it), lp)
            }
            grid.addView(row, Ui.matchWrap())
        }
        allBtn.text = Tr.t(if (picked.isNotEmpty()) "Clear" else "Select all")
        if (items.size > shown) grid.addView(Ui.chip(this, Tr.t("Show more") + " (${items.size - shown})", false) { shown += PAGE; buildGrid() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40f)).apply { topMargin = dp(4f) })
    }

    /** The waiting photos as frames of a film strip; each one's look is printed on the film's edge under it. */
    private fun buildStrip(list: List<Pic>) {
        for (p in list) grid.addView(tile(p), LinearLayout.LayoutParams(dp(78f), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(3f); marginEnd = dp(3f) })
        allBtn.text = Tr.t(if (picked.isNotEmpty()) "Clear" else "Select all")
        if (items.size > shown) grid.addView(Ui.chip(this, Tr.t("Show more") + " (${items.size - shown})", false) { shown += PAGE; buildGrid() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(FRAME)).apply { marginStart = dp(6f); marginEnd = dp(6f) })
    }

    /** Ticks the photos from the last ticked one (or the one shown big) up to [item]. */
    private fun tickUpTo(item: Pic) {
        if (busy()) return
        val to = items.indexOf(item); val from = items.indexOf(picked.lastOrNull() ?: current).let { if (it < 0) to else it }
        for (i in if (from <= to) from..to else from downTo to) picked.add(items[i])
        buildGrid(); settingsChanged(); updateButtons()
    }

    private fun tile(item: Pic): View {
        val film = tab == WAITING
        val f = FrameLayout(this)
        val isCur = item == current
        f.background = Ui.rounded(Ui.CHIP, dp(3f).toFloat(), if (isCur) Ui.ACCENT else Ui.LINE, dp(if (isCur) 2f else 1f))
        f.setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        f.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val tagView = TextView(this).apply { textSize = 9f; setTextColor(Ui.PAPER); setBackgroundColor(0xBF0E0D0C.toInt()); setPadding(dp(3f), 0, dp(3f), 0); maxLines = 1 }
        if (film) {
            f.background = Ui.rounded(if (isCur) Ui.ACCENT else 0xFF000000.toInt(), dp(2f).toFloat())
            tagView.setBackgroundColor(0); tagView.setTextColor(LabPickers.FilmStripDrawable.PRINT); tagView.textSize = 10f; tagView.ellipsize = android.text.TextUtils.TruncateAt.END; tagView.gravity = Gravity.CENTER_VERTICAL
        } else f.addView(tagView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
        if (item in done) f.addView(TextView(this).apply { text = Tr.t("new"); textSize = 9f; setTextColor(Ui.ON); setBackgroundColor(Ui.ACCENT); setPadding(dp(3f), 0, dp(3f), 0) },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END))
        val on = item in picked
        val tick = TextView(this).apply {
            text = if (on) "✓" else ""; textSize = 12f; gravity = Gravity.CENTER; setTextColor(Ui.ON)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(if (on) Ui.ACCENT else 0x660E0D0C); setStroke(dp(1.5f), if (on) Ui.ACCENT else Ui.PAPER)
            }
            contentDescription = Tr.t(if (on) "Untick" else "Tick")
            setOnClickListener {
                if (busy()) return@setOnClickListener
                if (!picked.remove(item)) picked.add(item)
                buildGrid(); settingsChanged(); updateButtons()
            }
        }
        // A 44 dp touch area around the 22 dp circle.
        f.addView(FrameLayout(this).apply {
            addView(tick, FrameLayout.LayoutParams(dp(22f), dp(22f), Gravity.TOP or Gravity.END).apply { topMargin = dp(3f); marginEnd = dp(3f) })
            setOnClickListener { tick.performClick() }
        }, FrameLayout.LayoutParams(dp(44f), dp(44f), Gravity.TOP or Gravity.END))
        f.contentDescription = item.name
        f.setOnClickListener { if (current != item) show(item) }
        f.setOnLongClickListener { tickUpTo(item); true }
        // Its look at the bottom: the chosen one in the accent colour. The picture shows it too, once its small development is there.
        if (item.plan != null) tagView.setBackgroundColor((Ui.ACCENT and 0x00FFFFFF) or 0xD9000000.toInt()).also { tagView.setTextColor(Ui.ON) }
        proofs[item.key]?.takeIf { it.first == (item.plan ?: item.shot) }?.let { img.setImageBitmap(it.second) } ?: if (thumbs.containsKey(item.key)) img.setImageBitmap(thumbs[item.key]) else lifecycleScope.launch {
            val bm = withContext(Dispatchers.IO) {
                item.picture?.let { u -> try { contentResolver.loadThumbnail(u, Size(240, 240), null) } catch (e: Exception) { null } }
            }
            thumbs[item.key] = bm
            img.setImageBitmap(bm)
        }
        if (item.loaded) tagView.text = planOf(item).title else {
            tagView.text = item.item!!.stamp.takeLast(6).let { if (it.length == 6) "${it.take(2)}:${it.substring(2, 4)}" else "" }
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { load(item) }
                (item.plan ?: item.shot)?.let { tagView.text = it.title }
                if (item in targets()) settingsChanged()
            }
        }
        if (film) return Ui.vstack(this).apply {
            addView(f, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(FRAME)))
            // The holes of the strip show between the frame and the print.
            addView(tagView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(LabPickers.FilmStripDrawable.EDGE.toFloat())).apply { topMargin = dp(LabPickers.FilmStripDrawable.HOLES.toFloat()) })
        }
        return f
    }

    private fun updateButtons() {
        if (batch != null) return
        if (tab == WAITING && busy()) {
            // With Develop later off every photo is on its way already: nothing to stop.
            val can = DevelopJobs.hold && items.any { ShotStore.ordered(it.dir!!) }
            devBtn.text = Tr.t(if (can) "Stop after this photo" else "Developing"); devBtn.alpha = if (can) 1f else 0.5f
            return
        }
        val n = toDevelop().size
        devBtn.text = when {
            n == 0 -> Tr.t("Develop")
            n == 1 -> Tr.t("Develop 1 photo")
            tab == WAITING && picked.isEmpty() -> Tr.t("Develop all {0} photos").replace("{0}", n.toString())
            else -> Tr.t("Develop {0} photos").replace("{0}", n.toString())
        }
        devBtn.alpha = if (n > 0) 1f else 0.5f
    }

    /** The ticked photos; none ticked = every waiting photo, or the kept one shown big. */
    private fun toDevelop(): List<Pic> = items.filter { it in picked }.ifEmpty { if (tab == WAITING) items else listOfNotNull(current) }

    /** Shows [item] big: as shot (its saved photo) against the new development. */
    private fun show(item: Pic) {
        current = item
        if (currentDng?.first != item.item) currentDng = null
        split.before = null; split.after = null; split.setMessage("Reading the RAW…")
        buildGrid()
        // On the light table its frame comes into view.
        if (tab == WAITING) grid.post { grid.getChildAt(items.indexOf(item))?.let { f -> f.requestRectangleOnScreen(android.graphics.Rect(-f.width / 2, 0, f.width * 3 / 2, f.height)) } }
        info.text = Tr.t("Reading the RAW…")
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { load(item) }
            if (current == item) { settingsChanged(); updateButtons() }
            val before = withContext(Dispatchers.IO) { item.picture?.let { u -> decodeScaled(u, 1600) } }
            if (current == item) split.before = before
        }
        refreshPreview()
    }

    private fun decodeScaled(u: android.net.Uri, max: Int): Bitmap? = try {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, o) }
        var s = 1
        while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= max) s *= 2
        contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = s }) }
    } catch (e: Exception) { null }

    /** The exposure that matches the original's brightness, or null (off, no original, or no match). Remembered. */
    private suspend fun matched(item: PhotoRedevelop.Item, dng: DngReader.Dng, r: Recipe, wb: PhotoRedevelop.Wb): Float? {
        if (!match) return null
        val key = Triple(item, r, wb)
        matches[key]?.let { return it.orElse(null) }
        val ev = PhotoRedevelop.matchEv(this, item, dng, r, wb)
        matches[key] = java.util.Optional.ofNullable(ev)
        return ev
    }

    /** A quick development (RAW binned) of the photo shown big, with its settings. Never beside another development ([DevelopJobs.queue]). */
    private fun refreshPreview() {
        val pic = current ?: return
        previewJob?.cancel()
        previewJob = lifecycleScope.launch {
            delay(120)
            try {
                withContext(Dispatchers.IO) { load(pic) }
                val p = planOf(pic)
                if (pic.dir != null) {
                    info.text = describe(pic, pic.iso, pic.exposureNs)
                    if (p.wb.mode == PhotoRedevelop.Wb.KELVIN && !pic.hasDng) info.text = "${info.text} · " + Tr.t("white balance as shot: no RAW")
                    val bm = proof(pic, p, 4)
                    if (isActive && current == pic && bm != null) split.after = bm
                    return@launch
                }
                val item = pic.item!!
                val dng = currentDng?.takeIf { it.first == item }?.second ?: withContext(Dispatchers.IO) { PhotoRedevelop.readDng(this@DevelopPhotosActivity, item) }
                    .also { currentDng = item to it }
                if (!isActive) return@launch
                info.text = describe(pic, dng.iso, dng.exposureNs)
                settingsChanged()
                val m = DevelopJobs.queue.withLock { withContext(Dispatchers.Default) { matched(item, dng, p.recipe, p.wb) } }
                if (!isActive) return@launch
                if (match) info.text = describe(pic, dng.iso, dng.exposureNs) + " · " + (m?.let { Tr.t("matched") + " ${Look.evLabel(it)}" } ?: Tr.t("no match"))
                val bm = DevelopJobs.queue.withLock { withContext(Dispatchers.Default) {
                    PhotoRedevelop.develop(this@DevelopPhotosActivity, dng, p.recipe, p.ev / 3f + (m ?: 0f), p.wb, 2, PhotoRedevelop.ratioOf(item),
                        false, prefs.getInt("bloomSize", 1).coerceIn(0, 2), prefs.getInt("mistSize", 1).coerceIn(0, 2), false)
                } }
                if (isActive && current == pic) split.after = bm
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: DngReader.Unsupported) { split.setMessage(e.message ?: "Can't read this DNG"); info.text = pic.name
            } catch (e: Throwable) {
                Log.w(TAG, "preview", e)
                split.setMessage(if (pic.dir != null) "Can't show this photo" else "Can't develop this DNG"); info.text = pic.name
            }
        }
    }

    /** A waiting photo at 1/[bin] size as [p] develops it, or null when it is gone (developed meanwhile). */
    private suspend fun proof(pic: Pic, p: LabPlan, bin: Int): Bitmap? = DevelopJobs.queue.withLock { withContext(Dispatchers.Default) {
        val dir = pic.dir!!
        if (!dir.exists()) return@withContext null
        // Shooting comes first, also for a picture ([DevelopJobs.awaitCalm]).
        DevelopJobs.awaitCalm()
        ShotPicture.quick(this@DevelopPhotosActivity, p.applyTo(this@DevelopPhotosActivity, dir, ShotStore.read(dir)), bin)
    } }

    /** Small pictures of the waiting photos whose settings changed, one after another while nothing else is being made. */
    private fun freshProofs() {
        if (tab != WAITING) return
        proofJob?.cancel()
        proofJob = lifecycleScope.launch {
            delay(700)
            previewJob?.join()
            for (pic in items.take(shown)) {
                // As shot: its gallery picture shows it, unless there is none.
                val p = pic.plan ?: pic.shot?.takeIf { pic.picture == null } ?: continue
                if (busy()) return@launch
                if (proofs[pic.key]?.first == p) continue
                try {
                    val bm = proof(pic, p, 8) ?: continue
                    proofs[pic.key] = p to bm
                    buildGrid()
                } catch (e: kotlinx.coroutines.CancellationException) { throw e
                } catch (e: Throwable) { Log.w(TAG, "small picture of ${pic.name}", e) }
            }
        }
    }

    private fun describe(p: Pic, iso: Int?, exposureNs: Long?): String {
        val parts = ArrayList<String>()
        parts += SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date(p.takenAt))
        iso?.let { parts += "ISO $it" }
        exposureNs?.let { parts += Creative.shutterLabel(it) }
        (p.shot?.title ?: p.item?.shotLook)?.let { parts += Tr.t("shot with") + " $it" }
        return parts.joinToString(" · ")
    }

    // ---------- develop ----------

    /** Photos of this page are being developed. */
    private fun busy(): Boolean = batch != null || tab == WAITING && (items.any { p -> p.dir!!.exists() && DevelopJobs.claimed(p.dir) })

    /** The waiting photos go to the shoot screen's queue, each with its settings; they carry on when this page is closed. */
    private fun sendOff() {
        val list = toDevelop()
        if (list.isEmpty()) return
        proofJob?.cancel(); previewJob?.cancel()
        for (p in list) if (p.dir!!.exists()) ShotStore.order(p.dir, true)
        sent = list.size
        DevelopJobs.takeOrders?.invoke() ?: Tr.toast(this, "The photos are developed when you open the camera", android.widget.Toast.LENGTH_LONG).show()
        picked.clear(); buildGrid(); settingsChanged(); watch()
    }

    /** Follows the queue: developed photos leave the grid, the line says where it is. */
    private fun watch() {
        val left = items.filter { it.dir!!.exists() }
        val now = left.any { DevelopJobs.claimed(it.dir!!) }
        if (left.size != items.size) {
            items = left; picked.retainAll(left.toSet())
            left.map { it.key }.toSet().let { k -> proofs.keys.retainAll(k); thumbs.keys.retainAll(k) }
            if (left.isEmpty()) emptyPage() else if (current !in left) show(left[0])
            buildGrid()
        }
        if (now) {
            val n = left.count { DevelopJobs.claimed(it.dir!!) }
            sent = maxOf(sent, n)
            progress.visibility = View.VISIBLE
            progress.progress = (1000 * (sent - n + DevelopProgress.done) / sent).toInt()
            info.text = Tr.t("Developing {0} of {1}").replace("{0}", "${sent - n + 1}").replace("{1}", "$sent") + (DevelopProgress.step?.let { " · " + Tr.t(it.label) } ?: "")
            if (!wasBusy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else if (wasBusy) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            progress.visibility = View.GONE; sent = 0
            if (left.isEmpty()) info.text = Tr.t("All developed. The photos are in your gallery.") else { current?.let { info.text = describe(it, it.iso, it.exposureNs) }; refreshPreview(); freshProofs() }
        }
        if (now || wasBusy) { wasBusy = now; updateButtons() }
    }

    private fun startBatch() {
        val list = toDevelop()
        if (list.isEmpty()) { Tr.toast(this, "Tick a photo first", android.widget.Toast.LENGTH_SHORT).show(); return }
        val p3 = prefs.getString("colorSpace", "srgb") == "p3"
        val quality = prefs.getInt("jpegQuality", 95)
        previewJob?.cancel()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        devBtn.text = Tr.t("Stop")
        progress.visibility = View.VISIBLE; progress.isIndeterminate = false; progress.progress = 0
        var failed = 0
        batch = lifecycleScope.launch {
            for ((i, item) in list.withIndex()) {
                if (!isActive) break
                info.text = Tr.t("Developing {0} of {1}").replace("{0}", "${i + 1}").replace("{1}", "${list.size}") + " · ${item.name}"
                progress.progress = (1000 * i / list.size)
                try {
                    // 1.5.207: in turn with the shoot screen's developments: two at once don't fit in memory.
                    DevelopJobs.queue.withLock { withContext(Dispatchers.Default) {
                        load(item)
                        val p = planOf(item); val kept = item.item!!
                        val dng = currentDng?.takeIf { it.first == kept }?.second ?: PhotoRedevelop.readDng(this@DevelopPhotosActivity, kept)
                        val m = matched(kept, dng, p.recipe, p.wb)
                        val bm = PhotoRedevelop.develop(this@DevelopPhotosActivity, dng, p.recipe, p.ev / 3f + (m ?: 0f), p.wb, 1, PhotoRedevelop.ratioOf(kept), p3,
                            prefs.getInt("bloomSize", 1).coerceIn(0, 2), prefs.getInt("mistSize", 1).coerceIn(0, 2), store.crystalGrain(p.recipe)) { f ->
                            runOnUiThread { progress.progress = (1000 * (i + f) / list.size).toInt() }
                        }
                        try { PhotoRedevelop.save(this@DevelopPhotosActivity, kept, dng, bm, p.title, p.recipe, wbName(p.wb), p.ev, quality, m) } finally { bm.recycle() }
                    } }
                    done += item
                    buildGrid()
                } catch (e: kotlinx.coroutines.CancellationException) { throw e
                } catch (e: Throwable) {
                    failed++
                    Log.w(TAG, "develop ${item.name}", e)
                }
            }
            progress.progress = 1000
        }
        batch!!.invokeOnCompletion { cause ->
            runOnUiThread {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                progress.visibility = View.GONE
                batch = null
                val n = list.count { it in done }
                info.text = (if (cause != null) Tr.t("Stopped") + " · " else "") +
                    (if (n == 1) Tr.t("1 photo saved to Pictures/Safelight") else Tr.t("{0} photos saved to Pictures/Safelight").replace("{0}", "$n")) +
                    (if (failed > 0) " · " + Tr.t("{0} failed").replace("{0}", "$failed") else "")
                updateButtons()
            }
        }
    }

    private fun stopBatch() {
        batch?.cancel()
        if (tab == WAITING) { for (p in items) ShotStore.order(p.dir!!, false); updateButtons() }
    }

    companion object {
        private const val TAG = "DevelopPhotos"
        /** Photos in the grid before "Show more". */
        const val PAGE = 60
        /** Height of a frame on the light table, dp. */
        private const val FRAME = 98f
        private const val AS_SHOT = "lab:asShot"
        const val WAITING = 0
        const val DEVELOPED = 1
        val TABS = listOf("To develop", "Developed", "Videos")
        const val EXTRA_TAB = "tab"
        /** Date and time of the photos to open with, as in their file names. */
        const val EXTRA_STAMPS = "stamps"
        /** Custom white balance before its Kelvin is set (not one of the presets' values). */
        private val CUSTOM = PhotoRedevelop.Wb(PhotoRedevelop.Wb.KELVIN, 5200)
    }
}
