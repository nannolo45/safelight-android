package dev.spektracam

import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.view.DragEvent
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Settings (Safelight 1.0): six tabs along the bottom — Controls · Quick menu · Display · Looks · Capture · More.
 * Boxes, d-pad keys and quick-menu tiles all work the same way: tap selects, double-tap opens its list,
 * hold until it lifts, then drag onto another to swap them (or onto the open list to empty it).
 */
class SettingsActivity : ComponentActivity() {

    private val store by lazy { Store(this) }
    private val prefs get() = store.prefs
    private var section = "controls"
    private var pendingGroup: String? = null

    // Controls
    /** Which mode's screen boxes and quick menu are being edited: photo or video. */
    private var editVideo = false
    private var selBox = 0
    private var openBox = -1
    private var selKey = 'u'
    private var openKey: Char? = null
    private var keyNameView: TextView? = null
    private var keyActionView: TextView? = null
    // Quick menu
    private var selTile = 0
    private var openTile = -1
    /** 1.5.43: editing Quick menu 2. */
    private var editQ = 1
    // Display
    private var selView = 0
    // Looks
    private lateinit var lib: LookLibrary
    private var looksFolder: String? = null
    private var looksFilter = "all"
    private val picked = LinkedHashSet<String>()
    /** Long press on a look turns on multi-select: taps then add and remove. */
    private var multi = false
    private var sortOpen = false
    private var rebuildPosted = false
    private lateinit var actionBar: LinearLayout
    private val shownInfo = HashSet<String>()

    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var tabs: LinearLayout
    private val groups = LinkedHashMap<String, View>()
    /**
     * 1.3.11: every tab is a list of folded groups (one way of grouping across Settings): a group shows only its title
     * until tapped; one group per tab is open at a time. The open group of each tab (null = all folded).
     */
    private val openGroup = HashMap<String, String?>()

