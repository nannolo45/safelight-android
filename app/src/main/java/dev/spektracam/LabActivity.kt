package dev.spektracam

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The Lab: tune the working recipe on a sample photo (the phone's own JPEG of a recent shot, or any
 * picked photo), with a draggable before/after split and a 100% view for detail. Rendering goes
 * through the same CPU pipeline that develops captures in JPEG mode.
 */
class LabActivity : ComponentActivity() {

    private val store by lazy { Store(this) }
    private lateinit var lib: LookLibrary
    private lateinit var split: SplitView
    private lateinit var imgFrame: FrameLayout
    /** 1.5.8: the live camera source (LiveCamera), shown over the photo while [liveOn]. */
    private var live: LiveCamera? = null
    private var liveSplit: LiveSplitOverlay? = null
    private var liveOn = false
    private lateinit var loupe: ImageView
    private lateinit var loupeBox: FrameLayout
    private lateinit var titleView: TextView
    private lateinit var saveBtn: TextView
    private lateinit var panel: LinearLayout
    private lateinit var panelScroll: ScrollView
    private lateinit var photoBtn: TextView
    private lateinit var swapBtn: TextView
    private lateinit var noLookBtn: TextView
    private lateinit var modeBtn: TextView
    private lateinit var backBtn: TextView
    private lateinit var modeCaption: TextView
    private lateinit var labelA: TextView
    private lateinit var labelB: TextView
    private lateinit var hintView: TextView
    private lateinit var sheetHost: FrameLayout
    private lateinit var sheet: LinearLayout
    private lateinit var loupeBtn: TextView
    /** A/B compare: A is a look on the left, B (the look edited and saved) on the right. */
    private val ab = AbState()
    private var aJob: Job? = null
    private var lastTap = 0L
    private lateinit var empty: LinearLayout
    private lateinit var recView: LinearLayout
    private lateinit var libView: LinearLayout
    private var libMode = true
    private val tabViews = ArrayList<TextView>()
    private var tab = 0 // Base first
    private var loupeOn = false
    private var loupeCenter = 0.5f to 0.5f

    private var sample: Sample? = null
    private var preview: Bitmap? = null
    private var previewGain = 1f
    /** 1.5.0: the sample's highlight compression, so a full-resolution crop renders like it. */
    private val previewComp = FloatArray(1)
    private var renderJob: Job? = null
    private var loupeJob: Job? = null

    private val cal by lazy {
        val neutral = true // 1.3.7: no longer a setting
        Calibration.parse(store.prefs.getString((if (neutral) "caln8_" else "cal7_") + "back", null))
    }