    private fun dp(v: Float) = Ui.dp(this, v)
    private val contentW get() = resources.displayMetrics.widthPixels - dp(32f + 24f)

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val text = try { contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } } catch (e: Exception) { null }
        val fileName = try {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cur -> if (cur.moveToFirst()) cur.getString(0) else null }
        } catch (e: Exception) { null }
        if (text == null) toast("Couldn't read that file") else importCodes(text, importFolderName(fileName))
    }

    /** 1.5.115 (after Unspektrawesome's look-from-JPEG): every Safelight JPEG carries its look's code in its description. */
    private val pickPhoto = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val desc = try {
            contentResolver.openInputStream(uri)?.use { s ->
                val ex = androidx.exifinterface.media.ExifInterface(s)
                listOfNotNull(ex.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_IMAGE_DESCRIPTION),
                    ex.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_USER_COMMENT)).joinToString("\n")
            }
        } catch (e: Exception) { null }
        val code = desc?.let { d -> Recipe.codeStart(d).takeIf { it >= 0 }?.let { i -> d.substring(i).substringBefore(" — ").trim() } }
        if (code == null) toast("That photo has no Safelight look in it") else importCodes(code)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        CrashLog.install(this)
        Updater.watch(this)  // 1.5.138: a held update prompt shows when Safelight comes back
        Ui.sliderButtons = getSharedPreferences("spektracam", MODE_PRIVATE).getBoolean("sliderButtons", false)
        super.onCreate(savedInstanceState)
        // 1.5.22: the training status is measured differently now: work it out again where it is missing.
        if (CAL_KEYS.any { k -> CalibrationSet.Status.parse(getSharedPreferences("spektracam", MODE_PRIVATE).getString(k + "_status", null)) == null && calSet(k).list().isNotEmpty() })
            lifecycleScope.launch {
                withContext(kotlinx.coroutines.Dispatchers.Default) {
                    for (k in CAL_KEYS) if (calSet(k).list().isNotEmpty()) calSet(k).train().let { (cal, st) -> prefs.edit().putString(k, cal.serialize()).putString(k + "_status", st.serialize()).apply() }
                }
                build()
            }
        Themes.apply(this)
        // Back goes up a folder in the library before it leaves Settings (1.2.6).
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                tour?.let { it.end(); return }
                if (section == "looks" && folderUp()) return
                // 1.5.31 (mockup C): a page goes back to the Settings home first.
                if (section != "home") { goSection("home"); return }
                isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true
            }
        })
        lib = store.loadLibrary()
        val asked = savedInstanceState?.getString("section") ?: intent?.getStringExtra(EXTRA_SECTION)
        section = when (asked) { "about" -> "more"; "files" -> "capture"; "quick" -> "controls"; "lab" -> "looks"; null -> "home"; else -> asked.takeIf { a -> a in TITLES } ?: "home" }
        // After a crash, open on More (simple, safe) so the report can be read even if the crash was in the tab asked for.
        if (savedInstanceState == null && CrashLog.read(this) != null) section = "more"
        pendingGroup = intent?.getStringExtra(EXTRA_GROUP) ?: if (asked == "quick") "quick" else null
        if (savedInstanceState == null) { editVideo = intent?.getBooleanExtra(EXTRA_VIDEO, false) == true; editQ = intent?.getIntExtra(EXTRA_QN, 1) ?: 1 }
        if (savedInstanceState == null) intent?.getStringExtra(EXTRA_SELECT)?.let { id ->
            lib.byId(id)?.let { e ->
                picked += e.id
                // Open the folder that holds it: Quick if pinned, else Film stocks or All mine.
                looksFolder = null
            }
        }
        val root = Ui.vstack(this).apply { background = Ui.leather(this@SettingsActivity, Ui.INK) ?: android.graphics.drawable.ColorDrawable(Ui.INK) }
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18f), dp(40f), dp(14f), dp(6f))
            addView(ImageView(this@SettingsActivity).apply {
                setImageResource(R.drawable.ic_back); imageTintList = android.content.res.ColorStateList.valueOf(Ui.PAPER)
                setPadding(dp(9f), dp(9f), dp(9f), dp(9f)); contentDescription = "Back to Settings"
                background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f))
                setOnClickListener { goSection("home") }
                backBtn = this
            }, LinearLayout.LayoutParams(dp(40f), dp(40f)).apply { marginEnd = dp(12f) })
            addView(TextView(this@SettingsActivity).apply { text = "Settings"; textSize = 26f; typeface = Ui.condensed; setTextColor(Ui.PAPER); tag = "title"; maxLines = 1; titleView = this
                gravity = Gravity.CENTER_VERTICAL
                setAutoSizeTextTypeUniformWithConfiguration(16, 26, 1, android.util.TypedValue.COMPLEX_UNIT_SP) },
                LinearLayout.LayoutParams(0, dp(40f), 1f))
            addView(ImageView(this@SettingsActivity).apply {
                setImageResource(R.drawable.ic_close_x); imageTintList = android.content.res.ColorStateList.valueOf(Ui.PAPER)
                setPadding(dp(10f), dp(10f), dp(10f), dp(10f))
                background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f)); contentDescription = "Close settings"
                setOnClickListener { finish() }
            }, LinearLayout.LayoutParams(dp(40f), dp(40f)))
            // 1.5.127: chrome camera themes put a satin-chrome top plate behind the header.
            // 1.5.129 (Tom: too starkly separated): an inset plate, card corners, the cards' side margins and gap.
            Ui.plate(this@SettingsActivity, dp(Ui.R_CARD).toFloat())?.let { pl ->
                background = pl
                setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { setMargins(dp(16f), dp(36f), dp(16f), dp(8f)) }
                val ink = Themes.current.plateInk
                for (i in 0 until childCount) when (val v = getChildAt(i)) {
                    is ImageView -> { v.imageTintList = android.content.res.ColorStateList.valueOf(ink); v.background = Ui.onPlate(this@SettingsActivity) }
                    is TextView -> v.setTextColor(ink)
                }
                // 1.5.129: the model's mark (red dot, gothic F, Cyrillic name) before ✕.
                Ui.markView(this@SettingsActivity, ink)?.let { addView(it, childCount - 1) }
            } ?: Ui.stripeBar(this@SettingsActivity, Ui.INK)?.let { st ->
                // 1.5.129: Nikon F3: no chrome, the header sits on black with the red stripe under it.
                background = st
            }
        })
        content = Ui.vstack(this, 10f).apply { setPadding(dp(16f), dp(2f), dp(16f), dp(28f)) }
        // Scrolls by itself while a look or folder is dragged near the top or bottom (1.2.1).
        scroll = DragScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(content) }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Ui.CARD)
            setPadding(dp(4f), dp(6f), dp(4f), dp(10f))
        }
        actionBar = Ui.vstack(this, 6f).apply {
            setBackgroundColor(Ui.C3); setPadding(dp(14f), dp(8f), dp(10f), dp(8f)); visibility = View.GONE
        }
        root.addView(actionBar, Ui.matchWrap())
        // 1.5.31 (Tom picked mockup C): no bottom tabs. Settings opens on a home page; each section is a page with ‹ back.
        tabs.visibility = View.GONE
        root.addView(tabs, Ui.matchWrap())
        for (s in SECTIONS) tabs.addView(tabButton(s), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        setContentView(root)
        // 1.5.128: back from a theme change: the same group open, at the same place.
        val keepGroup = intent?.getStringExtra(EXTRA_KEEP_GROUP)
        val keepY = intent?.getIntExtra(EXTRA_KEEP_Y, 0) ?: 0
        if (keepGroup != null) openGroup[section] = keepGroup
        build()
        if (keepGroup != null) scroll.post { scroll.scrollTo(0, keepY) }
    }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putString("section", section) }

    override fun onResume() {
        super.onResume()
        // The Lab may have changed the library.
        if (::content.isInitialized) { lib = store.loadLibrary(); if (section == "looks" || section == "home" || section == "capture" || section == "more") build() }
        // 1.5.133: a quiet look at GitHub now and then; the result only shows in Settings › App, never as a pop-up.
        Updater.schedule(this)
        if (!updBusy && Updater.dueForAutoCheck(this) && !SettingsActivity.unfoldAllForTest) checkUpdates(manual = false)
        // 1.5.143: the "new version" notification was tapped: start that update.
        intent?.getStringExtra(Updater.EXTRA_INSTALL)?.let { v ->
            intent.removeExtra(Updater.EXTRA_INSTALL)
            Updater.cancelNote(this, Updater.NOTE_AVAILABLE)
            val r = Updater.pending(this)
            // 1.5.182 (Tom): the notification's tap only brings you to Updates; Download stays your tap.
            if (r == null && !updBusy) checkUpdates(manual = true) else refreshUpdates()
        }
    }

    private class Section(val id: String, val label: String, val icon: Int)

    private fun tabButton(s: Section) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        setPadding(0, dp(6f), 0, dp(4f)); tag = s.id
        contentDescription = s.label
        addView(ImageView(this@SettingsActivity).apply { setImageResource(s.icon); tag = "icon" }, LinearLayout.LayoutParams(dp(22f), dp(22f)))
        addView(TextView(this@SettingsActivity).apply {
            text = s.label; textSize = 10f; gravity = Gravity.CENTER; maxLines = 1; tag = "label"
            setAutoSizeTextTypeUniformWithConfiguration(8, 10, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3f) })
        setOnClickListener {
            // 1.5.7 (Tom): the Lab tab opens the full-screen Lab itself (global adjustments are inside it).
            if (s.id == "lab") { openLabScreen(); return@setOnClickListener }
            if (section != s.id) { section = s.id; openBox = -1; openKey = null; openTile = -1; picked.clear(); multi = false; sortOpen = false; build(); scroll.scrollTo(0, 0) } }
    }

    /** 1.4.5: the look tiles/rows on screen by look id, so a selection change restyles them instead of rebuilding the page. */
    private val lookViews = HashMap<String, MutableList<View>>()
    private var selFolder: LookFolder? = null
    private var selShown: List<LookEntry> = emptyList()

    private fun styleLook(v: View, on: Boolean) {
        val row = v.getTag(R.id.look_row) == true
        v.background = if (row) Ui.rounded(if (on) Ui.C3 else 0, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else 0, if (on) dp(1.5f) else 0)
            else Ui.rounded(if (on) Ui.C3 else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else Ui.LINE, dp(if (on) 2f else 1f))
        v.findViewWithTag<TextView>("check")?.apply {
            text = if (on) "✓" else ""
            background = Ui.rounded(if (on) Ui.ACCENT else 0x66000000, dp(9f).toFloat(), if (on) Ui.ACCENT else Ui.PAPER, dp(1f))
        }
    }

    /**
     * 1.4.5: a tap in a selection only restyles the looks and the action bar. Tom: multi-select lagged with each look;
     * every tap rebuilt the whole Settings page (and waited out the double-tap timeout first).
     */
    private fun refreshSelection(wasMulti: Boolean) {
        val f = selFolder
        if (wasMulti != multi || f == null) { build(); return }
        for ((id, vs) in lookViews) vs.forEach { styleLook(it, id in picked) }
        actionBar.removeAllViews(); actionBar.visibility = View.GONE
        selectionBar(f, selShown)
    }

    private var backBtn: View? = null
    private var titleView: TextView? = null

    // ---------- 1.5.135 (Tom: show "how to customize them and generally how to customize interface, looks, developing
    // photos/videos"): the part of the walk that happens in Settings, group by group, each part skippable. ----------

    private var tour: ShootTour? = null
    private var tourAsked = false

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !tourAsked && intent?.getBooleanExtra(EXTRA_TOUR, false) == true) {
            tourAsked = true
            val onlyNew = intent?.getBooleanExtra(EXTRA_ONLY_NEW, false) == true
            window.decorView.postDelayed({ if (!isFinishing) startTour(onlyNew) }, 300)
        }
    }

    /** Opens [page], scrolls its group [key] near the top, and gives the group for the walk to point at. */
    private fun tourShow(page: String, key: String) {
        if (section != page) { section = page; openBox = -1; openKey = null; openTile = -1; build() }
        val v = groups[key] ?: return
        scroll.scrollTo(0, 0)
        scroll.post {
            val r = android.graphics.Rect(0, 0, v.width, v.height)
            runCatching { scroll.offsetDescendantRectToMyCoords(v, r) }
            scroll.scrollTo(0, (r.top - dp(12f)).coerceAtLeast(0))
        }
    }

    /** [onlyNew] (1.5.161): only the groups an update added to the walk that this person hasn't seen ([WhatsNew]). */
    fun startTour(onlyNew: Boolean = false) {
        if (tour != null || isFinishing) return
        // Each step's key is its group's, as "settings:<group>": list it in WhatsNew.STEPS when a group is new.
        fun at(title: String, body: String, page: String, key: String, part: String) =
            ShootTour.Step(title, body, target = { groups[key] }, onEnter = { tourShow(page, key) }, part = part, key = WhatsNew.SETTINGS + key)
        val steps = ArrayList<ShootTour.Step>()
        steps += ShootTour.Step("Settings", "Every page of settings. Search at the top finds any setting.",
            target = { content }, onEnter = { if (section != "home") { section = "home"; build() }; scroll.scrollTo(0, 0) }, part = "Settings")
        val pC = "Your controls"
        steps += at("Your screen", "Every box on the shoot screen. Double-tap one to change it; hold and drag to swap two.", "controls", "screen", pC)
        steps += at("Gestures", "What each swipe, tap and hold on the picture does.", "controls", "gestures", pC)
        steps += at("Quick menus", "Your own menus of tiles. Open one with a Q box or a gesture.", "controls", "quick", pC)
        steps += at("Feel", "Dials or sliders, clicks, volume keys, shutter sound and vibration.", "controls", "feel", pC)
        val pI = "Screen and app"
        steps += at("DISP views", "What DISP shows over the picture, view by view: grid, levels, histogram, focus peaking and more.", "display", "disp", pI)
        steps += at("Appearance", "Pick a camera, then Dark, Light or Auto. Accent colour and typeface are here too.", "more", "appearance", pI)
        val pL = "Looks"
        steps += at("The Look editor", "Tune a look on your photos or live, next to another, and save it.", "looks", "lab", pL)
        steps += at("Library", "Every look in folders. Hold to drag; + Add looks makes or imports one.", "looks", "library", pL)
        steps += at("Swipe views", "The views on the film strip, in order. Switch them off or drag ≡ to move them.", "looks", "swipeviews", pL)
        steps += at("Global adjustments", "Sliders on top of every film look: saturation, contrast, warmth, brightness, grain, halation and more.", "looks", "global", pL)
        val pD = "Developing photos and videos"
        steps += at("Develop again", "Photos and videos kept with RAW can be developed again with any look. The originals stay as they are.", "looks", "develop", pD)
        steps += at("Development", "Develop from RAW, the RAW viewfinder, and how the preview matches your photos.", "capture", "processing", pD)
        steps += at("Develop on a computer", "Safelight for Windows, Mac and Linux can develop your photos, over a folder on your NAS.", "capture", "computer", pD)
        steps += at("Files", "What is saved with each photo: the film JPEG always, RAW (DNG + XMP) if you want it.", "capture", "files", pD)
        steps += at("Creative modes", "Live ND, multi exposure, HDR and more, plus graduated ND, bloom, mist and infrared.", "capture", "creative", pD)
        steps += at("Video", "Format, frame rate, codec, film video from RAW, sound, stabilisation.", "video", "video", pD)
        val pA = "The app"
        steps += at("Tutorial", "This tour, What's new after an update, and the first setup again.", "more", "tutorial", pA)
        steps += at("Battery saving", "A slower live picture when the phone is very hot, and more ways to save battery. All of it is your choice.", "more", "battery", pA)
        steps += at("Updates", "Safelight updates itself from GitHub: check here, or it checks when Settings opens.", "more", "updates", pA)
        steps += at("Safelight", "The version, Camera info and credits.", "more", "about", pA)
        steps += ShootTour.Step("That's it", "The tour is in Settings › App & Tutorial whenever you want it again.", next = "Back to the camera",
            onNext = { finish() })
        if (onlyNew) {
            val fresh = steps.filter { WhatsNew.isNew(this, it.key) }
            if (fresh.isEmpty()) return
            steps.clear()
            steps += fresh.map { it.copy(part = "What's new") }
            steps += ShootTour.Step("That's all that's new", "Show me around, in Settings › App & Tutorial, has the whole tour.", next = "Back to the camera", onNext = { finish() })
        }
        tour = ShootTour(this, steps) { tour = null }.also { it.start(findViewById(android.R.id.content)) }
    }

    private fun goSection(id: String) {
        if (section == id) return
        section = id; openBox = -1; openKey = null; openTile = -1; picked.clear(); multi = false; sortOpen = false
        build(); scroll.scrollTo(0, 0)
    }

    /** 1.5.31: the Settings home: one row per page, each saying what is set there. */
    private var searchQuery = ""
    /** Tests: let a page that fails to index throw instead of being skipped. */
    var searchDebug = false
    private var searchIndex: List<SearchEntry>? = null
    private class SearchEntry(val page: String, val key: String, val group: String, val label: String)

    /** 1.5.52 (Tom): every setting's label, read from each page built off screen, with the page and group it lives in. */
    private fun buildSearchIndex(): List<SearchEntry> {
        searchIndex?.let { return it }
        val out = ArrayList<SearchEntry>()
        for (page in listOf("controls", "display", "looks", "capture", "video", "more")) {
            val keepContent = content; val keepGroups = LinkedHashMap(groups); val keepSection = section
            content = Ui.vstack(this); groups.clear(); section = page
            try {
                when (page) { "controls" -> controls(); "display" -> display(); "looks" -> lab(); "capture" -> capture(); "video" -> video(); else -> more() }
                for ((k, v) in groups) {
                    val c = v as? LinearLayout ?: continue
                    val title = (c.findViewWithTag<LinearLayout>("head")?.getChildAt(0) as? TextView)?.text?.toString() ?: continue
                    val seen = HashSet<String>()
                    out += SearchEntry(page, k, title, title); seen += title
                    fun walk(x: View) {
                        if (x.tag == "info" || x.tag == "summary") return
                        if (x is TextView) {
                            val t = (x.contentDescription?.toString()?.takeIf { it.startsWith("Reset ") }?.removePrefix("Reset ") ?: x.text?.toString())?.trim().orEmpty()
                            if (t.length in 2..60 && t.any { it.isLetter() } && seen.add(t)) out += SearchEntry(page, k, title, t)
                        }
                        if (x is ViewGroup) for (i in 0 until x.childCount) walk(x.getChildAt(i))
                    }
                    for (i in 0 until c.childCount) c.getChildAt(i).takeIf { it.tag != "head" }?.let { walk(it) }
                }
            } catch (e: Throwable) { android.util.Log.w("Settings", "search index: $page", e); if (searchDebug) throw e
            } finally { content = keepContent; groups.clear(); groups.putAll(keepGroups); section = keepSection }
        }
        for (t in listOf("Library", "Add looks", "Folder", "Sort", "Import")) out += SearchEntry("looks", "library", Tr.t("Library"), Tr.t(t))
        return out.also { searchIndex = it }
    }

    private fun searchResults(q: String, into: LinearLayout) {
        into.removeAllViews()
        val words = q.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val hits = buildSearchIndex().filter { e -> val hay = (e.label + " " + e.group).lowercase(); words.all { it in hay } }
            .sortedBy { if (it.label.lowercase().startsWith(words.first())) 0 else 1 }.distinctBy { it.page + it.key + it.label }.take(40)
        if (hits.isEmpty()) { into.addView(note(Tr.t("Nothing called") + " “${q.trim()}”.")); return }
        for (e in hits) into.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = Ui.rounded(Ui.CARD, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f)); setPadding(dp(12f), dp(8f), dp(10f), dp(8f)); minimumHeight = dp(52f)
            addView(Ui.vstack(this@SettingsActivity).apply {
                addView(TextView(this@SettingsActivity).apply { text = e.label; textSize = 14f; setTextColor(Ui.PAPER); maxLines = 2
                    (SettingsIcons.item(e.label) ?: if (e.label == e.group) SettingsIcons.GROUP[e.key] else null)?.let { cue(this, it, 16f, Ui.SOFT) } })
                addView(TextView(this@SettingsActivity).apply { text = Tr.t(TITLES[e.page]!!) + " › " + e.group; textSize = 12f; setTextColor(Ui.MUTED); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(this@SettingsActivity).apply { text = "›"; textSize = 20f; setTextColor(Ui.MUTED) })
            contentDescription = "${e.label}, in ${e.group}"
            setOnClickListener { hideKeyboard(); pendingGroup = e.key; goSection(e.page) }
        }, Ui.matchWrap().apply { bottomMargin = dp(6f) })
    }

    private fun hideKeyboard() { (getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)?.hideSoftInputFromWindow(content.windowToken, 0) }

    private fun home() {
        // 1.5.52 (Tom): a search bar for every setting.
        val results = Ui.vstack(this)
        val rows = Ui.vstack(this, 10f)
        content.addView(android.widget.EditText(this).apply {
            setSingleLine(); hint = Tr.t("Search settings"); setText(searchQuery); textSize = 16f
            setTextColor(Ui.PAPER); setHintTextColor(Ui.MUTED)
            background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f)); setPadding(dp(12f), 0, dp(12f), 0)
            cue(this, R.drawable.ic_c_search, 18f, Ui.SOFT)
            contentDescription = "Search settings"; tag = "search"
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) {
                    searchQuery = e?.toString().orEmpty()
                    val on = searchQuery.isNotBlank()
                    rows.visibility = if (on) View.GONE else View.VISIBLE
                    results.visibility = if (on) View.VISIBLE else View.GONE
                    if (on) searchResults(searchQuery, results)
                }
            })
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f)))
        content.addView(results, Ui.matchWrap()); content.addView(rows, Ui.matchWrap())
        if (searchQuery.isNotBlank()) { rows.visibility = View.GONE; searchResults(searchQuery, results) } else results.visibility = View.GONE
        val keep = content; content = rows
        try { homeRows() } finally { content = keep }
    }

    /**
     * The tour's buttons: Show me around (1.5.134), What's new while something is unseen (1.5.161), Set up again
     * (1.5.69: the first-run intro; 1.5.134 with the phone check). On the home card and in App › Safelight.
     */
    private fun tourChips(primary: Boolean): List<View> {
        fun toCamera() {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            finish()
        }
        return listOfNotNull(
            Ui.chip(this, "Show me around", primary) { prefs.edit().putBoolean(ShootTour.PREF_PENDING, true).apply(); toCamera() },
            WhatsNew.unseen(this).size.takeIf { it > 0 }?.let { n ->
                Ui.chip(this, Tr.t("What's new ({0})").replace("{0}", "$n"), false) { WhatsNew.request(this); toCamera() }
            },
            Ui.chip(this, "Set up again", false) {
                startActivity(Intent(this, IntroActivity::class.java).putExtra(IntroActivity.EXTRA_FROM_SETTINGS, true))
            },
        )
    }

    /**
     * 1.5.169 (Tom: "for new users it's not clear where the tutorial lives") a card on the Settings home; 1.5.174 (Tom:
     * "Put the tutorial in App and rename the section App & Tutorial") the first group of that page instead. 1.5.170:
     * Show me around is red only until the tour has been visited (steps seen in [WhatsNew] count too).
     */
    private fun tutorial() {
        val visited = prefs.getBoolean(ShootTour.PREF_VISITED, false) || WhatsNew.seen(this).isNotEmpty()
        val c = card("tutorial", "Tutorial")
        c.addView(note("A short walk around the camera and these settings. Set up again redoes the first setup, with the phone check."))
        c.addView(flow(tourChips(primary = !visited), contentW - dp(24f)))
    }

    private fun homeRows() {
        for ((id, icon) in HOME_ROWS) {
            val sum = try { hubSummary(id) } catch (e: Throwable) { "" }
            content.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = Ui.rounded(Ui.CARD, dp(Ui.R_CARD).toFloat(), Ui.LINE, dp(1f)); setPadding(dp(14f), dp(12f), dp(12f), dp(12f))
                minimumHeight = dp(70f)
                contentDescription = Tr.t(TITLES[id]!!) + ". " + sum
                addView(ImageView(this@SettingsActivity).apply { setImageResource(icon); imageTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT) }, LinearLayout.LayoutParams(dp(24f), dp(24f)))
                addView(Ui.vstack(this@SettingsActivity).apply {
                    setPadding(dp(14f), 0, dp(8f), 0)
                    addView(TextView(this@SettingsActivity).apply { text = TITLES[id]; textSize = 16f; typeface = Fonts.sansSemi; setTextColor(Ui.PAPER) })
                    if (sum.isNotEmpty()) addView(TextView(this@SettingsActivity).apply { text = sum; textSize = 12.5f; setTextColor(Ui.MUTED); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(TextView(this@SettingsActivity).apply { text = "›"; textSize = 22f; setTextColor(Ui.MUTED) })
                setOnClickListener { goSection(id) }
            }, Ui.matchWrap())
            // 1.5.127 (Tom): Develop moved from its own home card into Looks, editor & develop.
        }
    }

    private fun folderCount() = lib.visibleFolders().size.let { Tr.t(if (it == 1) "1 folder" else "$it folders") }

    /** What a page holds, in a line: the first value of its first groups, read from the page built off screen. */
    private fun hubSummary(id: String): String {
        // 1.5.140: a found update leads the App row, so it shows on the Settings home.
        if (id == "more") Updater.pending(this)?.let { return Tr.t("Update ${it.version} ready to install") }
        if (id == "looks") return Tr.t("Using") + " ${lib.active?.name ?: Tr.t("No look")} · ${folderCount()} · " +
            Tr.t(if (GlobalLook.SLIDERS.any { GlobalLook.value(it) != it.default }) "global adjusted" else "global at zero")
        val keepContent = content
        val keepGroups = LinkedHashMap(groups)
        val keepSection = section
        val tmp = Ui.vstack(this)
        content = tmp; groups.clear(); section = id
        val parts = ArrayList<String>()
        try {
            when (id) { "controls" -> controls(); "display" -> display(); "capture" -> capture(); "video" -> video(); else -> more() }
            for ((k, v) in groups) { if (parts.size >= 3) break; (v as? LinearLayout)?.let { summaryOf(k, it)?.split(" · ")?.firstOrNull { p -> p !in parts && p != "Photo" && p != "Video" }?.let { p -> parts += p } } }
        } finally { content = keepContent; groups.clear(); groups.putAll(keepGroups); section = keepSection }
        return parts.joinToString(" · ")
    }

    /** 1.5.31: a folded group's current values in a line (switches that are on, picked choices, slider values). */
    private fun summaryOf(key: String, c: LinearLayout): String? {
        when (key) {
            "swipeviews" -> return store.viewItems(lib, swipeViewsVideo).filter { it.on }.joinToString(" → ") { StripViews.name(it.id, lib, store.smartViews) }
            "computer" -> return Tr.t(if (ComputerLink.on(this)) "Computer" else "This phone")
            "library" -> return folderCount() + " · " + Tr.t(if (lib.looks.size == 1) "1 look" else "${lib.looks.size} looks")
            "tutorial" -> return null
            "global" -> return GlobalLook.SLIDERS.filter { GlobalLook.value(it) != it.default }.joinToString(" · ") { Tr.t(it.name) + " " + (if (it.key == "gGrainPct") "${GlobalLook.value(it)}%" else Ui.signed(GlobalLook.value(it))) }.ifEmpty { Tr.t("All at zero") }
        }
        val out = ArrayList<String>()
        fun walk(v: View) {
            if (out.size >= 3) return
            when {
                v is android.widget.CompoundButton -> if (v.isChecked) out += Tr.t(v.text.toString()) + " " + Tr.t("on")
                v is TextView && v.isSelected && v.text.isNotBlank() -> out += Tr.t(v.text.toString())
                v is TextView && v.contentDescription?.startsWith("Reset ") == true -> out += Tr.t(v.contentDescription.toString().removePrefix("Reset ")) + " " + v.text
                v is ViewGroup -> for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        for (i in 0 until c.childCount) { val ch = c.getChildAt(i); if (ch.tag != "head" && ch.tag != "info") walk(ch) }
        return out.joinToString(" · ").ifEmpty { null }
    }

    private fun build() {
        backBtn?.visibility = if (section == "home") View.GONE else View.VISIBLE
        titleView?.text = Tr.t(TITLES[section] ?: "Settings")
        for (i in 0 until tabs.childCount) {
            val b = tabs.getChildAt(i) as LinearLayout
            val on = b.tag == section
            b.background = if (on) Ui.rounded(Ui.C3, dp(Ui.R_CONTROL).toFloat()) else null
            b.findViewWithTag<ImageView>("icon").imageTintList = android.content.res.ColorStateList.valueOf(if (on) Ui.ACCENT else Ui.SOFT)
            b.findViewWithTag<TextView>("label").setTextColor(if (on) Ui.PAPER else Ui.SOFT)
        }
        content.removeAllViews()
        groups.clear()
        lookViews.clear()
        actionBar.removeAllViews(); actionBar.visibility = View.GONE
        CrashLog.read(this)?.let { crashCard(it, "Safelight closed unexpectedly", dismissable = true) }
        // A tab that fails to build shows the error instead of closing the app (1.2.5).
        try {
            when (section) {
                "controls" -> controls()
                "display" -> display()
                "home" -> home()
                "looks", "lab" -> {
                    // 1.5.31 (mockup C): one Looks & Lab page: the look to edit with Open in Lab, the library, the global adjustments.
                    // 1.5.128 (Tom): two clear sections, what works on looks and what develops photos and videos.
                    content.addView(sectionHead("Looks"))
                    lab(); looks()
                    groups["global"]?.let { g -> content.removeView(g); content.addView(g, Ui.matchWrap()) }
                    content.addView(sectionHead("Develop"))
                    develop()
                }
                "video" -> video()
                "capture" -> capture()
                else -> more()
            }
        } catch (e: Throwable) {
            val r = CrashLog.record(this, e, "Settings › $section")
            content.removeAllViews(); actionBar.removeAllViews(); actionBar.visibility = View.GONE
            crashCard(r, "This tab hit an error", dismissable = false)
        }
        val g = pendingGroup
        if (g != null) {
            pendingGroup = null
            val key = when (g) { "lock", "pins" -> "screen"; "dpad", "tap" -> "gestures"; else -> g }
            if (key in groups && openGroup[section] != key) { openGroup[section] = key; build(); groups[key]?.let { v -> scroll.post { scroll.smoothScrollTo(0, (v.top - dp(8f)).coerceAtLeast(0)); outline(v) } }; return }
            groups[key]?.let { v -> scroll.post { scroll.smoothScrollTo(0, (v.top - dp(8f)).coerceAtLeast(0)); outline(v) } }
        }
        fold()
    }

    /** The last crash report, with Copy (and Dismiss, which deletes it). */
    private fun crashCard(report: String, title: String, dismissable: Boolean) {
        val c = Ui.vstack(this, 8f).apply {
            background = Ui.rounded(Ui.CARD, dp(Ui.R_CARD).toFloat(), Ui.ACCENT, dp(2f)); setPadding(dp(12f), dp(10f), dp(12f), dp(12f))
        }
        c.addView(TextView(this).apply { text = title; textSize = 16f; typeface = Fonts.sansSemi; setTextColor(Ui.PAPER) })
        c.addView(TextView(this).apply {
            text = "Copy the details and paste them to Claude: they show exactly where it went wrong."; textSize = 13f; setTextColor(Ui.SOFT)
        })
        c.addView(TextView(this).apply {
            text = report.lineSequence().take(14).joinToString("\n"); textSize = 10f; typeface = Ui.mono; setTextColor(Ui.MUTED); setTextIsSelectable(true)
        })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Ui.chip(this, "Copy details", false, 34f) {
            val cm = getSystemService(android.content.ClipboardManager::class.java)
            cm?.setPrimaryClip(android.content.ClipData.newPlainText("Safelight crash", report))
            Tr.toast(this, "Copied", Toast.LENGTH_SHORT).show()
        })
        if (dismissable) row.addView(Ui.chip(this, "Dismiss", false, 34f) { CrashLog.clear(this); build() }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(8f)
        })
        c.addView(row)
        content.addView(c, Ui.matchWrap().apply { bottomMargin = dp(10f) })
    }

    private fun outline(v: View) {
        v.background = Ui.rounded(Ui.CARD, dp(Ui.R_CARD).toFloat(), Ui.ACCENT, dp(2f))
        v.postDelayed({ v.background = Ui.rounded(Ui.CARD, dp(Ui.R_CARD).toFloat(), Ui.LINE, dp(1f)) }, 1100)
    }

    // ---------- building blocks ----------

    /** A card with a title; [info] hides an explanation behind ⓘ. */
    private fun card(key: String? = null, title: String? = null, info: String? = null): LinearLayout {
        val c = Ui.vstack(this, 8f).apply {
            background = Ui.rounded(Ui.CARD, dp(Ui.R_CARD).toFloat(), Ui.LINE, dp(1f)); setPadding(dp(12f), dp(10f), dp(12f), dp(12f))
        }
        if (title != null) {
            val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(36f); tag = "head" }
            head.addView(TextView(this).apply {
                text = title; textSize = 15f; typeface = Fonts.sansSemi; setTextColor(Ui.PAPER)
                // 1.5.52: every group has its icon (the same as the item's elsewhere).
                key?.let { SettingsIcons.GROUP[it] }?.let { cue(this, it, 18f, Ui.ACCENT_TEXT) }
            },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            c.addView(head)
            if (key != null) {
                // 1.3.11: the title folds and unfolds the group (Settings: one way of grouping everywhere).
                head.setOnClickListener { toggleGroup(key) }
                head.contentDescription = title
            }
            if (info != null) {
                val id = key ?: title
                val n = note(info).apply { visibility = if (id in shownInfo) View.VISIBLE else View.GONE; tag = "info" }
                head.addView(TextView(this).apply {
                    tag = "infoBtn"
                    text = "ⓘ"; textSize = 16f; gravity = Gravity.CENTER; setTextColor(if (id in shownInfo) Ui.ACCENT else Ui.MUTED)
                    contentDescription = "About $title"
                    setOnClickListener {
                        if (id in shownInfo) shownInfo -= id else shownInfo += id
                        n.visibility = if (id in shownInfo) View.VISIBLE else View.GONE
                        setTextColor(if (id in shownInfo) Ui.ACCENT else Ui.MUTED)
                    }
                }, LinearLayout.LayoutParams(dp(32f), dp(28f)))
                c.addView(n)
            }
        }
        if (key != null) groups[key] = c
        content.addView(c, Ui.matchWrap())
        return c
    }

    private fun toggleGroup(key: String) {
        val open = openGroup.getOrElse(section) { "" }  // 1.5.115 (Tom): no group opens on its own
        openGroup[section] = if (open == key) "" else key
        build()
        if (openGroup[section] == key) groups[key]?.let { v -> scroll.post { scroll.smoothScrollTo(0, (v.top - dp(8f)).coerceAtLeast(0)) } }
    }

    /** Folds every group of the tab but the open one (the first group when the tab is first shown). */
    private fun fold() {
        if (unfoldAllForTest) return
        val open = openGroup.getOrPut(section) { "" }  // 1.5.115 (Tom): no group opens on its own
        for ((k, v) in groups) {
            val c = v as? LinearLayout ?: continue
            // 1.5.128 (Tom): the Look editor card folds like every other group (it used to stay open).
            val head = c.findViewWithTag<LinearLayout>("head") ?: continue
            val isOpen = k == open
            head.addView(TextView(this).apply {
                text = if (isOpen) "⌃" else "⌄"; textSize = 16f; gravity = Gravity.CENTER; setTextColor(if (isOpen) Ui.ACCENT else Ui.SOFT)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(28f), dp(28f)))
            if (!isOpen) {
                val sum = try { summaryOf(k, c) } catch (e: Throwable) { null }
                for (i in 0 until c.childCount) { val ch = c.getChildAt(i); if (ch !== head) ch.visibility = View.GONE }
                // 1.5.31 (mockup C): a folded group says what is set inside it.
                if (sum != null) c.addView(TextView(this).apply {
                    text = sum; textSize = 12f; setTextColor(Ui.MUTED); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(0, 0, dp(28f), dp(6f)); tag = "summary"; setOnClickListener { toggleGroup(k) }
                }, 1, Ui.matchWrap())
                c.setPadding(dp(12f), dp(4f), dp(12f), dp(4f))
                head.findViewWithTag<View>("infoBtn")?.visibility = View.GONE
            }
        }
    }

    private fun note(s: String) = Ui.label(this, s, 12f, Ui.MUTED).apply { setLineSpacing(0f, 1.1f) }
    private fun sub(s: String) = Ui.label(this, s, 12f, Ui.SOFT).apply { setPadding(0, dp(4f), 0, 0); SettingsIcons.item(s)?.let { cue(this, it, 15f, Ui.SOFT) } }

    /** 1.5.52: a small icon before a setting's label; the same label always gets the same icon (SettingsIcons). */
    private fun cue(tv: TextView, icon: Int, sizeDp: Float, tint: Int) {
        val d = getDrawable(icon)?.mutate() ?: return
        d.setBounds(0, 0, dp(sizeDp), dp(sizeDp)); d.setTint(tint)
        tv.setCompoundDrawablesRelative(d, null, null, null); tv.compoundDrawablePadding = dp(if (sizeDp >= 18f) 10f else 8f)
    }
    private fun toast(s: String) = Tr.toast(this, s, Toast.LENGTH_SHORT).show()

    private fun switchRow(label: String, on: Boolean, enabled: Boolean = true, set: (Boolean) -> Unit) = Switch(this).apply {
        text = label; textSize = 14f; setTextColor(Ui.PAPER); isChecked = on; minHeight = dp(44f)
        SettingsIcons.item(label)?.let { cue(this, it, 18f, Ui.SOFT) }
        isEnabled = enabled; alpha = if (enabled) 1f else 0.45f
        val st = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = android.content.res.ColorStateList(st, intArrayOf(Ui.ACCENT, Ui.SOFT))
        trackTintList = android.content.res.ColorStateList(st, intArrayOf((Ui.ACCENT and 0x00FFFFFF) or 0x88000000.toInt(), Ui.C3))
        setOnCheckedChangeListener { _, v -> set(v) }
    }

    /** Chips that wrap onto as many rows as needed. */
    private fun flow(chips: List<View>, avail: Int = contentW): View {
        val col = Ui.vstack(this, 6f)
        var row = LinearLayout(this)
        var used = 0
        for (ch in chips) {
            // 1.5.131: measure the wording that will be shown (Italian is often longer), or the row's last chip is cut.
            Tr.walk(ch)
            ch.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            val w = ch.measuredWidth + dp(6f)
            if (used > 0 && used + w > avail) { col.addView(row); row = LinearLayout(this); used = 0 }
            row.addView(ch); used += w
        }
        if (row.childCount > 0) col.addView(row)
        return col
    }

    /** A chip with a small second line (quick menu names). */
    private fun chip2(label: String, second: String?, on: Boolean, onClick: () -> Unit): View {
        if (second == null) return Ui.chip(this, label, on, 38f, onClick)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            background = Ui.rounded(if (on) Ui.SEL_FILL else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else Ui.LINE, dp(1f))
            setPadding(dp(12f), 0, dp(12f), 0)
            addView(TextView(this@SettingsActivity).apply { text = label; textSize = 13f; setTextColor(Ui.PAPER); maxLines = 1 })
            addView(TextView(this@SettingsActivity).apply { text = second; textSize = 9.5f; typeface = Ui.mono; setTextColor(if (on) Ui.ACCENT_TEXT else Ui.MUTED); maxLines = 1 })
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38f)).apply { marginEnd = dp(6f) }
        }
    }

    /**
     * 1.5.53 (Tom): an option in a "what goes here" picker: its icon, its name, and when it is already used somewhere
     * else a dashed grey border plus a small tag saying where ([usedOn], e.g. "3" or "↑"). Picking it swaps the two.
     */
    private fun pick(label: String, icon: Int?, usedOn: String?, on: Boolean, onClick: () -> Unit): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        val used = usedOn != null && !on
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(if (on) Ui.SEL_FILL else if (used) Ui.CARD else Ui.CHIP); cornerRadius = dp(Ui.R_CONTROL).toFloat()
            if (used) setStroke(dp(1.2f), Ui.MUTED, dp(4f).toFloat(), dp(3f).toFloat()) else setStroke(dp(1f), if (on) Ui.ACCENT else Ui.LINE)
        }
        setPadding(dp(10f), 0, dp(if (used) 6f else 12f), 0)
        icon?.let { getDrawable(it)?.mutate() }?.let { d ->
            d.setTint(if (on) Ui.ACCENT_TEXT else if (used) Ui.MUTED else Ui.SOFT)
            addView(android.widget.ImageView(this@SettingsActivity).apply { setImageDrawable(d) }, LinearLayout.LayoutParams(dp(16f), dp(16f)).apply { marginEnd = dp(7f) })
        }
        addView(TextView(this@SettingsActivity).apply { text = Tr.t(label); textSize = 13f; setTextColor(if (used) Ui.SOFT else Ui.PAPER); maxLines = 1 })
        if (used) addView(TextView(this@SettingsActivity).apply {
            text = usedOn; textSize = 10f; typeface = Ui.mono; gravity = Gravity.CENTER; setTextColor(Ui.SOFT)
            background = Ui.rounded(Ui.LINE, dp(8f).toFloat()); setPadding(dp(5f), 0, dp(5f), 0); minWidth = dp(18f)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(18f)).apply { marginStart = dp(7f) })
        contentDescription = label + if (used) ", already on $usedOn" else ""
        isSelected = on
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36f)).apply { marginEnd = dp(6f) }
    }

    /** 1.5.53: how the tiles, boxes and keys above a picker work, said once next to them. */
    private fun howTo(s: String) = Ui.label(this, Tr.t(s), 12f, Ui.MUTED).apply {
        setPadding(0, dp(6f), 0, dp(2f)); cue(this, R.drawable.ic_tap, 15f, Ui.MUTED); tag = "info"
    }

    /** 1.5.53: legend under a picker for the dashed "already used" options. */
    private fun usedLegend(where: String) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; tag = "info"
        setPadding(0, dp(2f), 0, dp(4f))
        addView(View(this@SettingsActivity).apply {
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(4f).toFloat(); setStroke(dp(1.2f), Ui.MUTED, dp(3f).toFloat(), dp(2f).toFloat()) }
        }, LinearLayout.LayoutParams(dp(18f), dp(12f)).apply { marginEnd = dp(8f) })
        addView(Ui.label(this@SettingsActivity, Tr.t(where), 11.5f, Ui.MUTED))
    }

    // ---------- the box model: tap · double-tap · hold and drag ----------

    @SuppressLint("ClickableViewAccessibility")
    private fun boxGestures(v: View, payload: String, onTap: () -> Unit, onDouble: () -> Unit) {
        val gd = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onTap(); return true }
            override fun onDoubleTap(e: MotionEvent): Boolean { onDouble(); return true }
            override fun onLongPress(e: MotionEvent) { lift(v, payload) }
        })
        v.setOnTouchListener { _, e -> gd.onTouchEvent(e); true }
        // TalkBack: a click selects, a long click opens the list.
        v.isClickable = true
        v.setOnClickListener { onTap() }
        v.setOnLongClickListener { onDouble(); true }
    }

    /** The box lifts and wiggles, then follows the finger. */
    private fun lift(v: View, payload: String) {
        if (store.haptics) v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        v.animate().scaleX(1.08f).scaleY(1.08f).setDuration(110).start()
        ObjectAnimator.ofFloat(v, "rotation", 0f, -2.5f, 2.5f, -1.5f, 0f).setDuration(260).start()
        // Start at once, while the finger is still down; the shadow follows it.
        if (v.startDragAndDrop(ClipData.newPlainText("box", payload), View.DragShadowBuilder(v), payload, 0)) v.alpha = 0.35f
        else { v.scaleX = 1f; v.scaleY = 1f; scheduleBuild() }
    }

    /** [onDrop] receives the payload of a box dropped here. Every box of the same kind listens, so the lifted one settles back. */
    private fun dropTarget(v: View, accepts: (String) -> Boolean, onDrop: (String) -> Unit) {
        val normal = v.background
        v.setOnDragListener { view, e ->
            val p = e.localState as? String ?: return@setOnDragListener false
            when (e.action) {
                DragEvent.ACTION_DRAG_STARTED -> true
                DragEvent.ACTION_DRAG_ENTERED -> { if (accepts(p)) view.background = Ui.rounded(Ui.C3, dp(Ui.R_CONTROL).toFloat(), Ui.ACCENT, dp(2f)); true }
                DragEvent.ACTION_DRAG_EXITED -> { view.background = normal; true }
                DragEvent.ACTION_DROP -> { view.background = normal; if (accepts(p)) { onDrop(p); true } else false }
                DragEvent.ACTION_DRAG_ENDED -> { view.background = normal; view.alpha = 1f; view.scaleX = 1f; view.scaleY = 1f; view.rotation = 0f; scheduleBuild(); true }
                else -> true
            }
        }
    }

    /** One rebuild after a drag, however many views saw it end. */
    private fun scheduleBuild() {
        if (rebuildPosted) return
        rebuildPosted = true
        content.post { rebuildPosted = false; build() }
    }

    private fun boxTile(label: String, value: String, sel: Boolean, open: Boolean, empty: Boolean, icon: Int? = null): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        background = Ui.rounded(if (open) Ui.C3 else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (sel || open) Ui.ACCENT else Ui.LINE, dp(if (sel || open) 1.5f else 1f))
        setPadding(dp(8f), dp(5f), dp(8f), dp(7f))
        addView(TextView(this@SettingsActivity).apply { text = label; textSize = 9f; typeface = Ui.mono; setTextColor(Ui.MUTED); gravity = Gravity.START },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(View(this@SettingsActivity), LinearLayout.LayoutParams(1, 0, 1f))
        if (icon != null) addView(ImageView(this@SettingsActivity).apply {
            setImageResource(icon); imageTintList = android.content.res.ColorStateList.valueOf(if (sel) Ui.ACCENT else Ui.SOFT)
        }, LinearLayout.LayoutParams(dp(20f), dp(20f)).apply { bottomMargin = dp(3f) })
        addView(TextView(this@SettingsActivity).apply {
            text = value; textSize = 12f; gravity = Gravity.CENTER; maxLines = 1; setTextColor(if (empty) Ui.MUTED else if (sel) Ui.ACCENT else Ui.PAPER)
            ellipsize = android.text.TextUtils.TruncateAt.END
            setAutoSizeTextTypeUniformWithConfiguration(8, 12, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(View(this@SettingsActivity), LinearLayout.LayoutParams(1, 0, 1f))
        contentDescription = "Box $label: $value"
    }

    // ---------- Controls ----------

    private fun controls() {
        // 1.5.16 (Tom): no loose controls above the groups: the Photo | Video picker sits inside each group it changes
        // (Your screen, Quick menu), one shared choice.
        // Your screen: boxes 1-3 above the preview, L and R beside the shutter.
        val screen = card("screen", "Your screen", "Tap a box, double-tap it to pick what it shows. Box E is the small square at the far right, opposite the last photo. Hold a box until it lifts, then drag it onto another to swap them, or onto the list to empty it. Photo and video each have their own boxes. Anything can go in any box: values open their dial, locks toggle, the d-pad gives the four swipe actions as keys, DISP steps through your views, Q opens the quick menu.")
        screen.addView(modePicker(), Ui.matchWrap())
        val boxes = store.boxesFor(editVideo)
        fun box(i: Int): View {
            val id = boxes[i]
            val v = boxTile(Boxes.NAMES[i], if (i == Boxes.SMALL) ActionIcons.short(id) else Boxes.label(id), selBox == i, openBox == i, id == "none")
            v.contentDescription = "Box ${Boxes.NAMES[i]}: ${Boxes.label(id)}"
            boxGestures(v, "box:$i", onTap = { selBox = i; if (openBox >= 0) openBox = i; build() }, onDouble = { selBox = i; openBox = if (openBox == i) -1 else i; build() })
            dropTarget(v, { it.startsWith("box:") && it != "box:$i" }) { p -> store.setBoxes(editVideo, Boxes.swap(store.boxesFor(editVideo), p.removePrefix("box:").toInt(), i)); selBox = i; build() }
            return v
        }
        val phone = Ui.vstack(this, 6f).apply {
            background = Ui.rounded(Ui.INK, dp(Ui.R_CARD).toFloat(), Ui.LINE, dp(1f)); setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
        }
        phone.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            for (i in 0..2) addView(box(i), LinearLayout.LayoutParams(0, dp(46f), 1f).apply { if (i < 2) marginEnd = dp(6f) })
        })
        phone.addView(TextView(this).apply {
            text = "preview"; textSize = 10f; typeface = Ui.mono; gravity = Gravity.CENTER; setTextColor(Ui.MUTED)
            background = Ui.rounded(Ui.CARD, dp(4f).toFloat())
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64f)))
        phone.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            // 1.3.11: the last photo at the far left, box E at the far right, so the row is balanced.
            addView(TextView(this@SettingsActivity).apply {
                text = "photo"; textSize = 8f; typeface = Ui.mono; gravity = Gravity.CENTER; setTextColor(Ui.MUTED)
                background = Ui.rounded(Ui.CARD, dp(6f).toFloat(), Ui.LINE, dp(1f))
            }, LinearLayout.LayoutParams(dp(40f), dp(40f)).apply { marginEnd = dp(8f) })
            addView(box(3), LinearLayout.LayoutParams(0, dp(52f), 1f))
            addView(View(this@SettingsActivity).apply { background = Ui.rounded(if (editVideo) 0xFFD93A2B.toInt() else Ui.PAPER, dp(26f).toFloat(), Ui.PAPER, dp(3f)); contentDescription = "Shutter" },
                LinearLayout.LayoutParams(dp(52f), dp(52f)).apply { marginStart = dp(12f); marginEnd = dp(12f) })
            addView(box(4), LinearLayout.LayoutParams(0, dp(52f), 1f))
            addView(box(Boxes.SMALL), LinearLayout.LayoutParams(dp(40f), dp(40f)).apply { marginStart = dp(8f) })
        })
        screen.addView(phone, Ui.matchWrap())
        screen.addView(howTo("Double-tap a box to choose what it shows. Hold and drag one onto another to swap them."))
        if (openBox >= 0) {
            screen.addView(sub("Box ${Boxes.NAMES[openBox]} shows"))
            screen.addView(usedLegend("Dashed = already in another box (letter); picking it swaps the two."))
            val list = flow(Boxes.itemsForBox(editVideo, openBox).map { it ->
                pick(it.label, ActionIcons.icon(it.id), Boxes.whereIs(boxes, it.id, openBox), boxes[openBox] == it.id) {
                    store.setBoxes(editVideo, Boxes.place(store.boxesFor(editVideo), openBox, it.id)); build()
                }
            }, contentW - dp(24f))
            dropTarget(list, { it.startsWith("box:") }) { p -> val i = p.removePrefix("box:").toInt(); store.setBoxes(editVideo, Boxes.place(store.boxesFor(editVideo), i, "none")); build() }
            screen.addView(list)
        }
        screen.addView(switchRow("Photo / Video switch in the top bar", store.modeSwitchTop) { store.modeSwitchTop = it })
        screen.addView(switchRow("Shrink the live view above open menus", store.menuFit) { store.menuFit = it })

        // Gestures: the swipes as a d-pad, double tap in the middle, and long press.
        quick()
        val g = card("gestures", "Gestures", "Swipe on the preview in a direction to run that key's action; the centre is double tap. Long press is a hold on the preview. Tap a key, double-tap it to change it, hold and drag one key onto another to swap them. “Hold to compare” shows the photo without the look while you hold. Two fingers: each direction has its own action (up / down flips the camera and sideways switches photo / video unless you change them).")
        val actions = { mapOf('u' to store.dpad('u'), 'r' to store.dpad('r'), 'd' to store.dpad('d'), 'l' to store.dpad('l'), 'c' to store.doubleTap) }
        fun keyAction(k: Char) = when (k) { 'c' -> store.doubleTap; 'h' -> store.longPress; in "URDL" -> store.two(k.lowercaseChar()); else -> store.dpad(k) }
        fun setKey(k: Char, id: String) = when (k) { 'c' -> store.doubleTap = id; 'h' -> store.longPress = id; in "URDL" -> store.setTwo(k.lowercaseChar(), id); else -> store.setDpad(k, id) }
        val pad = DpadView(this, { id -> ActionIcons.icon(id)?.let { getDrawable(it)?.mutate() } }, { ActionIcons.short(it) }, actions, object : DpadView.Listener {
            override fun select(key: Char) {
                val wasHold = selKey in "hURDL"
                selKey = key
                // Only rebuild when the open list must follow; otherwise just relabel (keeps a double tap snappy).
                if ((openKey != null && openKey != key) || wasHold) { if (openKey != null) openKey = key; build() }
                else { keyNameView?.text = KEY_NAME[key]; keyActionView?.text = Controls.actionName(keyAction(key)) }
            }
            override fun open(key: Char) { selKey = key; openKey = if (openKey == key) null else key; build() }
            override fun swap(a: Char, b: Char) { val x = keyAction(a); val y = keyAction(b); setKey(a, y); setKey(b, x); selKey = b; build() }
        }).apply { selected = if (selKey in "hURDL") ' ' else selKey }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(pad, LinearLayout.LayoutParams(dp(184f), dp(184f)))
        val hold = boxTile("HOLD", Controls.actionName(store.longPress).let { if (store.longPress == "compare") "Hold to compare" else it }, selKey == 'h', openKey == 'h', store.longPress == "none")
        dropTarget(hold, { false }) {}
        boxGestures(hold, "key:h", onTap = { selKey = 'h'; if (openKey != null) openKey = 'h'; build() }, onDouble = { selKey = 'h'; openKey = if (openKey == 'h') null else 'h'; build() })
        row.addView(Ui.vstack(this, 6f).apply {
            setPadding(dp(14f), 0, 0, 0)
            addView(TextView(this@SettingsActivity).apply { text = KEY_NAME[selKey]; textSize = 11f; typeface = Ui.mono; setTextColor(Ui.MUTED); keyNameView = this })
            addView(TextView(this@SettingsActivity).apply { text = Controls.actionName(keyAction(selKey)); textSize = 15f; setTextColor(Ui.ACCENT); keyActionView = this })
            addView(View(this@SettingsActivity), LinearLayout.LayoutParams(1, dp(10f)))
            addView(Ui.caps(this@SettingsActivity, "Long press"))
            addView(hold, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52f)))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        g.addView(row, Ui.matchWrap())
        // 1.5.43 (Tom): each two-finger direction has its own action, set like the keys above.
        g.addView(Ui.caps(this, "Two fingers").apply { setPadding(0, dp(10f), 0, dp(2f)) })
        for (pair in listOf(listOf('U' to "2 FINGERS ↑", 'D' to "2 FINGERS ↓"), listOf('L' to "2 FINGERS ←", 'R' to "2 FINGERS →"))) {
            val r2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for ((i, kl) in pair.withIndex()) {
                val (k, label) = kl
                val id = keyAction(k)
                val t = boxTile(label, Controls.actionName(id), selKey == k, openKey == k, id == "none")
                dropTarget(t, { false }) {}
                boxGestures(t, "key:$k", onTap = { selKey = k; if (openKey != null) openKey = k; build() }, onDouble = { selKey = k; openKey = if (openKey == k) null else k; build() })
                r2.addView(t, LinearLayout.LayoutParams(0, dp(52f), 1f).apply { if (i == 0) marginEnd = dp(6f) })
            }
            g.addView(r2, Ui.matchWrap().apply { topMargin = dp(6f) })
        }
        g.addView(howTo("Double-tap a key to choose what it does. Hold and drag one onto another to swap them."))
        openKey?.let { k ->
            g.addView(sub("${KEY_NAME[k]} runs"))
            g.addView(usedLegend("Dashed = a menu already on another swipe (arrow); picking it swaps the two."))
            val cur = keyAction(k)
            for (grp in Controls.GROUPS) {
                g.addView(Ui.caps(this, grp).apply { setPadding(0, dp(4f), 0, 0) })
                g.addView(flow(Controls.ACTIONS.filter { it.group == grp }.map { a ->
                    // A menu lives on one key: picking one used on another swaps the two.
                    val other = if (Controls.isMenu(a.id) && k in "udlr") "udlr".firstOrNull { it != k && store.dpad(it) == a.id } else null
                    pick(a.label, ActionIcons.icon(a.id), other?.let { KEY_ARROW[it] }, cur == a.id) {
                        if (other != null) store.setDpad(other, cur)
                        setKey(k, a.id); build()
                    }
                }, contentW - dp(24f)))
            }
        }

        // Feel: how values are set.
        val feel = card("feel", "Feel", "How exposure, shutter speed and ISO are set, in the top bar and in the Exposure menu. Dials turn with a click per third and stop hard at both ends.")
        val styles = listOf("slider", "ruler", "dial")
        feel.addView(sub("Exposure, shutter and ISO"))
        feel.addView(Ui.segmented(this, listOf("Sliders", "Ruler", "Dials"), styles.indexOf(store.valueStyle)) { store.valueStyle = styles[it]; build() }, Ui.matchWrap())
        var ev = prefs.getInt("ev3", 0)
        feel.addView(ValueControl.make(this, store.valueStyle, "Exposure", (-9..9).map { Look.evLabel(it / 3f).replace(" EV", "") }, ev + 9, { (it - 9) % 3 == 0 },
            { Look.evLabel((it - 9) / 3f) }, store.haptics, onChange = { ev = it - 9 }, resetIndex = 9), Ui.matchWrap())
        feel.addView(switchRow("Haptic clicks", store.haptics) { store.haptics = it })
        // 1.5.141 (Tom): know the shutter took the photo; sound and vibration each on their own.
        feel.addView(sub("When the shutter takes a photo"))
        feel.addView(switchRow("Shutter sound", store.shutterSound) { store.shutterSound = it })
        feel.addView(switchRow("Shutter vibration", store.shutterVibrate) { store.shutterVibrate = it })
        // 1.5.53 (Tom: Sliders was in two places): how Settings and Lab sliders work lives here too, not in Appearance.
        // 1.5.20 (Tom): adjust values with − / + instead of dragging.
        feel.addView(sub("Sliders in Settings and the Look editor"))
        feel.addView(Ui.segmented(this, listOf("Slider", "− / + buttons"), if (prefs.getBoolean("sliderButtons", false)) 1 else 0) { i ->
            prefs.edit().putBoolean("sliderButtons", i == 1).apply(); Ui.sliderButtons = i == 1; build()
        }, Ui.matchWrap())
        feel.addView(note("Wide sliders move in steps of 5. Double-tap a slider or its value to reset it; hold the value to type an exact number."))

        // 1.5.53: focus settings belong with the controls (they were under Display).
        val focus = card("focusaids", "Focus", "The focus frame follows a detected face, or jumps to its nearest eye; tap a face on the preview to pick it. Locking focus stops the following. Peaking outlines what is sharp while focusing by hand.")
        focus.addView(switchRow("Face AF", store.faceAf) { store.faceAf = it; build() })
        focus.addView(switchRow("Eye AF", store.faceAf && store.eyeAf, enabled = store.faceAf) { store.eyeAf = it })
        focus.addView(switchRow("Focus peaking (manual focus)", store.peaking) { store.peaking = it })
        // 1.5.14 (Tom): the flash measures the scene when you tap, so the shot fires without its own pre-flash.
        focus.addView(switchRow("Pre-flash on tap (flash Auto or On)", store.tapPreflash) { store.tapPreflash = it })
        focus.addView(note("Tapping the screen with the flash on Auto or On fires the metering pre-flash once and keeps its exposure for the next photo (for 15 s)."))
        // Focus point size, like a Fuji's rear dial: also as a quick-menu tile and as gestures (bigger / smaller / cycle).
        focus.addView(Ui.stepper(this, "Focus point size", store.afSize, 1, Store.AF_SIZES.size) { store.afSize = it; build() })
        focus.addView(FrameLayout(this).apply {
            background = Ui.rounded(Ui.INK, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f))
            val h = (dp(31f) * Store.AF_SIZES[store.afSize - 1].second).toInt()
            addView(View(this@SettingsActivity).apply { background = Ui.rounded(0, dp(5f).toFloat(), Ui.PAPER, dp(1.5f)) },
                FrameLayout.LayoutParams(h * 2, h * 2, Gravity.CENTER))
            contentDescription = "Focus point preview, size ${store.afSize} of ${Store.AF_SIZES.size}"
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(128f)))
        focus.addView(note("Also in the quick menu (AF point size) and as swipe or double-tap actions: AF point bigger, smaller, or cycle."))
    }

    // ---------- Quick menu ----------

    private fun quick() {
        val nums = store.quickNums
        if (editQ !in nums) editQ = 1
        val ids = store.qMenu(editQ, editVideo)
        val grid = card("quick", "Quick menus", "As many quick menus as you like (up to ${Controls.MAX_QUICK}), each with its own name and tiles. Open one with a Q box (it shows Q1, Q2…), a swipe, double tap, hold or two-finger swipe set to it (Settings › Gestures and Your screen list them by name). Photo and video each have their own tiles: in video mode the video ones open. Tap a tile, double-tap it to pick what it shows; hold and drag a tile onto another to swap them.")
        grid.addView(flow(nums.map { k -> chip2("Q$k", store.quickName(k), editQ == k) { editQ = k; openTile = -1; build() } } +
            listOfNotNull(if (nums.size < Controls.MAX_QUICK) Ui.chip(this, "+ Add", false) {
                store.addQuickMenu()?.let { editQ = it; openTile = -1; build(); askQuickName(it) }
            } else null), contentW - dp(24f)))
        val acts = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        acts.addView(Ui.chip(this, "Rename", false) { askQuickName(editQ) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6f) })
        if (editQ != 1) acts.addView(Ui.chip(this, "Delete", false) {
            val k = editQ
            TrAlert(this).setTitle("Delete Q$k “${store.quickName(k)}”?")
                .setMessage("Its tiles go. Gestures and boxes set to it then do nothing until you set them again.")
                .setPositiveButton("Delete") { _, _ -> store.deleteQuickMenu(k); editQ = 1; openTile = -1; build() }
                .setNegativeButton("Cancel", null).show()
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        grid.addView(acts, Ui.matchWrap().apply { topMargin = dp(6f) })
        grid.addView(modePicker(), Ui.matchWrap().apply { topMargin = dp(6f) })
        for (r in 0 until 3) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until 4) {
                val i = r * 4 + c
                val v = boxTile("${i + 1}", QuickMenu.label(ids[i]), selTile == i, openTile == i, false, QuickMenu.icon(ids[i]))
                boxGestures(v, "tile:$i", onTap = { selTile = i; if (openTile >= 0) openTile = i; build() }, onDouble = { selTile = i; openTile = if (openTile == i) -1 else i; build() })
                dropTarget(v, { it.startsWith("tile:") && it != "tile:$i" }) { p ->
                    val from = p.removePrefix("tile:").toInt()
                    val now = store.qMenu(editQ, editVideo).toMutableList(); val t = now[from]; now[from] = now[i]; now[i] = t
                    store.setQMenu(editQ, editVideo, now); selTile = i; build()
                }
                row.addView(v, LinearLayout.LayoutParams(0, dp(72f), 1f).apply { if (c < 3) marginEnd = dp(5f) })
            }
            grid.addView(row, Ui.matchWrap().apply { topMargin = dp(2f) })
        }
        grid.addView(howTo("Double-tap a tile to choose what it shows. Hold and drag one onto another to swap them."))
        if (openTile >= 0) {
            grid.addView(sub("Tile ${openTile + 1} shows"))
            grid.addView(usedLegend("Dashed = already on another tile (number); picking it swaps the two."))
            val tiles = QuickMenu.tilesFor(editVideo)
            for (gName in QuickMenu.GROUPS) {
                if (tiles.none { it.group == gName }) continue
                grid.addView(Ui.caps(this, gName).apply { setPadding(0, dp(2f), 0, 0) })
                grid.addView(flow(tiles.filter { it.group == gName }.map { t ->
                    val at = ids.indexOf(t.id).takeIf { it >= 0 && it != openTile }
                    pick(t.label, QuickMenu.icon(t.id), at?.let { "${it + 1}" }, ids[openTile] == t.id) { store.setQMenu(editQ, editVideo, QuickMenu.assign(store.qMenu(editQ, editVideo), openTile, t.id)); build() }
                }, contentW - dp(24f)))
            }
        }
        if (editVideo) grid.addView(switchRow("Open by itself when switching to video", store.videoQuickAuto) { store.videoQuickAuto = it })
    }

    /** 1.5.47: name a quick menu (shown in its title, the gesture and box lists, and on the Q tile picker). */
    private fun askQuickName(k: Int) {
        val input = EditText(this).apply { setText(store.quickName(k)); setSelection(text.length); setSingleLine() }
        TrAlert(this).setTitle("Name of Q$k")
            .setView(FrameLayout(this).apply { setPadding(dp(20f), dp(8f), dp(20f), 0); addView(input) })
            .setPositiveButton("OK") { _, _ -> val n = input.text.toString().trim(); if (n.isNotEmpty()) { store.setQuickName(k, n); build() } }
            .setNegativeButton("Cancel", null).show()
    }

    /** Photo | Video: which mode's layout the card edits. */
    private fun modePicker(): View = Ui.segmented(this, listOf("Photo", "Video"), if (editVideo) 1 else 0) {
        editVideo = it == 1; openBox = -1; openTile = -1; build()
    }.apply { layoutParams = Ui.matchWrap() }

    // ---------- Display ----------

    private fun display() {
        val views = store.dispViews
        selView = selView.coerceIn(0, views.lastIndex)
        val disp = card("disp", "DISP views", "Each press of DISP — a box, a swipe or double tap — steps to the next view. Pick what each view shows; up to ${DispViews.MAX} views.")
        for ((i, v) in views.withIndex()) {
            val sel = i == selView
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = Ui.rounded(if (sel) Ui.C3 else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (sel) Ui.ACCENT else Ui.LINE, dp(1f))
                setPadding(dp(10f), 0, dp(10f), 0)
                setOnClickListener { selView = i; build() }
                contentDescription = "View ${i + 1}: ${DispViews.name(v)}"
            }
            row.addView(TextView(this).apply { text = "${i + 1}"; textSize = 13f; typeface = Ui.mono; setTextColor(Ui.MUTED) }, LinearLayout.LayoutParams(dp(22f), ViewGroup.LayoutParams.WRAP_CONTENT))
            row.addView(TextView(this).apply { text = DispViews.name(v); textSize = 14f; setTextColor(Ui.PAPER); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (i == store.dispIndex) row.addView(TextView(this).apply { text = "on screen"; textSize = 10f; typeface = Ui.mono; setTextColor(Ui.ACCENT) })
            disp.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42f)))
        }
        val cur = views[selView]
        disp.addView(sub("View ${selView + 1} shows"))
        disp.addView(flow(DispViews.OVERLAYS.map { o ->
            Ui.chip(this, OVERLAY_NAME.getValue(o), o in cur) {
                store.dispViews = DispViews.toggle(store.dispViews, selView, o)
                if (selView == store.dispIndex) store.applyDispView(selView)
                build()
            }.apply { SettingsIcons.item(OVERLAY_NAME.getValue(o))?.let { cue(this, it, 16f, if (o in cur) Ui.ACCENT_TEXT else Ui.SOFT) } }
        }, contentW - dp(24f)))
        disp.addView(flow(listOfNotNull(
            Ui.chip(this, "Show now", false) { store.applyDispView(selView); build() },
            if (views.size < DispViews.MAX) Ui.chip(this, "+ Add view", false) { store.dispViews = views + listOf(emptySet()); selView = views.size; build() } else null,
            if (selView > 0) Ui.chip(this, "↑", false) { store.dispViews = DispViews.move(views, selView, selView - 1); selView--; build() } else null,
            if (selView < views.lastIndex) Ui.chip(this, "↓", false) { store.dispViews = DispViews.move(views, selView, selView + 1); selView++; build() } else null,
            if (views.size > 1) Ui.chip(this, "Remove", false) {
                store.dispViews = views.filterIndexed { j, _ -> j != selView }
                if (store.dispIndex >= store.dispViews.size) store.applyDispView(0)
                selView = (selView - 1).coerceAtLeast(0); build()
            } else null,
        ), contentW - dp(24f)))

        val guide = card("guide", "Composition guide", "Drawn whenever a view shows the grid. Spiral and triangles can be mirrored.")
        val cols = 4
        val gap = dp(6f)
        val w = (contentW - dp(24f) - gap * (cols - 1)) / cols
        var row: LinearLayout? = null
        for ((k, pair) in Guides.ALL.withIndex()) {
            val (id, name) = pair
            if (k % cols == 0) { row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }; guide.addView(row) }
            val on = store.guide == id
            val cell = Ui.vstack(this, 4f).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(3f), dp(3f), dp(3f), dp(4f))
                background = Ui.rounded(if (on) Ui.C3 else 0, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else 0, if (on) dp(1.5f) else 0)
                contentDescription = name + if (on) ", chosen" else ""
                setOnClickListener {
                    store.guide = id
                    if (store.grid != "off") store.grid = id
                    build()
                }
            }
            cell.addView(GuideThumb(this, id, on && store.guideMirror), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (w - dp(6f)) * 3 / 4))
            cell.addView(TextView(this).apply { text = name; textSize = 10f; gravity = Gravity.CENTER; maxLines = 1; setTextColor(if (on) Ui.PAPER else Ui.SOFT)
                setAutoSizeTextTypeUniformWithConfiguration(8, 10, 1, android.util.TypedValue.COMPLEX_UNIT_SP) }, Ui.matchWrap())
            row!!.addView(cell, LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (k % cols < cols - 1) marginEnd = gap })
        }
        if (Guides.mirrorable(store.guide)) guide.addView(switchRow("Mirror", store.guideMirror) { store.guideMirror = it; build() })

    }

    // ---------- Looks ----------

    /** 1.5.6: the Lab gets its own tab (Tom): the look to edit, and the global adjustments with a preview. */
    /** 1.5.128: a section title on a settings page (Looks | Develop), set apart from the group cards. */
    private fun sectionHead(t: String) = TextView(this).apply {
        text = Tr.t(t).uppercase(); textSize = 12f; letterSpacing = 0.14f; typeface = Fonts.sansSemi; setTextColor(Ui.ACCENT_TEXT)
        setPadding(dp(4f), dp(if (content.childCount == 0) 2f else 18f), 0, dp(2f))
    }

    private fun develop() {
        // 1.5.127 (Tom, 19 Dec): Develop lives with the looks and the Look editor (was its own card on the Settings home).
        val devCard = card("develop", "Develop", "The lab: choose look, paper, white balance and exposure for the photos that wait (Develop later), one by one or several at once, and develop them. Photos and videos kept with RAW can be developed again; the originals stay as they are.")
        devCard.addView(flow(listOf(
            Ui.chip(this, "Photos in the lab", false) { startActivity(Intent(this, DevelopPhotosActivity::class.java)) },
            Ui.chip(this, "RAW videos", false) { startActivity(Intent(this, DevelopActivity::class.java)) },
        ), contentW - dp(24f)))
    }

    private fun lab() {
        // The Lab: its own section (1.0.6). Edits the selected look, else the one in use.
        val labCard = card("lab", "Look editor", "The Look editor edits a look on your reference photos, side by side with another look. Save to the look, as a new look, or — for a film stock — keep your settings on it (Restore default undoes that). You can also double-tap a look in Looks › Library to open it.")
        val target = picked.singleOrNull()?.let { lib.byId(it) } ?: lib.active
        // 1.4.9: the Lab stands apart from the library cards (Tom): tinted with the accent, an accent edge and title.
        labCard.background = Ui.rounded(blend(Ui.ACCENT, Ui.CARD, 0.08f), dp(Ui.R_CARD).toFloat(), blend(Ui.ACCENT, Ui.LINE, 0.55f), dp(1f))
        labCard.findViewWithTag<LinearLayout>("head")?.let { h -> (h.getChildAt(0) as? TextView)?.apply { setTextColor(Ui.ACCENT_TEXT); textSize = 17f } }
        labCard.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(View(this@SettingsActivity).apply { background = Ui.rounded(if (target != null) Ui.stockColour(target.recipe.base) else Ui.C3, dp(3f).toFloat()) }, LinearLayout.LayoutParams(dp(36f), dp(36f)))
            addView(Ui.vstack(this@SettingsActivity, 0f).apply {
                setPadding(dp(10f), 0, dp(8f), 0)
                addView(TextView(this@SettingsActivity).apply { text = if (picked.size == 1) "Selected" else "In use"; textSize = 11f; setTextColor(Ui.MUTED) })
                addView(TextView(this@SettingsActivity).apply { text = (target?.name ?: "No look") + "  ▾"; textSize = 15f; setTextColor(Ui.PAPER); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            // 1.5.4: tap the look (swatch or name) for the Lab's look picker (Tom).
            isClickable = true
            background = Ui.rounded(0, dp(Ui.R_CONTROL).toFloat())
            contentDescription = "Pick a look to open in the Look editor. In use: ${target?.name ?: "No look"}"
            setOnClickListener {
                if (target != null) { lib.activate(target.id); store.saveLibrary(lib) }
                startActivity(Intent(this@SettingsActivity, LabActivity::class.java).putExtra(LabActivity.EXTRA_EDIT, true)
                    .putExtra(LabActivity.EXTRA_FROM_LOOKS, true).putExtra(LabActivity.EXTRA_PICK, true))
            }
            addView(TextView(this@SettingsActivity).apply {
                text = "Open in Look editor"; textSize = 14f; typeface = Fonts.sansSemi; gravity = Gravity.CENTER; setTextColor(Ui.ON)
                background = Ui.rounded(Ui.ACCENT, dp(Ui.R_CONTROL).toFloat()); setPadding(dp(16f), 0, dp(16f), 0)
                contentDescription = "Open ${target?.name ?: "No look"} in the Look editor"
                setOnClickListener {
                    if (target != null) openInLab(target)
                    else startActivity(Intent(this@SettingsActivity, LabActivity::class.java).putExtra(LabActivity.EXTRA_EDIT, true).putExtra(LabActivity.EXTRA_FROM_LOOKS, true))
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42f)))
        }, Ui.matchWrap())

        // 1.5.5: adjustments on top of every film look. 1.5.6 (Tom): called Global adjustments, in the Lab tab, with a preview.
        val allCard = card("global", "Global adjustments", "These sliders act on top of every film look, in the viewfinder, photos and the Look editor, and keep each look's own settings. No look stays untouched. Tap a value to put it back to its default.")
        val prevImg = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER; adjustViewBounds = true
            background = Ui.rounded(Ui.C3, dp(Ui.R_CONTROL).toFloat())
            contentDescription = "Preview of ${target?.name ?: "No look"} with the global adjustments"
        }
        val prevNote = note("")
        allCard.addView(prevImg, Ui.matchWrap().apply { bottomMargin = dp(4f) })
        allCard.addView(prevNote)
        val preview = { renderGlobalPreview(prevImg, prevNote, target) }
        preview()
        for (sl in GlobalLook.SLIDERS) {
            val fmt: (Int) -> String = when (sl.key) {
                "gExp" -> { v -> if (v == 0) "0" else Look.evLabel(v / 3f) }
                "gGrainPct" -> { v -> "$v%" }
                else -> { v -> Ui.signed(v) + sl.unit.takeIf { it == "%" }.orEmpty() }
            }
            allCard.addView(Ui.slider(this, Tr.t(sl.name), sl.min, sl.max, GlobalLook.value(sl), sl.default, fmt, labelWidthDp = 92f, valueWidthDp = 52f,
                onDone = { v -> GlobalLook.set(sl.key, v); preview() }) { v -> GlobalLook.set(sl.key, v); preview() }, Ui.matchWrap())
        }
        allCard.addView(Ui.chip(this, "Back to defaults", false) { GlobalLook.reset(); build() }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(6f)
        })

    }

    private var globalJob: kotlinx.coroutines.Job? = null
    private var globalSrc: Pair<String, android.graphics.Bitmap>? = null

    /** The reference photo through [target] (the look in use) with the global adjustments; re-rendered as sliders move. */
    private fun renderGlobalPreview(into: ImageView, caption: TextView, target: LookEntry?) {
        // 1.5.52 (Tom): a drawn scene, never a real photo.
        val recipe = target?.recipe ?: Recipe.NONE
        caption.text = Tr.t("Preview: ${target?.name ?: "No look"}")
        globalJob?.cancel()
        globalJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(60)
            val bmp = withContext(kotlinx.coroutines.Dispatchers.Default) {
                val src = globalSrc?.second ?: Illustration.scene(640, 400).also { globalSrc = "scene" to it }
                val px = Luts.render(this@SettingsActivity, src, recipe, 0f, Calibration.identity(), src.width)
                android.graphics.Bitmap.createBitmap(px, src.width, src.height, android.graphics.Bitmap.Config.ARGB_8888)
            } ?: return@launch
            into.setImageBitmap(bmp)
        }
    }

    private fun looks() {
        val kinds = store.lookKinds
        fun bw(e: LookEntry) = LookKinds.isBw(e.id, e.recipe.base, kinds)
        val folders = lib.visibleFolders()
        // No folder chosen = All: every saved look, then the film stocks. Sorting and reordering there act on All mine.
        val chosen = lib.folderById(looksFolder)
        if (chosen == null) looksFolder = null
        val folder = chosen ?: lib.folderById(LookFolder.MINE)!!
        val asList = prefs.getString("settingsLooksView", "grid") == "list"

        val c0 = card("library", "Library", "Search finds a look by name or film stock in every folder. All looks shows every look in one list, A to Z, with the folder it is in; the chips narrow it to one folder and everything inside it. Recent holds the looks you used last. Folders work like folders on a computer: tap one to open it, ‹ goes back up, and the path under the name jumps to any level. Looks that aren't in any folder sit at the top level, after the folders. Tap a look to select it, double-tap to open it in the Look editor. Hold a look to pick it up: drop it on another look to put it there, on a folder to file it, or on ‹ to move it up a level (at the top it leaves the folder). Between your own folders a look moves; from Quick, All mine or Film stocks it is added. Holding also selects several: taps then add or remove, and the whole selection travels with the drag. Hold a folder to drag it: drop it on the left or right part of another folder to put it before or after, in the middle to put it inside, or on ‹ to move it up a level. ⋯ on a folder has its options (rename, hide from the Looks menu, delete). + Add makes folders and looks, or imports codes. Grid or list sets how folders and looks are shown. Film stocks are built in: they can be used and put in folders, not deleted. Colour or B&W is set by hand; black-and-white stocks start as B&W.")
        // 1.5.103 (Tom): look tiles show the look on a photo, or a drawn film canister. 1.5.184 (Tom): first thing in the card.
        c0.addView(Ui.caps(this, "Look tiles"), Ui.matchWrap())
        c0.addView(lookTilesChoice(), Ui.matchWrap().apply { topMargin = dp(6f) })
        c0.addView(note("What the tiles in the shoot screen's Looks menu show. Film canister: a canister in the film's colours with its speed, easy to tell apart at a glance. Either way the coloured edge is the film type (colour, cine, slide, B&W, styled) and a moon marks looks balanced for tungsten light."))
        // 1.5.85 (Tom: libraries with many subfolders are hard to get through): search and All looks on top; the folder
        // page below hides while they show results.
        val c = Ui.vstack(this, 8f)
        libraryFinder(c0, c, ::bw)
        c0.addView(c, Ui.matchWrap())
        if (chosen == null && looksQuery.isNullOrBlank() && !looksFlat) recentRow(c)
        c.addView(libraryHeader(chosen), Ui.matchWrap())

        // View on the left, sort and filter on the right (as in Lightroom / darktable).
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fun viewBtn(icon: Int, on: Boolean, desc: String, mode: String) = ImageView(this).apply {
            setImageResource(icon); imageTintList = android.content.res.ColorStateList.valueOf(if (on) Ui.ACCENT_TEXT else Ui.SOFT)
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f)); contentDescription = desc + if (on) ", on" else ""
            background = Ui.rounded(if (on) Ui.SEL_FILL else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else Ui.LINE, dp(1f))
            setOnClickListener { prefs.edit().putString("settingsLooksView", mode).apply(); build() }
        }
        bar.addView(viewBtn(R.drawable.ic_view_grid, !asList, "Grid", "grid"), LinearLayout.LayoutParams(dp(38f), dp(36f)).apply { marginEnd = dp(4f) })
        bar.addView(viewBtn(R.drawable.ic_view_list, asList, "List", "list"), LinearLayout.LayoutParams(dp(38f), dp(36f)))
        // Separate from grid/list (1.2.7): show every folder's looks right here, folder by folder, instead of one folder at a time.
        val unrolled = prefs.getBoolean("looksUnrolled", false)
        bar.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_unfold); imageTintList = android.content.res.ColorStateList.valueOf(if (unrolled) Ui.ACCENT_TEXT else Ui.SOFT)
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f)); contentDescription = "Show what's inside folders" + if (unrolled) ", on" else ", off"
            background = Ui.rounded(if (unrolled) Ui.SEL_FILL else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (unrolled) Ui.ACCENT else Ui.LINE, dp(1f))
            setOnClickListener { prefs.edit().putBoolean("looksUnrolled", !unrolled).apply(); toast(if (unrolled) "Folders as tiles" else "Folders opened in place"); build() }
        }, LinearLayout.LayoutParams(dp(38f), dp(36f)).apply { marginStart = dp(10f) })
        // The sort button sits right-aligned in the space that's left and shortens its label rather than run off the card.
        val sortSlot = FrameLayout(this)
        bar.addView(sortSlot, LinearLayout.LayoutParams(0, dp(36f), 1f).apply { marginStart = dp(6f) })
        // Every page sorts by its folder's own order; the top level sorts by All mine's (1.2.6).
        val sortName = LookFolder.SORTS.firstOrNull { it.first == folder.sort }?.second ?: "Manual"
        val filtered = looksFilter != "all"
        sortSlot.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f), 0, dp(12f), 0)
            val hot = sortOpen || filtered
            background = Ui.rounded(if (sortOpen) Ui.C3 else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (hot) Ui.ACCENT else Ui.LINE, dp(1f))
            addView(ImageView(this@SettingsActivity).apply { setImageResource(R.drawable.ic_sort_filter); imageTintList = android.content.res.ColorStateList.valueOf(if (hot) Ui.ACCENT else Ui.SOFT) },
                LinearLayout.LayoutParams(dp(20f), dp(20f)))
            addView(TextView(this@SettingsActivity).apply {
                text = sortName + when (looksFilter) { "bw" -> " · B&W"; "colour" -> " · Colour"; else -> "" }
                textSize = 13f; setTextColor(Ui.PAPER); setPadding(dp(6f), 0, 0, 0); maxLines = 1; isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            contentDescription = "Sort and filter: $sortName"
            setOnClickListener { sortOpen = !sortOpen; build() }
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END))
        c.addView(bar, Ui.matchWrap())

        if (sortOpen) {
            val panel = Ui.vstack(this, 6f).apply {
                background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f)); setPadding(dp(10f), dp(8f), dp(10f), dp(10f))
            }
            panel.addView(Ui.caps(this, "Sort by"))
            panel.addView(flow(LookFolder.SORTS.map { (id, n) ->
                Ui.chip(this, n, folder.sort == id, 32f) { lib.setSort(folder.id, id); store.saveLibrary(lib); build() }
            }, contentW - dp(44f)))
            if (chosen == null) panel.addView(note("Sorts the looks here at the top level (the same order as All mine). Each folder has its own sort."))
            panel.addView(Ui.caps(this, "Show").apply { setPadding(0, dp(4f), 0, 0) })
            val filters = listOf("all" to "All", "colour" to "Colour", "bw" to "B&W")
            panel.addView(flow(filters.map { (id, n) -> Ui.chip(this, n, looksFilter == id, 32f) { looksFilter = id; build() } }, contentW - dp(44f)))
            if (folder.sort != LookFolder.SORT_MANUAL) panel.addView(note("Dragging looks to reorder them switches this back to Manual."))
            c.addView(panel, Ui.matchWrap())
        }

        // The page: subfolders first (at the top level: every folder), then the looks — the same way in every folder (1.2.6).
        // Unrolled (1.2.7): each subfolder becomes a foldable heading with its looks under it, its own subfolders inside.
        fun keep(e: LookEntry) = when (looksFilter) { "colour" -> !bw(e); "bw" -> bw(e); else -> true }
        val subs = if (chosen == null) lib.children(null) else lib.children(chosen.id)
        val all = (if (chosen == null) lib.folderLooks(folder).filter { lib.unfiled(it.id) } else lib.folderLooks(chosen)).filter { keep(it) }
        val pageKey = chosen?.id ?: "top"
        val folded = prefs.getStringSet("looksFolded3", null) ?: emptySet()
        fun mixed(list: List<LookEntry>) = looksFilter == "all" && list.any { bw(it) } && list.any { !bw(it) }
        // Every foldable heading on this page, for Collapse / Expand.
        val keys = ArrayList<String>()
        if (unrolled) {
            fun collect(f: LookFolder) {
                keys += "u:${f.id}"
                val own = lib.folderLooks(f).filter { keep(it) }
                if (mixed(own)) { keys += "u:${f.id}:Colour"; keys += "u:${f.id}:B&W" }
                lib.children(f.id).forEach { collect(it) }
            }
            subs.forEach { collect(it) }
        }
        if (mixed(all)) { keys += "$pageKey:Colour"; keys += "$pageKey:B&W" }
        val anyOpen = keys.any { it !in folded }
        if (keys.isNotEmpty()) bar.addView(TextView(this).apply {
            text = if (anyOpen) "Collapse" else "Expand"; textSize = 12f; gravity = Gravity.CENTER; setTextColor(Ui.SOFT)
            background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f)); setPadding(dp(10f), 0, dp(10f), 0)
            setOnClickListener { prefs.edit().putStringSet("looksFolded3", if (anyOpen) folded + keys else folded - keys.toSet()).apply(); build() }
        }, 3, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36f)).apply { marginStart = dp(6f) })

        val gap = dp(6f)
        // Rows of equal-width tiles that fill the card (spare cells stay empty), each row as tall as its tallest tile.
        fun grid(items: List<View>, cols: Int, indent: Int = 0) {
            items.chunked(cols).forEach { chunk ->
                c.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false
                    setPadding(indent, 0, 0, 0)
                    for (j in 0 until cols) {
                        val v = chunk.getOrNull(j) ?: View(this@SettingsActivity)
                        addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { if (j < cols - 1) marginEnd = gap })
                    }
                }, Ui.matchWrap().apply { bottomMargin = gap })
            }
        }
        fun looksBlock(list: List<LookEntry>, f: LookFolder, indent: Int) {
            if (asList) list.forEach { e -> c.addView(lookRow(e, bw(e), f), Ui.matchWrap().apply { marginStart = indent }) }
            else grid(list.map { lookTile(it, f) }, 3, indent)
        }
        fun heading(title: String, n: Int, key: String, closed: Boolean, indent: Int, strong: Boolean, f: LookFolder? = null) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(indent, dp(8f), 0, dp(2f))
            addView(TextView(this@SettingsActivity).apply { text = if (closed) "▸" else "▾"; textSize = 13f; setTextColor(Ui.MUTED) }, LinearLayout.LayoutParams(dp(18f), ViewGroup.LayoutParams.WRAP_CONTENT))
            if (f != null) addView(ImageView(this@SettingsActivity).apply {
                setImageResource(R.drawable.ic_folder); imageTintList = android.content.res.ColorStateList.valueOf(if (f.builtIn) Ui.SOFT else Ui.ACCENT)
            }, LinearLayout.LayoutParams(dp(16f), dp(16f)).apply { marginEnd = dp(6f) })
            addView(TextView(this@SettingsActivity).apply {
                text = title; textSize = if (strong) 14f else 13f; typeface = Fonts.sansSemi; setTextColor(if (strong) Ui.PAPER else Ui.SOFT); maxLines = 2
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(this@SettingsActivity).apply { text = "$n"; textSize = 12f; typeface = Ui.mono; setTextColor(Ui.MUTED); setPadding(dp(8f), 0, dp(4f), 0) })
            contentDescription = "$title, ${looksWord(n)}, " + if (closed) "folded" else "open"
            setOnClickListener { prefs.edit().putStringSet("looksFolded3", if (closed) folded - key else folded + key).apply(); build() }
            if (f != null) {
                alpha = if (lib.shown(f)) 1f else 0.55f
                // The heading is the folder: hold it for its options, drop looks on it to file them.
                setOnLongClickListener { folderMenu(it, f); true }
                lookDropTarget(this, f)
            }
        }
        /** Looks split into Colour and B&W where they mix, each under its own foldable heading. */
        fun sectioned(list: List<LookEntry>, f: LookFolder, keyBase: String, indent: Int) {
            if (!mixed(list)) { looksBlock(list, f, indent); return }
            for ((t, part) in listOf("Colour" to list.filter { !bw(it) }, "B&W" to list.filter { bw(it) })) {
                val k = "$keyBase:$t"; val closed = k in folded
                c.addView(heading(t, part.size, k, closed, indent, false), Ui.matchWrap())
                if (!closed) looksBlock(part, f, indent)
            }
        }
        fun unroll(f: LookFolder, depth: Int) {
            val indent = dp(14f) * depth
            val k = "u:${f.id}"; val closed = k in folded
            c.addView(heading(f.name, lib.subtreeLooks(f).count { keep(it) }, k, closed, indent, true, f), Ui.matchWrap())
            if (closed) return
            val own = lib.folderLooks(f).filter { keep(it) }
            sectioned(own, f, k, indent + dp(14f))
            lib.children(f.id).forEach { unroll(it, depth + 1) }
            if (own.isEmpty() && lib.children(f.id).isEmpty()) c.addView(note("Empty.").apply { setPadding(indent + dp(32f), 0, 0, 0) })
        }

        if (unrolled) subs.forEach { unroll(it, 0) }
        else if (subs.isNotEmpty()) {
            if (asList) subs.forEach { f -> c.addView(folderItem(f, true), Ui.matchWrap().apply { bottomMargin = dp(4f) }) }
            else grid(subs.map { folderItem(it, false) }, 2)
        }
        if (chosen == null && all.isNotEmpty() && subs.isNotEmpty()) c.addView(Ui.caps(this, "Not in a folder").apply { setPadding(0, dp(10f), 0, dp(2f)) })
        sectioned(all, folder, pageKey, 0)
        if (chosen != null && all.isEmpty() && !unrolled) c.addView(note(when {
            looksFilter != "all" && lib.folderLooks(chosen).isNotEmpty() -> "Nothing here with this filter."
            subs.isNotEmpty() -> "No looks directly in this folder: they're in its subfolders."
            else -> "Empty. Hold a look and drop it on this folder, or use Folders… on a selection."
        }))
        selFolder = folder; selShown = all
        selectionBar(folder, all)
        // 1.5.2: adding looks, in the accent, under the looks it adds to.
        c.addView(TextView(this).apply {
            text = "+  Add looks"; textSize = 15f; typeface = Fonts.sansSemi; gravity = Gravity.CENTER; setTextColor(Ui.ACCENT_TEXT)
            // 1.5.3: outlined in the accent, not a solid block (Tom: accents a bit overbearing).
            background = Ui.rounded(blend(Ui.ACCENT, Ui.CARD, 0.12f), dp(Ui.R_CONTROL).toFloat(), Ui.ACCENT, dp(1f))
            contentDescription = "Add looks" + if (chosen != null && !chosen.builtIn) " to ${chosen.name}" else ""
            setOnClickListener { v -> addMenu(v, chosen) }
        }, Ui.matchWrap().apply { height = dp(46f); topMargin = dp(12f) })

        // 1.5.87 (Tom): the shoot screen's Looks menu without folders unless asked for.
        c0.addView(switchRow("Subfolders in the shoot screen's Looks menu", store.looksSubfolders) { store.looksSubfolders = it }, Ui.matchWrap())
        c0.addView(note("Off: the Looks menu shows your top-level folders only; each one holds all the looks of its subfolders in one set. Folders hidden from the Looks menu stay out either way."))
        // 1.4.9: Folders (drag to order and nest), Add looks and the shoot-screen menu layout used to be cards of their own.
        // Folders are dragged right in the library, + Add holds the adding, and the menu layout is set in the menu itself.
        swipeViewsCard()
    }

    /** 1.5.108: which list (photo or video) the Swipe views card shows. */
    private var swipeViewsVideo = false

    /**
     * 1.5.108 (Tom picked mockup D): the film strip's swipe views. Photo and video keep their own list; each view has a
     * switch, ≡ drags it to another place, smart views open their editor; + Smart view makes a new one.
     */
    private fun swipeViewsCard() {
        val c = card("swipeviews", "Swipe views", "Swiping up or down on the film strip in the shoot screen's Looks menu goes through these views in this order and wraps round. Switch a view off to skip it; drag ≡ to move it. Your folders that show in the Looks menu are views too, and so are smart views: saved filters of where the looks come from, film type, light and colour. Photo and video keep their own list. On the shoot screen, hold the view's name under the strip to do the same there.")
        // 1.5.120 (Tom): the standard order inside every view, as a chain of icons.
        c.addView(Ui.caps(this, "Standard order of looks"))
        c.addView(ViewOrder.chainEditor(this, store) {}, Ui.matchWrap())
        c.addView(note("Every view lists its looks in this order unless you give it your own (⇅ beside the view). Drag ≡ to choose which link sorts first; hold a tile and drag it sideways to move it."))
        c.addView(Ui.caps(this, "Views"), Ui.matchWrap().apply { topMargin = dp(10f) })
        val video = swipeViewsVideo
        c.addView(Ui.segmented(this, listOf("Photo", "Video"), if (video) 1 else 0) { swipeViewsVideo = it == 1; build() })
        val smarts = store.smartViews
        var items = store.viewItems(lib, video)
        fun save() = store.setViewItems(items, video)
        val list = ReorderList(this, dp(6f), { from, to -> items = items.toMutableList().apply { add(to, removeAt(from)) } }) { save() }
        for (it0 in items) {
            val id = it0.id
            val handle = TextView(this).apply { text = "≡"; textSize = 20f; gravity = Gravity.CENTER; setTextColor(Ui.SOFT); contentDescription = Tr.t("Drag to move") + " " + StripViews.name(id, lib, smarts) }
            val smart = StripViews.smartOf(id, smarts)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(56f)
                background = Ui.rounded(Ui.CHIP, dp(12f).toFloat(), Ui.LINE, dp(1f)); setPadding(0, dp(4f), dp(6f), dp(4f))
                alpha = if (it0.on) 1f else 0.55f
                if (smart != null) setOnClickListener { SmartViewEditor.show(this@SettingsActivity, store, lib, smart) { build() } }
                // 1.5.150 (Tom): tap Favourites to pick its looks from a grid you can filter and sort.
                if (id == LookTypes.VIEW_FAV) setOnClickListener { FavouritesPicker.show(this@SettingsActivity, store, lib) { build() } }
            }
            row.addView(handle, LinearLayout.LayoutParams(dp(36f), dp(48f)))
            row.addView(View(this).apply { background = Ui.rounded(StripViews.colour(id, store.smartViews), dp(2f).toFloat()) }, LinearLayout.LayoutParams(dp(4f), dp(34f)).apply { marginEnd = dp(10f) })
            val kind = when {
                id.startsWith(LookTypes.VIEW_FOLDER) -> "Your folder"
                smart != null -> "Smart view · tap to edit"
                id == LookTypes.VIEW_TYPES -> "All · Negative · Cine · Slide · Styled"
                id == LookTypes.VIEW_FAV -> "Tap to pick looks"
                id == LookTypes.VIEW_PHONE -> "The phone's own processing"
                id == LookTypes.VIEW_RECENT -> "The last ones you used"
                else -> "The bare spektrafilm stocks"
            }
            row.addView(Ui.vstack(this).apply {
                addView(TextView(this@SettingsActivity).apply { text = StripViews.name(id, lib, smarts); textSize = 14f; setTextColor(Ui.PAPER); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                addView(Ui.label(this@SettingsActivity, Tr.t(kind) + " · " + StripViews.countLabel(id, lib, smarts), 11f, Ui.SOFT).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                addView(Ui.label(this@SettingsActivity, ViewOrder.label(store, id), 11f, if (store.viewOrdering.isCustom(id)) Ui.ACCENT else Ui.MUTED))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(ViewOrder.button(this, store, lib, id) { build() }, LinearLayout.LayoutParams(dp(34f), dp(34f)).apply { marginEnd = dp(6f) })
            row.addView(Switch(this).apply {
                isChecked = it0.on; contentDescription = Tr.t("Show") + " " + StripViews.name(id, lib, smarts)
                val st = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
                thumbTintList = android.content.res.ColorStateList(st, intArrayOf(Ui.ACCENT, Ui.SOFT))
                trackTintList = android.content.res.ColorStateList(st, intArrayOf((Ui.ACCENT and 0x00FFFFFF) or 0x88000000.toInt(), Ui.C3))
                setOnCheckedChangeListener { _, v ->
                    // At least one view stays on.
                    if (!v && items.count { it.on } <= 1) { isChecked = true; toast("One view has to stay on"); return@setOnCheckedChangeListener }
                    items = items.map { x -> if (x.id == id) x.copy(on = v) else x }; save(); row.alpha = if (v) 1f else 0.55f
                }
            })
            list.addRow(row, handle)
        }
        c.addView(list, Ui.matchWrap())
        c.addView(TextView(this).apply {
            text = "+ " + Tr.t("Smart view"); textSize = 14f; gravity = Gravity.CENTER; setTextColor(Ui.PAPER)
            background = Ui.rounded(blend(Ui.ACCENT, Ui.CARD, 0.12f), dp(Ui.R_CONTROL).toFloat(), Ui.ACCENT, dp(1f))
            contentDescription = "New smart view"
            setOnClickListener { SmartViewEditor.show(this@SettingsActivity, store, lib, null) { build() } }
        }, Ui.matchWrap().apply { height = dp(44f) })
    }

    /** 1.5.85: the search text in the library (null = no search) and the All looks (flat) view. */
    private var looksQuery: String? = null
    private var looksFlat = false
    private var flatTop: String? = null

    /** Every look once, with the folder it is filed in (the first, in folder order; unfiled saved looks → All mine, stocks → Film stocks). */
    private fun everyLook(): List<Pair<LookEntry, LookFolder>> {
        val seen = LinkedHashMap<String, Pair<LookEntry, LookFolder>>()
        for ((f, _) in lib.tree()) if (f.id != LookFolder.QUICK && f.id != LookFolder.MINE && f.id != LookFolder.FILM) for (e in lib.folderLooks(f)) seen.putIfAbsent(e.id, e to f)
        lib.folderById(LookFolder.MINE)?.let { m -> lib.folderLooks(m).forEach { seen.putIfAbsent(it.id, it to m) } }
        lib.folderById(LookFolder.FILM)?.let { m -> lib.folderLooks(m).forEach { seen.putIfAbsent(it.id, it to m) } }
        return seen.values.toList()
    }

    /** Search box + All looks switch, and the results (in [c0]); the folder page ([page]) hides while results show. */
    private fun libraryFinder(c0: LinearLayout, page: View, bw: (LookEntry) -> Boolean) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val input = android.widget.EditText(this).apply {
            setSingleLine(); hint = Tr.t("Search looks or film stocks"); setText(looksQuery.orEmpty()); textSize = 14f
            setTextColor(Ui.PAPER); setHintTextColor(Ui.MUTED); imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f)); setPadding(dp(12f), 0, dp(12f), 0)
        }
        row.addView(input, LinearLayout.LayoutParams(0, dp(40f), 1f))
        row.addView(Ui.chip(this, "All looks", looksFlat, 36f) { looksFlat = !looksFlat; build() }.apply { contentDescription = "All looks in one list" + if (looksFlat) ", on" else ", off" },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40f)).apply { marginStart = dp(6f) })
        c0.addView(row, Ui.matchWrap().apply { topMargin = dp(14f) })
        val results = Ui.vstack(this, 2f)
        c0.addView(results, Ui.matchWrap())
        fun fill() {
            results.removeAllViews()
            val q = looksQuery?.trim().orEmpty()
            val on = q.isNotEmpty() || looksFlat
            page.visibility = if (on) View.GONE else View.VISIBLE
            if (!on) return
            var list = everyLook()
            if (looksFlat) {
                // Folder chips: everything, or one top-level folder with everything inside it.
                val tops = lib.children(null).filter { it.id != LookFolder.QUICK }
                results.addView(flow(listOf(Ui.chip(this, "Everything", flatTop == null, 30f) { flatTop = null; fill() }) +
                    tops.map { f -> Ui.chip(this, f.name, flatTop == f.id, 30f) { flatTop = if (flatTop == f.id) null else f.id; fill() } }, contentW - dp(28f)))
                val t = lib.folderById(flatTop)
                if (t != null) { val ids = lib.subtreeLooks(t).map { it.id }.toHashSet(); list = list.filter { it.first.id in ids } }
            }
            if (q.isNotEmpty()) list = list.filter { (e, _) -> e.name.contains(q, true) || baseById(e.recipe.base).name.contains(q, true) }
            list = list.filter { (e, _) -> when (looksFilter) { "colour" -> !bw(e); "bw" -> bw(e); else -> true } }.sortedBy { it.first.name.lowercase() }
            if (list.isEmpty()) { results.addView(note(if (q.isEmpty()) "No looks." else Tr.t("No look called") + " “$q”.")); return }
            results.addView(note(looksWord(list.size)))
            for ((e, f) in list.take(300)) {
                results.addView(Ui.vstack(this, 0f).apply {
                    addView(lookRow(e, bw(e), f), Ui.matchWrap())
                    addView(TextView(this@SettingsActivity).apply {
                        text = lib.path(f) + " · " + baseById(e.recipe.base).name; textSize = 11f; setTextColor(Ui.MUTED); maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(56f), 0, dp(8f), dp(4f))
                    })
                }, Ui.matchWrap())
            }
        }
        fill()
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { looksQuery = s?.toString(); fill() }
        })
    }

    /** 1.5.85: the looks used last, at the top level of the library. */
    private fun recentRow(c: LinearLayout) {
        val mine = lib.folderById(LookFolder.MINE) ?: return
        val recent = lib.lastUsed.entries.sortedByDescending { it.value }.mapNotNull { lib.byId(it.key) }.take(6)
        if (recent.isEmpty()) return
        c.addView(Ui.caps(this, "Recent"))
        recent.chunked(3).forEach { chunk ->
            c.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false
                for (j in 0 until 3) addView(chunk.getOrNull(j)?.let { lookTile(it, mine) } ?: View(this@SettingsActivity),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { if (j < 2) marginEnd = dp(6f) })
            }, Ui.matchWrap().apply { bottomMargin = dp(6f) })
        }
    }

    private fun markers(e: LookEntry): String = listOfNotNull(
        lib.slotOf(e.id).takeIf { it >= 0 }?.let { "C${it + 1}" },
        if (lib.activeId == e.id) "In use" else null,
        if (e.builtIn && lib.filmChanged(e.id)) "edited" else null,
    ).joinToString(" · ")

    /** 1.5.24 (Tom): the Lab tab behaves like the other tabs: the Lab opens in place, Settings' tab bar stays. */
    private fun openLabScreen() {
        labTab.launch(Intent(this, LabActivity::class.java).putExtra(LabActivity.EXTRA_EDIT, true).putExtra(LabActivity.EXTRA_FROM_LOOKS, true)
            .putExtra(LabActivity.EXTRA_AS_TAB, true))
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }

    private val labTab = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val to = r.data?.getStringExtra(EXTRA_SECTION) ?: return@registerForActivityResult
        if (to == CLOSE) { finish(); return@registerForActivityResult }
        if (to == "lab") { openLabScreen(); return@registerForActivityResult }
        if (SECTIONS.any { it.id == to } && section != to) { section = to; openBox = -1; openKey = null; openTile = -1; picked.clear(); multi = false; sortOpen = false; build(); scroll.scrollTo(0, 0) }
    }

    private fun openInLab(e: LookEntry) {
        lib.activate(e.id); store.saveLibrary(lib)
        startActivity(Intent(this, LabActivity::class.java).putExtra(LabActivity.EXTRA_EDIT, true).putExtra(LabActivity.EXTRA_FROM_LOOKS, true))
    }

    /** Ask for a name; if another look has it, keep both ("Name 2") or pick another. */
    private fun askFreeName(title: String, initial: String, except: String?, done: (String) -> Unit) {
        val input = EditText(this).apply { setText(Tr.t(initial)); setSelection(text.length); setSingleLine() }
        TrAlert(this).setTitle(title)
            .setView(FrameLayout(this).apply { setPadding(dp(20f), dp(8f), dp(20f), 0); addView(input) })
            .setPositiveButton("OK") { _, _ ->
                val n = input.text.toString().trim()
                if (n.isEmpty()) return@setPositiveButton
                val other = lib.byName(n, except)
                if (other == null) done(n)
                else TrAlert(this).setTitle("“${other.name}” already exists")
                    .setNegativeButton("Change name") { _, _ -> askFreeName(title, n, except, done) }
                    .setPositiveButton("Keep both") { _, _ -> done(Recipe.uniqueName(n, lib.names())) }.show()
            }.setNegativeButton("Cancel", null).show()
    }

    /** Tap selects (or toggles, in multi-select); double-tap opens the Lab; long press starts multi-select and drags to reorder. */
    @SuppressLint("ClickableViewAccessibility")
    private fun lookGestures(v: View, e: LookEntry, folder: LookFolder) {
        fun tap() {
            val was = multi
            if (multi) { if (e.id in picked) picked -= e.id else picked += e.id; if (picked.isEmpty()) multi = false }
            else if (picked.size == 1 && e.id in picked) picked.clear()
            else { picked.clear(); picked += e.id }
            refreshSelection(was)
        }
        val gd = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(ev: MotionEvent) = true
            // While several are being picked a tap counts at once (no double-tap to wait for).
            override fun onSingleTapUp(ev: MotionEvent): Boolean { if (multi) { tap(); return true }; return false }
            override fun onSingleTapConfirmed(ev: MotionEvent): Boolean { if (!multi) tap(); return true }
            override fun onDoubleTap(ev: MotionEvent): Boolean { if (multi) tap() else openInLab(e); return true }
            override fun onLongPress(ev: MotionEvent) {
                if (!multi) { multi = true; picked.clear() }
                picked += e.id
                v.background = Ui.rounded(Ui.C3, dp(Ui.R_CONTROL).toFloat(), Ui.ACCENT, dp(2f))
                lift(v, "look:${e.id}|${folder.id}")
            }
        })
        v.setOnTouchListener { _, ev -> gd.onTouchEvent(ev); true }
        v.isClickable = true
        v.setOnClickListener { tap() }
        v.setOnLongClickListener { if (!multi) { multi = true; picked.clear() }; picked += e.id; build(); true }
        dropTarget(v, { it.startsWith("look:") && !it.startsWith("look:${e.id}|") }) { p ->
            // Same folder: reorder. Another folder (in All): file it there, next to this look.
            val (ids, from) = draggedLooks(p)
            if (lib.dropOnLook(ids, from, folder.id, e.id)) store.saveLibrary(lib)
            build()
        }
    }

    /** Two cards, Photo preview and Film canister, each drawn as it looks; tap to choose. */
    private fun lookTilesChoice(): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val portra = LookEntry(LookLibrary.FILM_PREFIX + "portra400", "Portra 400", Recipe(base = "portra400"))
        val cards = ArrayList<Pair<String, LinearLayout>>()
        fun paint() = cards.forEach { (k, v) ->
            val on = store.lookTiles == k
            v.background = Ui.rounded(if (on) Ui.SEL_FILL else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else Ui.LINE, dp(1f))
        }
        for ((i, opt) in listOf("photo" to "Photo preview", "canister" to "Film canister").withIndex()) {
            val on = store.lookTiles == opt.first
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
                background = Ui.rounded(if (on) Ui.SEL_FILL else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else Ui.LINE, dp(1f))
                contentDescription = Tr.t(opt.second)
                setOnClickListener { store.lookTiles = opt.first; paint() }
            }
            cards += opt.first to card
            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true
                background = Ui.rounded(Ui.CARD, dp(6f).toFloat())
            }
            if (opt.first == "canister") { img.scaleType = ImageView.ScaleType.FIT_XY; img.setImageDrawable(Canister.drawable(portra)) }
            else lifecycleScope.launch {
                val bmp = withContext(kotlinx.coroutines.Dispatchers.Default) {
                    try {
                        val src = Illustration.scene(240, 172)
                        android.graphics.Bitmap.createBitmap(Luts.render(this@SettingsActivity, src, portra.recipe, 0f, Calibration.identity(), src.width), src.width, src.height, android.graphics.Bitmap.Config.ARGB_8888)
                    } catch (e: Exception) { null }
                }
                bmp?.let { img.setImageBitmap(it) }
            }
            card.addView(img, LinearLayout.LayoutParams(dp(96f), dp(69f)))
            card.addView(TextView(this).apply { text = Tr.t(opt.second); textSize = 13f; setTextColor(Ui.PAPER); gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6f) })
            row.addView(card, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i == 0) marginEnd = dp(8f) })
        }
        return row
    }

    private fun lookTile(e: LookEntry, folder: LookFolder): View {
        val on = e.id in picked
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(if (on) Ui.C3 else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else Ui.LINE, dp(if (on) 2f else 1f))
            setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
            addView(FrameLayout(this@SettingsActivity).apply {
                addView(View(this@SettingsActivity).apply { background = Ui.rounded(Ui.stockColour(e.recipe.base), dp(3f).toFloat()) })
                if (multi) addView(checkMark(on), FrameLayout.LayoutParams(dp(18f), dp(18f), Gravity.TOP or Gravity.END).apply { setMargins(dp(3f), dp(3f), dp(3f), dp(3f)) })
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40f)))
            // The whole name, on up to three lines (1.2.6), rather than cut after one.
            addView(TextView(this@SettingsActivity).apply { text = e.name; textSize = 12f; maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END; setTextColor(Ui.PAPER); setPadding(0, dp(5f), 0, 0); setLineSpacing(0f, 1.05f) })
            val m = markers(e)
            if (m.isNotEmpty()) addView(TextView(this@SettingsActivity).apply { text = m; textSize = 9f; typeface = Ui.mono; setTextColor(Ui.ACCENT); maxLines = 1 })
            contentDescription = e.name + (if (m.isNotEmpty()) ", $m" else "") + if (on) ", selected" else ""
            lookViews.getOrPut(e.id) { mutableListOf() } += this
            lookGestures(this, e, folder)
        }
    }

    private fun checkMark(on: Boolean) = TextView(this).apply {
        tag = "check"
        text = if (on) "✓" else ""; textSize = 11f; gravity = Gravity.CENTER; setTextColor(Ui.ON)
        background = Ui.rounded(if (on) Ui.ACCENT else 0x66000000, dp(9f).toFloat(), if (on) Ui.ACCENT else Ui.PAPER, dp(1f))
    }

    private fun lookRow(e: LookEntry, bw: Boolean, folder: LookFolder): View {
        val on = e.id in picked
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = Ui.rounded(if (on) Ui.C3 else 0, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else 0, if (on) dp(1.5f) else 0)
            setPadding(dp(8f), 0, dp(8f), 0)
            if (multi) addView(checkMark(on), LinearLayout.LayoutParams(dp(20f), dp(20f)).apply { marginEnd = dp(10f) })
            addView(View(this@SettingsActivity).apply { background = Ui.rounded(Ui.stockColour(e.recipe.base), dp(3f).toFloat()) }, LinearLayout.LayoutParams(dp(30f), dp(30f)))
            minimumHeight = dp(46f); setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            addView(TextView(this@SettingsActivity).apply { text = e.name; textSize = 14f; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setTextColor(Ui.PAPER); setPadding(dp(10f), 0, dp(6f), 0) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(this@SettingsActivity).apply { text = markers(e); textSize = 10f; typeface = Ui.mono; setTextColor(Ui.ACCENT) })
            contentDescription = e.name + if (on) ", selected" else ""
            setTag(R.id.look_row, true)
            lookViews.getOrPut(e.id) { mutableListOf() } += this
            lookGestures(this, e, folder)
        }
    }

    /** The actions for the selected looks, pinned above the tabs so they stay in reach. */
    private fun selectionBar(folder: LookFolder, shown: List<LookEntry>) {
        val ids = picked.filter { lib.byId(it) != null }
        if (ids.isEmpty()) { picked.clear(); multi = false; return }
        val single = ids.singleOrNull()?.let { lib.byId(it) }
        val saved = ids.filter { lib.byId(it)?.builtIn == false }
        val kinds = store.lookKinds
        val allBw = ids.all { id -> lib.byId(id)?.let { LookKinds.isBw(id, it.recipe.base, kinds) } == true }
        actionBar.visibility = View.VISIBLE
        actionBar.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@SettingsActivity).apply { text = if (single != null && !multi) single.name else "${ids.size} selected"; textSize = 14f; typeface = Fonts.sansSemi; setTextColor(Ui.PAPER); maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (multi && ids.size < shown.size) addView(TextView(this@SettingsActivity).apply {
                text = "All"; textSize = 13f; setTextColor(Ui.ACCENT); setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
                setOnClickListener { picked += shown.map { it.id }; refreshSelection(multi) }
            })
            addView(ImageView(this@SettingsActivity).apply {
                setImageResource(R.drawable.ic_close_x); imageTintList = android.content.res.ColorStateList.valueOf(Ui.SOFT)
                setPadding(dp(6f), dp(6f), dp(6f), dp(6f)); contentDescription = "Clear selection"
                setOnClickListener { picked.clear(); multi = false; build() }
            }, LinearLayout.LayoutParams(dp(32f), dp(32f)))
        })
        val acts = mutableListOf<View>()
        fun act(label: String, f: () -> Unit) { acts += Ui.chip(this, label, false, 34f, f).apply {
            if (label == "Delete") { setTextColor(ThemedPopup.DANGER); background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), ThemedPopup.DANGER, dp(1f)) }
        } }
        if (single != null) {
            act("Use") { lib.activate(single.id); store.saveLibrary(lib); toast("Using “${single.name}”"); build() }
            act("Edit in Look editor") { openInLab(single) }
            if (!single.builtIn) act("Rename") { askFreeName("Rename look", single.name, single.id) { n -> lib.replace(single.id, name = n); store.saveLibrary(lib); build() } }
            act("Duplicate") {
                val e = lib.add(Recipe.uniqueName(single.name, lib.names()), single.recipe)
                store.saveLibrary(lib); picked.clear(); picked += e.id; build()
            }
        }
        if (saved.isNotEmpty()) act("Share") {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, lib.shareCodes(saved)), "Share looks"))
        }
        act("Folders…") { folderDialog(ids) }
        val changedFilms = ids.filter { lib.byId(it)?.builtIn == true && lib.filmChanged(it) }
        if (changedFilms.isNotEmpty()) act("Restore default") {
            TrAlert(this).setTitle(if (changedFilms.size == 1) "Restore ${lib.byId(changedFilms[0])?.name}?" else "Restore ${changedFilms.size} film stocks?")
                .setMessage("Their saved settings go back to the built-in film stock.")
                .setPositiveButton("Restore") { _, _ -> changedFilms.forEach { lib.restoreFilm(it) }; store.saveLibrary(lib); build() }
                .setNegativeButton("Cancel", null).show()
        }
        act(if (allBw) "Mark colour" else "Mark B&W") { store.lookKinds = store.lookKinds + ids.associateWith { !allBw }; build() }
        if (saved.isNotEmpty()) act("Delete") {
            TrAlert(this).setTitle(if (saved.size == 1) "Delete “${lib.byId(saved[0])?.name}”?" else "Delete ${saved.size} looks?")
                .setMessage(if (saved.size < ids.size) "Film stocks are built in and stay." else null)
                .setPositiveButton("Delete") { _, _ -> lib.deleteLooks(saved); store.saveLibrary(lib); picked.clear(); multi = false; build() }
                .setNegativeButton("Cancel", null).show()
        }
        // 1.4.5: the actions wrap onto a second line instead of scrolling sideways, so Delete (last) is always in sight.
        // Tom couldn't find it at the end of the scrolling strip.
        actionBar.addView(flow(acts, resources.displayMetrics.widthPixels - dp(40f)))
    }

    private fun folderDialog(ids: List<String>) {
        // Quick, then your folders as a tree (subfolders stepped in).
        val tree = lib.tree().filter { (f, _) -> f.id == LookFolder.QUICK || !f.builtIn }
        val custom = tree.map { it.first }
        val inside = lib.folderById(looksFolder)?.takeIf { !it.builtIn }
        val names = tree.map { (f, d) -> "\u2003".repeat(d) + f.name } + "New folder…" + listOfNotNull(inside?.let { "New subfolder in ${it.name}…" })
        TrAlert(this).setTitle("Add ${if (ids.size == 1) "it" else "them"} to")
            .setItems(names.toTypedArray()) { _, i ->
                if (i >= custom.size) {
                    val parent = if (i == custom.size + 1) inside?.id else null
                    val input = EditText(this).apply { setSingleLine(); hint = "Folder name" }
                    TrAlert(this).setTitle(if (parent != null) "New subfolder" else "New folder")
                        .setView(FrameLayout(this).apply { setPadding(dp(20f), dp(8f), dp(20f), 0); addView(input) })
                        .setPositiveButton("Create") { _, _ -> lib.addFolderWith(input.text.toString().trim().ifEmpty { Tr.t("Folder") }, ids, parent); store.saveLibrary(lib); build() }
                        .setNegativeButton("Cancel", null).show()
                } else {
                    val f = custom[i]
                    if (f.id == LookFolder.QUICK) ids.forEach { lib.pin(it) } else lib.addToFolder(ids, f.id)
                    store.saveLibrary(lib); toast("Added to ${f.name}"); build()
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun askImport() {
        val clip = (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        val input = EditText(this).apply {
            setText(if (Recipe.codeStart(clip) >= 0) clip else ""); hint = "One code per line"
            minLines = 3; maxLines = 8; gravity = Gravity.TOP or Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        TrAlert(this).setTitle("Paste look codes")
            .setView(FrameLayout(this).apply { setPadding(dp(20f), dp(8f), dp(20f), 0); addView(input) })
            .setPositiveButton("Add") { _, _ -> importCodes(input.text.toString()) }
            .setNegativeButton("Cancel", null).show()
    }

    /** Imports every code in [text]. Several looks are offered a folder (named after the file); the file's sections become subfolders. */
    private fun importCodes(text: String, suggested: String? = null) {
        val res = Recipe.parseShareCodes(text, lib.names())
        if (res.looks.isEmpty()) { toast("No look codes found. Codes start with sfl1: (or spk1:)"); return }
        val added = res.looks.map { (n, r) -> lib.add(n, r) }
        store.saveLibrary(lib)
        toast(if (added.size == 1 && res.skipped == 0) "Added “${added[0].name}”" else "Added ${added.size} looks" + if (res.skipped > 0) " (${res.skipped} skipped)" else "")
        if (added.size < 2) { looksFolder = null; build(); return }
        val ids = added.map { it.id }
        val secs = res.sections.filterNotNull().distinctBy { it.lowercase() }
        val parent = lib.folderById(looksFolder)?.takeIf { !it.builtIn }
        val box = Ui.vstack(this, 6f).apply { setPadding(dp(20f), dp(4f), dp(20f), 0) }
        val input = EditText(this).apply { setText(Tr.t(suggested ?: "Imported")); setSelectAllOnFocus(true); setSingleLine() }
        box.addView(input)
        val insideBox = parent?.let { p -> android.widget.CheckBox(this).apply { this.text = "Inside “${lib.path(p)}”"; isChecked = false } }
        insideBox?.let { box.addView(it) }
        TrAlert(this).setTitle("Put the ${added.size} looks in a folder?")
            .apply { if (secs.isNotEmpty()) setMessage("Its sections become subfolders: ${secs.joinToString(", ")}.") }
            .setView(box)
            .setPositiveButton("Create folder") { _, _ ->
                val f = lib.addImportFolder(input.text.toString().trim().ifEmpty { Tr.t("Imported") }, ids, res.sections, if (insideBox?.isChecked == true) parent?.id else null)
                looksFolder = f.id; picked.clear(); multi = false
                store.saveLibrary(lib); build()
            }
            .setNegativeButton("No thanks") { _, _ -> looksFolder = null; build() }
            .setOnCancelListener { looksFolder = null; build() }
            .show()
    }

    // ---------- folders and subfolders (1.2.1) ----------

    /** Looks carried by a drag payload "look:<id>|<folder>": the whole selection when the dragged look is in it. */
    private fun draggedLooks(p: String): Pair<List<String>, String?> {
        val body = p.removePrefix("look:")
        val id = body.substringBefore('|')
        val from = body.substringAfter('|', "").ifEmpty { null }
        val ids = if (id in picked) picked.filter { lib.byId(it) != null } else listOf(id)
        return ids to from
    }

    private fun looksWord(n: Int) = if (n == 1) "1 look" else "$n looks"

    /** Files the dragged looks in [f]: moved between your folders, added otherwise. */
    private fun dropLooksInto(p: String, f: LookFolder) {
        val (ids, from) = draggedLooks(p)
        when (lib.dropLooks(ids, from, f.id)) {
            DropResult.MOVED -> toast("Moved ${looksWord(ids.size)} to ${f.name}")
            DropResult.ADDED -> toast("Added ${looksWord(ids.size)} to ${f.name}")
            DropResult.REFUSED -> toast("${f.name} fills itself")
            DropResult.NOTHING -> if (from != f.id) toast("Already in ${f.name}")
        }
        store.saveLibrary(lib); picked.clear(); multi = false
    }

    private fun lookDropTarget(v: View, f: LookFolder) {
        dropTarget(v, { it.startsWith("look:") && f.id != LookFolder.MINE && f.id != LookFolder.FILM && !it.endsWith("|${f.id}") }) { p -> dropLooksInto(p, f) }
    }

    /** Up one level: a folder's parent, or the top level. False when already at the top. */
    private fun folderUp(): Boolean {
        val f = lib.folderById(looksFolder) ?: return false
        looksFolder = f.parent; picked.clear(); multi = false; build()
        scroll.post { groups["library"]?.let { v -> if (scroll.scrollY > v.top) scroll.scrollTo(0, (v.top - dp(8f)).coerceAtLeast(0)) } }
        return true
    }

    /**
     * Top of the library card (1.2.6): ‹ back, the open folder's name in full (it wraps), and the path to it with every
     * level tappable; on the right + Folder / + Subfolder and the folder's menu. At the top level: just + Folder.
     */
    private fun libraryHeader(f: LookFolder?): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        if (f != null) {
            val up = lib.folderById(f.parent)
            addView(ImageView(this@SettingsActivity).apply {
                setImageResource(R.drawable.ic_back); imageTintList = android.content.res.ColorStateList.valueOf(Ui.PAPER)
                setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
                background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f))
                contentDescription = "Back to " + (up?.name ?: "the top level")
                setOnClickListener { folderUp() }
                // A look dropped on ‹ goes up a level: into the parent folder, or out of this folder at the top.
                dropTarget(this, { (it.startsWith("look:") && !f.builtIn) || (it.startsWith("folder:") && it != "folder:${f.id}") }) { p ->
                    if (p.startsWith("folder:")) {
                        // A folder dropped on ‹ moves up next to this one.
                        if (lib.moveFolderTo(p.removePrefix("folder:"), f.parent)) store.saveLibrary(lib)
                        return@dropTarget
                    }
                    val (ids, _) = draggedLooks(p)
                    if (up != null) dropLooksInto(p, up)
                    else { val n = lib.removeFromFolder(ids, f.id); store.saveLibrary(lib); picked.clear(); multi = false; if (n > 0) toast("Took ${looksWord(n)} out of ${f.name}") }
                }
            }, LinearLayout.LayoutParams(dp(40f), dp(40f)).apply { marginEnd = dp(10f) })
            addView(Ui.vstack(this@SettingsActivity, 1f).apply {
                addView(TextView(this@SettingsActivity).apply {
                    text = f.name; textSize = 17f; typeface = Fonts.sansSemi; setTextColor(Ui.PAPER); maxLines = 3
                    alpha = if (lib.shown(f)) 1f else 0.6f
                })
                // Path: Library › Film simulations › (this folder). Each level above opens on tap and takes dropped looks.
                val trail = LinearLayout(this@SettingsActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                fun part(label: String, target: LookFolder?) = TextView(this@SettingsActivity).apply {
                    text = label; textSize = 12f; setTextColor(Ui.ACCENT); setPadding(0, dp(3f), 0, dp(3f))
                    setOnClickListener { looksFolder = target?.id; picked.clear(); multi = false; build() }
                    if (target != null) lookDropTarget(this, target)
                }
                trail.addView(part("Library", null))
                for (a in lib.ancestry(f).dropLast(1)) {
                    trail.addView(TextView(this@SettingsActivity).apply { text = "  ›  "; textSize = 12f; setTextColor(Ui.MUTED) })
                    trail.addView(part(a.name, a))
                }
                addView(android.widget.HorizontalScrollView(this@SettingsActivity).apply { isHorizontalScrollBarEnabled = false; addView(trail) })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        } else {
            addView(TextView(this@SettingsActivity).apply { text = "All folders"; textSize = 13f; setTextColor(Ui.SOFT) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        // 1.5.2: the folder + up here, plain; adding looks has its own accent button under the looks (Tom, 9 Dec).
        if (f == null || !f.builtIn) addView(TextView(this@SettingsActivity).apply {
            text = if (f == null) "+  Folder" else "+  Subfolder"; textSize = 13f; typeface = Fonts.sansMedium; gravity = Gravity.CENTER; setTextColor(Ui.PAPER)
            background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f)); setPadding(dp(12f), 0, dp(12f), 0)
            contentDescription = if (f == null) "New folder" else "New subfolder in ${f.name}"
            setOnClickListener { askFolderName(if (f == null) "New folder" else "New subfolder in ${f.name}", "", f?.id) }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36f)).apply { marginStart = dp(8f) })
        if (f != null) addView(Ui.chip(this@SettingsActivity, "⋯", false, 34f) {}.apply {
            contentDescription = "Folder options"; setOnClickListener { v -> folderMenu(v, f) }
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(6f)
        })
        setPadding(0, 0, 0, dp(4f))
    }

    /**
     * A folder in the library (1.2.6): a tile in grid view (two across, the name on up to three lines), a full-width row in
     * list view. Tap opens; hold for its options; drop looks on it to file them. Hidden folders are dimmed.
     */
    private fun folderItem(sf: LookFolder, row: Boolean): View {
        // Everything inside, subfolders included (1.2.7: it said 0 for a folder whose looks are all in subfolders).
        val looks = lib.subtreeLooks(sf).size; val subs = lib.children(sf.id).size
        val meta = listOfNotNull(if (sf.builtIn) "default" else null, looksWord(looks), if (subs > 0) "$subs folder${if (subs == 1) "" else "s"}" else null, if (!sf.visible) "hidden" else null).joinToString(" · ")
        // 1.5.2: built-in folders stand apart (accent icon, tinted tile, a DEFAULT tag); yours are plain.
        val icon = ImageView(this).apply { setImageResource(R.drawable.ic_folder); imageTintList = android.content.res.ColorStateList.valueOf(if (sf.builtIn) Ui.ACCENT else Ui.SOFT) }
        val name = TextView(this).apply { text = sf.name; textSize = if (row) 15f else 14f; typeface = Fonts.sansSemi; setTextColor(Ui.PAPER); maxLines = 3 }
        val metaV = TextView(this).apply { text = meta; textSize = 11f; typeface = Ui.mono; setTextColor(Ui.MUTED); maxLines = 2 }
        val v = if (row) LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52f); setPadding(dp(10f), dp(8f), dp(12f), dp(8f))
            addView(icon, LinearLayout.LayoutParams(dp(22f), dp(22f)).apply { marginEnd = dp(12f) })
            addView(Ui.vstack(this@SettingsActivity, 1f).apply { addView(name); addView(metaV) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(optionsDots(sf))
            addView(ImageView(this@SettingsActivity).apply { setImageResource(R.drawable.ic_back); rotation = 180f; imageTintList = android.content.res.ColorStateList.valueOf(Ui.MUTED) }, LinearLayout.LayoutParams(dp(18f), dp(18f)))
        } else LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            minimumHeight = dp(84f); setPadding(dp(12f), dp(10f), dp(6f), dp(10f))
            addView(LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(icon, LinearLayout.LayoutParams(dp(22f), dp(22f)))
                addView(View(this@SettingsActivity), LinearLayout.LayoutParams(0, 1, 1f))
                addView(optionsDots(sf))
            }, Ui.matchWrap().apply { bottomMargin = dp(4f) })
            addView(name); addView(metaV.apply { setPadding(0, dp(2f), 0, 0) })
        }
        return v.apply {
            background = Ui.rounded(Ui.C3, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f))
            alpha = if (lib.shown(sf)) 1f else 0.55f
            contentDescription = "Folder ${sf.name}, $meta"
            setOnClickListener { looksFolder = sf.id; picked.clear(); multi = false; build() }
            // 1.4.9: hold to pick the folder up and drag it (Tom: one library view, no separate Folders card).
            // Options are on ⋯.
            setOnLongClickListener { lift(it, "folder:${sf.id}"); true }
            folderRowDrop(this, sf, across = !row)
        }
    }

    private fun askFolderName(title: String, initial: String, parentId: String?, done: ((LookFolder) -> Unit)? = null) {
        val input = EditText(this).apply { setText(Tr.t(initial)); setSelection(text.length); setSingleLine(); hint = "Folder name" }
        TrAlert(this).setTitle(title)
            .setView(FrameLayout(this).apply { setPadding(dp(20f), dp(8f), dp(20f), 0); addView(input) })
            .setPositiveButton("Create") { _, _ ->
                val f = lib.addFolder(input.text.toString().trim().ifEmpty { Tr.t("Folder") }, parentId)
                store.saveLibrary(lib); if (done != null) done(f) else build()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        fun ch(sh: Int) = ((((a shr sh) and 0xFF) * t + ((b shr sh) and 0xFF) * (1 - t)).toInt()).coerceIn(0, 255)
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** The library's + : new folder, new look, paste codes, import a file. Looks added land in the open folder. */
    private fun addMenu(anchor: View, f: LookFolder?) {
        val pm = ThemedPopup(this, anchor)
        pm.menu.add(1, 2, 1, "New look from the one in use…")
        pm.menu.add(1, 3, 2, "Paste look codes…")
        pm.menu.add(1, 4, 3, "Import a file of codes…")
        pm.menu.add(1, 5, 4, "Look from a photo…")
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                2 -> askFreeName("New look", Recipe.uniqueName(lib.active?.name ?: Tr.t("My look"), lib.names()), null) { n ->
                    val e = lib.add(n, lib.working)
                    if (f != null && !f.builtIn) lib.dropLooks(listOf(e.id), null, f.id)
                    store.saveLibrary(lib); toast("Saved “${e.name}”"); build()
                }
                3 -> askImport()
                4 -> pickFile.launch(arrayOf("text/plain"))
                5 -> pickPhoto.launch(arrayOf("image/jpeg"))
            }
            true
        }
        pm.show()
    }

    /** ⋯ on a folder tile or row: its options. */
    private fun optionsDots(f: LookFolder): View = TextView(this).apply {
        text = "⋯"; textSize = 18f; gravity = Gravity.CENTER; setTextColor(Ui.SOFT)
        contentDescription = "Options for ${f.name}"
        setOnClickListener { v -> folderMenu(v, f) }
        layoutParams = LinearLayout.LayoutParams(dp(36f), dp(30f))
    }

    /** Open · New subfolder · Rename · Move to the top level · Hide or show · Delete. */
    private fun folderMenu(anchor: View, f: LookFolder) {
        val pm = ThemedPopup(this, anchor)
        pm.menu.add(0, 1, 0, "Open")
        if (!f.builtIn) pm.menu.add(0, 2, 1, "New subfolder…")
        pm.menu.add(0, 3, 2, "Rename…")
        if (f.builtIn && f.name != LookFolder.builtInName(f.id)) pm.menu.add(0, 7, 2, "Back to the default name")
        if (f.parent != null) pm.menu.add(0, 4, 3, "Move to the top level")
        pm.menu.add(0, 5, 4, if (f.visible) "Hide from the Looks menu" else "Show in the Looks menu")
        if (!f.builtIn) pm.menu.add(1, 6, 5, "Delete folder…")
        else pm.menu.add(1, 0, 5, "Built-in folder: can't be deleted").setEnabled(false)
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> { looksFolder = f.id; picked.clear(); multi = false; build(); groups["library"]?.let { v -> scroll.post { scroll.smoothScrollTo(0, v.top) } } }
                2 -> askFolderName("New subfolder in ${f.name}", "", f.id) { nf -> looksFolder = nf.id; build() }
                3 -> {
                    val input = EditText(this).apply { setText(f.name); setSelection(f.name.length); setSingleLine() }
                    TrAlert(this).setTitle("Rename folder")
                        .setView(FrameLayout(this).apply { setPadding(dp(20f), dp(8f), dp(20f), 0); addView(input) })
                        .setPositiveButton("OK") { _, _ -> lib.renameFolder(f.id, input.text.toString()); store.saveLibrary(lib); build() }
                        .setNegativeButton("Cancel", null).show()
                }
                7 -> { lib.renameFolder(f.id, LookFolder.builtInName(f.id)); store.saveLibrary(lib); build() }
                4 -> { lib.moveFolderTo(f.id, null); store.saveLibrary(lib); build() }
                5 -> if (!lib.setFolderVisible(f.id, !f.visible)) toast("At least one folder has to stay visible") else { store.saveLibrary(lib); build() }
                6 -> {
                    // 1.4.5: the folder goes with its subfolders and the looks only it holds (Tom).
                    val treeIds = lib.folderTree(f.id).map { it.id }.toSet()
                    TrAlert(this).setMessage(lib.folderDeleteMessage(f.id))
                        .setPositiveButton("Delete") { _, _ ->
                            val up = f.parent
                            lib.deleteFolderTree(f.id); if (looksFolder in treeIds) looksFolder = up
                            picked.clear(); multi = false
                            store.saveLibrary(lib); build()
                        }.setNegativeButton("Cancel", null).show()
                }
            }
            true
        }
        pm.show()
    }

    /** Where a folder dropped on [f]'s row goes, from the finger's height in the row ([frac] 0 top … 1 bottom). */
    private fun folderZone(src: LookFolder, f: LookFolder, frac: Float): FolderZone? {
        if (src.id == f.id) return null
        val canIn = lib.canNest(src, f.id)
        val canBeside = lib.canNest(src, f.parent)
        return when {
            canIn && frac in 0.28f..0.72f -> FolderZone.INSIDE
            !canBeside -> if (canIn) FolderZone.INSIDE else null
            frac < 0.5f -> FolderZone.BEFORE
            else -> FolderZone.AFTER
        }
    }

    private enum class FolderZone { BEFORE, INSIDE, AFTER }

    private fun folderRowDrop(row: View, f: LookFolder, across: Boolean = false) {
        val normal = row.background
        val r = dp(Ui.R_CONTROL).toFloat()
        fun edge(top: Boolean) = android.graphics.drawable.LayerDrawable(arrayOf(
            Ui.rounded(Ui.CHIP, r, Ui.LINE, dp(1f)), android.graphics.drawable.GradientDrawable().apply { setColor(Ui.ACCENT); cornerRadius = dp(1.5f).toFloat() },
        )).apply {
            if (across) { setLayerWidth(1, dp(3f)); setLayerGravity(1, if (top) Gravity.START else Gravity.END) }
            else { setLayerHeight(1, dp(3f)); setLayerGravity(1, if (top) Gravity.TOP else Gravity.BOTTOM) }
        }
        fun zoneOf(e: DragEvent, p: String): FolderZone? = when {
            p.startsWith("look:") -> if (f.id == LookFolder.MINE || f.id == LookFolder.FILM || p.endsWith("|${f.id}")) null else FolderZone.INSIDE
            p.startsWith("folder:") -> lib.folderById(p.removePrefix("folder:"))?.let {
                folderZone(it, f, if (across) e.x / row.width.coerceAtLeast(1) else e.y / row.height.coerceAtLeast(1)) }
            else -> null
        }
        fun paint(z: FolderZone?) {
            row.background = when (z) {
                FolderZone.INSIDE -> Ui.rounded(Ui.C3, r, Ui.ACCENT, dp(2f))
                FolderZone.BEFORE -> edge(true)
                FolderZone.AFTER -> edge(false)
                null -> normal
            }
        }
        row.setOnDragListener { v, e ->
            val p = e.localState as? String ?: return@setOnDragListener false
            when (e.action) {
                DragEvent.ACTION_DRAG_STARTED -> true
                DragEvent.ACTION_DRAG_ENTERED, DragEvent.ACTION_DRAG_LOCATION -> { paint(zoneOf(e, p)); true }
                DragEvent.ACTION_DRAG_EXITED -> { paint(null); true }
                DragEvent.ACTION_DROP -> {
                    val z = zoneOf(e, p); paint(null)
                    if (z == null) return@setOnDragListener false
                    if (p.startsWith("look:")) { dropLooksInto(p, f); return@setOnDragListener true }
                    val src = lib.folderById(p.removePrefix("folder:")) ?: return@setOnDragListener false
                    val moved = when (z) {
                        FolderZone.INSIDE -> lib.moveFolderTo(src.id, f.id)
                        FolderZone.BEFORE -> lib.moveFolderTo(src.id, f.parent, f.id)
                        FolderZone.AFTER -> lib.moveFolderTo(src.id, f.parent, lib.children(f.parent).filter { it.id != src.id }.let { s -> s.getOrNull(s.indexOf(f) + 1)?.id })
                    }
                    if (moved) { store.saveLibrary(lib); if (z == FolderZone.INSIDE) toast("“${src.name}” is now inside “${f.name}”") }
                    true
                }
                DragEvent.ACTION_DRAG_ENDED -> { paint(null); v.alpha = if (lib.shown(f)) 1f else 0.5f; v.scaleX = 1f; v.scaleY = 1f; v.rotation = 0f; scheduleBuild(); true }
                else -> true
            }
        }
    }

    // ---------- Capture ----------

    private fun capture() {
        val raw = prefs.getBoolean("useRaw", true)
        val dng = prefs.getBoolean("keepDng", true)
        val phone = prefs.getBoolean("keepOriginal", false)

        // 1.3.7: regrouped. Development = where the photo comes from; Exposure and colour = how it is placed; Files = what is saved.
        val dev = card("processing", "Development", "RAW: develops the sensor data, as spektrafilm intends; the preview calibrates itself from each RAW photo to match it. Off: develops the phone's processed image, faster, and exactly what the preview shows.")
        dev.addView(switchRow("Develop from RAW", raw) { prefs.edit().putBoolean("useRaw", it).apply(); build() })
        // 1.5.186 (Tom, after AaronFilm's app).
        dev.addView(developLaterRow())
        dev.addView(note("New photos wait until you tap Develop now under the picture on the shoot screen, so shooting stays quick and the phone cool. A quick picture of each is in the gallery meanwhile. The live preview doesn't learn from photos that waited. Night, HDR and other merged photos, and Standard camera, are always finished right away."))
        // 1.5.188 (Tom: anything heavy gets a switch, off by default).
        dev.addView(switchRow("Zoom into the grain", prefs.getBoolean(GrainZoomActivity.PREF, false)) { prefs.edit().putBoolean(GrainZoomActivity.PREF, it).apply() })
        dev.addView(note("Hold your last photo on the shoot screen, or tap Grain in Develop, and pinch in from the whole photo to single crystals; past the closest view, the red, green and blue layers turn in 3D. The crystals are simulated from the finished picture. Heavy work for the phone while it is open; it changes nothing in your photos."))
        // 1.5.115 (Tom: don't rely on the phone's own processing): the live picture from the sensor's RAW stream.
        dev.addView(sub("Viewfinder"))
        dev.addView(viewfinderPicker(), Ui.matchWrap())
        dev.addView(note("Lightweight: the phone's own preview, corrected to look like your developed photo. About once a second it is compared with one RAW frame, and its tones and colours follow. RAW sensor: every frame is developed from the sensor's data, which is closest to the photo but uses more battery. The front camera is always Lightweight."))
        if (raw) {
            dev.addView(sub("Lens colour correction"))
            val luma = prefs.getString("lensColour", "camera") == "luma"
            dev.addView(Ui.segmented(this, listOf("Camera's map", "Brightness only"), if (luma) 1 else 0) {
                prefs.edit().putString("lensColour", if (it == 1) "luma" else "camera").apply(); MainActivity.applyProcessingPrefs(prefs); build()
            }, Ui.matchWrap())
            // 1.5.24 (Tom): what the two do, as a picture.
            dev.addView(LensDemo(this, luma), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(86f)))
            dev.addView(note("Lenses make the corners darker and slightly tinted. Camera's map: the phone's own correction of both. Brightness only: fixes the darkening and leaves colour alone; pick it if Camera's map gives you greenish or magenta corners."))
        }
        // 1.3.9: how a film stock is finished: scanned at a lab (black and white set by the scanner) or as an optical print.
        dev.addView(sub("Film finish"))
        val scan = Luts.finishFrom(prefs) == Luts.FINISH_SCAN
        dev.addView(Ui.segmented(this, listOf("Lab scan", "Print"), if (scan) 0 else 1) {
            prefs.edit().putString("filmFinish", if (it == 0) Luts.FINISH_SCAN else Luts.FINISH_PRINT).apply(); MainActivity.applyProcessingPrefs(prefs); build()
        }, Ui.matchWrap())
        dev.addView(finishDemo(scan), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        dev.addView(note("Lab scan: like a scanned negative, bright whites that can burn out and deep blacks. Print: like the optical print itself, the paper's softer black and creamier white. Compare the two ends of the grey steps. Shown with Portra 400 on a drawn test scene."))
        // 1.5.55 (Tom: reds turned orange): the film stocks' own hue shifts (default, Tom's choice), half, or none (FilmHues).
        dev.addView(sub("Film hues"))
        val hm = FilmHues.MODES.indexOf(FilmHues.from(prefs)).coerceAtLeast(0)
        dev.addView(Ui.segmented(this, listOf("Film's own", "Softer", "Faithful"), hm) {
            prefs.edit().putString("filmHues", FilmHues.MODES[it]).apply(); MainActivity.applyProcessingPrefs(prefs); build()
        }, Ui.matchWrap())
        dev.addView(note("Film's own: each stock's hue shifts as its data gives them (reds toward orange, greens toward yellow, blues toward cyan). Softer: half of those shifts. Faithful: hues stay where they were in the scene; the film keeps its tones, saturation and grain. RAW files are never affected."))
        // 1.5.79/1.5.80: grain of RAW photos: the fast noise, or developed through the physical emulsion (Emulsion).
        if (raw) {
            dev.addView(sub("Film grain"))
            val cg = prefs.getBoolean("crystalGrain", false)
            dev.addView(Ui.segmented(this, listOf("Fast", "Crystals"), if (cg) 1 else 0) {
                prefs.edit().putBoolean("crystalGrain", it == 1).apply(); build()
            }, Ui.matchWrap())
            dev.addView(note("Crystals: RAW photos are developed through a simulated emulsion. Three layers of silver-halide crystals, blue-sensitive on top and red-sensitive on the base; light spreads a little more in each deeper layer. A crystal that catches 4 photons develops into a dye cloud, and big crystals catch light first, so shadows get coarser grain and highlights finer. The crystals follow the look's film: flat tabular crystals for modern colour stocks, cubic ones for black and white and Kodachrome (tap the microscope to see both). Each RAW photo takes a few seconds longer; you can keep shooting while it works. The amount is the look's Grain, as on screen; the live picture shows grain with the same strength across tones (coarser shadows, finer highlights), drawn by the GPU."))
            dev.addView(GrainMicroscope(this), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(300f)))
        }

        computer()
        // 1.5.20/1.5.23 (Tom): the preview's training has its own group: what it learned from, how far along it is.
        if (raw) {
            val tr = card("training", "Training", "The viewfinder no longer needs this: it compares itself with the RAW while you frame. What is learned here is for photos that have to be developed from the phone's JPEG. It learns from RAW photos taken with the Lightweight viewfinder. Looks don't matter. Vary the light, colours and tones, and hold still for a moment as you press.")
            tr.addView(switchRow("Learn from new RAW photos", prefs.getBoolean("calLearn", true)) { prefs.edit().putBoolean("calLearn", it).apply() })
            for ((i, k) in CAL_KEYS.withIndex()) tr.addView(trainingCard(k, if (i == 0) "Back camera" else "Front camera"))
            // 1.5.173 (Tom): the flash colours the app learns (back LED, front screen), next to the preview's training.
            tr.addView(flashCard())
            tr.addView(note("Done means all four are ticked; then, if the preview still differs from your photos, it's a real difference worth reporting. Photos whose preview didn't line up with the photo are never kept; photos far off the rest are switched off by the app (shown as unusual in Training photos)."))
            tr.addView(flow(listOf(
                Ui.chip(this, "Training photos", false, 34f) { trainingPhotos() },
                Ui.chip(this, "Retrain", false, 34f) { retrain("Preview re-trained") },
                Ui.chip(this, "Save training data", false, 34f) { saveTrainingData() },
                Ui.chip(this, "Start from scratch", false, 34f) {
                    TrAlert(this).setTitle("Start the preview calibration from scratch?")
                        .setMessage("Removes every training photo (your saved photos stay). The preview shows the camera's own colours until the next RAW photo.")
                        .setPositiveButton("Start from scratch") { _, _ ->
                            for (k in CAL_KEYS) { calSet(k).clear(); prefs.edit().remove(k).remove(k + "_status").apply() }
                            toast("Calibration cleared"); build()
                        }.setNegativeButton("Cancel", null).show()
                },
            ), contentW - dp(24f)))
        }
        val proc = card("exposure", "Exposure and colour")
        // 1.5.49 (Tom: like on mirrorless cameras).
        proc.addView(sub("Min shutter speed (auto exposure)"))
        proc.addView(flow(Store.MIN_SHUTTERS.map { (n, ns) -> Ui.chip(this, n, ns == store.minShutter) { store.minShutter = ns; build() } }))
        proc.addView(note(if (store.minShutter == 0L) "Auto: the app's own program keeps 1/60 s while it can, then goes to 1/30 s." else
            "Auto exposure keeps the shutter at ${Store.minShutterLabel(store.minShutter)} s or faster and raises the ISO instead; only at the top ISO does it go slower. Also in the Exposure menu (under Shutter / ISO) and as a Q tile."))
        proc.addView(sub("Auto white balance"))
        val awb = prefs.getString("autoWb", "natural")
        val awbOpts = listOf("camera" to "Camera's", "natural" to "Natural", "neutral" to "Neutral")
        proc.addView(Ui.segmented(this, awbOpts.map { it.second }, awbOpts.indexOfFirst { it.first == awb }.coerceAtLeast(0)) {
            prefs.edit().putString("autoWb", awbOpts[it].first).apply(); MainActivity.applyProcessingPrefs(prefs); build()
        }, Ui.matchWrap())
        proc.addView(TextView(this).apply {
            text = when (awb) {
                "camera" -> "The phone's own auto white balance, as it is (it keeps lamplight quite orange)."
                "neutral" -> "Removes nearly all of the warm or cool cast the phone leaves; lamplight looks almost white."
                else -> "Removes most of the warm or cool cast the phone leaves, keeping a little of the light's mood."
            } + " Only with WB on Auto; the look's Warmth still adds on top."
            textSize = 12f; setTextColor(Ui.MUTED)
        })
        // 1.5.144 (Tom): flash photos use the flash's white balance, whatever the look says.
        proc.addView(switchRow("Flash white balance", store.flashWbOverLook) { store.flashWbOverLook = it })
        proc.addView(note("On: photos with the flash use the flash's own white balance, even when the look or the WB menu says Daylight, Tungsten or a Kelvin. Off: only with WB on Auto."))

        val files = card("files", "Files", "The film JPEG is always saved. Highlighted boxes are the files that get saved.")
        files.addView(FlowView(this).apply { this.raw = raw; this.dng = dng; this.phone = phone; this.neutral = true }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(150f)))
        files.addView(switchRow("DNG + XMP" + if (!raw) " (needs RAW)" else "", raw && dng, enabled = raw) { prefs.edit().putBoolean("keepDng", it).apply(); build() })
        // 1.5.101 (Tom): photos with a DNG can be developed again with another look.
        if (raw && dng) files.addView(Ui.chip(this, "Develop RAW photos", false) { startActivity(Intent(this, DevelopPhotosActivity::class.java)) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40f)).apply { topMargin = dp(4f); bottomMargin = dp(4f) })
        files.addView(switchRow("The phone's own JPEG", phone) { prefs.edit().putBoolean("keepOriginal", it).apply(); build() })
        val q = prefs.getInt("jpegQuality", 95).coerceIn(80, 100)
        files.addView(Ui.slider(this, "JPEG quality", 80, 100, q, 95, fmt = { "$it" }, onDone = { prefs.edit().putInt("jpegQuality", it).apply() }) {}, Ui.matchWrap())
        // 1.5.0: the film's border around the saved photo (FilmBorder).
        files.addView(sub("Film border"))
        val fb = FilmBorder.STYLES.indexOf(prefs.getString("filmBorder", FilmBorder.OFF)).coerceAtLeast(0)
        files.addView(Ui.segmented(this, listOf("None", "Frame edge", "Film strip"), fb) { prefs.edit().putString("filmBorder", FilmBorder.STYLES[it]).apply(); build() }, Ui.matchWrap())
        files.addView(note(when (fb) {
            1 -> "A thin band of the film's own black around the frame, as a scanner's carrier shows it."
            2 -> "The whole film strip: rebate, sprocket holes and the stock's edge markings with the frame number, all rendered through the look's film."
            else -> "Saved photos only. The film's border is rendered through the look's own film and grain."
        }))
        val p3 = prefs.getString("colorSpace", "srgb") == "p3"
        files.addView(sub("Colour space"))
        files.addView(Ui.segmented(this, listOf("sRGB", "Display P3"), if (p3) 1 else 0) { prefs.edit().putString("colorSpace", if (it == 1) "p3" else "srgb").apply(); build() }, Ui.matchWrap())
        files.addView(TextView(this).apply {
            text = "JPEGs → Pictures/Safelight\nDNG + .xmp → Documents/Safelight"; textSize = 12f; typeface = Ui.mono; setTextColor(Ui.MUTED); setLineSpacing(0f, 1.2f)
        })

        nightCard(raw)
        creativeCard()
    }

    /** Video (1.1): modes come from what the camera and its encoders report. Hold the shutter to switch photo ↔ video. */
    private fun video() {
        val caps = VideoCaps.get(this, false)
        val vid = card("video", "Video", "Switch between photo and video with the switch in the top bar (or place it in a box, the quick menu or a gesture). Video records the look as the preview shows it, " +
            "with the camera's real shutter speed and ISO. Rates above 60 use the camera's high-speed mode: the look still applies, " +
            "manual exposure doesn't, and there is no sound in slow motion. Stabilisation crops the frame a little. " +
            "Strong noise reduction cleans dim scenes best but can cost frame rate at 4K 60. With the auto shutter speed at twice the frame rate, the app holds the shutter there and moves only the ISO, " +
            "so dim scenes get the lowest ISO a natural-looking shutter allows; metering is then the whole frame.")
        if (caps.modes.isEmpty()) { vid.addView(note("This camera reports no video modes.")); return }
        val cur = VideoPlan.resolve(store.videoMode, caps.modes)
        vid.addView(sub("Format"))
        vid.addView(flow(caps.modes.map { m -> Ui.chip(this, m.label, m == cur) { store.videoMode = m.id; build() } }))
        // 1.5.122: frame averaging (from the Unspektrawesome review).
        if (cur != null && !cur.highSpeed && cur.fps >= 48) {
            vid.addView(switchRow("Blend into ${cur.fps / 2} fps", prefs.getBoolean("videoBlend", false)) { prefs.edit().putBoolean("videoBlend", it).apply() }, Ui.matchWrap())
            vid.addView(note("Records at ${cur.fps} fps and blends each two frames into one: a ${cur.fps / 2} fps clip with natural motion blur, as from a film camera's open shutter, and less noise. Uses the phone stream (film video from RAW runs at up to 30 fps)."))
        }
        // 1.5.122 (Tom: no Oppo processing anywhere): film video developed from the sensor's RAW stream.
        vid.addView(sub("Picture from"))
        val rawSrc = prefs.getString("videoSource", "raw") != "phone"
        vid.addView(Ui.segmented(this, listOf("RAW sensor", "Phone stream"), if (rawSrc) 0 else 1) {
            prefs.edit().putString("videoSource", if (it == 0) "raw" else "phone").apply(); build()
        }, Ui.matchWrap())
        vid.addView(note("RAW sensor: every frame is developed from the sensor's own data through the film, like your RAW photos, with no noise reduction, sharpening or stabilisation from the phone. Up to 30 fps and the size of the binned sensor (about 2K); faster or bigger formats, the front camera and HEVC + RAW use the phone stream. Phone stream: the phone's processed video, lighter on battery and heat."))
        // 1.5.122: the microphone source (the phone's processing or none).
        vid.addView(sub("Microphone"))
        val mic = MicSource.of(prefs.getString("micSource", null))
        vid.addView(Ui.segmented(this, MicSource.entries.map { it.label }, mic.ordinal) {
            prefs.edit().putString("micSource", MicSource.entries[it].key).apply(); build()
        }, Ui.matchWrap())
        vid.addView(note("Unprocessed: the microphones as they are, no noise reduction or automatic level (quieter, natural). Camcorder: the phone's video tuning. Standard: the phone's usual processing. Live music: tuned for loud music and singing. If the phone refuses one, Camcorder is used."))
        // 1.5.122: uncompressed sound, as a WAV beside the clip (the MP4 keeps its AAC).
        vid.addView(switchRow("Uncompressed sound (WAV)", prefs.getBoolean("audioWav", false)) { prefs.edit().putBoolean("audioWav", it).apply() }, Ui.matchWrap())
        vid.addView(note("Also saves the sound as it was recorded, 48 kHz 16-bit, as a WAV named like the clip in Documents/Safelight, starting with the clip's first frame, for editing. The clip keeps its own compressed sound."))
        vid.addView(sub("Codec"))
        // 1.5.41 (Tom: RAW video belongs with the codecs, like JPEG + RAW): "HEVC + RAW" records the clip with the look and the RAW negative.
        // 1.5.43 (Tom: "why not also H.264 + RAW?"): the codec of the film copy can be either; the negative itself stays HEVC where offered.
        val codecs = (if (caps.hevc) listOf("hevc" to false, "avc" to false, "hevc" to true, "avc" to true) else listOf("avc" to false, "avc" to true))
        val curCodec = if (store.videoCodec == "hevc" && caps.hevc) "hevc" else "avc"
        val ci = codecs.indexOf(curCodec to store.videoNegative).coerceAtLeast(0)
        val names = mapOf("hevc" to "HEVC", "avc" to "H.264")
        vid.addView(Ui.segmented(this, codecs.map { names[it.first] + if (it.second) " + RAW" else "" }, ci) {
            store.videoCodec = codecs[it].first; store.videoNegative = codecs[it].second
            build()
        }, Ui.matchWrap())
        if (store.videoNegative) {
            vid.addView(note("Two files per clip: the video with the look (1080p, 16:9, in the codec chosen) and a flat RAW negative (SFN_….mp4, 2K, from the sensor's RAW frames, white balance and colour as in RAW photos) that you can develop with any look afterwards. Back camera only; not with high-speed rates or stabilisation."))
            vid.addView(Ui.chip(this, "Develop RAW videos", false) { startActivity(Intent(this, DevelopActivity::class.java)) })
        }
        vid.addView(sub("Quality"))
        val qi = VideoPlan.QUALITIES.indexOfFirst { it.first == store.videoQuality }.coerceAtLeast(0)
        vid.addView(Ui.segmented(this, VideoPlan.QUALITIES.map { it.second }, qi) { store.videoQuality = VideoPlan.QUALITIES[it].first; build() }, Ui.matchWrap())
        if (cur != null) {
            val hevc = store.videoCodec == "hevc" && caps.hevc
            val play = if (cur.highSpeed && store.videoSlowMo) 30 else cur.fps
            val bps = VideoPlan.bitrate(cur.w, cur.h, play, hevc, store.videoQuality, if (hevc) caps.maxBpsHevc else caps.maxBpsAvc)
            vid.addView(TextView(this).apply { text = "${cur.w}×${cur.h} · ${cur.fps} fps · ${VideoPlan.bitrateLabel(bps)}"; textSize = 12f; typeface = Ui.mono; setTextColor(Ui.SOFT) })
        }
        vid.addView(switchRow("Sound", store.videoAudio) { store.videoAudio = it })
        // 1.5.124: our own gyro stabilisation by default (works without the camera's), the camera's on request.
        vid.addView(switchRow("Stabilisation", store.videoStab) { store.videoStab = it; build() })
        if (store.videoStab) {
            val modes = if (caps.canStabilise) listOf("gyro", "phone") else listOf("gyro")
            vid.addView(Ui.segmented(this, modes.map { if (it == "gyro") "Safelight (gyro)" else "Phone's" }, modes.indexOf(store.stabMode).coerceAtLeast(0)) {
                store.stabMode = modes[it]; build()
            }, Ui.matchWrap())
            vid.addView(note("Safelight (gyro): the clip follows a smoothed copy of how the phone moved, from the gyroscope, zoomed in about 12 % to hide the edges; works with film video from RAW. While recording the screen shows it stabilised too, and the sensor's row-by-row readout (rolling shutter) is corrected. Phone's: the camera's own stabilisation (phone stream only). Not in slow motion or on the front camera."))
        }
        vid.addView(switchRow("Gyroflow motion log", prefs.getBoolean("gyroLog", false)) { prefs.edit().putBoolean("gyroLog", it).apply() }, Ui.matchWrap())
        vid.addView(note("Saves the gyroscope and accelerometer readings of each clip as a .gcsv file named like it in Documents/Safelight, so Gyroflow on a computer can stabilise it again (with lens profile and rolling shutter)."))
        vid.addView(sub("Auto shutter speed"))
        vid.addView(Ui.segmented(this, listOf("Twice the frame rate", "Phone's choice"), if (store.videoShutter == "angle") 0 else 1) {
            store.videoShutter = if (it == 0) "angle" else "phone"; build()
        }, Ui.matchWrap())
        if (store.videoShutter == "angle") {
            vid.addView(sub("Mains lights (avoids flicker)"))
            val mains = listOf(50, 60, 0)
            vid.addView(Ui.segmented(this, listOf("50 Hz", "60 Hz", "Ignore"), mains.indexOf(store.videoMains).coerceAtLeast(0)) { store.videoMains = mains[it]; build() }, Ui.matchWrap())
            if (cur != null && !cur.highSpeed) vid.addView(TextView(this).apply {
                val ns = VideoPlan.baseShutterNs(cur.fps, store.videoMains)
                text = "${cur.fps} fps → 1/${Math.round(1e9 / ns)} s, ISO follows the light"; textSize = 12f; typeface = Ui.mono; setTextColor(Ui.SOFT)
            })
        }
        vid.addView(sub("Noise reduction (the camera's own)"))
        val nrs = listOf("off" to "Off", "std" to "Standard", "high" to "Strong")
        vid.addView(Ui.segmented(this, nrs.map { it.second }, nrs.indexOfFirst { it.first == store.videoNr }.coerceAtLeast(0)) { store.videoNr = nrs[it].first; build() }, Ui.matchWrap())
        vid.addView(switchRow("Film grain in video", store.videoGrain) { store.videoGrain = it })
        vid.addView(note("Off: looks add no film grain to video: the viewfinder in video mode, recordings and developed RAW negatives. Photos keep their grain. Also in the video quick menu (Film grain)."))
        vid.addView(switchRow("Stop recording if the phone reports overheating", store.videoHeatStop) { store.videoHeatStop = it })
        if (caps.modes.any { it.highSpeed })
            vid.addView(switchRow("High-speed clips play slowed down", store.videoSlowMo) { store.videoSlowMo = it; build() })
        vid.addView(TextView(this).apply { text = "Videos → Movies/Safelight"; textSize = 12f; typeface = Ui.mono; setTextColor(Ui.MUTED) })
    }

    /** 1.5.47 (Tom: "where is the creative menu in settings?"): the creative modes' settings, as in the shoot-screen menu. */
    private fun creativeCard() {
        val c = card("creative", "Creative modes", "Live ND, multiple exposure, HDR bracket, live composite and focus stack, plus filters on one photo: graduated ND, bloom, mist and infrared. On the shoot screen they live in the Creative menu: put it in a box (Your screen › Creative modes), on a Q tile (Creative), or on any gesture (Gestures › Creative modes). Each takes several frames and saves one photo with the look, plus a DNG where the lens gives RAW. They work with the front camera and other lenses too: focus stack needs a lens that can focus, live composite one with manual exposure.")
        c.addView(sub("Mode"))
        // 1.5.72: multi-frame modes, then the one-photo filters (as in the shoot-screen menu).
        // 1.5.74 (Tom): filters stack with each other and with the mode.
        c.addView(Ui.segmented(this, listOf("Off", "ND", "Multi", "HDR", "Comp.", "Focus"), Creative.MODE_IDS.indexOf(store.creative)) { store.creative = Creative.MODE_IDS[it]; build() }, Ui.matchWrap())
        c.addView(sub("Filters (any together, with the mode too)"))
        for ((id, name) in listOf("gnd" to "Graduated ND", "bloom" to "Bloom filter", "mist" to "Mist filter", "ir" to "Infrared filter"))
            c.addView(switchRow(name, store.filterOn(id)) { store.setFilter(id, it); build() })
        c.addView(sub("Live ND strength"))
        c.addView(Ui.segmented(this, Creative.ND_STOPS.map { Creative.ndLabel(it) }, Creative.ND_STOPS.indexOf(store.ndStops)) { store.ndStops = Creative.ND_STOPS[it]; build() }, Ui.matchWrap())
        c.addView(sub("Multiple exposure: frames · blend"))
        c.addView(Ui.segmented(this, Creative.MULTI_FRAMES.map { "$it" }, Creative.MULTI_FRAMES.indexOf(store.multiFrames)) { store.multiFrames = Creative.MULTI_FRAMES[it]; build() }, Ui.matchWrap())
        c.addView(Ui.segmented(this, Creative.BLENDS.map { it.second }, Creative.BLEND_IDS.indexOf(store.multiBlend)) { store.multiBlend = Creative.BLEND_IDS[it]; build() }, Ui.matchWrap().apply { topMargin = dp(4f) })
        c.addView(sub("Multiple exposure balance (Add): which frames count more"))
        c.addView(Ui.segmented(this, Creative.BALANCES.map { it.second }, Creative.BALANCES.indexOfFirst { it.first == store.multiBalance }) { store.multiBalance = Creative.BALANCES[it].first; build() }, Ui.matchWrap())
        c.addView(sub("HDR bracket: frames · spread"))
        c.addView(Ui.segmented(this, Creative.HDR_FRAMES.map { "$it" }, Creative.HDR_FRAMES.indexOf(store.hdrFrames)) { store.hdrFrames = Creative.HDR_FRAMES[it]; build() }, Ui.matchWrap())
        c.addView(Ui.segmented(this, Creative.HDR_SPREADS.map { "±$it EV" }, Creative.HDR_SPREADS.indexOf(store.hdrSpread)) { store.hdrSpread = Creative.HDR_SPREADS[it]; build() }, Ui.matchWrap().apply { topMargin = dp(4f) })
        c.addView(sub("Live composite: builds up · each frame"))
        c.addView(Ui.segmented(this, Creative.LC_BLENDS.map { it.second }, Creative.LC_BLEND_IDS.indexOf(store.lcBlend)) { store.lcBlend = Creative.LC_BLEND_IDS[it]; build() }, Ui.matchWrap())
        c.addView(Ui.segmented(this, Creative.LC_SHUTTERS.map { Creative.shutterLabel(it) }, Creative.LC_SHUTTERS.indexOf(store.lcShutter)) { store.lcShutter = Creative.LC_SHUTTERS[it]; build() }, Ui.matchWrap().apply { topMargin = dp(4f) })
        c.addView(sub("Focus stack: steps (the range is set on the ruler in the shoot screen)"))
        c.addView(Ui.segmented(this, Creative.FS_STEPS.map { "$it" }, Creative.FS_STEPS.indexOf(store.fsSteps)) { store.fsSteps = Creative.FS_STEPS[it]; build() }, Ui.matchWrap())
        c.addView(sub("Graduated ND: strength · softness"))
        c.addView(Ui.segmented(this, Gnd.STOPS.map { "−${it.toInt()} EV" }, Gnd.STOPS.indexOf(store.gnd.stops)) { store.gnd = store.gnd.copy(stops = Gnd.STOPS[it]); build() }, Ui.matchWrap())
        c.addView(Ui.segmented(this, Gnd.SOFTS.map { it.second }, Gnd.SOFTS.indexOfFirst { it.first.toFloat() == store.gnd.soft }) { store.gnd = store.gnd.copy(soft = Gnd.SOFTS[it].first.toFloat()); build() }, Ui.matchWrap().apply { topMargin = dp(4f) })
        for (d in listOf(store.bloom, store.mist)) {
            fun put(nd: Diffuse) { if (nd.mist) store.mist = nd else store.bloom = nd }
            c.addView(sub(if (d.mist) "Mist filter: spread · strength" else "Bloom filter: size · strength"))
            c.addView(Ui.segmented(this, if (d.mist) Diffuse.MIST_SIZES else Diffuse.BLOOM_SIZES, d.size) { put(d.copy(size = it)); build() }, Ui.matchWrap())
            c.addView(Ui.slider(this, "Strength", 0, 100, Math.round(d.strength * 100), if (d.mist) 35 else 40, fmt = { "$it %" }, step = 5) { v -> put((if (d.mist) store.mist else store.bloom).copy(strength = v / 100f)) }, Ui.matchWrap())
        }
        c.addView(sub("Infrared filter: film · strength"))
        c.addView(Ui.segmented(this, FilmResponse.FILTER_KINDS.map { it.second }, FilmResponse.FILTER_KINDS.indexOfFirst { it.first == store.irKind }) { store.irKind = FilmResponse.FILTER_KINDS[it].first; build() }, Ui.matchWrap())
        c.addView(Ui.slider(this, "Strength", 0, 100, store.irStrength, 100, fmt = { "$it %" }, step = 5) { v -> store.irStrength = v }, Ui.matchWrap())
        c.addView(Ui.label(this, Creative.steadyNote(store.creative), 11f, Ui.MUTED).apply { setPadding(0, dp(6f), 0, 0) })
    }

    /** Night mode (1.1): choose it under Drive on the shoot screen; these are its settings. */
    private fun nightCard(raw: Boolean) {
        val c = card("night", "Night mode", "Choose Night under Drive on the shoot screen. One press takes several frames at the same exposure; they are aligned and merged into one cleaner photo. Anything that moved between frames is taken from the first frame only, so it stays sharp instead of ghosting.")
        c.addView(sub("Frames per photo"))
        c.addView(Ui.segmented(this, Store.NIGHT_FRAMES.map { "$it" }, Store.NIGHT_FRAMES.indexOf(store.nightFrames)) { store.nightFrames = Store.NIGHT_FRAMES[it]; build() }, Ui.matchWrap())
        c.addView(sub("In the gallery"))
        c.addView(Ui.segmented(this, listOf("Film JPEG", "Phone's JPEG"), if (store.nightGallery == "phone") 1 else 0) {
            store.nightGallery = if (it == 1) "phone" else "film"; build()
        }, Ui.matchWrap())
        c.addView(switchRow("Keep the single frames" + if (raw) " (DNG)" else " (JPEG)", store.nightKeepFrames) { store.nightKeepFrames = it; build() })
        val galleryJpeg = if (store.nightGallery == "phone") "the phone's JPEG (first frame)" else "the merged film JPEG"
        val other = if (store.nightGallery == "phone") "the film JPEG" else if (prefs.getBoolean("keepOriginal", false)) "the phone's JPEG" else null
        c.addView(TextView(this).apply {
            text = "Gallery: only $galleryJpeg → Pictures/Safelight\n" +
                "Frames${other?.let { " + $it" } ?: ""} → Documents/Safelight/Night/SPK_…/" +
                (if (raw && prefs.getBoolean("keepDng", true)) "\nMerged DNG + .xmp → Documents/Safelight" else "")
            textSize = 12f; typeface = Ui.mono; setTextColor(Ui.MUTED); setLineSpacing(0f, 1.2f)
        })
        c.addView(note("The frames folder has a .nomedia file, so galleries leave it alone; darktable, Lightroom or Sequator can stack the DNGs later. Keep the phone steady, or lean it on something, for the cleanest result."))
    }

    private fun calSet(key: String) = CalibrationSet(CalibrationSet.dirFor(filesDir, key))

    /**
     * 1.5.24 (Tom: the training read like a terminal, and what's missing vs there wasn't clear): one card per camera,
     * a status pill, then each goal as a row: tick or empty circle, name, a picture of what is covered (filled) and
     * what is missing (outlined), and in words what to shoot next.
     */
    /** 1.5.173: what the back flash and the front screen flash have taught the app about their colour; Learn again. */
    private fun flashCard(): View {
        val box = Ui.vstack(this, 6f).apply {
            background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f)); setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
        }
        val back = CameraController.learnedInfo(this, front = false, prefix = "")
        val screen = CameraController.learnedInfo(this, front = true, prefix = "s")
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(TextView(this).apply { text = "Flash"; textSize = 14f; typeface = Fonts.sansSemi; setTextColor(Ui.PAPER) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val any = back != null || screen != null
        head.addView(TextView(this).apply { text = if (any) "Learned ✓" else "Not yet"; textSize = 12f; setTextColor(if (any) Ui.ACCENT_TEXT else Ui.SOFT) })
        box.addView(head)
        fun row(name: String, info: CameraController.Companion.LearnedInfo?) {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            r.addView(TextView(this).apply { text = name; textSize = 12f; setTextColor(Ui.SOFT) }, LinearLayout.LayoutParams(dp(110f), ViewGroup.LayoutParams.WRAP_CONTENT))
            val col = Ui.vstack(this, 0f)
            val k = info?.let { FlashWb.roundK(it.kelvin) } ?: 0
            col.addView(TextView(this).apply { text = if (info == null) "Not learned yet" else if (k > 0) "About $k K" else "Learned"; textSize = 12f; setTextColor(if (info == null) Ui.MUTED else Ui.PAPER) })
            info?.let { FlashWb.tintWords(it.gm) }?.let { col.addView(Ui.label(this, it, 11f, Ui.SOFT)) }
            if (info != null) col.addView(Ui.label(this, if (info.count == 1) "From 1 photo" else "From ${info.count} photos", 11f, Ui.MUTED))
            r.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            box.addView(r)
        }
        row("Back flash", back)
        row("Front screen", screen)
        box.addView(note("The back flash learns its colour from its pre-flash and from RAW photos lit mostly by it; the screen flash from RAW selfies in a dark room. Until then daylight is used."))
        box.addView(flow(listOf(Ui.chip(this, "Learn again", false, 34f) {
            TrAlert(this).setTitle("Learn the flash colours again?")
                .setMessage("Forgets what the back flash and the screen flash have learned. Daylight is used until the next flash photos.")
                .setPositiveButton("Learn again") { _, _ -> CameraController.forgetLearned(this); toast("Flash colours forgotten"); build() }
                .setNegativeButton("Cancel", null).show()
        }), contentW - dp(48f)))
        return box
    }

    private fun trainingCard(key: String, title: String): View {
        val box = Ui.vstack(this, 6f).apply {
            background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f)); setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
        }
        val all = calSet(key).list()
        val st = CalibrationSet.Status.parse(prefs.getString(key + "_status", null))
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(TextView(this).apply { text = title; textSize = 14f; typeface = Fonts.sansSemi; setTextColor(Ui.PAPER) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val done = st?.trained == true
        head.addView(TextView(this).apply {
            text = when { all.isEmpty() -> "No photos yet"; st == null -> "Checking…"; done -> "Done ✓"; else -> "Learning" }
            textSize = 12f; setTextColor(if (done) Ui.ACCENT_TEXT else Ui.SOFT) // plain status text, not a button
        })
        box.addView(head)
        if (st == null || all.isEmpty()) {
            box.addView(note(if (all.isEmpty()) "Take a few RAW photos with this camera." else "Open again in a moment."))
            return box
        }
        // 1.5.53 (Tom: the big dots and swatches looked like settings): each goal is one thin status strip,
        // segments touching, a small tick at the end; the hint only shows while the goal isn't met.
        fun goal(ok: Boolean, name: String, picture: View?, hint: String) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(TextView(this).apply { text = name; textSize = 12f; setTextColor(Ui.SOFT) }, LinearLayout.LayoutParams(dp(62f), ViewGroup.LayoutParams.WRAP_CONTENT))
            if (picture != null) row.addView(picture, LinearLayout.LayoutParams(0, dp(8f), 1f)) else row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            row.addView(TextView(this).apply { text = if (ok) "✓" else "·"; textSize = 12f; gravity = Gravity.END; setTextColor(if (ok) Ui.ACCENT_TEXT else Ui.MUTED) },
                LinearLayout.LayoutParams(dp(20f), ViewGroup.LayoutParams.WRAP_CONTENT))
            row.isClickable = false; row.isFocusable = false
            box.addView(row)
            if (!ok) box.addView(Ui.label(this, hint, 11f, Ui.SOFT).apply { setPadding(dp(62f), 0, 0, dp(2f)) })
        }
        // One thin strip of touching segments: covered = its colour, missing = a dim gap.
        fun swatches(colors: List<Int>, have: (Int) -> Boolean, @Suppress("UNUSED_PARAMETER") round: Boolean) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = Ui.rounded(Ui.LINE, dp(4f).toFloat()); clipToOutline = true
            for ((i, c) in colors.withIndex()) addView(View(this@SettingsActivity).apply { if (have(i)) setBackgroundColor(c) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { if (i < colors.lastIndex) rightMargin = dp(1f) })
        }
        val need = CalibrationSet.MIN_TRAINED
        goal(st.photosOk, "Photos", swatches(List(need) { Ui.ACCENT }, { it < st.photos }, true),
            if (st.photosOk) "${st.photos} photos in use" else "${st.photos} of $need: take ${need - st.photos} more")
        val greys = List(CalibrationSet.TONE_BANDS) { val v = ((it + 0.5f) / CalibrationSet.TONE_BANDS * 255).toInt(); (0xFF shl 24) or (v shl 16) or (v shl 8) or v }
        val toneNames = listOf("deep shadows", "shadows", "dark tones", "lower mid-tones", "upper mid-tones", "light tones", "highlights", "bright whites")
        val missingTones = toneNames.filterIndexed { i, _ -> st.toneMask and (1 shl i) == 0 }
        goal(st.tonesOk, "Tones", swatches(greys, { st.toneMask and (1 shl it) != 0 }, false),
            if (missingTones.isEmpty()) "black to white covered" else "missing: ${missingTones.joinToString(", ")}" + if (st.tonesOk) " (enough already)" else "")
        val hues = listOf(0xFFD9483B.toInt(), 0xFFE2C23A.toInt(), 0xFF4FA650.toInt(), 0xFF3FB6C0.toInt(), 0xFF3F6FD9.toInt(), 0xFFC248B8.toInt())
        val miss = st.missingColours
        goal(st.coloursOk, "Colours", swatches(hues, { st.colourMask and (1 shl it) != 0 }, true),
            if (miss.isEmpty()) "all colour families seen" else "missing: ${miss.joinToString(", ")}" +
                if (st.coloursOk) " (enough already)" else ": shoot something ${miss.joinToString(" or ")}")
        val bar = if (st.change.isNaN()) null else android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progress = (100 * (1f - (st.change / (CalibrationSet.SETTLED * 6f)).coerceIn(0f, 1f))).toInt()
            progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT); progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Ui.LINE)
        }
        goal(st.steadyOk, "Steady", bar, when {
            st.change.isNaN() -> "checked once there are $need photos"
            st.steadyOk -> "new photos no longer change it"
            else -> "new photos still change it by ${Math.round(st.change)} of 255 levels; done below ${CalibrationSet.SETTLED.toInt()}. More varied photos settle it."
        })
        if (st.lightKnown > 0) box.addView(Ui.label(this, "Light seen: " + listOfNotNull("lamps".takeIf { st.lamp }, "daylight".takeIf { st.day }).joinToString(" and ").ifEmpty { "–" } +
            (if (st.lamp && st.day) "" else ". Optional: also try " + listOfNotNull("lamp light".takeIf { !st.lamp }, "daylight".takeIf { !st.day }).joinToString(" and ")), 11f, Ui.MUTED))
        if (st.autoOff > 0) box.addView(Ui.label(this, "${st.autoOff} unusual photo${if (st.autoOff == 1) "" else "s"} set aside", 11f, Ui.MUTED))
        return box
    }

    /** 1.5.24 (Tom): Lab scan and Print side by side on the latest reference photo (or a test chart), Portra 400. */
    /**
     * 1.5.53 (Tom: scan vs print looked the same): one drawn scene split down the middle (Lab scan left, Print right)
     * and, under it, the same grey steps through each finish stacked so the white and black ends sit side by side.
     */
    private fun finishDemo(scan: Boolean): View {
        val col = Ui.vstack(this, 6f)
        val split = FinishSplit(this, scan)
        col.addView(split, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(150f)))
        val ramps = FinishRamps(this, scan)
        col.addView(ramps, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(84f)))
        lifecycleScope.launch {
            val was = Luts.finish
            suspend fun run(fin: String, b: android.graphics.Bitmap) = try {
                Luts.finish = fin
                Luts.render(this@SettingsActivity, b, Recipe(base = "portra400"), 0f, Calibration.identity(), b.width)
                    .let { android.graphics.Bitmap.createBitmap(it, b.width, b.height, android.graphics.Bitmap.Config.ARGB_8888) }
            } catch (e: Exception) { null } finally { Luts.finish = was }
            val out = withContext(kotlinx.coroutines.Dispatchers.Default) {
                val src = Illustration.scene(480, 300); val ramp = Illustration.ramp(240, 8, 10)
                listOf(run(Luts.FINISH_SCAN, src), run(Luts.FINISH_PRINT, src), run(Luts.FINISH_SCAN, ramp), run(Luts.FINISH_PRINT, ramp))
            }
            split.scanBmp = out[0]; split.printBmp = out[1]; split.invalidate()
            ramps.scanBmp = out[2]; ramps.printBmp = out[3]; ramps.invalidate()
        }
        return col
    }

    /** Left half Lab scan, right half Print, a thin divider and a label on each side. */
    private class FinishSplit(c: android.content.Context, val scan: Boolean) : View(c) {
        var scanBmp: android.graphics.Bitmap? = null; var printBmp: android.graphics.Bitmap? = null
        private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG)
        private val tp = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { textSize = Ui.dp(c, 11f).toFloat() }
        private val clip = android.graphics.Path()
        override fun onDraw(cv: android.graphics.Canvas) {
            val r = android.graphics.RectF(0f, 0f, width.toFloat(), height.toFloat()); val rad = Ui.dp(context, 8f).toFloat()
            clip.reset(); clip.addRoundRect(r, rad, rad, android.graphics.Path.Direction.CW)
            cv.save(); cv.clipPath(clip)
            p.color = Ui.CHIP; cv.drawRect(r, p)
            val mid = width / 2f
            for ((b, left) in listOf(scanBmp to true, printBmp to false)) {
                b ?: continue
                cv.save(); cv.clipRect(if (left) 0f else mid, 0f, if (left) mid else width.toFloat(), height.toFloat())
                val s = maxOf(width / b.width.toFloat(), height / b.height.toFloat())
                val dw = b.width * s; val dh = b.height * s
                cv.drawBitmap(b, null, android.graphics.RectF((width - dw) / 2, (height - dh) / 2, (width + dw) / 2, (height + dh) / 2), p)
                cv.restore()
            }
            p.color = Ui.PAPER; cv.drawRect(mid - Ui.dp(context, 1f), 0f, mid + Ui.dp(context, 1f), height.toFloat(), p)
            for ((label, left) in listOf("Lab scan" to true, "Print" to false)) {
                val on = left == scan
                val t = Tr.t(label); val tw = tp.measureText(t); val pad = Ui.dp(context, 6f).toFloat()
                val x = if (left) pad else width - pad - tw - 2 * pad
                val box = android.graphics.RectF(x, pad, x + tw + 2 * pad, pad + tp.textSize + 1.4f * pad)
                p.color = if (on) Ui.SEL_FILL else 0xB0000000.toInt(); cv.drawRoundRect(box, pad, pad, p)
                if (on) { p.style = android.graphics.Paint.Style.STROKE; p.strokeWidth = Ui.dp(context, 1.5f).toFloat(); p.color = Ui.ACCENT; cv.drawRoundRect(box, pad, pad, p); p.style = android.graphics.Paint.Style.FILL }
                tp.color = Ui.PAPER; cv.drawText(t, x + pad, box.bottom - 0.85f * pad, tp)
            }
            cv.restore()
        }
    }

    /** The same eight grey steps through each finish, one above the other, with the black and white ends called out. */
    private class FinishRamps(c: android.content.Context, val scan: Boolean) : View(c) {
        var scanBmp: android.graphics.Bitmap? = null; var printBmp: android.graphics.Bitmap? = null
        private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val tp = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { textSize = Ui.dp(c, 10.5f).toFloat() }
        override fun onDraw(cv: android.graphics.Canvas) {
            val labelW = Ui.dp(context, 62f).toFloat(); val gap = Ui.dp(context, 4f).toFloat()
            val capH = Ui.dp(context, 14f).toFloat()
            val rowH = (height - capH - gap) / 2f
            for ((i, row) in listOf(Triple("Lab scan", scanBmp, true), Triple("Print", printBmp, false)).withIndex()) {
                val (label, b, isScan) = row
                val top = i * (rowH + gap)
                tp.color = if (isScan == scan) Ui.PAPER else Ui.SOFT
                cv.drawText(Tr.t(label), 0f, top + rowH / 2 + tp.textSize / 3, tp)
                b ?: continue
                val steps = 8; val w = (width - labelW) / steps
                for (k in 0 until steps) {
                    p.color = b.getPixel(((k + 0.5f) * b.width / steps).toInt().coerceIn(0, b.width - 1), b.height / 2)
                    cv.drawRect(labelW + k * w, top, labelW + (k + 1) * w - 1f, top + rowH, p)
                }
                if (isScan == scan) {
                    p.style = android.graphics.Paint.Style.STROKE; p.strokeWidth = Ui.dp(context, 1.5f).toFloat(); p.color = Ui.ACCENT
                    cv.drawRect(labelW, top, width.toFloat() - 1f, top + rowH, p); p.style = android.graphics.Paint.Style.FILL
                }
            }
            tp.color = Ui.MUTED
            val y = height - 2f
            cv.drawText(Tr.t("← blacks"), labelW, y, tp)
            val wt = Tr.t("whites →"); cv.drawText(wt, width - tp.measureText(wt), y, tp)
        }
    }

    /** Grey ramp over colour patches, when there's no reference photo yet. */
    private fun testChart(): android.graphics.Bitmap {
        val w = 360; val h = 240
        val b = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val cols = intArrayOf(0xFFB5523B.toInt(), 0xFFD9B14A.toInt(), 0xFF5E8F4E.toInt(), 0xFF4E86A8.toInt(), 0xFF8C5BA0.toInt(), 0xFFE0B9A0.toInt())
        for (y in 0 until h) for (x in 0 until w) b.setPixel(x, y, if (y < h / 2) { val v = x * 255 / (w - 1); (0xFF shl 24) or (v shl 16) or (v shl 8) or v } else cols[x * cols.size / w])
        return b
    }

    /** 1.5.24: Uncorrected · Camera's map · Brightness only, drawn as three small frames of an even grey wall. */
    private class LensDemo(c: android.content.Context, val luma: Boolean) : View(c) {
        private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val tp = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { textSize = Ui.dp(c, 10f).toFloat(); textAlign = android.graphics.Paint.Align.CENTER }
        override fun onDraw(cv: android.graphics.Canvas) {
            val labels = listOf("Uncorrected", "Camera's map", "Brightness only")
            val gap = Ui.dp(context, 8f); val fw = (width - 2 * gap) / 3f; val fh = height - Ui.dp(context, 16f).toFloat()
            for (k in 0..2) {
                val x0 = k * (fw + gap); val r = android.graphics.RectF(x0, 0f, x0 + fw, fh)
                // Centre grey; corners: darker (uncorrected), even (both corrections); tint stays only uncorrected/brightness-only.
                val dark = if (k == 0) 0.55f else 1f
                val tint = if (k == 1) 0f else 1f
                val centre = 0xFF8A8A8A.toInt()
                val edge = android.graphics.Color.rgb((138 * dark - 6 * tint).toInt(), (138 * dark + 8 * tint).toInt(), (138 * dark + 4 * tint).toInt())
                p.shader = android.graphics.RadialGradient(r.centerX(), r.centerY(), maxOf(fw, fh) * 0.62f, intArrayOf(centre, centre, edge), floatArrayOf(0f, 0.45f, 1f), android.graphics.Shader.TileMode.CLAMP)
                cv.drawRoundRect(r, 8f, 8f, p)
                val on = (k == 1 && !luma) || (k == 2 && luma)
                p.shader = null; p.style = android.graphics.Paint.Style.STROKE; p.strokeWidth = Ui.dp(context, if (on) 2f else 1f).toFloat(); p.color = if (on) Ui.ACCENT else Ui.LINE
                cv.drawRoundRect(r, 8f, 8f, p); p.style = android.graphics.Paint.Style.FILL
                tp.color = if (on) Ui.PAPER else Ui.SOFT
                cv.drawText(Tr.t(labels[k]), r.centerX(), height - 2f, tp)
            }
        }
    }

    /** 1.5.24: a zip of both cameras' training sets in Documents/Safelight/Debug, to send for a closer look. */
    private fun saveTrainingData() {
        lifecycleScope.launch {
            val name = "SFL_training_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".zip"
            val ok = withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                        put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                        put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Documents/Safelight/Debug")
                        put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val u = contentResolver.insert(android.provider.MediaStore.Files.getContentUri("external"), values)!!
                    contentResolver.openOutputStream(u)!!.use { out ->
                        java.util.zip.ZipOutputStream(out).use { z ->
                            for (k in CAL_KEYS) {
                                calSet(k).export(z, "$k/")
                                z.putNextEntry(java.util.zip.ZipEntry("$k.txt"))
                                z.write(("calibration=" + prefs.getString(k, "") + "\nstatus=" + prefs.getString(k + "_status", "") + "\n").toByteArray()); z.closeEntry()
                            }
                        }
                    }
                    contentResolver.update(u, android.content.ContentValues().apply { put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                    true
                } catch (e: Exception) { false }
            }
            toast(if (ok) "Saved Documents/Safelight/Debug/$name" else "Couldn't save the training data")
        }
    }

    /** Refit both cameras from their enabled photos (background), then rebuild. */
    private fun retrain(done: String) {
        lifecycleScope.launch {
            withContext(kotlinx.coroutines.Dispatchers.Default) {
                for (k in CAL_KEYS) {
                    val set = calSet(k)
                    if (set.list().isEmpty()) prefs.edit().remove(k).remove(k + "_status").apply()
                    else set.train().let { (cal, st) -> prefs.edit().putString(k, cal.serialize()).putString(k + "_status", st.serialize()).apply() }
                }
            }
            toast(done); build()
        }
    }

    /** The training photos, newest first: a switch to use each one, ✕ to remove it. Changes re-train on Done. */
    private fun trainingPhotos() {
        val list = Ui.vstack(this, 8f).apply { setPadding(dp(20f), dp(8f), dp(20f), dp(8f)) }
        var changed = false
        for ((ki, key) in CAL_KEYS.withIndex()) {
            val set = calSet(key)
            val entries = set.list()
            if (entries.isEmpty()) continue
            list.addView(sub(if (ki == 0) "Back camera" else "Front camera"))
            for (e in entries) {
                val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
                row.addView(ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    set.thumbOf(e.name).takeIf { it.exists() }?.let { setImageBitmap(android.graphics.BitmapFactory.decodeFile(it.path)) }
                }, LinearLayout.LayoutParams(dp(48f), dp(64f)).apply { rightMargin = dp(10f) })
                val date = java.text.SimpleDateFormat("d MMM, HH:mm", java.util.Locale.getDefault()).format(java.util.Date(e.taken))
                val info = "$date\nISO ${e.iso}" + (if (e.ev.isNaN()) "" else " · EV ${"%.1f".format(e.ev)}") + (if (e.err.isNaN()) "" else " · off by ${Math.round(e.err)} levels") + (if (e.auto && !e.enabled) "\nswitched off: unusual" else "")
                row.addView(TextView(this).apply { text = info; textSize = 12f; setTextColor(Ui.PAPER) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(Switch(this).apply {
                    isChecked = e.enabled
                    setOnCheckedChangeListener { _, v -> set.setEnabled(e.name, v); changed = true }
                })
                row.addView(Ui.label(this, "✕", 18f, Ui.MUTED).apply {
                    setPadding(dp(14f), dp(8f), dp(6f), dp(8f))
                    contentDescription = "Remove"
                    setOnClickListener { set.remove(e.name); changed = true; (row.parent as? ViewGroup)?.removeView(row) }
                })
                list.addView(row)
            }
        }
        if (list.childCount == 0) list.addView(note("No training photos yet. Take a photo with Develop from RAW on, and it appears here."))
        TrAlert(this).setTitle("Training photos")
            .setView(ScrollView(this).apply { addView(list) })
            .setPositiveButton("Done") { _, _ -> if (changed) retrain("Preview re-trained") else build() }
            .show()
    }

    // ---------- More ----------

    private fun more() {
        tutorial()
        appearance()
        battery()
        updates()
        val c = card("about", "Safelight ${MainActivity.VERSION}")
        c.addView(flow(listOf(Ui.chip(this, "Camera info", false) { startActivity(Intent(this, CapabilitiesActivity::class.java)) }), contentW - dp(24f)))
        c.addView(note("Film simulation: spektrafilm by Andrea Volpato. 12 films from data by Fotufilm (MUAStudio Inc.) and Negs (Noah Haasis). LUTs licensed CC BY-SA 4.0.\nType: IBM Plex Sans and Plex Mono, SIL Open Font License. Camera themes use Google Fonts faces under the SIL Open Font License."))
    }

    // 1.5.204 (Tom: "these should live there as well"): in Photo › Development and in Battery saving, the same two settings.
    private fun developLaterRow() = switchRow("Develop later", store.developLater) { store.developLater = it }
    private fun viewfinderPicker() = Ui.segmented(this, listOf("Lightweight", "RAW sensor"), if (prefs.getString("viewfinder", "phone") == "raw") 1 else 0) {
        prefs.edit().putString("viewfinder", if (it == 1) "raw" else "phone").apply(); build()
    }

    private var pcTest: Pair<Boolean, String>? = null
    private var pcBusy = false

    /** 1.5.214 (Tom): photos developed on a computer, over a folder on the NAS ([ComputerLink]). */
    private fun computer() {
        val c = card("computer", "Develop on a computer", "Safelight for computers develops your photos and sends them back. Both share a folder on your NAS. Night, HDR and other merges, and Standard camera photos, are always finished on the phone.")
        val on = ComputerLink.on(this)
        c.addView(Ui.segmented(this, listOf("This phone", "Computer"), if (on) 1 else 0) { ComputerLink.setOn(this, it == 1); ComputerLink.start(this); build() }, Ui.matchWrap())
        val away = ComputerLink.waiting(this).size
        if (on) {
            fun changed() { pcTest = null }
            c.addView(sub("NAS address"))
            c.addView(updField(ComputerLink.address(this), "For example 192.168.1.20", false) { ComputerLink.setAddress(this, it); changed() }.apply { tag = "pcAddress" })
            c.addView(sub("Shared folder"))
            c.addView(updField(ComputerLink.folder(this), "For example photos/Safelight", false) { ComputerLink.setFolder(this, it); changed() }.apply { tag = "pcFolder" })
            c.addView(sub("Name on the NAS"))
            c.addView(updField(ComputerLink.user(this), "Empty for guests", false) { ComputerLink.setUser(this, it); changed() })
            c.addView(sub("Password"))
            // Never shown again once stored: an empty field keeps it.
            c.addView(updField("", if (ComputerLink.hasPassword(this)) "Stored" else "Only for that name", true) {
                if (it.isNotEmpty()) { changed(); if (!ComputerLink.setPassword(this, it)) toast("This phone can't store the password safely") } })
            c.addView(flow(listOf(Ui.chip(this, if (pcBusy) "Connecting" else "Test the connection", false) { if (!pcBusy) testComputer() }), contentW - dp(24f)))
            pcTest?.let { (ok, text) -> c.addView(Ui.label(this, text, 13f, if (ok) Ui.PAPER else Ui.ACCENT).apply { tag = "pcTest" }) }
            c.addView(switchRow("Send only while charging", ComputerLink.charging(this)) { ComputerLink.setCharging(this, it) })
            c.addView(switchRow("Keep photos and DNGs on the NAS", ComputerLink.keep(this)) { ComputerLink.setKeep(this, it) })
            c.addView(note("Photos are sent over Wi-Fi only. Until the finished photo is back, the gallery shows its quick picture and the phone keeps the original."))
        }
        if (away > 0) {
            c.addView(Ui.label(this, Tr.t(if (away == 1) "1 photo waits for a computer" else "$away photos wait for a computer"), 13f, Ui.PAPER).apply { tag = "pcAway" })
            ComputerLink.lastError?.let { c.addView(note(it)) }
            c.addView(flow(listOf(Ui.chip(this, "Develop here", false) { ComputerLink.takeBack(this); build() }), contentW - dp(24f)))
        }
        if (ComputerLink.lastFailure != null) c.addView(note("The computer couldn't develop a photo, so the phone did."))
    }

    private fun testComputer() {
        currentFocus?.clearFocus(); hideKeyboard()
        if (ComputerLink.place(this) == null) { pcTest = false to Tr.t("Fill in the address and the shared folder first"); build(); return }
        pcBusy = true; pcTest = null; build()
        lifecycleScope.launch {
            val r = withContext(kotlinx.coroutines.Dispatchers.IO) { ComputerLink.test(applicationContext) }
            pcBusy = false; pcTest = r
            if (r.first) ComputerLink.start(this@SettingsActivity)
            build()
        }
    }

    /** 1.5.203 (Tom): measures against battery use, all off (or as before) until chosen. The figures are Tom's battery test. */
    private fun battery() {
        val c = card("battery", "Battery saving", "None of these change how your photos and videos look. Safelight already slows the live picture when nobody touches or moves the phone.")
        c.addView(switchRow("Slower live picture when very hot", store.slowWhenHot) { store.slowWhenHot = it })
        c.addView(note("15 instead of 30 frames a second while the phone reports severe heat, in photo mode. Framing looks choppier, the phone uses about a third less and cools down sooner."))
        c.addView(switchRow("Live picture without noise cleaning", store.viewNoNr) { store.viewNoNr = it })
        c.addView(note("Saves about a tenth. The live picture looks noisier in low light."))
        c.addView(sub("Pause the camera when unused for"))
        c.addView(Ui.segmented(this, listOf("30 s", "1 min", "2 min", "5 min"), Store.RESTS.indexOf(store.restAfter)) { store.restAfter = Store.RESTS[it]; build() }, Ui.matchWrap())
        c.addView(note("A tap starts it again."))
        c.addView(developLaterRow())
        c.addView(note("New photos wait until you tap Develop now under the picture on the shoot screen, so developing doesn't use battery while you shoot."))
        c.addView(sub("Viewfinder"))
        c.addView(viewfinderPicker(), Ui.matchWrap())
        c.addView(note("Lightweight uses less battery and stays close to your developed photo; RAW sensor is the closest. Develop later and Viewfinder are also in Photo › Development."))
    }

    // ---- 1.5.133 (Tom): updates from GitHub releases, no manual APK download. ----
    private var updStatus: String? = null
    private var updBusy = false
    private var updProgress = -1f

    private fun updates() {
        val pending = Updater.pending(this)
        val c = card("updates", if (pending != null) Tr.t("Updates · ${pending.version}") else "Updates",
            "Safelight looks for new builds in the releases of a GitHub repository, downloads the newest and asks Android to install it over this one. Looks and settings stay.")
        val installed = Updater.installedVersion(this)
        val line = when {
            updBusy && updProgress >= 0f -> Tr.t("Downloading version ${pending?.version ?: ""}")
            updBusy -> Tr.t("Checking GitHub…")
            updStatus != null -> updStatus!!
            pending != null && Updater.readyFile(this, pending) != null -> Tr.t("Version ${pending.version} is downloaded and ready to install.")
            pending != null -> Tr.t("Version ${pending.version} is available.")
            Updater.lastCheck(this) > 0 -> Tr.t("Up to date ($installed)")
            else -> Tr.t("Installed: $installed")
        }
        c.addView(Ui.label(this, line, 13f, if (pending != null) Ui.PAPER else Ui.SOFT).apply { tag = "updStatus" })
        Updater.lastInstallMessage?.let { c.addView(note(it)) }
        val chips = ArrayList<View>()
        // 1.5.159 (Tom): Download → Downloading n % (not tappable) → Install, only once the file is here and checked.
        if (pending != null) chips += when {
            updBusy && updProgress >= 0f -> Ui.chip(this, Tr.t("Downloading ${(updProgress * 100).toInt()} %"), false) {}.apply { tag = "updChip"; isEnabled = false; alpha = 0.7f }
            Updater.readyFile(this, pending) != null -> Ui.chip(this, Tr.t("Install ${pending.version}"), true) { if (!updBusy) installUpdate(pending) }
            else -> Ui.chip(this, Tr.t("Download ${pending.version}"), true) { if (!updBusy) downloadUpdate(pending) }
        }
        chips += Ui.chip(this, "Check now", false) { if (!updBusy) checkUpdates(manual = true) }
        c.addView(flow(chips, contentW - dp(24f)))
        if (pending != null) Updater.whatsNew(pending.notes, 8).takeIf { it.isNotEmpty() }?.let { pts ->
            c.addView(sub("What's new"))
            for (p in pts) c.addView(note("• $p"))
        }
        c.addView(switchRow("Check by itself", Updater.autoCheck(this)) { Updater.setAutoCheck(this, it) })
        // 1.5.140 (Tom): say how often it looks, and when it last did.
        val last = Updater.lastCheck(this).takeIf { it > 0 }?.let { java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(it)) }
        c.addView(note("About once an hour, also while Safelight is closed; Check now looks straight away. If a notification still doesn't come, let Safelight run in the background in Android's battery settings."))
        // 1.5.143 (Tom): a notification for each new version, with what's new; tapping it starts the update.
        val notesOn = Updater.notifyNew(this) && !Updater.needsNotificationPermission(this)
        c.addView(switchRow("Notify me about new versions", notesOn) { on ->
            Updater.setNotifyNew(this, on)
            if (on && Updater.needsNotificationPermission(this)) requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7102)
        })
        last?.let { c.addView(note("Last checked at $it")) }
        // 1.5.138 (Tom: no prompt while away, no reopening): Android only lets these come up by themselves with this permission.
        c.addView(switchRow("Prompt and reopen by themselves", Updater.mayOpenFromBackground(this)) { startActivity(Updater.overlayIntent(this)) })
        c.addView(note("Android lets Safelight bring up the install prompt while you're in another app, and reopen the camera after an update, only with \"Display over other apps\". Without it, a notification does both: tap it."))
        c.addView(sub("Repository"))
        c.addView(updField(Updater.repo(this), "owner/name", false) { Updater.setRepo(this, it); updStatus = null })
        c.addView(sub("Access token"))
        c.addView(updField(Updater.token(this).orEmpty(), "Only for a private repository", true) { Updater.setToken(this, it); updStatus = null })
        c.addView(note("For a private repository: on github.com, Settings › Developer settings › Fine-grained tokens, give it this repository only, with Contents: Read-only, and paste it here. It stays on this phone."))
    }

    private fun updField(value: String, hint: String, secret: Boolean, save: (String) -> Unit) = EditText(this).apply {
        setSingleLine(); setText(value); this.hint = Tr.t(hint); textSize = 14f
        setTextColor(Ui.PAPER); setHintTextColor(Ui.MUTED)
        if (secret) inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        typeface = Fonts.sans
        background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f)); setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
        imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        setOnFocusChangeListener { _, has -> if (!has) save(text.toString()) }
        setOnEditorActionListener { v, _, _ -> save(text.toString()); hideKeyboard(); v.clearFocus(); true }
    }

    private fun refreshUpdates() { if (section == "more") build() }

    private fun checkUpdates(manual: Boolean) {
        updBusy = true; updProgress = -1f; updStatus = null
        if (manual) refreshUpdates()
        lifecycleScope.launch {
            val r = withContext(kotlinx.coroutines.Dispatchers.IO) { Updater.check(this@SettingsActivity) }
            updBusy = false
            updStatus = when (r) {
                is Updater.Check.Available -> null
                is Updater.Check.UpToDate -> Tr.t("Up to date (${Updater.installedVersion(this@SettingsActivity)})")
                is Updater.Check.Failed -> if (manual) Tr.t(r.message) else null
            }
            // 1.5.177: a version found here is announced too, unless the Updates card is in front of you.
            if (r is Updater.Check.Available) { if (section == "more") Updater.markNotified(this@SettingsActivity, r.release.version) else Updater.notifyAvailable(this@SettingsActivity, r.release) }
            if (manual || r is Updater.Check.Available) { refreshUpdates(); if (section == "home") build() }
        }
    }

    private fun downloadUpdate(r: Updater.Release) {
        if (Updater.needsNotificationPermission(this) && !Updater.mayOpenFromBackground(this))
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7101)
        updBusy = true; updProgress = 0f; updStatus = null; Updater.lastInstallMessage = null; refreshUpdates()
        lifecycleScope.launch {
            val err = withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val f = Updater.download(this@SettingsActivity, r) { p ->
                        runOnUiThread { updProgress = p; content.findViewWithTag<TextView>("updChip")?.text = Tr.t("Downloading ${(p * 100).toInt()} %") }
                    }
                    Updater.verify(this@SettingsActivity, f)?.let { f.delete(); return@withContext it }
                    Updater.markReady(this@SettingsActivity, r.version); null
                } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
            }
            updBusy = false; updProgress = -1f
            updStatus = err?.let { Tr.t(it) }
            refreshUpdates()
        }
    }

    private fun installUpdate(r: Updater.Release) {
        if (!Updater.canInstall(this)) {
            toast("Allow Safelight to install apps, then come back and tap Install again")
            startActivity(Updater.allowInstallsIntent(this)); return
        }
        val f = Updater.readyFile(this, r) ?: run { refreshUpdates(); return }
        try { Updater.install(this, f); updStatus = Tr.t("Installing… Android may ask you to confirm.") }
        catch (e: Exception) { updStatus = Tr.t(e.message ?: e.javaClass.simpleName) }
        refreshUpdates()
    }

    /** Appearance (1.0): mode + one dark and one light theme. The shoot screen always stays dark. */
    /** 1.5.128 (Tom: Appearance closed whenever a theme was picked): rebuild in the new theme with the same group open, same place. */
    private fun recreateKeep() {
        intent.putExtra(EXTRA_SECTION, section).putExtra(EXTRA_KEEP_GROUP, openGroup[section] ?: "").putExtra(EXTRA_KEEP_Y, scroll.scrollY)
        recreate()
    }

    /**
     * 1.5.161: the cameras as a two-column grid of equal tiles: the body's outline over its name (wrapped chips left
     * odd gaps, one camera per row on a phone).
     */
    private fun cameraGrid(list: List<ThemeTokens>, curFamily: String, onPick: (ThemeTokens) -> Unit): View {
        val col = Ui.vstack(this, 6f)
        list.chunked(2).forEach { pair ->
            col.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                pair.forEachIndexed { i, t ->
                    val on = t.family == curFamily
                    addView(LinearLayout(this@SettingsActivity).apply {
                        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                        background = Ui.rounded(if (on) Ui.SEL_FILL else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else Ui.LINE, dp(1f))
                        setPadding(dp(8f), dp(8f), dp(8f), dp(7f)); isSelected = on
                        contentDescription = t.name + if (on) ", " + Tr.t("selected") else ""
                        Themes.bodyIcon(t.family)?.let { ic -> addView(ImageView(this@SettingsActivity).apply {
                            setImageResource(ic); imageTintList = android.content.res.ColorStateList.valueOf(if (on) Ui.ACCENT_TEXT else Ui.SOFT)
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        }, LinearLayout.LayoutParams(dp(34f), dp(20f))) }
                        addView(TextView(this@SettingsActivity).apply {
                            text = t.name; textSize = 12.5f; setTextColor(Ui.PAPER); gravity = Gravity.CENTER
                            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                        }, Ui.matchWrap().apply { topMargin = dp(4f) })
                        setOnClickListener { onPick(t) }
                    }, LinearLayout.LayoutParams(0, dp(62f), 1f).apply { if (i == 0) marginEnd = dp(6f) })
                }
                if (pair.size == 1) addView(View(this@SettingsActivity), LinearLayout.LayoutParams(0, 1, 1f))
            }, Ui.matchWrap())
        }
        return col
    }

    private fun appearance() {
        val c = card("appearance", "Appearance", "Auto follows the phone's dark mode. The shoot screen always stays dark; it takes the theme's accent.")
        // 1.5.161 (Tom, 23 Dec): one camera picker, then Dark / Light / Auto.
        // 1.5.163 (Tom): the camera's real finishes are the modes: its black body is Dark, its chrome / titanium body Light.
        val cur = Themes.finish(prefs.getString(Themes.THEME_PREF, null)) ?: Themes.finish(Themes.selected(this).id) ?: Themes.M6_BLACK
        val shown = Themes.selected(this)
        fun choose(t: ThemeTokens) {
            // 1.5.128 (Tom): each theme brings its own accent, so picking one puts the accent back to the theme's.
            prefs.edit().putString(Themes.THEME_PREF, t.id).putString(Themes.ACCENT_PREF, "theme").apply { if (t.fonts != null) putString(Fonts.PREF, "theme") }.apply(); recreateKeep()
        }
        c.addView(sub("Camera"))
        c.addView(cameraGrid(Themes.BODIES.distinctBy { it.family }, cur.family) { t -> if (t.family != cur.family) choose(t) })
        c.addView(sub("Mode"))
        val modes = listOf("dark", "light", "system")
        val mode = prefs.getString(Themes.MODE_PREF, "dark") ?: "dark"
        c.addView(Ui.segmented(this, listOf("Dark", Tr.t("Light", "theme"), "Auto"), modes.indexOf(mode).coerceAtLeast(0)) { i ->
            prefs.edit().putString(Themes.MODE_PREF, modes[i]).apply(); recreateKeep()
        })
        // Which body each mode shows; a choice only where the camera came in more than one finish on that side (M6 black chrome / black paint).
        val fam = Themes.BODIES.filter { it.family == cur.family }
        for (dark in listOf(true, false)) {
            val sideList = fam.filter { it.dark == dark }
            if (sideList.size > 1) {
                c.addView(sub(if (dark) "Dark finish" else "Light finish"))
                c.addView(Ui.segmented(this, sideList.map { it.finish }, sideList.indexOf(cur).coerceAtLeast(0)) { i -> choose(sideList[i]) })
            }
        }
        val one = fam.size == 1
        c.addView(note(if (one) Tr.t("{0} came in one finish only: Dark shows it on its black covering.").replace("{0}", cur.name)
            else Tr.t("Dark: {0}. Light: {1}.").replace("{0}", Tr.t(Themes.side(cur, true).finish)).replace("{1}", Tr.t(Themes.side(cur, false).finish))))
        shown.from.takeIf { it.isNotEmpty() }?.let { c.addView(note(it)) }
        // 1.5.3: accent colour and typeface (Tom, 9 Dec).
        // 1.5.129 (Tom: leather shouldn't be the only option): the body covering, or a plain equivalent.
        Themes.selected(this).texture?.let { kind ->
            c.addView(sub("Body texture"))
            val plain = prefs.getString(Ui.TEXTURE_PREF, "on") == "plain"
            c.addView(Ui.segmented(this, listOf(if (kind == "titanium" || kind == "chrome") "Brushed" else "Leather", "Plain"), if (plain) 1 else 0) { i ->
                prefs.edit().putString(Ui.TEXTURE_PREF, if (i == 1) "plain" else "on").apply(); recreateKeep()
            })
        }
        c.addView(sub("Accent colour"))
        val accId = prefs.getString(Themes.ACCENT_PREF, "theme") ?: "theme"
        val base = Themes.selected(this)
        val swatches = Themes.ACCENTS.map { a ->
            val col = if (a.id == "theme") base.accent else if (base.dark) a.dark else a.light
            val on = a.id == accId
            android.widget.FrameLayout(this).apply {
                minimumWidth = dp(40f); minimumHeight = dp(40f)
                contentDescription = Tr.t(a.name) + if (on) ", " + Tr.t("selected") else ""
                background = Ui.rounded(if (on) Ui.SEL_FILL else Ui.CHIP, dp(20f).toFloat(), if (on) Ui.ACCENT else Ui.LINE, dp(if (on) 2f else 1f))
                addView(View(this@SettingsActivity).apply { background = Ui.rounded(col, dp(12f).toFloat()) },
                    android.widget.FrameLayout.LayoutParams(dp(24f), dp(24f), Gravity.CENTER))
                if (a.id == "theme") addView(TextView(this@SettingsActivity).apply {
                    text = "T"; textSize = 11f; typeface = Fonts.sansSemi; gravity = Gravity.CENTER; setTextColor(Themes.onColor(col))
                }, android.widget.FrameLayout.LayoutParams(dp(24f), dp(24f), Gravity.CENTER))
                setOnClickListener { prefs.edit().putString(Themes.ACCENT_PREF, a.id).apply(); toast(a.name); recreateKeep() }
                layoutParams = LinearLayout.LayoutParams(dp(40f), dp(40f)).apply { marginEnd = dp(6f); bottomMargin = dp(6f) }
            }
        }
        c.addView(flow(swatches, contentW - dp(24f)))
        c.addView(note("T keeps the camera's own colour. In Light mode presets take a deeper tone of the same colour."))
        c.addView(sub("Typeface"))
        val tfIdx = Fonts.CHOICES.indexOfFirst { it.first == (prefs.getString(Fonts.PREF, "theme") ?: "theme") }.coerceAtLeast(0)
        c.addView(flow(Fonts.CHOICES.mapIndexed { i, (id, name) ->
            Ui.chip(this, name, i == tfIdx) { prefs.edit().putString(Fonts.PREF, id).apply(); recreateKeep() }.apply {
                typeface = when (id) {
                    "system" -> android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
                    "condensed" -> android.graphics.Typeface.create("sans-serif-condensed", android.graphics.Typeface.NORMAL)
                    "serif" -> android.graphics.Typeface.create("serif", android.graphics.Typeface.NORMAL)
                    "mono" -> Fonts.mono
                    else -> androidx.core.content.res.ResourcesCompat.getFont(this@SettingsActivity, R.font.plex_sans_regular)
                }
                (layoutParams as? LinearLayout.LayoutParams)?.bottomMargin = dp(6f)
            }
        }, contentW - dp(24f)))
        c.addView(note("Numbers on the shoot screen (EV, shutter, ISO) stay in Plex Mono so they line up."))
        // 1.2.9: Automatic follows the phone.
        c.addView(sub("Language"))
        val lang = prefs.getString(Tr.PREF, "auto") ?: "auto"
        c.addView(Ui.languages(this, lang) { prefs.edit().putString(Tr.PREF, it).apply(); recreateKeep() })
        c.addView(note("Automatic follows the phone's language. Film stock, look and folder names you chose stay as they are."))
    }

    companion object {
        /** 1.5.20: preview calibration keys (back, front); the same as MainActivity.calKey. */
        val CAL_KEYS = listOf("caln8_back", "caln8_front")
        /** The group a tab opens with when it isn't the first one: the Looks tab opens on your library. */
        /** The group open when a tab is first shown ("" = all folded: Controls, 1.5.16, Tom "collapsed by default"). */
        const val CLOSE = "__close"
        /** Settings' sections, for the bottom bar (also drawn by the Lab when it is the Lab tab). */
        val TAB_LIST = listOf(
            Triple("controls", "Controls", R.drawable.ic_s_controls), Triple("display", "Display", R.drawable.ic_s_display),
            Triple("looks", "Looks", R.drawable.ic_s_looks), Triple("lab", "Look editor", R.drawable.ic_s_lab),
            Triple("capture", "Photo", R.drawable.ic_m_photo), Triple("more", "More", R.drawable.ic_s_about),
        )

        /** The bottom bar with [current] lit; [go] gets the tapped section. */
        fun tabBar(c: android.content.Context, current: String, go: (String) -> Unit): LinearLayout {
            fun dp(v: Float) = Ui.dp(c, v)
            val bar = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(Ui.CARD); setPadding(dp(4f), dp(6f), dp(4f), dp(10f)) }
            for ((id, label, icon) in TAB_LIST) {
                val on = id == current
                bar.addView(LinearLayout(c).apply {
                    orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(0, dp(6f), 0, dp(4f)); contentDescription = label
                    background = if (on) Ui.rounded(Ui.C3, dp(Ui.R_CONTROL).toFloat()) else null
                    addView(ImageView(c).apply { setImageResource(icon); imageTintList = android.content.res.ColorStateList.valueOf(if (on) Ui.ACCENT else Ui.SOFT) },
                        LinearLayout.LayoutParams(dp(22f), dp(22f)))
                    addView(TextView(c).apply {
                        text = label; textSize = 10f; gravity = Gravity.CENTER; maxLines = 1; setTextColor(if (on) Ui.PAPER else Ui.SOFT)
                        setAutoSizeTextTypeUniformWithConfiguration(8, 10, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3f) })
                    setOnClickListener { if (!on) go(id) }
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            return bar
        }

        /** 1.5.31: the pages of Settings, in the order of the home page. */
        val TITLES = linkedMapOf("home" to "Settings", "controls" to "Controls", "display" to "Display", "looks" to "Looks, editor & develop",
            "capture" to "Photo", "video" to "Video", "more" to "App & Tutorial")
        val HOME_ROWS = listOf("controls" to R.drawable.ic_s_controls, "display" to R.drawable.ic_s_display, "looks" to R.drawable.ic_s_looks,
            "capture" to R.drawable.ic_m_photo, "video" to R.drawable.ic_m_video, "more" to R.drawable.ic_s_about)
        /** Tests that read every group's text unfold them all. */
        @JvmStatic var unfoldAllForTest = false
        const val EXTRA_SECTION = "section"
        /** 1.5.135: open on the Settings part of the walk. */
        const val EXTRA_TOUR = "tour"
        const val EXTRA_ONLY_NEW = "tourOnlyNew"
        /** "screen" · "gestures" · "feel" (old: "lock" · "pins" · "dpad" · "tap"). */
        const val EXTRA_GROUP = "group"
        const val EXTRA_KEEP_GROUP = "keepGroup"
        const val EXTRA_KEEP_Y = "keepY"
        /** Open on the video mode's boxes / quick menu. */
        const val EXTRA_VIDEO = "video"
        /** Open the quick menu editor on Quick menu 2. */
        const val EXTRA_QN = "qn"
        /** On Looks: the look to select (the one in use). */
        const val EXTRA_SELECT = "select"
        val KEY_ARROW = mapOf('u' to "↑", 'r' to "→", 'd' to "↓", 'l' to "←")
        val KEY_NAME = mapOf('u' to "Swipe up", 'r' to "Swipe right", 'd' to "Swipe down", 'l' to "Swipe left", 'c' to "Double tap", 'h' to "Long press",
            'U' to "Two fingers up", 'R' to "Two fingers right", 'D' to "Two fingers down", 'L' to "Two fingers left", ' ' to "")
        val OVERLAY_NAME = mapOf("grid" to "Grid", "level" to "Level", "histogram" to "Histogram", "clipping" to "Clipping", "badges" to "Badges")
    }

    private val SECTIONS = listOf(
        Section("controls", "Controls", R.drawable.ic_s_controls),
        Section("display", "Display", R.drawable.ic_s_display), Section("looks", "Looks", R.drawable.ic_s_looks),
        Section("lab", "Look editor", R.drawable.ic_s_lab),
        Section("capture", "Photo", R.drawable.ic_m_photo), Section("more", "More", R.drawable.ic_s_about),
    )
}