    /** A sample file plus how to turn it upright (rotation and mirror are in the file name). */
    class Sample(val file: File) {
        val rotation: Int = Regex("_r(\\d+)").find(file.name)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val mirror: Boolean = Regex("_r\\d+m").containsMatchIn(file.name)
        val fullW: Int
        val fullH: Int
        init {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, o)
            fullW = o.outWidth; fullH = o.outHeight
        }
        val uprightW get() = if (rotation % 180 == 0) fullW else fullH
        val uprightH get() = if (rotation % 180 == 0) fullH else fullW
    }

    private val pickPhoto = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val f = withContext(Dispatchers.IO) {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@withContext null
                val exif = try { ExifInterface(bytes.inputStream()) } catch (e: Exception) { null }
                val (rot, mir) = when (exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                    3 -> 180 to false; 6 -> 90 to false; 8 -> 270 to false
                    2 -> 0 to true; 4 -> 180 to true; 5 -> 90 to true; 7 -> 270 to true
                    else -> 0 to false
                }
                val name = "PICK_${System.currentTimeMillis()}_r$rot${if (mir) "m" else ""}.jpg"
                // A gallery photo is a reference by nature: pin it before pruning, so new shots never push it out.
                File(store.samplesDir, name).writeBytes(bytes)
                store.refPins = store.refPins + name
                store.pruneSamples()
                File(store.samplesDir, name)
            }
            if (f == null) { Tr.toast(this@LabActivity, "Couldn't open that photo", Toast.LENGTH_LONG).show(); return@launch }
            closePhotoSheet()
            loadSample(Sample(f))
        }
    }

    private fun dp(v: Float) = Ui.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        CrashLog.install(this)
        MainActivity.applyProcessingPrefs(getSharedPreferences("spektracam", MODE_PRIVATE))
        Ui.sliderButtons = getSharedPreferences("spektracam", MODE_PRIVATE).getBoolean("sliderButtons", false)
        super.onCreate(savedInstanceState)
        Themes.apply(this)
        lib = store.loadLibrary()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.INK) }

        // top bar
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6f), dp(16f), dp(14f), dp(6f))
        }
        backBtn = TextView(this).apply {
            text = "‹  Shoot"; textSize = 14f; setTextColor(Ui.PAPER); setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            setOnClickListener { leave() }
        }
        bar.addView(backBtn)
        val mid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        modeCaption = Ui.caps(this, "Look editor · Library")
        mid.addView(modeCaption)
        titleView = TextView(this).apply {
            textSize = 18f; typeface = Ui.condensed; setTextColor(Ui.PAPER); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            contentDescription = "Look being edited. Tap to pick another"
            setOnClickListener { openLookSheet() }
        }
        mid.addView(titleView)
        bar.addView(mid, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        saveBtn = TextView(this).apply {
            text = "Save"; textSize = 13f; gravity = Gravity.CENTER; setTextColor(Ui.INK)
            background = Ui.rounded(Ui.ACCENT, dp(16f).toFloat())
            setPadding(dp(16f), 0, dp(16f), 0)
            setOnClickListener { if (globalMode) leaveGlobal() else saveMenu(it) }
        }
        bar.addView(saveBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34f)))
        root.addView(bar)

        // image: split view + 100% loupe
        imgFrame = FrameLayout(this)
        split = SplitView(this).apply { onTap = { u, v -> if (loupeOn) { loupeCenter = u to v; renderLoupe() } } }
        imgFrame.addView(split, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        loupeBox = FrameLayout(this).apply {
            background = Ui.rounded(Ui.INK, dp(Ui.R_CONTROL).toFloat(), Ui.ACCENT, dp(2f))
            setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
            visibility = View.GONE
        }
        loupe = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true }
        loupeBox.addView(loupe)
        loupeBox.addView(TextView(this).apply {
            text = "100%"; textSize = 10f; setTextColor(Ui.PAPER); typeface = Ui.condensed
            background = Ui.rounded(0xCC0E0D0C.toInt(), dp(6f).toFloat()); setPadding(dp(6f), dp(2f), dp(6f), dp(2f))
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6f); topMargin = dp(6f) })
        imgFrame.addView(loupeBox, FrameLayout.LayoutParams(dp(150f), dp(150f), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(10f), dp(10f)) })
        // A/B labels: tap one to say which side the next look goes to.
        val lblMax = (resources.displayMetrics.widthPixels * 0.44f).toInt()
        fun sideLabel() = TextView(this).apply {
            textSize = 12f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; maxWidth = lblMax; setTextColor(Ui.PAPER)
            setPadding(dp(9f), dp(5f), dp(9f), dp(5f))
        }
        labelA = sideLabel().apply { setOnClickListener { ab.tapA(); refreshAb() } }
        labelB = sideLabel().apply { setOnClickListener { ab.tapB(); refreshAb() } }
        imgFrame.addView(labelA, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply { setMargins(dp(8f), dp(8f), 0, 0) })
        imgFrame.addView(labelB, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(8f), dp(8f), 0) })
        // No sample yet: say what the Lab needs and offer both ways to get it, right where the photo goes.
        empty = Ui.vstack(this, 10f).apply { gravity = Gravity.CENTER; setPadding(dp(32f), 0, dp(32f), 0) }
        empty.addView(TextView(this).apply { text = "No sample photo yet"; textSize = 17f; setTextColor(Ui.PAPER); gravity = Gravity.CENTER; typeface = android.graphics.Typeface.DEFAULT_BOLD })
        empty.addView(Ui.label(this, "The Look editor tunes your look on a real photo. Take one with the camera, or use one from your gallery.", 13f, Ui.SOFT).apply { gravity = Gravity.CENTER })
        val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, dp(6f), 0, 0) }
        btns.addView(Ui.chip(this, "Take a photo", true, 44f) { finish() }.apply { setPadding(dp(18f), 0, dp(18f), 0) })
        btns.addView(Ui.chip(this, "From gallery", false, 44f) { pickFromGallery() }.apply { setPadding(dp(18f), 0, dp(18f), 0) })
        empty.addView(btns)
        imgFrame.addView(empty, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        val dm = resources.displayMetrics
        val defH = minOf(dm.widthPixels * 4 / 3, (dm.heightPixels * 0.40f).toInt())
        // 1.5.20 (Tom): the line under the photo drags up or down to share the screen between the photo and the tools.
        val minH = (dm.heightPixels * 0.18f).toInt(); val maxH = (dm.heightPixels * 0.72f).toInt()
        val savedFrac = store.prefs.getFloat("labImgFrac", -1f)
        val imgH = if (savedFrac > 0f) (savedFrac * dm.heightPixels).toInt().coerceIn(minH, maxH) else defH
        root.addView(imgFrame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, imgH))
        root.addView(FrameLayout(this).apply {
            contentDescription = "Drag to resize the photo"
            addView(View(this@LabActivity).apply {
                background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(3f).toFloat(); setColor(Ui.MUTED) }
            }, FrameLayout.LayoutParams(dp(44f), dp(5f), Gravity.CENTER))
            var startY = 0f; var startH = 0
            setOnTouchListener { v, e ->
                val lp = imgFrame.layoutParams
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> { startY = e.rawY; startH = lp.height; v.parent.requestDisallowInterceptTouchEvent(true) }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val h = (startH + (e.rawY - startY)).toInt().coerceIn(minH, maxH)
                        if (h != lp.height) { lp.height = h; imgFrame.layoutParams = lp }
                    }
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                        if (e.actionMasked == android.view.MotionEvent.ACTION_UP && kotlin.math.abs(e.rawY - startY) < dp(4f)) v.performClick()
                        store.prefs.edit().putFloat("labImgFrac", lp.height / dm.heightPixels.toFloat()).apply()
                    }
                }
                true
            }
            // Double tap: back to the default split.
            var lastTap = 0L
            setOnClickListener {
                val now = System.currentTimeMillis()
                if (now - lastTap < 350) {
                    val lp = imgFrame.layoutParams; lp.height = defH; imgFrame.layoutParams = lp
                    store.prefs.edit().remove("labImgFrac").apply()
                }
                lastTap = now
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(18f)))

        // Photo ▾ · Swap · No look · Split / Only A / Only B · 100%
        fun barBtn(text: String, onClick: () -> Unit) = Ui.chip(this, text, false, 32f, onClick).apply { textSize = 12f }
        photoBtn = barBtn("Photo ▾") { togglePhotoSheet() }
        // 1.5.2: the Lab's own look picker (Tom).
        val looksBtn = Ui.chip(this, "Looks ▾", true, 32f) { openLookSheet() }.apply { textSize = 12f }
        swapBtn = barBtn("⇄ Swap") { swap() }
        noLookBtn = barBtn("No look") { ab.resetA(); renderA(); refreshAb(); if (libMode) buildLibrary(); toast("Side A is No look again") }
        modeBtn = barBtn("Split") { ab.cycle(); refreshAb() }
        loupeBtn = barBtn("100%") { if (sample != null) setLoupe(!loupeOn) }
        val bar2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12f), dp(8f), dp(12f), dp(4f)) }
        for (b in listOf(looksBtn, photoBtn, swapBtn, noLookBtn, modeBtn, loupeBtn)) bar2.addView(b)
        root.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(bar2) })
        hintView = Ui.label(this, "", 11f, Ui.MUTED).apply { setPadding(dp(14f), 0, dp(14f), dp(2f)) }
        root.addView(hintView)

        // tabs. 1.5.2: each as wide as its word, never wrapped, with room between them (Tom: "ADVANCE/D" broke onto two
        // lines and DEVELOP ran into TEXTURE); they scroll sideways if a translation makes them too wide.
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(8f), 0, dp(8f), 0) }
        listOf("FILM", "DEVELOP", "TEXTURE", "DETAIL", "ADVANCED").forEachIndexed { i, n ->
            val t = TextView(this).apply {
                text = n; textSize = 13f; typeface = Ui.condensed; letterSpacing = 0.06f; gravity = Gravity.CENTER
                isSingleLine = true; maxLines = 1; setPadding(dp(12f), 0, dp(12f), 0)
                setOnClickListener { selectTab(i) }
            }
            tabs.addView(t, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44f)))
            tabViews += t
        }
        recView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // 1.5.8 (Tom): the global adjustments get their own, always-visible switch above the tabs, not a sixth tab.
        scopeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(14f), dp(8f), dp(14f), dp(2f)) }
        recView.addView(scopeRow)
        tabStrip = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; isFillViewport = true
            addView(tabs, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44f)))
        }
        // 1.5.31 (Tom picked mockup C): Essentials (film stock + the sliders used most) or Everything (the five tabs).
        essRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(14f), dp(6f), dp(14f), dp(2f)) }
        recView.addView(essRow)
        recView.addView(tabStrip)
        buildScopeRow()
        essentials = getSharedPreferences("spektracam", MODE_PRIVATE).getBoolean("labEssentials", true)
        buildEssRow()
        recView.addView(View(this).apply { setBackgroundColor(Ui.LINE) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))

        panel = Ui.vstack(this, 2f).apply { setPadding(dp(18f), dp(10f), dp(18f), dp(24f)) }
        panelScroll = ScrollView(this).apply { addView(panel) }
        recView.addView(panelScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(recView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        // The library is the Lab's default view; the recipe panels replace it while a look is being edited.
        libView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(libView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        // The reference-photo sheet floats over everything, at the bottom.
        sheetHost = FrameLayout(this).apply { visibility = View.GONE }
        sheetHost.addView(View(this).apply { setBackgroundColor(0x8C000000.toInt()); setOnClickListener { closePhotoSheet() } })
        sheet = Ui.vstack(this, 6f).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Ui.CARD); cornerRadii = floatArrayOf(dp(18f).toFloat(), dp(18f).toFloat(), dp(18f).toFloat(), dp(18f).toFloat(), 0f, 0f, 0f, 0f)
            }
            setPadding(dp(14f), dp(14f), dp(14f), dp(20f)); isClickable = true
        }
        sheetHost.addView(ScrollView(this).apply { addView(sheet) }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        // 1.5.24 (Tom): opened from Settings' Lab tab, the Lab is that tab: Settings' bottom bar stays, Lab lit.
        if (asTab) {
            root.addView(View(this).apply { setBackgroundColor(Ui.LINE) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f)))
            root.addView(SettingsActivity.tabBar(this, "lab") { id -> leaveTab(id) }, Ui.matchWrap())
        }
        setContentView(FrameLayout(this).apply {
            addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(sheetHost, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        })
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    sheetHost.visibility == View.VISIBLE -> closePhotoSheet()
                    else -> leave()
                }
            }
        })

        refreshTitle()
        selectTab(tab)
        // Open on the first pinned reference photo, else the latest shot.
        // 1.0.8: the photo last used here (look thumbnails follow it), else the first pinned reference, else the latest shot.
        // 1.5.7: or the camera's view from when you left the viewfinder (Camera source), if that's what was used last.
        val vf = store.viewfinderFile
        val useCam = vf.exists() && store.prefs.getBoolean(PREF_CAMERA, true) && System.currentTimeMillis() - vf.lastModified() < CAMERA_FRESH_MS
        if (useCam) loadSample(Sample(vf))
        else store.previewPhoto()?.let { f -> loadSample(Sample(f)) } ?: showEmpty(true)
        // 1.5.8: or live, when that was the source last time.
        if (store.prefs.getBoolean(PREF_LIVE, false)) startLive()
        browse = (lib.folders.firstOrNull { f -> lib.activeId != null && lib.inFolder(f, lib.activeId!!) } ?: lib.folderById(LookFolder.QUICK) ?: lib.folders[0]).id
        // 1.0.3: the library lives in Settings › Looks; the Lab only edits.
        libMode = false
        applyMode()
        // 1.5.4: Settings' Lab card opens straight on the look picker (Tom: "the picker should work from here as well").
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_PICK, false)) root.post { openLookSheet() }
    }

    // ---------- 1.5.8: live camera ----------

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) startLive() }

    private fun startLive() {
        val lc = live ?: LiveCamera(this).also { l ->
            live = l
            imgFrame.addView(l.view, 1, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            liveSplit = LiveSplitOverlay(this, l.renderer).also { o ->
                imgFrame.addView(o, 2, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
        }
        if (!lc.hasPermission()) { askCamera.launch(android.Manifest.permission.CAMERA); return }
        liveOn = true
        store.prefs.edit().putBoolean(PREF_LIVE, true).apply()
        lc.view.visibility = View.VISIBLE
        // 1.5.10: the photo compare (its own divider and the photo's A side) stayed drawn over the live picture.
        split.visibility = View.INVISIBLE
        showEmpty(false)
        refreshLive()
        lc.resume()
        refreshAb()
    }

    private fun stopLive(remember: Boolean) {
        val lc = live ?: return
        liveOn = false
        if (remember) store.prefs.edit().putBoolean(PREF_LIVE, false).apply()
        lc.pause()
        lc.view.visibility = View.GONE
        split.visibility = View.VISIBLE
        liveSplit?.active = false
    }

    private var liveLutBase: String? = null
    private var liveLutFinish: String? = null
    private var liveLutPaper = 0
    private fun refreshLive() {
        val lc = live ?: return
        if (!liveOn) return
        val r = lib.working
        // 1.5.8: the A/B compare, live too: A left of the divider (Split), A alone (Only A) or B alone (Only B).
        val ra = ab.a?.let { lib.byId(it)?.recipe } ?: Recipe.NONE
        val mode = ab.cmp
        lifecycleScope.launch {
            val lut = Luts.get(this@LabActivity, r.base, paper = r.paper)
            liveLutBase = r.base; liveLutFinish = Luts.finish; liveLutPaper = r.paper
            lc.show(r.simLook(0f), lut)
            if (mode == AbState.ONLY_B) lc.showA(null, null)
            else lc.showA(ra.simLook(0f), Luts.get(this@LabActivity, ra.base, paper = ra.paper))
            if (mode == AbState.ONLY_A) lc.renderer.splitAt = 1f
            else if (lc.renderer.splitAt >= 0.999f || lc.renderer.splitAt <= 0.001f) lc.renderer.splitAt = 0.4f
            liveSplit?.active = mode == AbState.SPLIT
        }
    }

    override fun onPause() {
        live?.takeIf { liveOn }?.pause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (liveOn) live?.resume()
    }

    override fun onDestroy() {
        live?.release()
        super.onDestroy()
    }

    // ---------- samples ----------

    private fun pickFromGallery() = pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))

    private fun showEmpty(on: Boolean) {
        empty.visibility = if (on) View.VISIBLE else View.GONE
        loupeBtn.alpha = if (on) 0.4f else 1f
        photoBtn.alpha = if (on) 0.4f else 1f
    }

    private fun photoLabel(): String {
        val f = sample?.file ?: return ""
        if (liveOn) return Tr.t("Live")
        if (f.path == store.viewfinderFile.path) return Tr.t("Camera")
        return RefPins.label(f.name, store.samples().map { it.name }, store.refPins)
    }

    private fun togglePhotoSheet() { if (sheetHost.visibility == View.VISIBLE) closePhotoSheet() else openPhotoSheet() }

    private fun closePhotoSheet() { if (::sheetHost.isInitialized) sheetHost.visibility = View.GONE }

    private fun openPhotoSheet() {
        buildPhotoSheet()
        sheetHost.visibility = View.VISIBLE
    }

    private val sheetThumbs = HashMap<String, Bitmap>()

    private fun openLookSheet() { buildLookSheet(); sheetHost.visibility = View.VISIBLE }

    /**
     * 1.5.2: the Lab's look picker: folders across the top (built-in ones first, in the accent), the folder's looks as
     * cards on the sample photo underneath. Tapping one opens it here for editing (unsaved changes are asked about).
     */
    private fun buildLookSheet() {
        sheet.removeAllViews()
        val f = lib.folderById(browse) ?: lib.folders[0].also { browse = it.id }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(Ui.caps(this, "Pick a look", Ui.ACCENT), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(TextView(this).apply {
            text = "✕"; textSize = 14f; gravity = Gravity.CENTER; setTextColor(Ui.PAPER); background = Ui.rounded(Ui.CHIP, dp(Ui.R_CARD).toFloat())
            contentDescription = "Close"; setOnClickListener { closePhotoSheet() }
        }, LinearLayout.LayoutParams(dp(28f), dp(28f)))
        sheet.addView(head)
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(6f), 0, dp(6f)) }
        for ((fo, d) in lib.tree()) {
            if (!lib.shown(fo) && fo.id != browse) continue
            val on = fo.id == browse
            chips.addView(TextView(this).apply {
                text = (if (d > 0) "› " else "") + fo.name; textSize = 13f; gravity = Gravity.CENTER; isSingleLine = true
                setTextColor(if (on) Ui.PAPER else if (fo.builtIn) Ui.ACCENT_TEXT else Ui.PAPER)
                background = Ui.rounded(if (on) Ui.SEL_FILL else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else Ui.LINE, dp(1f))
                setPadding(dp(12f), 0, dp(12f), 0)
                setOnClickListener { browse = fo.id; buildLookSheet() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34f)).apply { marginEnd = dp(6f) })
        }
        val chipScroll = android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) }
        sheet.addView(chipScroll)
        val entries = ArrayList<Triple<String?, String, Recipe>>()
        entries += Triple(null, "No look", Recipe.NONE)
        lib.folderLooks(f).forEach { entries += Triple(it.id, it.name, it.recipe) }
        val grid = Ui.vstack(this, 8f)
        entries.chunked(3).forEach { rowItems ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (i in 0 until 3) {
                val e = rowItems.getOrNull(i)
                val v = if (e != null) pickCard(e.first, e.second, e.third) else View(this)
                row.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i < 2) marginEnd = dp(8f) })
            }
            grid.addView(row)
        }
        val dm = resources.displayMetrics
        sheet.addView(ScrollView(this).apply { addView(grid) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (dm.heightPixels * 0.45f).toInt()))
        // Keep the open folder's chip in view.
        chipScroll.post { chips.getChildAt(lib.tree().filter { (fo, _) -> lib.shown(fo) || fo.id == browse }.indexOfFirst { it.first.id == browse }.coerceAtLeast(0))?.let { chipScroll.scrollTo(maxOf(0, it.left - dp(40f)), 0) } }
    }

    private fun pickCard(id: String?, name: String, recipe: Recipe): View {
        val cur = id == lib.activeId
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(2f), dp(2f), dp(2f), dp(4f))
            background = Ui.rounded(0, dp(Ui.R_CONTROL).toFloat(), if (cur) Ui.ACCENT else 0, dp(2f))
            contentDescription = name + if (cur) ", being edited" else ""
            setOnClickListener {
                if (cur) { closePhotoSheet(); return@setOnClickListener }
                confirmLeave { switchTo(id); ab.b = id; refreshAb(); closePhotoSheet() }
            }
        }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true
            background = Ui.rounded(Ui.stockColour(recipe.base), dp(6f).toFloat())
        }
        box.addView(img, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64f)))
        box.addView(TextView(this).apply {
            text = name; textSize = 12f; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(if (cur) Ui.ACCENT else Ui.PAPER)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3f) })
        loadThumb(recipe, img)
        return box
    }

    /** Reference photos: pinned ones first (★ toggles), then the last 8 shots, then a way to add one from the gallery. */
    private fun buildPhotoSheet() {
        sheet.removeAllViews()
        val all = store.samples().map { it.name }
        val pins = RefPins.prune(store.refPins, all)
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(Ui.caps(this, "Reference photos", Ui.ACCENT), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(TextView(this).apply {
            text = "✕"; textSize = 14f; gravity = Gravity.CENTER; setTextColor(Ui.PAPER); background = Ui.rounded(Ui.CHIP, dp(Ui.R_CARD).toFloat())
            contentDescription = "Close"; setOnClickListener { closePhotoSheet() }
        }, LinearLayout.LayoutParams(dp(28f), dp(28f)))
        sheet.addView(head)
        sheet.addView(Ui.label(this, "Tap a photo to use it. ★ pins it as a reference; pinned photos stay first and are never pushed out by new shots.", 12f, Ui.MUTED))

        // 1.5.8: the camera, live.
        sheet.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = Ui.rounded(if (liveOn) Ui.SEL_FILL else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (liveOn) Ui.ACCENT else Ui.LINE, dp(1f))
            setPadding(dp(10f), dp(10f), dp(10f), dp(10f))
            addView(ImageView(this@LabActivity).apply { setImageResource(R.drawable.ic_m_video); imageTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT_TEXT) }, LinearLayout.LayoutParams(dp(28f), dp(28f)))
            addView(Ui.vstack(this@LabActivity, 0f).apply {
                setPadding(dp(12f), 0, 0, 0)
                addView(TextView(this@LabActivity).apply { text = "Live"; textSize = 15f; typeface = Fonts.sansSemi; setTextColor(Ui.PAPER) })
                addView(TextView(this@LabActivity).apply { text = "The camera, live, through the look you're editing"; textSize = 12f; setTextColor(Ui.MUTED) })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            contentDescription = "Use the live camera"
            setOnClickListener { startLive(); buildPhotoSheet(); closePhotoSheet() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) })

        // 1.5.7: the camera's view, first.
        val vf = store.viewfinderFile
        if (vf.exists()) {
            val on = !liveOn && sample?.file?.path == vf.path
            sheet.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = Ui.rounded(if (on) Ui.SEL_FILL else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else Ui.LINE, dp(1f))
                setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
                val img = ImageView(this@LabActivity).apply { scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true; background = Ui.rounded(Ui.C3, dp(6f).toFloat()) }
                addView(img, LinearLayout.LayoutParams(dp(56f), dp(56f)))
                addView(Ui.vstack(this@LabActivity, 0f).apply {
                    setPadding(dp(12f), 0, 0, 0)
                    addView(TextView(this@LabActivity).apply { text = "Camera"; textSize = 15f; typeface = Fonts.sansSemi; setTextColor(Ui.PAPER) })
                    val mins = ((System.currentTimeMillis() - vf.lastModified()) / 60000L).toInt()
                    addView(TextView(this@LabActivity).apply { text = if (mins < 1) "The viewfinder, just now" else "The viewfinder, $mins min ago"; textSize = 12f; setTextColor(Ui.MUTED) })
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                contentDescription = "Use the camera's view"
                setOnClickListener { store.prefs.edit().putBoolean(PREF_CAMERA, true).apply(); loadSample(Sample(vf)); buildPhotoSheet() }
                lifecycleScope.launch {
                    val b = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(vf.path, BitmapFactory.Options().apply { inSampleSize = 8 }) }
                    if (b != null) img.setImageBitmap(b)
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f); bottomMargin = dp(4f) })
        }

        fun cell(name: String): View {
            val pinned = name in pins
            val box = FrameLayout(this).apply {
                background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (!liveOn && sample?.file?.name == name) Ui.ACCENT else 0, dp(2f))
                contentDescription = RefPins.label(name, all, pins) + if (pinned) ", pinned" else ""
                setOnClickListener {
                    val f = File(store.samplesDir, name)
                    if (f.exists()) { store.prefs.edit().putBoolean(PREF_CAMERA, false).apply(); loadSample(Sample(f)); buildPhotoSheet() }
                }
            }
            val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true; background = Ui.rounded(Ui.CHIP, dp(6f).toFloat()) }
            box.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply { setMargins(dp(2f), dp(2f), dp(2f), dp(2f)) })
            box.addView(TextView(this).apply {
                text = if (pinned) "★" else "☆"; textSize = 16f; setTextColor(if (pinned) Ui.ACCENT else Ui.PAPER); setShadowLayer(4f, 0f, 0f, 0xFF000000.toInt())
                setPadding(dp(8f), dp(2f), dp(6f), dp(8f)); contentDescription = if (pinned) "Unpin" else "Pin as reference"
                setOnClickListener { store.refPins = RefPins.toggle(store.refPins, name); buildPhotoSheet(); refreshAb() }
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))
            sheetThumbs[name]?.let { img.setImageBitmap(it) } ?: lifecycleScope.launch {
                val b = withContext(Dispatchers.IO) { store.thumbOf(File(store.samplesDir, name), 160) } ?: return@launch
                sheetThumbs[name] = b; img.setImageBitmap(b)
            }
            return box
        }
        fun grid(names: List<String>, empty: String) {
            if (names.isEmpty()) { sheet.addView(Ui.label(this, empty, 12f, Ui.MUTED)); return }
            names.chunked(4).forEach { rowNames ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for (i in 0 until 4) {
                    val n = rowNames.getOrNull(i)
                    row.addView(if (n != null) cell(n) else View(this), LinearLayout.LayoutParams(0, dp(62f), 1f).apply { if (i < 3) marginEnd = dp(6f) })
                }
                sheet.addView(row, Ui.matchWrap().apply { topMargin = dp(2f) })
            }
        }
        sheet.addView(Ui.caps(this, "Pinned").apply { setPadding(0, dp(8f), 0, 0) })
        grid(pins, "No references yet.")
        sheet.addView(Ui.caps(this, "Recent shots").apply { setPadding(0, dp(8f), 0, 0) })
        grid(RefPins.recent(all, pins), "No shots yet. Take a photo with the camera.")
        sheet.addView(TextView(this).apply {
            text = "+ From gallery"; textSize = 14f; gravity = Gravity.CENTER; setTextColor(Ui.PAPER); background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat())
            setOnClickListener { pickFromGallery() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44f)).apply { topMargin = dp(10f) })
    }

    /** The scene brightness of the sample being shown (EV at ISO 100), NaN if unknown. */
    /** The white balance correction of the full sample, reused for loupe crops. */
    private var previewWarm: Float? = null
    private var sampleEv = Float.NaN

    private fun loadSample(s: Sample) {
        if (liveOn) stopLive(remember = true)
        sample = s
        sampleEv = store.sampleEv(s.file)
        if (s.file.parentFile == store.samplesDir) store.thumbPhoto = s.file.name
        showEmpty(false)
        refreshAb()
        if (libMode && ::libView.isInitialized && libView.childCount > 0) buildLibrary()
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                val longSide = maxOf(s.fullW, s.fullH)
                var ss = 1
                while (longSide / (ss * 2) >= 1200) ss *= 2
                val raw = BitmapFactory.decodeFile(s.file.path, BitmapFactory.Options().apply {
                    inSampleSize = ss; inPreferredColorSpace = SRGB; inPreferredConfig = Bitmap.Config.ARGB_8888
                }) ?: return@withContext null
                upright(raw, s.rotation, s.mirror)
            }
            if (bmp == null) { split.setMessage("Couldn't read this sample"); return@launch }
            preview = bmp
            renderA()
            render()
        }
    }

    private fun upright(src: Bitmap, rotation: Int, mirror: Boolean): Bitmap {
        if (rotation == 0 && !mirror) return src
        val m = Matrix().apply { postRotate(rotation.toFloat()); if (mirror) postScale(-1f, 1f) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true).also { if (it !== src) src.recycle() }
    }

    // ---------- rendering ----------

    private fun changed() {
        refreshTitle()
        refreshLive()
        render()
    }

    private fun render() {
        val src = preview ?: return
        val s = sample ?: return
        val recipe = lib.working
        renderJob?.cancel()
        renderJob = lifecycleScope.launch {
            delay(60)
            val (px, g, wm) = withContext(Dispatchers.Default) { Luts.renderWithGain(this@LabActivity, src, recipe, 0f, cal, s.uprightW, sceneEv = sampleEv, decode = store.sampleDecode(s.file), compIo = previewComp) }
            previewGain = g
            previewWarm = wm
            split.after = Bitmap.createBitmap(px, src.width, src.height, Bitmap.Config.ARGB_8888)
            if (loupeOn) renderLoupe()
        }
    }

    /** Side A: the sample developed through A's saved recipe (No look = the plain base). */
    private fun renderA() {
        val src = preview ?: return
        val s = sample ?: return
        val recipe = ab.a?.let { lib.byId(it)?.recipe } ?: Recipe.NONE
        aJob?.cancel()
        aJob = lifecycleScope.launch {
            val px = withContext(Dispatchers.Default) { Luts.renderWithGain(this@LabActivity, src, recipe, 0f, cal, s.uprightW, sceneEv = sampleEv, decode = store.sampleDecode(s.file)).first }
            split.before = Bitmap.createBitmap(px, src.width, src.height, Bitmap.Config.ARGB_8888)
        }
    }

    private fun setLoupe(on: Boolean) {
        loupeOn = on
        loupeBox.visibility = if (on) View.VISIBLE else View.GONE
        loupeBtn.background = Ui.rounded(if (on) Ui.SEL_FILL else Ui.CHIP, dp(16f).toFloat(), if (on) Ui.ACCENT else 0, if (on) dp(1f) else 0)
        loupeBtn.setTextColor(Ui.PAPER)
        if (on) renderLoupe()
    }

    /** Decode a full-resolution crop around the loupe centre and develop it like the whole photo. */
    private fun renderLoupe() {
        val s = sample ?: return
        val recipe = lib.working
        val (u, v) = loupeCenter
        loupeJob?.cancel()
        loupeJob = lifecycleScope.launch {
            delay(120)
            val bmp = withContext(Dispatchers.Default) {
                // upright (u,v) → sensor-orientation coordinates of the stored JPEG
                var uu = u; val vv = v
                if (s.mirror) uu = 1f - uu
                val (sx, sy) = when (s.rotation) { 90 -> vv to 1f - uu; 180 -> 1f - uu to 1f - vv; 270 -> 1f - vv to uu; else -> uu to vv }
                val size = LOUPE_PX
                val cx = (sx * s.fullW).toInt().coerceIn(size / 2, (s.fullW - size / 2).coerceAtLeast(size / 2))
                val cy = (sy * s.fullH).toInt().coerceIn(size / 2, (s.fullH - size / 2).coerceAtLeast(size / 2))
                val rect = Rect(cx - size / 2, cy - size / 2, cx + size / 2, cy + size / 2).apply { intersect(0, 0, s.fullW, s.fullH) }
                @Suppress("DEPRECATION") // the path overload without isShareable needs API 31
                val dec = BitmapRegionDecoder.newInstance(s.file.path, false) ?: return@withContext null
                val crop = try {
                    dec.decodeRegion(rect, BitmapFactory.Options().apply { inPreferredColorSpace = SRGB; inPreferredConfig = Bitmap.Config.ARGB_8888 })
                } finally { dec.recycle() } ?: return@withContext null
                val up = upright(crop, s.rotation, s.mirror)
                val (px, _) = Luts.renderWithGain(this@LabActivity, up, recipe, 0f, cal, up.width, gain = previewGain, fullShortSide = minOf(s.fullW, s.fullH), warm = previewWarm, decode = store.sampleDecode(s.file), compIo = previewComp.copyOf())
                Bitmap.createBitmap(px, up.width, up.height, Bitmap.Config.ARGB_8888)
            } ?: return@launch
            loupe.setImageBitmap(bmp)
            split.loupeMark = loupeCenter
        }
    }

    // ---------- library (the Lab's default view) ----------

    private var browse = LookFolder.QUICK
    private val sel = LinkedHashSet<String>()
    private var gridScroll = 0
    private var gridView: ScrollView? = null
    private val thumbs = HashMap<String, Bitmap>()
    private val thumbLock = kotlinx.coroutines.sync.Mutex()

    private fun toLibrary() { sel.clear(); libMode = true; applyMode() }

    private fun applyMode() {
        recView.visibility = if (libMode) View.GONE else View.VISIBLE
        libView.visibility = if (libMode) View.VISIBLE else View.GONE
        closePhotoSheet()
        refreshTitle()
        if (libMode) buildLibrary()
    }

    private fun afterLibraryChange() {
        // Side A may have been deleted.
        if (ab.a != null && lib.byId(ab.a!!) == null) { ab.a = null; renderA() }
        store.saveLibrary(lib); refreshTitle(); buildLibrary()
    }

    private fun smallChip(text: String, onClick: () -> Unit) = Ui.chip(this, text, false, 28f, onClick).apply { textSize = 12f }

    private fun buildLibrary() {
        gridView?.let { gridScroll = it.scrollY }
        libView.removeAllViews()
        val f = lib.folderById(browse) ?: lib.folders[0].also { browse = it.id }

        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12f), dp(6f), dp(12f), 0) }
        head.addView(Ui.caps(this, if (sel.isNotEmpty()) "${sel.size} selected · tap a folder to add" else "Library · ${f.name}", if (sel.isNotEmpty()) Ui.ACCENT else Ui.MUTED),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(smallChip("Import") { askImport() })
        head.addView(smallChip("+ Folder") { newFolder() }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = 0 })
        libView.addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36f)))

        val body = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(12f), dp(6f), dp(12f), 0) }
        val folders = Ui.vstack(this, 3f)
        for ((fo, d) in lib.tree()) folders.addView(folderRow(fo, d))
        body.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(folders) }, LinearLayout.LayoutParams(dp(104f), ViewGroup.LayoutParams.MATCH_PARENT).apply { marginEnd = dp(8f) })

        val entries = ArrayList<Triple<String?, String, Recipe>>()
        if (f.id == LookFolder.QUICK) entries += Triple(null, "No look", Recipe.NONE)
        lib.folderLooks(f).forEach { entries += Triple(it.id, it.name, it.recipe) }
        val grid = Ui.vstack(this, 8f)
        if (entries.isEmpty()) grid.addView(Ui.label(this, "Empty folder. Long-press a look in any folder, then tap this folder to add it here.", 12f, Ui.MUTED))
        entries.chunked(3).forEach { rowItems ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (i in 0 until 3) {
                val e = rowItems.getOrNull(i)
                val v = if (e != null) libCard(e.first, e.second, e.third) else View(this)
                row.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i < 2) marginEnd = dp(8f) })
            }
            grid.addView(row)
        }
        val sv = ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(grid); setPadding(0, 0, 0, dp(8f)); clipToPadding = false }
        gridView = sv
        val y = gridScroll
        sv.post { sv.scrollTo(0, y) }
        body.addView(sv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        libView.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        libView.addView(actionRow(f))
    }

    private fun folderRow(fo: LookFolder, depth: Int = 0): View {
        val accepts = fo.id == LookFolder.QUICK || !fo.builtIn
        val cur = fo.id == browse
        val count = lib.manualIds(fo).size
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(9f + depth * 10f), 0, dp(9f), 0)
            background = when {
                sel.isNotEmpty() && accepts -> android.graphics.drawable.GradientDrawable().apply {
                    setColor(if (cur) Ui.C3 else 0); cornerRadius = dp(Ui.R_CONTROL).toFloat(); setStroke(dp(1.5f), Ui.ACCENT, dp(4f).toFloat(), dp(3f).toFloat())
                }
                cur -> Ui.rounded(Ui.C3, dp(Ui.R_CONTROL).toFloat())
                else -> null
            }
            alpha = if (lib.shown(fo)) 1f else 0.5f
            contentDescription = "${lib.path(fo)}, $count looks"
            addView(TextView(this@LabActivity).apply { text = fo.name; textSize = 13f; setTextColor(Ui.PAPER); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(this@LabActivity).apply { text = "$count"; textSize = 12f; setTextColor(Ui.MUTED); setPadding(dp(4f), 0, 0, 0) })
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40f))
            setOnClickListener {
                if (sel.isNotEmpty()) {
                    if (!accepts) { toast("${fo.name} fills itself"); return@setOnClickListener }
                    val n = lib.addToFolder(sel.toList(), fo.id)
                    toast("Added $n to ${fo.name}")
                    sel.clear(); browse = fo.id; afterLibraryChange()
                } else { browse = fo.id; gridScroll = 0; buildLibrary() }
            }
            setOnLongClickListener { if (sel.isEmpty()) { folderMenu(this, fo); true } else false }
        }
    }

    /** Long-press on a folder: rename, subfolder, delete, show in the tray, order among its siblings, move out, sort. */
    private fun folderMenu(anchor: View, fo: LookFolder) {
        val pm = ThemedPopup(this, anchor)
        if (!fo.builtIn) pm.menu.add(0, 1, 0, "Rename")
        if (!fo.builtIn) pm.menu.add(0, 6, 1, "New subfolder")
        if (!fo.builtIn) pm.menu.add(0, 2, 1, "Delete folder")
        else pm.menu.add(0, 0, 9, "Built-in folder: can't be deleted").setEnabled(false)
        pm.menu.add(0, 3, 2, if (fo.visible) "Hide from the Looks menu" else "Show in the Looks menu")
        val sibs = lib.children(fo.parent)
        val i = sibs.indexOf(fo)
        if (i > 0) pm.menu.add(0, 4, 3, "Move up")
        if (i < sibs.lastIndex) pm.menu.add(0, 5, 4, "Move down")
        if (fo.parent != null) pm.menu.add(0, 7, 4, "Move out of ${lib.folderById(fo.parent)?.name}")
        LookFolder.SORTS.forEachIndexed { k, (id, label) -> pm.menu.add(1, 10 + k, 5 + k, "Sort: $label" + if (fo.sort == id) "  ✓" else "") }
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> askName("Rename folder", fo.name) { n -> lib.renameFolder(fo.id, n); afterLibraryChange() }
                2 -> TrAlert(this).setMessage(lib.folderDeleteMessage(fo.id))
                    .setPositiveButton("Delete") { _, _ ->
                        val treeIds = lib.folderTree(fo.id).map { it.id }.toSet()
                        val up = fo.parent; lib.deleteFolderTree(fo.id); if (browse in treeIds) browse = up ?: LookFolder.MINE; afterLibraryChange() }
                    .setNegativeButton("Cancel", null).show()
                3 -> if (!lib.setFolderVisible(fo.id, !fo.visible)) toast("At least one folder has to stay visible") else afterLibraryChange()
                4 -> { lib.moveFolder(fo.id, -1); afterLibraryChange() }
                5 -> { lib.moveFolder(fo.id, 1); afterLibraryChange() }
                6 -> askName("New subfolder in ${fo.name}", "") { n -> browse = lib.addFolder(n, fo.id).id; afterLibraryChange() }
                7 -> {
                    // Out one level, just after the folder it was in.
                    val par = lib.folderById(fo.parent)
                    if (par != null) {
                        val next = lib.children(par.parent).let { s -> s.getOrNull(s.indexOf(par) + 1)?.id }
                        lib.moveFolderTo(fo.id, par.parent, next); afterLibraryChange()
                    }
                }
                else -> if (item.itemId >= 10) { fo.sort = LookFolder.SORTS[item.itemId - 10].first; afterLibraryChange() }
            }
            true
        }
        pm.show()
    }

    private fun libCard(id: String?, name: String, recipe: Recipe): View {
        val calm = sel.isEmpty()
        val isA = calm && ab.a == id
        val isB = calm && lib.activeId == id && !(id == null && isA)
        val active = isA || isB
        val selected = id != null && id in sel
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(2f), dp(2f), dp(2f), dp(4f))
            background = Ui.rounded(0, dp(Ui.R_CONTROL).toFloat(), if (isB) Ui.ACCENT else if (isA) A_BLUE else 0, dp(2f))
            contentDescription = name + if (selected) ", selected" else ""
            setOnClickListener { cardTapped(id) }
            if (id != null) setOnLongClickListener {
                if (id in sel) sel.remove(id) else sel.add(id)
                buildLibrary(); true
            }
        }
        val wrap = FrameLayout(this)
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true
            background = Ui.rounded(Ui.stockColour(recipe.base), dp(6f).toFloat(), if (selected) Ui.ACCENT else 0, dp(2f))
        }
        wrap.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56f)))
        if (selected) wrap.addView(TextView(this).apply {
            text = "✓"; textSize = 12f; gravity = Gravity.CENTER; setTextColor(Ui.INK); background = Ui.rounded(Ui.ACCENT, dp(Ui.R_CONTROL).toFloat())
        }, FrameLayout.LayoutParams(dp(18f), dp(18f), Gravity.TOP or Gravity.END).apply { topMargin = dp(5f); marginEnd = dp(5f) })
        // A / B tags: which side of the compare the look is on.
        var tagX = dp(5f)
        for ((on, letter, col) in listOf(Triple(isA, "A", A_BLUE), Triple(isB, "B", Ui.ACCENT))) if (on) {
            val t = TextView(this).apply {
                text = letter; textSize = 10f; typeface = Ui.condensed; setTextColor(col); background = Ui.rounded(0xCC0E0D0C.toInt(), dp(4f).toFloat())
                setPadding(dp(4f), dp(1f), dp(4f), dp(1f))
            }
            wrap.addView(t, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply { setMargins(tagX, dp(5f), 0, 0) })
            tagX += dp(20f)
        }
        box.addView(wrap)
        box.addView(TextView(this).apply {
            text = name; textSize = 12f; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            breakStrategy = android.text.Layout.BREAK_STRATEGY_SIMPLE; hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
            setTextColor(if (isB) Ui.ACCENT else if (isA) A_BLUE else Ui.PAPER)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3f) })
        loadThumb(recipe, img)
        return box
    }

    private fun cardTapped(id: String?) {
        if (sel.isNotEmpty()) {
            if (id == null) return
            if (!sel.remove(id)) sel.add(id)
            buildLibrary(); return
        }
        // Double tap on the look being edited (side B) opens its recipe panels.
        val now = android.os.SystemClock.uptimeMillis()
        if (id != null && id == lib.activeId && ab.target == 'B' && now - lastTap < 350) { lastTap = 0; enterEdit(); return }
        lastTap = now
        // A single tap puts the look on the armed side; on B it becomes the look being edited, with the preview following at once.
        when (ab.place(id)) {
            AbState.Place.A -> { renderA(); refreshAb(); buildLibrary() }
            AbState.Place.SAME -> buildLibrary()
            AbState.Place.B -> confirmLeave { switchTo(id); ab.b = id; buildLibrary() }
        }
    }

    private fun enterEdit() { libMode = false; applyMode() }

    /** Swap the looks on A and B (B is the one you edit, so unsaved edits are asked about first). */
    private fun swap() {
        if (!ab.canSwap) { toast("No look can only be side A"); return }
        confirmLeave {
            if (ab.swap()) { switchTo(ab.b); renderA(); buildLibrary() }
        }
    }

    /** Names, targets and buttons of the A/B compare, the hint line and the photo button. */
    private fun refreshAb() {
        if (liveOn) refreshLive()
        if (!::labelA.isInitialized) return
        fun side(letter: String, col: Int, name: String): android.text.SpannableString {
            val t = android.text.SpannableString("$letter · ${Tr.t(name)} ▾")
            t.setSpan(android.text.style.ForegroundColorSpan(col), 0, 1, 0)
            return t
        }
        labelA.text = side("A", A_BLUE, ab.a?.let { lib.byId(it)?.name } ?: "No look")
        labelB.text = side("B", Ui.ACCENT, (lib.active?.name ?: "No look") + if (lib.modified) " •" else "")
        for ((v, armed) in listOf(labelA to (ab.target == 'A'), labelB to (ab.target == 'B'))) {
            v.background = Ui.rounded(0xD90E0D0C.toInt(), dp(Ui.R_CONTROL).toFloat(), if (armed && libMode) Ui.ACCENT else 0, dp(2f))
        }
        noLookBtn.visibility = if (ab.a != null) View.VISIBLE else View.GONE
        swapBtn.alpha = if (ab.canSwap) 1f else 0.45f
        modeBtn.text = ab.cmpLabel()
        split.mode = ab.cmp
        photoBtn.text = "Photo ▾ " + photoLabel()
        hintView.visibility = if (libMode) View.VISIBLE else View.GONE
        val side = if (ab.target == 'A') "A" else "B"
        hintView.text = android.text.SpannableString(Tr.t("Tapping a look puts it on side $side. The look you edit and save is always B.")).also {
            val at = it.lastIndexOf(" $side.") + 1
            it.setSpan(android.text.style.ForegroundColorSpan(if (ab.target == 'A') A_BLUE else Ui.ACCENT), at, at + 1, 0)
        }
    }

    private fun actionRow(f: LookFolder): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(12f), dp(8f), dp(12f), dp(14f)) }
        fun btn(label: String, enabled: Boolean = true, colour: Int = Ui.PAPER, fill: Int = Ui.CHIP, onClick: () -> Unit) {
            row.addView(TextView(this).apply {
                text = label; textSize = 13f; gravity = Gravity.CENTER; maxLines = 1; setTextColor(colour)
                ellipsize = android.text.TextUtils.TruncateAt.END
                background = Ui.rounded(fill, dp(Ui.R_CONTROL).toFloat()); alpha = if (enabled) 1f else 0.4f
                setOnClickListener { onClick() }
            }, LinearLayout.LayoutParams(0, dp(42f), 1f).apply { marginEnd = dp(6f) })
        }
        if (sel.isNotEmpty()) {
            val ids = sel.toList()
            btn("Share codes") { shareIds(ids) }
            if (lib.removeFromFolderAllowed(f)) btn("Remove") {
                val n = lib.removeFromFolder(ids, f.id); sel.clear(); toast("Removed $n from ${f.name}"); afterLibraryChange()
            }
            btn("Delete", colour = 0xFFF0A898.toInt()) { deleteIds(ids) }
            btn("Done") { sel.clear(); buildLibrary() }
        } else {
            val act = lib.active
            val none = act == null
            val pinned = act != null && lib.slotOf(act.id) >= 0
            btn("Edit", colour = Ui.INK, fill = Ui.ACCENT) { enterEdit() }
            if (act != null && !act.builtIn) btn("Rename") {
                askName("Rename look", act.name) { n -> lib.replace(act.id, name = n); afterLibraryChange() }
            }
            btn("Duplicate", !none) {
                if (act == null) { toast("Pick a look first"); return@btn }
                val e = lib.add(act.name + " copy", act.recipe)
                if (!f.builtIn) lib.addToFolder(f.id, e.id)
                toast("Duplicated “${act.name}”"); afterLibraryChange()
            }
            btn("Share", !none) { if (act == null) toast("Pick a look first") else shareIds(listOf(act.id)) }
            btn(if (pinned) "Unpin" else "Pin", !none) {
                if (act == null) { toast("Pick a look first"); return@btn }
                if (pinned) lib.unpin(act.id) else lib.pin(act.id)
                afterLibraryChange()
            }
        }
        (row.getChildAt(row.childCount - 1)?.layoutParams as? LinearLayout.LayoutParams)?.marginEnd = 0
        return row
    }

    private fun newFolder() {
        if (sel.isNotEmpty()) {
            val ids = sel.toList()
            askName("New folder", "Folder") { n -> val fo = lib.addFolderWith(n, ids); sel.clear(); browse = fo.id; toast("Added ${ids.size} to ${fo.name}"); afterLibraryChange() }
        } else askName("New folder", "") { n -> browse = lib.addFolder(n).id; afterLibraryChange() }
    }

    private fun deleteIds(ids: List<String>) {
        val saved = ids.filter { id -> lib.looks.any { it.id == id } }
        if (saved.isEmpty()) { toast("Film looks can't be deleted"); return }
        TrAlert(this)
            .setMessage(if (saved.size == 1) "Delete “${lib.byId(saved[0])?.name}”?" else "Delete ${saved.size} looks?")
            .setPositiveButton("Delete") { _, _ ->
                val n = lib.deleteLooks(saved); sel.clear(); toast("Deleted $n")
                afterLibraryChange(); render()
            }
            .setNegativeButton("Cancel", null).show()
    }

    /** One look: a dialog with its code; several: one line per look through the share sheet. Film looks can be shared too. */
    private fun shareIds(ids: List<String>) {
        val entries = ids.distinct().mapNotNull { lib.byId(it) }
        if (entries.isEmpty()) return
        val codes = entries.joinToString("\n") { Recipe.shareCode(it.name, it.recipe) }
        if (entries.size > 1) {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, codes), "Share looks"))
            return
        }
        val e = entries[0]
        val body = Ui.vstack(this, 10f).apply { setPadding(dp(20f), dp(8f), dp(20f), 0) }
        body.addView(TextView(this).apply {
            text = codes; textSize = 12f; setTextIsSelectable(true); typeface = android.graphics.Typeface.MONOSPACE
            setPadding(dp(10f), dp(10f), dp(10f), dp(10f)); background = Ui.rounded(0x14000000, dp(Ui.R_CONTROL).toFloat())
        })
        body.addView(TextView(this).apply { text = "Anyone with Safelight (or Spektra Cam) can import this with Import in the Look editor library."; textSize = 12f })
        TrAlert(this).setTitle("Share “${e.name}”").setView(body)
            .setPositiveButton("Copy") { _, _ ->
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Safelight look", codes))
                toast("Code copied")
            }
            .setNeutralButton("Send…") { _, _ ->
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "${e.name} — Safelight look\n$codes"), "Share look"))
            }
            .setNegativeButton("Close", null).show()
    }

    // ----- import -----

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val text = try { contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } } catch (e: Exception) { null }
        val fileName = try {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cur -> if (cur.moveToFirst()) cur.getString(0) else null }
        } catch (e: Exception) { null }
        if (text == null) toast("Couldn't read that file") else importCodes(text, importFolderName(fileName))
    }

    private fun askImport() {
        val clip = (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        val input = EditText(this).apply {
            setText(if (Recipe.codeStart(clip) >= 0) clip else ""); hint = "One code per line"
            minLines = 3; maxLines = 8; gravity = Gravity.TOP or Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        TrAlert(this).setTitle("Import looks")
            .setView(FrameLayout(this).apply { setPadding(dp(20f), dp(8f), dp(20f), 0); addView(input) })
            .setPositiveButton("Import") { _, _ -> importCodes(input.text.toString()) }
            .setNeutralButton("From file…") { _, _ -> pickFile.launch(arrayOf("text/plain")) }
            .setNegativeButton("Cancel", null).show()
    }

    /** Imports every code in [text] (one per line). A single look is just added; several are offered a new folder (sections → subfolders). */
    private fun importCodes(text: String, suggested: String = "Imported") {
        val res = Recipe.parseShareCodes(text, lib.looks.map { it.name })
        if (res.looks.isEmpty()) { toast("That isn't a Safelight look code. Codes start with sfl1: (or spk1:)"); return }
        val added = res.looks.map { (n, r) -> lib.add(n, r) }
        browse = LookFolder.MINE
        afterLibraryChange()
        toast(if (added.size == 1 && res.skipped == 0) "Added “${added[0].name}”" else "Imported ${added.size} looks (${res.skipped} skipped)")
        if (added.size > 1) {
            val input = EditText(this).apply { setText(Tr.t(suggested)); setSelection(text.length); setSingleLine() }
            val secs = res.sections.filterNotNull().distinctBy { it.lowercase() }
            TrAlert(this).setTitle("Put them in a new folder?")
                .apply { if (secs.isNotEmpty()) setMessage("Its sections become subfolders: ${secs.joinToString(", ")}.") }
                .setView(FrameLayout(this).apply { setPadding(dp(20f), dp(8f), dp(20f), 0); addView(input) })
                .setPositiveButton("Create folder") { _, _ ->
                    browse = lib.addImportFolder(input.text.toString().trim().ifEmpty { Tr.t("Imported") }, added.map { it.id }, res.sections).id; afterLibraryChange()
                }
                .setNegativeButton("No thanks", null).show()
        }
    }

    private var thumbSrc: Pair<String, Bitmap>? = null

    /** The selected reference photo rendered through [recipe], small (cached per photo and look); the base colour shows until it is ready. */
    private fun loadThumb(recipe: Recipe, into: ImageView) {
        val file = sample?.file ?: return
        val key = file.name + "|" + recipe.encode() + "|" + GlobalLook.key()
        thumbs[key]?.let { into.setImageBitmap(it); return }
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.Default) {
                thumbLock.withLock {
                    val src = thumbSrc?.takeIf { it.first == file.name }?.second
                        ?: store.thumbOf(file, 160)?.also { thumbSrc = file.name to it }
                        ?: return@withLock null
                    val px = Luts.render(this@LabActivity, src, recipe, 0f, cal, 4096, store.sampleEv(file), store.sampleDecode(file))
                    Bitmap.createBitmap(px, src.width, src.height, Bitmap.Config.ARGB_8888)
                }
            } ?: return@launch
            if (thumbs.size > 300) thumbs.clear()
            thumbs[key] = bmp
            into.setImageBitmap(bmp)
        }
    }

    // ---------- title / save ----------

    private fun refreshTitle() {
        titleView.text = (lib.active?.name ?: "No look") + if (lib.modified) "  •" else ""
        modeCaption.text = if (libMode) "LAB · LIBRARY" else "LAB · EDITING"
        backBtn.text = if (asTab) "✕" else "‹  Looks"
        ab.b = lib.activeId
        refreshAb()
        store.saveLibrary(lib)
    }

    private val asTab get() = intent.getBooleanExtra(EXTRA_AS_TAB, false)

    /** As Settings' Lab tab: another tab ([id]) or, with null, close Settings like its ✕. */
    private fun leaveTab(id: String?) {
        confirmLeave {
            store.saveLibrary(lib)
            setResult(RESULT_OK, Intent().putExtra(SettingsActivity.EXTRA_SECTION, id ?: SettingsActivity.CLOSE))
            finish()
            @Suppress("DEPRECATION") overridePendingTransition(0, 0)
        }
    }

    /** Back to Settings › Looks (where the Lab is opened from), after any unsaved edits are dealt with. */
    private fun leave() {
        if (asTab) { leaveTab(null); return }
        confirmLeave {
            store.saveLibrary(lib)
            if (!intent.getBooleanExtra(EXTRA_FROM_LOOKS, false) && !intent.getBooleanExtra(EXTRA_FROM_SHOOT, false))
                startActivity(Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, "looks").putExtra(SettingsActivity.EXTRA_SELECT, lib.activeId))
            finish()
        }
    }

    /**
     * Ask for a look name. If another look already has it: replace that look ([replace], when given),
     * keep both (this one gets "Name 2"), or pick another name.
     */
    private fun askFreeName(title: String, initial: String, except: String?, replace: ((LookEntry) -> Unit)?, done: (String) -> Unit) {
        askName(title, initial) { n ->
            val other = lib.byName(n, except) ?: return@askName done(n)
            val b = TrAlert(this).setTitle("“${other.name}” already exists")
                .setMessage(if (other.builtIn) "It's a film stock." + if (replace != null) " Replacing saves these settings to it; you can restore its default later." else "" else null)
                .setNegativeButton("Change name") { _, _ -> askFreeName(title, n, except, replace, done) }
                .setNeutralButton("Keep both") { _, _ -> done(Recipe.uniqueName(n, lib.names())) }
            if (replace != null) b.setPositiveButton("Replace") { _, _ -> replace(other) }
            b.show()
        }
    }

    private fun saveNew(initial: String, then: () -> Unit = {}) {
        askFreeName("New look", initial, null, replace = { other ->
            lib.replace(other.id, recipe = lib.working); lib.activeId = other.id; refreshTitle(); toast("Saved to “${other.name}”"); then()
        }) { n -> val e = lib.add(n, lib.working); lib.activeId = e.id; refreshTitle(); toast("Saved as “$n”"); then() }
    }

    /** Run [then] once unsaved edits to the current look are saved or discarded (or there are none). */
    private fun confirmLeave(then: () -> Unit) {
        if (!lib.modified) { then(); return }
        val act = lib.active
        val b = TrAlert(this)
            .setTitle("Unsaved changes")
            .setMessage("Your edits to “${act?.name ?: "No look"}” aren't saved.")
            .setNegativeButton("Discard") { _, _ -> then() }
            .setNeutralButton("Cancel", null)
        if (act != null) b.setPositiveButton("Save") { _, _ -> lib.replace(act.id, recipe = lib.working); then() }
        else b.setPositiveButton("Save as new…") { _, _ -> saveNew("My look", then) }
        b.show()
    }

    private fun switchTo(id: String?) {
        lib.activate(id)
        refreshTitle()
        selectTab(tab)
        render()
        toast(lib.active?.name ?: "No look")
    }

    private fun rename() {
        val act = lib.active?.takeIf { !it.builtIn } ?: run { Tr.toast(this, "Save as a new look to give it a name", Toast.LENGTH_SHORT).show(); return }
        askFreeName("Rename look", act.name, act.id, null) { n -> lib.replace(act.id, name = n); refreshTitle() }
    }

    private fun askName(title: String, initial: String, done: (String) -> Unit) {
        val input = EditText(this).apply { setText(Tr.t(initial)); setSelection(text.length); setSingleLine() }
        TrAlert(this).setTitle(title).setView(FrameLayout(this).apply {
            setPadding(dp(20f), dp(8f), dp(20f), 0); addView(input)
        }).setPositiveButton("OK") { _, _ -> input.text.toString().trim().takeIf { it.isNotEmpty() }?.let(done) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun saveMenu(anchor: View) {
        val pm = ThemedPopup(this, anchor)
        val act = lib.active
        if (act != null) pm.menu.add(0, 1, 0, "Save to “${act.name}”")
        pm.menu.add(0, 2, 0, "Save as new look…")
        if (act != null && !act.builtIn) pm.menu.add(0, 4, 0, "Rename “${act.name}”…")
        if (lib.modified) pm.menu.add(0, 3, 0, "Revert changes")
        if (act != null && act.builtIn && lib.filmChanged(act.id)) pm.menu.add(0, 5, 0, "Restore “${act.name}” default")
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> { lib.replace(act!!.id, recipe = lib.working); refreshTitle(); toast(if (act.builtIn) "Saved to ${act.name} · Restore default is in the Save menu" else "Saved") }
                2 -> saveNew(if (act == null) "My look" else Recipe.uniqueName(act.name, lib.names()))
                3 -> { lib.working = act?.recipe ?: Recipe.NONE; changed(); selectTab(tab) }
                4 -> rename()
                5 -> TrAlert(this).setTitle("Restore ${act!!.name}?").setMessage("Its saved settings go back to the built-in film stock.")
                    .setPositiveButton("Restore") { _, _ -> lib.restoreFilm(act.id); lib.working = lib.byId(act.id)!!.recipe; changed(); selectTab(tab); refreshTitle(); toast("${act.name} restored") }
                    .setNegativeButton("Cancel", null).show()
            }
            true
        }
        pm.show()
    }

    private fun toast(s: String) = Tr.toast(this, s, Toast.LENGTH_SHORT).show()

    // ---------- panels ----------

    private fun edit(f: (Recipe) -> Recipe) { lib.working = f(lib.working); changed() }
    private val saved get() = lib.active?.recipe ?: Recipe.NONE

    /** Undo for the colour mix (1.2.6): earlier (mix, hue) states of the look being edited, newest last. */
    private val mixUndo = MixUndo()

    private fun selectTab(i: Int) {
        // A different tab starts at the top; re-selecting the same tab (after an edit) keeps the scroll.
        if (i != tab && ::panelScroll.isInitialized) panelScroll.post { panelScroll.scrollTo(0, 0) }
        tab = i
        tabViews.forEachIndexed { j, t ->
            t.setTextColor(if (j == i) Ui.ACCENT else Ui.SOFT)
            t.background = if (j == i) android.graphics.drawable.LayerDrawable(arrayOf(
                android.graphics.drawable.ColorDrawable(0), android.graphics.drawable.ColorDrawable(Ui.ACCENT))).apply {
                setLayerInset(1, 0, dp(42f), 0, 0)
            } else null
        }
        if (i == 3 && !loupeOn) setLoupe(true)
        panel.removeAllViews()
        if (globalMode) { globalPanel(); return }
        if (essentials || lib.working.phone) { essentialsPanel(); return }
        when (i) {
            // 1.4.0 (film-realism phase 4): film controls first; the digital finishing tools live under Advanced.
            0 -> basePanel(); 1 -> developPanel(); 2 -> texturePanel(); 3 -> detailPanel(); else -> advancedPanel()
        }
    }

    private fun slider(name: String, min: Int, max: Int, v: Int, d: Int, fmt: ((Int) -> String)? = null, valueW: Float = 44f, set: (Recipe, Int) -> Recipe) =
        panel.addView(Ui.slider(this, name, min, max, v, d, fmt = fmt ?: { Ui.signed(it, min < 0) }, labelWidthDp = 104f, valueWidthDp = valueW) { x -> edit { set(it, x) } })

    private fun choice(name: String, names: List<String>, v: Int, set: (Recipe, Int) -> Recipe) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(Ui.label(this, name), LinearLayout.LayoutParams(dp(104f), ViewGroup.LayoutParams.WRAP_CONTENT))
        row.addView(Ui.segmented(this, names, v) { x -> edit { set(it, x) }; selectTab(tab) }, LinearLayout.LayoutParams(0, dp(44f), 1f))
        panel.addView(row)
    }

    private var globalMode = false
    private lateinit var scopeRow: LinearLayout
    private lateinit var tabStrip: android.widget.HorizontalScrollView

    /** "This look" (the tabs) or "Global adjustments" (on top of every film look). */
    private var essentials = true
    private lateinit var essRow: LinearLayout

    private fun buildEssRow() {
        essRow.removeAllViews()
        essRow.visibility = if (globalMode) View.GONE else View.VISIBLE
        tabStrip.visibility = if (globalMode || essentials) View.GONE else View.VISIBLE
        essRow.addView(Ui.segmented(this, listOf("Essentials", "Everything"), if (essentials) 0 else 1) { i ->
            essentials = i == 0
            getSharedPreferences("spektracam", MODE_PRIVATE).edit().putBoolean("labEssentials", essentials).apply()
            buildEssRow(); panelScroll.scrollTo(0, 0); selectTab(tab)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36f)))
    }

    /** 1.5.31: the film stock and the six sliders reached for most; everything else is unchanged under Everything. */
    private fun essentialsPanel() {
        val r = lib.working
        val stock = baseById(r.base)
        panel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f)); setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            addView(Ui.vstack(this@LabActivity).apply {
                addView(Ui.label(this@LabActivity, "Film stock", 11f, Ui.MUTED))
                addView(TextView(this@LabActivity).apply { text = if (stock.film) stock.name else Tr.t("Pick a film stock"); textSize = 15f; setTextColor(Ui.PAPER); maxLines = 1 })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(this@LabActivity).apply { text = "▾"; textSize = 16f; setTextColor(Ui.ACCENT_TEXT) })
            contentDescription = "Film stock: ${stock.name}. Tap to change"
            setOnClickListener { v ->
                val pm = ThemedPopup(this@LabActivity, v)
                FILM_BASES.forEachIndexed { i, b -> pm.menu.add(0, i, i, b.name + if (b.id == r.base) "  ✓" else "") }
                pm.setOnMenuItemClickListener { item -> lib.changeStock(FILM_BASES[item.itemId].id); changed(); selectTab(tab); true }
                pm.show()
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56f)).apply { bottomMargin = dp(10f) })
        if (r.phone) {
            panel.addView(Ui.label(this, "This look is the phone's own picture, so there is nothing to adjust. Pick a film stock to start from that instead.", 12f, Ui.SOFT))
            return
        }
        slider("Strength", 0, 100, r.strength, saved.strength, { "$it" }) { a, x -> a.copy(strength = x) }
        choice("Push / pull", listOf("−2", "−1", "Normal", "+1", "+2"), r.push + 2) { a, x -> a.copy(push = x - 2) }
        slider("Filter warmth", -10, 10, r.warmth, saved.warmth) { a, x -> a.copy(warmth = x) }
        slider("Contrast", -5, 5, r.contrast, saved.contrast) { a, x -> a.copy(contrast = x) }
        slider("Saturation", -5, 5, r.saturation, saved.saturation) { a, x -> a.copy(saturation = x) }
        slider("Grain", 0, 100, r.grain, saved.grain, { "$it" }) { a, x -> a.copy(grain = x) }
        panel.addView(Ui.label(this, "Everything else (tint, print filtration, halation, detail, colour mix, toning) is under Everything, unchanged.", 11f, Ui.MUTED).apply { setPadding(0, dp(8f), 0, 0) })
    }

    private fun buildScopeRow() {
        scopeRow.removeAllViews()
        scopeRow.addView(Ui.segmented(this, listOf("This look", "Global adjustments"), if (globalMode) 1 else 0) { i ->
            setGlobalMode(i == 1)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36f)))
    }

    /** 1.5.11: the header button follows the scope (Tom pressed Save after global changes): "Done" there, since they save as you move them. */
    private fun setGlobalMode(on: Boolean) {
        globalMode = on
        buildScopeRow()
        buildEssRow()
        saveBtn.text = Tr.t(if (globalMode) "Done" else "Save")
        saveBtn.contentDescription = if (globalMode) "Done: global adjustments are already saved" else "Save the look"
        selectTab(tab)
    }

    private fun leaveGlobal() {
        setGlobalMode(false)
        toast("Global adjustments saved. They apply to every film look.")
    }

    /**
     * 1.5.7: Global adjustments (GlobalLook) live in the Lab (Tom): on top of every film look, everywhere. They aren't part
     * of the look being edited, so they apply at once (no Save) and both sides of the compare show them.
     */
    private fun globalPanel() {
        panel.addView(TextView(this).apply {
            text = "Saved as you move them, no need to press anything. They act on top of every film look: viewfinder, photos and here. They aren't part of the look being edited; No look stays untouched."
            textSize = 12f; setTextColor(Ui.SOFT); setPadding(0, 0, 0, dp(8f))
        })
        for (sl in GlobalLook.SLIDERS) {
            val fmt: (Int) -> String = if (sl.key == "gExp") { v -> if (v == 0) "0" else Look.evLabel(v / 3f) } else if (sl.key == "gGrainPct") { v -> "$v%" } else { v -> Ui.signed(v) + (if (sl.unit == "%") "%" else "") }
            panel.addView(Ui.slider(this, sl.name, sl.min, sl.max, GlobalLook.value(sl), sl.default, fmt = fmt, labelWidthDp = 104f) { x ->
                GlobalLook.set(sl.key, x); refreshLive(); render(); renderA()
            })
        }
        panel.addView(Ui.chip(this, "Back to defaults", false) { GlobalLook.reset(); refreshLive(); render(); renderA(); selectTab(tab) }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.topMargin = dp(8f)
        })
    }

    /** Film stocks in two columns of equal, single-line buttons; Strength underneath. */
    private fun basePanel() {
        panel.addView(Ui.caps(this, "Film stock · spektrafilm").apply { setPadding(0, dp(4f), 0, dp(6f)) })
        if (!baseById(lib.working.base).film) panel.addView(Ui.label(this, "No film yet: pick a stock to start this look from.", 12f, Ui.SOFT).apply { setPadding(0, 0, 0, dp(8f)) })
        FILM_BASES.chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEachIndexed { i, b ->
                val on = lib.working.base == b.id
                row.addView(TextView(this).apply {
                    text = b.name; textSize = 14f; gravity = Gravity.CENTER; maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(Ui.PAPER)
                    background = Ui.rounded(if (on) Ui.SEL_FILL else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else 0, if (on) dp(1f) else 0)
                    setPadding(dp(8f), 0, dp(8f), 0)
                    contentDescription = b.name + if (on) ", selected" else ""
                    setOnClickListener { edit { it.copy(base = b.id) }; selectTab(0) }
                }, LinearLayout.LayoutParams(0, dp(44f), 1f).apply { if (i == 0) marginEnd = dp(8f) })
            }
            if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(8f) })
            panel.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8f) })
        }
        panel.addView(View(this), LinearLayout.LayoutParams(1, dp(6f)))
        slider("Strength", 0, 100, lib.working.strength, saved.strength, { "$it" }) { r, x -> r.copy(strength = x) }
    }

    private fun tonePanel() {
        val curve = ToneCurveView(this).apply { recipe = lib.working }
        panel.addView(curve, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(100f)).apply { bottomMargin = dp(6f) })
        val r = lib.working
        fun s(name: String, v: Int, d: Int, set: (Recipe, Int) -> Recipe) =
            panel.addView(Ui.slider(this, name, -5, 5, v, d, labelWidthDp = 104f) { x -> edit { set(it, x) }; curve.recipe = lib.working })
        s("Contrast", r.contrast, saved.contrast) { a, x -> a.copy(contrast = x) }
        s("Highlights", r.highlights, saved.highlights) { a, x -> a.copy(highlights = x) }
        s("Shadows", r.shadows, saved.shadows) { a, x -> a.copy(shadows = x) }
        panel.addView(Ui.slider(this, "Fade", 0, 20, r.fade / 5, saved.fade / 5, fmt = { "${it}%" }, labelWidthDp = 104f) { x -> edit { it.copy(fade = x * 5) }; curve.recipe = lib.working })
    }

    /** 1.4.0: what a photographer changes on film: development, the lab's print filtration, and the light it saw. */
    private fun developPanel() {
        val r = lib.working
        val two = baseById(r.base).film && r.base !in BW_STOCKS
        panel.addView(Ui.caps(this, "Development").apply { setPadding(0, dp(4f), 0, dp(6f)) })
        choice("Push / pull", listOf("−2", "−1", "Normal", "+1", "+2"), r.push + 2) { a, x -> a.copy(push = x - 2) }
        panel.addView(Ui.label(this, "Push: more contrast and grain, as a film developed longer. Pull: softer and finer.", 11f, Ui.MUTED).apply { setPadding(0, dp(2f), 0, dp(8f)) })
        // 1.5.181: how the film's layers see colour (FilmResponse): infrared, purple, turquoise, redscale.
        panel.addView(Ui.caps(this, "Colour response").apply { setPadding(0, dp(8f), 0, dp(6f)) })
        val resp = FilmResponse.KINDS[r.response]
        panel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f)); setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            addView(TextView(this@LabActivity).apply { text = Tr.t(resp.name); textSize = 15f; setTextColor(Ui.PAPER); maxLines = 1 }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(this@LabActivity).apply { text = "▾"; textSize = 16f; setTextColor(Ui.ACCENT_TEXT) })
            contentDescription = Tr.t("Colour response") + ": " + Tr.t(resp.name)
            setOnClickListener { v ->
                val pm = ThemedPopup(this@LabActivity, v)
                FilmResponse.KINDS.forEachIndexed { i, k -> pm.menu.add(0, i, i, Tr.t(k.name) + if (i == r.response) "  ✓" else "") }
                pm.setOnMenuItemClickListener { item -> edit { it.copy(response = item.itemId) }; selectTab(tab); true }
                pm.show()
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44f)))
        panel.addView(Ui.label(this, Tr.t(resp.note), 11f, Ui.MUTED).apply { setPadding(0, dp(4f), 0, dp(4f)) })
        if (r.response > 0) slider("Amount", 0, 100, r.responseAmount, saved.responseAmount, { "$it%" }) { a, x -> a.copy(responseAmount = x) }
        // 1.5.117: print paper (PAPERS): the same negative printed on another paper.
        val own = ownPaper(r.base)
        if (own != null) {
            panel.addView(Ui.caps(this, "Paper or scanner").apply { setPadding(0, dp(8f), 0, dp(6f)) })
            val cur = PAPERS.getOrNull(r.paper - 1) ?: own
            panel.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f)); setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
                addView(Ui.vstack(this@LabActivity).apply {
                    addView(Ui.label(this@LabActivity, if (cur.id in SCANNERS) "Scanned like a lab does" else "Printed on", 11f, Ui.MUTED))
                    addView(TextView(this@LabActivity).apply { text = Tr.t(cur.name) + if (cur.id == own.id) "  ·  " + Tr.t("the film's own") else ""; textSize = 15f; setTextColor(Ui.PAPER); maxLines = 1 })
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(TextView(this@LabActivity).apply { text = "▾"; textSize = 16f; setTextColor(Ui.ACCENT_TEXT) })
                contentDescription = "Paper: ${cur.name}. Tap to change"
                setOnClickListener { v ->
                    val pm = ThemedPopup(this@LabActivity, v)
                    PAPERS.forEachIndexed { i, p -> pm.menu.add(0, i, i, Tr.t(p.name) + (if (p.id == own.id) "  (" + Tr.t("the film's own") + ")" else "") + if (p.id == cur.id) "  ✓" else "") }
                    pm.setOnMenuItemClickListener { item -> val p = PAPERS[item.itemId]; edit { it.copy(paper = if (p.id == own.id) 0 else item.itemId + 1) }; selectTab(tab); true }
                    pm.show()
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56f)))
            panel.addView(Ui.label(this, Tr.t(cur.note), 11f, Ui.MUTED).apply { setPadding(0, dp(4f), 0, dp(8f)) })
        }
        panel.addView(Ui.caps(this, "Filters & process").apply { setPadding(0, dp(8f), 0, dp(6f)) })
        slider("Bleach bypass", 0, 100, r.bleach, saved.bleach, { if (it == 0) "Off" else "$it%" }) { a, x -> a.copy(bleach = x) }
        panel.addView(Ui.label(this, if (two) "Skips the bleach: the silver stays in the film with the dyes. Less colour, harder contrast, deeper blacks."
            else "Bleach bypass needs a colour film stock: a black-and-white image is silver already.", 11f, Ui.MUTED).apply { setPadding(0, dp(2f), 0, dp(8f)) })
        // 1.5.115: paper preflash (Lut.preflash).
        slider("Paper preflash", 0, 100, r.preflash, saved.preflash, { if (it == 0) "Off" else "$it%" }) { a, x -> a.copy(preflash = x) }
        panel.addView(Ui.label(this, "Flashes the paper with a little even light before printing: highlights print a touch greyer and keep their detail, shadows stay. A softer print.", 11f, Ui.MUTED).apply { setPadding(0, dp(2f), 0, dp(8f)) })
        // 1.5.116: scanner glare (Look.glare).
        slider("Scanner glare", 0, 100, r.glare, saved.glare, { if (it == 0) "Off" else "$it%" }) { a, x -> a.copy(glare = x) }
        panel.addView(Ui.label(this, "Stray light in the scanner or enlarger: a faint even veil that lifts the blacks and softens the deepest shadows.", 11f, Ui.MUTED).apply { setPadding(0, dp(2f), 0, dp(8f)) })
        // 1.5.83 (Tom): filters and grain type saved with this look. "Not saved" leaves the shoot screen's own setting.
        fun filter(name: String, v: Int, sv: Int, def: Int, set: (Recipe, Int) -> Recipe) {
            choice(name, listOf("Not saved", "Off", "On"), when { v < 0 -> 0; v == 0 -> 1; else -> 2 }) { a, x -> set(a, when (x) { 0 -> -1; 1 -> 0; else -> if (v > 0) v else def }) }
            if (v > 0) slider("Strength", 1, 100, v, if (sv > 0) sv else def, { "$it%" }) { a, x -> set(a, x) }
        }
        filter("Bloom filter", r.bloom, saved.bloom, 40) { a, x -> a.copy(bloom = x) }
        filter("Mist filter", r.mist, saved.mist, 35) { a, x -> a.copy(mist = x) }
        choice("Grain type", listOf("Not saved", "Fast", "Crystals"), r.grainType + 1) { a, x -> a.copy(grainType = x - 1) }
        // 1.5.84 (Tom): white balance with the look, as film is balanced for one light (Daylight, or Tungsten for T stocks).
        choice("White balance", listOf("Not saved", "Auto", "Daylight", "Tungsten", "Custom"), when (r.wb) { -1 -> 0; 0 -> 1; 1 -> 2; 4 -> 3; 6 -> 4; else -> 0 }) { a, x ->
            a.copy(wb = when (x) { 1 -> 0; 2 -> 1; 3 -> 4; 4 -> 6; else -> -1 }, wbKelvin = if (x == 4 && a.wbKelvin == 0) 5500 else a.wbKelvin) }
        // 1.5.85 (Tom): Custom = Kelvin and tint, shown only when chosen.
        if (r.wb == 6) {
            slider("Kelvin", 20, 120, (if (r.wbKelvin > 0) r.wbKelvin else 5500) / 100, (if (saved.wbKelvin > 0) saved.wbKelvin else 5500) / 100, { "${it * 100} K" }, 72f) { a, x -> a.copy(wbKelvin = x * 100) }
            slider("WB tint", -50, 50, r.wbTint, saved.wbTint) { a, x -> a.copy(wbTint = x) }
        }
        panel.addView(Ui.label(this, "Saved with this look: picking the look turns these on (or off). A tap on their Q menu tile changes them until you pick another look; • on the tile marks the look's own value. Crystals grain is for RAW photos. White balance Daylight or Tungsten keeps the film's own balance: a daylight film goes warm under lamps, a tungsten film blue in daylight.", 11f, Ui.MUTED).apply { setPadding(0, dp(2f), 0, dp(8f)) })
        panel.addView(Ui.caps(this, "Print filtration").apply { setPadding(0, dp(8f), 0, dp(6f)) })
        slider("Print warmth", -10, 10, r.printWarmth, saved.printWarmth) { a, x -> a.copy(printWarmth = x) }
        slider("Print tint", -10, 10, r.printTint, saved.printTint) { a, x -> a.copy(printTint = x) }
        panel.addView(Ui.label(this, if (two) "The lab's colour filters on the enlarger: they move the colour of the print, more in the mid-tones than in black and white."
            else "Print filtration needs a colour film stock; push and pull work on every film.", 11f, Ui.MUTED).apply { setPadding(0, dp(2f), 0, dp(8f)) })
        panel.addView(Ui.caps(this, "Light").apply { setPadding(0, dp(8f), 0, dp(6f)) })
        slider("Filter warmth", -10, 10, r.warmth, saved.warmth) { a, x -> a.copy(warmth = x) }
        slider("Filter tint", -10, 10, r.tint, saved.tint) { a, x -> a.copy(tint = x) }
        choice("Protect highlights", listOf("Off", "1 stop", "2 stops"), r.protect) { a, x -> a.copy(protect = x) }
    }

    /** 1.4.0: digital finishing (curve, fade, saturation, colour mix, toning). Off in the built-in film looks. */
    private fun advancedPanel() {
        panel.addView(Ui.label(this, "Digital finishing, applied after the film. The built-in film looks leave all of this at zero.", 11f, Ui.MUTED).apply { setPadding(0, dp(2f), 0, dp(8f)) })
        tonePanel()
        colourPanel()
    }

    /** One toning row: 12 colour dots to pick the hue, then an amount slider. */
    private fun toneRow(name: String, hue: Int, amount: Int, savedAmount: Int, setHue: (Recipe, Int) -> Recipe, setAmt: (Recipe, Int) -> Recipe) {
        panel.addView(Ui.label(this, name.uppercase(), 10f, Ui.MUTED).apply { setPadding(0, dp(4f), 0, dp(4f)) })
        val dots = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        for (i in 0 until 12) {
            val on = i == hue
            val col = android.graphics.Color.HSVToColor(floatArrayOf(i * 30f, 0.85f, 1f))
            dots.addView(View(this).apply {
                background = Ui.rounded(col, dp(Ui.R_CARD).toFloat(), if (on) Ui.PAPER else 0, if (on) dp(2f) else 0)
                alpha = if (on || amount > 0) 1f else 0.55f
                contentDescription = "$name tone ${MIX_NAMES[i]}" + if (on) ", selected" else ""
                setOnClickListener { edit { setHue(it, i) }; selectTab(tab) }
            }, LinearLayout.LayoutParams(0, dp(28f), 1f).apply { marginStart = dp(2f); marginEnd = dp(2f) })
        }
        panel.addView(dots, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36f)))
        slider("Amount", 0, 100, amount, savedAmount, { "$it" }) { a, x -> setAmt(a, x) }
    }

    private fun colourPanel() {
        val r = lib.working
        slider("Saturation", -5, 5, r.saturation, saved.saturation) { a, x -> a.copy(saturation = x) }
        panel.addView(Ui.caps(this, "Colour mix").apply { setPadding(0, dp(12f), 0, dp(6f)) })

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val sv = saved
        mixUndo.forLook(lib.activeId)
        val wheel = ColorWheelView(this).apply {
            values = r.mix.toIntArray(); hues = r.mixHue.toIntArray()
            savedValues = sv.mix.toIntArray(); savedHues = sv.mixHue.toIntArray()
        }
        val side = Ui.vstack(this, 6f).apply { setPadding(dp(14f), 0, 0, 0) }
        val nameV = TextView(this).apply { textSize = 14f; setTextColor(Ui.PAPER); typeface = android.graphics.Typeface.DEFAULT_BOLD }
        val savedV = TextView(this).apply { textSize = 10f; typeface = Ui.mono; setTextColor(Ui.MUTED) }
        val satV = TextView(this).apply { textSize = 15f; typeface = Ui.condensed; gravity = Gravity.CENTER }
        val hueV = TextView(this).apply { textSize = 12f; typeface = Ui.condensed; gravity = Gravity.CENTER; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        // Every colour at a glance (1.2.6): no need to touch the wheel to see what changed.
        val table = android.widget.GridLayout(this).apply { columnCount = 6 }
        val undoBtn = Ui.chip(this, "Undo", false, 32f) {}
        val oneBtn = Ui.chip(this, "This colour: saved", false, 32f) {}
        val allBtn = Ui.chip(this, "All: saved", false, 32f) {}
        val zeroBtn = Ui.chip(this, "All: 0", false, 32f) {}
        fun mixNow() = lib.working.mix to lib.working.mixHue
        fun cellText(i: Int): CharSequence {
            val v = lib.working.mix[i]; val h = lib.working.mixHue[i]
            return "S ${if (v == 0) "0" else Ui.signed(v)}\nH ${if (h == 0) "0" else Ui.signed(h)}"
        }
        lateinit var show: () -> Unit
        fun fillTable() {
            table.removeAllViews()
            for (i in 0 until 12) {
                val v = lib.working.mix[i]; val h = lib.working.mixHue[i]
                val diff = v != sv.mix[i] || h != sv.mixHue[i]
                val sel = i == wheel.selected
                table.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(2f), dp(4f), dp(2f), dp(4f))
                    background = Ui.rounded(if (sel) Ui.C3 else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (sel) Ui.PAPER else if (diff) Ui.ACCENT else Ui.LINE, dp(if (sel || diff) 1.5f else 1f))
                    addView(View(this@LabActivity).apply { background = Ui.rounded(android.graphics.Color.HSVToColor(floatArrayOf(i * 30f, 0.75f, 0.92f)), dp(5f).toFloat()) }, LinearLayout.LayoutParams(dp(10f), dp(10f)))
                    addView(TextView(this@LabActivity).apply {
                        text = cellText(i); textSize = 10f; typeface = Ui.mono; gravity = Gravity.CENTER; setLineSpacing(0f, 1.0f)
                        setTextColor(if (diff) Ui.ACCENT else if (v != 0 || h != 0) Ui.PAPER else Ui.MUTED)
                    })
                    contentDescription = "${MIX_NAMES[i]}: saturation ${Ui.signed(v)}, hue ${Ui.signed(h)}" + if (diff) ", changed" else ""
                    setOnClickListener { wheel.selected = i; show() }
                }, android.widget.GridLayout.LayoutParams(android.widget.GridLayout.spec(i / 6), android.widget.GridLayout.spec(i % 6, 1f)).apply { width = 0; setMargins(dp(2f), dp(2f), dp(2f), dp(2f)) })
            }
        }
        show = {
            val i = wheel.selected
            nameV.text = MIX_NAMES[i]
            val v = lib.working.mix[i]
            satV.text = Ui.signed(v); satV.setTextColor(if (v != sv.mix[i]) Ui.ACCENT else Ui.PAPER)
            val h = lib.working.mixHue[i]
            hueV.text = hueLabel(i, h); hueV.setTextColor(if (h != sv.mixHue[i]) Ui.ACCENT else Ui.PAPER)
            val changed = v != sv.mix[i] || h != sv.mixHue[i]
            savedV.text = if (changed) "saved: S ${Ui.signed(sv.mix[i])} · H ${Ui.signed(sv.mixHue[i])}" else "as saved"
            undoBtn.isEnabled = mixUndo.canUndo; undoBtn.alpha = if (mixUndo.canUndo) 1f else 0.4f
            oneBtn.isEnabled = changed; oneBtn.alpha = if (changed) 1f else 0.4f
            val anyChanged = lib.working.mix != sv.mix || lib.working.mixHue != sv.mixHue
            allBtn.isEnabled = anyChanged; allBtn.alpha = if (anyChanged) 1f else 0.4f
            val anySet = lib.working.mix.any { it != 0 } || lib.working.mixHue.any { it != 0 }
            zeroBtn.isEnabled = anySet; zeroBtn.alpha = if (anySet) 1f else 0.4f
            fillTable()
        }
        fun sync() { wheel.values = lib.working.mix.toIntArray(); wheel.hues = lib.working.mixHue.toIntArray(); show() }
        /** Every change goes through here: the state before it is kept for Undo. */
        fun change(m: List<Int>, h: List<Int>) {
            if (m == lib.working.mix && h == lib.working.mixHue) return
            mixUndo.push(mixNow())
            edit { it.copy(mix = m, mixHue = h) }; sync()
        }
        fun setSat(i: Int, v: Int) = change(lib.working.mix.toMutableList().also { m -> m[i] = v.coerceIn(-5, 5) }, lib.working.mixHue)
        fun setHue(i: Int, v: Int) = change(lib.working.mix, lib.working.mixHue.toMutableList().also { m -> m[i] = v.coerceIn(-5, 5) })
        fun restore(i: Int) = change(lib.working.mix.toMutableList().also { m -> m[i] = sv.mix[i] }, lib.working.mixHue.toMutableList().also { m -> m[i] = sv.mixHue[i] })
        wheel.onSelect = { show() }
        // A drag is one step for Undo: its starting state is kept once, then each move edits without adding more.
        wheel.onDragStart = { mixUndo.push(mixNow()) }
        wheel.onChange = { i, sat, hue ->
            edit { it.copy(mix = it.mix.toMutableList().also { m -> m[i] = sat }, mixHue = it.mixHue.toMutableList().also { m -> m[i] = hue }) }
            show()
        }
        wheel.onRestore = { i -> restore(i); toast("${MIX_NAMES[i]} back to saved") }
        undoBtn.setOnClickListener { mixUndo.pop()?.let { (m, h) -> edit { it.copy(mix = m, mixHue = h) }; sync() } }
        oneBtn.setOnClickListener { restore(wheel.selected) }
        allBtn.setOnClickListener { change(sv.mix, sv.mixHue) }
        zeroBtn.setOnClickListener { change(Recipe.ZERO_MIX, Recipe.ZERO_MIX) }
        fun stepRow(label: String, value: TextView, less: () -> Unit, more: () -> Unit): View {
            val box = Ui.vstack(this, 2f)
            box.addView(Ui.label(this, label.uppercase(), 10f, Ui.MUTED))
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            fun btn(t: String, d: String, f: () -> Unit) = Ui.chip(this, t, false, 36f) { f() }.apply {
                contentDescription = d; textSize = 16f; background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat())
                layoutParams = LinearLayout.LayoutParams(dp(36f), dp(36f))
            }
            line.addView(btn("−", "$label less", less))
            line.addView(value, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            line.addView(btn("+", "$label more", more))
            box.addView(line)
            return box
        }
        side.addView(nameV)
        side.addView(savedV)
        side.addView(stepRow("Saturation", satV, { setSat(wheel.selected, lib.working.mix[wheel.selected] - 1) }, { setSat(wheel.selected, lib.working.mix[wheel.selected] + 1) }))
        side.addView(stepRow("Hue", hueV, { setHue(wheel.selected, lib.working.mixHue[wheel.selected] - 1) }, { setHue(wheel.selected, lib.working.mixHue[wheel.selected] + 1) }))
        row.addView(wheel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f))
        row.addView(side, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        panel.addView(row)
        panel.addView(table, Ui.matchWrap().apply { topMargin = dp(8f) })
        panel.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            for ((k, b) in listOf(undoBtn, oneBtn, allBtn, zeroBtn).withIndex()) {
                b.textSize = 12f
                addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32f)).apply { if (k > 0) marginStart = dp(6f) })
            }
        }.let { android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(it) } }, Ui.matchWrap().apply { topMargin = dp(8f) })
        panel.addView(Ui.label(this, "Tap a dot or a box to pick a colour: tapping never changes it. To change one, hold its dot and drag: outward for stronger colour, inward to mute it, around the ring to shift its hue. The dashed ring means unchanged. Changed colours are orange in the boxes, and the dashed outline with hollow marks shows the look as saved. Double-tap a dot to put that colour back to saved.", 11f, Ui.MUTED).apply { setPadding(0, dp(8f), 0, 0) })
        show()

        panel.addView(Ui.caps(this, "Toning").apply { setPadding(0, dp(16f), 0, dp(2f)) })
        panel.addView(Ui.label(this, "Tints the film's darks and lights after the colour mix. Use it for sepia, blue or warm black-and-white.", 11f, Ui.MUTED).apply { setPadding(0, 0, 0, dp(6f)) })
        toneRow("Shadows", r.toneShadowHue, r.toneShadow, saved.toneShadow, { a, h -> a.copy(toneShadowHue = h) }, { a, v -> a.copy(toneShadow = v) })
        toneRow("Highlights", r.toneHighHue, r.toneHigh, saved.toneHigh, { a, h -> a.copy(toneHighHue = h) }, { a, v -> a.copy(toneHigh = v) })
        slider("Balance", -5, 5, r.toneBalance, saved.toneBalance) { a, x -> a.copy(toneBalance = x) }
    }

    private fun detailPanel() {
        val r = lib.working
        slider("Sharpening", 0, 100, r.sharpen, saved.sharpen, { "$it" }) { a, x -> a.copy(sharpen = x) }
        choice("Sharpening size", listOf("Fine", "Normal", "Wide"), r.sharpenSize) { a, x -> a.copy(sharpenSize = x) }
        slider("Noise reduction", 0, 10, r.nr, saved.nr, { "$it" }) { a, x -> a.copy(nr = x) }
        panel.addView(Ui.label(this, "Detail only shows at 100%: tap the photo to move the 100% view. Noise reduction works on RAW shots; samples are the phone's JPEGs, so it isn't visible here.", 11f, Ui.MUTED).apply { setPadding(0, dp(8f), 0, 0) })
    }

    private fun texturePanel() {
        val r = lib.working
        slider("Grain", 0, 100, r.grain, saved.grain, { "$it" }) { a, x -> a.copy(grain = x) }
        choice("Grain size", listOf("Fine", "Medium", "Coarse"), r.grainSize) { a, x -> a.copy(grainSize = x) }
        slider("Halation", 0, 100, r.halation, saved.halation, { "$it" }) { a, x -> a.copy(halation = x) }
        // 1.5.79: which film layer sits next to the base decides the glow's colour (Look.halInvert).
        choice("Halation layers", listOf("Film", "Inverted"), r.halationLayers) { a, x -> a.copy(halationLayers = x) }
        // 1.5.116: film edge effects (EdgeEffects).
        slider("Edge effects", 0, 100, r.edge, saved.edge, { if (it == 0) "Off" else "$it%" }) { a, x -> a.copy(edge = x) }
        panel.addView(Ui.label(this, "As the film develops, dense areas hold back development next to them: edges come out crisper, with a fine light and dark rim. Colour film stocks.", 11f, Ui.MUTED).apply { setPadding(0, dp(2f), 0, dp(8f)) })
        slider("Vignette", -50, 50, r.vignette, saved.vignette) { a, x -> a.copy(vignette = x) }
    }

    companion object {
        /** Start in the recipe panels instead of the library ("Edit in Look editor"). */
        const val EXTRA_EDIT = "edit"
        /** 1.5.24: shown as Settings' Lab tab (bottom bar, ✕ closes Settings). */
        const val EXTRA_AS_TAB = "asTab"
        /** Opened from Settings › Looks: going back just closes the Lab. */
        const val EXTRA_FROM_LOOKS = "fromLooks"
        /** Opened from the shoot screen (quick menu): going back returns there. */
        const val EXTRA_FROM_SHOOT = "fromShoot"
        /** 1.5.7: the Lab opens on the camera's view (Store.viewfinderFile) when that was the last source and it's this fresh. */
        const val PREF_CAMERA = "labCamera"
        /** 1.5.8: the Lab opens live when that was the last source. */
        const val PREF_LIVE = "labLive"
        const val CAMERA_FRESH_MS = 10 * 60_000L
        /** 1.5.4: open with the look picker showing. */
        const val EXTRA_PICK = "pick"
        private val SRGB: ColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        private const val LOUPE_PX = 480
        /** Side A's colour (the compare's left side). */
        const val A_BLUE = 0xFF8FB3C8.toInt()
        /** "+2 → Oranges" / "−1 → Magentas" / "±0": ±5 steps is one colour (30°) away. */
        fun hueLabel(i: Int, h: Int): String = when {
            h > 0 -> "+$h → ${MIX_NAMES[(i + 1) % 12]}"
            h < 0 -> "−${-h} → ${MIX_NAMES[(i + 11) % 12]}"
            else -> "±0"
        }
        val MIX_NAMES = listOf("Reds", "Oranges", "Yellows", "Limes", "Greens", "Teals", "Cyans", "Sky blues", "Blues", "Violets", "Magentas", "Pinks")
    }
}

/** Before (left) / after (right) with a draggable divider; a tap reports where, in image units. */
class SplitView(context: Context) : View(context) {
    var before: Bitmap? = null
        set(v) { field = v; postInvalidate() }
    var after: Bitmap? = null
        set(v) { field = v; postInvalidate() }
    var loupeMark: Pair<Float, Float>? = null
        set(v) { field = v; postInvalidate() }
    var onTap: (Float, Float) -> Unit = { _, _ -> }
    /** AbState.SPLIT (A left, B right), ONLY_A or ONLY_B. The A / B labels are real buttons drawn by the Lab above this view. */
    var mode = AbState.SPLIT
        set(v) { field = v; postInvalidate() }
    private var splitAt = 0.4f
    private var message: String? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.PAPER; strokeWidth = Ui.dp(context, 2f).toFloat() }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.PAPER }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.PAPER; textSize = Ui.dp(context, 10f).toFloat(); letterSpacing = 0.12f }
    private val tag = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xBF0E0D0C.toInt() }
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT; style = Paint.Style.STROKE; strokeWidth = Ui.dp(context, 1.5f).toFloat() }
    private val dst = RectF()
    private val arrow = Path()

    init { contentDescription = "Before and after. Drag to move the divider." }

    fun setMessage(m: String) { message = m; postInvalidate() }

    override fun onDraw(canvas: Canvas) {
        val a = after ?: before
        if (a == null) {
            message?.let {
                text.textSize = Ui.dp(context, 13f).toFloat(); text.letterSpacing = 0f
                val m = Tr.t(it)
                canvas.drawText(m, (width - text.measureText(m)) / 2f, height / 2f, text)
                text.textSize = Ui.dp(context, 10f).toFloat(); text.letterSpacing = 0.12f
            }
            return
        }
        val s = minOf(width / a.width.toFloat(), height / a.height.toFloat())
        val w = a.width * s; val h = a.height * s
        dst.set((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f)
        val b = before
        when (mode) {
            AbState.ONLY_A -> { canvas.drawBitmap(b ?: a, null, dst, paint); drawMark(canvas, w, h); return }
            AbState.ONLY_B -> { canvas.drawBitmap(a, null, dst, paint); drawMark(canvas, w, h); return }
        }
        canvas.drawBitmap(a, null, dst, paint)
        val x = dst.left + w * splitAt
        if (b != null && after != null) {
            canvas.save()
            canvas.clipRect(dst.left, dst.top, x, dst.bottom)
            canvas.drawBitmap(b, null, dst, paint)
            canvas.restore()
            canvas.drawLine(x, dst.top, x, dst.bottom, line)
            val r = Ui.dp(context, 14f).toFloat()
            canvas.drawCircle(x, dst.centerY(), r, knob)
            arrow.reset()
            val k = r * 0.45f
            arrow.moveTo(x - k * 1.6f, dst.centerY()); arrow.lineTo(x - k * 0.5f, dst.centerY() - k); arrow.lineTo(x - k * 0.5f, dst.centerY() + k); arrow.close()
            arrow.moveTo(x + k * 1.6f, dst.centerY()); arrow.lineTo(x + k * 0.5f, dst.centerY() - k); arrow.lineTo(x + k * 0.5f, dst.centerY() + k); arrow.close()
            tag.color = Ui.INK; canvas.drawPath(arrow, tag); tag.color = 0xBF0E0D0C.toInt()
        }
        drawMark(canvas, w, h)
    }

    private fun drawMark(canvas: Canvas, w: Float, h: Float) {
        loupeMark?.let { (u, v) ->
            val r = Ui.dp(context, 10f).toFloat()
            canvas.drawRect(dst.left + w * u - r, dst.top + h * v - r, dst.left + w * u + r, dst.top + h * v + r, mark)
        }
    }

    private var downX = 0f
    private var downY = 0f
    private var dragging = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (dst.width() <= 0f) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y
                dragging = mode == AbState.SPLIT && kotlin.math.abs(e.x - (dst.left + dst.width() * splitAt)) < Ui.dp(context, 40f)
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && mode == AbState.SPLIT && kotlin.math.abs(e.x - downX) > Ui.dp(context, 8f)) dragging = true
                if (dragging) { splitAt = ((e.x - dst.left) / dst.width()).coerceIn(0f, 1f); invalidate() }
            }
            MotionEvent.ACTION_UP -> {
                if (!dragging && kotlin.math.abs(e.x - downX) < Ui.dp(context, 8f) && kotlin.math.abs(e.y - downY) < Ui.dp(context, 8f)) {
                    onTap(((e.x - dst.left) / dst.width()).coerceIn(0f, 1f), ((e.y - dst.top) / dst.height()).coerceIn(0f, 1f))
                    performClick()
                }
                dragging = false
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}

/** The tone curve a recipe applies (protect → contrast → highlights/shadows), with the diagonal for reference. */
class ToneCurveView(context: Context) : View(context) {
    var recipe: Recipe = Recipe.NONE
        set(v) { field = v; invalidate() }
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.LINE; strokeWidth = 1.5f }
    private val diag = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ui.MUTED; strokeWidth = 2f; style = Paint.Style.STROKE
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(8f, 8f), 0f)
    }
    private val curve = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT; strokeWidth = Ui.dp(context, 2f).toFloat(); style = Paint.Style.STROKE }
    private val bg = Paint().apply { color = Ui.CARD }
    private val p = Path()

    init { contentDescription = "Tone curve" }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        c.drawRoundRect(0f, 0f, w, h, Ui.dp(context, 8f).toFloat(), Ui.dp(context, 8f).toFloat(), bg)
        for (k in 1..3) { c.drawLine(w * k / 4, 0f, w * k / 4, h, grid); c.drawLine(0f, h * k / 4, w, h * k / 4, grid) }
        c.drawLine(0f, h, w, 0f, diag)
        val lk = recipe.toLook(0f)
        p.reset()
        for (i in 0..64) {
            val x = i / 64f
            var y = Look.applyProtect(x, ((1 shl lk.protect.coerceIn(0, 2)) - 1).toFloat(), 0f)
            y = Look.applyContrast(y, lk.contrast)
            y = Look.applyCurve(y, lk.shadows, lk.highlights)
            y = Look.applyFade(y, lk.fade)
            if (i == 0) p.moveTo(0f, h * (1 - y)) else p.lineTo(w * x, h * (1 - y))
        }
        c.drawPath(p, curve)
    }

    private fun Double.pow(e: Double) = Math.pow(this, e)
}
