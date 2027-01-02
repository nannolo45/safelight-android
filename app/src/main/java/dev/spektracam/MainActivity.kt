package dev.spektracam

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.Rect
import android.view.PixelCopy
import android.os.Handler
import android.graphics.SurfaceTexture
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.random.Random

class MainActivity : ComponentActivity(), CameraController.Listener {

    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: FilmRenderer
    private lateinit var camera: CameraController
    private lateinit var lookName: TextView
    private lateinit var lookLabel: TextView
    private lateinit var tray: LinearLayout
    private lateinit var trayTitle: TextView
    private lateinit var trayContent: FrameLayout
    private lateinit var pinnedBar: LinearLayout
    /** The language this screen was built in (1.2.9). */
    private var trLang = "en"
    /** 1.5.128: the theme the screen was built in; a theme picked in Settings rebuilds it (the top plate kept the old one). */
    private var themeAtCreate = ""
    private lateinit var shutter: ImageButton
    private lateinit var developing: ProgressBar
    private lateinit var thumb: ImageView
    private lateinit var hint: TextView
    private lateinit var pad: FrameLayout
    private lateinit var lockBtn: LinearLayout
    /** Lock buttons on screen, repainted when a lock changes: view + which lock(s) it toggles (both · ae · af). */
    private val lockViews = ArrayList<Pair<View, String>>()
    /** The look that was active before "No look ↔ last look" switched it off (session only). */
    private var lastLookId: String? = null
    private lateinit var overlay: OverlayView

    private val store by lazy { Store(this) }
    private val prefs get() = store.prefs
    private lateinit var lib: LookLibrary

    private var surfaceTexture: SurfaceTexture? = null
    private var camInfo: CameraController.Info? = null
    private var front = false
    /** 1.5.71: the lens in use on this side ([Lenses]); null until the list is known. */
    private var lens: Lenses.Lens? = null
    private var deviceOrientation = 0
    private var orientationListener: OrientationEventListener? = null
    private var shutterValues = listOf<Pair<String, Long>>()   // label, ns
    private var isoValues = listOf<Int>()
    private var metered: Pair<Long, Int>? = null
    private var lastUri: Uri? = null
    private var resumed = false

    // Session-only camera state (not persisted): locks, the spot / focus point, the running self-timer.
    private var aeLock = false
    private var afLock = false
    private var spotU = 0.5f
    private var spotV = 0.5f
    private var focusU = 0.5f
    private var focusV = 0.5f
    private var timerJob: Job? = null
    /** Burst frames still to arrive; the shutter stays busy until they have. */
    private var burstLeft = 0
    private var burstSampled = false
    /** Night mode (1.1): the press whose frames are arriving and being merged. */
    private var night: NightSession? = null

    // Face / eye AF (0.9.5): detected faces, the face the user picked, the eye box from ML Kit.
    private var faces: List<FloatArray> = emptyList()
    private var noFaceFrames = 0
    private var pickU = -1f
    private var pickV = -1f
    /** A tapped focus point overrides face tracking until the camera drops it. */
    private var tapSuspended = false
    private var eyeBox: FloatArray? = null
    private var eyeAt = 0L
    private var eyeDetector: com.google.mlkit.vision.face.FaceDetector? = null
    private var eyeBusy = false
    private var eyeRunning = false
    private var eyeBmp: Bitmap? = null

    /** Exposure compensation in thirds of a stop (camera setting, not part of a look). */
    private var evThirds = 0
    private var awbIndex = 0
    /** 0 = auto, otherwise index+1 into shutterValues / isoValues. Not persisted, like a camera dial left on A. */
    private var shutterIdx = 0
    private var isoIdx = 0
    private var loadedBase: String? = null
    private var loadedFinish: String? = null
    private var loadedPaper = 0

    /** Open swipe menu (menu id) and the direction that opened it. */
    private var openMenu: String? = null
    private var openDir: Char? = null
    private var expSel = "ev"
    private var compareOn = false
    private val thumbCache = HashMap<String, Bitmap>()

    private val useRaw get() = prefs.getBoolean("useRaw", true)

    /** 1.5.69: the intro was opened from this screen; [askedAfterIntro] = the camera was asked for after it. */
    private var introShown = false
    private var askedAfterIntro = false

    private val requestPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) maybeStartCamera()
            else Tr.toast(this, "Camera permission is needed", Toast.LENGTH_LONG).show()
        }

    // ---------- look ----------

    // 1.5.149: while RAW viewfinder frames are still on screen there is no phone picture to show as it is.
    private fun look(): Look = (evThirds / 3f).let { ev -> store.withInfrared(if (renderer.rawInput) lib.working.simLook(ev) else lib.working.toLook(ev)) }

    // ---------- 1.5.149 (Tom): the Standard camera look: the phone's own processing ([Recipe.phone]) ----------

    /** The camera is open, and being reopened for / after the Standard camera look. */
    private var cameraUp = false
    private var phoneSwitching = false

    /** Whether the controls are shown for Standard camera ([QuickMenu.FILM_ONLY] unavailable). */
    private var phoneUi = false
    /** Why a control does nothing now ([QuickMenu.FILM_ONLY]). */
    private fun filmOnly(name: String) = flash(Tr.t("{0}: only with film looks. Standard camera is the phone's own picture.").replace("{0}", Tr.t(name)))

    /**
     * Hands exposure, white balance and picture to the phone while the Standard camera look is on, and takes them back
     * after it. The camera reopens for it (the RAW viewfinder has none of the phone's processing); not while recording or
     * during a series: [updateBusy] does it once that is over.
     */
    private fun syncPhoneLook() {
        val want = lib.working.phone
        renderer.phone = want
        // 1.5.165: the controls that only film looks use become unavailable, or come back with their settings.
        if (want != phoneUi) {
            phoneUi = want
            if (::uiHost.isInitialized) glView.post {
                cbarKey = null; refreshPinnedValues(); refreshOverlay()
                if (Controls.quickNum(openMenu) != null || openMenu in setOf("creative", "exp", "wb", "base")) refreshOpenMenu()
            }
        }
        if (!::camera.isInitialized) return
        camera.phoneEv = evThirds / 3f
        val busy = recorder != null || night != null || composite != null || burstLeft > 0
        if (!busy || !cameraUp) camera.phoneWanted = want
        if (!busy && cameraUp && !phoneSwitching && resumed && camera.phoneSession != want && surfaceTexture != null) {
            phoneSwitching = true; cameraUp = false
            reopenCamera()
        }
        syncQr()
    }
    private fun manualShutterNs(): Long? = if (shutterIdx == 0 || shutterValues.isEmpty()) null else shutterValues[(shutterIdx - 1).coerceIn(0, shutterValues.lastIndex)].second
    // 1.5.48 (Tom: like OM System, Live ND is a digital ND filter): with ND on the shutter speed is the effective one,
    // the light of 2^stops frames; the camera itself runs each frame that many times shorter.
    private fun ndN(): Int = if (store.creative == "nd" && !store.videoOn) 1 shl store.ndStops else 1
    private var ndApplied = 1
    private fun shutterList(info: CameraController.Info): List<Pair<String, Long>> =
        SHUTTERS.filter { it.second / ndN() in info.exposureRange[0]..info.exposureRange[1] }
    /** What the camera runs for the chosen shutter (the chosen one ÷ the ND's frames). */
    private fun cameraShutterNs(): Long? = manualShutterNs()?.let { s ->
        val r = camInfo?.exposureRange
        (s / ndN()).let { if (r != null) it.coerceIn(r[0], r[1]) else it }
    }
    /** Live ND as the photo will take it: (effective shutter, ISO) for the shutter / ISO readouts; null without ND. */
    private fun ndEffective(): Pair<Long, Int>? {
        val n = ndN(); if (n <= 1) return null
        val (e, i) = resolvedOrMetered() ?: return null
        val frame = if (manualShutterNs() != null) e to i
            else Creative.ndFrames(store.ndStops, e, i, camInfo?.isoRange?.get(0) ?: 100, camInfo?.exposureRange?.get(1) ?: 1_000_000_000L).first()
        return frame.first * n to frame.second
    }
    /** ND switched on/off or changed strength: new shutter list (keeping the chosen speed), camera and preview follow. */
    private fun syncNd() {
        val n = ndN()
        if (::renderer.isInitialized) renderer.motionAvg = n
        if (n == ndApplied || !::camera.isInitialized) return
        ndApplied = n
        val info = camInfo ?: return
        val keep = manualShutterNs()
        shutterValues = shutterList(info)
        if (keep != null) {
            val j = shutterValues.indexOfFirst { it.second == keep }
            shutterIdx = if (j >= 0) j + 1 else shutterValues.indices.minByOrNull { kotlin.math.abs(Math.log(shutterValues[it].second.toDouble() / keep)) }?.plus(1) ?: 0
        }
        camera.setManual(cameraShutterNs(), manualIso())
    }
    private fun manualIso(): Int? = if (isoIdx == 0 || isoValues.isEmpty()) null else isoValues[(isoIdx - 1).coerceIn(0, isoValues.lastIndex)]
    private fun resolvedOrMetered(): Pair<Long, Int>? = if (::camera.isInitialized) camera.resolvedManual() ?: metered else metered

    /** Auto values show the live metered exposure with an "A" prefix. */
    // 1.5.27: with the flash about to fire, auto values show the flash photo's own (F = planned for the flash).
    private fun flashPlanUi(): Pair<Long, Int>? = if (::camera.isInitialized && !store.videoOn) camera.flashPlan() else null
    private fun shutterText() = manualShutterNs()?.let { fmtShutter(it) } ?: ndEffective()?.let { "A " + fmtShutter(it.first) } ?: flashPlanUi()?.let { "F " + fmtShutter(it.first) } ?: metered?.let { "A " + fmtShutter(it.first) } ?: "Auto"
    private fun isoText() = manualIso()?.toString() ?: ndEffective()?.let { "A ${it.second}" } ?: flashPlanUi()?.let { "F ${it.second}" } ?: metered?.let { "A ${it.second}" } ?: "Auto"
    /** 1.5.154 (Tom): EV off zero, or a shutter speed / ISO off auto. */
    private fun setByHand(id: String) = when (id) { "ev" -> evThirds != 0; "shutter" -> manualShutterNs() != null; "iso" -> manualIso() != null; else -> false }
    private fun valueColour(id: String) = if (setByHand(id)) Ui.MANUAL else if (id == "shutter" || id == "iso") Ui.MUTED else Ui.PAPER
    /** Text and colour of an EV / shutter / ISO box; its caption (the box's first child) turns red with the value. */
    private fun showExposureValue(v: TextView?, id: String) {
        v ?: return
        v.text = when (id) { "ev" -> evText(); "shutter" -> shutterText(); else -> isoText() }
        v.setTextColor(valueColour(id))
        ((v.parent as? ViewGroup)?.getChildAt(0) as? TextView)?.takeIf { it !== v }?.setTextColor(if (setByHand(id)) Ui.MANUAL else Ui.MUTED)
    }
    private val expValueViews = HashMap<String, TextView>()
    private var lastMeterUi = 0L

    /** Horizontal scroll positions of the tray strips, kept across rebuilds (key = menu + strip). */
    private val stripScroll = HashMap<String, Int>()
    private fun keepStrip(key: String, strip: android.widget.HorizontalScrollView, selected: Int): android.widget.HorizontalScrollView {
        strip.setOnScrollChangeListener { _, x, _, _, _ -> stripScroll[key] = x }
        val saved = stripScroll[key]
        if (saved != null) strip.post { strip.scrollTo(saved, 0) } else scrollTo(strip, selected)
        return strip
    }
    private fun evText() = Look.evLabel(evThirds / 3f)

    /** Push the working look to the preview and refresh everything that shows it. */
    /** 1.5.83: the look whose process settings (bloom, mist, bleach bypass) are in force; another look drops the Q menu overrides. */
    private var procLookId: String? = "\u0000"
    /** 1.5.84: the look's saved white balance last applied (−1 none), so an edit in the Lab re-applies it. */
    private var procLookWb = "?"
    private fun syncLookProcess() {
        val fresh = lib.activeId != procLookId
        if (fresh) { procLookId = lib.activeId; if (GlobalLook.bleach() >= 0) GlobalLook.setBleach(-1) }
        val lw = lib.working.wb.coerceIn(-1, AWB_MODES.lastIndex)
        val key = "$lw/${lib.working.wbKelvin}/${lib.working.wbTint}"
        if (fresh || key != procLookWb) {
            procLookWb = key
            // The look's white balance; 1.5.91 (Tom): a look that saves none starts on Auto.
            val t = if (lw >= 0) lw else 0
            if (lw == CUSTOM_WB) { wbKelvin = lookKelvin(); wbTint = lib.working.wbTint }
            else { wbKelvin = prefs.getInt("wbK", 5500); wbTint = prefs.getInt("wbTint", 0) }
            setAwb(t, user = false)
        }
        val before = Store.lookProc
        Store.setLookProcess(lib.working, fresh)
        // 1.5.93 (Tom): picking a look brings nothing up: what it switches on doesn't count as "newly on" for the panels.
        if (fresh) cbarModeSeen = null
        if (fresh || before != Store.lookProc) { syncDiffuse(); syncGnd(); if (::overlay.isInitialized) refreshOverlay() }
    }

    /**
     * 1.5.84: white balance mode. A change by the photographer holds until another look is picked; a look without a
     * saved white balance starts on Auto (1.5.91).
     */
    private fun setAwb(i: Int, user: Boolean) {
        awbIndex = i.coerceIn(0, AWB_MODES.lastIndex)
        applyAwbToCamera()
        if (::renderer.isInitialized) renderer.autoWbOn = awbIndex == 0
        refreshPinnedValues()
    }
    /** 1.5.85: Custom white balance (Kelvin + tint), set by hand or by the look ([Recipe.wbKelvin], [Recipe.wbTint]). */
    private var wbKelvin = 5500
    private var wbTint = 0
    private fun lookKelvin() = lib.working.wbKelvin.let { if (it > 0) it else 5500 }
    private fun applyAwbToCamera() {
        if (!::camera.isInitialized) return
        val custom = awbIndex == CUSTOM_WB
        camera.manualWb = if (custom) floatArrayOf(wbKelvin.toFloat(), wbTint.toFloat()) else null
        camera.awbMode = if (custom) android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_AUTO else AWB_MODES[awbIndex].second
    }
    /** Kelvin / tint moved by hand: the photographer's own, unless the look saves a white balance (then until the next look). */
    private fun setCustomWb(k: Int, t: Int) {
        wbKelvin = k.coerceIn(2000, 12000); wbTint = t.coerceIn(-50, 50)
        wbBindLabel?.apply { text = wbBindText(); setTextColor(if (wbFromLook()) Ui.ACCENT else Ui.MUTED) }
        if (lib.working.wb < 0) prefs.edit().putInt("wbK", wbKelvin).putInt("wbTint", wbTint).apply()
        applyAwbToCamera(); refreshPinnedValues()
    }
    private fun wbLabel() = if (awbIndex == CUSTOM_WB) "$wbKelvin K" + (if (wbTint != 0) (if (wbTint > 0) " M" else " G") + kotlin.math.abs(wbTint) else "") else AWB_MODES[awbIndex].first
    private fun wbFromLook() = lib.working.wb >= 0 && lib.working.wb == awbIndex &&
        (awbIndex != CUSTOM_WB || (wbKelvin == lookKelvin() && wbTint == lib.working.wbTint))

    private var flashLookName: String? = null
    private fun lookChanged(save: Boolean = true) {
        syncLookProcess()
        // 1.5.171 (Tom): another look → the next flash photo pre-flashes again.
        if (::camera.isInitialized && "${lib.activeId}/${lib.working.base}".let { k -> k != flashLookName && run { flashLookName = k; true } }) { camera.forgetPreflash() }
        // 1.3.9: also when the film finish was changed in Settings.
        if (lib.working.base != loadedBase || Luts.finish != loadedFinish || lib.working.paper != loadedPaper) {
            loadedBase = lib.working.base
            loadedFinish = Luts.finish
            loadedPaper = lib.working.paper
            val id = lib.working.base; val pp = lib.working.paper
            lifecycleScope.launch { renderer.setLut(Luts.get(this@MainActivity, id, paper = pp)) }
        }
        syncPhoneLook()
        renderer.look = look()
        // 1.5.125: the live grain shaped like the photo's crystal grain when the photo will use it.
        lib.active?.recipe?.let { rc -> renderer.crystalStock = if (store.crystalGrain(rc)) rc.base else null; renderer.crystalBw = rc.base in BW_STOCKS }
        glView.requestRender()
        val act = lib.active
        val base = baseById(lib.working.base)
        lookLabel.text = if (act == null && !lib.modified) "NOTHING APPLIED" else if (base.film) "LOOK · " + base.name.uppercase() else "LOOK"
        lookName.text = (act?.name ?: "No look") + if (lib.modified) "  •" else ""
        if (::overlay.isInitialized) overlay.lookTitle = if (sideways()) lookName.text.toString() else null
        lookName.setTextColor(if (act == null && !lib.modified) topSoft() else topInk())
        if (save) store.saveLibrary(lib)
        refreshPinnedValues()
    }

    private fun editWorking(f: (Recipe) -> Recipe) {
        lib.working = f(lib.working)
        lookChanged()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        CrashLog.install(this)
        Updater.watch(this)  // 1.5.138: a held update prompt shows when Safelight comes back
        super.onCreate(savedInstanceState)
        // Leftovers of an app that was closed: photos whose saving was cut off, and RAW frames parked by builds before
        // 1.5.146. Listed here, before this process saves anything; whole saved photos are developed ([resumeShots]).
        if (DevelopJobs.firstStart()) {
            val old = ShotStore.unfinished(ShotStore.root(this)) + (cacheDir.listFiles { f -> f.name.startsWith("queued_") || f.name.startsWith("multi_") || f.name.startsWith("merge_") } ?: emptyArray())
            if (old.isNotEmpty()) Thread { old.forEach { it.deleteRecursively() } }.start()
        }
        Themes.apply(this, shoot = true)
        trLang = Tr.lang
        setContentView(R.layout.activity_main)
        themeAtCreate = Themes.current.id + "|" + Fonts.chosen + "|" + Themes.current.accent
        // 1.5.128: chrome-and-black bodies sit on pebble-grain leatherette.
        Ui.leather(this)?.let { findViewById<ViewGroup>(android.R.id.content).getChildAt(0).background = it }
        // 1.5.142: the window also reaches beside the camera cutout, so the screen flash can light that strip too.
        window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
        findViewById<ViewGroup>(android.R.id.content).let { it.background = CutoutStrip(it) }
        SystemBars.apply(this) { if (::pinnedBar.isInitialized) sizePreview() }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        store.seedBundledPacks(); store.updateBundledLooks(); store.defaultViews15205(); store.twoFingers15205(); lib = store.loadLibrary()
        store.migrateFlashTiles()
        DevelopJobs.takeOrders = takeOrders
        ComputerLink.onPhoto = onComputerPhoto
        evThirds = prefs.getInt("ev3", 0).coerceIn(-9, 9)
        awbIndex = prefs.getInt("awb2", prefs.getInt("p_awb", 0)).coerceIn(0, AWB_MODES.lastIndex)
        wbKelvin = prefs.getInt("wbK", 5500).coerceIn(2000, 12000); wbTint = prefs.getInt("wbTint", 0).coerceIn(-50, 50)

        glView = findViewById(R.id.preview)
        lookName = findViewById(R.id.lookName)
        lookLabel = findViewById(R.id.lookLabel)
        applyTopPlate()
        styleTopBar()
        tray = findViewById(R.id.tray)
        // 1.2.0: while a menu is open the live view shrinks into the space above it, so the whole frame stays visible.
        tray.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (v.visibility == View.VISIBLE) fitPreviewAbove(if (sideways()) 0 else (v.parent as View).height - v.top)
        }
        trayTitle = findViewById(R.id.trayTitle)
        trayContent = findViewById(R.id.trayContent)
        pinnedBar = findViewById(R.id.pinned)
        // 1.5.113 (Tom: use the empty space under the exposure boxes): spread the free height evenly: the same gap
        // above the boxes, between them and the shutter row, and under the shutter row.
        findViewById<View>(R.id.shutterRow).addOnLayoutChangeListener { row, _, _, _, _, _, _, _, _ -> balanceBottom(row) }
        shutter = findViewById(R.id.shutter)
        shutterRing = ShutterRing(this).also { (shutter.parent as FrameLayout).addView(it, (shutter.parent as FrameLayout).indexOfChild(shutter) + 1, FrameLayout.LayoutParams(dp(86f), dp(86f), Gravity.CENTER)) }
        developing = findViewById(R.id.developing)
        thumb = findViewById(R.id.thumb)
        addStrip()
        hint = findViewById(R.id.hint)
        pad = findViewById(R.id.pad)
        lockBtn = findViewById(R.id.lockBtn)
        overlay = OverlayView(this).also {
            it.previewRect = { renderer.previewRect }
            findViewById<FrameLayout>(R.id.previewFrame).addView(it, 1, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        // 1.5.33: the menus and hints sit in a layer that turns with the phone (sized to the preview, sideways when held so).
        uiHost = FrameLayout(this)
        findViewById<FrameLayout>(R.id.previewFrame).let { pf ->
            pf.addView(uiHost, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            for (v in listOf<View>(hint, tray)) { val lp = v.layoutParams; pf.removeView(v); uiHost.addView(v, lp) }
        }
        addVideoStrip()

        camera = CameraController(this, this)
        renderer = FilmRenderer(glView) { st ->
            surfaceTexture = st
            maybeStartCamera()
        }
        glView.setEGLContextClientVersion(3)
        glView.setEGLConfigChooser(FilmRenderer.configChooser())
        glView.preserveEGLContextOnPause = true
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY

        setupPreviewGestures()
        findViewById<TextView>(R.id.trayClose).setOnClickListener { closeMenu() }
        findViewById<View>(R.id.lookBox).setOnClickListener { toggleMenu("looks", 'u') }
        // 1.0.5: the Lab button lives in Settings › Looks.
        findViewById<TextView>(R.id.lab).visibility = View.GONE
        findViewById<ImageButton>(R.id.info).setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        shutter.setOnClickListener { shutterPressed() }
        // 1.5.122 (from the Unspektrawesome review): hold the shutter in video to record with exposure and white balance locked.
        shutter.setOnLongClickListener {
            if (!store.videoOn || recorder != null || camInfo == null) return@setOnLongClickListener false
            recLock = true
            setLocks(ae = true); camera.setAwbLock(true); renderer.holdWb = true; syncVideoHold()
            startRecording()
            if (recorder == null) releaseRecLock() else flash(Tr.t("Recording · exposure and colour locked"))
            true
        }
        findViewById<ImageButton>(R.id.flip).setOnClickListener { flipCamera() }
        thumb.setOnClickListener {
            if (quickShown != 0L) { openWhenReady = android.os.SystemClock.uptimeMillis(); flash("Still developing…") } else lastUri?.let { uri -> openInGallery(uri) }
        }
        // 1.5.188: hold the last photo to zoom into its grain, when that is switched on (Settings › Photo › Development).
        thumb.setOnLongClickListener {
            val uri = lastUri
            if (!GrainZoomActivity.on(this) || uri == null || quickShown != 0L) false else { GrainZoomActivity.open(this, uri); true }
        }

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val d = ((o + 45) / 90 * 90) % 360
                // A little past 45° before turning, so the controls don't flip back and forth at the edge.
                if (d == deviceOrientation || Math.abs(((o - deviceOrientation + 540) % 360) - 180) < 55) { pendingOrientation = -1; return }
                // 1.5.63 (Tom: the screen got stuck with the controls turned sideways): only turn once the new way has
                // held for a moment, so a phone tilted flat (sensor jumping between ways) can't start overlapping turns.
                val now = android.os.SystemClock.uptimeMillis()
                if (d != pendingOrientation) { pendingOrientation = d; pendingSince = now; return }
                if (now - pendingSince < ORIENT_SETTLE_MS) return
                pendingOrientation = -1
                deviceOrientation = d; applyUiRotation(true)
            }
        }

        // 1.5.161: fixes what counts as "new" for the walk of new features before setup marks itself done.
        WhatsNew.baseline(this)
        if (intent?.getBooleanExtra(WhatsNew.EXTRA, false) == true) WhatsNew.request(this)
        // 1.5.69: the first-run intro (IntroActivity) explains the screen and asks for the camera itself.
        if (IntroActivity.needed(this)) {
            introShown = true
            startActivity(Intent(this, IntroActivity::class.java))
        } else {
            if (!prefs.getBoolean("tutorial08", false)) {
                flash("Swipe the preview to open menus · tap to focus")
                prefs.edit().putBoolean("tutorial08", true).apply()
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                requestPermission.launch(Manifest.permission.CAMERA)
            }
        }
    }

    override fun onResume() {
        applyProcessingPrefs(prefs)
        Updater.quietCheck(this)  // 1.5.143: hourly, in the background; a new version only shows as a notification
        Ui.sliderButtons = prefs.getBoolean("sliderButtons", false)
        // 1.5.20: Settings may have re-trained the preview calibration.
        if (::renderer.isInitialized) renderer.calibration = loadCalibration()
        // 1.4.2: Settings › Auto white balance: "Camera's" = the phone's AWB; Natural / Neutral = our own (PhotoWb).
        if (::camera.isInitialized) {
            camera.flashBiasStops = prefs.getFloat("flashBias", 0f)
            val awbPref = prefs.getString("autoWb", "natural")
            camera.ownWbAllowed = awbPref != "camera"
            camera.ownWbKeep = if (awbPref == "neutral") 0f else PhotoWb.KEEP
        }
        super.onResume()
        resumed = true
        endRest(); touched()
        Themes.apply(this, shoot = true)
        // 1.2.9: the language was changed in Settings: build the screen again in it.
        if (Tr.lang != trLang || themeAtCreate != Themes.current.id + "|" + Fonts.chosen + "|" + Themes.current.accent) { recreate(); return }
        findViewById<TextView>(R.id.trayTitle)?.apply { setTextColor(Ui.ACCENT); letterSpacing = 0f; textSize = 14f; typeface = Fonts.sansSemi }
        shutter.background = shutterDrawable()
        // Lab, Looks and Settings edit the stored library and controls: reload them.
        lib = store.loadLibrary()
        applyAfSize()
        restoreLastThumb()
        applyDevelopLater()
        countNegatives()
        buildPinnedBar()
        buildPad()
        buildModeSwitch()
        applyUiRotation(false)
        sizePreview()
        glView.onResume()
        orientationListener?.enable()
        // 1.5.69: back from the intro without the camera allowed (skipped or declined there): ask once more.
        if (!askedAfterIntro && !IntroActivity.needed(this) && introShown &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            askedAfterIntro = true
            requestPermission.launch(Manifest.permission.CAMERA)
        }
        closeMenu()
        lookChanged(save = false)
        applyDisplay()
        refreshOverlay()
        maybeStartCamera()
        glView.removeCallbacks(watchTick)
        glView.postDelayed(watchTick, ViewfinderWatch.TICK_MS)
        applyFaceAf()
        setupDiag()
        watchMotion(true)
        calmDisplay()
        // 1.5.195: the waiting photos go on by themselves here ([applyDevelopLater]), each with the look and settings it was
        // shot with; under Develop later a tap on the reminder starts them.
        DevelopReminder.cancel(this)
        ComputerLink.start(this)
        if (intent?.getBooleanExtra(DevelopReminder.EXTRA, false) == true) { intent.removeExtra(DevelopReminder.EXTRA); if (store.developLater) developWaiting() }
    }

    // ---------- 1.5.134 (Tom: "guides the user after the setup to show them around the app"): the walk ----------

    private var tour: ShootTour? = null

    /** 1.5.161: the "New in Safelight" notification brings the camera to the front with this extra. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(WhatsNew.EXTRA, false)) { setIntent(intent); WhatsNew.request(this) }
        if (intent.getBooleanExtra(DevelopReminder.EXTRA, false)) setIntent(intent)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || tour != null || IntroActivity.needed(this)) return
        // After setup ("Show me around") or Settings › App: once the screen is ours again (no permission dialog over it).
        if (prefs.getBoolean(ShootTour.PREF_PENDING, false))
            window.decorView.postDelayed({ if (resumed && tour == null && hasWindowFocus()) startTour() }, 500)
        // 1.5.161 (Tom: a tour for each new feature, offered by a notification): the walk of new steps only.
        else if (prefs.getBoolean(WhatsNew.PENDING, false))
            window.decorView.postDelayed({ if (resumed && tour == null && hasWindowFocus()) startTour(onlyNew = true) }, 500)
        // Once per version, after an update brought steps the person hasn't seen: the notification that offers them.
        else WhatsNew.maybeNotify(this)
    }

    /** 1.5.187: the look the walk points at: the looks menu opens on it, marked, while the look in use stays as it is. */
    private var tourLook: String? = null
    private var tourStrip: List<String>? = null
    private val markedLook get() = tourLook ?: lib.activeId

    private fun showLookInTray(e: LookEntry) {
        endLookInTray()
        tourLook = e.id
        tourStrip = listOf(store.stripSet, store.stripLight, store.stripChroma)
        store.stripSet = LookTypes.subSet(LookTypes.kind(e)) ?: LookTypes.ANY; store.stripLight = LookTypes.ANY; store.stripChroma = LookTypes.ANY
        looksTop = false; looksQuery = null; stripDeck = false
        openMenu("looks", 'u')
    }

    private fun endLookInTray() {
        if (tourLook == null) return
        tourLook = null
        tourStrip?.let { (set, light, chroma) -> store.stripSet = set; store.stripLight = light; store.stripChroma = chroma }
        tourStrip = null
        closeMenu()
    }

    /** What one box does, in a line, for the walk. */
    private fun boxLine(id: String): String? = when (id) {
        "none" -> null
        "ev" -> "EV: brighter or darker. Tap to set it; tap twice for 0. Red while it isn't 0."
        "shutter" -> "S: shutter speed. A is automatic; tap to set it by hand, tap twice for automatic. Red while set by hand."
        "iso" -> "ISO: A is automatic; tap to set it by hand, tap twice for automatic. Red while set by hand."
        "wb" -> "WB: white balance, automatic or set by hand."
        "look" -> "LOOK: the look in use; tap for your looks."
        "strength" -> "STR: the look's base and strength."
        "disp" -> "DISP: changes what is shown over the view."
        "vformat" -> "VIDEO: size, frame rate and codec."
        "flash" -> if (store.videoOn) "LIGHT: the video light." else "FLASH: off, automatic or on."
        "mode" -> "Photo or video."
        "creative" -> "CREATIVE: Live ND, multi exposure, composite, HDR, focus stack."
        "lock" -> "AE/AF-L: locks exposure and focus."
        "ael" -> "AE-L: locks exposure."
        "afl" -> "AF-L: locks focus."
        "cycle" -> "Lock: each tap locks exposure, focus or both."
        "pad" -> "The keys: your four swipe menus as buttons."
        else -> Boxes.qBoxNum(id)?.let { k -> Tr.t("Q{0}: your quick menu of tiles ({1}).").replace("{0}", "$k").replace("{1}", store.quickName(k)) }
    }

    /** 1.5.168: the starting favourites (Store.START_FAVOURITES) as the walk's list: canister, name, a few words. */
    private fun startingLooks(): List<ShootTour.Row> {
        val words = listOf("Warm, soft colour. People, everyday light.", "Tungsten cinema film. Night, lamps, red glow.",
            "Grainy black and white. Street, strong light.", "Rich slide film. Sun and blue skies.", "Warm and faded. Golden hour.")
        return Store.START_FAVOURITES.mapIndexedNotNull { k, n ->
            val e = (if (n.startsWith(LookLibrary.FILM_PREFIX)) lib.byId(n) else lib.looks.firstOrNull { it.name == n }) ?: return@mapIndexedNotNull null
            ShootTour.Row(runCatching { Canister.drawable(e) }.getOrNull(), e.name, Tr.t(words[k]))
        }
    }

    /** Where the creative modes are on this person's screen, for the walk. */
    private fun creativeWhere(): String {
        val dirs = mapOf('u' to "Swipe up", 'r' to "Swipe right", 'd' to "Swipe down", 'l' to "Swipe left")
        dirs.entries.firstOrNull { store.dpad(it.key) == "creative" }?.let { return Tr.t("Open them: {0}.").replace("{0}", Tr.t(it.value)) }
        if ("creative" in store.boxesFor(store.videoOn)) return Tr.t("Open them with the CREATIVE box.")
        return Tr.t("Put them on a box or a swipe in Settings › Controls.")
    }

    /**
     * The walk. [onlyNew] (1.5.161): only the steps an update added that this person hasn't seen ([WhatsNew]), then
     * Settings' new steps if there are any.
     */
    fun startTour(onlyNew: Boolean = false) {
        if (tour != null || isFinishing) return
        prefs.edit().putBoolean(ShootTour.PREF_PENDING, false).putBoolean(WhatsNew.PENDING, false).apply()
        closeMenu()
        store.syncControls()
        val boxes = store.boxesFor(store.videoOn)
        val change = Tr.t("Change it: Settings › Controls › Your screen.")
        fun boxStep(title: String, id: String, view: () -> View?, part: String) = boxLine(id)?.let { line ->
            ShootTour.Step(title, Tr.t(line) + "\n" + change, target = view, part = part)
        }
        val steps = ArrayList<ShootTour.Step>()
        steps += ShootTour.Step("Your camera", "A walk around Safelight in five short parts. Skip any part, or end the tour at any step.")

        // Part 1: the look.
        val pLook = "The look"
        steps += ShootTour.Step("The look in use", "The film look on the picture now. Tap its name to open your looks.",
            target = { findViewById(R.id.lookBox) }, next = "Open the looks", onNext = { toggleMenu("looks", 'u') }, part = pLook)
        steps += if (store.looksLayout == "strip") ShootTour.Step("The film strip",
            "Swipe sideways through your looks and tap one to use it. Swipe up or down for the next view.",
            target = { tray }, onEnter = { if (openMenu != "looks") openMenu("looks", 'u') }, part = pLook)
            else ShootTour.Step("Your looks", "Tap a look to use it. Settings › Looks chooses film strip, grid, row or list.", target = { tray }, onLeave = { closeMenu() }, part = pLook)
        // 1.5.157 (Tom: "a little explainer about each [starting favourite] in the tutorial (also regarding favorites in general)").
        // 1.5.168 (Tom: "a bit too wall of text"): two sentences, then the starting looks as a list on their own step.
        steps += ShootTour.Step("Favourites",
            "The looks you reach for, first on the film strip. Hold any look to add it; hold a favourite to take it out.",
            target = { tray }, onEnter = { if (openMenu != "looks") openMenu("looks", 'u') }, part = pLook, key = "favourites")
        // Not in the walk of new steps (no key): the starting looks only matter on a new install.
        val starters = startingLooks()
        if (starters.isNotEmpty()) steps += ShootTour.Step("Starting favourites", "A new install starts with one of each kind:", part = pLook, rows = starters,
            onEnter = { closeMenu() })
        // 1.5.157 (Tom: "add the stock camera explainer in the tutorial"): the Standard camera look of 1.5.149–1.5.155.
        steps += ShootTour.Step("Standard camera",
            "The phone's own picture, no film. The RAW is still kept, so you can develop it later with any look. In photo mode it reads QR codes.",
            target = { findViewById(R.id.lookBox) }, onEnter = { closeMenu() }, part = pLook, key = "standard",
            rows = listOfNotNull(lib.byId("film:camera")?.let { e -> ShootTour.Row(runCatching { Canister.drawable(e) }.getOrNull(), e.name, Tr.t("In the Phone view of the film strip.")) }))
        steps += ShootTour.Step("Night and creative modes, natural look",
            "Night, HDR, Live ND and the other creative modes work with Standard camera too, and the photo keeps its natural look. On every lens.",
            target = { findViewById(R.id.lookBox) }, part = pLook, key = "phoneModes")
        steps += ShootTour.Step("Infrared and odd films",
            "Aerochrome turns leaves red, infrared film makes them white, LomoChrome Purple and Redscale go their own way: they are in the Infrared and odd films folder. The Infrared filter in the Creative menu does it on any look.",
            target = { findViewById(R.id.lookBox) }, part = pLook, key = "infrared")
        // 1.5.187 (Tom): new films, each shown at its place in the looks. Only in the walk of new steps.
        if (onlyNew) for ((name, line) in WhatsNew.NEW_LOOKS) {
            val key = WhatsNew.LOOK + name
            if (!WhatsNew.isNew(this, key)) continue
            val e = lib.looks.firstOrNull { it.name == name }
            if (e == null) { WhatsNew.markSeen(this, key); continue }   // deleted since
            steps += ShootTour.Step(Tr.t("New film: {0}").replace("{0}", name), line,
                target = { tray.findViewWithTag<View>("sel") }, onEnter = { showLookInTray(e) }, onLeave = { endLookInTray() }, part = pLook, key = key)
        }
        // 1.5.189: twelve new stocks, one step for all of them, shown at Tri-X 400.
        if (onlyNew && WhatsNew.isNew(this, "films15189")) lib.byId("film:trix400")?.let { e ->
            steps += ShootTour.Step("12 new films", "Tri-X 400, HP5 Plus, FP4 Plus, Delta 3200, T-Max 100, Acros 100, Velvia 50, Astia 100F, Kodachrome 25, Pro 160S, Superia 1600 and Portra 400VC now use each film's own data.",
                target = { tray.findViewWithTag<View>("sel") }, onEnter = { showLookInTray(e) }, onLeave = { endLookInTray() }, part = pLook, key = "films15189")
        }
        // 1.5.190: lab scanner looks, shown at one of them.
        if (onlyNew && WhatsNew.isNew(this, "labScans")) lib.byName("Portra 400 Frontier")?.let { e ->
            steps += ShootTour.Step("Lab scanner looks", "Eight looks finished like a lab scan instead of a paper print. Frontier style: vivid, deep blue-black shadows, golden skin. Noritsu style: softer, open shadows, peach skin. For any colour negative: Lab, Paper or scanner.",
                target = { tray.findViewWithTag<View>("sel") }, onEnter = { showLookInTray(e) }, onLeave = { endLookInTray() }, part = pLook, key = "labScans")
        }
        if (onlyNew) steps += ShootTour.Step("As bright as the original",
            "A RAW photo developed again with another look now comes out as bright as the photo you took, so your exposure setting isn't lost. In Settings › Photo › Files › Develop RAW photos; the switch is under Exposure.",
            target = { findViewById(R.id.thumb) }, part = pLook, key = "matchBrightness")
        steps += ShootTour.Step("Develop strip",
            "A bar under the picture shows the step a photo is at and how many wait. With Develop later (Settings › Photo › Development) they wait until you tap Develop now.",
            target = { findViewById(R.id.thumb) }, part = pLook, key = "developStrip")

        steps += ShootTour.Step("The lab",
            "Develop like film: with Develop later on, tap Lab beside the waiting photos. Tick some, choose their look, paper, white balance and exposure, do the same for the next ones, then develop them all in one go. Hold a photo to tick all up to it.",
            target = { findViewById(R.id.thumb) }, part = pLook, key = "photoLab")

        steps += ShootTour.Step("Quick develop for RAW videos",
            "With + RAW as the video codec, RAW videos wait in a bar on the video picture. Develop now develops them with the look you filmed with; Lab lets you choose another.",
            target = { findViewById(R.id.thumb) }, part = pLook, key = "quickVideo")

        steps += ShootTour.Step("Your gallery",
            "Tap your last photo: swipe sideways through your shots, up and down through the looks of one shot. Hold two looks against each other, develop a new one, or open all files of a shot. Safelight Gallery also has its own icon on the home screen.",
            target = { findViewById(R.id.thumb) }, part = pLook, key = "gallery")

        steps += ShootTour.Step("Zoom into the grain",
            "Go from your photo down to its film crystals, then turn them in 3D. It is heavy work for the phone, so it is off: switch it on in Settings › Photo › Development, then hold your last photo.",
            target = { findViewById(R.id.thumb) }, part = pLook, key = "grainZoom")

        // Part 2: every control, one at a time (Tom: "each element of the lower controls should be addressed individually").
        val pCtl = "The controls"
        val top = boxes.take(3).filter { it != "none" }
        top.forEachIndexed { k, id ->
            boxStep(listOf("First box", "Second box", "Third box")[k] + " · " + Tr.t("above the shutter"), id, { pinnedBar.getChildAt(k) }, pCtl)?.let { steps += it }
        }
        steps += ShootTour.Step(if (store.videoOn) "Record" else "The shutter",
            (if (store.videoOn) Tr.t("Tap to start and stop. Hold it to record with exposure and colour locked.")
            else Tr.t("Takes the photo. The volume keys take one too.")) + "\n" + Tr.t("Its sound and vibration, each on its own: Settings › Controls › Feel."),
            target = { shutter }, part = pCtl)
        steps += ShootTour.Step("Your last photo", "Tap it to open the photo. Photos are in Pictures/Safelight, RAW files in Documents/Safelight.", target = { thumb }, part = pCtl)
        boxStep("Left of the shutter", boxes[3], { boxL }, pCtl)?.let { steps += it }
        boxStep("Right of the shutter", boxes[4], { boxR }, pCtl)?.let { steps += it }
        boxStep("Far right", boxes.getOrElse(Boxes.SMALL) { "none" }, { boxE }, pCtl)?.let { steps += it }
        steps += ShootTour.Step("Lens", Tr.t("{0}: tap for the next lens, hold to pick one.").replace("{0}", lensBtn?.text?.toString() ?: "1×"),
            target = { lensBtn?.takeIf { it.visibility == View.VISIBLE } }, part = pCtl)
        steps += ShootTour.Step("Photo or video", "Photo and video each keep their own boxes and quick menus.",
            target = { modeSwitchTop }, part = pCtl)
        steps += ShootTour.Step("Flip", "Front or back camera. A two-finger swipe up or down does the same.", target = { findViewById(R.id.flip) }, part = pCtl)
        steps += ShootTour.Step("Settings", "Everything else, including how to change all of the above. The last part of this tour goes there.", target = { findViewById(R.id.info) }, part = pCtl)

        // Part 3: gestures.
        val pGest = "Gestures"
        val dirName = mapOf('u' to "up", 'r' to "right", 'd' to "down", 'l' to "left")
        steps += ShootTour.Step("Swipes on the view", "Swipe on the picture to open a menu. Change them in Settings › Controls › Gestures.",
            target = { findViewById(R.id.previewFrame) }, part = pGest,
            gestures = listOf('u', 'r', 'd', 'l').map { d -> ShootTour.Gesture(d, 1, Tr.t("Swipe ${dirName[d]}: {0}").replace("{0}", Tr.t(Controls.menuName(store.dpad(d))))) })
        steps += ShootTour.Step("Taps and two fingers", "Change them in Settings › Controls › Gestures.", target = { findViewById(R.id.previewFrame) }, part = pGest, gestures = listOf(
            ShootTour.Gesture('t', 1, Tr.t("Tap: focus and meter there")),
            ShootTour.Gesture('2', 1, Tr.t("Double-tap: {0}").replace("{0}", Tr.t(Controls.menuName(store.doubleTap)))),
            ShootTour.Gesture('r', 2, Tr.t("Two fingers sideways: {0}").replace("{0}", Tr.t(Controls.menuName(store.two('r'))))),
            ShootTour.Gesture('u', 2, Tr.t("Two fingers up or down: {0}").replace("{0}", Tr.t(Controls.menuName(store.two('u'))))),
        ), key = "twoFingers")

        // Part 4: exposure.
        steps += ShootTour.Step("Exposure and creative modes",
            Tr.t("Auto exposure protects highlights, like film. Min shutter stops it going too slow.") + "\n" + Tr.t("The creative modes:") + " " + creativeWhere(),
            part = "Exposure", rows = listOf(
                Triple(R.drawable.ic_cr_nd, "Live ND", "Long exposures in daylight."),
                Triple(R.drawable.ic_cr_multi, "Multi exposure", "Several frames in one."),
                Triple(R.drawable.ic_cr_hdr, "HDR bracket", "Bright and dark both kept."),
                Triple(R.drawable.ic_cr_comp, "Live composite", "Light trails and stars."),
                Triple(R.drawable.ic_cr_stack, "Focus stack", "Near and far both sharp."),
            ).map { (icon, name, line) -> ShootTour.Row(ContextCompat.getDrawable(this, icon), Tr.t(name), Tr.t(line), iconPad = 5f) })

        // Part 5: Settings has its own walk (SettingsActivity.startTour).
        steps += ShootTour.Step("Make it yours",
            "Controls, the app's look, your looks and developing again: the tour goes on in Settings.",
            next = "Open Settings", part = "Make it yours",
            onNext = { startActivity(Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_TOUR, true)) })
        if (onlyNew) {
            val fresh = steps.filter { WhatsNew.isNew(this, it.key) }
            val inSettings = WhatsNew.unseen(this).any { it.startsWith(WhatsNew.SETTINGS) }
            steps.clear()
            if (fresh.isEmpty() && !inSettings) { flash("Nothing new to show"); return }
            steps += ShootTour.Step("What's new", "A short tour of what's new. Settings › App & Tutorial shows it again.")
            steps += fresh.map { it.copy(part = "What's new") }
            if (inSettings) steps += ShootTour.Step("In Settings", "There is more new in Settings: the tour goes on there.", next = "Open Settings",
                onNext = { startActivity(Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_TOUR, true).putExtra(SettingsActivity.EXTRA_ONLY_NEW, true)) })
        }
        val host = findViewById<ViewGroup>(android.R.id.content)
        tour = ShootTour(this, steps) { tour = null }.also { it.start(host) }
    }

    // ---------- 1.3.4 diagnostics (Settings › More › Diagnostics) ----------
    private var diagPanel: LinearLayout? = null
    private val diagTick = object : Runnable {
        override fun run() {
            val p = diagPanel ?: return
            (p.getChildAt(0) as? TextView)?.text = camera.diagLast + "\n" + renderer.diagLine()
            p.postDelayed(this, 250)
        }
    }

    /** A panel over the top of the preview: live numbers, one switch per pipeline stage, and Save. */
    private fun setupDiag() {
        val frame = findViewById<FrameLayout>(R.id.previewFrame)
        diagPanel?.let { frame.removeView(it) }
        diagPanel = null
        // 1.3.7: hidden again (no menu entry); kept in the code for the next hunt. Turn on with prefs "diag" + DIAG_MENU.
        if (!(DIAG_MENU && prefs.getBoolean("diag", false))) {
            renderer.diagCalOff = false; renderer.diagNoDither = false; renderer.diagGainOne = false; renderer.diagRaw = false
            renderer.diagNoCurve = false
            return
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xB0000000.toInt())
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
        }
        panel.addView(TextView(this).apply { textSize = 11f; typeface = Ui.mono; setTextColor(0xFFFFFFFF.toInt()) })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun refreshChips() {
            row.removeAllViews()
            fun sw(label: String, on: Boolean, flip: () -> Unit) = row.addView(Ui.chip(this, label, on, 30f) { flip(); refreshChips(); glView.requestRender() })
            sw("Cal", !renderer.diagCalOff) { renderer.diagCalOff = !renderer.diagCalOff }
            sw("Curve", !renderer.diagNoCurve) { renderer.diagNoCurve = !renderer.diagNoCurve }
            sw("Dither", !renderer.diagNoDither) { renderer.diagNoDither = !renderer.diagNoDither }
            sw("AE", !renderer.diagGainOne) { renderer.diagGainOne = !renderer.diagGainOne }
            sw("Cam only", renderer.diagRaw) { renderer.diagRaw = !renderer.diagRaw }
            row.addView(Ui.chip(this, "Save", false, 30f) { saveDiag() })
        }
        refreshChips()
        panel.addView(Ui.strip(this, listOf(row)))
        frame.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, android.view.Gravity.TOP))
        diagPanel = panel
        panel.post(diagTick)
    }

    /** Camera frame + shown frame (PNG), both frame logs and the settings, in one zip in Documents/Safelight/Debug. */
    private fun saveDiag() {
        renderer.dumpRequest = { raw, shown ->
            val camLog = camera.frameLogCsv(); val glLog = renderer.frameLogCsv()
            val info = buildString {
                appendLine("Safelight $VERSION diagnostics")
                appendLine("stages: calibration ${!renderer.diagCalOff}, reported-curve decode ${!renderer.diagNoCurve}, dither ${!renderer.diagNoDither}, film exposure ${!renderer.diagGainOne}, camera only ${renderer.diagRaw}")
                appendLine("camera: ${camera.diagInfo()}")
                appendLine("neutral pipeline: $neutral · ${prefs.getString("neutralStatus", "?")}")
                appendLine("calibration key $calKey")
                for (k in listOf("caln8_back", "caln8_front", "vmatch1_back", "vmatch1_front")) appendLine("$k = ${prefs.getString(k, "none")}")
                appendLine("look: ${lib.active?.name ?: "none"} · ${lib.working}")
                appendLine("now: " + camera.diagLast + " | " + renderer.diagLine())
                appendLine("white balance: " + camera.wbDiag + " · look AutoWb ${"%.2f".format(renderer.autoWarm)}")
                appendLine("live meter: $liveDiag")
                appendLine("camera frame: " + darkStats(raw))
                appendLine("shown frame: " + darkStats(shown))
            }
            Thread {
                try {
                    val name = "SFL_diag_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".zip"
                    writeDocument(name, "application/zip", folder = "Documents/Safelight/Debug") { out ->
                        java.util.zip.ZipOutputStream(out).use { z ->
                            fun put(n: String, w: (java.io.OutputStream) -> Unit) { z.putNextEntry(java.util.zip.ZipEntry(n)); w(z); z.closeEntry() }
                            put("camera.png") { raw.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                            put("shown.png") { shown.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                            put("camera-frames.csv") { it.write(camLog.toByteArray()) }
                            put("preview-frames.csv") { it.write(glLog.toByteArray()) }
                            put("info.txt") { it.write(info.toByteArray()) }
                        }
                    }
                    runOnUiThread { flash("Saved Documents/Safelight/Debug/$name") }
                } catch (e: Exception) {
                    Log.w(TAG, "diag", e); runOnUiThread { flash("Diagnostics not saved: ${e.message}") }
                }
            }.start()
        }
        glView.requestRender()
    }

    // ---------- 1.5.194 (Tom: "drains the battery like crazy"): the camera rests when nobody uses it ----------

    /** The camera, the film on the live picture and the screen ran for as long as Safelight was open, also on a table. */
    private var resting = false
    private val powerLog by lazy { PowerLog(this) }
    private var restNote: TextView? = null
    private var lastUse = android.os.SystemClock.uptimeMillis()

    private fun inUse() = capturing || burstLeft > 0 || recorder != null || night != null || composite != null || timerJob != null || powerTest != null ||
        camera.inFlightCount > 0 || unsaved > 0 || (pending > 0 && !DevelopJobs.hold) || tour != null || screenTorchView != null

    // 1.5.195 (Tom: approximate the live picture more after a time without use): half the frames while nobody touches the
    // phone and it is held still or lies there; a touch or turning it brings them back at once.
    private var lastTouch = android.os.SystemClock.uptimeMillis()
    private var lastTurn = 0L
    private val motion = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) {
            val w = e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]
            if (w > TURN * TURN) { lastTurn = android.os.SystemClock.uptimeMillis(); applyViewRate() }
        }
        override fun onAccuracyChanged(s: android.hardware.Sensor?, a: Int) {}
    }
    private var motionOn = false
    private fun watchMotion(on: Boolean) {
        if (motionOn == on) return
        val sm = getSystemService(SENSOR_SERVICE) as? android.hardware.SensorManager ?: return
        motionOn = if (on) sm.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE)?.let { sm.registerListener(motion, it, android.hardware.SensorManager.SENSOR_DELAY_NORMAL) } ?: false
            else { sm.unregisterListener(motion); false }
    }
    private fun touched() {
        lastUse = android.os.SystemClock.uptimeMillis(); lastTouch = lastUse
        if (::camera.isInitialized) applyViewRate()
    }
    private fun viewIdle(now: Long) = now - maxOf(lastTouch, lastTurn) > SLOW_VIEW_MS && !store.videoOn && store.creative == "off" &&
        !capturing && burstLeft == 0 && night == null && composite == null && timerJob == null && tour == null

    private var heatTick = 0
    /** 1.5.199: fewer frames while nobody moves the phone ([ViewRate]). */
    private fun applyViewRate(now: Long = android.os.SystemClock.uptimeMillis()) {
        if (powerTest != null) return
        val fixed = store.videoOn || store.creative != "off" || store.drive == "night" || night != null || composite != null
        val idle = viewIdle(now)
        renderer.noNr = store.viewNoNr
        // The sensor itself slows only while nobody holds the phone: framing when hot, a press mustn't wait for a long frame.
        camera.setViewFps(ViewRate.pick(idle, thermalStatus, store.slowWhenHot, fixed), sensor = idle)
    }

    // 1.5.199: Camera info's battery test. Each part of the live picture is switched off in turn.
    private var powerTest: kotlinx.coroutines.Job? = null
    /** 1.5.200 (Tom: "include some progress bar"): what the test is doing and how far it is; then its result. */
    private inner class PowerCard : LinearLayout(this@MainActivity) {
        private val label = TextView(context).apply { textSize = 14f; typeface = Fonts.sansSemi; setTextColor(Ui.PAPER) }
        private val bar = android.widget.ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
        }
        init {
            orientation = VERTICAL; setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
            background = Ui.rounded(Ui.CHIP, dp(12f).toFloat(), Ui.ACCENT, dp(1f))
            addView(label); addView(bar, LayoutParams(LayoutParams.MATCH_PARENT, dp(14f)).apply { topMargin = dp(6f) })
            uiHost.addView(this, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
                .apply { topMargin = dp(56f); marginStart = dp(16f); marginEnd = dp(16f) })
            setOnClickListener { powerTest?.cancel() }
        }
        fun show(text: String, part: Float) { label.text = Tr.t(text) + "\n" + Tr.t("Tap here to stop"); bar.progress = Math.round(part * 100) }
        fun result(text: String) {
            bar.visibility = View.GONE
            label.text = Tr.t("Battery test done. Tap to copy the result.") + "\n\n" + text
            setOnClickListener {
                (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText("Safelight battery test", text))
                flash("Copied"); close()
            }
        }
        fun close() { (parent as? ViewGroup)?.removeView(this) }
    }
    private var powerCard: PowerCard? = null

    private fun dropNegative(c: Pair<Uri?, String>) {
        c.first?.let { try { contentResolver.delete(it, null, null) } catch (e: Exception) { Log.w(TAG, "test clip", e) } }
        if (c.second.isNotEmpty()) NegativeLook.dir(this).listFiles { f -> f.name.startsWith(c.second + ".") }?.forEach { it.delete() }
    }
    /** 1.5.212, battery test: develops the RAW clip just filmed, as the lab does, and deletes the result. Minutes of clip. */
    private suspend fun testDevelop(): Double {
        val (uri, name) = kotlinx.coroutines.withTimeout(15_000L) { (testNegClip ?: error("no RAW clip")).await() }
        checkNotNull(uri) { "no RAW clip" }
        val v = android.opengl.GLSurfaceView(this)
        val tex = CompletableDeferred<android.graphics.SurfaceTexture>()
        val r = FilmRenderer(v) { tex.complete(it) }
        v.setEGLContextClientVersion(3); v.setEGLConfigChooser(FilmRenderer.configChooser()); v.setZOrderMediaOverlay(true)
        v.setRenderer(r); v.renderMode = android.opengl.GLSurfaceView.RENDERMODE_WHEN_DIRTY
        r.forNegatives(!store.videoGrain)
        try {
            uiHost.addView(v, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, uiHost.height / 2, Gravity.CENTER))
            val dev = NegativeDeveloper(this, v, r, kotlinx.coroutines.withTimeout(5_000L) { tex.await() })
            dev.setLook(NegativeLook.of(this, name) ?: NegativeLook.now(store, lib))
            val res = kotlinx.coroutines.coroutineScope {
                val j = async { dev.run(uri, name, "test", encode = true, keep = false) }
                try { j.await() } catch (e: kotlinx.coroutines.CancellationException) { dev.cancel(); throw e }
            }
            check(res.done && res.frames > 0) { res.error ?: "stopped" }
            return res.frames / 60.0 / (testMode?.fps ?: 30)
        } finally { uiHost.removeView(v); r.release() }
    }

    /** 1.5.212, battery test: takes the next photo instead of the development queue. */
    private var testShot: CompletableDeferred<ShotStore.Job>? = null
    /** Takes [n] photos one after the other as the shutter does, develops them as they would be, and throws them away. */
    private suspend fun testPhotos(n: Int): Double {
        val tmp = java.io.File(cacheDir, "powertest")
        try {
            repeat(n) {
                val d = CompletableDeferred<ShotStore.Job>()
                testShot = d
                camera.capture(deviceOrientation, useRaw, android.os.SystemClock.uptimeMillis())
                val job = kotlinx.coroutines.withTimeout(15_000L) { d.await() }
                DevelopJobs.queue.withLock { withContext(Dispatchers.Default) {
                    val raw = job.shot.raw; val creator = job.shot.dng
                    val dir = ShotStore.write(tmp, job, if (raw != null && creator != null) { out -> CameraController.writeDng(creator, raw, out) } else null)
                    creator?.close(); job.shot.release()
                    val j = ShotStore.read(dir); val out = java.io.File(tmp, "photo.jpg"); val r = j.shot.raw
                    if (j.recipe.phone && j.shot.jpeg.isNotEmpty()) out.writeBytes(phoneFile(j.shot, optionsOf(j), j.look).first)
                    else {
                        val bm = if (r == null) ShotPicture.quick(this@MainActivity, j, 1) else {
                            val lk = j.look; val iso = j.shot.iso ?: 100
                            val res = ShotPicture.raw(r.also { it.take() }, j.shot, j.recipe, lk, lk.copy(grain = lk.grain * Look.isoGrain(iso.toFloat(), lk.filmIso)), Luts.get(this@MainActivity, j.recipe.base, j.p3, j.recipe.paper),
                                1, ShotPicture.sceneEv(j.shot, j.cond.fNumber), j.p3, j.cond.autoWb, j.cond.sensorOrientation, 1f, match = true, crystal = j.cond.crystal, drop = true, report = false)
                            if (!res.lumaSharpened) Sharpen.apply(res.pixels, res.width, res.height, lk.sharpen * Sharpen.isoScale(iso.toFloat()), lk.sharpenRadius)
                            ShotPicture.crop(ShotPicture.bitmap(res.pixels, res.width, res.height, j.p3), j.frameRatio)
                        }
                        out.outputStream().use { bm.compress(Bitmap.CompressFormat.JPEG, j.quality, it) }; bm.recycle()
                    }
                } }
            }
            return n.toDouble()
        } finally { testShot = null; withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { tmp.deleteRecursively() } }
    }

    /**
     * [video] (1.5.208, Tom: "does it test video as well?"): video mode and recording instead of photo mode; its clips are
     * deleted. Both tests open the camera both ways (RAW sensor and the phone's stream), and every line says which one ran.
     */
    private fun startPowerTest(video: Boolean) {
        if (powerTest != null) return
        fun refuse(log: String, say: String) { powerLog.saveTest(video, log); flash(say) }
        // Camera info always says what became of the test (Tom's first try was refused in video mode and left no trace).
        if (powerLog.charging) return refuse("not run, the phone was charging", "Unplug the charger first, then start the battery test again")
        if (recorder != null) return refuse("not run, a video was being recorded", "Stop recording first")
        if (video && VideoCaps.get(this, front, lens?.id).modes.isEmpty()) return refuse("not run, no video with this camera", "This camera can't record video")
        val wasVideo = store.videoOn
        val heat = { try { (getSystemService(POWER_SERVICE) as android.os.PowerManager).currentThermalStatus } catch (e: Exception) { -1 } }
        val wasBypass = renderer.bypass
        powerTest = lifecycleScope.launch {
            var h0 = heat()
            powerCard?.close()
            val card = PowerCard(); powerCard = card
            var finished = false
            val got = ArrayList<PowerTest.Line>()
            // 1.5.212: a film look and the Standard camera look are both measured, whichever is on. Nothing of it is saved.
            val wasId = lib.activeId; val wasLook = lib.working
            val film = if (!wasLook.phone) wasId to wasLook else LookLibrary.FILM_LOOKS.first().let { it.id to it.recipe }
            fun wear(id: String?, r: Recipe) {
                if (lib.activeId == id && lib.working == r) return
                lib.activeId = id; lib.working = r
                // The caller opens the camera for it.
                cameraUp = false; lookChanged(save = false)
            }
            fun back() {
                if (recorder != null) stopRecording()
                renderer.bypass = wasBypass; renderer.noNr = false; camera.testNoMatch = false; camera.setViewFps(ViewRate.FULL)
            }
            /** Opens the camera with the live picture from the RAW sensor or the phone's stream, after a clip has let go of it. */
            fun view(raw: Boolean, mode: VideoMode? = null, phone: Boolean = false, neg: Boolean = false) {
                back(); camera.testRaw = raw; testMode = mode; testNeg = neg
                glView.queueEvent { runOnUiThread { if (powerTest != null) { if (phone) LookLibrary.PHONE_ENTRY.let { wear(it.id, it.recipe) } else wear(film.first, film.second); reopenCamera(); viewWatch.arm(android.os.SystemClock.uptimeMillis()) } } }
            }
            try {
                // The photos waiting are developed first.
                powerLog.saveTest(video, "started, not finished")
                while (store.videoOn != video || camera.inVideo != video || !camera.running || pending > 0 || DevelopProgress.step != null || capturing || night != null || composite != null) {
                    card.show("The battery test starts when the photos are developed", 0f)
                    if (store.videoOn != video) { setVideo(video); closeMenu() }
                    delay(1000)
                }
                h0 = heat()
                camera.flashMode = "off"
                val open = PowerTest.OPEN_MS
                val off = PowerTest.Step("camera off, screen on") { back(); cameraUp = false; viewWatch.disarm(); camera.close() }
                val set = if (video) videoMode() else null
                val modes = if (video) VideoCaps.get(this@MainActivity, front, lens?.id).modes else emptyList()
                // The RAW sensor only does up to about 2K: with a larger format set, both sources are compared in 1080p (1.5.209).
                val small = if (set == null || camera.rawVideoFits(set)) null
                    else modes.firstOrNull { it.w == 1920 && it.h == 1080 && it.fps == set.fps && camera.rawVideoFits(it) } ?: modes.firstOrNull { it.w == 1920 && it.h == 1080 && camera.rawVideoFits(it) }
                val steps = if (video) {
                    val raw = prefs.getString("videoSource", "raw") != "phone"
                    val runs = if (set != null && small == null && camera.rawVideoFits(set)) listOf(set to raw, set to !raw)
                        else listOfNotNull(set?.let { it to false }, small?.let { it to true })
                    val std = runs.firstOrNull()?.first?.let { m -> listOf(
                        PowerTest.Step("${m.label} video mode, Standard camera", open) { view(false, m, phone = true) },
                        PowerTest.Step("${m.label} recording, Standard camera") { back(); startRecording(askMic = false) },
                    ) }.orEmpty()
                    val hd = modes.firstOrNull { it.w == 1920 && it.h == 1080 && it.fps == (set?.fps ?: 30) && camera.rawVideoFits(it) } ?: modes.firstOrNull { it.w == 1920 && it.h == 1080 && camera.rawVideoFits(it) }
                    runs.flatMapIndexed { i, (m, r) -> listOfNotNull(
                        PowerTest.Step("${m.label} video mode", open) { view(r, m) },
                        PowerTest.Step("${m.label} recording") { back(); startRecording(askMic = false) },
                        // How much of a recording is the film, and how much the camera and the encoder.
                        if (i == 0) PowerTest.Step("${m.label} recording without the film") { back(); renderer.bypass = true
                            // The clip before it must be finished first: the phone may not have two 4K encoders.
                            glView.postDelayed({ if (powerTest != null) startRecording(askMic = false) }, 1500L) } else null,
                    ) } + std + listOfNotNull(
                        // 1.5.212 (Tom: are development cycles counted?): the RAW negative, filmed and developed.
                        hd?.let { m -> PowerTest.Step("${m.label} HEVC + RAW video mode", open) { view(false, m, neg = true) } },
                        hd?.let { m -> PowerTest.Step("${m.label} HEVC + RAW recording") { back(); startRecording(askMic = false) } },
                        hd?.let { PowerTest.Step("developing that RAW clip, camera off", work = PowerTest.Work(30_000L, "minute of clip") { testDevelop() }) { back(); cameraUp = false; viewWatch.disarm(); camera.close() } },
                        // Drift of the phone itself, as in the photo test.
                        runs.firstOrNull()?.let { (m, r) -> PowerTest.Step("${m.label} video mode, once more", open) { view(r, m) } },
                        off,
                    )
                } else listOf(
                    PowerTest.Step("live picture", open) { view(false) },
                    PowerTest.Step("a photo with ${baseById(film.second.base).name}", work = PowerTest.Work(25_000L, "photo") { testPhotos(1) }) { back() },
                    PowerTest.Step("15 fps") { back(); camera.setViewFps(ViewRate.SLOW, sensor = true) },
                    PowerTest.Step("without noise cleaning") { back(); renderer.noNr = true },
                    PowerTest.Step("without noise cleaning and film") { back(); renderer.bypass = true },
                    PowerTest.Step("live picture from the RAW sensor", open) { view(true) },
                    PowerTest.Step("live picture, Standard camera", open) { view(false, phone = true) },
                    PowerTest.Step("photos, Standard camera", work = PowerTest.Work(8_000L, "photo") { testPhotos(3) }) { back() },
                    // Drift of the phone itself: the first and this one should agree.
                    PowerTest.Step("live picture, once more", open) { view(false) },
                    off,
                )
                val done = ArrayList<PowerTest.Step>()
                val total = PowerTest.length(steps); var spent = 0L
                val state = { if (!cameraUp) "" else camera.source + (recorder?.let { ", clip has ${Math.round(it.fileRate)} a second, film drawn at ${renderer.videoPercent} %" } ?: "") }
                val r = PowerTest.run(steps.map { s -> PowerTest.Step(s.name, s.settle, s.work) { done += s; s.on() } }, { powerLog.now() }, { renderer.framesDrawn }, state, wait = { ms ->
                    var left = ms
                    while (left > 0) {
                        card.show("Battery test ${done.size} of ${steps.size}: don't touch the phone", spent.toFloat() / total)
                        val d = minOf(left, 1000L); delay(d); left -= d; spent += d
                    }
                }) { got += it; powerLog.saveTest(video, "heat $h0, not finished\n" + PowerTest.text(got)) }
                val what = if (video) " · ${videoMode()?.label ?: "?"}, ${store.videoCodec}" else ""
                powerLog.saveTest(video, "heat $h0 at the start, ${heat()} at the end$what\n" + PowerTest.text(r))
                finished = true
                card.result(powerLog.test(video))
            } finally {
                back(); camera.testRaw = null; testMode = null; testNeg = false; testShot = null
                testNegClip?.let { d -> testNegClip = null; DevelopJobs.scope.launch(Dispatchers.IO) { kotlinx.coroutines.withTimeoutOrNull(15_000L) { d.await() }?.let { dropNegative(it) } } }
                wear(wasId, wasLook); syncFlash()
                powerTest = null
                if (!finished) { card.close(); flash("Battery test stopped") }
                if (store.videoOn != wasVideo) { setVideo(wasVideo); closeMenu() }
                lastUse = android.os.SystemClock.uptimeMillis()
                // After a clip has let go of the camera's picture.
                glView.queueEvent { runOnUiThread { if (resumed) { reopenCamera(); viewWatch.arm(android.os.SystemClock.uptimeMillis()) } } }
                applyViewRate()
            }
        }
    }

    /** Camera off; the screen may go dark after the phone's own time. */
    private fun rest() {
        if (resting) return
        resting = true
        stopEyeLoop(); cameraUp = false; syncQr(); viewWatch.disarm()
        overlay.resumed = false
        watchMotion(false)
        camera.close()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val t = TextView(this).apply {
            text = Tr.t("Camera paused to save battery. Tap to continue."); gravity = Gravity.CENTER; textSize = 16f; typeface = Fonts.sansSemi
            setTextColor(Ui.PAPER); setBackgroundColor(0xCC000000.toInt()); setPadding(dp(32f), 0, dp(32f), 0)
        }
        restNote = t
        uiHost.addView(t, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    /** Back to normal; the camera itself is started by the caller. */
    private fun endRest() {
        lastUse = android.os.SystemClock.uptimeMillis()
        if (!resting) return
        resting = false
        restNote?.let { uiHost.removeView(it) }; restNote = null
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun wake() {
        endRest()
        watchMotion(resumed)
        overlay.resumed = resumed
        maybeStartCamera()
        applyFaceAf()
    }

    /** The touch that wakes the camera does nothing else. */
    private var wakeTouch = false
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        touched()
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) { wakeTouch = resting; if (resting) wake() }
        return if (wakeTouch) true else super.dispatchTouchEvent(ev)
    }

    override fun onPause() {
        powerTest?.cancel(); powerLog.save()
        endScreenFlash()
        watchMotion(false)
        if (unsaved > 0 || ShotStore.list(ShotStore.root(this)).isNotEmpty()) DevelopReminder.schedule(this)
        ComputerLink.schedule(this)
        resumed = false; syncScreenTorch()
        cameraUp = false; phoneSwitching = false; syncQr()
        viewWatch.disarm(); viewRepair = false; glView.removeCallbacks(watchTick)
        resumed = false
        stopRecording()
        cancelTimer()
        composite?.let { stopComposite(it, now = true) }
        aeLock = false; afLock = false
        applyDisplay()
        stopEyeLoop()
        clearTracking()
        orientationListener?.disable()
        matcher.save()
        camera.close()
        glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        if (DevelopJobs.takeOrders === takeOrders) DevelopJobs.takeOrders = null
        if (ComputerLink.onPhoto === onComputerPhoto) ComputerLink.onPhoto = null
        shutterSound?.release(); shutterSound = null
        eyeDetector?.close()
        matcher.release()
        camera.release()
        renderer.release()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        touched()
        if (resting && (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP)) { wake(); return true }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event?.repeatCount == 0) shutterPressed()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Back closes an open menu first")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        // 1.5.134: Back during the walk ends the walk (and closes what it opened).
        tour?.let { it.end(); return }
        if (openMenu != null) closeMenu() else super.onBackPressed()
    }

    // ---------- CameraController.Listener ----------

    override fun onPreviewSize(width: Int, height: Int) = renderer.setBufferSize(width, height)
    override fun onRawViewfinder(on: Boolean) {
        renderer.rawInput = on
        // The camera may change its source while a clip runs: the clip's band of the 4:3 RAW frame, or all of the phone's 16:9 one.
        if (recorder != null && negRecorder == null) recMode?.let { m -> val c = if (on) rawVideoCrop(m) else 0f; glView.queueEvent { if (renderer.recording) renderer.recordCrop = c } }
        // 1.5.206: the phone's stream is shown as the RAW would be; without RAW photos it stays like the phone's own pictures.
        matcher.open(!on && !camera.phoneSession && (camera.matching || camera.inVideo), camera.matching, front, lens?.takeIf { !it.isMain }?.key)
        renderer.look = look()
    }
    private val matcher by lazy { ViewMatcher(prefs, renderer, camera) }
    override fun onReopen() { reopenCamera() }
    /** Share cut from each end of the 4:3 RAW frame's short side for a video of [m]'s shape (16:9 → 0.125). */
    private fun rawVideoCrop(m: VideoMode): Float {
        val kept = 4f * minOf(m.w, m.h) / (3f * maxOf(m.w, m.h))
        return ((1f - kept) / 2f).coerceIn(0f, 0.45f)
    }

    // 1.3.7: always (the setting is gone): no vendor scene modes or effects; the tone curve is undone per frame (CamDecode).
    private val neutral get() = true
    /** Calibration is kept separately per camera and per pipeline (neutral vs Oppo's rendering). */
    // 1.3.6: "4" — fits up to 1.3.5 were made from frames decoded with the wrong curve; start again.
    // 1.3.16: caln6_. The caln5_ data was learned partly from 1.3.11–1.3.12 RAW photos, whose development subtracted
    // a bogus "flare" in dark scenes (yellow, too bright): the preview was being trained towards that.
    // 1.5.20: caln7_. Learned from the live preview (CalibrationSet), not from the phone's still JPEG.
    // 1.5.206: caln8_. Since 1.5.115 the preview picture was often the RAW viewfinder's, in its log curve, read as the phone's.
    // 1.5.71: each lens learns its own (another lens has another sensor); the main cameras keep their old keys.
    private val calKey get() = (if (neutral) "caln8_" else "cal7_") + (if (front) "front" else "back") +
        (lens?.takeIf { !it.isMain }?.let { "_" + it.key } ?: "")
    private fun loadCalibration() = Calibration.parse(prefs.getString(calKey, null))

    override fun onOpened(info: CameraController.Info) {
        camInfo = info
        cameraUp = true
        phoneSwitching = false
        // 1.5.71: some ultra-wides and macros take no manual shutter or ISO.
        if (!info.manualSensor && (manualShutterNs() != null || manualIso() != null)) flash("This lens keeps its own auto exposure")
        syncScreenTorch()
        syncFlash()
        renderer.calibration = loadCalibration()
        glView.requestRender()
        shutterValues = shutterList(info)
        ndApplied = ndN()
        isoValues = ISOS.filter { it in info.isoRange[0]..info.isoRange[1] }
        shutterIdx = shutterIdx.coerceIn(0, shutterValues.size)
        isoIdx = isoIdx.coerceIn(0, isoValues.size)
        camera.setManual(cameraShutterNs(), manualIso())
        applyAwbToCamera()
        renderer.autoWbOn = awbIndex == 0
        // Stored focus / metering settings take effect as soon as the camera is up.
        camera.setMetering(meteringEff(), spotU, spotV)
        camera.setMinShutter(store.minShutter)
        camera.setFocusMode(focusModeEff(), FocusScale.diopters(store.focusPos, info.minFocusDiopters))
        camera.setAeLock(aeLock)
        camera.setAfLock(afLock)
        renderer.peaking = store.peaking && focusModeEff() == "manual"
        renderer.clipping = store.clipping
        lookChanged(save = false)
        applyFaceAf()
        refreshOverlay()
    }

    override fun onFocusReset() {
        // The tapped region is gone: autofocus targets the centre again (or follows the face again), and the frame goes back there.
        focusU = 0.5f; focusV = 0.5f
        tapSuspended = false
        updateTracking()
        refreshOverlay()
    }

    override fun onFaces(faces: List<FloatArray>) {
        if (!store.faceAf || afLock || !resumed) return
        if (faces.isEmpty()) { if (++noFaceFrames < 4) return } else noFaceFrames = 0
        this.faces = faces
        updateTracking()
    }

    /** The badge under a touch on the preview (the overlay lies over the preview, but not always at the same place). */
    private fun badgeUnder(e: MotionEvent): String? {
        val a = IntArray(2); val o = IntArray(2); glView.getLocationOnScreen(a); overlay.getLocationOnScreen(o)
        return overlay.badgeAt(e.x + a[0] - o[0], e.y + a[1] - o[1])
    }

    /** 1.5.73: a creative mode's / filter's badge brings its hidden panel back (1.5.74: that item's panel). */
    private fun itemBadgeTapped(e: MotionEvent): Boolean {
        val hit = badgeUnder(e) ?: return false
        val item = creativeActive().firstOrNull { itemBadge(it) == hit } ?: return false
        if (store.haptics) glView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        if (!cbarHidden && cbarFocus == item) hideCbar(true) else { cbarFocus = item; hideCbar(false) }
        return true
    }

    override fun onMetered(exposureNs: Long, iso: Int) {
        metered = exposureNs to iso
        // The highlight guard's negative compensation gives less exposure than the scene needs: the scene is that much darker.
        renderer.sceneEv = AutoExposure.sceneEv(exposureNs, iso, camera.fNumber) + camera.compEv
        liveDiag = renderer.liveLine() + " · exposure 1/${if (exposureNs > 0) Math.round(1e9 / exposureNs) else 0} s" + (renderer.glError?.let { " · GL error $it" } ?: "")
        wbLive = camera.wbDiag
        renderer.ownNr = !camera.inVideo && !camera.phoneSession
        if (renderer.loadPrefs == null) { renderer.loadPrefs = prefs; renderer.exposureNs = { camera.lastExposureNs } }
        camera.ownPreviewNr = renderer.nrWorking && !camera.inVideo
        if (prefs.getBoolean("diagRequest", false)) {
            prefs.edit().remove("diagRequest").apply()
            window.decorView.postDelayed({ saveDiag() }, 2000)
        }
        val now = System.currentTimeMillis()
        if (now - lastMeterUi < 250) return
        lastMeterUi = now
        refreshPinnedValues()
        refreshExpTiles()
    }

    override fun onPreviewGain(gain: Float) {
        renderer.previewGain = gain
        glView.requestRender()
    }

    override fun onNeutralStatus(requested: Boolean, honoured: Boolean, detail: String) {
        prefs.edit().putString("neutralStatus", (if (!requested) "off" else if (honoured) "ACTIVE" else "IGNORED by the camera") + " — " + detail).apply()
        if (requested && !honoured && !prefs.getBoolean("neutralWarned", false)) {
            Tr.toast(this, "This camera ignored the neutral preview request — see Settings › Camera info", Toast.LENGTH_LONG).show()
            prefs.edit().putBoolean("neutralWarned", true).apply()
        }
    }

    override fun onError(message: String) {
        endScreenFlash()
        phoneSwitching = false
        Tr.toast(this, message, Toast.LENGTH_LONG).show()
        capturing = false
        burstLeft = 0
        night?.abort()
        composite?.let { stopComposite(it, now = true) }
        updateBusy()
    }

    /** Shots wait here and are developed one at a time, so the shutter is free right after capture. */
    private val developQueue get() = DevelopJobs.queue
    private var pending = 0
    private var capturing = false

    /** 1.5.146: shots delivered but not yet on the phone's storage; each holds its RAW in memory. */
    private var unsaved = 0

    /**
     * 1.5.146: why no photo can be taken now, or null. Waiting photos are on storage, so any number of them may wait:
     * only shots still in memory and the free storage limit a series.
     */
    private fun savingFull() = burstLeft == 0 && unsaved + camera.inFlightCount >= roomForShots() + if (singleShots()) ShutterGate.JPEG_EXTRA else 0

    /** 1.5.197: no memory for another RAW just now: the photo is still taken, from the phone's JPEG (a fraction of the size). */
    private fun rawFull() = unsaved + camera.inFlightCount >= roomForShots()
    /** One ordinary photo per press (not a series, a merge or a multiple exposure). */
    private fun singleShots() = store.creative == "off" && store.drive !in setOf("burst", "night")

    /** Bytes of the last RAW taken (a 12.6 MP frame until there is one). */
    private var rawBytes = 25L shl 20
    /** 1.5.194: shots that fit in memory now ([DevelopJobs.maxUnsaved]). */
    private fun roomForShots(beside: Boolean = DevelopProgress.step != null && !DevelopJobs.stoppable) =
        DevelopJobs.maxUnsaved(Runtime.getRuntime().maxMemory(), rawBytes, beside, DevelopProgress.crystal)

    /** 1.5.195 (Tom: no delay in a series): a development in the way of this shot gives its memory back and starts again later. */
    private fun makeRoom() {
        if (DevelopJobs.stoppable && DevelopProgress.step != null && unsaved + camera.inFlightCount + 1 > roomForShots(beside = true)) DevelopJobs.stop = true
    }

    private fun shutterBlock(): String? = when {
        savingFull() -> "Saving the last photos…"
        noBackupFilesDir.usableSpace.let { it in 1 until DevelopJobs.MIN_FREE } -> if (DevelopJobs.hold && DevelopJobs.waiting(ShotStore.root(this)) > 0) "The phone's storage is almost full: develop the waiting photos first" else "The phone's storage is almost full"
        else -> null
    }

    // ---------- 1.5.186: the develop strip and Develop later ----------

    private var strip: DevelopStrip? = null
    private var stripCount: TextView? = null
    /** 1.5.211 (Tom: quick develop for RAW videos, like for photos): the same strip on the lower edge of the video picture; turns with the phone. */
    private var videoStrip: DevelopStrip? = null
    private var negWaiting = 0

    /** The strip sits in the free height between the picture and the boxes; it takes no height of its own. */
    private fun addStrip() {
        val frame = findViewById<View>(R.id.previewFrame); val root = frame.parent as LinearLayout
        strip = DevelopStrip(this).also { s ->
            s.visibility = View.GONE
            s.setOnClickListener { if (s.labTapped) openPhotoLab() else if (s.state.action == "start") developWaiting() else pauseDeveloping() }
            root.addView(s, root.indexOfChild(frame) + 1, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(DevelopStrip.H)).apply { bottomMargin = -dp(DevelopStrip.H) })
        }
        // Where the strip has no room (video, held sideways): the number of waiting photos on the thumbnail.
        stripCount = TextView(this).also { t ->
            t.visibility = View.GONE; t.gravity = Gravity.CENTER; t.textSize = 11f; t.typeface = Fonts.sansSemi; t.setTextColor(Ui.PAPER)
            t.background = Ui.rounded(Ui.CHIP, dp(9f).toFloat(), Ui.ACCENT, dp(1f)); t.minWidth = dp(18f); t.setPadding(dp(4f), 0, dp(4f), 0)
            (thumb.parent as FrameLayout).addView(t, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(18f), Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = dp(36f); bottomMargin = dp(44f) })
        }
    }

    private fun addVideoStrip() {
        videoStrip = DevelopStrip(this).also { s ->
            s.visibility = View.GONE; s.setBackgroundColor(0x99000000.toInt())
            s.setOnClickListener {
                if (recorder == null) startActivity(Intent(this, DevelopActivity::class.java).putExtra(DevelopActivity.EXTRA_QUICK, !s.labTapped))
            }
            // Under the hint and the menus.
            uiHost.addView(s, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44f), Gravity.BOTTOM))
        }
    }

    /** Looks again how many RAW videos wait to be developed. */
    private fun countNegatives() {
        lifecycleScope.launch {
            negWaiting = withContext(Dispatchers.IO) { NegativeLook.waiting(this@MainActivity).size }
            updateStrip()
        }
    }

    /** Free height above the boxes (or above the shutter when there are none). */
    private fun stripRoom(): Int = if (pinnedBar.visibility == View.VISIBLE && pinnedBar.childCount > 0) pinnedBar.paddingTop else (((shutter.parent as View).height - dp(72f)) / 2)

    private fun updateStrip() {
        val s = strip
        val later = store.developLater
        // Under Develop later a photo that is only being saved doesn't count as developing.
        val busy = pending > 0 && !(DevelopJobs.hold && DevelopProgress.step == null)
        val kept = if (later) DevelopJobs.waiting(ShotStore.root(this)) else 0
        val st = DevelopStrip.State(busy, maxOf(pending - (if (busy) 1 else 0), 0) + kept, later, stopping = busy && DevelopJobs.hold)
        val room = s != null && !sideways() && stripRoom() >= dp(DevelopStrip.H - 1f)
        // As high as the free height (up to a finger's 44 dp), so the tap is easy to hit; it overlaps nothing.
        if (s != null && room) stripRoom().coerceIn(dp(DevelopStrip.H), dp(44f)).let { h ->
            val lp = s.layoutParams as LinearLayout.LayoutParams
            if (lp.height != h) { lp.height = h; lp.bottomMargin = -h; s.post { s.requestLayout() } }
        }
        s?.let { it.state = st; it.visibility = if (st.shown && room) View.VISIBLE else View.GONE }
        stripCount?.let {
            it.text = st.waiting.toString(); it.contentDescription = Tr.t("${st.waiting} waiting"); it.rotation = uiTarget()
            it.visibility = if (st.shown && st.waiting > 0 && !room) View.VISIBLE else View.GONE
        }
        videoStrip?.let {
            val on = negWaiting > 0 && recorder == null && store.videoOn && store.videoNegative && !front
            if (on) it.state = DevelopStrip.State(false, negWaiting, true, video = true)
            it.visibility = if (on) View.VISIBLE else View.GONE
        }
        developing.visibility = if ((busy && !room) || (pending > 0 && !st.shown) || burstLeft > 0) View.VISIBLE else View.GONE
    }

    /** The lab sent photos off ([DevelopJobs.takeOrders]). */
    private val takeOrders: () -> Unit = { runOnUiThread { if (!isDestroyed) { resumeShots(); updateBusy() } } }

    /** 1.5.214: a photo came back from the computer; the thumbnail follows if it shows that one. */
    private val onComputerPhoto: (Uri, Bitmap) -> Unit = { uri, b -> runOnUiThread { if (!isDestroyed) { thumbCache.clear(); if (uri == lastUri) thumb.setImageBitmap(b) } } }

    /** 1.5.206 (Tom: develop like film): the waiting photos in the lab, to choose how each is developed. */
    private fun openPhotoLab() = startActivity(Intent(this, DevelopPhotosActivity::class.java))

    /** "Develop now": the waiting photos are developed one after another; new ones join them until none is left. */
    private fun developWaiting() {
        DevelopJobs.running = true; DevelopJobs.hold = false
        resumeShots()
        updateBusy()
    }

    /** The photo being developed is finished, the others go back to waiting. */
    private fun pauseDeveloping() {
        DevelopJobs.running = false; DevelopJobs.hold = store.developLater
        updateBusy()
        flash("Paused after this photo")
    }

    /** Develop later was switched (Settings or Q menu), or the screen is back. */
    private fun applyDevelopLater() {
        if (!store.developLater) DevelopJobs.running = false
        DevelopJobs.hold = store.developLater && !DevelopJobs.running
        resumeShots()
        updateBusy()
    }

    private fun updateBusy() {
        if (pending == 0 && DevelopJobs.running && DevelopJobs.idle()) { DevelopJobs.running = false; DevelopJobs.hold = store.developLater }
        // 1.5.149: a look switch that had to wait for a recording or a series.
        if (cameraUp && resumed && lib.working.phone != camera.phoneSession) syncPhoneLook()
        updateStrip()
        // 1.5.141 (Tom: taps right after a shot went missing): the button stays tappable while busy, so a tap is never
        // swallowed by a disabled view; [shutterPressed] keeps it for when the shutter is free, or says why it can't.
        // Dimmed only when it really can't take more, not for the moment of each shot.
        val block = shutterBlock()
        shutter.alpha = if (block == null) 1f else 0.5f
    }

    private var shutterSound: android.media.MediaActionSound? = null

    /** 1.5.141 (Tom): the click and/or buzz when the shutter really takes the photo (each in Settings › Controls › Feel). */
    private fun shutterFeedback() {
        if (store.shutterSound) {
            val snd = shutterSound ?: android.media.MediaActionSound().also { it.load(android.media.MediaActionSound.SHUTTER_CLICK); shutterSound = it }
            snd.play(android.media.MediaActionSound.SHUTTER_CLICK)
        }
        if (store.shutterVibrate) {
            // The vibrator itself, not view haptics: those follow the phone's touch-feedback switch, often off.
            try {
                val vib = (getSystemService(VIBRATOR_MANAGER_SERVICE) as android.os.VibratorManager).defaultVibrator
                if (vib.hasVibrator()) vib.vibrate(android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_HEAVY_CLICK))
            } catch (e: Exception) { glView.performHapticFeedback(HapticFeedbackConstants.CONFIRM) }
        }
    }

    override fun onExposureDone() {
        // 1.5.19: free the shutter as soon as the sensor is done; the picture is fetched and developed in the background.
        if (burstLeft == 0 && night == null && capturing && camera.sensorWait() == 0L) { capturing = false; updateBusy() }
        endScreenFlash()
        camera.flashNote?.let { camera.flashNote = null; flash(it) }
    }

    private var lastStamp = ""
    private var stampN = 0
    private fun uniqueStamp(t: Long): String {
        val base = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(t))
        if (base == lastStamp) stampN++ else { lastStamp = base; stampN = 0 }
        return if (stampN == 0) base else base + "_" + (stampN + 1)
    }

    override fun onShot(shot: CameraController.Shot) {
        // 1.4.1: the photo takes the white balance that was on screen (the preview's settled AutoWb).
        // 1.5.26: a screen-flash photo is lit by the screen, not by the light the preview's white balance settled on:
        // its own development measures the white balance instead.
        val screenLit = screenLitPending > 0
        if (screenLit) screenLitPending--
        // 1.5.27: the same for the back flash: the flash's light, not the room's, so the photo measures it.
        // 1.5.31: its gains are the flash's (daylight) already: no further estimate (a blown area skewed it).
        if (shot.flashLit) shot.warm = 0f
        // 1.5.173: a screen-lit selfie already has the screen's white balance (and, from RAW, its frame's).
        if (screenLit && shot.screenWb) shot.warm = 0f
        // 1.5.48: a graduated ND shot develops with the line as it was on screen.
        // 1.5.72/1.5.74: the filters that are on, as they were on screen.
        applyFilters(shot)
        if (shot.warm == null && !screenLit && !shot.flashLit) shot.warm = renderer.autoWarm
        // 1.5.7: centre/spot metering as on screen (the photo is metered over the whole frame, then shifted by this).
        shot.meterBias = renderer.meterBias
        if (testShot == null && store.creative == "multi" && !store.videoOn && burstLeft == 0 && multiAdd(shot)) return
        // 1.5.148: the look that was on at the press, also if it was changed while the camera delivered the photo.
        val pressed = presses.remove(shot.press)
        if (pressed != null) shot.stamp = pressed.stamp
        val recipe = pressed?.recipe ?: lib.working
        val name = pressed?.title ?: ((lib.active?.name ?: "No look") + if (lib.modified) " (edited)" else "")
        val lk = pressed?.look ?: look()
        val saveOrig = prefs.getBoolean("keepOriginal", false)
        val keepDng = prefs.getBoolean("keepDng", true)
        val opts = SaveOptions(
            p3 = prefs.getString("colorSpace", "srgb") == "p3",
            quality = prefs.getInt("jpegQuality", 95),
            calKey = calKey,
            frameRatio = Frames.ratioOf(store.frame),
            cond = ShotStore.Conditions(camera.fNumber, camInfo?.sensorOrientation ?: 90, awbIndex == 0, wbLabel(), store.frame,
                store.crystalGrain(recipe), prefs.getString("filmBorder", FilmBorder.OFF) ?: FilmBorder.OFF),
        )
        // A burst keeps the shutter busy until its last frame has arrived; frames are JPEG-only, so all of them wait in the queue.
        // Only the first frame of a burst becomes a Lab sample (single shots always do).
        val saveSample = burstLeft == 0 || !burstSampled
        if (burstLeft > 0) { burstSampled = true; burstLeft-- }
        capturing = burstLeft > 0
        if (shot.stamp == null) shot.stamp = uniqueStamp(shot.takenAt)
        if (shot.raw != null && shot.previewGrab == null && !shot.flashLit) shot.previewGrab = takePreviewGrab(shot.takenAt)
        shot.raw?.let { if (it.data.isNotEmpty()) rawBytes = it.data.size * 2L }
        // 1.5.195: only the first photos of the queue keep the viewfinder copy that trains the preview.
        if (pending >= DevelopJobs.PIPELINE) { shot.previewGrab?.recycle(); shot.previewGrab = null }
        testShot?.let { t ->
            testShot = null; shot.previewGrab?.recycle(); shot.previewGrab = null; updateBusy()
            t.complete(ShotStore.Job(shot, recipe, name, lk, Math.round(lk.ev * 3f), saveOrig, keepDng, saveSample, opts.p3, opts.quality, opts.calKey, opts.frameRatio, opts.cond!!)); return
        }
        pending++
        updateBusy()
        // 1.5.125 (Tom: "Development failed: job was cancelled"): development ran in the screen's own scope, so anything
        // that closed or rebuilt the shoot screen (leaving the app, a system theme or display change) cancelled the
        // photo half-way. It now runs in the app's scope and finishes whatever happens to the screen.
        // 1.5.146 (Tom: save first, develop later): the photo goes to storage at once, whatever is developing, then its
        // DNG goes to the user's folder; development reads it back when its turn comes, so nothing waits in memory.
        val saved = CompletableDeferred<java.io.File?>()
        val grab = shot.previewGrab
        unsaved++
        val side = DevelopJobs.scope.async(Dispatchers.Main) {
            var kept: java.io.File? = null
            try {
                DevelopJobs.saving.withLock {
                    withContext(Dispatchers.IO) {
                        val dir = try { persist(shot, recipe, name, lk, saveOrig, keepDng, opts, saveSample) }
                            catch (t: Throwable) { Log.e(TAG, "photo not saved first, developing from memory", t); null }
                        if (dir != null) shot.release()  // not held in memory while it waits its turn
                        saved.complete(dir)
                        kept = dir
                    }
                }
            } catch (t: Throwable) { Log.w(TAG, "saving", t) } finally {
                saved.complete(null)
                unsaved--
                updateBusy()
            }
            // 1.5.195: the copies for the user's folders are made after the series, so they don't slow the next shots' saving.
            kept?.let { dir ->
                try {
                    DevelopJobs.awaitCalm()
                    DevelopJobs.publishing.withLock { withContext(Dispatchers.IO) { publishSide(dir, ShotStore.read(dir), again = false) } }
                } catch (t: Throwable) { Log.w(TAG, "side files", t) }
            }
        }
        DevelopJobs.scope.launch(Dispatchers.Main) {
            var dir: java.io.File? = null
            try {
                dir = saved.await()
                val d = dir
                // The viewfinder picture is normally in the gallery long before this.
                val early = pressed?.let { p -> withTimeoutOrNull(3000L) { p.entry.await() }.also { if (it == null) p.dropped = true } }
                if (d != null) {
                    if (early != null) withContext(Dispatchers.IO) { ShotStore.setEntry(d, early) }
                    // 1.5.194: the viewfinder picture is enough until the finished photo comes. The RAW picture (a second,
                    // quarter-size development) is only made for photos that wait for "Develop now", or without the other.
                    if (early == null || DevelopJobs.hold) showInGallery(d, shot.press)
                    developSaved(d, grab, shot.press, side, now = recipe.phone)
                } else {
                    val (uri, thumbBmp) = developQueue.withLock {
                        withContext(Dispatchers.Default) { developAndSave(shot, recipe, name, lk, saveOrig, keepDng, opts, saveSample,
                            into = early?.let { ShotStore.Entry(it, java.io.File(cacheDir, "film_${shot.stamp}.jpg")) }) }
                    }
                    java.io.File(cacheDir, "film_${shot.stamp}.jpg").delete()
                    developed(uri, thumbBmp, opts.calKey, shot.press)
                }
            } catch (c: kotlinx.coroutines.CancellationException) {
                Log.w(TAG, "develop cancelled", c)
            } catch (t: Throwable) {
                developFailed(t, kept = dir != null, press = shot.press)
            } finally {
                pending--
                updateBusy()
            }
        }
        updateBusy()
    }

    // ---------- 1.5.146: saved photos ([ShotStore]) ----------

    /** Writes the shot with all its development needs; its folder is claimed for this process. */
    private fun persist(shot: CameraController.Shot, recipe: Recipe, title: String, lk: Look, saveOrig: Boolean, keepDng: Boolean, opts: SaveOptions, saveSample: Boolean): java.io.File {
        val raw = shot.raw; val creator = shot.dng
        val job = ShotStore.Job(shot, recipe, title, lk, Math.round(lk.ev * 3f), saveOrig, keepDng, saveSample, opts.p3, opts.quality, opts.calKey, opts.frameRatio, opts.cond!!)
        val t0 = android.os.SystemClock.uptimeMillis()
        val dir = ShotStore.write(ShotStore.root(this), job, if (raw != null && creator != null) { out -> CameraController.writeDng(creator, raw, out) } else null, DevelopJobs::claim)
        creator?.close()
        Log.i(TAG, "photo ${dir.name} saved in ${android.os.SystemClock.uptimeMillis() - t0} ms")
        return dir
    }

    /** The saved photo's DNG, phone JPEG and Lab sample go to their places (once). [again]: an earlier try may have been cut off, so files already there are left. */
    private fun publishSide(dir: java.io.File, job: ShotStore.Job, again: Boolean = true) {
        if (ShotStore.sideDone(dir)) return
        val shot = job.shot; val stamp = ShotStore.stampOf(dir)
        var ok = true
        if (job.saveOrig && shot.jpeg.isNotEmpty() && !(again && published("SPK_${stamp}_phone.jpg"))) try {
            saveBytes(withOrientation(shot.jpeg, CameraController.exifOrientation(shot.rotation, shot.mirror)), "SPK_${stamp}_phone.jpg", "image/jpeg", shot.rotation, shot.takenAt)
        } catch (e: Exception) { ok = false; Log.w(TAG, "phone JPEG not saved", e) }
        val opts = optionsOf(job)
        if (job.saveSample && shot.jpeg.isNotEmpty()) addLabSample(shot, stamp, opts)
        val dng = ShotStore.dngOf(dir)
        if (job.keepDng && dng != null && !(again && published("SPK_$stamp.dng"))) try {
            saveDngAndXmp("SPK_$stamp.dng", xmpFor(job.recipe, job.title, job.look, opts), shot.rotation) { out -> dng.inputStream().use { it.copyTo(out, 1 shl 20) } }
        } catch (e: Exception) { ok = false; Log.w(TAG, "DNG not saved", e) }
        if (ok) ShotStore.markSideDone(dir)
    }

    private fun optionsOf(j: ShotStore.Job) = SaveOptions(j.p3, j.quality, j.calKey, j.frameRatio, j.cond)

    /** Is a finished file of this name already in Safelight's folders? */
    private fun published(name: String): Boolean = try {
        contentResolver.query(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), arrayOf(MediaStore.MediaColumns._ID),
            MediaStore.MediaColumns.DISPLAY_NAME + " = ? AND " + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?", arrayOf(name, "%/Safelight/%"), null)?.use { it.count > 0 } ?: false
    } catch (e: Exception) { false }

    /**
     * Develops the photo saved in [dir] when its turn comes, then clears the folder. If it fails the folder stays and the
     * photo is tried again when the shoot screen comes back; after [ShotStore.MAX_TRIES] starts it is handed over as it is.
     */
    private suspend fun developSaved(dir: java.io.File, grab: Bitmap?, press: Long, side: Deferred<*>?, now: Boolean = false) {
        try {
            // 1.5.186 Develop later: the photo stays in its folder (its quick picture is in the gallery) until "Develop now".
            // Standard camera photos ([now]) are the phone's own JPEG: nothing to wait for.
            // 1.5.206: nor does a photo that was sent off from the lab ([ShotStore.ordered]).
            fun held() = DevelopJobs.hold && !now && !ShotStore.ordered(dir)
            if (held()) { side?.await(); return }
            var left = false
            val done = developQueue.withLock {
                while (true) {
                DevelopJobs.awaitCalm()
                // 1.5.194: shots still in memory go to storage first if they wouldn't fit beside a development.
                while (unsaved > DevelopJobs.maxUnsaved(Runtime.getRuntime().maxMemory(), rawBytes, developing = true, crystal = true)) withContext(Dispatchers.Default) { delay(50) }
                if (held()) return@withLock null.also { left = true }
                DevelopJobs.stop = false; DevelopJobs.stoppable = true
                try { return@withLock withContext(Dispatchers.Default) {
                    if (ShotStore.tries(dir) >= ShotStore.MAX_TRIES) { side?.await(); rescue(dir); return@withContext null }
                    ShotStore.addTry(dir)
                    val asShot = ShotStore.read(dir)
                    // 1.5.206: developed as chosen in the lab, if it was.
                    val job = LabPlan.of(dir)?.applyTo(this@MainActivity, dir, asShot) ?: asShot
                    if (side == null) publishSide(dir, asShot) else side.await()
                    var entry = ShotStore.entry(dir)
                    if (side == null) {
                        // The app was closed between saving the finished photo and clearing the folder.
                        if (ShotStore.developed(dir) || (entry == null && published("SPK_${ShotStore.stampOf(dir)}_${job.recipe.base}.jpg"))) return@withContext null
                    }
                    when (entry?.let { galleryState(it.uri) }) {
                        IN_BIN -> { Log.i(TAG, "photo ${dir.name} was put in the gallery's bin: not developed"); return@withContext null }
                        // Deleted for good (or moved by the gallery): only let go if its RAW is safe in Documents/Safelight.
                        GONE -> if (job.keepDng && ShotStore.dngOf(dir) != null && ShotStore.sideDone(dir)) {
                            Log.i(TAG, "photo ${dir.name} is gone from the gallery: not developed"); return@withContext null
                        } else entry = null
                    }
                    // 1.5.214 (Tom: develop on a computer): it goes to the NAS; ComputerLink brings the finished photo back.
                    val to = entry
                    if (!now && to != null && ComputerLink.wants(this@MainActivity, dir, job)) try {
                        val opts = optionsOf(job)
                        ShotStore.undoTry(dir)
                        ComputerLink.give(this@MainActivity, dir, job, VERSION, Random.nextInt(), "SPK_${ShotStore.stampOf(dir)}_${job.recipe.base}.jpg") { f ->
                            ExifInterface(f).also { fillExif(it, job.shot, job.recipe, job.title, job.look, "RAW" + if (opts.p3) " · Display P3" else " · sRGB", opts) }.saveAttributes() }
                        grab?.recycle(); left = true
                        ComputerLink.start(this@MainActivity)
                        return@withContext null
                    } catch (e: Exception) { Log.w(TAG, "not handed to a computer, developing here", e); ShotStore.addTry(dir) }
                    job.shot.previewGrab = grab
                    val r = developAndSave(job.shot, job.recipe, job.title, job.look, false, false, optionsOf(job), saveSample = false, into = entry)
                    ShotStore.markDeveloped(dir)
                    // The gallery entry was named after the film in the camera.
                    if (entry != null && job.recipe.base != asShot.recipe.base) runCatching {
                        contentResolver.update(r.first, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, "SPK_${ShotStore.stampOf(dir)}_${job.recipe.base}.jpg") }, null, null)
                    }
                    Triple(r.first, r.second, job.calKey)
                } } catch (m: MakeRoom) {
                    // 1.5.195: its memory went to new shots; it starts again after the series.
                    Log.i(TAG, "development of ${dir.name} stopped for new shots")
                    withContext(Dispatchers.IO) { ShotStore.undoTry(dir) }
                } finally { DevelopJobs.stoppable = false; DevelopJobs.stop = false; DevelopProgress.clear() }
                }
                @Suppress("UNREACHABLE_CODE") null
            }
            side?.await()
            if (left) return
            withContext(Dispatchers.IO) {
                // A DNG that couldn't be written the first time gets a second chance before its only copy goes.
                if (dir.exists() && !ShotStore.sideDone(dir)) publishSide(dir, ShotStore.read(dir))
                if (ShotStore.sideDone(dir)) dir.deleteRecursively()
            }
            if (done != null) developed(done.first, done.second, done.third, press)
        } finally { DevelopJobs.release(dir) }
    }

    /** A photo that can't be developed: its DNG and the phone's JPEG go to the user's folders, so nothing is lost. */
    private suspend fun rescue(dir: java.io.File) {
        val stamp = ShotStore.stampOf(dir)
        val job = try { ShotStore.read(dir) } catch (e: Exception) { null }
        val dng = ShotStore.dngOf(dir); val jpg = ShotStore.jpegOf(dir)
        check(dng != null || jpg != null) { "nothing to hand over" }  // bare samples only: the folder stays
        if (dng != null && !published("SPK_$stamp.dng")) writeDocument("SPK_$stamp.dng", "image/x-adobe-dng", job?.shot?.rotation ?: 0) { out -> dng.inputStream().use { it.copyTo(out, 1 shl 20) } }
        if (jpg != null && !published("SPK_${stamp}_phone.jpg")) {
            val bytes = jpg.readBytes()
            saveBytes(job?.let { withOrientation(bytes, CameraController.exifOrientation(it.shot.rotation, it.shot.mirror)) } ?: bytes, "SPK_${stamp}_phone.jpg", "image/jpeg", job?.shot?.rotation ?: 0, job?.shot?.takenAt)
        }
        ShotStore.markSideDone(dir)
        Log.w(TAG, "photo $stamp couldn't be developed, handed over as it is")
        withContext(Dispatchers.Main) { Tr.toast(applicationContext, "A photo couldn't be developed. Its RAW and the phone's JPEG are saved.", Toast.LENGTH_LONG).show() }
    }

    /** Photos an earlier run of the app saved but didn't finish, and ones whose development failed. */
    private fun resumeShots() {
        // 1.5.206: under Develop later only the ones sent off from the lab.
        val waiting = ShotStore.list(ShotStore.root(this)).filter { (!DevelopJobs.hold || ShotStore.ordered(it)) && DevelopJobs.claim(it) }
        if (waiting.isEmpty()) return
        Log.i(TAG, "${waiting.size} saved photos to develop")
        pending += waiting.size
        updateBusy()
        for (dir in waiting) DevelopJobs.scope.launch(Dispatchers.Main) {
            try { showInGallery(dir, 0L); developSaved(dir, null, 0L, null) }
            catch (c: kotlinx.coroutines.CancellationException) { Log.w(TAG, "develop cancelled", c) }
            catch (t: Throwable) { ShotStore.order(dir, false); developFailed(t, kept = true, press = 0L) }
            finally { pending--; updateBusy() }
        }
    }

    /** The press of the newest shot the thumbnail has shown; an older one never replaces it. */
    private var shownPress = 0L

    private fun showThumb(uri: Uri, bmp: Bitmap, press: Long) {
        if (press < shownPress) return
        shownPress = press; quickShown = 0L
        lastUri = uri; thumbGen++
        thumb.setImageBitmap(bmp)
        if (openWhenReady != 0L) {
            val soon = android.os.SystemClock.uptimeMillis() - openWhenReady < 4000L
            openWhenReady = 0L
            if (soon && resumed) openInGallery(uri)
        }
    }

    private fun developed(uri: Uri, thumbBmp: Bitmap, key: String, press: Long) {
        if (isDestroyed) return
        if (key == calKey) renderer.calibration = loadCalibration()
        thumbCache.clear()
        showThumb(uri, thumbBmp, press)
    }

    /**
     * 1.5.147: puts a saved photo's [ShotPicture.quick] in the gallery under its final name; development later replaces the
     * picture in the same entry. Tried once: without it the photo appears when it's developed, as before.
     */
    private suspend fun showInGallery(dir: java.io.File, press: Long) {
        try {
            // 1.5.194: never beside a development: both at once didn't fit in memory.
            val shown = quickQueue.withLock { developQueue.withLock {
                withContext(Dispatchers.Default) {
                    if (!ShotStore.startEntry(dir)) return@withContext null
                    val job = ShotStore.read(dir); val shot = job.shot; val opts = optionsOf(job)
                    val entry = ShotStore.entry(dir)
                    if (entry != null) {
                        // The viewfinder picture is there: the RAW's picture takes its place, unless the user deleted it.
                        if (galleryState(entry.uri) != null) return@withContext null
                        val pic = ShotPicture.quick(this@MainActivity, job)
                        val u = Uri.parse(entry.uri)
                        entry.file.outputStream().use { check(pic.compress(Bitmap.CompressFormat.JPEG, 90, it)) { "JPEG not written" } }
                        ExifInterface(entry.file).also { fillExif(it, shot, job.recipe, job.title, job.look, "quick preview", opts) }.saveAttributes()
                        contentResolver.openOutputStream(u, "wt")!!.use { out -> entry.file.inputStream().use { it.copyTo(out, 1 shl 20) } }
                        return@withContext u to Bitmap.createScaledBitmap(pic, 240, (240 * pic.height / pic.width.toFloat()).toInt(), true).also { if (it !== pic) pic.recycle() }
                    }
                    if (press == 0L && published("SPK_${ShotStore.stampOf(dir)}_${job.recipe.base}.jpg")) return@withContext null
                    val t0 = android.os.SystemClock.uptimeMillis()
                    val bmp = ShotPicture.quick(this@MainActivity, job)
                    val u = insertPending("SPK_${ShotStore.stampOf(dir)}_${job.recipe.base}.jpg", "image/jpeg", 0, shot.takenAt)
                    try {
                        contentResolver.openOutputStream(u)!!.use { check(bmp.compress(Bitmap.CompressFormat.JPEG, 90, it)) { "JPEG not written" } }
                        writeExif(u, shot, job.recipe, job.title, job.look, "quick preview", opts)
                        ShotStore.setEntry(dir, u.toString())
                        finishPending(u)
                    } catch (e: Exception) {
                        ShotStore.clearEntry(dir)
                        try { contentResolver.delete(u, null, null) } catch (_: Exception) {}
                        throw e
                    }
                    Log.i(TAG, "photo ${dir.name} in the gallery after ${android.os.SystemClock.uptimeMillis() - t0} ms")
                    u to Bitmap.createScaledBitmap(bmp, 240, (240 * bmp.height / bmp.width.toFloat()).toInt(), true).also { if (it !== bmp) bmp.recycle() }
                }
            } }
            if (shown != null && !isDestroyed) showThumb(shown.first, shown.second, press)
        } catch (c: kotlinx.coroutines.CancellationException) { throw c }
        catch (t: Throwable) { Log.w(TAG, "quick picture", t) }
    }
    private val quickQueue get() = DevelopJobs.previews

    /** Whether a gallery entry is still there, [IN_BIN] or [GONE]; null = there, or no clear answer. */
    private fun galleryState(uri: String): String? = ComputerLink.galleryState(this, uri)

    private fun developFailed(t: Throwable, kept: Boolean, press: Long) {
        Log.e(TAG, "develop failed", t)
        Tr.toast(applicationContext, if (kept) "Development failed. The photo is kept and tried again later." else "Development failed: ${t.message ?: t.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        if (!isDestroyed && press != 0L && press == quickShown) { quickShown = 0L; restoreLastThumb() }
    }

    /** The press whose viewfinder picture the thumbnail shows while it isn't in the gallery yet; 0 = it can be opened. */
    private var quickShown = 0L
    /** When the thumbnail was tapped before its photo was in the gallery: it opens as soon as it is. */
    private var openWhenReady = 0L

    /**
     * 1.5.148 (Tom: "it still takes a while before letting you check the photo"; 5–6 s): the first picture used to wait for
     * the camera to deliver the photo, for its saving and for a development. Now the viewfinder as it was at the press
     * (sharp, with the look and exposure on screen) goes to the gallery at once, under the photo's final name; the RAW's
     * picture and the finished photo take its place in the same entry.
     */
    private class Press(val stamp: String, val recipe: Recipe, val title: String, val look: Look) {
        /** The gallery entry, null if there is none. */
        val entry = CompletableDeferred<String?>()
        /** Nobody waits for [entry] any more (main thread). */
        var dropped = false
    }
    private val presses = LinkedHashMap<Long, Press>()

    private fun viewfinderToGallery(press: Long) {
        val p = Press(uniqueStamp(System.currentTimeMillis()), lib.working, (lib.active?.name ?: "No look") + if (lib.modified) " (edited)" else "", look())
        // Presses whose photo never came.
        while (presses.size >= 12) presses.remove(presses.keys.first())
        presses[press] = p
        val r = renderer.previewRect
        val left = r[0].coerceAtLeast(0); val top = r[1].coerceAtLeast(0)
        val right = (r[0] + r[2]).coerceAtMost(glView.width); val bottom = (r[1] + r[3]).coerceAtMost(glView.height)
        if (right - left < 16 || bottom - top < 16) { p.entry.complete(null); return }
        val turn = deviceOrientation; val ratio = Frames.ratioOf(store.frame)
        val bmp = Bitmap.createBitmap(right - left, bottom - top, Bitmap.Config.ARGB_8888)
        val grab = {
            try {
                PixelCopy.request(glView, Rect(left, top, right, bottom), bmp, { res ->
                    if (res == PixelCopy.SUCCESS) publishViewfinder(p, press, bmp, turn, ratio) else p.entry.complete(null)
                }, Handler(mainLooper))
            } catch (e: Exception) { Log.w(TAG, "viewfinder picture", e); p.entry.complete(null) }
        }
        // Focus peaking and clipping stripes aren't part of the picture: one frame without them first.
        if (renderer.peaking || renderer.clipping) {
            val pk = renderer.peaking; val cl = renderer.clipping
            renderer.peaking = false; renderer.clipping = false; glView.requestRender()
            glView.postDelayed({ grab(); glView.postDelayed({ renderer.peaking = pk; renderer.clipping = cl; glView.requestRender() }, 40L) }, 60L)
        } else grab()
    }

    private fun publishViewfinder(p: Press, press: Long, bmp: Bitmap, turn: Int, ratio: Float) {
        DevelopJobs.scope.launch(Dispatchers.Main) {
            val t0 = android.os.SystemClock.uptimeMillis()
            var uri: Uri? = null
            try {
                val (pic, small) = withContext(Dispatchers.Default) {
                    val u = cropToFrame(uprightBitmap(bmp, turn, false), ratio)
                    u to Bitmap.createScaledBitmap(u, 240, (240 * u.height / u.width.toFloat()).toInt().coerceAtLeast(1), true)
                }
                if (!isDestroyed && press >= shownPress) { shownPress = press; quickShown = press; thumbGen++; thumb.setImageBitmap(small) }
                uri = withContext(Dispatchers.IO) {
                    val now = System.currentTimeMillis()
                    val bytes = java.io.ByteArrayOutputStream(1 shl 20).also { check(pic.compress(Bitmap.CompressFormat.JPEG, 92, it)) { "JPEG not written" } }.toByteArray()
                    val u = insertPending("SPK_${p.stamp}_${p.recipe.base}.jpg", "image/jpeg", 0, now)
                    try { contentResolver.openOutputStream(u)!!.use { it.write(bytes) }; finishPending(u) }
                    catch (e: Exception) { try { contentResolver.delete(u, null, null) } catch (_: Exception) {}; throw e }
                    u
                }
                Log.i(TAG, "viewfinder picture ${p.stamp} in the gallery after ${android.os.SystemClock.uptimeMillis() - t0} ms")
                if (p.dropped) { val late = uri; withContext(Dispatchers.IO) { contentResolver.delete(late!!, null, null) }; return@launch }
                p.entry.complete(uri.toString())
                if (!isDestroyed) showThumb(uri!!, small, press)
            } catch (t: Throwable) { Log.w(TAG, "viewfinder picture", t); p.entry.complete(uri?.toString()) }
        }
    }

    // ---------- 1.5.149 (Tom): QR codes in photo mode while the Standard camera look is on ([QrCodes]) ----------

    /** The code in view: its badge on the viewfinder opens it. Nothing opens by itself. */
    private var qrShown: QrCodes.Code? = null
    private var qrCard: QrCard? = null
    /** Closed with ✕: not shown again while it stays in view. */
    private var qrClosed: String? = null
    private var qrSeenAt = 0L
    private var qrOn = false
    private var qrBusy = false
    private val qrTick = Runnable { scanQr() }

    private fun syncQr() {
        val want = resumed && lib.working.phone && !store.videoOn  // photos only (Tom)
        if (want == qrOn) return
        qrOn = want
        glView.removeCallbacks(qrTick)
        if (want) glView.postDelayed(qrTick, QR_EVERY_MS)
        else { showQr(null); qrClosed = null }
    }

    private fun scanQr() {
        if (!qrOn) return
        glView.postDelayed(qrTick, QR_EVERY_MS)
        val away = android.os.SystemClock.uptimeMillis() - qrSeenAt
        if (qrShown != null && away > QR_KEEP_MS && qrCard?.unfolded != true) showQr(null)
        if (away > QR_CLOSED_MS) qrClosed = null
        if (qrBusy || capturing || openMenu != null || !cameraUp || screenFlashView != null) return
        val r = renderer.previewRect
        val left = r[0].coerceAtLeast(0); val top = r[1].coerceAtLeast(0)
        val right = (r[0] + r[2]).coerceAtMost(glView.width); val bottom = (r[1] + r[3]).coerceAtMost(glView.height)
        if (right - left < 64 || bottom - top < 64) return
        val s = minOf(1f, 1080f / minOf(right - left, bottom - top))
        val bmp = Bitmap.createBitmap(((right - left) * s).toInt(), ((bottom - top) * s).toInt(), Bitmap.Config.ARGB_8888)
        qrBusy = true
        try {
            PixelCopy.request(glView, Rect(left, top, right, bottom), bmp, { res ->
                if (res != PixelCopy.SUCCESS) { qrBusy = false; bmp.recycle() }
                else lifecycleScope.launch {
                    try {
                        val text = withContext(Dispatchers.Default) {
                            val px = IntArray(bmp.width * bmp.height).also { bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height) }
                            QrCodes.decode(px, bmp.width, bmp.height)
                        }
                        if (text != null && qrOn) {
                            qrSeenAt = android.os.SystemClock.uptimeMillis()
                            val t = text.trim()
                            if (qrShown?.raw != t && qrClosed != t && qrCard?.unfolded != true) { qrClosed = null; showQr(QrCodes.parse(t)) }
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { Log.w(TAG, "QR", e) }
                    finally { qrBusy = false; bmp.recycle() }
                }
            }, Handler(mainLooper))
        } catch (e: Exception) { qrBusy = false; bmp.recycle(); Log.w(TAG, "QR copy", e) }
    }

    /** 1.5.155: the card at the bottom of the viewfinder ([QrCard]); null takes it away. */
    private fun showQr(c: QrCodes.Code?) {
        qrShown = c
        qrCard?.let { old -> old.animate().cancel(); uiHost.removeView(old) }
        qrCard = null
        if (c == null) return
        val card = QrCard(this, c, onAct = { a -> if (a.open) openQr(c, a) else copyQr(a) }, onClose = { qrClosed = c.raw; showQr(null) })
        uiHost.addView(card)
        qrCard = card
        placeQr()
        card.alpha = 0f; card.translationY = dp(12f).toFloat()
        card.animate().alpha(1f).translationY(0f).setDuration(160).start()
    }

    /** Above the creative panel, away while a menu is open, no wider than it needs to be with the phone held sideways. */
    private fun placeQr() {
        val card = qrCard ?: return
        card.visibility = if (openMenu == null) View.VISIBLE else View.GONE
        val over = cbar?.takeIf { it.visibility == View.VISIBLE }?.height ?: 0
        val w = trayWidth() - dp(24f)
        card.layoutParams = FrameLayout.LayoutParams(minOf(w, dp(440f)), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            .apply { bottomMargin = over + dp(12f) }
    }

    private fun copyQr(a: QrCodes.Act): Boolean = try {
        val clip = android.content.ClipData.newPlainText("QR", a.value)
        if (a.secret && android.os.Build.VERSION.SDK_INT >= 33) clip.description.extras = android.os.PersistableBundle().apply { putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true) }
        (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(clip)
        true
    } catch (e: Exception) { Log.w(TAG, "QR copy text", e); false }

    private fun openQr(c: QrCodes.Code, a: QrCodes.Act): Boolean {
        val uri = Uri.parse(a.value)
        val go = when (c.kind) {
            QrCodes.Kind.WIFI -> c.wifi?.let { joinWifi(it) }
            QrCodes.Kind.PHONE -> Intent(Intent.ACTION_DIAL, uri)
            QrCodes.Kind.MAIL, QrCodes.Kind.SMS -> Intent(Intent.ACTION_SENDTO, uri)
            QrCodes.Kind.PLACE -> Intent(Intent.ACTION_VIEW, uri)
            else -> Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        }
        return try { startActivity(go!!); true } catch (e: Exception) { Log.w(TAG, "QR open", e); flash("No app can open this"); false }
    }

    /** Android's own "save this network?" screen; null for security it can't add (old WEP). */
    private fun joinWifi(w: QrCodes.Wifi): Intent? = try {
        val s = android.net.wifi.WifiNetworkSuggestion.Builder().setSsid(w.ssid).setIsHiddenSsid(w.hidden)
        when (w.security) {
            "" -> s.build()
            "SAE" -> s.setWpa3Passphrase(w.password).build()
            "WPA", "WPA2", "WPA/WPA2", "WPA2/WPA3" -> s.setWpa2Passphrase(w.password).build()
            else -> null
        }?.let { n -> Intent(android.provider.Settings.ACTION_WIFI_ADD_NETWORKS).putParcelableArrayListExtra(android.provider.Settings.EXTRA_WIFI_NETWORK_LIST, arrayListOf(n)) }
    } catch (e: Exception) { Log.w(TAG, "QR Wi-Fi", e); null }

    // ---------- layout ----------

    private fun dp(v: Float) = Ui.dp(this, v)

    private fun sizePreview() {
        val dm = resources.displayMetrics
        val controls = dp(64f + 104f) + if (pinnedBar.visibility == View.VISIBLE) dp(52f) else 0
        // 1.2.9: the height left between the bars (3-button navigation takes its own strip at the bottom).
        val h = minOf(dm.widthPixels * (if (store.videoOn) 16 else 4) / (if (store.videoOn) 9 else 3), SystemBars.usableHeight(this) - controls)
        val frame = findViewById<FrameLayout>(R.id.previewFrame)
        if (frame.layoutParams.height != h) { frame.layoutParams.height = h; frame.requestLayout() }
    }

    // ---------- pinned bar ----------

    private val pinnedValues = HashMap<String, TextView>()
    /** 1.5.88: the open quick menu's Grain tile value, kept live by [refreshPinnedValues]. */
    private var qGrainValue: TextView? = null
    private var boxL: FrameLayout? = null
    private var boxR: FrameLayout? = null
    private var boxE: FrameLayout? = null
    /** 1.5.178 (Tom: the height under the preview is there either way, so the boxes may use it): one height for the boxes
     *  above the shutter and beside it. */
    private val BOX_H = 60f
    /** Sideways the boxes above the shutter are turned: this long as the phone is held (video leaves less height). */
    private fun turnedBoxW() = dp(if (store.videoOn) 72f else 84f)
    /** How much of the screen's height the boxes above the shutter take, as the phone is held now. */
    private fun topBoxesH() = if (sideways()) turnedBoxW() else dp(BOX_H)

    /**
     * 1.5.176 (Tom: the space between the exposure boxes and the row below was wasted): the two rows sit close together
     * (ROWS_GAP above the shutter), in the middle of the height under the preview.
     */
    private fun balanceBottom(row: View) {
        val shown = pinnedBar.visibility == View.VISIBLE && pinnedBar.childCount > 0
        if (!shown) { if (row.paddingBottom != 0) row.post { row.setPadding(row.paddingLeft, 0, row.paddingRight, 0) }; return }
        val (edge, gap) = bottomGaps(pinnedBar.height + row.height)
        if (Math.abs(pinnedBar.layoutParams.height - edge - topBoxesH()) <= 1 && pinnedBar.paddingTop == edge && row.paddingBottom == edge - gap) return
        pinnedBar.post { setBottomGaps(row, edge, gap) }
    }
    private val ROWS_GAP = 12f
    /** The gap above and below the two rows, and the one between them, in a height of [total]. */
    private fun bottomGaps(total: Int): Pair<Int, Int> {
        val free = (total - topBoxesH() - dp(72f)).coerceAtLeast(0)
        val gap = minOf(dp(ROWS_GAP), free / 3)
        return (free - gap) / 2 to gap
    }
    private fun setBottomGaps(row: View, edge: Int, gap: Int) {
        pinnedBar.setPadding(pinnedBar.paddingLeft, edge, pinnedBar.paddingRight, 0)
        pinnedBar.layoutParams = pinnedBar.layoutParams.apply { height = edge + topBoxesH() }
        // The shutter is centred in its row: the padding leaves it [gap] under the boxes.
        row.setPadding(row.paddingLeft, 0, row.paddingRight, edge - gap)
        if (strip != null) updateStrip()
    }

    /** Width of the boxes beside the shutter, and their distance from it. */
    private fun sideBoxW() = minOf(dp(96f), (resources.displayMetrics.widthPixels - dp(36f)) / 2 - dp(36f) - SIDE_GAP - dp(48f + 10f)).coerceAtLeast(dp(40f))
    private val SIDE_GAP get() = dp(14f)

    /** Top bar: boxes 1-3 (Settings › Controls › Your screen). Any item can sit in any box. */
    private fun buildPinnedBar() {
        pinnedBar.removeAllViews()
        pinnedValues.clear()
        lockViews.clear()
        val boxes = store.boxesFor(store.videoOn)
        val top = boxes.take(3).filter { it != "none" }
        pinnedBar.visibility = if (top.isEmpty()) View.GONE else View.VISIBLE
        // Same 18dp margin on both sides as the shutter row; 6dp between boxes.
        pinnedBar.setPadding(dp(18f), pinnedBar.paddingTop, dp(18f), pinnedBar.paddingBottom)
        pinnedBar.gravity = Gravity.CENTER
        val barW = resources.displayMetrics.widthPixels - dp(32f)
        for (id in top) {
            if (id == "ev" && store.valueStyle == "slider") {
                // The slider takes all the free width (at least ~45 % of the row); the value is 30dp wide.
                val row = Ui.slider(this, "Exposure", -9, 9, evThirds, 0, fmt = { Look.evLabel(it / 3f) }, labelWidthDp = 0f, valueWidthDp = 34f,
                    onDone = { prefs.edit().putInt("ev3", it).apply(); if (openMenu == "exp") refreshOpenMenu() }) { evThirds = it; lookChanged(save = false) }
                row.minimumWidth = (barW * 0.45f).toInt()
                row.addView(TextView(this).apply { text = "EV"; textSize = 12f; typeface = Ui.mono; setTextColor(Ui.MUTED) }, 0,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4f) })
                pinnedBar.addView(row, LinearLayout.LayoutParams(0, dp(44f), 1f))
                continue
            }
            if (sideways()) {
                // 1.5.33: sideways, each box is turned upright (its text reads as the phone is held).
                // 1.5.176: in line with the boxes and the shutter below, not spread over the whole width.
                val thick = dp(BOX_H)
                val v = boxView(id, turnedBoxW(), thick, top = true).apply { rotation = uiTarget(); setTag(R.id.pinned, "turn") }
                val cell = FrameLayout(this).apply { clipChildren = false }
                cell.addView(v, FrameLayout.LayoutParams(turnedBoxW(), thick, Gravity.CENTER))
                val pitch = dp(36f) + SIDE_GAP + sideBoxW() / 2
                val lp = LinearLayout.LayoutParams(pitch, turnedBoxW())
                pinnedBar.addView(cell, lp)
                continue
            }
            val v = boxView(id, dp(120f), dp(BOX_H), top = true)
            val lp = LinearLayout.LayoutParams(0, dp(BOX_H), 1f).apply { if (pinnedBar.childCount > 0) marginStart = dp(6f) }
            pinnedBar.addView(v, lp)
        }
        pinnedBar.layoutParams = pinnedBar.layoutParams.apply { height = topBoxesH() + dp(14f) }
        pinnedBar.setPadding(pinnedBar.paddingLeft, 0, pinnedBar.paddingRight, 0)
        findViewById<View>(R.id.shutterRow).let { r -> r.post { balanceBottom(r) } }
        pinnedSideways = sideways()
        refreshPinnedValues()
    }

    /** One box: a value button, a lock, the d-pad, DISP or Q, sized to [w] x [h]. */
    private fun boxView(id: String, w: Int, h: Int, top: Boolean): View {
        fun pill(label: String, valueId: String?, desc: String, onClick: () -> Unit): View {
            val p = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f))
                val side = dp(if (top && sideways()) 3f else 6f)
                setPadding(side, dp(2f), side, dp(2f)); contentDescription = desc
                setOnClickListener { onClick() }
            }
            p.addView(TextView(this).apply { text = label; textSize = 10f; typeface = Ui.mono; gravity = Gravity.CENTER; setTextColor(Ui.MUTED); maxLines = 1 })
            if (valueId != null) {
                val v = TextView(this).apply { textSize = if (!top) 13f else if (!sideways()) 17f else if (store.videoOn) 13f else 15f; typeface = Ui.mono; gravity = Gravity.CENTER; setTextColor(valueColour(valueId)); maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END }
                p.addView(v); pinnedValues[valueId] = v
            }
            return p
        }
        return when (id) {
            "ev" -> pill("EV", "ev", "Exposure") { if (tappedTwice("box:ev")) resetValue("ev") else toggleMenu("exp", null, "ev") }
            "shutter" -> pill("S", "shutter", "Shutter speed") { if (tappedTwice("box:shutter")) resetValue("shutter") else toggleMenu("exp", null, "shutter") }
            "iso" -> pill("ISO", "iso", "ISO") { if (tappedTwice("box:iso")) resetValue("iso") else toggleMenu("exp", null, "iso") }
            "wb" -> pill("WB", "wb", "White balance") { toggleMenu("wb", null) }
            "look" -> pill("LOOK", "look", "Look") { toggleMenu("looks", null) }
            "strength" -> pill("STR", "strength", "Strength") { toggleMenu("base", null) }
            "disp" -> pill("DISP", "disp", "DISP: next view") { nextDispView() }
            "vformat" -> pill("VIDEO", "vformat", "Video format") { toggleMenu("quick", null) }
            "flash" -> pill(if (store.videoOn) "LIGHT" else "FLASH", "flash", "Flash") { runAction(if (store.videoOn) "torch" else "flash") }
            "mode" -> modeSwitchView(compact = false)
            "creative" -> pill("CREATIVE", "creative", "Creative modes") { toggleMenu("creative", null) }
            "lock", "ael", "afl", "cycle" -> {
                val kind = when (id) { "ael" -> "ae"; "afl" -> "af"; "cycle" -> "cycle"; else -> "both" }
                val label = when (id) { "ael" -> "AE-L"; "afl" -> "AF-L"; "cycle" -> cycleLabel(); else -> "AE/AF-L" }
                val v = lockButtonView(kind, label, 10f, 10f, round = false, icon = true, sp = 10f)
                v
            }
            "pad" -> padView(minOf(w, h, dp(96f)) / 3)
            else -> Boxes.qBoxNum(id)?.let { k ->
                // 1.5.47 (Tom): the box says which quick menu it opens.
                pill("Q$k", null, store.quickName(k)) { toggleMenu(Controls.quickId(k), null) }.apply { (this as LinearLayout).getChildAt(0).let { (it as TextView).textSize = 15f; it.setTextColor(Ui.PAPER) } }
            } ?: View(this)
        }
    }

    /** The on-screen d-pad: the four swipe actions as keys. */
    private fun padView(cell: Int): FrameLayout {
        val f = FrameLayout(this)
        for ((dir, x, y) in listOf(Triple('u', 1, 0), Triple('l', 0, 1), Triple('r', 2, 1), Triple('d', 1, 2))) {
            val action = store.dpad(dir)
            val icon = ActionIcons.icon(action)
            val key: View = if (icon != null) ImageView(this).apply {
                setImageResource(icon); imageTintList = android.content.res.ColorStateList.valueOf(if (action == "none") Ui.MUTED else Ui.PAPER)
                setPadding(cell / 5, cell / 5, cell / 5, cell / 5)
            } else TextView(this).apply { text = ActionIcons.short(action); textSize = 9f; typeface = Ui.mono; gravity = Gravity.CENTER; setTextColor(Ui.PAPER) }
            key.background = Ui.rounded(Ui.C3, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f))
            key.contentDescription = Controls.actionName(action)
            if (action == "compare") {
                // Hold to compare: the look is off while the key is held.
                key.setOnTouchListener { _, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> setBypass(true)
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> setBypass(compareOn)
                    }
                    true
                }
            } else key.setOnClickListener { if (action != "none") runAction(action, dir) }
            f.addView(key, FrameLayout.LayoutParams(cell - dp(2f), cell - dp(2f)).apply { leftMargin = x * cell + dp(1f); topMargin = y * cell + dp(1f) })
        }
        f.layoutParams = FrameLayout.LayoutParams(cell * 3, cell * 3)
        return f
    }

    private fun refreshBoxValues() = refreshPinnedValues()

    private fun refreshPinnedValues() {
        syncVideoHold()
        for (id in EXPOSURE_IDS) showExposureValue(pinnedValues[id], id)
        pinnedValues["wb"]?.text = wbLabel()
        wbNowLabel?.takeIf { it.isAttachedToWindow }?.text = wbKelvinText(awbIndex)
        pinnedValues["look"]?.text = lib.active?.name ?: "None"
        pinnedValues["strength"]?.text = if (lib.working.phone) "—" else "${lib.working.strength}"
        pinnedValues["disp"]?.text = "${store.dispIndex + 1}/${store.dispViews.size}"
        pinnedValues["vformat"]?.text = videoMode()?.label ?: "—"
        pinnedValues["flash"]?.apply {
            text = flashLabel()
            // 1.5.61: the state's icon beside its name.
            val d = getDrawable(flashIcon())!!.mutate().apply { setTint(currentTextColor); val s = dp(14f); setBounds(0, 0, s, s) }
            setCompoundDrawables(d, null, null, null); compoundDrawablePadding = dp(4f)
        }
        pinnedValues["creative"]?.text = tileState("creative").first
        // 1.5.88: the Grain tile's Auto amount follows the live ISO.
        qGrainValue?.takeIf { it.isAttachedToWindow }?.text = tileState("grain").first
        updateCreativeBar()

    }

    // ---------- AE / AF lock ----------

    private fun setLocks(ae: Boolean? = null, af: Boolean? = null) {
        if (ae != null) { aeLock = ae; camera.setAeLock(ae) }
        if (af != null) { afLock = af; camera.setAfLock(af) }
        refreshOverlay(); paintLocks(); refreshPinnedValues()
        if (af != null) applyFaceAf()
        if (openMenu == "focus" || Controls.quickNum(openMenu) != null) refreshOpenMenu()
    }

    /** [which]: "both" (all on, or all off when both are on) · "ae" · "af". */
    private fun toggleLock(which: String) {
        when (which) {
            "ae" -> setLocks(ae = !aeLock)
            "af" -> setLocks(af = !afLock)
            // Off → AE → AF → AE + AF → off
            "cycle" -> when {
                !aeLock && !afLock -> setLocks(ae = true, af = false)
                aeLock && !afLock -> setLocks(ae = false, af = true)
                !aeLock && afLock -> setLocks(ae = true, af = true)
                else -> setLocks(ae = false, af = false)
            }
            else -> { val v = !(aeLock && afLock); setLocks(ae = v, af = v) }
        }
        if (store.haptics) glView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        flash(when { aeLock && afLock -> "AE + AF locked"; aeLock -> "AE locked"; afLock -> "AF locked"; else -> "Unlocked" })
    }

    /** Long-press on a lock button: Settings › Controls, scrolled to the Lock button group. */
    private fun openLockSettings() {
        startActivity(Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, "controls").putExtra(SettingsActivity.EXTRA_GROUP, "lock"))
    }

    private fun lockOn(kind: String) = when (kind) { "ae" -> aeLock; "af" -> afLock; "cycle" -> aeLock || afLock; else -> aeLock && afLock }
    private fun cycleLabel() = when { aeLock && afLock -> "AE+AF"; aeLock -> "AE-L"; afLock -> "AF-L"; else -> "AE/AF" }

    private fun paintLocks() {
        for ((v, kind) in lockViews) {
            val on = lockOn(kind)
            v.background = Ui.rounded(if (on) Ui.ACCENT else Ui.CHIP, (if (v.tag == "round") dp(24f) else dp(Ui.R_CONTROL)).toFloat(), if (on) 0 else Ui.LINE, if (on) 0 else dp(1f))
            val g = v as? ViewGroup
            for (i in 0 until (g?.childCount ?: 0)) {
                when (val c = g!!.getChildAt(i)) {
                    is TextView -> { c.setTextColor(if (on) Ui.ON else Ui.PAPER); if (kind == "cycle") c.text = cycleLabel() }
                    is ImageView -> c.imageTintList = android.content.res.ColorStateList.valueOf(if (on) Ui.ON else Ui.PAPER)
                }
            }
            if (v is TextView) v.setTextColor(if (on) Ui.ON else Ui.PAPER)
        }
    }

    /** A lock toggle: lock icon over [label] (or label only when [icon] is false). */
    private fun lockButtonView(kind: String, label: String, wDp: Float, hDp: Float, round: Boolean, icon: Boolean, sp: Float): View {
        val v = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            tag = if (round) "round" else "box"
            contentDescription = when (kind) { "ae" -> "Exposure lock"; "af" -> "Focus lock"; else -> "Exposure and focus lock" }
            setOnClickListener { toggleLock(kind) }
            setOnLongClickListener { openLockSettings(); true }
        }
        if (icon) v.addView(ImageView(this).apply { setImageResource(R.drawable.ic_lock) }, LinearLayout.LayoutParams(dp(18f), dp(18f)))
        v.addView(TextView(this).apply { text = label; textSize = sp; typeface = Ui.condensed; gravity = Gravity.CENTER; maxLines = 1 },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        v.layoutParams = FrameLayout.LayoutParams(dp(wDp), dp(hDp))
        lockViews += v to kind
        return v
    }

    // ---------- on-screen d-pad (optional) and lock button ----------

    /** Boxes L and R beside the shutter. */
    private fun buildPad() {
        pad.visibility = View.GONE; lockBtn.visibility = View.GONE
        val row = findViewById<FrameLayout>(R.id.shutterRow)
        if (boxL == null) { boxL = FrameLayout(this); boxR = FrameLayout(this); boxE = FrameLayout(this); row.addView(boxL); row.addView(boxR); row.addView(boxE) }
        val L = boxL!!; val R = boxR!!; val E = boxE!!
        L.removeAllViews(); R.removeAllViews(); E.removeAllViews()
        val boxes = store.boxesFor(store.videoOn)
        // L and R mirror each other around the shutter: same width, same gap. The thumbnail (48dp) sits at the far left.
        val contentW = resources.displayMetrics.widthPixels - dp(36f)
        val centre = contentW / 2
        val gap = SIDE_GAP
        val w = sideBoxW()
        val h = dp(96f)
        fun fill(host: FrameLayout, id: String, unused: Int, left: Boolean) {
            host.layoutParams = FrameLayout.LayoutParams(w, h).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                marginStart = if (left) centre - dp(36f) - gap - w else centre + dp(36f) + gap
            }
            host.visibility = if (id == "none") View.GONE else View.VISIBLE
            if (id == "none") return
            val bw = if (id == "pad") minOf(w, dp(96f)) else minOf(w, dp(92f))
            val bh = if (id == "pad") bw else dp(BOX_H)
            val v = boxView(id, bw, bh, top = false)
            host.addView(v, FrameLayout.LayoutParams(bw, bh, Gravity.CENTER))
        }
        fill(L, boxes[3], w, true)
        fill(R, boxes[4], w, false)
        // 1.3.11: box E, a 48-dp square at the far right, mirrors the thumbnail at the far left.
        val e = boxes.getOrElse(Boxes.SMALL) { "none" }
        val sq = dp(48f)
        E.layoutParams = FrameLayout.LayoutParams(sq, sq).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        E.visibility = if (e == "none") View.INVISIBLE else View.VISIBLE
        if (e != "none") E.addView(boxView(e, sq, sq, top = false), FrameLayout.LayoutParams(sq, sq, Gravity.CENTER))
        // 1.5.112 (Tom: the box at the far right should match the thumbnail opposite): same square, corner and edge.
        thumb.background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f))
        thumb.setPadding(dp(1f), dp(1f), dp(1f), dp(1f))
        paintLocks()
        refreshPinnedValues()
    }

    // ---------- 1.5.48: graduated ND line on the preview ----------

    private fun gndWanted() = store.filterOn("gnd") && !store.videoOn && !front
    /** 1.5.72: the bloom / mist filters in use (photo, either camera); 1.5.74: both may be on. */
    // 1.5.97 (Tom): also in video (preview, recording and the RAW negative's development), like the look's WB and bleach.
    private fun diffuseWanted(): List<Diffuse> =
        listOfNotNull(store.bloom.takeIf { store.filterOn("bloom") && it.on }, store.mist.takeIf { store.filterOn("mist") && it.on })
    /** Puts the filters that are on into a shot (single photos and merges alike). */
    private fun applyFilters(shot: CameraController.Shot) {
        shot.gnd = if (gndWanted()) store.gnd else null
        shot.diffuse = diffuseWanted()
    }
    private fun syncDiffuse() {
        val d = diffuseWanted()
        if (::renderer.isInitialized && renderer.diffuse != d) { renderer.diffuse = d; if (::glView.isInitialized) glView.requestRender() }
    }
    /** 1.5.181: the Infrared filter is part of the look on screen ([look]), and so of every photo and merge. */
    private fun syncIr() {
        if (!::renderer.isInitialized) return
        val l = look()
        if (renderer.look.response != l.response || renderer.look.responseAmt != l.responseAmt) { renderer.look = l; if (::glView.isInitialized) glView.requestRender() }
    }
    private fun syncGnd() {
        val g = if (gndWanted()) store.gnd else null
        if (::renderer.isInitialized && renderer.gnd != g) { renderer.gnd = g; if (::glView.isInitialized) glView.requestRender() }
        if (::overlay.isInitialized && overlay.gnd != g) overlay.gnd = g
    }
    /** 0 = not dragging, 1 = moving the line, 2 = turning it. */
    private var gndDrag = 0
    private var gndLastX = 0f; private var gndLastY = 0f

    private fun gndTouch(ev: MotionEvent): Boolean {
        if (!gndWanted() || openMenu != null) { gndDrag = 0; return false }
        val g = store.gnd
        val geo = overlay.gndGeometry(g)
        val pr = renderer.previewRect
        if (pr[2] <= 0 || pr[3] <= 0) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val dRot = Math.hypot((ev.x - geo[2]).toDouble(), (ev.y - geo[3]).toDouble())
                val dLine = abs((ev.x - geo[0]) * geo[4] + (ev.y - geo[1]) * geo[5])
                gndDrag = when { dRot < dp(30f) -> 2; dLine < dp(28f) -> 1; else -> 0 }
                gndLastX = ev.x; gndLastY = ev.y
                return gndDrag != 0
            }
            MotionEvent.ACTION_MOVE -> {
                if (gndDrag == 0) return false
                val ng = if (gndDrag == 1) {
                    // Only across the line counts: moving along it changes nothing you'd see.
                    val dx = ev.x - gndLastX; val dy = ev.y - gndLastY
                    val along = dx * geo[4] + dy * geo[5]
                    g.copy(cu = (g.cu + along * geo[4] / pr[2]).coerceIn(0f, 1f), cv = (g.cv + along * geo[5] / pr[3]).coerceIn(0f, 1f))
                } else {
                    var a = Math.toDegrees(kotlin.math.atan2((ev.y - geo[1]).toDouble(), (ev.x - geo[0]).toDouble())).toFloat()
                    if (a > 90f) a -= 180f; if (a < -90f) a += 180f
                    // Snaps to level and to upright within 3°.
                    if (abs(a) < 3f) a = 0f
                    g.copy(angle = a)
                }
                gndLastX = ev.x; gndLastY = ev.y
                store.gnd = ng; syncGnd()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val was = gndDrag != 0
                gndDrag = 0
                if (was) { cbarKey = null; updateCreativeBar() }
                return was
            }
        }
        return gndDrag != 0
    }

    // ---------- gestures ----------

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPreviewGestures() {
        var downX = 0f; var downY = 0f; var longPressed = false
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (openMenu == null && itemBadgeTapped(e)) return true
                if (openMenu != null) closeMenu() else focusAt(e.x, e.y)
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean { doubleTap(); return true }
            override fun onLongPress(e: MotionEvent) {
                // Long press: its own action (Settings › Controls › Gestures); "Hold to compare" keeps the look off while held.
                if (store.longPress == "compare") { longPressed = true; setBypass(true) }
                else { if (store.haptics) glView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); runAction(store.longPress) }
            }
        })
        val threshold = dp(48f)
        var fingers = 1; var twoDone = false; var cx0 = 0f; var cy0 = 0f
        fun cx(ev: MotionEvent) = (0 until ev.pointerCount).sumOf { ev.getX(it).toDouble() }.toFloat() / ev.pointerCount
        fun cy(ev: MotionEvent) = (0 until ev.pointerCount).sumOf { ev.getY(it).toDouble() }.toFloat() / ev.pointerCount
        glView.setOnTouchListener { _, ev ->
            if (gndTouch(ev)) return@setOnTouchListener true
            // 1.5.41 (Tom): two-finger swipes, as the phone is held (since 1.5.205 by default up/down = flip camera, sideways = photo / video).
            if (ev.pointerCount > 1 || fingers > 1) {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_POINTER_DOWN -> if (fingers == 1) {
                        fingers = 2; twoDone = false; cx0 = cx(ev); cy0 = cy(ev)
                        detector.onTouchEvent(MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL })
                        if (longPressed) setBypass(compareOn)
                    }
                    MotionEvent.ACTION_POINTER_UP -> if (!twoDone) {
                        twoDone = true
                        val dx = cx(ev) - cx0; val dy = cy(ev) - cy0
                        if (maxOf(abs(dx), abs(dy)) > threshold) {
                            val dir = userDir(if (abs(dx) > abs(dy)) (if (dx > 0) 'r' else 'l') else (if (dy > 0) 'd' else 'u'))
                            if (store.haptics) glView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            val act = store.two(dir)
                            when (act) {
                                "none" -> {}
                                "flip" -> if (flipCamera()) flash(if (front) "Front camera" else "Back camera")
                                "video" -> { val was = store.videoOn; toggleVideo(); if (store.videoOn != was) flash(if (store.videoOn) "Video" else "Photo") }
                                else -> runAction(act, dir)
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> fingers = 1
                }
                return@setOnTouchListener true
            }
            detector.onTouchEvent(ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = ev.x; downY = ev.y; longPressed = false; fingers = 1 }
                MotionEvent.ACTION_UP -> {
                    if (longPressed) setBypass(compareOn)
                    else {
                        val dx = ev.x - downX; val dy = ev.y - downY
                        if (maxOf(abs(dx), abs(dy)) > threshold) swipe(userDir(if (abs(dx) > abs(dy)) (if (dx > 0) 'r' else 'l') else (if (dy > 0) 'd' else 'u')))
                    }
                }
                MotionEvent.ACTION_CANCEL -> if (longPressed) setBypass(compareOn)
            }
            true
        }
    }

    /** 1.5.29 (Tom): with the phone sideways, a swipe means the direction as you hold it (up = towards the sky). */
    private fun userDir(screen: Char): Char {
        val order = "urdl" // clockwise
        val i = order.indexOf(screen)
        return order[(i + deviceOrientation / 90) % 4]
    }

    /**
     * 1.5.29 (Tom: sideways the controls stopped making sense): the screen stays portrait, as in the stock camera, but
     * the icons, the small boxes, the hints and the text over the preview turn to stay upright as the phone is held.
     * Wide controls (the exposure pills, the look name) keep their place and reading direction.
     */
    private lateinit var uiHost: FrameLayout
    private var pendingOrientation = -1
    private var pendingSince = 0L
    private val ORIENT_SETTLE_MS = 250L
    private var pinnedSideways = false
    /** Phone held sideways (the controls turn; menus and boxes take the sideways layout). */
    private fun sideways() = deviceOrientation == 90 || deviceOrientation == 270
    private fun uiTarget() = -(if (deviceOrientation > 180) deviceOrientation - 360 else deviceOrientation).toFloat()
    /** The menu's width as the phone is held: the preview's height when sideways. */
    private fun trayWidth(): Int = if (sideways() && ::uiHost.isInitialized && uiHost.layoutParams.width > 0) uiHost.layoutParams.width else resources.displayMetrics.widthPixels

    private fun applyUiRotation(animate: Boolean) {
        val target = uiTarget()
        // 1.5.33: the menu / hint layer: the preview's rectangle in the phone's own frame.
        if (::uiHost.isInitialized) {
            val pf = uiHost.parent as View
            val side = sideways()
            val w = if (side) pf.height else ViewGroup.LayoutParams.MATCH_PARENT
            val h = if (side) pf.width else ViewGroup.LayoutParams.MATCH_PARENT
            val lp = uiHost.layoutParams as FrameLayout.LayoutParams
            val resized = lp.width != w || lp.height != h
            if (side && pf.height <= 0) pf.post { applyUiRotation(false) }
            // 1.5.63: a turn still animating must never land after a later, direct one (that left the menus and the
            // creative bar drawn sideways over a portrait screen). Cancel it, and check the angle when a turn ends.
            uiHost.animate().cancel()
            if (resized) { uiHost.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER); uiHost.rotation = target }
            else if (animate) uiHost.animate().rotation(target).setDuration(220).withEndAction { uiHost.rotation = uiTarget() }.start()
            else uiHost.rotation = target
            if (resized && openMenu != null) { if (side) fitPreviewAbove(0); refreshOpenMenu() }
            if (resized) { updateCreativeBar(); uiHost.post { placeQr() } }
            overlay.lookTitle = if (side) lookName.text.toString() else null
            if (pinnedSideways != side) buildPinnedBar()
        }
        for (i in 0 until pinnedBar.childCount) (pinnedBar.getChildAt(i) as? FrameLayout)?.getChildAt(0)?.let { p ->
            if (p.getTag(R.id.pinned) == "turn") { p.animate().cancel(); if (animate) p.animate().rotation(target).setDuration(220).start() else p.rotation = target }
        }
        val views = ArrayList<View>()
        listOf(R.id.flip, R.id.info).forEach { id -> findViewById<View>(id)?.let { views += it } }
        lensBtn?.let { views += it }
        views += thumb
        (modeSwitchTop as? ViewGroup)?.let { g -> for (i in 0 until g.childCount) views += g.getChildAt(i) }
        listOf(boxL, boxR, boxE).forEach { host ->
            host ?: return@forEach
            for (i in 0 until host.childCount) {
                val c = host.getChildAt(i)
                val w = c.layoutParams?.width ?: 0; val h = c.layoutParams?.height ?: 0
                // Only (nearly) square boxes turn: a wide one would spill over its neighbours.
                if (w > 0 && h > 0 && w <= h * 1.35f && h <= w * 1.35f) views += c
            }
        }
        for (v in views) {
            v.animate().cancel()
            // The shortest way round (e.g. 90 → −90 through 0, never a full turn).
            if (animate) v.animate().rotation(target).setDuration(220).start() else v.rotation = target
        }
        overlay.uiRotation = ((target.toInt() % 360) + 360) % 360
        if (strip != null) updateStrip()
    }

    private fun swipe(dir: Char) {
        val opposite = mapOf('u' to 'd', 'd' to 'u', 'l' to 'r', 'r' to 'l')[dir]
        if (openMenu != null && openDir == opposite) { closeMenu(); return }
        val action = store.dpad(dir)
        if (action == "none") return
        if (store.haptics) glView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        runAction(action, dir)
    }

    private fun doubleTap() = runAction(store.doubleTap)

    /** Front ↔ back. 1.5.76 (Tom): also while recording, into the same clip (the frame holds for the moment the switch takes). */
    private fun flipCamera(): Boolean {
        val rm = recMode
        if (recorder != null) {
            if (negRecorder != null) {
                TrAlert(this).setTitle("Can't switch cameras")
                    .setMessage("RAW video records from the back camera only, so the camera can't be switched while it records.\n\n" +
                        "To switch between front and back in one clip, set Codec to H.264 or HEVC (without +RAW) before you start recording.")
                    .setPositiveButton("OK", null).show()
                return false
            }
            if (rm == null || rm.highSpeed) { flash("Can't switch cameras in a high-speed clip"); return false }
            val otherLens = Lenses.chosen(this, !front)
            if (VideoPlan.switchMode(rm, VideoCaps.get(this, !front, otherLens?.id).modes) == null) {
                flash(if (front) "The back camera can't record this clip's format" else "The front camera can't record this clip's format"); return false
            }
            if (store.haptics) glView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        front = !front
        syncLens()
        recorder?.newCamera()
        surfaceTexture?.let { camera.neutral = neutral; camera.open(front, it, useRaw, videoSetup()) }
        if (recorder != null) { syncScreenTorch(); refreshOverlay(); refreshPinnedValues() }
        return true
    }

    // ---------- 1.5.71: other lenses (ultra-wide, tele, macro) where the phone lets apps use them ----------

    private var lensBtn: TextView? = null

    /** The chosen lens of this side to the camera, and the lens button to match. */
    private fun syncLens() {
        lens = Lenses.chosen(this, front)
        camera.lens = lens
        updateLensButton()
    }

    /** The "1×" button left of the flip button; only when this side has more than one lens. */
    private fun updateLensButton() {
        val flip = findViewById<View>(R.id.flip) ?: return
        val bar = flip.parent as LinearLayout
        val many = Lenses.get(this).side(front).size > 1
        var b = lensBtn
        if (!many) { b?.visibility = View.GONE; spaceModeSwitch(); return }
        if (b == null) {
            b = TextView(this).apply {
                gravity = Gravity.CENTER; textSize = 12.5f; typeface = Fonts.sansSemi
                includeFontPadding = false
                background = topSurface(); setTextColor(topInk())
                setPadding(dp(4f), 0, dp(4f), 0); minWidth = dp(36f)
                contentDescription = "Lens"
                setOnClickListener { nextLens() }
                setOnLongClickListener { v -> lensMenu(v); true }
            }
            bar.addView(b, bar.indexOfChild(flip), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36f)).apply { marginEnd = dp(4f) })   // + flip's own 4 dp of air
            lensBtn = b
        }
        b.visibility = View.VISIBLE
        b.text = lens?.short ?: "1×"
        spaceModeSwitch()
    }

    /** 8 dp from the switch to what follows it: the lens button, or flip (which draws 4 dp of that itself). */
    private fun spaceModeSwitch() {
        val v = modeSwitchTop ?: return
        v.layoutParams = (v.layoutParams as LinearLayout.LayoutParams).apply { marginEnd = dp(if (lensBtn?.visibility == View.VISIBLE) 8f else 4f) }
    }

    /** Tap: the next lens on this side (wide → main → tele → macro). */
    private fun nextLens() {
        if (recorder != null) { flash("Stop recording first"); return }
        val n = Lenses.next(this, lens, front) ?: run { flash("This phone gives apps one ${if (front) "front" else "back"} camera"); return }
        useLens(n)
    }

    private fun useLens(n: Lenses.Lens) {
        if (n.key == lens?.key) return
        Lenses.choose(this, n)
        syncLens()
        flash("${Tr.t(n.label)} ${n.short}" + if (!n.raw && useRaw) " · " + Tr.t("JPEG only") else "")
        surfaceTexture?.let { camera.neutral = neutral; camera.open(front, it, useRaw, videoSetup()) }
    }

    /** Hold: every lens of this side with what it can do. */
    private fun lensMenu(anchor: View) {
        if (recorder != null) { flash("Stop recording first"); return }
        val side = Lenses.get(this).side(front)
        val pm = ThemedPopup(this, anchor)
        side.forEachIndexed { i, l ->
            pm.menu.add(0, i, i, (if (l.key == lens?.key) "✓  " else "") + "${Tr.t(l.label)} ${l.short} · ${l.features()}")
        }
        pm.setOnMenuItemClickListener { item -> side.getOrNull(item.itemId)?.let { useLens(it) }; true }
        pm.show()
    }

    /** Looks the next / previous actions walk through: No look, then Quick (or All mine when Quick is empty). */
    private fun lookSequence(): List<String?> {
        // 1.5.103: with the film strip, next / previous walk the strip's own set.
        if (store.looksLayout == "strip") stripLooks().map { it.id }.ifEmpty { null }?.let { return it }
        val quick = lib.folderById(LookFolder.QUICK)?.let { lib.folderLooks(it) }.orEmpty()
        val src = quick.ifEmpty { lib.folderById(LookFolder.MINE)?.let { lib.folderLooks(it) }.orEmpty() }
        return listOf<String?>(null) + src.map { it.id }
    }

    private fun stepLook(delta: Int) {
        val seq = lookSequence()
        val i = seq.indexOf(lib.activeId).let { if (it < 0) 0 else it }
        lib.activate(seq[(i + delta + seq.size) % seq.size]); lookChanged(); refreshOpenMenu()
    }

    private fun toggleNoLook() {
        if (lib.activeId != null) { lastLookId = lib.activeId; lib.activate(null) }
        else {
            val back = lastLookId?.takeIf { lib.byId(it) != null }
                ?: lib.lastUsed.entries.filter { lib.byId(it.key) != null }.maxByOrNull { it.value }?.key
                ?: lookSequence().firstOrNull { it != null }
            lib.activate(back)
        }
        lookChanged(); refreshOpenMenu()
    }

    /** One action from the d-pad (swipe or on-screen button) or the double tap. */
    private fun runAction(id: String, dir: Char? = null) {
        when (id) {
            "none" -> {}
            "lock" -> toggleLock("both")
            "lockcycle" -> toggleLock("cycle")
            "ael" -> toggleLock("ae")
            "afl" -> toggleLock("af")
            "flip" -> flipCamera()
            "lens" -> nextLens()
            "eyeaf" -> {
                // Eye AF needs face detection: switching it on switches face detection on too.
                store.eyeAf = !store.eyeAf
                if (store.eyeAf) store.faceAf = true
                applyFaceAf(); refreshOpenMenu()
                flash(if (store.eyeAf) "Eye AF on" else "Eye AF off")
            }
            "faceaf" -> {
                store.faceAf = !store.faceAf
                applyFaceAf(); refreshOpenMenu()
                flash(if (store.faceAf) "Face AF on" else "Face AF off")
            }
            "timer" -> {
                store.drive = if (store.drive == "timer") "single" else "timer"
                refreshOverlay(); refreshOpenMenu()
                flash(if (store.drive == "timer") "Self-timer ${store.timerSec} s" else "Self-timer off")
            }
            "raw" -> {
                val on = !(prefs.getBoolean("keepDng", true) && useRaw)
                val wasRaw = useRaw
                prefs.edit().putBoolean("keepDng", on).apply { if (on) putBoolean("useRaw", true) }.apply()
                // The camera session only carries a RAW stream if it was opened with one.
                if (on && !wasRaw) surfaceTexture?.let { camera.neutral = neutral; camera.open(front, it, true, videoSetup()) }
                refreshOverlay(); refreshOpenMenu()
                flash(if (on) "JPEG + RAW" else "JPEG only")
            }
            "video" -> toggleVideo()
            "vformat" -> nextVideoFormat()
            "flash" -> if (store.videoOn) runAction("torch") else stepFlash()
            // 1.5.75 (Tom): front camera video: the screen is the video light (lit white around a circle of preview).
            "torch" -> if (front && store.videoOn) {
                store.videoScreenLight = !store.videoScreenLight; syncScreenTorch(); refreshOverlay(); refreshPinnedValues(); refreshOpenMenu()
                flash(if (store.videoScreenLight) "Screen light on" else "Screen light off")
            } else if (!camera.hasFlash) flash("This camera has no light") else {
                store.videoTorch = !store.videoTorch; syncFlash(); flash(if (store.videoTorch) "Video light on" else "Video light off")
            }
            "next" -> stepLook(1)
            "prev" -> stepLook(-1)
            "nexttype" -> stepStripSet(1)
            "prevtype" -> stepStripSet(-1)
            "nolook" -> toggleNoLook()
            "compare" -> { compareOn = !compareOn; setBypass(compareOn); flash(if (compareOn) "Without look" else "Look on") }
            "grid" -> {
                store.grid = if (store.grid == "off") store.guide else "off"
                refreshOverlay(); refreshOpenMenu()
                flash(if (store.grid == "off") "Grid off" else Guides.name(store.grid))
            }
            "disp" -> nextDispView()
            "afcentre" -> recentreAf()
            "afsize" -> setAfSize(if (store.afSize >= Store.AF_SIZES.size) 1 else store.afSize + 1)
            "afbigger" -> setAfSize(store.afSize + 1)
            "afsmaller" -> setAfSize(store.afSize - 1)
            "level" -> { store.level = !store.level; applyDisplay(); refreshOpenMenu(); flash(if (store.level) "Level on" else "Level off") }
            "histogram" -> { store.histogram = !store.histogram; applyDisplay(); refreshOpenMenu(); flash(if (store.histogram) "Histogram on" else "Histogram off") }
            "clipping" -> { store.clipping = !store.clipping; applyDisplay(); refreshOpenMenu(); flash(if (store.clipping) "Clipping on" else "Clipping off") }
            // 1.5.8: status badges had a Settings switch until 1.3.6, then only the overlay layouts; now a Q tile too.
            "badges" -> { store.badges = !store.badges; refreshOverlay(); refreshOpenMenu(); flash(if (store.badges) "Badges on" else "Badges off") }
            "peaking" -> {
                store.peaking = !store.peaking; applyFocus(); refreshOpenMenu()
                flash(if (!store.peaking) "Peaking off" else if (focusModeEff() == "manual") "Peaking on" else "Peaking on (shows in manual focus)")
            }
            "lab" -> openLooks()
            "reset" -> { lib.working = lib.active?.recipe ?: Recipe.NONE; lookChanged(); refreshOpenMenu(); flash("Recipe reset") }
            else -> if (Controls.isMenu(id)) { if (openMenu == id) closeMenu() else openMenu(id, dir) }
        }
    }

    /** The Lab starts from Settings › Looks, with the look in use selected. */
    /**
     * 1.5.7: leaving for Settings or the Lab first keeps the camera's current view (Store.viewfinderFile), so the Lab can
     * show the scene you were looking at ("Camera" source; Tom wanted the Lab on the camera, not only on photos).
     * Waits at most 500 ms for the frame.
     */
    private var grabbing = false
    override fun startActivity(intent: Intent?) {
        val cls = intent?.component?.className
        val wants = cls == SettingsActivity::class.java.name || cls == LabActivity::class.java.name
        if (intent == null || !wants || !resumed || grabbing || store.videoOn) { super.startActivity(intent); return }
        grabbing = true
        var done = false
        val go = Runnable { if (!done) { done = true; grabbing = false; super.startActivity(intent) } }
        val ev = renderer.sceneEv
        renderer.grabCamera = { bmp ->
            try { store.saveViewfinder(renderer.plain(bmp), ev) } catch (e: Exception) { }
            runOnUiThread(go)
        }
        glView.postDelayed({ renderer.grabCamera = null; go.run() }, 500)
    }

    private fun openLooks() = startActivity(Intent(this, SettingsActivity::class.java)
        .putExtra(SettingsActivity.EXTRA_SECTION, "looks").putExtra(SettingsActivity.EXTRA_SELECT, lib.activeId))

    /** 1.5.127: text colours of the top bar, dark on a chrome camera theme's top plate. */
    private fun topInk() = Themes.current.plate.takeIf { it != 0 }?.let { Themes.current.plateInk } ?: Ui.PAPER
    private fun topSoft() = Themes.current.plate.takeIf { it != 0 }?.let { Ui.blend(Themes.current.plateInk, it, 0.6f) } ?: Ui.SOFT

    /** 1.5.127: the satin-chrome top plate behind the top bar (look name, flip, settings) on chrome camera themes. */
    private fun applyTopPlate() {
        val bar = lookName.parent?.parent as? LinearLayout ?: return
        // 1.5.129: the Nikon F3 has no chrome: a black bar with its thin red stripe.
        if (Themes.current.plate == 0) { Ui.stripeBar(this, Themes.current.app)?.let { bar.background = it }; return }
        val pl = Ui.plate(this) ?: return
        bar.background = pl
        // 1.5.129: the model's mark (red dot, gothic F, Cyrillic name) right of the look name.
        // 1.5.131: drawn at the end of the look name itself, centred on its text (it sat on the bar's bottom edge).
        Ui.applyMark(lookName, Themes.current.plateInk)
        lookLabel.setTextColor(topSoft())
    }

    /** 1.5.156: the one surface of every control in the top bar (switch, lens, flip, settings): chrome on a plate, else a chip. */
    private fun topSurface(): android.graphics.drawable.Drawable =
        if (Themes.current.plate != 0) Ui.onPlate(this) else Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f))

    /**
     * 1.5.156 (Tom: the top elements should align, space evenly and match in size): flip and settings get the same
     * surface, corner and icon size as the photo / video switch (a long look name shrinks a little before it is cut: FitTextView).
     */
    private fun styleTopBar() {
        val ink = android.content.res.ColorStateList.valueOf(topInk())
        for (id in listOf(R.id.flip, R.id.info)) findViewById<ImageButton>(id).let {
            it.imageTintList = ink
            // Drawn 36 dp, 44 dp to the finger. The inset sets its own padding, so the icon's comes after it.
            it.background = android.graphics.drawable.InsetDrawable(topSurface(), dp(4f))
            it.setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
        }
        // The prism on some plates stands 9 dp above the bar's surface: centre on the surface, not on the prism.
        (lookName.parent.parent as View).let { b -> b.setPadding(b.paddingLeft, if (Themes.current.plate != 0 && Themes.current.hump > 0) dp(9f) else 0, b.paddingRight, 0) }
        for (v in listOf(lookName, lookLabel)) v.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> centreLookName() }
    }

    /**
     * 1.5.157 (Tom: the look's name centred on the buttons, not level with their bottom): the middle of the name's
     * capitals on the bar's middle line, whatever its size; the small label's baseline 7 dp above a full-size name.
     */
    private fun centreLookName() {
        fun cap(tv: TextView) = android.graphics.Rect().also { tv.paint.getTextBounds("H", 0, 1, it) }.height()
        val nameCap = cap(lookName)
        lookName.translationY = lookName.height / 2f - (lookName.baseline - nameCap / 2f)
        val fullCap = nameCap * 20f * resources.displayMetrics.scaledDensity / lookName.textSize
        lookLabel.translationY = lookLabel.height / 2f - lookLabel.baseline - fullCap / 2f - dp(7f)
    }

    /** The shutter, drawn in the theme's accent when pressed (XML drawables can't follow the theme). */
    private fun shutterDrawable(): android.graphics.drawable.Drawable {
        fun ring(c: Int, inner: Int, inset: Int) = android.graphics.drawable.LayerDrawable(arrayOf(
            android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setStroke(dp(4f), c) },
            android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(inner) },
        )).apply { setLayerInset(1, inset, inset, inset, inset) }
        if (store.videoOn) {
            // Video: a red dot in the ring; while recording a red square.
            val red = 0xFFD93A2B.toInt()
            val rec = recorder != null
            fun video(inner: Int) = android.graphics.drawable.LayerDrawable(arrayOf(
                android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setStroke(dp(4f), Ui.PAPER) },
                android.graphics.drawable.GradientDrawable().apply {
                    if (rec) { shape = android.graphics.drawable.GradientDrawable.RECTANGLE; cornerRadius = dp(4f).toFloat() }
                    else shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(inner)
                },
            )).apply { val i = if (rec) dp(24f) else dp(10f); setLayerInset(1, i, i, i, i) }
            return android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), video(0xFFA82A1F.toInt()))
                addState(intArrayOf(-android.R.attr.state_enabled), video(Ui.MUTED))
                addState(intArrayOf(), video(red))
            }
        }
        return android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), ring(Ui.PAPER, Ui.ACCENT, dp(10f)))
            addState(intArrayOf(-android.R.attr.state_enabled), ring(Ui.MUTED, Ui.MUTED, dp(10f)))
            // 1.5.127: the theme's shutter finish (chrome, black or the camera's own colour) inside the ring.
            addState(intArrayOf(), shutterFinish(ring(Ui.PAPER, Themes.current.shutterFill.takeIf { it != 0 } ?: Ui.PAPER, dp(8f)), dp(8f)))
        }
    }

    /**
     * 1.5.129: the camera's detail on the shutter: Leica's cable-release socket, the Pen F's knurled edge, the F3's red
     * stripe, the T2's sapphire (a domed highlight). [inset] = where the inner button starts.
     */
    private fun shutterFinish(base: android.graphics.drawable.LayerDrawable, inset: Int): android.graphics.drawable.Drawable {
        val kind = Themes.current.shutterMark ?: return base
        val mark = object : android.graphics.drawable.Drawable() {
            val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            override fun draw(c: android.graphics.Canvas) {
                val b = bounds; val cx = b.exactCenterX(); val cy = b.exactCenterY(); val r = b.width() / 2f - inset
                when (kind) {
                    "socket" -> { p.color = 0xFF2A2A2A.toInt(); c.drawCircle(cx, cy, r * 0.22f, p); p.color = 0x66FFFFFF; p.style = android.graphics.Paint.Style.STROKE; p.strokeWidth = dp(1f).toFloat(); c.drawCircle(cx, cy, r * 0.22f, p); p.style = android.graphics.Paint.Style.FILL }
                    "knurl" -> { p.color = 0x33000000; p.strokeWidth = dp(1f).toFloat(); for (i in 0 until 60) { val a = Math.toRadians(i * 6.0); c.drawLine(cx + (r * 0.84f * Math.cos(a)).toFloat(), cy + (r * 0.84f * Math.sin(a)).toFloat(), cx + (r * Math.cos(a)).toFloat(), cy + (r * Math.sin(a)).toFloat(), p) } }
                    "stripe" -> { c.save(); val clip = android.graphics.Path().apply { addCircle(cx, cy, r, android.graphics.Path.Direction.CW) }; c.clipPath(clip)
                        p.color = Themes.current.stripe; p.strokeWidth = dp(3f).toFloat(); c.rotate(16f, cx, cy); c.drawLine(cx + r * 0.45f, cy - r - 4, cx + r * 0.45f, cy + r + 4, p); c.restore() }
                    "gem" -> { p.shader = android.graphics.RadialGradient(cx - r * 0.3f, cy - r * 0.35f, r * 1.2f, intArrayOf(0xCCAFC2F5.toInt(), 0x002F55B5, 0x66162A6E), floatArrayOf(0f, 0.55f, 1f), android.graphics.Shader.TileMode.CLAMP)
                        c.drawCircle(cx, cy, r, p); p.shader = null }
                }
            }
            override fun setAlpha(alpha: Int) {}
            override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
            @Suppress("OVERRIDE_DEPRECATION") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        }
        return android.graphics.drawable.LayerDrawable(arrayOf(base, mark))
    }

    private var lastTapKey: String? = null
    private var lastTapAt = 0L
    /** True when [key] was tapped twice within the double-tap time. */
    private fun tappedTwice(key: String): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        val twice = key == lastTapKey && now - lastTapAt < android.view.ViewConfiguration.getDoubleTapTimeout()
        lastTapKey = if (twice) null else key; lastTapAt = now
        return twice
    }

    /** Double tap on a value: exposure compensation back to 0, shutter speed or ISO back to Auto. */
    private fun resetValue(id: String) {
        when (id) {
            "ev" -> { evThirds = 0; prefs.edit().putInt("ev3", 0).apply(); lookChanged(save = false) }
            "shutter" -> { shutterIdx = 0; camera.setManual(cameraShutterNs(), manualIso()) }
            "iso" -> { isoIdx = 0; camera.setManual(cameraShutterNs(), manualIso()) }
        }
        if (store.haptics) glView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        refreshPinnedValues()
        if (openMenu == "exp") refreshOpenMenu()
    }

    /** The EV / shutter / ISO tiles at the top of the Exposure menu, after the dial moved. */
    private fun refreshExpTiles() {
        for (id in EXPOSURE_IDS) showExposureValue(expValueViews[id], id)
    }

    /** DISP: step to the next of the user's views (Settings › Display). */
    private fun nextDispView() {
        val views = store.dispViews
        val i = DispViews.next(store.dispIndex, views.size)
        store.applyDispView(i)
        applyDisplay(); refreshOverlay(); refreshOpenMenu(); refreshBoxValues()
        if (store.haptics) glView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)

    }

    /** Focus point size 1…5 (Fuji-style): the frame on screen and the area the camera focuses on. */
    private fun setAfSize(n: Int) {
        store.afSize = n
        applyAfSize()
        if (store.haptics) glView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        if (Controls.quickNum(openMenu) != null) refreshOpenMenu()
    }
    private fun applyAfSize() {
        val (half, scale) = Store.AF_SIZES[store.afSize - 1]
        camera.setAfSize(half); overlay.afScale = scale
    }

    /** Recentre AF: the focus point (and a spot meter) go back to the middle; face tracking starts afresh. */
    private fun recentreAf() {
        if (afLock) { flash("Focus locked"); return }
        camera.releaseFocusPoint()
        focusU = 0.5f; focusV = 0.5f; pickU = -1f; pickV = -1f; tapSuspended = false
        if (meteringEff() == "spot") { spotU = 0.5f; spotV = 0.5f; camera.setMetering(meteringEff(), 0.5f, 0.5f); renderer.spotU = 0.5f; renderer.spotV = 0.5f }
        updateTracking(); refreshOverlay()
        if (store.haptics) glView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        flash("AF centred")
    }

    private fun setBypass(on: Boolean) {
        renderer.bypass = on
        glView.requestRender()
        lookName.alpha = if (on) 0.4f else 1f
    }

    private fun focusAt(x: Float, y: Float) {
        val r = renderer.previewRect
        if (r[2] <= 0 || r[3] <= 0) return
        val u = (x - r[0]) / r[2]
        val v = (y - r[1]) / r[3]
        if (u !in 0f..1f || v !in 0f..1f) return
        camera.preflashOnTap()
        screenPreflash()
        val manual = focusModeEff() == "manual"
        val spot = meteringEff() == "spot"
        if (manual && !spot) return // nothing to move
        // Tapping a detected face picks it: autofocus keeps following that face (or its eye).
        if (store.faceAf && !manual && !afLock) {
            val hit = faces.indexOfFirst { Tracking.hit(it, u, v) }
            if (hit >= 0) {
                pickU = u; pickV = v; tapSuspended = false
                camera.releaseFocusPoint()
                if (spot) { spotU = u; spotV = v; camera.setMetering(meteringEff(), u, v); overlay.spotU = u; overlay.spotV = v; renderer.spotU = u; renderer.spotV = v }
                updateTracking()
                flash(if (overlay.trackEye) "Tracking this eye" else "Tracking this face")
                return
            }
        }
        if (!manual && !afLock) { pickU = -1f; pickV = -1f; tapSuspended = true; overlay.track = null; overlay.trackEye = false }
        camera.focusAt(u, v)
        spotU = u; spotV = v
        if (!manual && !afLock) { focusU = u; focusV = v }
        overlay.spotU = u; overlay.spotV = v
        overlay.focusU = focusU; overlay.focusV = focusV
        overlay.invalidate()
        flash(if (manual) "Spot" else if (afLock) "Focus locked" else "Focus")
    }

    private fun flash(msg: String) {
        hint.text = msg
        hint.visibility = View.VISIBLE
        hint.alpha = 1f
        hint.animate().cancel()
        hint.animate().alpha(0f).setStartDelay(if (msg.length < 14) 500 else 2600).setDuration(400).withEndAction { hint.visibility = View.GONE }.start()
    }

    // ---------- swipe menus (bottom tray over the preview) ----------

    /**
     * For buttons (pinned pills, look name, on-screen d-pad): a second tap on the button that opened
     * the menu closes it. [exp] picks the Exposure tile; tapping ISO while Shutter is shown switches tiles.
     */
    private fun toggleMenu(menu: String, dir: Char?, exp: String? = null) {
        if (openMenu == menu && (exp == null || exp == expSel)) { closeMenu(); return }
        if (exp != null) expSel = exp
        openMenu(menu, dir)
    }

    private fun openMenu(menu: String, dir: Char?) {
        wbListOpen = false; baseListOpen = false   // 1.5.89: lists start closed each time a menu opens
        if (openMenu != menu) { stripScroll.clear(); looksFolderSel = null; looksPanel = false }
        openMenu = menu
        openDir = dir
        if (tray.visibility != View.VISIBLE) {
            tray.visibility = View.VISIBLE
            tray.translationY = dp(24f).toFloat(); tray.alpha = 0f
            tray.animate().translationY(0f).alpha(1f).setDuration(160).start()
        }
        refreshOpenMenu()
    }

    private var insetAnim: android.animation.ValueAnimator? = null

    /** Animate the live view to fit above [covered] px at the bottom of the preview area (0 = full size). */
    private fun fitPreviewAbove(covered: Int) {
        val target = if (store.menuFit) covered.coerceAtLeast(0) else 0
        if (insetAnim?.isRunning == true && (insetAnim?.animatedValue as? Int) == target) return
        val from = renderer.bottomInset
        if (from == target) return
        insetAnim?.cancel()
        insetAnim = android.animation.ValueAnimator.ofInt(from, target).apply {
            duration = 160
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { renderer.bottomInset = it.animatedValue as Int; glView.requestRender(); overlay.postInvalidateOnAnimation() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) { overlay.postDelayed({ overlay.invalidate() }, 50) }
            })
            start()
        }
    }

    private fun closeMenu() {
        fitPreviewAbove(0)
        stripScroll.clear(); looksFolderSel = null; looksPanel = false; stripDeck = false; stripDeckEdit = false
        updateHeaderActions(null)
        openMenu = null
        openDir = null
        tray.visibility = View.GONE
        trayContent.removeAllViews()
        updateCreativeBar()
    }

    private fun refreshOpenMenu() {
        val menu = openMenu ?: return
        updateCreativeBar()
        trayContent.removeAllViews()
        trayTitle.text = when (menu) {
            "recipe" -> "Recipe · " + (lib.active?.name ?: "No look")
            else -> Controls.quickNum(menu)?.let { k -> "Q$k · " + store.quickName(k) + if (store.videoOn) " (video)" else "" } ?: Controls.menuName(menu)
        }
        updateHeaderActions(menu)
        val titleIcon = getDrawable(MENU_ICON[menu] ?: (if (Controls.quickNum(menu) != null) R.drawable.ic_m_quick else 0))?.mutate()?.apply { setBounds(0, 0, dp(18f), dp(18f)) }
        trayTitle.setCompoundDrawablesRelative(titleIcon, null, null, null)
        trayTitle.compoundDrawablePadding = dp(8f)
        trayTitle.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
        val content = when (menu) {
            "exp" -> exposureMenu()
            "wb" -> wbMenu()
            "looks" -> looksMenu()
            "recipe" -> recipeMenu()
            "base" -> baseMenu()
            "focus" -> focusMenu()
            "drive" -> driveMenu()
            "creative" -> creativeMenu()
            "frame" -> frameMenu()
            "display" -> displayMenu()
            "format" -> formatMenu()
            else -> Controls.quickNum(menu)?.let { quickMenu(it) } ?: View(this)
        }
        // Menus size to their content; the recipe list scrolls inside a fixed height.
        // 1.5.50 (Tom: held sideways the controls took too much of the view): a lower frame, and the content never
        // taller than ~45 % of the view (it scrolls inside), so most of the picture stays in sight.
        val side = sideways()
        tray.setPadding(dp(if (side) 14f else 18f), dp(if (side) 2f else 10f), dp(14f), dp(if (side) 6f else 14f))
        (tray.getChildAt(0)?.layoutParams)?.let { it.height = dp(if (side) 28f else 36f); tray.getChildAt(0).layoutParams = it }
        findViewById<View>(R.id.trayClose)?.let { cl -> cl.layoutParams = cl.layoutParams.apply { width = dp(if (side) 30f else 36f); height = dp(if (side) 28f else 36f) } }
        (trayContent.layoutParams as? ViewGroup.MarginLayoutParams)?.let { it.topMargin = dp(if (side) 0f else 6f); trayContent.layoutParams = it }
        val hostH = if (::uiHost.isInitialized && uiHost.layoutParams.height > 0) uiHost.layoutParams.height else 0
        if (side && hostH > 0) {
            val lp = (content.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            val scroll = MaxHeightScroll(this, (hostH * 0.45f).toInt()).apply { isVerticalScrollBarEnabled = false; isFillViewport = false }
            scroll.addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            trayContent.addView(scroll, FrameLayout.LayoutParams(lp.width, ViewGroup.LayoutParams.WRAP_CONTENT))
        } else trayContent.addView(content, (content.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    // ---------- face / eye AF (0.9.5) ----------

    private fun trackingAllowed() = store.faceAf && focusModeEff() != "manual"
    private fun eyeWanted() = resumed && camInfo != null && trackingAllowed() && store.eyeAf && !afLock

    /** Settings changed (or the camera opened): switch face detection and the eye loop to match. */
    private fun applyFaceAf() {
        if (!::camera.isInitialized) return
        camera.setFaceDetect(trackingAllowed())
        if (!trackingAllowed()) clearTracking()
        if (eyeWanted()) startEyeLoop() else { stopEyeLoop(); eyeBox = null; updateTracking() }
    }

    private fun clearTracking() {
        faces = emptyList(); eyeBox = null; pickU = -1f; pickV = -1f; noFaceFrames = 0
        if (::camera.isInitialized) camera.setTrack(null)
        if (::overlay.isInitialized) { overlay.track = null; overlay.faces = emptyList(); overlay.trackEye = false; refreshOverlay() }
    }

    /** Decide what autofocus follows (the picked or best face, or its eye) and tell the camera and the overlay. */
    private fun updateTracking() {
        if (afLock || !::overlay.isInitialized) return
        if (!trackingAllowed() || tapSuspended) { overlay.track = null; overlay.trackEye = false; overlay.invalidate(); return }
        val idx = Tracking.choose(faces, pickU, pickV)
        val wasEye = overlay.trackEye
        if (idx < 0) {
            camera.setTrack(null); overlay.track = null; overlay.trackEye = false; overlay.faces = emptyList()
        } else {
            val face = faces[idx]
            val eye = eyeBox?.takeIf {
                store.eyeAf && System.currentTimeMillis() - eyeAt < 700 && Tracking.hit(face, (it[0] + it[2]) / 2, (it[1] + it[3]) / 2, 0.03f)
            }
            val target = eye ?: face
            camera.setTrack(target)
            overlay.faces = faces; overlay.track = target; overlay.trackEye = eye != null
        }
        if (overlay.trackEye != wasEye) refreshOverlay() else overlay.invalidate()
    }

    private val eyeTick = object : Runnable {
        override fun run() {
            if (!eyeWanted()) { eyeRunning = false; return }
            grabEyeFrame()
            glView.postDelayed(this, 220)
        }
    }

    private fun startEyeLoop() { if (!eyeRunning) { eyeRunning = true; glView.postDelayed(eyeTick, 220) } }
    private fun stopEyeLoop() { eyeRunning = false; glView.removeCallbacks(eyeTick) }

    /** A downscaled copy of the preview (what the user sees), for ML Kit; at most ~5 per second and never two at once. */
    private fun grabEyeFrame() {
        if (eyeBusy) return
        val r = renderer.previewRect
        if (r[2] <= 0 || r[3] <= 0 || glView.width <= 0) return
        val left = r[0].coerceAtLeast(0); val top = r[1].coerceAtLeast(0)
        val right = (r[0] + r[2]).coerceAtMost(glView.width); val bottom = (r[1] + r[3]).coerceAtMost(glView.height)
        if (right - left < 16 || bottom - top < 16) return
        val w = ((right - left) / 4).coerceAtLeast(48); val h = ((bottom - top) / 4).coerceAtLeast(48)
        val bmp = eyeBmp?.takeIf { it.width == w && it.height == h } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { eyeBmp = it }
        eyeBusy = true
        try {
            PixelCopy.request(glView, Rect(left, top, right, bottom), bmp, { res ->
                if (res == PixelCopy.SUCCESS) detectEyes(bmp) else eyeBusy = false
            }, Handler(mainLooper))
        } catch (e: Exception) { eyeBusy = false }
    }

    private fun detectEyes(bmp: Bitmap) {
        try {
            val det = eyeDetector ?: com.google.mlkit.vision.face.FaceDetection.getClient(
                com.google.mlkit.vision.face.FaceDetectorOptions.Builder()
                    .setPerformanceMode(com.google.mlkit.vision.face.FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                    .setLandmarkMode(com.google.mlkit.vision.face.FaceDetectorOptions.LANDMARK_MODE_ALL)
                    .setClassificationMode(com.google.mlkit.vision.face.FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
                    .build()
            ).also { eyeDetector = it }
            val bw = bmp.width.toFloat(); val bh = bmp.height.toFloat()
            det.process(com.google.mlkit.vision.common.InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { found -> eyeBusy = false; onEyeFaces(found, bw, bh) }
                .addOnFailureListener { eyeBusy = false }
        } catch (e: Throwable) { eyeBusy = false; Log.w(TAG, "eye detection failed", e) }
    }

    private fun onEyeFaces(found: List<com.google.mlkit.vision.face.Face>, bw: Float, bh: Float) {
        if (!eyeWanted()) return
        val boxes = found.map { f -> floatArrayOf(f.boundingBox.left / bw, f.boundingBox.top / bh, f.boundingBox.right / bw, f.boundingBox.bottom / bh) }
        // A camera without face detection still gets face AF from the same frames.
        if ((camInfo?.faceDetectMode ?: 0) == 0) { noFaceFrames = 0; faces = boxes }
        val idx = Tracking.choose(faces, pickU, pickV)
        val ref = if (idx >= 0) faces[idx] else null
        val mi = if (ref == null) -1 else boxes.indices.minByOrNull { i ->
            Math.hypot(((boxes[i][0] + boxes[i][2]) / 2 - (ref[0] + ref[2]) / 2).toDouble(), ((boxes[i][1] + boxes[i][3]) / 2 - (ref[1] + ref[3]) / 2).toDouble())
        } ?: -1
        if (mi < 0 || Tracking.hit(ref!!, (boxes[mi][0] + boxes[mi][2]) / 2, (boxes[mi][1] + boxes[mi][3]) / 2, 0.02f).not()) { eyeBox = null; updateTracking(); return }
        fun pt(type: Int) = found[mi].getLandmark(type)?.position?.let { floatArrayOf(it.x / bw, it.y / bh) }
        val l = pt(com.google.mlkit.vision.face.FaceLandmark.LEFT_EYE)
        val r = pt(com.google.mlkit.vision.face.FaceLandmark.RIGHT_EYE)
        if (l == null && r == null) { eyeBox = null; updateTracking(); return }
        val refU = if (pickU >= 0f) pickU else 0.5f
        val refV = if (pickV >= 0f) pickV else 0.5f
        val eye = if (l != null && r != null) Tracking.nearestEye(l, r, refU, refV) else (l ?: r)!!
        val half = if (l != null && r != null) Math.hypot((l[0] - r[0]).toDouble(), (l[1] - r[1]).toDouble()).toFloat() * 0.2f else (boxes[mi][2] - boxes[mi][0]) * 0.1f
        eyeBox = Tracking.eyeBox(eye[0], eye[1], half)
        eyeAt = System.currentTimeMillis()
        updateTracking()
    }

    // ---------- quick menu (0.9.5) ----------

    /** What a quick-menu tile shows now, and whether it is lit (an On state). */
    private fun tileState(id: String): Pair<String, Boolean> {
        fun onOff(b: Boolean) = (if (b) "On" else "Off") to b
        if (!QuickMenu.available(id, lib.working.phone)) return "—" to false
        return when (id) {
            "focus" -> focusModeEff().replaceFirstChar { c -> c.uppercase() } to false
            "eye" -> onOff(store.faceAf && store.eyeAf)
            "face" -> onOff(store.faceAf)
            "meter" -> store.metering.replaceFirstChar { it.uppercase() } to false
            "afsize" -> "${store.afSize}/${Store.AF_SIZES.size}" to false
            "lab" -> (lib.active?.name ?: "No look") to false
            "aelock" -> onOff(aeLock)
            "aflock" -> onOff(afLock)
            "peaking" -> onOff(store.peaking)
            "drive" -> (when (store.drive) { "burst" -> "Burst ×${store.burstCount}"; "night" -> "Night ×${store.nightFrames}"; "timer" -> "Timer"; else -> "Single" }) to (store.drive == "burst" || store.drive == "night")
            "timer" -> (if (store.drive == "timer") "${store.timerSec} s" else "Off") to (store.drive == "timer")
            "minss" -> Store.minShutterLabel(store.minShutter) to (store.minShutter != 0L)
            "creative" -> creativeActive().let { a -> (if (a.isEmpty()) "Off" else itemShort(a.first()) + if (a.size > 1) " +${a.size - 1}" else "") to a.isNotEmpty() }
            "c_nd", "c_multi", "c_hdr", "c_lc", "c_fs", "c_gnd", "c_bloom", "c_mist", "c_ir" -> Creative.tileMode(id)!!.let { md ->
                // 1.5.83: • = the active look's own value.
                (if (itemOn(md)) itemShort(md) else "Off") to itemOn(md) }
            "frame" -> store.frame to (store.frame != "4:3")
            "format" -> (if (prefs.getBoolean("keepDng", true) && useRaw) "JPEG+RAW" else "JPEG") to false
            "video" -> (if (store.videoOn) "Video" else "Photo") to store.videoOn
            "flash" -> (if (usesScreenFlash()) "Screen " + screenLabel() else if (videoScreenLight()) "Screen " + (if (store.videoScreenLight) "On" else "Off") else if (!camera.hasFlash) "—" else flashLabel()) to
                (if (usesScreenFlash()) store.screenFlash != "off" else if (videoScreenLight()) store.videoScreenLight else camera.hasFlash && store.flash != "off")
            "torch" -> (if (videoScreenLight()) "Screen " + (if (store.videoScreenLight) "On" else "Off") else if (!camera.hasFlash) "—" else if (store.videoTorch) "On" else "Off") to
                (if (videoScreenLight()) store.videoScreenLight else camera.hasFlash && store.videoTorch)
            "vformat" -> (videoMode()?.label ?: "—") to false
            "vsize" -> (videoMode()?.let { VideoMode.sizeName(it.w, it.h) } ?: "—") to false
            "vfps" -> (videoMode()?.let { "${it.fps} fps" } ?: "—") to (videoMode()?.highSpeed == true)
            "vquality" -> (VideoPlan.QUALITIES.firstOrNull { it.first == store.videoQuality }?.second ?: "High") to false
            "vcodec" -> ((if (store.videoCodec == "hevc" && VideoCaps.get(this, front, lens?.id).hevc) "HEVC" else "H.264") + if (store.videoNegative && !front) "+RAW" else "") to (store.videoNegative && !front)
            "vsound" -> onOff(store.videoAudio)
            "vnr" -> (when (store.videoNr) { "off" -> "Off"; "high" -> "Strong"; else -> "Standard" }) to (store.videoNr == "high")
            "vgrain" -> onOff(store.videoGrain)
            "vneg" -> (if (front) "—" else if (store.videoNegative) "RAW" else "Off") to (store.videoNegative && !front)
            "vstab" -> if (VideoCaps.get(this, front, lens?.id).canStabilise) onOff(store.videoStab) else "—" to false
            "vslow" -> if (videoMode()?.highSpeed == true) (if (store.videoSlowMo) "×${videoMode()!!.fps / 30}" else "Off") to store.videoSlowMo else "—" to false
            "colour" -> (if (prefs.getString("colorSpace", "srgb") == "p3") "P3" else "sRGB") to false
            "finish" -> (if (Luts.finish == Luts.FINISH_PRINT) "Print" else "Lab scan") to (Luts.finish == Luts.FINISH_PRINT)
            "later" -> onOff(store.developLater)
            "bleach" -> GlobalLook.bleach().let { b -> if (b < 0) lib.working.bleach.let { o -> (if (o > 0) "$o%" else "Off") to (o > 0) } else (if (b == 0) "Off" else "$b%") to (b > 0) }
            // 1.5.88 (Tom): Auto shows the grain the ISO fade leaves (live), in % of the look's own; manual is fixed.
            "grain" -> GlobalLook.value("gGrainPct").let { g ->
                if (Look.grainAuto) "Auto ${Look.grainPercent(g, renderer.frameIso.toFloat(), look().filmIso)}%" to false
                else (if (g <= 0) "Off" else "$g%") to true
            }
            "wb" -> wbLabel() to (awbIndex != 0)
            "look" -> (lib.active?.name ?: "None") to false
            "grid" -> (if (store.grid == "off") "Off" else Guides.name(store.grid)) to (store.grid != "off")
            "disp" -> "${store.dispIndex + 1}/${store.dispViews.size}" to false
            "level" -> onOff(store.level)
            "histogram" -> onOff(store.histogram)
            "clipping" -> onOff(store.clipping)
            "badges" -> onOff(store.badges)
            else -> "" to false
        }
    }

    /** One tap on a tile: cycle or toggle its setting. */
    private fun tileTap(id: String) {
        if (!QuickMenu.available(id, lib.working.phone)) { filmOnly(QuickMenu.label(id)); return }
        when (id) {
            "lab" -> startActivity(Intent(this, LabActivity::class.java).putExtra(LabActivity.EXTRA_EDIT, true).putExtra(LabActivity.EXTRA_FROM_SHOOT, true))
            "focus" -> {
                val modes = listOf("single", "continuous") + if ((camInfo?.minFocusDiopters ?: 0f) > 0f) listOf("manual") else emptyList()
                store.focusMode = modes[(modes.indexOf(focusModeEff()) + 1) % modes.size]
                applyFocus()
            }
            "eye" -> runAction("eyeaf")
            "afsize" -> runAction("afsize")
            "face" -> runAction("faceaf")
            "meter" -> {
                val order = listOf("average", "centre", "spot")
                store.metering = order[(order.indexOf(store.metering) + 1) % order.size]
                camera.setMetering(meteringEff(), spotU, spotV); refreshOverlay()
            }
            "aelock" -> toggleLock("ae")
            "aflock" -> toggleLock("af")
            "peaking" -> runAction("peaking")
            "drive" -> { store.drive = when (store.drive) { "single" -> "burst"; "burst" -> "night"; else -> "single" }; refreshOverlay() }
            "timer" -> {
                when {
                    store.drive != "timer" -> { store.drive = "timer"; store.timerSec = 2 }
                    store.timerSec == 2 -> store.timerSec = 10
                    else -> store.drive = "single"
                }
                refreshOverlay()
            }
            "frame" -> { val r = Frames.RATIOS.map { it.first }; store.frame = r[(r.indexOf(store.frame) + 1) % r.size]; refreshOverlay() }
            "minss" -> { val m = Store.MIN_SHUTTERS; val i = m.indexOfFirst { it.second == store.minShutter }; setMinShutter(m[(i + 1) % m.size].second) }
            "format" -> runAction("raw")
            "video" -> { toggleVideo(); return }
            "vformat" -> nextVideoFormat()
            "flash" -> stepFlash()
            "torch" -> runAction("torch")
            "vsize" -> setVideoMode(VideoPlan.nextSize(VideoCaps.get(this, front, lens?.id).modes, videoMode()))
            "vfps" -> setVideoMode(VideoPlan.nextRate(VideoCaps.get(this, front, lens?.id).modes, videoMode()))
            "vquality" -> if (notRecording()) { val q = VideoPlan.QUALITIES.map { it.first }; store.videoQuality = q[(q.indexOf(store.videoQuality) + 1) % q.size] }
            "vcodec" -> if (notRecording()) {
                // 1.5.43: HEVC → H.264 → HEVC + RAW → H.264 + RAW → HEVC (+ RAW only on the back camera).
                val hevcOk = VideoCaps.get(this, front, lens?.id).hevc
                val wasNeg = store.videoNegative
                val order = (if (hevcOk) listOf("hevc" to false, "avc" to false) else listOf("avc" to false)) +
                    (if (front) emptyList() else if (hevcOk) listOf("hevc" to true, "avc" to true) else listOf("avc" to true))
                val cur = (if (store.videoCodec == "hevc" && hevcOk) "hevc" else "avc") to (store.videoNegative && !front)
                if (order.size < 2) flash("This phone only encodes H.264") else {
                    val next = order[(order.indexOf(cur) + 1) % order.size]
                    store.videoCodec = next.first; store.videoNegative = next.second
                }
                if (wasNeg != store.videoNegative) {
                    if (store.videoOn) reopenCamera()
                    if (store.videoNegative) flash("+ RAW: the clip with the look and a RAW negative to develop later")
                }
                refreshOverlay()
            }
            "vnr" -> if (notRecording()) {
                val o = listOf("std", "high", "off"); store.videoNr = o[(o.indexOf(store.videoNr) + 1) % o.size]; if (store.videoOn) reopenCamera()
            }
            "vgrain" -> { store.videoGrain = !store.videoGrain; refreshOverlay(); glView.requestRender() }
            "vneg" -> if (notRecording()) {
                if (front) flash("RAW video needs the back camera") else {
                    store.videoNegative = !store.videoNegative
                    if (store.videoOn) reopenCamera()
                    flash(if (store.videoNegative) "RAW negative: develop it later in Settings › Video" else "Video with the look")
                    refreshOverlay()
                }
            }
            "vsound" -> if (notRecording()) { store.videoAudio = !store.videoAudio; refreshOverlay() }
            "vstab" -> if (notRecording() && VideoCaps.get(this, front, lens?.id).canStabilise) { store.videoStab = !store.videoStab; if (store.videoOn) reopenCamera() }
            "vslow" -> if (notRecording()) {
                if (videoMode()?.highSpeed == true) { store.videoSlowMo = !store.videoSlowMo; refreshOverlay() } else flash("Slow motion needs a frame rate above 60")
            }
            "colour" -> { prefs.edit().putString("colorSpace", if (prefs.getString("colorSpace", "srgb") == "p3") "srgb" else "p3").apply(); refreshOverlay() }
            "finish" -> {
                prefs.edit().putString("filmFinish", if (Luts.finish == Luts.FINISH_PRINT) Luts.FINISH_SCAN else Luts.FINISH_PRINT).apply()
                applyProcessingPrefs(prefs); lookChanged(save = false); refreshOverlay()
                flash(if (Luts.finish == Luts.FINISH_PRINT) "Film finish: Print" else "Film finish: Lab scan")
            }
            "later" -> {
                store.developLater = !store.developLater
                applyDevelopLater()
                flash(if (store.developLater) "Photos wait until you tap Develop now" else "Photos are developed right away")
            }
            "grain" -> {
                // 1.5.88 (Tom): Auto → Off → 25 → 50 → 75 → 100 % of the look's own grain (fixed at every ISO) → Auto.
                // Manual amounts are Global adjustments › Grain (gGrainPct).
                val steps = Look.GRAIN_STEPS
                val cur = GlobalLook.value("gGrainPct")
                val i = if (Look.grainAuto) -1 else steps.indexOfFirst { it >= cur }.let { if (it < 0) steps.lastIndex else it }
                if (i == steps.lastIndex) {
                    prefs.edit().putBoolean("grainAuto", true).apply(); Look.grainAuto = true
                    GlobalLook.set("gGrainPct", 100)
                    flash("Grain: Auto, less above the film's ISO ${Math.round(look().filmIso)}")
                } else {
                    val next = steps[i + 1]
                    prefs.edit().putBoolean("grainAuto", false).apply(); Look.grainAuto = false
                    GlobalLook.set("gGrainPct", next)
                    flash("Grain: " + (if (next == 0) "off" else "$next% of the look's, at every ISO"))
                }
                lookChanged(save = false); refreshOverlay()
            }
            "bleach" -> {
                // 1.5.83: the look's own → 25 → 50 → 75 → 100 % → off (1.5.92, Tom: 25 % steps), until another look is picked.
                val steps = listOf(-1, 25, 50, 75, 100, 0); val b = GlobalLook.bleach()
                val next = steps[(steps.indexOf(b).let { if (it < 0) 0 else it } + 1) % steps.size]
                GlobalLook.setBleach(next); lookChanged(save = false); refreshOverlay()
                flash("Bleach bypass: " + when { next < 0 -> "the look's own"; next == 0 -> "off"; else -> "$next%" })
            }
            "wb" -> {
                setAwb((awbIndex + 1) % AWB_MODES.size, user = true)
            }
            "look" -> { openMenu("looks", null); return }
            "creative" -> { openMenu("creative", null); return }
            "c_nd", "c_multi", "c_hdr", "c_lc", "c_fs", "c_gnd", "c_bloom", "c_mist", "c_ir" -> {
                val md = Creative.tileMode(id)!!
                val on = !itemOn(md)
                setItem(md, on)
                if (on) cbarFocus = md
                refreshOverlay(); refreshPinnedValues()
                flash(if (!on) "${Creative.label(md)} off" else "${Creative.label(md)} on · " + Creative.steadyNote(md).substringBefore(':').substringBefore('.'))
            }
            "grid" -> runAction("grid")
            "disp" -> runAction("disp")
            "level" -> runAction("level")
            "histogram" -> runAction("histogram")
            "clipping" -> runAction("clipping")
            "badges" -> runAction("badges")
        }
        refreshOpenMenu()
    }

    /** Twelve tiles in four columns: name over current value; lit in the accent colour when On. */
    private fun quickMenu(k: Int = 1): View {
        val col = Ui.vstack(this, 6f)
        val ids = store.qMenu(k, store.videoOn)
        // 1.5.50: held sideways, the 12 tiles take 2 low rows of 6 instead of 3 rows of 4.
        val side = sideways()
        val cols = if (side) 6 else 4
        for (r in 0 until 12 / cols) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until cols) {
                val slot = r * cols + c
                val id = ids[slot]
                val (value, lit) = tileState(id)
                val usable = QuickMenu.available(id, lib.working.phone)
                fun bg(target: Boolean) = Ui.rounded(if (target) Ui.C3 else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (lit || target) Ui.ACCENT else Ui.CHIP, dp(1.5f))
                val t = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                    background = bg(false)
                    setPadding(dp(3f), dp(4f), dp(3f), dp(3f))
                    contentDescription = if (usable) "${QuickMenu.label(id)} $value" else Tr.t("{0}: not available").replace("{0}", Tr.t(QuickMenu.label(id)))
                    alpha = if (usable) 1f else TILE_OFF_ALPHA
                    setOnClickListener { tileTap(id) }
                    // Hold a tile until it lifts, then drop it on another: the two swap places.
                    setOnLongClickListener { v ->
                        if (store.haptics) v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        // 1.5.73 (Tom): holding the tile of the creative mode that is on opens its panel over the preview.
                        val md = (if (usable) Creative.tileMode(id) else null) ?: (if (id == "creative") creativeActive().firstOrNull() else null)
                        if (md != null && itemOn(md) && !store.videoOn) {
                            cbarFocus = md; closeMenu(); hideCbar(false); return@setOnLongClickListener true
                        }
                        v.startDragAndDrop(android.content.ClipData.newPlainText("tile", "$slot"), View.DragShadowBuilder(v), "qtile:$slot", 0)
                        v.alpha = 0.35f
                        true
                    }
                    setOnDragListener { v, e ->
                        val from = (e.localState as? String)?.takeIf { it.startsWith("qtile:") }?.removePrefix("qtile:")?.toIntOrNull()
                            ?: return@setOnDragListener false
                        when (e.action) {
                            android.view.DragEvent.ACTION_DRAG_ENTERED -> if (from != slot) v.background = bg(true)
                            android.view.DragEvent.ACTION_DRAG_EXITED -> v.background = bg(false)
                            android.view.DragEvent.ACTION_DROP -> if (from != slot) {
                                val now = store.qMenu(k, store.videoOn).toMutableList()
                                val x = now[from]; now[from] = now[slot]; now[slot] = x
                                store.setQMenu(k, store.videoOn, now)
                                if (store.haptics) v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                v.post { refreshOpenMenu() }
                            }
                            android.view.DragEvent.ACTION_DRAG_ENDED -> { v.alpha = if (usable) 1f else TILE_OFF_ALPHA; v.background = bg(false) }
                        }
                        true
                    }
                }
                (if (id == "flash") flashIcon() else QuickMenu.icon(id))?.let { ic ->
                    t.addView(ImageView(this).apply { setImageResource(ic); imageTintList = android.content.res.ColorStateList.valueOf(if (lit) Ui.ACCENT else Ui.SOFT) },
                        LinearLayout.LayoutParams(dp(if (side) 16f else 20f), dp(if (side) 16f else 20f)))
                }
                t.addView(TextView(this).apply {
                    if (id == "grain") qGrainValue = this
                    text = value; textSize = 14f; typeface = Ui.condensed; gravity = Gravity.CENTER; setTextColor(if (lit) Ui.ACCENT else Ui.PAPER)
                    maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                    setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(1f) })
                // The tile's name, small, under its value.
                val bound = usable && boundToLook(id)
                t.addView(TextView(this).apply {
                    text = QuickMenu.label(id).uppercase(); textSize = 8f; typeface = Ui.mono; gravity = Gravity.CENTER; letterSpacing = 0.04f
                    setTextColor(if (bound) Ui.ACCENT else Ui.MUTED); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                    // 1.5.90 (Tom): a setting the look holds shows the link mark next to its name.
                    if (bound) { setCompoundDrawablesRelative(boundIcon(9f), null, null, null); compoundDrawablePadding = dp(3f); contentDescription = QuickMenu.label(id) + ", set by the look" }
                    setAutoSizeTextTypeUniformWithConfiguration(6, 8, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                row.addView(t, LinearLayout.LayoutParams(0, dp(if (side) 56f else 72f), 1f).apply { if (c < cols - 1) marginEnd = dp(6f) })
            }
            col.addView(row)
        }
        return col
    }

    // ---------- camera-control menus (0.9) ----------

    private fun opt(label: String, icon: Int = 0) = Ui.IconOpt(label, icon)

    /** Manual focus needs a lens that can move; otherwise it quietly behaves as continuous. */
    private fun focusModeEff(): String {
        val canManual = (camInfo?.minFocusDiopters ?: 0f) > 0f
        return if (store.focusMode == "manual" && !canManual) "continuous" else store.focusMode
    }

    private fun applyFocus() {
        camera.setFocusMode(focusModeEff(), FocusScale.diopters(store.focusPos, camInfo?.minFocusDiopters ?: 0f))
        renderer.peaking = store.peaking && focusModeEff() == "manual"
        glView.requestRender()
        applyFaceAf()
        refreshOverlay()
    }

    private fun focusMenu(): View {
        val col = Ui.vstack(this, 8f)
        val minD = camInfo?.minFocusDiopters ?: 0f
        val modes = listOf("single" to opt("Single", R.drawable.ic_m_single), "continuous" to opt("Continuous", R.drawable.ic_m_continuous)) +
            if (minD > 0f) listOf("manual" to opt("Manual", R.drawable.ic_m_manual)) else emptyList()
        col.addView(Ui.iconSegmented(this, "Focus", modes.map { it.second }, modes.indexOfFirst { it.first == focusModeEff() }.coerceAtLeast(0)) { i ->
            store.focusMode = modes[i].first; applyFocus(); refreshOpenMenu()
        })
        if (focusModeEff() == "manual") {
            val row = Ui.slider(this, "Distance", 0, 100, store.focusPos, 70, step = 1, fmt = { FocusScale.label(FocusScale.diopters(it, minD)) },
                labelWidthDp = 74f, valueWidthDp = 52f, onDone = { store.focusPos = it; refreshOverlay() }) { v ->
                camera.setFocusMode("manual", FocusScale.diopters(v, minD))
            }
            row.addView(Ui.iconToggle(this, opt("Peaking", R.drawable.ic_m_peaking), store.peaking, 64f) { on ->
                store.peaking = on; renderer.peaking = on; glView.requestRender()
            }, LinearLayout.LayoutParams(dp(64f), dp(46f)).apply { marginStart = dp(4f) })
            col.addView(row)
        }
        val meters = listOf("average" to opt("Average", R.drawable.ic_m_average), "centre" to opt("Centre", R.drawable.ic_m_centre), "spot" to opt("Spot", R.drawable.ic_m_spot))
        // 1.3.7: photos are exposed by Safelight itself from the whole frame; the camera's metering only drives video.
        col.addView(Ui.iconSegmented(this, "Metering", meters.map { it.second }, meters.indexOfFirst { it.first == store.metering }) { i ->
            store.metering = meters[i].first
            camera.setMetering(meteringEff(), spotU, spotV)
            refreshOverlay(); refreshOpenMenu()
        })
        col.addView(Ui.iconToggles(this, "Lock", listOf(opt("Exposure", R.drawable.ic_m_lock_exp), opt("Focus", R.drawable.ic_m_lock_focus)), listOf(aeLock, afLock)) { i, on ->
            if (i == 0) setLocks(ae = on) else setLocks(af = on)
        })
        return col
    }

    private fun driveMenu(): View {
        val col = Ui.vstack(this, 8f)
        val modes = listOf("single" to opt("Single", R.drawable.ic_m_shot), "burst" to opt("Burst", R.drawable.ic_m_burst),
            "night" to opt("Night", R.drawable.ic_m_night), "timer" to opt("Self-timer", R.drawable.ic_m_timer))
        col.addView(Ui.iconSegmented(this, "Shutter", modes.map { it.second }, modes.indexOfFirst { it.first == store.drive }) { i ->
            store.drive = modes[i].first; refreshOverlay(); refreshOpenMenu()
        })
        val counts = listOf(5, 10, 20)
        val delays = listOf(2, 10)
        when (store.drive) {
            "burst" -> col.addView(Ui.iconSegmented(this, "Frames", counts.map { opt("$it") }, counts.indexOf(store.burstCount)) { i ->
                store.burstCount = counts[i]; refreshOverlay(); refreshOpenMenu()
            })
            "timer" -> col.addView(Ui.iconSegmented(this, "Delay", delays.map { opt("$it s") }, delays.indexOf(store.timerSec)) { i ->
                store.timerSec = delays[i]; refreshOverlay(); refreshOpenMenu()
            })
            "night" -> col.addView(Ui.iconSegmented(this, "Frames", Store.NIGHT_FRAMES.map { opt("$it") }, Store.NIGHT_FRAMES.indexOf(store.nightFrames)) { i ->
                store.nightFrames = Store.NIGHT_FRAMES[i]; refreshOverlay(); refreshOpenMenu()
            })
        }
        col.addView(Ui.label(this, when (store.drive) {
            "burst" -> "Bursts save JPEG only, no RAW."
            "timer" -> "Press the shutter again to cancel."
            "night" -> "Hold still. The frames are aligned and merged into one photo" +
                (if (store.nightKeepFrames) "; the single frames go to Documents/Safelight/Night." else ".") + " More in Settings › Capture."
            else -> "One photo per press."
        }, 11f, Ui.MUTED))
        return col
    }

    // ---------- 1.5.45: creative modes (own menu: box, Q tile or any gesture) ----------

    // ---------- 1.5.74 (Tom: filters stack): one mode + any filters; "items" = the mode id or a filter id ----------

    /** What is on, the mode first, then the filters (photo only). */
    // 1.5.97: video has no modes and no graduated ND, but the bloom / mist filters (their panel too).
    private fun creativeActive(): List<String> = if (store.videoOn) store.filters.filter { it == "bloom" || it == "mist" || it == "ir" } else
        (if (store.creative != "off") listOf(store.creative) else emptyList()) + store.filters
    private fun itemOn(id: String) = if (Creative.isFilter(id)) store.filterOn(id) else store.creative == id
    private fun setItem(id: String, on: Boolean) {
        if (Creative.isFilter(id)) { store.setFilter(id, on); return }
        val next = if (on) id else if (store.creative == id) "off" else store.creative
        if (next != "multi") multi?.let { cancelMulti(it) }
        if (next != "lc") composite?.let { stopComposite(it) }
        store.creative = next
    }
    /** Short value of one item (badge, tile). */
    private fun itemShort(id: String): String = when (id) {
        "gnd" -> "GND"; "bloom" -> "Bloom"; "mist" -> "Mist"; "ir" -> "IR"
        else -> if (id == store.creative) creativeShort() else Creative.short(id, store.ndStops, store.multiFrames, 0, store.hdrFrames, store.hdrSpread, store.lcShutter, store.fsSteps)
    }
    private fun itemBadge(id: String) = itemShort(id).uppercase()
    /** Which active item the panel shows. */
    private var cbarFocus: String? = null
    private fun focusedItem(): String? = creativeActive().let { a -> cbarFocus?.takeIf { it in a } ?: a.firstOrNull() }

    private fun creativeShort(): String {
        composite?.let { c -> val sec = (System.currentTimeMillis() - c.startedAt) / 1000; return "LC ● %d:%02d".format(Locale.US, sec / 60, sec % 60) }
        return Creative.short(store.creative, store.ndStops, store.multiFrames, multi?.count ?: 0, store.hdrFrames, store.hdrSpread, store.lcShutter, store.fsSteps)
    }

    /** The night-style burst a creative mode takes on one press (nd · hdr), else null. */
    private fun creativeBurst(): String? = if (store.videoOn) null else when (store.creative) { "nd" -> "nd"; "hdr" -> "hdr"; "fs" -> "fs"; else -> null }

    /**
     * Whether this lens can take the mode that is on; says why not instead of firing. 1.5.164 (Tom: other cameras should
     * work as well): front cameras and lenses without RAW merge the phone's JPEGs ([RgbMerge]), so only two limits are left.
     */
    private fun creativeReady(): Boolean {
        val m = multi
        val why = when {
            store.creative == "fs" && camera.closestFocus <= 0f -> "This camera can't set its focus by hand"
            store.creative == "lc" && camInfo?.manualSensor == false -> "This camera can't set its shutter speed by hand"
            m != null && m.count > 0 && m.lens != lensNow() -> "Finish the multiple exposure with the camera it was started with"
            else -> null
        } ?: return true
        flash(why)
        return false
    }

    private fun lensNow() = "$front ${camInfo?.lensKey}"
    /** 1.5.164: photos of several frames are merged from the phone's own pictures: for its look, and where a lens has no RAW. */
    private fun mergesPictures() = camera.phoneSession || !(useRaw && camInfo?.rawAvailable == true)
    /** …and from RAW too, for the DNG (always with a film look; next to the pictures only where the memory allows both). */
    private fun mergesRaw() = useRaw && camInfo?.rawAvailable == true && (!camera.phoneSession || Runtime.getRuntime().maxMemory() >= 400L shl 20)

    /** One JPEG as pixels for a merge, sRGB, sensor orientation; shrunk only if a merge of its size wouldn't fit the memory. */
    private fun mergePixels(jpeg: ByteArray): Triple<IntArray, Int, Int>? {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, it) }
        if (b.outWidth <= 0) return null
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = SRGB
            inSampleSize = RgbMerge.sampleFor(b.outWidth.toLong() * b.outHeight, Runtime.getRuntime().maxMemory())
        }) ?: return null
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        return Triple(px, bmp.width, bmp.height).also { bmp.recycle() }
    }

    private fun creativeMenu(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // 1.5.72: two rows: the modes (one at a time), then the filters; 1.5.74 (Tom): filters stack, each on or off.
        val modes = listOf("off" to "Off", "nd" to "ND", "multi" to "Multi", "hdr" to "HDR", "lc" to "Comp.", "fs" to "Focus")
        val filters = listOf("gnd" to "GND", "bloom" to "Bloom", "mist" to "Mist", "ir" to "IR")
        val r1 = cbarRow()
        col.addView(r1, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        cbarChips(r1, modes.map { it.second to (it.first == store.creative) }) { i ->
            val id = modes[i].first
            creativeSet { if (id == "off") setItem(store.creative, false) else { setItem(id, true); cbarFocus = id } }
        }
        val r2 = cbarRow()
        col.addView(r2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(5f) })
        cbarChips(r2, filters.map { (if (store.filterOn(it.first)) "✓ " else "") + it.second to store.filterOn(it.first) }) { i ->
            val id = filters[i].first
            creativeSet { val on = !store.filterOn(id); setItem(id, on); if (on) cbarFocus = id }
        }
        if (creativeActive().isEmpty()) {
            col.addView(Ui.label(this, "Pick a mode (one at a time) and any filters: GND, Bloom, Mist and IR (infrared) stack with each other and with the mode. Their controls are the same here and in the panel over the preview. Drive (burst, night) is paused while a mode is on; the self-timer still works.", 11f, Ui.MUTED).apply { setPadding(0, dp(8f), 0, 0) })
        } else {
            col.addView(View(this), LinearLayout.LayoutParams(1, dp(6f)))
            fillCreative(col, inMenu = true)
            updateCreativeStatus()
        }
        return col
    }

    // ---------- 1.5.47: the creative bar over the bottom of the preview (as in the mockup) ----------

    private var cbar: LinearLayout? = null
    private var cbarStatus: TextView? = null
    private var cbarProgress: android.widget.ProgressBar? = null
    private var cbarRuler: FocusRuler? = null
    private var cbarKey: String? = null
    /** 1.5.64: which summary chip of the creative panel has its options open. */
    private var cbarOpen: String? = null
    private val GHOST_STEPS = listOf(30, 45, 60, 75, 90)
    private var shutterRing: ShutterRing? = null

    /**
     * 1.5.73 (Tom: closing the small panel switched bloom / mist off): the panel's ▾ only hides it; the mode stays on
     * (badge on the preview; tap it to bring the panel back) until it is switched off (Off, its tile, the menu).
     * A mode newly switched on shows its panel again.
     */
    // 1.5.78 (Tom: it popped up on every launch): hidden when the camera opens; it shows only when a mode or filter
    // is switched on, its badge is tapped or its tile is held.
    private var cbarHidden = true
    private var cbarModeSeen: List<String>? = null
    private fun hideCbar(h: Boolean) { cbarHidden = h; cbarKey = null; updateCreativeBar() }

    private fun creativeBarKey(): String = listOf(store.creative, store.filters, focusedItem(), store.videoOn, openMenu, sideways(), store.ndStops, store.multiFrames,
        store.multiBlend, multi?.count, multi != null, store.hdrFrames, store.hdrSpread, store.lcBlend, store.lcShutter, composite != null,
        store.fsSteps, store.gnd.stops, store.gnd.soft, store.bloom, store.mist, store.irKind, store.irStrength, Themes.current.accent).joinToString("|")

    /** Show, hide or rebuild the bar (cheap when nothing changed: then only the status line moves). */
    private fun updateCreativeBar() {
        updateCreativeBarNow()
        placeQr(); cbar?.post { placeQr() }  // once more when the panel has its height
    }
    private fun updateCreativeBarNow() {
        syncNd()
        syncGnd()
        syncDiffuse()
        syncIr()
        if (!::uiHost.isInitialized) return
        // A mode or filter newly switched on shows the panel again, on that item.
        val act = creativeActive()
        // 1.5.78 (Tom: nothing may pop up when a camera opens, front or back, photo or video): compared with what is
        // switched on regardless of photo/video, so coming back from video doesn't count as "newly on".
        val stored = (if (store.creative != "off") listOf(store.creative) else emptyList()) + store.filters
        val seen = cbarModeSeen
        // 1.5.93 (Tom): a filter switched on by the picked look doesn't open the panel.
        if (seen != null) act.firstOrNull { it !in seen && !store.filterFromLook(it) }?.let { cbarHidden = false; cbarFocus = it }
        cbarModeSeen = stored
        val want = act.isNotEmpty() && openMenu == null && !cbarHidden
        if (!want) {
            if (cbar?.visibility == View.VISIBLE && openMenu == null) fitPreviewAbove(0)
            cbar?.visibility = View.GONE; cbarKey = null
            updateCreativeStatus(); return
        }
        val key = creativeBarKey()
        if (key != cbarKey || cbar == null) { cbarKey = key; buildCreativeBar() }
        cbar?.visibility = View.VISIBLE
        // The live view moves up above the bar, as it does above a menu, so nothing of the frame is hidden.
        cbar?.let { b -> b.post { if (b.visibility == View.VISIBLE && openMenu == null) fitPreviewAbove(if (sideways()) 0 else b.height) } }
        updateCreativeStatus()
    }

    private fun cbarRow(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
    }

    private fun cbarChips(row: LinearLayout, items: List<Pair<String, Boolean>>, onPick: (Int) -> Unit) {
        for ((i, it) in items.withIndex()) row.addView(Ui.chip(this, it.first, it.second, 32f) { onPick(i) }.apply { setPadding(dp(4f), 0, dp(4f), 0) },
            LinearLayout.LayoutParams(0, dp(32f), 1f).apply { if (i < items.lastIndex) marginEnd = dp(5f) })
    }

    private fun creativeSet(change: () -> Unit) { change(); refreshOverlay(); refreshPinnedValues(); creativeRebuild() }
    /** Rebuild the creative panel wherever it shows: the Creative menu or the bar over the preview. */
    private fun creativeRebuild() { cbarKey = null; if (openMenu == "creative") refreshOpenMenu(); updateCreativeBar() }

    private fun buildCreativeBar() {
        val bar = cbar ?: object : LinearLayout(this) {
            // 1.5.78 (Tom: tedious to close, a small target): a swipe down anywhere on the panel hides it.
            private var y0 = 0f; private var x0 = 0f
            override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { y0 = e.rawY; x0 = e.rawX }
                    MotionEvent.ACTION_MOVE -> if (!sideways() && e.rawY - y0 > dp(36f) && e.rawY - y0 > 2 * Math.abs(e.rawX - x0)) return true
                }
                return false
            }
            override fun onTouchEvent(e: MotionEvent): Boolean {
                if (e.actionMasked == MotionEvent.ACTION_MOVE && !sideways() && e.rawY - y0 > dp(36f)) { hideCbar(true); return true }
                return super.onTouchEvent(e)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true // taps on the bar don't reach the preview (focus, gestures)
            setPadding(dp(14f), dp(8f), dp(14f), dp(10f))
            uiHost.addView(this, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
            cbar = this
        }
        bar.background = android.graphics.drawable.ColorDrawable((Ui.INK and 0x00FFFFFF) or 0xD0000000.toInt())
        bar.removeAllViews()
        fillCreative(bar, inMenu = false)
    }

    /**
     * 1.5.63 (Tom: a mode's controls differed between its own Q tile and the Creative menu): ONE panel. The bar over
     * the preview and the Creative menu are both filled here; the menu only adds the mode picker on top.
     */
    private fun fillCreative(bar: LinearLayout, inMenu: Boolean) {
        cbarRuler = null
        val md = focusedItem() ?: return
        // 1.5.74: several things on (a mode and filters): one chip each, the panel shows the one picked.
        // 1.5.78 (Tom: why are Bloom and Mist in the same panel?): only in the Creative menu; over the preview each
        // one has its own panel, opened from its own badge or tile.
        val act = creativeActive()
        if (inMenu && act.size > 1) {
            val sw = cbarRow()
            cbarChips(sw, act.map { itemShort(it) to (it == md) }) { i -> cbarFocus = act[i]; creativeRebuild() }
            bar.addView(sw, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6f) })
        }
        // Header: mode name · status · off.
        val head = cbarRow()
        head.addView(Ui.caps(this, Creative.label(md), Ui.ACCENT_TEXT).apply { typeface = Ui.condensed; textSize = 11f })
        val status = TextView(this).apply { textSize = 12f; setTextColor(Ui.PAPER); typeface = Ui.mono; gravity = Gravity.END; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        head.addView(status, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10f); marginEnd = dp(8f) })
        // 1.5.73: "Off" switches the mode off; ▾ (bar over the preview only) just hides the panel, the mode stays on.
        head.addView(Ui.chip(this, "Off", false, 36f) {
            creativeSet { setItem(md, false) }
            creativeChanged()
        }.apply { setPadding(dp(14f), 0, dp(14f), 0); contentDescription = "Turn ${Creative.label(md)} off" },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36f)))
        // 1.5.78 (Tom: closing meant aiming for a small point): a full-size Done button (or swipe the panel down).
        if (!inMenu) head.addView(Ui.chip(this, "Done", true, 36f) {
            hideCbar(true); flash(Tr.t("{0} stays on · tap its badge for the controls").replace("{0}", Tr.t(Creative.label(md))))
        }.apply { setPadding(dp(18f), 0, dp(18f), 0); contentDescription = "Hide the panel (${Creative.label(md)} stays on)" },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36f)).apply { marginStart = dp(8f) })
        bar.addView(head)
        cbarStatus = status
        val prog = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Ui.LINE)
        }
        bar.addView(prog, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3f)).apply { topMargin = dp(4f); bottomMargin = dp(4f) })
        cbarProgress = prog
        fun row(gapTop: Float = 6f): LinearLayout = cbarRow().also { bar.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(gapTop) }) }
        // 1.5.50: held sideways the bar keeps only its controls (Tom: the controls took too much of the view).
        val side = sideways()
        if (!inMenu) bar.setPadding(dp(14f), dp(if (side) 4f else 8f), dp(14f), dp(if (side) 6f else 10f))
        fun note(t: String) { if (!side) bar.addView(Ui.label(this, t, 11f, Ui.SOFT).apply { setPadding(0, dp(6f), 0, 0) }) }
        when (md) {
            "nd" -> {
                cbarChips(row(), Creative.ND_STOPS.map { Creative.ndLabel(it) to (it == store.ndStops) }) { i -> creativeSet { store.ndStops = Creative.ND_STOPS[i] } }
                note("Works like an ND filter: the shutter speed is ${1 shl store.ndStops}× longer at the same brightness. Pick a slow speed in Exposure, or leave it on A. Tripod or a steady surface.")
            }
            "multi" -> {
                val m = multi
                val done = m?.count ?: 0
                val total = m?.total ?: store.multiFrames
                val r = row()
                for (i in 1..total) {
                    val state = when { i <= done -> 2; i == done + 1 -> 1; else -> 0 }
                    r.addView(TextView(this).apply {
                        text = if (state == 2) "✓" else "$i"; textSize = 12f; gravity = Gravity.CENTER; typeface = Ui.mono
                        setTextColor(if (state == 0) Ui.MUTED else Ui.PAPER)
                        background = Ui.rounded(if (state == 2) Ui.SEL_FILL else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (state >= 1) Ui.ACCENT else Ui.LINE, dp(if (state == 1) 2f else 1f))
                    }, LinearLayout.LayoutParams(dp(30f), dp(32f)).apply { marginEnd = dp(4f) })
                }
                r.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
                r.addView(Ui.chip(this, "↶ Undo last", false, 32f) { multi?.let { undoMulti(it) } }.apply {
                    isEnabled = done > 0; alpha = if (done > 0) 1f else 0.4f
                })
                r.addView(Ui.chip(this, "Finish", done > 0, 32f) { multi?.let { if (it.count >= 1) finishMulti(it) } }.apply {
                    isEnabled = done > 0; alpha = if (done > 0) 1f else 0.4f
                    (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
                })
                // 1.5.64 (Tom: "very crowded"): one row of summary chips; a tap opens that choice's options (with a
                // line saying what they do) under it, a second tap or a pick closes it again.
                val sum = row()
                fun pick(key: String, text: String) = sum.addView(Ui.chip(this, "$text ▾", cbarOpen == key, 32f) {
                    cbarOpen = if (cbarOpen == key) null else key; creativeRebuild()
                }.apply { setPadding(dp(4f), 0, dp(4f), 0) }, LinearLayout.LayoutParams(0, dp(32f), 1f).apply { marginEnd = dp(5f) })
                pick("frames", "$total frames")
                pick("blend", Creative.BLENDS.first { it.first == store.multiBlend }.second)
                if (store.multiBlend == "add") pick("weight", if (store.multiBalance == 0) "Equal mix" else Creative.BALANCES.first { it.first == store.multiBalance }.second)
                pick("ghost", "Ghost ${store.ghostAlpha} %")
                (sum.getChildAt(sum.childCount - 1).layoutParams as LinearLayout.LayoutParams).marginEnd = 0
                fun explain(t: String) = bar.addView(Ui.label(this, t, 11f, Ui.SOFT).apply { setPadding(0, dp(4f), 0, 0) })
                when (cbarOpen.takeIf { it != "weight" || store.multiBlend == "add" }) {
                    "frames" -> cbarChips(row(), Creative.MULTI_FRAMES.map { "$it" to (it == total) }) { i ->
                        val n = Creative.MULTI_FRAMES[i]
                        if (n <= done) { flash("$done frames are already taken: finish or undo first"); return@cbarChips }
                        cbarOpen = null; creativeSet { store.multiFrames = n; multi?.total = n }
                    }
                    "blend" -> {
                        cbarChips(row(), Creative.BLENDS.map { it.second to (it.first == store.multiBlend) }) { i ->
                            if ((multi?.count ?: 0) > 0) { flash("The blend is set for this series: finish or undo first"); return@cbarChips }
                            cbarOpen = null; creativeSet { store.multiBlend = Creative.BLEND_IDS[i] }
                        }
                        explain("Add mixes the frames, each showing through at its share. Lighten keeps the brightest of the frames at each spot (light subjects on dark), Darken the darkest (dark shapes on light).")
                    }
                    "weight" -> {
                        cbarChips(row(), Creative.BALANCES.map { it.second to (it.first == store.multiBalance) }) { i ->
                            if ((multi?.count ?: 0) > 0) { flash("The balance is set for this series: finish or undo first"); return@cbarChips }
                            cbarOpen = null; creativeSet { store.multiBalance = Creative.BALANCES[i].first }
                        }
                        explain("Which frame comes out stronger in the mix. With 2 frames: First ++ ≈ 95 / 5, First + 75 / 25, Equal 50 / 50, Last + 25 / 75, Last ++ 5 / 95.")
                    }
                    "ghost" -> {
                        cbarChips(row(), GHOST_STEPS.map { "$it %" to (it == store.ghostAlpha) }) { i ->
                            store.ghostAlpha = GHOST_STEPS[i]; overlay.ghostAlpha = GHOST_STEPS[i] / 100f; overlay.invalidate()
                            cbarOpen = null; creativeRebuild()
                        }
                        explain("How strongly the frames already taken show over the viewfinder, to line up the next one. Only the viewfinder: the photo isn't changed.")
                    }
                }
            }
            "hdr" -> {
                val r = row()
                cbarChips(r, Creative.HDR_FRAMES.map { "$it frames" to (it == store.hdrFrames) } + Creative.HDR_SPREADS.map { "±$it EV" to (it == store.hdrSpread) }) { i ->
                    creativeSet { if (i < Creative.HDR_FRAMES.size) store.hdrFrames = Creative.HDR_FRAMES[i] else store.hdrSpread = Creative.HDR_SPREADS[i - Creative.HDR_FRAMES.size] }
                }
                note(Creative.hdrEvs(store.hdrFrames, store.hdrSpread).joinToString("  ") { ev -> if (ev > 0f) "+${fmtEv(ev)}" else if (ev < 0f) "−${fmtEv(-ev)}" else "0" } + " EV · hold still or use a tripod")
            }
            "lc" -> {
                val c = composite
                if (c != null) {
                    val r = row()
                    r.addView(Ui.label(this, "Only new light is added", 12f, Ui.SOFT), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    r.addView(Ui.chip(this, "■ Stop & save", true, 32f) { composite?.let { stopComposite(it) } }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = 0 })
                } else {
                    cbarChips(row(), Creative.LC_BLENDS.map { it.second to (it.first == store.lcBlend) }) { i -> creativeSet { store.lcBlend = Creative.LC_BLEND_IDS[i] } }
                    cbarChips(row(), Creative.LC_SHUTTERS.map { Creative.shutterLabel(it) to (it == store.lcShutter) }) { i -> creativeSet { store.lcShutter = Creative.LC_SHUTTERS[i] } }
                    note("Tripod · press the shutter to start, again to stop")
                }
            }
            "gnd" -> {
                val g = store.gnd
                cbarChips(row(), Gnd.STOPS.map { "−${it.toInt()} EV" to (it == g.stops) }) { i -> creativeSet { store.gnd = store.gnd.copy(stops = Gnd.STOPS[i]) } }
                cbarChips(row(), Gnd.SOFTS.map { it.second to (it.first.toFloat() == g.soft) }) { i -> creativeSet { store.gnd = store.gnd.copy(soft = Gnd.SOFTS[i].first.toFloat()) } }
                bar.addView(Ui.slider(this, "Angle", -90, 90, Math.round(g.angle), 0, fmt = { "$it°" }, labelWidthDp = 56f, step = 1,
                    onDone = { creativeRebuild() }) { v -> store.gnd = store.gnd.copy(angle = v.toFloat()); syncGnd() },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4f) })
                bar.addView(Ui.slider(this, "Position", 0, 100, Math.round(g.cv * 100), 45, fmt = { "$it %" }, labelWidthDp = 56f, step = 1,
                    onDone = { creativeRebuild() }) { v -> store.gnd = store.gnd.copy(cu = 0.5f, cv = v / 100f); syncGnd() },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                note("Drag the line to move it, the round handle to turn it. The side the EV label is on gets darker.")
            }
            "bloom", "mist" -> {
                // 1.5.72: size chips, strength slider, one line on what the filter does.
                val d = if (md == "mist") store.mist else store.bloom
                fun put(nd: Diffuse) { if (md == "mist") store.mist = nd else store.bloom = nd }
                cbarChips(row(), (if (d.mist) Diffuse.MIST_SIZES else Diffuse.BLOOM_SIZES).mapIndexed { i, n -> n to (i == d.size) }) { i ->
                    creativeSet { put(d.copy(size = i)) }
                }
                // 1.5.92 (Tom): the look's own strength is a tick on the slider (and its double-tap value), with a line saying so.
                val lookV = Store.lookProc[md]
                var lookLine: TextView? = null
                fun lookText() = if (store.filterFromLook(md)) Tr.t("Set by the look: picking it again brings this back.")
                    else Tr.t("The look sets") + " " + (if (lookV == 0) Tr.t("Off") else "$lookV %") + Tr.t(": changed until you pick a look again.")
                bar.addView(Ui.slider(this, "Strength", 0, 100, Math.round(d.strength * 100), lookV?.takeIf { it > 0 } ?: if (d.mist) 35 else 40, fmt = { "$it %" }, labelWidthDp = 64f, step = 5,
                    // 1.5.74: no rebuild of the panel under the finger when the slider is let go (nothing else in it depends on it).
                    onDone = { if (!inMenu) cbarKey = creativeBarKey(); refreshPinnedValues() }, mark = lookV?.takeIf { it > 0 }) { v ->
                        put((if (md == "mist") store.mist else store.bloom).copy(strength = v / 100f)); syncDiffuse(); updateCreativeStatus()
                        lookLine?.apply { text = lookText(); setTextColor(Ui.MUTED) }
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4f) })
                if (lookV != null) bar.addView(Ui.label(this, lookText(), 11f, if (store.filterFromLook(md)) Ui.ACCENT else Ui.MUTED).apply {
                    setCompoundDrawablesRelative(boundIcon(12f), null, null, null); compoundDrawablePadding = dp(6f); lookLine = this })
                note(if (d.mist) "Size = how far the light spreads: Near keeps a glow round lights, Wide veils the whole picture. Strength = how thick the fog is."
                    else "Size = how far the glow reaches from lights and bright edges. Strength = how much of the light is spread; the shadows stay dark.")
            }
            "ir" -> {
                // 1.5.181: which infrared film, how strong, and what it can and can't know.
                cbarChips(row(), FilmResponse.FILTER_KINDS.map { it.second to (it.first == store.irKind) }) { i -> creativeSet { store.irKind = FilmResponse.FILTER_KINDS[i].first } }
                bar.addView(Ui.slider(this, "Strength", 0, 100, store.irStrength, 100, fmt = { "$it %" }, labelWidthDp = 64f, step = 5,
                    onDone = { if (!inMenu) cbarKey = creativeBarKey(); refreshPinnedValues() }) { v -> store.irStrength = v; syncIr(); updateCreativeStatus() },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4f) })
                note(FilmResponse.KINDS[store.irKind].note)
                note("Worked out from the colours: best outdoors by daylight.")
            }
            "fs" -> {
                // 1.5.64 (Tom: the scale jumped about and couldn't be set): the range is two handles you drag, from the
                // closest the lens focuses to infinity; it no longer follows the autofocus.
                val ruler = FocusRuler(this).apply {
                    near = store.fsNear; far = store.fsFar
                    if (::camera.isInitialized) closest = camera.closestFocus
                    onChange = { n, f -> store.fsNear = n; store.fsFar = f; updateCreativeStatus() }
                    onDone = { refreshPinnedValues() }
                }
                bar.addView(ruler, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44f)).apply { topMargin = dp(2f) })
                cbarRuler = ruler
                val r = row()
                cbarChips(r, Creative.FS_STEPS.map { "$it steps" to (it == store.fsSteps) }) { i ->
                    creativeSet { store.fsSteps = Creative.FS_STEPS[i] }
                }
                note("Drag the ends to the nearest and farthest distances that must be sharp · tripod")
            }
        }
    }

    private fun fmtEv(v: Float) = if (v == Math.round(v).toFloat()) "${Math.round(v)}" else String.format(Locale.US, "%.1f", v)

    /** Status line, progress bar, focus ruler and the ring round the shutter (called as frames arrive). */
    private fun updateCreativeStatus() {
        val md = focusedItem() ?: "off"
        val on = md != "off" && (!store.videoOn || Creative.isFilter(md))
        val s = night?.takeIf { it.kind == md }
        val c = composite?.takeIf { md == "lc" }
        val m = multi
        var frac = -1f
        val text: String = when {
            !on -> ""
            s != null && s.arrived < s.total -> { frac = s.arrived / s.total.toFloat(); "Frame ${s.arrived + 1} / ${s.total} · keep still" }
            s != null -> { frac = 1f; "Merging…" }
            c != null -> { val sec = (System.currentTimeMillis() - c.startedAt) / 1000
                frac = 0f; "● %d:%02d · %d frames in".format(Locale.US, sec / 60, sec % 60, c.frames) }
            md == "multi" -> { val done = m?.count ?: 0; val tot = m?.total ?: store.multiFrames
                frac = done / tot.toFloat(); if (done == 0) "Frame 1 of $tot" else "Frame ${done + 1} of $tot · line up" }
            md == "nd" -> { frac = 0f
                val n = 1 shl store.ndStops
                ndEffective()?.let { (eff, iso) ->
                    val each = eff / n
                    "${fmtShutter(eff)} s · ISO $iso · $n × ${fmtShutter(each)}" + if (each < Creative.ND_FRAME_NS * 0.7) " (gaps)" else ""
                } ?: Creative.ndLabel(store.ndStops) }
            md == "gnd" -> store.gnd.let { g -> "−${fmtEv(g.stops)} EV · ${Math.round(g.angle)}°" + if (front) " · back camera only" else "" }
            md == "bloom" -> store.bloom.summary()
            md == "mist" -> store.mist.summary()
            md == "ir" -> store.irSummary()
            md == "fs" && ::camera.isInitialized -> fsPlan().let { p -> if (p.isEmpty()) "Focus can't be set by hand" else "${p.size} steps · ${Creative.fsDistance(p.first())} → ${Creative.fsDistance(p.last())}" }
            else -> { frac = 0f; Creative.short(md, store.ndStops, store.multiFrames, 0, store.hdrFrames, store.hdrSpread, store.lcShutter, store.fsSteps) }
        }
        cbarStatus?.text = text
        cbarProgress?.let { p ->
            val show = on && frac >= 0f && (s != null || md == "multi")
            p.visibility = if (show) View.VISIBLE else View.INVISIBLE
            if (show) p.progress = (frac * 1000).toInt()
        }
        cbarRuler?.let { r ->
            if (::camera.isInitialized) {
                r.closest = camera.closestFocus
                r.steps = fsPlan()
            }
        }
        shutterRing?.let { r -> r.fraction = if (on) frac.coerceAtLeast(0f) else -1f; r.stop = on && c != null }
        // A running series keeps its clock / ruler moving.
        if (on && c != null && !creativeTicking) { creativeTicking = true; glView.postDelayed({ creativeTicking = false; updateCreativeStatus() }, 1000L) }
    }
    private var creativeTicking = false
    /** 1.5.64: the focus stack's lens positions, from the range set on the ruler. */
    private fun fsPlan(): FloatArray = if (::camera.isInitialized) Creative.fsFocus(store.fsNear, store.fsFar, store.fsSteps, camera.closestFocus) else FloatArray(0)
    private fun creativeChanged() { if (openMenu == "creative") refreshOpenMenu(); updateCreativeBar() }

    /** 1.5.46 Live composite: frames repeat until the shutter is pressed again; the merge so far replaces the preview. */
    private inner class CompositeSession(val shutterNs: Long, val iso: Int, val blend: String, val orient: Int, val warm: Float?, val bias: Float) {
        val startedAt = System.currentTimeMillis()
        var frames = 0
        var running = true
        var inFlight = false
        var finished = false
        var stack: MultiStack? = null
        /** 1.5.164: the same from the phone's pictures ([pictures]). */
        var rgb: RgbLightStack? = null
        val pictures = mergesPictures()
        val raws = mergesRaw()
        var first: CameraController.NightFrame? = null
        val lock = kotlinx.coroutines.sync.Mutex()
        val plan = CameraController.FramePlan { _, _, isoMin, isoMax, _, _ -> listOf(shutterNs to iso.coerceIn(isoMin, isoMax)) }
    }
    private var composite: CompositeSession? = null

    private fun startComposite() {
        val (e, i) = resolvedOrMetered() ?: (100_000_000L to 400)
        val ir = camInfo?.isoRange ?: intArrayOf(100, 6400)
        val sh = store.lcShutter
        val c = CompositeSession(sh, Creative.lcIso(e.toDouble() * i, sh, ir[0], ir[1]), store.lcBlend, deviceOrientation, renderer.autoWarm, renderer.meterBias)
        composite = c
        capturing = false
        overlay.ghostAlpha = 1f
        flash("Live composite · tripod · press the shutter again to stop")
        compositeNext(c, first = true)
        refreshOverlay(); refreshPinnedValues()
        creativeChanged()
        updateBusy()
    }

    private fun compositeNext(c: CompositeSession, first: Boolean = false) {
        if (!c.running || composite !== c) return
        if (System.currentTimeMillis() - c.startedAt > Creative.LC_MAX_MS) { flash("Live composite: 30 minutes reached, saving"); stopComposite(c); return }
        c.inFlight = true
        camera.captureNight(1, c.orient, c.raws, c.plan, jpegFirst = first, jpegAll = c.pictures)
        // A frame that never arrives (camera gone) must not hold the series forever.
        val waitMs = c.shutterNs / 1_000_000L + 6000L + if (c.pictures) camera.jpegStallMs else 0L
        glView.postDelayed({ if (composite === c && c.inFlight && !c.finished) { Log.w(TAG, "composite: frame timed out"); c.inFlight = false; if (c.running) compositeNext(c) else finishComposite(c) } }, waitMs)
    }

    private fun onCompositeFrame(c: CompositeSession, f: CameraController.NightFrame) {
        c.inFlight = false
        val raw = f.raw
        if (if (c.pictures) f.jpeg != null else raw != null) {
            if (c.first == null) c.first = f
            c.frames++
            val k = c.frames
            lifecycleScope.launch {
                val bmp = try {
                    c.lock.withLock {
                        withContext(Dispatchers.Default) {
                            val how = if (c.blend == "add") "add" else "lighten"
                            if (raw != null) { val st = c.stack; if (st == null) c.stack = MultiStack(raw, how) else st.add(raw, 0.0) }
                            if (c.pictures) mergePixels(f.jpeg!!)?.let { (p, w, h) -> val st = c.rgb; if (st == null) c.rgb = RgbLightStack(p, w, h, how) else st.add(p, w, h, 0.0) }
                            val (px, pw, ph) = c.rgb?.preview(8) ?: c.stack!!.preview(8, if (c.blend == "add") k.toFloat() else 1f)
                            val b = Bitmap.createBitmap(px, pw, ph, Bitmap.Config.ARGB_8888)
                            uprightBitmap(b, camInfo?.sensorOrientation ?: 90, front)
                        }
                    }
                } catch (t: Throwable) { Log.e(TAG, "composite add", t); null }
                if (bmp != null && composite === c && !c.finished) overlay.ghost = bmp else bmp?.recycle()
                refreshOverlay(); refreshPinnedValues()
                creativeChanged()
            }
        }
        if (c.running) compositeNext(c) else finishComposite(c)
    }

    /** Stop after the frame in flight ([now]: don't wait for it, e.g. the app is leaving). */
    private fun stopComposite(c: CompositeSession, now: Boolean = false) {
        if (!c.running && !now) return
        c.running = false
        if (now || !c.inFlight) finishComposite(c) else flash("Stopping after this frame…")
    }

    private fun finishComposite(c: CompositeSession) {
        if (c.finished) return
        c.finished = true
        c.running = false
        if (composite === c) composite = null
        overlay.ghost = null
        overlay.ghostAlpha = 0.45f
        refreshOverlay(); refreshPinnedValues()
        creativeChanged()
        val first = c.first ?: run { flash("Live composite: no frame arrived"); return }
        val jpeg = first.jpeg ?: run { flash("Live composite: the first frame had no JPEG"); return }
        val recipe = lib.working
        val name = (lib.active?.name ?: "No look") + if (lib.modified) " (edited)" else ""
        val lk = look()
        val saveOrig = prefs.getBoolean("keepOriginal", false)
        val keepDng = prefs.getBoolean("keepDng", true)
        val opts = SaveOptions(p3 = prefs.getString("colorSpace", "srgb") == "p3", quality = prefs.getInt("jpegQuality", 95), calKey = calKey, frameRatio = Frames.ratioOf(store.frame))
        val stamp = uniqueStamp(c.startedAt)
        pending++
        updateBusy()
        lifecycleScope.launch {
            try {
                val (uri, thumbBmp) = developQueue.withLock {
                    withContext(Dispatchers.Default) {
                        val (st, rgb) = c.lock.withLock { c.stack to c.rgb }
                        c.stack = null; c.rgb = null
                        val px = rgb?.merged()
                        val merged = st?.merged()
                        if (px == null && merged == null) error("no frames")
                        val got = rgb?.frames ?: st!!.frames
                        Log.i(TAG, "composite: $got frames, ${c.blend}" + if (px != null) ", pictures" else "")
                        val out = NightOut(stamp, "film", "$NIGHT_DIR/SPK_$stamp", got, rgb?.effectiveFrames() ?: st!!.effectiveFrames(), if (keepDng) st?.dngSamples() else null, px, rgb?.w ?: 0, rgb?.h ?: 0, suffix = "composite")
                        val shot = CameraController.Shot(jpeg, merged, first.dng?.invoke(), first.rotation, first.mirror, first.exposureNs, first.iso, first.exposureRatio, decode = first.decode)
                        shot.warm = c.warm; shot.meterBias = c.bias
                        developAndSave(shot, recipe, name, lk, saveOrig, keepDng, opts, saveSample = false, night = out)
                    }
                }
                lastUri = uri; thumbGen++
                thumb.setImageBitmap(thumbBmp)
                thumbCache.clear()
                flash("Live composite saved (${c.frames} frames)")
            } catch (t: Throwable) {
                Log.e(TAG, "composite failed", t)
                Tr.toast(this@MainActivity, "Live composite failed: ${t.message}", Toast.LENGTH_LONG).show()
            } finally {
                pending--
                updateBusy()
            }
        }
    }

    /** Multiple exposure: the frames of one series (1.5.47: kept until the end, so the last can be undone). */
    private inner class MultiSession(var total: Int, val blend: String, val balance: Int) {
        fun weight(i: Int) = if (blend == "add") Creative.multiWeight(i, total, balance) else 1f
        val shots = ArrayList<CameraController.Shot>()
        val smalls = ArrayList<Bitmap>()
        val count get() = shots.size
        val lock = kotlinx.coroutines.sync.Mutex()
        var closed = false
        /** 1.5.164: the camera of the series, and whether it is merged from the phone's pictures. */
        val lens = lensNow()
        val pictures = mergesPictures()
    }
    private var multi: MultiSession? = null

    /** One frame of a multiple exposure (main thread). False: not taken over (it can't be merged), develop it as a normal photo. */
    private fun multiAdd(shot: CameraController.Shot): Boolean {
        val raw = shot.raw
        if (if (multi?.pictures ?: mergesPictures()) shot.jpeg.isEmpty() else raw == null) return false
        val m = multi ?: MultiSession(store.multiFrames, store.multiBlend, store.multiBalance).also { multi = it }
        if (shot.stamp == null) shot.stamp = uniqueStamp(shot.takenAt)
        m.shots += shot
        val idx = m.count
        capturing = false
        updateBusy()
        // The frame waits on disk until the series is merged (a few frames × 24 MB).
        val f = java.io.File(cacheDir, "multi_${shot.stamp}.raw")
        if (raw != null) lifecycleScope.launch(Dispatchers.IO) { raw.spill(f) }
        val jpeg = shot.jpeg
        val turn = camInfo?.sensorOrientation ?: 90; val flip = front
        lifecycleScope.launch {
            val small = withContext(Dispatchers.Default) {
                try { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = 8 })?.let { uprightBitmap(it, turn, flip) } }
                catch (e: Exception) { Log.w(TAG, "ghost", e); null }
            }
            if (small != null && multi === m && !m.closed && m.shots.contains(shot)) { m.smalls += small; redrawGhost(m) } else small?.recycle()
            if (idx >= m.total && multi === m) finishMulti(m)
        }
        if (idx < m.total) flash("Frame $idx of ${m.total} · line up the next")
        refreshOverlay(); refreshPinnedValues()
        creativeChanged()
        return true
    }

    /** The frames so far, blended as the merge will be, as a ghost over the preview. */
    private fun redrawGhost(m: MultiSession) {
        val list = m.smalls.toList()
        if (list.isEmpty()) { overlay.ghost = null; return }
        lifecycleScope.launch {
            val g = withContext(Dispatchers.Default) {
                try {
                    val base = list[0]
                    val out = Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888)
                    val cv = android.graphics.Canvas(out)
                    var tot = 0f
                    for ((i, b) in list.withIndex()) {
                        val p = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
                        if (i > 0) when (m.blend) {
                            "lighten" -> p.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.LIGHTEN)
                            "darken" -> p.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DARKEN)
                            else -> { val w = m.weight(i); p.alpha = (255f * w / (tot + w)).toInt().coerceIn(1, 255) }
                        }
                        tot += m.weight(i)
                        cv.drawBitmap(b, null, android.graphics.Rect(0, 0, out.width, out.height), p)
                    }
                    out
                } catch (e: Exception) { Log.w(TAG, "ghost", e); null }
            }
            if (g == null || multi !== m || m.closed) { g?.recycle(); return@launch }
            overlay.ghostAlpha = store.ghostAlpha / 100f
            overlay.ghost = g
        }
    }

    /** 1.5.47 (mockup): take the last frame back. */
    private fun undoMulti(m: MultiSession) {
        if (m.closed || m.shots.isEmpty()) return
        val last = m.shots.removeAt(m.shots.lastIndex)
        last.dng?.close()
        java.io.File(cacheDir, "multi_${last.stamp}.raw").delete()
        if (m.smalls.size > m.shots.size) m.smalls.removeAt(m.smalls.lastIndex).recycle()
        if (m.shots.isEmpty()) { cancelMulti(m); flash("Multiple exposure: no frames left"); return }
        redrawGhost(m)
        flash("Frame ${m.count + 1} taken back")
        refreshOverlay(); refreshPinnedValues()
        creativeChanged()
    }

    private fun cancelMulti(m: MultiSession) {
        if (m.closed) return
        m.closed = true
        if (multi === m) multi = null
        overlay.ghost = null
        for (sh in m.shots) { sh.dng?.close(); java.io.File(cacheDir, "multi_${sh.stamp}.raw").delete() }
        m.shots.clear()
        refreshOverlay(); refreshPinnedValues()
        creativeChanged()
    }

    /** Merge and develop the series (after its last frame, or Finish). */
    private fun finishMulti(m: MultiSession) {
        if (m.closed) return
        m.closed = true
        if (multi === m) multi = null
        overlay.ghost = null
        refreshOverlay(); refreshPinnedValues()
        creativeChanged()
        val shots = m.shots.toList()
        val first = shots.firstOrNull() ?: return
        val recipe = lib.working
        val name = (lib.active?.name ?: "No look") + if (lib.modified) " (edited)" else ""
        val lk = look()
        val saveOrig = prefs.getBoolean("keepOriginal", false)
        val keepDng = prefs.getBoolean("keepDng", true)
        val opts = SaveOptions(p3 = prefs.getString("colorSpace", "srgb") == "p3", quality = prefs.getInt("jpegQuality", 95), calKey = calKey, frameRatio = Frames.ratioOf(store.frame))
        val stamp = first.stamp ?: uniqueStamp(first.takenAt)
        pending++
        updateBusy()
        lifecycleScope.launch {
            try {
                val (uri, thumbBmp) = developQueue.withLock {
                    withContext(Dispatchers.Default) {
                        var st: MultiStack? = null
                        for ((i, sh) in shots.withIndex()) {
                            val r = sh.raw?.take() ?: continue
                            val cur = st
                            if (cur == null) st = MultiStack(r, m.blend) { m.weight(it) } else if (!cur.add(r, 0.0)) Log.w(TAG, "multi: frame ${i + 1} doesn't fit")
                            if (i > 0) sh.dng?.close()
                        }
                        val merged = st?.merged()
                        val dng = if (keepDng) st?.dngSamples() else null
                        var got = st?.frames ?: 0; var eff = st?.effectiveFrames() ?: 1f
                        st = null
                        var rgb: RgbLightStack? = null
                        if (m.pictures) for ((i, sh) in shots.withIndex()) {
                            val (p, w, h) = mergePixels(sh.jpeg) ?: continue
                            val cur = rgb
                            if (cur == null) rgb = RgbLightStack(p, w, h, m.blend) { m.weight(it) } else if (!cur.add(p, w, h, 0.0)) Log.w(TAG, "multi: picture ${i + 1} doesn't fit")
                        }
                        rgb?.let { got = it.frames; eff = it.effectiveFrames() }
                        val px = rgb?.merged()
                        if (px == null && merged == null) error("no frames")
                        Log.i(TAG, "multi: $got frames, ${m.blend}, balance ${m.balance}" + if (px != null) ", pictures" else "")
                        val out = NightOut(stamp, "film", "$NIGHT_DIR/SPK_$stamp", got, eff, dng, px, rgb?.w ?: 0, rgb?.h ?: 0, suffix = "multi")
                        val shot = CameraController.Shot(first.jpeg, merged, first.dng, first.rotation, first.mirror, first.exposureNs, first.iso, first.exposureRatio, first.compEv, first.decode)
                        shot.warm = first.warm; shot.meterBias = first.meterBias
                        developAndSave(shot, recipe, name, lk, saveOrig, keepDng, opts, saveSample = false, night = out)
                    }
                }
                lastUri = uri; thumbGen++
                thumb.setImageBitmap(thumbBmp)
                thumbCache.clear()
                flash("Multiple exposure saved")
            } catch (t: Throwable) {
                Log.e(TAG, "multi failed", t)
                Tr.toast(this@MainActivity, "Multiple exposure failed: ${t.message}", Toast.LENGTH_LONG).show()
            } finally {
                for (sh in shots) java.io.File(cacheDir, "multi_${sh.stamp}.raw").delete()
                m.smalls.forEach { it.recycle() }; m.smalls.clear()
                pending--
                updateBusy()
            }
        }
    }

    private fun frameMenu(): View {
        val col = Ui.vstack(this, 8f)
        val ratios = Frames.RATIOS
        col.addView(Ui.iconSegmented(this, "Crop", ratios.map { Ui.IconOpt(it.first, aspect = it.second) }, ratios.indexOfFirst { it.first == store.frame }) { i ->
            store.frame = ratios[i].first; refreshOverlay(); refreshOpenMenu()
        })
        col.addView(Ui.label(this, "The photo is cropped. The RAW keeps the whole sensor.", 11f, Ui.MUTED))
        return col
    }

    private fun displayMenu(): View {
        val col = Ui.vstack(this, 8f)
        val grids = listOf("off" to opt("Off", R.drawable.ic_m_grid_off), "thirds" to opt("Thirds", R.drawable.ic_m_thirds), "square" to opt("Square", R.drawable.ic_m_square))
        col.addView(Ui.iconSegmented(this, "Grid", grids.map { it.second }, grids.indexOfFirst { it.first == store.grid }) { i ->
            store.grid = grids[i].first; refreshOverlay(); refreshOpenMenu()
        })
        val shows = listOf(opt("Level", R.drawable.ic_m_level), opt("Histogram", R.drawable.ic_m_histogram), opt("Clipping", R.drawable.ic_m_clipping))
        col.addView(Ui.iconToggles(this, "Show", shows, listOf(store.level, store.histogram, store.clipping)) { i, on ->
            when (i) { 0 -> store.level = on; 1 -> store.histogram = on; else -> store.clipping = on }
            applyDisplay()
        })
        col.addView(Ui.iconToggles(this, "Faces", listOf(opt("Face AF"), opt("Eye AF")), listOf(store.faceAf, store.faceAf && store.eyeAf)) { i, on ->
            if (i == 0) store.faceAf = on else { store.eyeAf = on; if (on) store.faceAf = true }
            applyFaceAf(); refreshOpenMenu()
        })
        return col
    }

    private fun formatMenu(): View {
        val col = Ui.vstack(this, 8f)
        Ui.formatRows(this, prefs, onRawEnabled = {
            // The camera session only carries a RAW stream if it was opened with one.
            surfaceTexture?.let { camera.neutral = neutral; camera.open(front, it, true, videoSetup()) }
        }) { refreshOverlay(); refreshOpenMenu() }.forEach { col.addView(it) }
        col.addView(Ui.label(this, "RAW files and their .xmp sidecars go to Documents/Safelight; JPEGs to Pictures/Safelight.", 11f, Ui.MUTED))
        return col
    }

    /** Level, histogram and clipping on or off; the histogram is only computed while it is shown. */
    private fun applyDisplay() {
        val shown = resumed && store.histogram
        renderer.onHistogram = if (shown) { bins, _ -> overlay.setHistogram(bins) } else null
        if (!shown) overlay.setHistogram(null)
        renderer.clipping = store.clipping
        overlay.levelOn = store.level
        overlay.resumed = resumed
        overlay.showClipping = store.clipping
        glView.requestRender()
    }

    /** Push stored settings and session state into the overlay (grid, crop, metering zone, badges). */
    private fun refreshOverlay() {
        val vm = if (store.videoOn) videoMode() else null
        overlay.frameRatio = if (vm != null) vm.w.toFloat() / vm.h else Frames.ratioOf(store.frame)
        syncVideoHold()
        overlay.grid = store.grid
        overlay.afScale = Store.AF_SIZES[store.afSize - 1].second
        overlay.gridMirror = store.guideMirror
        overlay.meteringMode = meteringEff()
        overlay.spotU = spotU; overlay.spotV = spotV
        renderer.meterMode = meteringEff(); renderer.spotU = spotU; renderer.spotV = spotV
        overlay.focusU = focusU; overlay.focusV = focusV
        overlay.showFocus = focusModeEff() != "manual"
        overlay.locked = aeLock || afLock
        val b = ArrayList<Pair<String, Boolean>>()
        // Locks and the eye being followed are state, not settings: always shown.
        if (aeLock) b += "AE-L" to true
        if (afLock) b += "AF-L" to true
        if (overlay.trackEye) b += "EYE" to true
        // Night changes how the shutter behaves (hold still): always shown.
        if (store.drive == "night" && vm == null && store.creative == "off") b += "NIGHT ×${store.nightFrames}" to true
        // 1.5.171 (Tom): no more "Dim · Night?" suggestion (1.5.55); night mode is switched on by hand.
        // 1.5.45: a creative mode changes what the shutter does: always shown.
        // 1.5.74: one badge per filter that is on too (tap one: its panel).
        for (it in creativeActive()) b += itemBadge(it) to true   // 1.5.97: video shows its bloom / mist badges too
        // Flash / light: shown whenever it's not off (lit when it will fire).
        if (vm == null && usesScreenFlash() && store.screenFlash != "off") b += FlashIcons.screenBadge(store.screenFlash) to (screenFlashWillFire() || store.screenFlash == "torch")
        if (vm != null && videoScreenLight() && store.videoScreenLight) b += FlashIcons.screenBadge("torch") to true
        if (camera.hasFlash) {
            if (vm == null && store.flash != "off") b += FlashIcons.backBadge(store.flash) to (camera.flashWillFire || store.flash == "torch")
            if (vm != null && store.videoTorch) b += FlashIcons.backBadge("torch") to true
        }
        if (vm != null) {
            // Video mode: what is being recorded is state, so it always shows.
            b += (vm.label + if (vm.highSpeed && store.videoSlowMo) " · SLOW ×${vm.fps / 30}" else "") to (recorder != null)
            if (!store.videoAudio) b += "NO SOUND" to false
            if (thermalStatus >= android.os.PowerManager.THERMAL_STATUS_CRITICAL) b += "HOT" to true
        }
        if (store.badges && vm == null) {
            if (focusModeEff() == "manual") b += "MF " + FocusScale.label(FocusScale.diopters(store.focusPos, camInfo?.minFocusDiopters ?: 0f)) to false
            when (meteringEff()) { "centre" -> b += "CENTRE" to false; "spot" -> b += "SPOT" to false }
            if (store.focusMode == "single") b += "AF-S" to false
            when (store.drive) { "burst" -> b += "BURST ×${store.burstCount}" to false; "timer" -> b += "${store.timerSec} S TIMER" to false }
            if (store.frame != "4:3") b += store.frame to false
            // RAW + JPEG is the default: only the departure from it gets a badge.
            if (!(prefs.getBoolean("keepDng", true) && useRaw)) b += "JPEG ONLY" to false
            if (prefs.getString("colorSpace", "srgb") == "p3" && !lib.working.phone) b += "P3" to false
        }
        overlay.badges = b
        overlay.invalidate()
    }

    private fun exposureMenu(): View {
        val side = sideways()
        val col = Ui.vstack(this, if (side) 4f else 10f)
        val tiles = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        expValueViews.clear()
        for ((id, label, value) in listOf(Triple("ev", "EV", evText()), Triple("shutter", "SHUTTER", shutterText()), Triple("iso", "ISO", isoText()))) {
            val on = expSel == id
            val t = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else Ui.CHIP, dp(2f))
                // Tap picks the value to set; double-tap puts it back to 0 / Auto.
                setOnClickListener { if (tappedTwice("tile:$id")) resetValue(id) else if (expSel != id) { expSel = id; refreshOpenMenu() } }
                isSelected = on
                contentDescription = "$label $value"
            }
            // 1.5.50: sideways, label and value share one low line.
            if (side) t.orientation = LinearLayout.HORIZONTAL
            t.addView(Ui.caps(this, label).apply { gravity = Gravity.CENTER; if (side) setPadding(0, 0, dp(6f), 0) })
            t.addView(TextView(this).apply {
                text = value; textSize = if (side) 14f else 18f; typeface = Ui.condensed; setTextColor(valueColour(id)); gravity = Gravity.CENTER
                expValueViews[id] = this
            })
            tiles.addView(t, LinearLayout.LayoutParams(0, dp(if (side) 34f else 52f), 1f).apply { marginEnd = if (id != "iso") dp(8f) else 0 })
        }
        refreshExpTiles()
        col.addView(tiles)
        val style = store.valueStyle
        if (style != "slider") {
            // Ruler or dial (Settings › Controls › Feel).
            // Full stops are the labelled ones; "A" (auto) is always labelled.
            fun fullStop(x: Double) = kotlin.math.abs(x - Math.round(x)) < 0.12
            fun shutterMajor(i: Int) = i == 0 || fullStop(Math.log(shutterValues[i - 1].second / 1e9) / Math.log(2.0))
            fun isoMajor(i: Int) = i == 0 || fullStop(Math.log(isoValues[i - 1] / 100.0) / Math.log(2.0))
            fun shortShutter(l: String) = if (l.startsWith("1/")) l.removePrefix("1/") else l.removeSuffix("s").removeSuffix("\"") + "″"
            val v: View = when (expSel) {
                "ev" -> ValueControl.make(this, style, "Exposure", (-9..9).map { Look.evLabel(it / 3f).replace(" EV", "") }, evThirds + 9, { (it - 9) % 3 == 0 },
                    { Look.evLabel((it - 9) / 3f) }, store.haptics, onChange = { evThirds = it - 9; lookChanged(save = false); refreshPinnedValues() },
                    onDone = { prefs.edit().putInt("ev3", evThirds).apply(); refreshExpTiles() }, resetIndex = 9, compact = side)
                "shutter" -> ValueControl.make(this, style, "Shutter", listOf("A") + shutterValues.map { shortShutter(it.first) }, shutterIdx, { shutterMajor(it) },
                    { if (it == 0) "Auto" else shutterValues[it - 1].first }, store.haptics,
                    onChange = { shutterIdx = it; camera.setManual(cameraShutterNs(), manualIso()); refreshPinnedValues() }, onDone = { refreshExpTiles() }, compact = side)
                else -> ValueControl.make(this, style, "ISO", listOf("A") + isoValues.map { it.toString() }, isoIdx, { isoMajor(it) },
                    { if (it == 0) "Auto" else isoValues[it - 1].toString() }, store.haptics,
                    onChange = { isoIdx = it; camera.setManual(cameraShutterNs(), manualIso()); refreshPinnedValues() }, onDone = { refreshExpTiles() }, compact = side)
            }
            col.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(if (side) 2f else 8f) })
            if (expSel != "ev" && !side) col.addView(minShutterRow())
            return col
        }
        when (expSel) {
            "ev" -> col.addView(Ui.slider(this, "Exposure", -9, 9, evThirds, 0, fmt = { Look.evLabel(it / 3f) }, labelWidthDp = 0f,
                onDone = { prefs.edit().putInt("ev3", it).apply(); refreshOpenMenu(); refreshPinnedValues() }) { evThirds = it; lookChanged(save = false) })
            "shutter" -> col.addView(Ui.strip(this, (listOf("Auto") + shutterValues.map { it.first }).mapIndexed { i, n ->
                Ui.chip(this, n, i == shutterIdx) { shutterIdx = i; camera.setManual(cameraShutterNs(), manualIso()); refreshPinnedValues(); refreshOpenMenu() }
            }).also { keepStrip("exp.shutter", it, shutterIdx) })
            "iso" -> col.addView(Ui.strip(this, (listOf("Auto") + isoValues.map { it.toString() }).mapIndexed { i, n ->
                Ui.chip(this, n, i == isoIdx) { isoIdx = i; camera.setManual(cameraShutterNs(), manualIso()); refreshPinnedValues(); refreshOpenMenu() }
            }).also { keepStrip("exp.iso", it, isoIdx) })
        }
        if (expSel != "ev" && !side) col.addView(minShutterRow())
        return col
    }

    /** Min shutter chips (auto exposure): shown under Shutter and ISO. */
    /** 1.5.52 (Tom: it could be changed by mistake): the Min shutter chips stay hidden behind their own button. */
    private var minSsOpen = false

    private fun minShutterRow(): View {
        val col = Ui.vstack(this, 4f)
        val cur = store.minShutter
        val name = Store.MIN_SHUTTERS.firstOrNull { it.second == cur }?.first ?: "–"
        col.addView(Ui.chip(this, Tr.t("Min shutter (auto): {0}").replace("{0}", name) + if (minSsOpen) "  ▴" else "  ▾", minSsOpen, 32f) {
            minSsOpen = !minSsOpen; refreshOpenMenu()
        }.apply { textSize = 12f; contentDescription = "Min shutter for auto exposure: $name. Tap to " + if (minSsOpen) "hide" else "change" })
        if (minSsOpen) col.addView(Ui.strip(this, Store.MIN_SHUTTERS.map { (n, ns) -> Ui.chip(this, n, ns == cur, 32f) { setMinShutter(ns); refreshOpenMenu() } })
            .also { keepStrip("exp.minss", it, Store.MIN_SHUTTERS.indexOfFirst { it.second == cur }) })
        return col
    }

    /** 1.5.49: the slowest shutter speed auto exposure may use before raising the ISO. */
    private fun setMinShutter(ns: Long) {
        store.minShutter = ns
        if (::camera.isInitialized) camera.setMinShutter(ns)
        refreshPinnedValues(); refreshOverlay()
    }

    private fun scrollTo(strip: android.widget.HorizontalScrollView, index: Int) {
        strip.post {
            val row = strip.getChildAt(0) as? LinearLayout ?: return@post
            row.getChildAt(index)?.let { strip.scrollTo((it.left - strip.width / 2 + it.width / 2).coerceAtLeast(0), 0) }
        }
    }

    /** 1.5.89 (Tom): the WB menu shows one choice; tapping it opens the others (Auto and Custom first), each with its Kelvin. */
    private var wbListOpen = false
    private var wbNowLabel: TextView? = null
    /** Nominal colour temperature of each preset (Camera2 gives no number for them). */
    private fun presetKelvin(i: Int): Int? = when (AWB_MODES[i].first) { "Daylight" -> 5500; "Cloudy" -> 6500; "Shade" -> 7500; "Tungsten" -> 3200; "Fluorescent" -> 4000; else -> null }
    /** Kelvin text of option [i]: Custom its setting, presets their nominal value, Auto the one measured live. */
    private fun wbKelvinText(i: Int): String = when {
        i == CUSTOM_WB -> "$wbKelvin K" + (if (wbTint != 0) (if (wbTint > 0) " · M" else " · G") + kotlin.math.abs(wbTint) else "")
        i == 0 -> camera.takeIf { ::camera.isInitialized }?.liveCct?.takeIf { !it.isNaN() }?.let { "${(Math.round(it / 50f) * 50)} K" } ?: "— K"
        else -> presetKelvin(i)?.let { "$it K" } ?: ""
    }
    private var wbBindLabel: TextView? = null
    private fun wbBindText() = if (wbFromLook()) Tr.t("Set by the look: picking it again brings this back.")
        else Tr.t("The look sets") + " " + (if (lib.working.wb == CUSTOM_WB) "${lookKelvin()} K" else Tr.t(AWB_MODES[lib.working.wb.coerceIn(0, AWB_MODES.lastIndex)].first)) +
            Tr.t(": changed until you pick a look again.")
    private fun wbMenu(): View {
        val col = Ui.vstack(this, 4f)
        // The current choice, full width: name on the left, its Kelvin on the right, ▾ / ▴ for the list.
        fun optionRow(i: Int, current: Boolean): View = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), 0, dp(12f), 0)
            val on = i == awbIndex
            background = Ui.rounded(if (on) Ui.SEL_FILL else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else Ui.LINE, dp(1f))
            addView(TextView(this@MainActivity).apply { text = Tr.t(AWB_MODES[i].first); textSize = 16f; setTextColor(Ui.PAPER)
                if (on && wbFromLook()) { setCompoundDrawablesRelative(null, null, boundIcon(16f), null); compoundDrawablePadding = dp(6f) } },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val k = TextView(this@MainActivity).apply { text = wbKelvinText(i); textSize = 15f; typeface = Ui.mono; setTextColor(if (on) Ui.PAPER else Ui.SOFT) }
            addView(k)
            if (current) {
                wbNowLabel = k
                addView(TextView(this@MainActivity).apply { text = if (wbListOpen) "  ▴" else "  ▾"; textSize = 14f; setTextColor(Ui.SOFT) })
                contentDescription = "White balance: ${AWB_MODES[i].first}, ${wbKelvinText(i)}. Tap to " + if (wbListOpen) "close the list" else "choose another"
                setOnClickListener { wbListOpen = !wbListOpen; refreshOpenMenu() }
            } else {
                contentDescription = "${AWB_MODES[i].first}, ${wbKelvinText(i)}"
                setOnClickListener { wbListOpen = false; setAwb(i, user = true); refreshOpenMenu() }
            }
        }
        col.addView(optionRow(awbIndex, true), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46f)))
        wbBindLabel = null
        if (lib.working.wb >= 0) col.addView(Ui.label(this, wbBindText(), 11f, if (wbFromLook()) Ui.ACCENT else Ui.MUTED).apply {
            setCompoundDrawablesRelative(boundIcon(12f), null, null, null); compoundDrawablePadding = dp(6f); wbBindLabel = this })
        if (wbListOpen) {
            val list = Ui.vstack(this, 4f)
            for (i in WB_ORDER) if (i != awbIndex) list.addView(optionRow(i, false), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42f)))
            val maxH = dp(if (sideways()) 140f else 300f)
            col.addView(object : DragScrollView(this) {
                override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
            }.apply { addView(list) })
            return col
        }
        if (awbIndex == CUSTOM_WB) {
            // 1.5.92: a look that saves a Custom white balance shows its Kelvin and tint as ticks (and double-tap values).
            val lk = if (lib.working.wb == CUSTOM_WB) lookKelvin() / 100 else null
            val lt = if (lib.working.wb == CUSTOM_WB) lib.working.wbTint else null
            col.addView(Ui.slider(this, "Kelvin", 20, 120, wbKelvin / 100, lk ?: 55, fmt = { "${it * 100} K" }, labelWidthDp = 64f, valueWidthDp = 72f, mark = lk) { v -> setCustomWb(v * 100, wbTint) })
            col.addView(Ui.slider(this, "WB tint", -50, 50, wbTint, lt ?: 0, labelWidthDp = 64f, mark = lt) { v -> setCustomWb(wbKelvin, v) })
        }
        if (lib.working.phone) return col  // the filters are part of film looks
        col.addView(Ui.slider(this, "Filter warmth", -10, 10, lib.working.warmth, lib.active?.recipe?.warmth ?: 0, labelWidthDp = 64f,
            onDone = { store.saveLibrary(lib) }) { v -> lib.working = lib.working.copy(warmth = v); lookChanged(save = false) })
        col.addView(Ui.slider(this, "Filter tint", -10, 10, lib.working.tint, lib.active?.recipe?.tint ?: 0, labelWidthDp = 64f,
            onDone = { store.saveLibrary(lib) }) { v -> lib.working = lib.working.copy(tint = v); lookChanged(save = false) })
        return col
    }

    private fun recipeMenu(): View {
        val col = Ui.vstack(this)
        val r = lib.working
        if (r.phone) return col.apply { addView(Ui.label(this@MainActivity, "This look is the phone's own picture, so there is nothing to adjust.", 13f, Ui.SOFT)) }
        val saved = lib.active?.recipe ?: Recipe.NONE
        fun row(name: String, min: Int, max: Int, v: Int, d: Int, set: (Recipe, Int) -> Recipe) =
            col.addView(Ui.slider(this, name, min, max, v, d, labelWidthDp = 84f, onDone = { store.saveLibrary(lib) }) { x ->
                lib.working = set(lib.working, x); lookChanged(save = false)
            })
        row("Contrast", -5, 5, r.contrast, saved.contrast) { a, x -> a.copy(contrast = x) }
        row("Saturation", -5, 5, r.saturation, saved.saturation) { a, x -> a.copy(saturation = x) }
        row("Highlights", -5, 5, r.highlights, saved.highlights) { a, x -> a.copy(highlights = x) }
        row("Shadows", -5, 5, r.shadows, saved.shadows) { a, x -> a.copy(shadows = x) }
        row("Grain", 0, 100, r.grain, saved.grain) { a, x -> a.copy(grain = x) }
        row("Sharpening", 0, 100, r.sharpen, saved.sharpen) { a, x -> a.copy(sharpen = x) }
        col.addView(TextView(this).apply {
            text = "More in the Look editor  ›"; textSize = 13f; gravity = Gravity.CENTER; setTextColor(Ui.PAPER)
            background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat())
            setOnClickListener { startActivity(Intent(this@MainActivity, LabActivity::class.java).putExtra(LabActivity.EXTRA_EDIT, true)) }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40f)).apply { topMargin = dp(6f) })
        return ScrollView(this).apply { addView(col); layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220f)) }
    }

    private var baseListOpen = false
    private fun baseMenu(): View {
        val col = Ui.vstack(this, 8f)
        // 1.5.89 (Tom, as the WB menu): the film in use as one control; tap it for the list (with each film's speed).
        fun stockRow(b: Base, current: Boolean): View = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14f), 0, dp(12f), 0)
            val on = b.id == lib.working.base
            background = Ui.rounded(if (on) Ui.SEL_FILL else Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else Ui.LINE, dp(1f))
            addView(TextView(this@MainActivity).apply { text = b.name; textSize = 16f; setTextColor(Ui.PAPER); maxLines = 1 }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val iso = STOCKS.firstOrNull { it.id == b.id }?.iso
            if (iso != null) addView(TextView(this@MainActivity).apply { text = "ISO $iso"; textSize = 14f; typeface = Ui.mono; setTextColor(if (on) Ui.PAPER else Ui.SOFT) })
            if (current) {
                addView(TextView(this@MainActivity).apply { text = if (baseListOpen) "  ▴" else "  ▾"; textSize = 14f; setTextColor(Ui.SOFT) })
                contentDescription = "Film: ${b.name}. Tap to " + if (baseListOpen) "close the list" else "choose another"
                setOnClickListener { baseListOpen = !baseListOpen; refreshOpenMenu() }
            } else {
                contentDescription = b.name
                setOnClickListener { baseListOpen = false; lib.changeStock(b.id); lookChanged(); refreshOpenMenu() }
            }
        }
        val curBase = FILM_BASES.firstOrNull { it.id == lib.working.base }
        if (curBase != null) col.addView(stockRow(curBase, true), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46f)))
        if (baseListOpen || curBase == null) {
            // A scrolling list, capped so the menu stays compact (several films fit; scroll for the rest).
            val list = Ui.vstack(this, 4f)
            FILM_BASES.filter { it.id != curBase?.id }.forEach { list.addView(stockRow(it, false), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42f))) }
            val maxH = dp(if (sideways()) 140f else 260f)
            col.addView(object : DragScrollView(this) {
                override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
            }.apply { addView(list) })
            return col
        }
        if (!lib.working.phone) col.addView(Ui.slider(this, "Strength", 0, 100, lib.working.strength, lib.active?.recipe?.strength ?: 100, fmt = { "$it" }, labelWidthDp = 72f,
            onDone = { store.saveLibrary(lib) }) { v -> lib.working = lib.working.copy(strength = v); lookChanged(save = false) })
        return col
    }

    // ---------- Looks tray: folders, sideways grid (0.9.2) ----------

    /** Folder shown by the tabs (and by the row and list layouts). */
    private var looksFolderSel: String? = null
    /** Inline Layout panel (layout + looks per page) open at the top of the Looks tray. */
    private var looksPanel = false
    /** 1.5.31 (mockup F): the tray shows the top level (Recent + every folder) instead of one folder. */
    private var looksTop = false
    /** 1.5.31: search across every folder; null = not searching. */
    private var looksQuery: String? = null

    private fun stockColour(baseId: String) = Ui.stockColour(baseId)

    private fun headerAction(text: String, desc: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = text; textSize = 12f; gravity = Gravity.CENTER; setTextColor(Ui.PAPER); tag = "looksAction"
        background = Ui.rounded(Ui.CHIP, dp(18f).toFloat())
        setPadding(dp(12f), 0, dp(12f), 0); contentDescription = desc
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34f)).apply { marginEnd = dp(8f) }
    }

    /** Extra header buttons: New folder and Layout in the Looks tray, Edit in the quick menu. */
    private fun updateHeaderActions(menu: String?) {
        val header = findViewById<View>(R.id.trayClose).parent as LinearLayout
        for (i in header.childCount - 1 downTo 0) if (header.getChildAt(i).tag == "looksAction") header.removeViewAt(i)
        val at = header.indexOfChild(findViewById(R.id.trayClose))
        val qk = Controls.quickNum(menu)
        if (qk != null) {
            header.addView(headerAction("Edit", "Edit the quick menu") {
                startActivity(Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, "quick").putExtra(SettingsActivity.EXTRA_VIDEO, store.videoOn).putExtra(SettingsActivity.EXTRA_QN, qk))
            }, at)
            return
        }
        if (menu != "looks") return
        // 1.5.31 (Tom picked mockup F): Search and ··· (new folder, layout, library) instead of + Folder and Layout.
        header.addView(headerAction(if (looksQuery != null) "Done" else "Search", "Search all looks") {
            looksQuery = if (looksQuery == null) "" else null
            refreshOpenMenu()
        }.apply { if (looksQuery != null) background = Ui.rounded(Ui.SEL_FILL, dp(18f).toFloat(), Ui.ACCENT, dp(1f)) }, at)
        header.addView(headerAction("···", "Looks options") {}.apply { setOnClickListener { v -> looksOptions(v) } }, at + 1)
    }

    private fun looksOptions(anchor: View) {
        val layoutName = mapOf("strip" to "Film strip", "grid" to "Grid", "row" to "Row", "list" to "List")[store.looksLayout] ?: "Film strip"
        val pm = ThemedPopup(this, anchor)
        pm.menu.add(0, 1, 0, "New folder…")
        pm.menu.add(0, 2, 1, (if (looksPanel) "Hide layout" else "Layout: $layoutName") + "…")
        pm.menu.add(0, 3, 2, "Open the library in Settings")
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> newFolderDialog()
                2 -> { looksPanel = !looksPanel; refreshOpenMenu() }
                3 -> openLooks()
            }
            true
        }
        pm.show()
    }

    private fun newFolderDialog() {
            // When one of your folders is open it can go inside it (1.2.1).
            val par = if (looksTop) null else lib.folderById(looksFolderSel)?.takeIf { !it.builtIn }
            val input = android.widget.EditText(this).apply { setSingleLine(); hint = "Name" }
            fun create(parent: String?) {
                val n = input.text.toString().trim().takeIf { it.isNotEmpty() } ?: return
                val f = lib.addFolder(n, parent); store.saveLibrary(lib); looksFolderSel = f.id; looksTop = false; stripScroll.clear(); refreshOpenMenu()
            }
            TrAlert(this).setTitle("New folder")
                .setView(FrameLayout(this).apply { setPadding(dp(20f), dp(8f), dp(20f), 0); addView(input) })
                .setPositiveButton(if (par != null) "Top level" else "OK") { _, _ -> create(null) }
                .apply { if (par != null) setNeutralButton("Inside ${par.name}") { _, _ -> create(par.id) } }
                .setNegativeButton("Cancel", null).show()
    }

    private fun askName(title: String, initial: String, done: (String) -> Unit) {
        val input = android.widget.EditText(this).apply { setText(Tr.t(initial)); setSelection(text.length); setSingleLine(); hint = "Name" }
        TrAlert(this).setTitle(title)
            .setView(FrameLayout(this).apply { setPadding(dp(20f), dp(8f), dp(20f), 0); addView(input) })
            .setPositiveButton("OK") { _, _ -> input.text.toString().trim().takeIf { it.isNotEmpty() }?.let(done) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun paintTab(chip: TextView, on: Boolean) {
        chip.setTextColor(Ui.PAPER)
        chip.background = Ui.rounded(if (on) Ui.SEL_FILL else Ui.CHIP, dp(16f).toFloat(), if (on) Ui.ACCENT else 0, if (on) dp(1f) else 0)
    }

    private fun looksMenu(): View {
        val folders = lib.visibleFolders()
        // The open folder can be a subfolder (1.2.1); the tabs show the top-level folder it is in.
        val cur = lib.folderById(looksFolderSel)
        if (cur == null || !lib.shown(cur) || folders.none { it.id == lib.topOf(cur).id }) {
            looksFolderSel = folders[LooksPaging.initialFolder(folders.map { it.id }) { id ->
                val a = markedLook; a != null && lib.subtreeLooks(lib.folderById(id)!!).any { it.id == a }
            }].id
        }
        // 1.5.90 (Tom: "no subfolders", not no folders): unless subfolders are asked for, a folder is one set of looks
        // with everything from its subfolders, and the menu stays at the top-level folders.
        val subsOn = store.looksSubfolders
        if (!subsOn) lib.folderById(looksFolderSel)?.let { looksFolderSel = lib.topOf(it).id }
        val sel = lib.folderById(looksFolderSel)!!
        val top = lib.topOf(sel)
        val layout = store.looksLayout
        val col = Ui.vstack(this, 6f)
        if (looksPanel) {
            col.addView(Ui.looksLayoutPanel(this, store) {
                stripScroll.keys.removeAll { it.startsWith("looks.") }
                refreshOpenMenu()
            }.apply { background = Ui.rounded(Ui.CARD, dp(Ui.R_CONTROL).toFloat()); setPadding(dp(10f), dp(8f), dp(10f), dp(8f)) })
        }
        fun open(id: String?) {
            looksTop = id == null; if (id != null) looksFolderSel = id
            stripScroll.keys.removeAll { it == "looks.row" || it == "looks.list" || it == "looks.grid" }; refreshOpenMenu()
        }
        // 1.5.31 (Tom picked mockup F; the folder tabs ran off the side and deep subfolders were hard to reach):
        // a tappable path, the top level as Recent + a grid of folders, subfolders as wrapping chips, and search.
        if (looksQuery != null) { col.addView(looksSearchView()); return col }
        // 1.5.103 (Tom picked mockup C): the film strip, every look sorted by film type, no folders.
        if (layout == "strip") { looksStrip(col); return col }
        // 1.5.87 (Tom): no folders here by default: every look in one set, Quick first, then each folder's looks in the
        // library's order, then the film stocks; folders hidden from this menu stay out. Settings › Looks menu › Folders.
        // 1.5.90 (Tom: "where are the recent ones?"): Recent on top inside folders too, not only at the top level.
        if (!looksTop) recentLooks(col)
        col.addView(looksPath(if (looksTop) null else sel) { open(it) })
        if (looksTop) { looksTopLevel(col, folders) { open(it) }; return col }
        val allIn = lib.subtreeLooksWithOwner(sel, onlyShown = true)
        val entries: List<Pair<LookEntry, LookFolder>> = if (subsOn) {
            val kids = lib.children(sel.id).filter { lib.shown(it) }
            if (kids.isNotEmpty()) col.addView(wrapRow(kids.map { f -> folderChip(f) { open(f.id) } }))
            // A folder shows its own looks (1.5.31: its subfolders are the chips above); one with none of its own shows everything inside it.
            allIn.filter { it.second.id == sel.id }.ifEmpty { allIn }
        } else allIn.distinctBy { it.first.id }
        val noLook = sel.id == LookFolder.QUICK
        val empty = "Empty folder. Hold a look and drag it onto a folder tab to file it there."

        when (layout) {
            "row" -> {
                val cards = ArrayList<View>()
                if (noLook) cards += lookCard(null, "No look", Recipe.NONE, sel.id, big = true)
                entries.forEach { (e, o) -> cards += lookCard(e.id, e.name, e.recipe, o.id, big = true) }
                if (cards.isEmpty()) cards += Ui.label(this, empty, 12f, Ui.MUTED)
                col.addView(keepStrip("looks.row", Ui.strip(this, cards), cards.indexOfFirst { it.tag == "sel" }.coerceAtLeast(0)))
            }
            "list" -> {
                val list = Ui.vstack(this, 6f)
                if (noLook) list.addView(listRow(null, "No look", "Neutral base", Recipe.NONE, sel.id))
                entries.forEach { (e, o) -> list.addView(listRow(e.id, e.name, baseById(e.recipe.base).name + if (o.id != sel.id) " · ${o.name}" else "", e.recipe, o.id)) }
                if (list.childCount == 0) list.addView(Ui.label(this, empty, 12f, Ui.MUTED))
                val listH = dp(store.looksListRows * LIST_ROW_DP - 6f)
                val sv = object : DragScrollView(this) {
                    override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(listH, View.MeasureSpec.AT_MOST))
                }.apply { addView(list) }
                sv.setOnScrollChangeListener { _, _, y, _, _ -> stripScroll["looks.list"] = y }
                if (tourLook != null) sv.post { list.findViewWithTag<View>("sel")?.let { sv.scrollTo(0, it.top) } }
                else stripScroll["looks.list"]?.let { y -> sv.post { sv.scrollTo(0, y) } }
                col.addView(sv)
            }
            else -> {
                // One folder per page: the tabs switch folders, the grid scrolls sideways within it and stops at its end.
                val items = ArrayList<View>()
                if (noLook) items += lookCard(null, "No look", Recipe.NONE, sel.id)
                entries.forEach { (e, o) -> items += lookCard(e.id, e.name, e.recipe, o.id) }
                if (items.isEmpty()) {
                    col.addView(Ui.label(this, empty, 12f, Ui.MUTED).apply { setPadding(0, dp(12f), 0, dp(12f)) })
                } else {
                    val rows = store.looksGridRows
                    val cols = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    for (c in 0 until LooksPaging.columns(items.size, rows)) {
                        cols.addView(LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            LooksPaging.column(items.size, rows, c).forEach { addView(items[it]) }
                        })
                    }
                    val grid = DragHScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(cols) }
                    col.addView(keepStrip("looks.grid", grid, items.indexOfFirst { it.tag == "sel" }.coerceAtLeast(0) / rows))
                }
            }
        }
        return col
    }

    /** Views that wrap onto as many rows as they need (never a sideways strip). */
    private fun wrapRow(views: List<View>): View {
        val avail = trayWidth() - dp(40f)
        val col = Ui.vstack(this, 6f)
        var row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        var used = 0
        for (v in views) {
            v.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            val w = v.measuredWidth + dp(6f)
            if (used > 0 && used + w > avail) { col.addView(row); row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }; used = 0 }
            row.addView(v); used += w
        }
        if (row.childCount > 0) col.addView(row)
        return col
    }

    private fun folderIcon(tint: Int) = getDrawable(R.drawable.ic_folder)?.mutate()?.apply { setBounds(0, 0, dp(15f), dp(15f)); setTint(tint) }

    /** A subfolder to step into: its name and how many looks it holds. Looks dragged onto it are filed there. */
    private fun folderChip(f: LookFolder, onClick: () -> Unit): TextView =
        Ui.chip(this, "${f.name}  ${lib.subtreeLooks(f).size}", false, 32f, onClick).apply {
            textSize = 12.5f; setCompoundDrawablesRelative(folderIcon(Ui.SOFT), null, null, null); compoundDrawablePadding = dp(6f)
            contentDescription = "${f.name}, ${lib.subtreeLooks(f).size} looks"
            trayFolderDrop(this, f, false)
        }

    /** All › Folder › Subfolder: every level opens on a tap and takes dropped looks; the last one is where you are. */
    private fun looksPath(sel: LookFolder?, open: (String?) -> Unit): View {
        val parts = ArrayList<View>()
        if (sel != null) parts += TextView(this).apply {
            text = "‹"; textSize = 20f; gravity = Gravity.CENTER; setTextColor(Ui.PAPER)
            background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f)); contentDescription = "Up a level"
            setOnClickListener { open(sel.parent) }
            layoutParams = LinearLayout.LayoutParams(dp(36f), dp(32f)).apply { marginEnd = dp(6f) }
        }
        val chain = if (sel == null) emptyList() else lib.ancestry(sel)
        parts += Ui.chip(this, "All", sel == null, 32f) { open(null) }.apply { textSize = 12.5f }
        chain.forEachIndexed { i, f ->
            parts += TextView(this).apply { text = "›"; textSize = 14f; setTextColor(Ui.MUTED); setPadding(0, 0, dp(6f), 0) }
            val last = i == chain.lastIndex
            parts += Ui.chip(this, f.name, last, 32f) { open(f.id) }.apply { textSize = 12.5f; trayFolderDrop(this, f, last) }
        }
        return wrapRow(parts)
    }

    /** The top level: the looks used last, then every folder as a tile with what it holds. */
    /** The looks used last, one row (top level and every folder). */
    /** 1.5.90: the setting on this Q tile is the active look's own value (WB, bleach bypass, bloom, mist). */
    private fun boundToLook(id: String): Boolean = when (id) {
        "wb" -> wbFromLook()
        "bleach" -> GlobalLook.bleach() < 0 && lib.working.bleach > 0
        "c_bloom", "c_mist" -> store.filterFromLook(Creative.tileMode(id)!!)
        else -> false
    }
    private fun boundIcon(sizeDp: Float) = getDrawable(R.drawable.ic_bound)?.mutate()?.apply { setBounds(0, 0, dp(sizeDp), dp(sizeDp)); setTint(Ui.ACCENT) }

    private fun recentLooks(col: LinearLayout) {
        val recent = lib.lastUsed.entries.sortedByDescending { it.value }.mapNotNull { lib.byId(it.key) }.take(store.looksGridCols.coerceIn(3, 5))
        if (recent.isEmpty()) return
        col.addView(Ui.caps(this, "Recent"))
        col.addView(LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; recent.forEach { e -> addView(lookCard(e.id, e.name, e.recipe, LookFolder.MINE)) } })
    }

    private fun looksTopLevel(col: LinearLayout, folders: List<LookFolder>, open: (String?) -> Unit) {
        recentLooks(col)
        col.addView(Ui.caps(this, "Folders"))
        folders.chunked(2).forEach { pair ->
            col.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                pair.forEachIndexed { i, f ->
                    val n = lib.subtreeLooks(f).size
                    val subs = lib.children(f.id).count { lib.shown(it) }
                    val meta = "$n looks" + if (subs > 0 && store.looksSubfolders) " · $subs folders" else ""
                    val sp = android.text.SpannableStringBuilder(f.name + "\n" + meta).apply {
                        setSpan(android.text.style.RelativeSizeSpan(0.82f), f.name.length + 1, length, 0)
                        setSpan(android.text.style.ForegroundColorSpan(Ui.MUTED), f.name.length + 1, length, 0)
                    }
                    addView(TextView(this@MainActivity).apply {
                        text = sp; textSize = 14f; setTextColor(Ui.PAPER); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
                        gravity = Gravity.CENTER_VERTICAL; setPadding(dp(10f), dp(6f), dp(8f), dp(6f))
                        background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f))
                        setCompoundDrawablesRelative(folderIcon(if (f.builtIn) Ui.ACCENT else Ui.SOFT), null, null, null); compoundDrawablePadding = dp(8f)
                        contentDescription = "${f.name}, $meta"
                        setOnClickListener { open(f.id) }
                        trayFolderDrop(this, f, false)
                    }, LinearLayout.LayoutParams(0, dp(52f), 1f).apply { if (i == 0) marginEnd = dp(6f) })
                }
                if (pair.size == 1) addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(6f) })
            })
        }
    }

    /** Finds a look in any folder by part of its name; each result says where it lives. */
    private fun looksSearchView(): View {
        val box = Ui.vstack(this, 6f)
        val input = android.widget.EditText(this).apply {
            setSingleLine(); hint = Tr.t("Look name"); setText(looksQuery); textSize = 15f
            setTextColor(Ui.PAPER); setHintTextColor(Ui.MUTED)
            background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f)); setPadding(dp(12f), 0, dp(12f), 0)
        }
        box.addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44f)))
        val results = Ui.vstack(this, 6f)
        fun fill(q: String) {
            results.removeAllViews()
            if (q.isBlank()) { results.addView(Ui.label(this, "Type part of a name: finds looks in every folder and subfolder.", 12f, Ui.MUTED)); return }
            val seen = HashSet<String>()
            for ((f, _) in lib.tree()) {
                if (!lib.shown(f)) continue
                for (e in lib.folderLooks(f)) if (results.childCount < 40 && e.name.contains(q.trim(), ignoreCase = true) && seen.add(e.id))
                    results.addView(listRow(e.id, e.name, lib.path(f), e.recipe, f.id))
            }
            if (results.childCount == 0) results.addView(Ui.label(this, Tr.t("No look called") + " “${q.trim()}”.", 12f, Ui.MUTED))
        }
        val listH = dp(store.looksListRows * LIST_ROW_DP - 6f)
        val sv = object : DragScrollView(this) {
            override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(listH, View.MeasureSpec.AT_MOST))
        }.apply { addView(results) }
        box.addView(sv)
        fill(looksQuery.orEmpty())
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { looksQuery = s?.toString().orEmpty(); fill(looksQuery.orEmpty()) }
        })
        if (looksQuery.isNullOrEmpty()) input.post {
            input.requestFocus()
            (getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)?.showSoftInput(input, 0)
        }
        return box
    }

    // ---------- dragging looks in the tray (1.2.1) ----------

    /** The look being dragged (id, folder it came from), and whether it has been over anything but itself. */
    private var trayDrag: Pair<String, String>? = null
    private var trayDragWandered = false

    /** Hold a look: it lifts and follows the finger. Let go where it started and its menu opens instead. */
    private fun startLookDrag(v: View, id: String, owner: String) {
        if (store.haptics) v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        trayDrag = id to owner; trayDragWandered = false
        val ok = v.startDragAndDrop(android.content.ClipData.newPlainText("look", id), View.DragShadowBuilder(v), "tlook:$id|$owner", 0)
        if (ok) v.alpha = 0.35f else { trayDrag = null; lookCardMenu(v, id, owner) }
    }

    private fun trayPayload(e: android.view.DragEvent): Pair<String, String>? {
        val p = e.localState as? String ?: return null
        if (!p.startsWith("tlook:")) return null
        val body = p.removePrefix("tlook:")
        return body.substringBefore('|') to body.substringAfter('|')
    }

    /** Once per drag, after it ends: put the tray back (alpha, highlights) with any change in it. */
    private fun trayDragEnded() {
        if (trayDrag == null) return
        trayDrag = null
        glView.post { refreshOpenMenu() }
    }

    /** A look card takes another look: from the same folder it moves to this spot; from another folder it is filed here first. */
    private fun trayLookDrop(v: View, id: String?, owner: String) {
        val ring = Ui.rounded(0, dp(Ui.R_CONTROL).toFloat(), Ui.ACCENT, dp(2f))
        v.setOnDragListener { view, e ->
            val (dragged, from) = trayPayload(e) ?: return@setOnDragListener false
            val self = dragged == id && from == owner
            when (e.action) {
                android.view.DragEvent.ACTION_DRAG_STARTED -> true
                android.view.DragEvent.ACTION_DRAG_ENTERED -> { if (!self) { trayDragWandered = true; if (id != null) view.foreground = ring }; true }
                android.view.DragEvent.ACTION_DRAG_EXITED -> { view.foreground = null; true }
                android.view.DragEvent.ACTION_DROP -> {
                    view.foreground = null
                    when {
                        self -> { if (!trayDragWandered) view.post { lookCardMenu(view, dragged, owner) }; true }
                        id == null -> false
                        else -> {
                            val before = lib.folderById(owner)?.sort
                            if (lib.dropOnLook(listOf(dragged), from, owner, id)) {
                                store.saveLibrary(lib)
                                if (before != LookFolder.SORT_MANUAL) flash("${lib.folderById(owner)?.name}: sorted by hand now")
                                else if (from != owner) flash("Filed in ${lib.folderById(owner)?.name}")
                            }
                            true
                        }
                    }
                }
                android.view.DragEvent.ACTION_DRAG_ENDED -> { view.foreground = null; view.alpha = 1f; trayDragEnded(); true }
                else -> true
            }
        }
    }

    /** A folder tab (or subfolder chip) takes a look: between your folders it moves, otherwise it is added. */
    private fun trayFolderDrop(chip: TextView, f: LookFolder, on: Boolean) {
        val takes = f.id != LookFolder.MINE && f.id != LookFolder.FILM
        chip.setOnDragListener { view, e ->
            val (dragged, from) = trayPayload(e) ?: return@setOnDragListener false
            when (e.action) {
                android.view.DragEvent.ACTION_DRAG_STARTED -> true
                android.view.DragEvent.ACTION_DRAG_ENTERED -> {
                    trayDragWandered = true
                    if (takes && from != f.id) { chip.setTextColor(Ui.PAPER); chip.background = Ui.rounded(Ui.C3, dp(16f).toFloat(), Ui.ACCENT, dp(2f)) }
                    true
                }
                android.view.DragEvent.ACTION_DRAG_EXITED -> { paintTab(chip, on); true }
                android.view.DragEvent.ACTION_DROP -> {
                    paintTab(chip, on)
                    if (!takes) { flash("${f.name} fills itself"); return@setOnDragListener false }
                    val name = lib.byId(dragged)?.name ?: "Look"
                    when (lib.dropLooks(listOf(dragged), from, f.id)) {
                        DropResult.MOVED -> flash("Moved “$name” to ${f.name}")
                        DropResult.ADDED -> flash(if (f.id == LookFolder.QUICK) "“$name” is a quick look now" else "Added “$name” to ${f.name}")
                        DropResult.NOTHING -> if (from != f.id) flash("Already in ${f.name}")
                        DropResult.REFUSED -> {}
                    }
                    store.saveLibrary(lib)
                    true
                }
                android.view.DragEvent.ACTION_DRAG_ENDED -> { paintTab(chip, on); view.alpha = 1f; trayDragEnded(); true }
                else -> true
            }
        }
    }

    private fun lookCard(id: String?, name: String, recipe: Recipe, folderId: String, big: Boolean = false): View {
        val on = markedLook == id
        // Card width: the tray's width shared by the number of looks that should fit across.
        val gap = dp(6f)
        val cols = store.looksGridCols
        val cardW = LooksPaging.cardWidth(trayWidth() - dp(32f), gap, cols)
        val sw = if (big) minOf(cardW - dp(6f), dp(96f)) else (cardW * 0.62f).toInt().coerceIn(dp(36f), dp(64f))
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = gap; bottomMargin = dp(if (big) 0f else 4f) }
            contentDescription = name
            if (on) tag = "sel"
            setOnClickListener {
                lib.activate(id); lookChanged(); refreshOpenMenu()
            }
            if (id != null) setOnLongClickListener { startLookDrag(it, id, folderId); true }
        }
        trayLookDrop(box, id, folderId)
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = Ui.rounded(stockColour(recipe.base), dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else Ui.CARD, dp(2f))
            clipToOutline = true
            setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
        }
        box.addView(img, LinearLayout.LayoutParams(sw, sw))
        box.addView(TextView(this).apply {
            // Two lines everywhere (1.2.6), so long film names aren't cut after a word; every card keeps the same height.
            text = name; textSize = if (big) 11f else 10.5f; gravity = Gravity.CENTER or Gravity.TOP
            minLines = 2; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setLineSpacing(0f, 0.95f)
            setTextColor(if (on) Ui.ACCENT else Ui.PAPER)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3f) })
        lookTileImage(id, name, recipe, img)
        return box
    }

    private fun listRow(id: String?, name: String, stock: String, recipe: Recipe, folderId: String): View {
        val on = markedLook == id
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = Ui.rounded(Ui.CARD, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else Ui.CARD, dp(2f))
            setPadding(dp(8f), dp(6f), dp(10f), dp(6f))
            contentDescription = name
            if (on) tag = "sel"
            setOnClickListener { lib.activate(id); lookChanged(); refreshOpenMenu() }
            if (id != null) setOnLongClickListener { startLookDrag(it, id, folderId); true }
        }
        trayLookDrop(row, id, folderId)
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = Ui.rounded(stockColour(recipe.base), dp(Ui.R_CONTROL).toFloat()); clipToOutline = true
        }
        row.addView(img, LinearLayout.LayoutParams(dp(36f), dp(36f)))
        val t = Ui.vstack(this)
        t.addView(TextView(this).apply { text = name; textSize = 14f; setTextColor(if (on) Ui.ACCENT else Ui.PAPER); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
        t.addView(Ui.label(this, stock, 11f, Ui.MUTED))
        row.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10f) })
        lookTileImage(id, name, recipe, img)
        return row
    }

    /** Long-press menu of a look in the tray. */
    private fun lookCardMenu(anchor: View, id: String, folderId: String) {
        val f = lib.folderById(folderId) ?: return
        val pm = ThemedPopup(this, anchor)
        pm.menu.add(0, 1, 0, "Add to folder…")
        if (lib.removeFromFolderAllowed(f)) pm.menu.add(0, 2, 1, "Remove from ${f.name}")
        // Reordering is by dragging now (1.2.1); these stay for TalkBack.
        if (f.sort == LookFolder.SORT_MANUAL) {
            val ids = lib.manualIds(f)
            val i = ids.indexOf(id)
            if (i > 0) pm.menu.add(0, 3, 2, "Move earlier")
            if (i >= 0 && i < ids.lastIndex) pm.menu.add(0, 4, 3, "Move later")
        }
        pm.menu.add(0, 5, 4, "Edit in Look editor")
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> addToFolderDialog(id)
                2 -> { lib.removeFromFolder(folderId, id); store.saveLibrary(lib); refreshOpenMenu() }
                3 -> { lib.moveInFolder(folderId, id, -1); store.saveLibrary(lib); refreshOpenMenu() }
                4 -> { lib.moveInFolder(folderId, id, 1); store.saveLibrary(lib); refreshOpenMenu() }
                5 -> { lib.activate(id); store.saveLibrary(lib); startActivity(Intent(this, LabActivity::class.java).putExtra(LabActivity.EXTRA_EDIT, true)) }
            }
            true
        }
        pm.show()
    }

    /** Checklist of the folders a look can be put in (Quick and your own; All mine and Film stocks are automatic). */
    private fun addToFolderDialog(lookId: String) {
        val tree = lib.tree().filter { (f, _) -> f.id == LookFolder.QUICK || !f.builtIn }
        val targets = tree.map { it.first }
        val before = BooleanArray(targets.size) { lib.inFolder(targets[it], lookId) }
        val now = before.copyOf()
        TrAlert(this).setTitle("Add to folder")
            .setMultiChoiceItems(tree.map { (f, d) -> "\u2003".repeat(d) + f.name }.toTypedArray(), now) { _, i, c -> now[i] = c }
            .setPositiveButton("OK") { _, _ ->
                targets.forEachIndexed { i, f ->
                    if (now[i] && !before[i]) lib.addToFolder(f.id, lookId)
                    if (!now[i] && before[i]) lib.removeFromFolder(f.id, lookId)
                }
                store.saveLibrary(lib); refreshOpenMenu()
            }
            .setNeutralButton("New folder…") { _, _ ->
                askName("New folder", "") { n -> lib.addFolderWith(n, listOf(lookId)); store.saveLibrary(lib); refreshOpenMenu() }
            }
            .setNegativeButton("Cancel", null).show()
    }

    /** Render the newest Lab sample through [recipe], small, for the looks menu. */
    /** 1.5.103 (Tom): a tile shows the look on the preview photo, or a drawn film canister (Settings › Looks & Lab › Look tiles). */
    private fun lookTileImage(id: String?, name: String, recipe: Recipe, into: ImageView) {
        if (id != null && store.lookTiles == "canister") {
            into.scaleType = ImageView.ScaleType.FIT_XY
            into.setImageDrawable(Canister.drawable(LookEntry(id, name, recipe)))
        } else loadLookThumb(recipe, into)
    }

    // ---------- film strip (1.5.103, Tom picked mockup C) ----------

    /** Every look: yours and the built-in film stocks. */
    private fun allLooks(): List<LookEntry> = StripViews.allLooks(lib)
    /** 1.5.108 (Tom): the views the up / down swipe walks, as set in Settings › Swipe views or the deck (photo and video apart). */
    private fun stripViews(): List<String> = store.viewItems(lib).filter { it.on }.map { it.id }.ifEmpty { listOf(LookTypes.VIEW_TYPES) }
    private fun stripViewName(v: String): String = StripViews.name(v, lib, store.smartViews)
    /** The stored view, or the first one on when it is gone or switched off. */
    private fun currentStripView(): String = if (tourLook != null) LookTypes.VIEW_TYPES else stripViews().let { vs -> store.stripView.takeIf { it in vs } ?: vs.first() }

    /** The looks the strip shows for a view (StripViews.looks), with its type, light and colour. */
    private fun stripLooks(set: String = store.stripSet, light: String = store.stripLight, view: String = currentStripView(), chroma: String = store.stripChroma): List<LookEntry> =
        StripViews.looks(lib, store.smartViews, view, set, light, chroma, store.viewOrdering)

    /** Opens a set, light filter or view and puts on its look used last, or its first, unless the current look is already in it. */
    private fun openStrip(set: String, light: String, view: String = currentStripView()) {
        store.stripSet = set; store.stripLight = light; store.stripView = view
        val ls = stripLooks(set, light, view)
        if (ls.isNotEmpty() && ls.none { it.id == lib.activeId }) {
            val pick = ls.maxByOrNull { lib.lastUsed[it.id] ?: 0L }!!.takeIf { lib.lastUsed[it.id] != null } ?: ls.firstOrNull { !it.recipe.phone } ?: ls.first()
            lib.activate(pick.id); lookChanged()
        }
        refreshOpenMenu()
    }

    /** Next / previous film type (actions); in the other views it walks the views. */
    private fun stepStripSet(delta: Int) {
        if (currentStripView() != LookTypes.VIEW_TYPES) { stepStripView(delta); return }
        val rail = LookTypes.TYPES
        var i = rail.indexOf(store.stripSet).coerceAtLeast(0)
        repeat(rail.size) {
            i = (i + delta + rail.size) % rail.size
            if (stripLooks(rail[i], view = LookTypes.VIEW_TYPES).isNotEmpty()) { openStrip(rail[i], store.stripLight); flash(LookTypes.longName(rail[i])); return }
        }
    }

    /** 1.5.106 (Tom): swipe up / down on the strip = next / previous view (film types, base stocks, favourites, recent). */
    private fun stepStripView(delta: Int) {
        val vs = stripViews()
        val v = vs[((vs.indexOf(currentStripView()).coerceAtLeast(0) + delta) % vs.size + vs.size) % vs.size]
        openStrip(store.stripSet, store.stripLight, v)
        flash(stripViewName(v) + if (stripLooks(view = v).isEmpty()) " · " + Tr.t(if (v == LookTypes.VIEW_FAV) "hold a look to add it" else "empty") else "")
    }

    /** Hold a look in the strip: in or out of Favourites (the Quick folder). */
    private fun toggleFavourite(e: LookEntry) {
        val q = lib.folderById(LookFolder.QUICK) ?: return
        val inFav = lib.inFolder(q, e.id)
        if (store.haptics) window.decorView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        if (inFav) {
            // 1.5.151 (Tom: "I'd rather it asked, at least for removing"): taking a look out of Favourites asks first.
            TrAlert(this).setTitle("Remove from Favourites?")
                .setMessage(e.name)
                .setPositiveButton("Remove") { _, _ ->
                    lib.removeFromFolder(LookFolder.QUICK, e.id); store.saveLibrary(lib)
                    flash(e.name + " · " + Tr.t("removed from Favourites"))
                    if (currentStripView() == LookTypes.VIEW_FAV) refreshOpenMenu()
                }
                .setNegativeButton("Cancel", null).show()
            return
        }
        lib.addToFolder(LookFolder.QUICK, e.id)
        store.saveLibrary(lib)
        favConfirm(e, added = true)
        if (currentStripView() == LookTypes.VIEW_FAV) refreshOpenMenu()
    }

    private var favBar: LinearLayout? = null

    /**
     * 1.5.151 (Tom: "add a confirmation when adding/removing from favourites in shooting mode"): a bar just above the
     * looks menu, "★ Portra 400 added to Favourites" with Undo, for 4 s. Undo puts it back as it was.
     */
    private fun favConfirm(e: LookEntry, added: Boolean) {
        val host = tray.parent as? FrameLayout ?: return
        favBar?.let { it.animate().cancel(); host.removeView(it) }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), 0, dp(4f), 0); elevation = dp(6f).toFloat()
            background = Ui.rounded(Ui.CARD, dp(Ui.R_CONTROL).toFloat(), Ui.ACCENT, dp(1f))
            isClickable = true
        }
        bar.addView(TextView(this).apply {
            text = (if (added) "★ " else "☆ ") + e.name + " · " + Tr.t(if (added) "added to Favourites" else "removed from Favourites")
            textSize = 13.5f; setTextColor(Ui.PAPER); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(TextView(this).apply {
            text = Tr.t("Undo"); textSize = 13.5f; typeface = android.graphics.Typeface.DEFAULT_BOLD; setTextColor(Ui.ACCENT)
            gravity = Gravity.CENTER; setPadding(dp(14f), 0, dp(14f), 0); contentDescription = Tr.t("Undo")
            setOnClickListener {
                if (added) lib.removeFromFolder(LookFolder.QUICK, e.id) else lib.addToFolder(LookFolder.QUICK, e.id)
                store.saveLibrary(lib)
                host.removeView(bar); if (favBar === bar) favBar = null
                if (currentStripView() == LookTypes.VIEW_FAV && openMenu == "looks") refreshOpenMenu()
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44f)))
        val above = if (tray.visibility == View.VISIBLE) tray.height else 0
        host.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
            leftMargin = dp(14f); rightMargin = dp(14f); bottomMargin = above + dp(8f)
        })
        bar.minimumHeight = dp(48f)
        favBar = bar
        bar.alpha = 0f; bar.animate().alpha(1f).setDuration(150).start()
        bar.postDelayed({
            if (favBar === bar) bar.animate().alpha(0f).setDuration(300).withEndAction { host.removeView(bar); if (favBar === bar) favBar = null }.start()
        }, 4000)
    }

    /** In the film-types view the tray shows the type of the look in use when it opens. */
    private fun syncStripSet() {
        if (tourLook != null || currentStripView() != LookTypes.VIEW_TYPES) return
        val a = lib.active ?: return
        if (stripLooks().any { it.id == a.id }) return
        val k = LookTypes.kind(a)
        // 1.5.132: keep the cell (All stays All) when it holds the look; otherwise the look's own subtype.
        val home = if (LookTypes.matches(k, store.stripSet, LookTypes.ANY)) store.stripSet else LookTypes.subSet(k)?.takeIf { it in LookTypes.TYPES } ?: return
        store.stripSet = home
        if (!LookTypes.matches(k, home, store.stripLight)) store.stripLight = LookTypes.ANY
        if (!LookTypes.chromaOk(k, store.stripChroma)) store.stripChroma = LookTypes.ANY
    }

    /** 1.5.108: the views deck is open in the tray, and in edit mode. */
    private var stripDeck = false
    private var stripDeckEdit = false

    /** 1.5.108 (Tom, mockup E): every view as a card with a few of its canisters. Tap to open it; Edit to drag, hide and add. */
    private fun stripDeckView(col: LinearLayout) {
        val smarts = store.smartViews
        var items = store.viewItems(lib)
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@MainActivity).apply { text = Tr.t(if (stripDeckEdit) "Edit views" else "Views"); textSize = 15f; typeface = android.graphics.Typeface.DEFAULT_BOLD; setTextColor(Ui.PAPER) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(Ui.chip(this@MainActivity, Tr.t(if (stripDeckEdit) "Done" else "Edit"), stripDeckEdit, 32f) { stripDeckEdit = !stripDeckEdit; refreshOpenMenu() }.apply { textSize = 12.5f })
            addView(Ui.chip(this@MainActivity, "‹ " + Tr.t("Strip"), false, 32f) { stripDeck = false; stripDeckEdit = false; refreshOpenMenu() }.apply { textSize = 12.5f; contentDescription = Tr.t("Back to the strip") })
        })
        fun save() = store.setViewItems(items)
        fun card(id: String, handle: View?, onHide: (() -> Unit)?): View {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(56f)
                val cur = id == currentStripView()
                background = Ui.rounded(if (cur) Ui.SEL_FILL else Ui.CHIP, dp(12f).toFloat(), if (cur) Ui.ACCENT else Ui.LINE, dp(1f))
                setPadding(dp(if (handle != null) 0f else 10f), dp(4f), dp(8f), dp(4f))
                contentDescription = stripViewName(id)
                if (!stripDeckEdit) setOnClickListener { stripDeck = false; openStrip(store.stripSet, store.stripLight, id) }
                else StripViews.smartOf(id, smarts)?.let { sv -> setOnClickListener { SmartViewEditor.show(this@MainActivity, store, lib, sv) { refreshOpenMenu() } } }
            }
            handle?.let { row.addView(it, LinearLayout.LayoutParams(dp(36f), dp(48f))) }
            row.addView(View(this).apply { background = Ui.rounded(StripViews.colour(id, store.smartViews), dp(2f).toFloat()) }, LinearLayout.LayoutParams(dp(4f), dp(34f)).apply { marginEnd = dp(10f) })
            row.addView(Ui.vstack(this).apply {
                addView(TextView(this@MainActivity).apply { text = stripViewName(id); textSize = 14f; setTextColor(Ui.PAPER); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                addView(Ui.label(this@MainActivity, StripViews.countLabel(id, lib, smarts) + if (stripDeckEdit) " · " + ViewOrder.label(store, id) else "", 11f, Ui.SOFT))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val sample = if (id == LookTypes.VIEW_TYPES) LookTypes.TYPES.take(4).mapNotNull { stripLooks(it, LookTypes.ANY, id, LookTypes.ANY).firstOrNull() }
                else StripViews.looks(lib, smarts, id, LookTypes.COLOUR, LookTypes.ANY, LookTypes.ANY, store.viewOrdering).take(4)
            sample.forEach { e -> row.addView(ImageView(this).apply { setImageDrawable(Canister.drawable(e)); scaleType = ImageView.ScaleType.FIT_XY },
                LinearLayout.LayoutParams(dp(22f), dp(30f)).apply { marginStart = dp(2f) }) }
            // 1.5.120 (Tom): ⇅ = the view's order (standard or dragged by hand).
            if (stripDeckEdit) row.addView(ViewOrder.button(this, store, lib, id) { refreshOpenMenu() }, LinearLayout.LayoutParams(dp(34f), dp(34f)).apply { marginStart = dp(8f) })
            onHide?.let { h -> row.addView(TextView(this).apply {
                text = "×"; textSize = 18f; gravity = Gravity.CENTER; setTextColor(Ui.PAPER); contentDescription = Tr.t("Hide") + " " + stripViewName(id)
                background = Ui.rounded(Ui.C3, dp(17f).toFloat()); setOnClickListener { h() }
            }, LinearLayout.LayoutParams(dp(34f), dp(34f)).apply { marginStart = dp(8f) }) }
            return row
        }
        val listH = dp(store.looksListRows * LIST_ROW_DP + 40f)
        val body: View
        if (!stripDeckEdit) {
            val list = Ui.vstack(this, 6f)
            items.filter { it.on }.forEach { list.addView(card(it.id, null, null)) }
            body = list
        } else {
            // Drag ≡ to reorder; × hides (at least one view stays); hidden views wait below with + New view.
            val shownIds = items.filter { it.on }.map { it.id }.toMutableList()
            val list = ReorderList(this, dp(6f), { from, to -> shownIds.add(to, shownIds.removeAt(from)) }) {
                items = shownIds.map { StripViews.Item(it, true) } + items.filter { !it.on }; save()
            }
            for (id in shownIds.toList()) {
                val handle = TextView(this).apply { text = "≡"; textSize = 20f; gravity = Gravity.CENTER; setTextColor(Ui.SOFT); contentDescription = Tr.t("Drag to move") + " " + stripViewName(id) }
                list.addRow(card(id, handle, if (shownIds.size > 1) ({
                    items = items.map { if (it.id == id) it.copy(on = false) else it }; save(); refreshOpenMenu()
                }) else null), handle)
            }
            val box = Ui.vstack(this, 8f)
            box.addView(list)
            box.addView(Ui.caps(this, "Hidden · tap to add back"))
            val flow = FlowLayout(this, dp(6f), dp(6f))
            items.filter { !it.on }.forEach { h ->
                flow.addView(Ui.chip(this, "+ " + stripViewName(h.id), false, 34f) {
                    items = items.filter { it.id != h.id } + StripViews.Item(h.id, true); save(); refreshOpenMenu()
                }.apply { textSize = 12.5f; layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34f)) })
            }
            flow.addView(Ui.chip(this, "+ " + Tr.t("Smart view…"), true, 34f) {
                SmartViewEditor.show(this, store, lib, null) { v -> if (v != null) { store.stripView = StripViews.SMART + v.id }; refreshOpenMenu() }
            }.apply { textSize = 12.5f; layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34f)) })
            box.addView(flow)
            body = box
        }
        val sv = object : DragScrollView(this) {
            override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(listH, View.MeasureSpec.AT_MOST))
        }.apply { addView(body); isVerticalScrollBarEnabled = false }
        col.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6f) })
    }

    private fun looksStrip(col: LinearLayout) {
        if (stripDeck) { stripDeckView(col); return }
        syncStripSet()
        val set = store.stripSet; val light = store.stripLight; val view = currentStripView(); val chroma = store.stripChroma
        // 1.5.110 (Tom: "don't split things between bottom and top row, use space efficiently, consistent margins"):
        // every control sits in ONE row above the looks, all the same height, gap and corner: the view chip (colour
        // mark, name, position; tap = next view, hold = the views deck), light, colour and grid/strip. Film types adds
        // its type rail right under it, same height and gap. No footer.
        val ctlH = dp(38f); val g = dp(6f); val rad = dp(Ui.R_CONTROL).toFloat()
        val ls = stripLooks(set, light, view, chroma)
        val grid = store.stripGrid
        val counter = Ui.label(this, "", 12f, Ui.SOFT)
        fun count() { counter.text = if (ls.isEmpty()) "" else "${ls.indexOfFirst { it.id == lib.activeId }.let { if (it < 0) "–" else (it + 1).toString() }}/${ls.size}" }
        count()
        fun box(on: Boolean) = Ui.rounded(if (on) Ui.SEL_FILL else Ui.CHIP, rad, if (on) Ui.ACCENT else Ui.LINE, dp(1f))
        // 1.5.113 (Tom: the half disc wasn't clear): each square shows an icon AND a word for what is on now.
        fun iconBtn(on: Boolean, icon: android.graphics.drawable.Drawable?, label: String, desc: String, click: () -> Unit) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            addView(ImageView(this@MainActivity).apply { setImageDrawable(icon); scaleType = ImageView.ScaleType.FIT_CENTER }, LinearLayout.LayoutParams(dp(17f), dp(17f)))
            addView(TextView(this@MainActivity).apply { text = Tr.t(label); textSize = 9f; typeface = android.graphics.Typeface.DEFAULT_BOLD; maxLines = 1
                setTextColor(if (on) Ui.PAPER else Ui.SOFT); gravity = Gravity.CENTER }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(1f) })
            background = box(on); contentDescription = desc; setOnClickListener { click() }
        }
        /** Puts a filter on; in Film types, a type left empty falls back to the first that has looks. */
        fun applyFilter(nextLight: String, nextChroma: String) {
            val s = if (view != LookTypes.VIEW_TYPES || stripLooks(set, nextLight, view, nextChroma).isNotEmpty()) set
                else LookTypes.TYPES.firstOrNull { stripLooks(it, nextLight, view, nextChroma).isNotEmpty() }
            store.stripChroma = nextChroma
            if (s == null) { store.stripChroma = chroma; flash("No looks for that filter"); return }
            openStrip(s, nextLight)
        }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        bar.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f), 0, dp(10f), 0); background = box(false)
            addView(View(this@MainActivity).apply { background = Ui.rounded(StripViews.colour(view, store.smartViews), dp(2f).toFloat()) }, LinearLayout.LayoutParams(dp(4f), dp(18f)).apply { marginEnd = dp(8f) })
            addView(TextView(this@MainActivity).apply { text = stripViewName(view); textSize = 14f; setTextColor(Ui.PAPER); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(counter, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6f) })
            addView(TextView(this@MainActivity).apply { text = "↕"; textSize = 13f; setTextColor(Ui.SOFT) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6f) })
            contentDescription = stripViewName(view) + ". " + Tr.t("Tap or swipe up or down for the next view, hold for all views")
            setOnClickListener { stepStripView(1) }
            setOnLongClickListener { stripDeck = true; stripDeckEdit = false; refreshOpenMenu(); true }
            // 1.5.150 (Tom): swiping up or down on the view's name changes view too, as on the strip.
            var downX = 0f; var downY = 0f
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { downX = ev.rawX; downY = ev.rawY; false }
                    MotionEvent.ACTION_MOVE -> {
                        if (abs(ev.rawY - downY) > dp(12f) && abs(ev.rawY - downY) > abs(ev.rawX - downX)) { v.parent?.requestDisallowInterceptTouchEvent(true); v.cancelLongPress() }
                        false
                    }
                    MotionEvent.ACTION_UP -> {
                        val sw = StripPanel.swipeOf(ev.rawX - downX, ev.rawY - downY, dp(24f).toFloat())
                        if (sw != null && sw.second != 0) { v.isPressed = false; v.cancelLongPress(); stepStripView(sw.second); true } else false
                    }
                    else -> false
                }
            }
        }, LinearLayout.LayoutParams(0, ctlH, 1f))
        // 1.5.107 (Tom): light cycles any → ☀ daylight → ☾ tungsten; colour cycles any → colour → B&W.
        val lightNext = when (light) { LookTypes.ANY -> LookTypes.DAY; LookTypes.DAY -> LookTypes.TUNGSTEN; else -> LookTypes.ANY }
        bar.addView(iconBtn(light != LookTypes.ANY,
            getDrawable(if (light == LookTypes.TUNGSTEN) R.drawable.ic_c_moon else R.drawable.ic_c_sun)?.mutate()?.apply { setTint(if (light == LookTypes.ANY) Ui.MUTED else Ui.PAPER) },
            when (light) { LookTypes.DAY -> "Day"; LookTypes.TUNGSTEN -> "Night"; else -> "Day/Night" },
            Tr.t(when (light) { LookTypes.DAY -> "Daylight looks only"; LookTypes.TUNGSTEN -> "Tungsten looks only"; else -> "Any light" }) + ", " + Tr.t("tap to change")) { applyFilter(lightNext, chroma) }.apply { minimumWidth = ctlH; setPadding(dp(6f), 0, dp(6f), 0) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ctlH).apply { marginStart = g })
        val chromaNext = when (chroma) { LookTypes.ANY -> LookTypes.CHROMA_COLOUR; LookTypes.CHROMA_COLOUR -> LookTypes.CHROMA_BW; else -> LookTypes.ANY }
        bar.addView(iconBtn(chroma != LookTypes.ANY, ChromaIcon(chroma, Ui.LINE),
            when (chroma) { LookTypes.CHROMA_COLOUR -> "Colour"; LookTypes.CHROMA_BW -> "B&W"; else -> "C/B&W" },
            Tr.t(when (chroma) { LookTypes.CHROMA_COLOUR -> "Colour looks only"; LookTypes.CHROMA_BW -> "Black-and-white looks only"; else -> "Colour and B&W" }) + ", " + Tr.t("tap to change")) { applyFilter(light, chromaNext) }.apply { minimumWidth = ctlH; setPadding(dp(6f), 0, dp(6f), 0) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ctlH).apply { marginStart = g })
        bar.addView(iconBtn(false, getDrawable(if (grid) R.drawable.ic_view_grid else R.drawable.ic_view_strip)?.mutate()?.apply { setTint(Ui.PAPER) },
            if (grid) "Grid" else "Strip", Tr.t(if (grid) "Show the looks as a strip" else "Show the looks as a grid")) { store.stripGrid = !grid; refreshOpenMenu() },
            LinearLayout.LayoutParams(ctlH, ctlH).apply { marginStart = g })
        col.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctlH))
        if (view == LookTypes.VIEW_TYPES) {
            val rail = TypeRail(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            LookTypes.TYPES.forEachIndexed { idx, k ->
                val on = k == set
                val n = stripLooks(k, light, view).size
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
                    background = box(on)
                    contentDescription = "${Tr.t(LookTypes.longName(k))}, $n"
                    alpha = if (n == 0) 0.4f else 1f
                    setOnClickListener { if (n > 0) openStrip(k, light) }
                }
                cell.addView(View(this).apply { background = Ui.rounded(LookTypes.colour(k), dp(2f).toFloat()) },
                    LinearLayout.LayoutParams(dp(3f), dp(14f)).apply { marginEnd = dp(5f) })
                cell.addView(TextView(this).apply { text = Tr.t(LookTypes.railName(k), "rail"); textSize = 12f; setTextColor(if (on) Ui.PAPER else Ui.SOFT); maxLines = 1 })
                // 1.5.182: six cells: each as wide as its word, the rest shared out.
                rail.addView(cell, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ctlH, 1f).apply { if (idx > 0) marginStart = g })
            }
            col.addView(rail, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctlH)) // the menu column already spaces rows by 6 dp
        }

        val i = ls.indexOfFirst { it.id == markedLook }
        val avail = trayWidth() - dp(32f)
        val gap = dp(4f)
        val cards = ArrayList<Pair<String, View>>()
        fun paint() { cards.forEach { (id, v) -> paintStripCard(v, id == markedLook) }; count() }
        fun pick(j: Int) {
            val e = ls.getOrNull(j) ?: return
            if (tourLook != null) return
            if (e.id != lib.activeId) { lib.activate(e.id); lookChanged(); paint() }
        }
        if (ls.isEmpty()) col.addView(Ui.label(this, if (view == LookTypes.VIEW_FAV && light == LookTypes.ANY) "No favourites yet. Hold a look in the strip to add it here." else "No looks here.", 12f, Ui.MUTED).apply { setPadding(0, dp(12f), 0, dp(12f)) })
        else if (grid) {
            // 1.5.104 (Tom): a compact grid, six across, the whole set in view a few rows at a time.
            val across = 6
            val cw = (avail - gap * 2 * across) / across
            val rows = Ui.vstack(this, 2f)
            ls.chunked(across).forEachIndexed { r, chunk ->
                rows.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    chunk.forEachIndexed { c, e ->
                        val j = r * across + c
                        addView(stripCard(e, cw, e.id == markedLook, 0, compact = true).apply { setOnClickListener { pick(j) }; setOnLongClickListener { toggleFavourite(e); true } }.also { cards += e.id to it },
                            LinearLayout.LayoutParams(cw, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = gap; marginEnd = gap })
                    }
                })
            }
            val rowH = (cw * 0.72f).toInt() + dp(34f)
            val maxH = rowH * 3 + dp(4f)
            val sv = object : DragScrollView(this) {
                override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
            }.apply { addView(rows); isVerticalScrollBarEnabled = false }
            if (i >= 0) sv.post { sv.scrollTo(0, ((i / across) - 1).coerceAtLeast(0) * rowH) }
            col.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        } else {
            // 1.5.104 (Tom: momentum swipe): every look of the set in one carousel; a fling runs on. 1.5.193 (Tom):
            // scrolling only moves the strip; a look goes on with a tap, which also brings it to the middle.
            val cw = minOf(dp(96f), (avail / 4.6f).toInt()) - gap * 2
            val pitch = cw + gap * 2
            val pad = (avail - pitch) / 2
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
            row.addView(View(this), LinearLayout.LayoutParams(pad, 1))
            val scroller = StripScroller(this)
            ls.forEachIndexed { j, e ->
                row.addView(stripCard(e, cw, e.id == markedLook, 0).apply {
                    setOnClickListener { scroller.smoothScrollTo(j * pitch, 0); pick(j) }
                    setOnLongClickListener { toggleFavourite(e); true }
                }.also { cards += e.id to it }, LinearLayout.LayoutParams(cw, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = gap; marginEnd = gap })
            }
            row.addView(View(this), LinearLayout.LayoutParams(pad, 1))
            scroller.addView(row)
            scroller.onType = { dy -> stepStripView(dy) }
            val start = if (i < 0) 0 else i
            // The strip can now rest away from the look in use, so a rebuild (a favourite taken out, the phone turned) keeps
            // its place. Opening the menu or changing look, view or filter starts at the look in use.
            fun place() = "film|$view|$set|$light|$chroma|$markedLook"
            val at = stripScroll[place()] ?: (start * pitch)
            scroller.post {
                scroller.scrollTo(at, 0)
                scroller.setOnScrollChangeListener { _, x, _, _, _ -> stripScroll[place()] = x }
            }
            col.addView(scroller, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    /** Restyles a strip or grid card in place when the look in use changes (no rebuild, so the strip keeps its place). */
    private fun paintStripCard(box: View, on: Boolean) {
        val g = box as? LinearLayout ?: return
        (g.getChildAt(0) as? FrameLayout)?.background = Ui.rounded(Ui.CARD, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.PAPER else Ui.CARD, dp(2f))
        (g.getChildAt(1) as? TextView)?.setTextColor(if (on) Ui.PAPER else Ui.SOFT)
    }

    /** One look in the film strip: its tile (photo or canister) with the type's colour edge, its speed and a moon when tungsten. */
    private fun stripCard(e: LookEntry, w: Int, on: Boolean, dist: Int, compact: Boolean = false): View {
        val k = LookTypes.kind(e)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            contentDescription = e.name + (if (k.iso > 0) ", ISO ${k.iso}" else "") + when { k.tungsten -> ", " + Tr.t("tungsten"); k.daylight -> ", " + Tr.t("daylight"); else -> "" }
            alpha = when (dist) { 0, 1 -> 1f; else -> 0.6f }
            setOnClickListener { lib.activate(e.id); lookChanged(); refreshOpenMenu() }
            if (on) tag = "sel"
        }
        val h = (w * 0.72f).toInt()
        val frame = FrameLayout(this).apply {
            background = Ui.rounded(Ui.CARD, dp(Ui.R_CONTROL).toFloat(), if (on) Ui.PAPER else Ui.CARD, dp(2f))
            clipToOutline = true; setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
        }
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(stockColour(e.recipe.base)) }
        frame.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val canister = store.lookTiles == "canister"
        if (!canister) {
            frame.addView(View(this).apply { setBackgroundColor(LookTypes.colour(LookTypes.homeSet(k))) }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3f)))
            if (k.iso > 0) frame.addView(TextView(this).apply {
                text = k.iso.toString(); textSize = 9.5f; setTextColor(0xFFFFFFFF.toInt()); typeface = android.graphics.Typeface.DEFAULT_BOLD
                background = Ui.rounded(0x99000000.toInt(), dp(4f).toFloat()); setPadding(dp(4f), 0, dp(4f), 0)
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(3f), 0, 0, dp(3f)) })
        }
        // 1.5.104 (Tom): a sun on daylight looks, as the moon on tungsten ones.
        val badge = if (compact) 15f else 18f
        // 1.5.105 (Tom): only looks that save Daylight get the sun; Auto white balance gets neither.
        if (k.tungsten || k.daylight) frame.addView(ImageView(this).apply {
            setImageResource(if (k.tungsten) R.drawable.ic_c_moon else R.drawable.ic_c_sun); imageTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
            background = Ui.rounded(0x99000000.toInt(), dp(badge / 2).toFloat()); setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
            contentDescription = Tr.t(if (k.tungsten) "tungsten" else "daylight")
        }, FrameLayout.LayoutParams(dp(badge), dp(badge), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(6f), dp(3f), 0) })
        if (e.builtIn && !e.recipe.phone) frame.addView(TextView(this).apply {
            text = "BASE"; textSize = 8f; letterSpacing = 0.06f; setTextColor(0xFF0F0807.toInt()); typeface = android.graphics.Typeface.DEFAULT_BOLD
            background = Ui.rounded(0xFFF2E2DC.toInt(), dp(3f).toFloat()); setPadding(dp(3f), 0, dp(3f), 0); contentDescription = Tr.t("base stock")
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(3f), dp(3f)) })
        box.addView(frame, LinearLayout.LayoutParams(w, h))
        box.addView(TextView(this).apply {
            text = e.name; textSize = if (compact) 9f else 10.5f; gravity = Gravity.CENTER; maxLines = 2; minLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END; setLineSpacing(0f, 0.95f)
            setTextColor(if (on) Ui.PAPER else Ui.SOFT)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3f) })
        lookTileImage(e.id, e.name, e.recipe, img)
        return box
    }

    private fun loadLookThumb(recipe: Recipe, into: ImageView) {
        // The photo is part of the key: picking another reference photo in the Lab redraws every thumbnail.
        val key = recipe.encode() + "|" + store.thumbPhoto + "|" + evThirds + "|" + GlobalLook.key()
        thumbCache[key]?.let { into.setImageBitmap(it); return }
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.Default) {
                val src = store.sampleThumb(160) ?: return@withContext null
                val ev = store.previewPhoto()?.let { store.sampleEv(it) } ?: Float.NaN
                val px = Luts.render(this@MainActivity, src, recipe, evThirds / 3f, loadCalibration(), 4096, ev, store.sampleDecode(store.previewPhoto()))
                Bitmap.createBitmap(px, src.width, src.height, Bitmap.Config.ARGB_8888)
            } ?: return@launch
            thumbCache[key] = bmp
            into.setImageBitmap(bmp)
        }
    }

    // ---------- video (1.1) ----------

    private var recorder: VideoRecorder? = null
    /** 1.5.76: the format of the clip being recorded (not the RAW negative), kept when the camera is switched mid-clip. */
    private var recMode: VideoMode? = null
    private var negRecorder: NegativeRecorder? = null
    /** 1.5.41: the film clip recorded next to the RAW negative ("HEVC + RAW"). */
    @Volatile private var filmCopy: VideoRecorder? = null
    private var recStart = 0L
    private var recTicker: Job? = null
    private var thermalStatus = 0
    /**
     * The phone's own heat report. The Find X3 Neo reported "severe" on a cool phone the moment recording started (1.1.4
     * stopped every clip because of it), so only the two last levels before the phone shuts itself down stop a
     * recording, and that can be switched off. The raw value is kept for Camera info.
     */
    private val thermalListener = android.os.PowerManager.OnThermalStatusChangedListener { st ->
        thermalStatus = st
        noteThermal()
        if (st >= android.os.PowerManager.THERMAL_STATUS_EMERGENCY && store.videoHeatStop && recorder != null) {
            stopRecording(); flash("The phone reports overheating: recording stopped")
        }
        refreshOverlay()
    }

    private fun noteThermal() {
        val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
        val names = listOf("none", "light", "moderate", "severe", "critical", "emergency", "shutdown")
        val head = try { pm.getThermalHeadroom(0) } catch (e: Exception) { Float.NaN }
        val line = "status $thermalStatus (${names.getOrElse(thermalStatus) { "?" }}), headroom ${if (head.isNaN()) "not reported" else "%.2f".format(head)}"
        val worst = maxOf(thermalStatus, prefs.getInt("thermalWorst", 0))
        prefs.edit().putString("lastThermal", line).putInt("thermalWorst", worst).apply()
    }

    private val requestMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) flash("No microphone permission: recording without sound")
        startRecording(askMic = false)
    }

    private fun videoMode(): VideoMode? = VideoPlan.resolve(store.videoMode, VideoCaps.get(this, front, lens?.id).modes)

    /** What the camera needs for video, or null in photo mode (or if this camera can't record). */
    /** 1.5.209, battery test: this mode instead of the one that is set. */
    private var testMode: VideoMode? = null
    /** 1.5.212, battery test: with a RAW negative, whatever codec is set; and the clip that came of it. */
    private var testNeg = false
    private var testNegClip: CompletableDeferred<Pair<Uri?, String>>? = null
    private fun videoSetup(): CameraController.VideoSetup? {
        if (!store.videoOn) return null
        val caps = VideoCaps.get(this, front, lens?.id)
        // 1.5.76: switched cameras while recording: the nearest mode to the clip's own (same shape and speed).
        val mode = testMode ?: recMode?.let { VideoPlan.switchMode(it, caps.modes) } ?: VideoPlan.resolve(store.videoMode, caps.modes) ?: return null
        // 1.5.27: no electronic stabilisation with the RAW negative (it would steady the preview but not the RAW frames).
        val neg = (if (powerTest == null) store.videoNegative else testNeg) && !front && !mode.highSpeed
        // 1.5.149 (Tom: "just have the standard video processing besides the raw"): with the Standard camera look the phone's
        // own stabilisation, noise reduction and exposure make the clip; the RAW negative beside it is unchanged.
        val phone = camera.phoneWanted
        return CameraController.VideoSetup(mode, if (store.videoStab && !neg && (phone || store.stabMode != "gyro")) caps.stabMode else 0, VideoPlan.aeRangeFor(caps.aeRanges, mode.fps), if (phone) "std" else store.videoNr,
            if (store.videoShutter == "angle" && !mode.highSpeed && !phone) VideoPlan.baseShutterNs(mode.fps, store.videoMains) else 0L,
            negative = neg)
    }

    private fun reopenCamera() {
        val st = surfaceTexture ?: return
        if (!resumed || resting) return
        camera.neutral = neutral
        camera.open(front, st, useRaw, videoSetup())
    }

    /**
     * 1.3.7–1.5.6 centre/spot only steered the camera's own AE (video), so it was hidden for photos. 1.5.7 (Tom: "metering
     * options are now gone"): Safelight's own exposure meters by the same mode (FilmRenderer.meterMode, AutoExposure.
     * meterBias), so it is offered in both modes again.
     */
    private fun meteringEff() = store.metering

    private fun toggleVideo() = setVideo(!store.videoOn)

    /** Photo ↔ video: each mode has its own screen boxes and its own quick menu. */
    private fun setVideo(on: Boolean) {
        if (on == store.videoOn) return
        if (recorder != null) { flash("Stop recording first"); return }
        // A photo or night series still coming in needs the photo session: finish it first.
        if (capturing || night != null || timerJob != null) { flash("Wait for the photo to finish"); return }
        if (on && VideoCaps.get(this, front, lens?.id).modes.isEmpty()) { flash("This camera can't record video"); return }
        // 1.5.77 (Tom): each mode keeps its own last look.
        store.saveModeLook(!on, lib)
        if (store.restoreModeLook(on, lib)) lookChanged()
        store.videoOn = on
        camera.flashMode = if (on) (if (store.videoTorch) "torch" else "off") else store.flash
        syncScreenTorch()
        if (store.haptics) glView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        shutter.background = shutterDrawable()
        closeMenu()
        buildPinnedBar(); buildPad(); buildModeSwitch(); applyUiRotation(false)
        sizePreview()
        reopenCamera()
        refreshOverlay()
        if (on && store.videoQuickAuto) openMenu("quick", null)
        else flash(if (on) "Video · ${videoMode()?.label ?: ""}" else "Photo")
    }

    // ---------- flash (1.2.0) ----------

    private fun flashLabel() = if (usesScreenFlash()) screenLabel() else when (store.flash) { "auto" -> "Auto"; "on" -> "On"; "torch" -> "Torch"; else -> "Off" }.let {
        if (videoScreenLight()) (if (store.videoScreenLight) "On" else "Off") else if (store.videoOn) (if (store.videoTorch) "On" else "Off") else it
    }

    /** 1.5.61: the icon of the light in use now (screen flash on the front camera, video light, or the back flash). */
    private fun flashIcon(): Int = when {
        usesScreenFlash() -> FlashIcons.screen(store.screenFlash)
        videoScreenLight() -> FlashIcons.screen(if (store.videoScreenLight) "torch" else "off")
        store.videoOn -> FlashIcons.back(if (store.videoTorch) "torch" else "off")
        else -> FlashIcons.back(if (camera.hasFlash) store.flash else "off")
    }

    // ---------- screen flash (1.5.26) ----------

    /** Front camera without a flash, taking photos: the screen is the flash. */
    private fun usesScreenFlash() = front && !store.videoOn
    /** 1.5.75: front camera video: the screen is the video light (on/off), the same white fill as screen Torch. */
    private fun videoScreenLight() = front && store.videoOn
    private fun screenLabel() = when (store.screenFlash) { "auto" -> "Auto"; "on" -> "On"; "torch" -> "Torch"; else -> "Off" }
    /** Auto fires in dim scenes (as the camera's own Auto flash would, about a dim room or darker). */
    private fun screenFlashWillFire() = usesScreenFlash() && (store.screenFlash == "on" || (store.screenFlash == "auto" && renderer.sceneEv.let { !it.isNaN() && it < SCREEN_FLASH_EV }))

    private var screenFlashView: View? = null
    private var screenLitPending = 0
    private var savedBrightness = -1f

    /**
     * Tom (11 Dec): like the stock camera's front "flash": the screen goes white at full brightness, the
     * exposure settles on the lit face, then the photo is taken. [then] takes it. 1.5.142 (Tom): all of the screen,
     * with no circle of preview (only Torch keeps one).
     */
    private fun fireScreenFlash(then: () -> Unit) {
        // 1.5.39 (Tom: the screen never went white): the white layer now goes over the activity's own content (the
        // root of its layout) instead of the window's decor, and is drawn without an offscreen layer.
        // A tap's pre-flash still lit: take it over (the brightness to go back to stays the one from before it).
        val pre = screenFlashView
        val keepBrightness = if (pre != null) savedBrightness else null
        if (pre != null) { (pre.parent as? ViewGroup)?.removeView(pre); screenFlashView = null }
        val host = findViewById<ViewGroup>(android.R.id.content)
        val v = ScreenFlashView(this, hole = false)
        ScreenFlashView.cover(host, v)
        screenFlashDiag = "fired ${java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())}, ${store.screenFlash}, layer ${host.width}×${host.height}, brightness was $savedBrightness"
        Log.i(TAG, "screen flash: $screenFlashDiag")
        screenFlashView = v
        val lp = window.attributes
        savedBrightness = keepBrightness ?: lp.screenBrightness
        lp.screenBrightness = 1f; window.attributes = lp
        // Let the panel reach full brightness and the exposure / white balance settle on the lit face.
        glView.postDelayed({ if (screenFlashView === v) then() }, SCREEN_FLASH_SETTLE_MS)
        // Never leave the screen white (no answer from the camera).
        glView.postDelayed({ if (screenFlashView === v) endScreenFlash() }, SCREEN_FLASH_SETTLE_MS + 4000L)
    }

    /**
     * 1.5.40 (Tom: the front flash should answer a tap like the back flash): with the screen flash on Auto (in the dark)
     * or On, a tap lights the screen for a moment, so focus and exposure find the lit face, as the back flash's pre-flash.
     */
    private fun screenPreflash() {
        if (!store.tapPreflash || !screenFlashWillFire() || screenFlashView != null || capturing) return
        val host = findViewById<ViewGroup>(android.R.id.content)
        val v = ScreenFlashView(this, hole = false).apply { isClickable = false }
        ScreenFlashView.cover(host, v)
        screenFlashView = v
        val lp = window.attributes
        savedBrightness = lp.screenBrightness
        lp.screenBrightness = 1f; window.attributes = lp
        glView.postDelayed({ if (screenFlashView === v) endScreenFlash() }, SCREEN_PREFLASH_MS)
    }

    private fun endScreenFlash() {
        val v = screenFlashView ?: return
        screenFlashView = null
        (v.parent as? ViewGroup)?.removeView(v)
        val lp = window.attributes
        lp.screenBrightness = if (screenTorchView != null) 1f else savedBrightness; window.attributes = lp
    }

    private var screenTorchView: View? = null
    private var torchBrightness = -1f

    /**
     * 1.5.26 (Tom: same modes as the back flash): Torch = the screen stays white at full brightness around a
     * circle of preview, as a steady light while framing (under the controls, which stay usable).
     */
    private fun syncScreenTorch() {
        val want = resumed && ((usesScreenFlash() && store.screenFlash == "torch") || (videoScreenLight() && store.videoScreenLight))
        val v = screenTorchView
        if (want && v == null) {
            val parent = glView.parent as ViewGroup
            val tv = ScreenFlashView(this, hole = true)  // under the controls, taps go through to the preview
            parent.addView(tv, parent.indexOfChild(glView) + 1, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            screenTorchView = tv
            val lp = window.attributes; torchBrightness = lp.screenBrightness; lp.screenBrightness = 1f; window.attributes = lp
        } else if (!want && v != null) {
            (v.parent as? ViewGroup)?.removeView(v)
            screenTorchView = null
            val lp = window.attributes; lp.screenBrightness = torchBrightness; window.attributes = lp
        }
    }

    /** Photo flash: Off → Auto → On → Torch → Off. Front camera: the same, with the screen as the light. */
    private fun stepFlash() {
        if (usesScreenFlash()) {
            val m = Store.FLASH_MODES
            store.screenFlash = m[(m.indexOf(store.screenFlash) + 1) % m.size]
            syncScreenTorch(); refreshOverlay(); refreshPinnedValues(); refreshOpenMenu()
            flash("Screen flash: " + screenLabel()); return
        }
        if (!camera.hasFlash) { flash("This camera has no flash"); return }
        val m = Store.FLASH_MODES
        store.flash = m[(m.indexOf(store.flash) + 1) % m.size]
        syncFlash()
        flash("Flash: " + flashLabel())
    }

    /** Tell the camera which light to use: the photo flash mode, or the video light. */
    private fun syncFlash() {
        camera.flashMode = if (store.videoOn) (if (store.videoTorch) "torch" else "off") else store.flash
        camera.tapPreflash = store.tapPreflash
        camera.flashWbOverLook = store.flashWbOverLook
        syncScreenTorch()
        refreshOverlay(); refreshPinnedValues(); refreshOpenMenu()
    }

    private fun notRecording(): Boolean {
        if (recorder != null) flash("Stop recording first")
        return recorder == null
    }

    private fun setVideoMode(next: VideoMode?) {
        if (next == null || !notRecording()) return
        store.videoMode = next.id
        if (store.videoOn) reopenCamera()
        refreshOverlay(); refreshPinnedValues()
    }

    private var modeSwitchTop: View? = null
    /** The small Photo / Video switch in the top bar, left of the flip button (Settings › Controls). */
    private fun buildModeSwitch() {
        val flip = findViewById<View>(R.id.flip)
        val bar = flip.parent as LinearLayout
        modeSwitchTop?.let { bar.removeView(it) }
        modeSwitchTop = null
        if (!store.modeSwitchTop) return
        val v = modeSwitchView(compact = true)
        // Left of the lens button when there is one.
        val next = lensBtn?.takeIf { it.parent == bar } ?: flip
        bar.addView(v, bar.indexOfChild(next), LinearLayout.LayoutParams(dp(76f), dp(36f)))
        modeSwitchTop = v
        spaceModeSwitch()
    }

    /** A real two-position switch: camera on the left, film camera on the right; the mode in use is outlined in the accent. */
    private fun modeSwitchView(compact: Boolean): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = if (compact) topSurface() else Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f))
            setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
        }
        for ((video, icon, name) in listOf(Triple(false, R.drawable.ic_m_photo, "Photo"), Triple(true, R.drawable.ic_m_video, "Video"))) {
            val on = store.videoOn == video
            val half = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                if (on) background = Ui.rounded(Ui.C3, dp(Ui.R_CONTROL - 1f).toFloat(), Ui.ACCENT, dp(1.5f))
                contentDescription = name + if (on) ", selected" else ""
                setOnClickListener { setVideo(video) }
            }
            half.addView(ImageView(this).apply { setImageResource(icon); imageTintList = android.content.res.ColorStateList.valueOf(if (on) Ui.ACCENT else if (compact) topSoft() else Ui.MUTED) },
                LinearLayout.LayoutParams(dp(20f), dp(20f)))
            if (!compact) half.addView(TextView(this).apply {
                text = name.uppercase(); textSize = 9f; typeface = Ui.mono; gravity = Gravity.CENTER; maxLines = 1; setTextColor(if (on) Ui.ACCENT else Ui.MUTED)
            })
            row.addView(half, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        return row
    }

    /** Next mode in the list the camera offers (largest and fastest first, wrapping round). */
    private fun nextVideoFormat() {
        if (recorder != null) return
        val modes = VideoCaps.get(this, front, lens?.id).modes
        if (modes.isEmpty()) return
        val cur = videoMode()
        val next = modes[(modes.indexOf(cur) + 1) % modes.size]
        store.videoMode = next.id
        if (store.videoOn) reopenCamera()
        refreshOverlay(); refreshOpenMenu(); refreshPinnedValues()
        flash(next.label + if (next.highSpeed) (if (store.videoSlowMo) " · slow motion" else " · real time") else "")
    }

    /** Hold the film exposure still while the sensor exposure is manual or locked (video only). */
    private fun syncVideoHold() {
        if (!::renderer.isInitialized || !::camera.isInitialized) return
        renderer.holdAutoGain = store.videoOn && (camera.isManual || aeLock)
        renderer.noGrain = store.videoOn && !store.videoGrain
        renderer.clipGrain = store.videoOn
        if (renderer.onMeter == null) renderer.onMeter = { camera.onBrightness(it) }
        if (renderer.onHighlights == null) renderer.onHighlights = { clipped, bright -> camera.onHighlights(clipped, bright) }
        // 1.3.3: per-frame exposure and tone curve, so the film exposure follows the camera without steps and decodes the log stream.
        if (camera.frameSink == null) camera.frameSink = { ts, e, log -> renderer.noteFrame(ts, e, log); renderer.frameIso = camera.frameIso }
        if (renderer.onFilmGain == null) renderer.onFilmGain = { g, e -> camera.onFilmGain(g, e) }
        if (renderer.onWbCast == null) renderer.onWbCast = { ab, gm -> camera.onWbCast(ab, gm); renderer.ownWb = camera.ownWb }
        if (!camera.highlightGuard) camera.highlightGuard = true
    }

    private fun startRecording(askMic: Boolean = true) {
        if (recorder != null || !resumed) return
        val vs = camera.video ?: run { flash("Video isn't ready"); return }
        val micOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (store.videoAudio && !micOk && askMic && !(vs.mode.highSpeed && store.videoSlowMo)) { requestMic.launch(Manifest.permission.RECORD_AUDIO); return }
        // 1.5.27: RAW video negative: its own recorder fed by the camera's RAW stream; the preview keeps the look.
        val rawSize = camera.negativeRawSize
        val chars = camera.characteristics
        if (vs.negative && rawSize != null && chars != null) {
            val filmOk = java.util.concurrent.atomic.AtomicBoolean(false)
            val test = if (powerTest != null) CompletableDeferred<Pair<Uri?, String>>().also { testNegClip = it } else null
            lateinit var nr: NegativeRecorder
            nr = NegativeRecorder(this, vs.mode.fps, store.videoAudio && micOk, VideoPlan.orientationHint(deviceOrientation), chars, camera.fNumber,
                rawSize.width, rawSize.height) { uri, err ->
                // 1.5.94 (Tom: the thumbnail played the ungraded negative): with a film clip alongside, the thumbnail shows the film clip.
                if (test != null) { test.complete(uri to nr.video.displayName); updateBusy(); return@NegativeRecorder }
                countNegatives()
                if (filmOk.get()) { if (uri == null) flash("RAW negative: ${err ?: "not saved"}"); updateBusy() } else onVideoSaved(uri, err)
            }
            nr.shotLook = NegativeLook.now(store, lib)
            try { nr.start() } catch (e: Exception) {
                Log.e(TAG, "negative", e)
                prefs.edit().putString("lastVideoDiag", "RAW negative: ${e.message}\n${nr.video.diag}").apply()
                flash("Couldn't start RAW video: ${e.message}. Details are in Camera info."); return
            }
            prefs.edit().putString("lastVideoDiag", "RAW negative ${nr.outW}×${nr.outH}: ${nr.video.diag}").apply()
            negRecorder = nr
            recorder = nr.video
            nr.onNoFrames = { if (negRecorder === nr) { stopRecording(); flash("The camera sent no RAW frames. Details are in Camera info.") } }
            camera.setNegative(nr)
            // 1.5.41 "HEVC + RAW" (1.5.43 also H.264 + RAW), like JPEG + RAW: also the clip with the look, 1080p in the chosen codec, cut to the negative's 16:9 band.
            val film = VideoRecorder(this, VideoMode(1920, 1080, vs.mode.fps), store.videoCodec == "hevc", store.videoQuality, store.videoAudio && micOk, false,
                VideoPlan.orientationHint(deviceOrientation), keep = test == null) { uri, err -> if (test != null) return@VideoRecorder; if (uri == null) filmOk.set(false); onVideoSaved(uri, err) }
            try {
                film.start()
                filmCopy = film
                filmOk.set(true)
                glView.queueEvent {
                    renderer.recordCrop = 0.125f
                    if (!renderer.attachRecorder(film)) { filmOk.set(false); renderer.recordCrop = 0f; runOnUiThread { flash("Only the RAW negative is recording: the encoder refused the film copy") }; film.stop(); filmCopy = null }
                }
            } catch (e: Exception) {
                Log.e(TAG, "film copy", e)
                flash("Only the RAW negative is recording: ${e.message}")
            }
            startedRecording()
            return
        }
        // Slowed-down clips have no sound: it couldn't stay in sync.
        // 1.5.122: frame averaging (60 fps camera → 30 fps clip, each frame two blended).
        val scratch = powerTest != null
        val blend = if (!camera.phoneSession && prefs.getBoolean("videoBlend", false) && !vs.mode.highSpeed && vs.mode.fps >= 48) 2 else 1
        val r = VideoRecorder(this, vs.mode, store.videoCodec == "hevc", store.videoQuality, store.videoAudio && micOk && !(vs.mode.highSpeed && store.videoSlowMo),
            store.videoSlowMo, VideoPlan.orientationHint(deviceOrientation), blend = blend, keep = !scratch) { uri, err ->
            // 1.5.208: the battery test's clip is gone already.
            if (scratch) updateBusy() else onVideoSaved(uri, err)
        }
        try { r.start() } catch (e: Exception) {
            Log.e(TAG, "recorder", e)
            // Kept for Settings › More › Camera info, so the reason can be read (and sent) afterwards.
            prefs.edit().putString("lastVideoDiag", "${vs.mode.label}: ${e.message}\n${r.diag}").apply()
            flash("Couldn't start recording: ${e.message}. Details are in Camera info."); return
        }
        prefs.edit().putString("lastVideoDiag", "${vs.mode.label}: ${r.diag}").apply()
        recorder = r
        recMode = vs.mode
        // 1.5.124: own gyro stabilisation (back camera, not slow motion) and the Gyroflow log.
        val wantStab = store.videoStab && store.stabMode == "gyro" && !front && !vs.mode.highSpeed && !camera.phoneSession
        val wantLog = !scratch && prefs.getBoolean("gyroLog", false)
        if (wantStab || wantLog) GyroStab(this).takeIf { it.available }?.let { g ->
            g.start(wantLog); gyro = g
            renderer.stabFocal = camera.focalOverLong
            g.sensorDegrees = camera.sensorDegrees; camera.gyro = g
            renderer.stab = if (wantStab) g else null
        }
        glView.queueEvent {
            // 1.5.122: film video from RAW: the 4:3 RAW frame, the video's band of it (as HEVC + RAW does).
            renderer.recordCrop = if (renderer.rawInput) rawVideoCrop(vs.mode) else 0f
            if (!renderer.attachRecorder(r)) runOnUiThread { flash("The encoder refused the preview surface"); stopRecording() }
        }
        startedRecording()
    }

    private fun startedRecording() {
        recStart = android.os.SystemClock.elapsedRealtime()
        updateStrip()
        (getSystemService(POWER_SERVICE) as android.os.PowerManager).let {
            thermalStatus = it.currentThermalStatus
            noteThermal()
            it.addThermalStatusListener(mainExecutor, thermalListener)
        }
        if (store.haptics) glView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        holdDisplayRate(recMode?.fps ?: 30)
        recTicker = lifecycleScope.launch {
            while (true) {
                overlay.recText = VideoPlan.clock(android.os.SystemClock.elapsedRealtime() - recStart)
                delay(250)
            }
        }
        shutter.background = shutterDrawable()
        refreshOverlay()
    }

    /**
     * 1.5.115 (after Unspektrawesome): while recording, the screen refreshes at the lowest whole multiple of the clip's
     * frame rate it offers (60 Hz for 30 fps on a 120 Hz panel), not its top rate: less GPU work and heat during long
     * clips, and every video frame is shown for the same time.
     */
    private fun holdDisplayRate(fps: Int) {
        try {
            val d = display ?: return
            val cur = d.mode
            val best = d.supportedModes.filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
                .filter { m -> val k = m.refreshRate / fps; kotlin.math.abs(k - kotlin.math.round(k)) < 0.02f && k >= 0.98f }
                .minByOrNull { it.refreshRate } ?: return
            if (best.modeId == cur.modeId) return
            window.attributes = window.attributes.also { it.preferredDisplayModeId = best.modeId }
        } catch (e: Exception) { Log.w(TAG, "display rate", e) }
    }

    /** 1.5.198: back to the shoot screen's own rate: the live picture has 30 frames a second, so a 90 or 120 Hz screen only costs battery. */
    private fun releaseDisplayRate() {
        window.attributes = window.attributes.also { it.preferredDisplayModeId = 0 }
        calmDisplay()
    }
    private fun calmDisplay() {
        try {
            val d = display ?: return
            val cur = d.mode
            val best = d.supportedModes.filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight && it.refreshRate > 59f }
                .minByOrNull { it.refreshRate } ?: return
            window.attributes = window.attributes.also { it.preferredDisplayModeId = best.modeId }
        } catch (e: Exception) { Log.w(TAG, "display rate", e) }
    }

    /** 1.5.124: the gyro of the current recording (stabilisation and / or the Gyroflow log). */
    private var gyro: GyroStab? = null
    private fun stopGyro(r: VideoRecorder) {
        val g = gyro ?: return
        gyro = null
        renderer.stab = null; camera.gyro = null
        g.stop()
        val name = r.displayName; val t0 = r.clipStartMono
        Thread { g.saveLog(name, t0) }.start()
    }

    /** 1.5.122: a recording started by holding the shutter, with AE and WB locked until it stops. */
    private var recLock = false
    private fun releaseRecLock() {
        if (!recLock) return
        recLock = false
        setLocks(ae = false); camera.setAwbLock(false); renderer.holdWb = false; syncVideoHold()
    }

    private fun stopRecording() {
        releaseRecLock()
        val r = recorder ?: return
        stopGyro(r)
        recorder = null
        // 1.5.76: after a camera switch the camera may run the clip's nearest mode: back to this side's own setting.
        val modes = VideoCaps.get(this, front, lens?.id).modes
        val back = recMode?.let { VideoPlan.switchMode(it, modes) != VideoPlan.resolve(store.videoMode, modes) } == true
        recMode = null
        val nr = negRecorder
        if (nr != null) {
            camera.setNegative(null)
            prefs.edit().putString("lastVideoDiag", nr.diag).apply()
            nr.stop()
            negRecorder = null
            filmCopy?.let { f ->
                filmCopy = null
                glView.queueEvent { try { renderer.detachRecorder() } catch (e: Exception) { Log.w(TAG, "detach", e) }; renderer.recordCrop = 0f; f.stop() }
            }
        } else glView.queueEvent { try { renderer.detachRecorder() } catch (e: Exception) { Log.w(TAG, "detach", e) }; r.stop()
            // 1.5.209: frames the clip lost, and how large the film was drawn.
            prefs.edit().putString("lastVideoDiag", (prefs.getString("lastVideoDiag", "") ?: "").substringBefore("\nfilm drawn") + "\n" + renderer.loadDiag).apply()
        }
        // Queued after the detach, so the reopened camera's frames no longer reach the finished clip.
        if (back && powerTest == null) glView.queueEvent { runOnUiThread { reopenCamera() } }
        recTicker?.cancel(); recTicker = null
        releaseDisplayRate()
        overlay.recText = null
        (getSystemService(POWER_SERVICE) as android.os.PowerManager).removeThermalStatusListener(thermalListener)
        if (store.haptics) glView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        developing.visibility = View.VISIBLE
        shutter.background = shutterDrawable()
        refreshOverlay()
    }

    /**
     * 1.5.28 (Tom: the thumbnail stayed empty until a photo was shot in this session): on start and on return, show the
     * newest photo or video Safelight saved (Pictures/Safelight, Movies/Safelight; the app sees its own files without
     * a storage permission). Also follows a photo deleted in the gallery.
     */
    private fun restoreLastThumb() {
        if (quickShown != 0L) return  // the newest shot, still developing
        val shotsBefore = thumbGen
        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                fun newest(base: Uri, folder: String): Pair<Uri, Long>? = try {
                    // 1.5.94: RAW negatives (SFN_) are never the thumbnail; their film clip is.
                    contentResolver.query(base, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_ADDED),
                        MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? AND " + MediaStore.MediaColumns.DISPLAY_NAME + " NOT LIKE ?", arrayOf("$folder%", "SFN_%"),
                        MediaStore.MediaColumns.DATE_ADDED + " DESC")?.use { c ->
                        if (c.moveToFirst()) android.content.ContentUris.withAppendedId(base, c.getLong(0)) to c.getLong(1) else null
                    }
                } catch (e: Exception) { Log.w(TAG, "last thumbnail", e); null }
                val img = newest(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), "Pictures/Safelight")
                val vid = newest(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), "Movies/Safelight")
                val pick = listOfNotNull(img, vid).maxByOrNull { it.second }?.first
                pick?.let { u -> try { u to contentResolver.loadThumbnail(u, android.util.Size(240, 240), null) } catch (e: Exception) { null } }
            }
            // A photo saved meanwhile is newer: keep it.
            if (thumbGen != shotsBefore) return@launch
            if (found == null) { if (lastUri == null) thumb.setImageDrawable(null); return@launch }
            lastUri = found.first
            thumb.setImageBitmap(found.second)
        }
    }
    private var thumbGen = 0

    /** 1.5.213: Safelight's own gallery, on this photo or video (1.5.94: the phone's gallery through REVIEW). */
    private fun openInGallery(uri: Uri) = startActivity(Intent(this, GalleryViewActivity::class.java).setData(uri))

    private fun onVideoSaved(uri: Uri?, error: String?) {
        updateBusy()
        if (uri == null) { flash(error ?: "Recording failed"); return }
        lastUri = uri; thumbGen++
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                try { contentResolver.loadThumbnail(uri, android.util.Size(240, 240), null) } catch (e: Exception) { null }
            }
            if (bmp != null) thumb.setImageBitmap(bmp)
        }
    }

    // ---------- capture ----------

    private fun maybeStartCamera() {
        val st = surfaceTexture ?: return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        // Not lifecycle.currentState: inside onResume() it still reports STARTED, which made the
        // camera never reopen after switching apps (frozen preview).
        if (!resumed || resting) return
        // 1.5.71: once per phone build, find the lenses that aren't listed but open (then open the camera).
        if (!lensTried && !Lenses.isVerified(this)) {
            if (lensCheck) return
            lensCheck = true
            Lenses.verify(this) { runOnUiThread { lensCheck = false; lensTried = true; maybeStartCamera() } }
            return
        }
        syncLens()
        camera.neutral = neutral
        camera.open(front, st, useRaw, videoSetup())
        if (!viewRepair) viewWatch.arm(android.os.SystemClock.uptimeMillis())
        viewRepair = false
    }

    // 1.5.152 (Tom: black viewfinder on coming back): no picture for a few seconds: the camera starts again on a new texture.
    private val viewWatch = ViewfinderWatch()
    /** The next opening is the watch's own: it keeps counting its tries. */
    private var viewRepair = false
    private val watchTick = object : Runnable {
        override fun run() {
            if (!resumed) return
            glView.postDelayed(this, ViewfinderWatch.TICK_MS)
            if (resting) return
            val t = android.os.SystemClock.uptimeMillis()
            if (recorder == null && ++heatTick % 5 == 0) thermalStatus = try { (getSystemService(POWER_SERVICE) as android.os.PowerManager).currentThermalStatus } catch (e: Exception) { 0 }
            applyViewRate(t)
            prefs.getString("powerTestAsked", null)?.let { prefs.edit().remove("powerTestAsked").apply(); startPowerTest(it == "video") }
            powerLog.sample(if (!cameraUp || powerTest != null) null else PowerLog.doing(store.videoOn, recorder != null, negRecorder != null, DevelopProgress.step != null, camera.viewFps) + ", " + camera.source)
            if (inUse()) lastUse = t else if (t - lastUse > store.restAfter * 1000L) { rest(); return }
            val busy = capturing || burstLeft > 0 || recorder != null || night != null || composite != null || camera.inFlightCount > 0
            if (!viewWatch.stalled(android.os.SystemClock.uptimeMillis(), renderer.lastFrameAt, busy)) return
            Log.w(TAG, "no picture in the viewfinder: starting the camera again")
            viewRepair = true
            glView.queueEvent { renderer.renewTexture() }
        }
    }
    private var lensCheck = false
    private var lensTried = false

    /** Shutter button and volume keys: a second press during the self-timer cancels it. */
    private fun shutterPressed() {
        // 1.5.197 (Tom: a photo came late, while another picture was being framed): a press takes the photo now or not at
        // all. No press is ever kept for later.
        powerTest?.let { it.cancel(); return }
        if (phoneSwitching) { flash("The camera is still starting"); return }
        if (store.videoOn) { if (recorder != null) stopRecording() else startRecording(); return }
        if (timerJob != null) { cancelTimer(); flash("Timer cancelled"); return }
        composite?.let { stopComposite(it); return }
        if (camInfo == null) return
        if (!camera.ready) { flash("The camera is still starting"); return }
        val plain = store.creative in setOf("off", "multi") && store.drive !in setOf("burst", "night") && burstLeft == 0 && night == null
        // A flash photo in the making changes the light: nothing can be taken beside it.
        val lit = camera.flashWillFire || screenFlashWillFire() || screenFlashView != null
        if (!ShutterGate.canTake(capturing, plain, lit, camera.sensorWait())) { flash("Wait for the photo to finish"); return }
        val burstKind = creativeBurst() != null || (store.creative == "off" && store.drive in setOf("burst", "night"))
        shutterBlock()?.let { flash(it); return }
        if (((creativeBurst() != null || (store.creative == "off" && store.drive == "night")) && pending > 0)) { flash("Still developing…"); return }
        // Burst and night mode read the camera's streams themselves: let single shots still on their way arrive first.
        if (burstKind && camera.inFlightCount > 0) { flash("Saving the last photo…"); return }
        if (store.creative != "off" && !creativeReady()) return
        if (store.drive == "timer") startTimer() else fire()
    }

    private fun startTimer() {
        timerJob = lifecycleScope.launch {
            for (s in store.timerSec downTo 1) {
                overlay.countdown = s
                if (store.haptics) glView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                delay(1000)
            }
            overlay.countdown = 0
            timerJob = null
            val block = shutterBlock()
            if (camInfo != null && !capturing && !phoneSwitching && camera.ready && block == null) fire() else flash(block ?: "Still developing…")
        }
    }

    private fun cancelTimer() {
        timerJob?.cancel()
        timerJob = null
        overlay.countdown = 0
    }

    private fun fire() {
        capturing = true
        val press = android.os.SystemClock.uptimeMillis()
        DevelopJobs.pressed(press)
        makeRoom()
        shutterFeedback()
        if (front && !screenFlashWillFire()) screenFlashDiag = "not fired at ${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())}: mode ${store.screenFlash}, drive ${store.drive}, video ${store.videoOn}, scene EV ${"%.1f".format(Locale.US, renderer.sceneEv)}"
        glView.animate().alpha(0.2f).setDuration(60).withEndAction { glView.animate().alpha(1f).setDuration(160).start() }.start()
        val cb = creativeBurst()
        if (cb != null) startNight(cb)
        else if (store.creative == "lc") startComposite()
        else if (store.creative == "multi") {
            // Multiple exposure: an ordinary single frame each press; onShot lays it onto the others.
            if (useRaw && prefs.getBoolean("calLearn", true) && !camera.flashWillFire) grabPreviewForCalibration()
            camera.capture(deviceOrientation, true)
        } else if (store.drive == "burst") {
            burstLeft = store.burstCount
            burstSampled = false
            camera.captureBurst(burstLeft, deviceOrientation)
        } else if (store.drive == "night") startNight()
        else if (screenFlashWillFire()) {
            // The calibration doesn't learn from a screen-lit shot (the preview grab would be the white-lit frame anyway).
            fireScreenFlash { screenLitPending++; camera.capture(deviceOrientation, useRaw, press, screenLit = true) }
        } else {
            // A flash photo isn't lit like the preview: no training pair from it.
            // 1.5.149: the phone's own look isn't developed, so it teaches nothing.
            if (useRaw && !camera.phoneSession && prefs.getBoolean("calLearn", true) && !camera.flashWillFire) grabPreviewForCalibration()
            val raw = useRaw && !rawFull()
            if (useRaw && !raw) flash("No memory for a RAW: this photo is developed from the JPEG")
            viewfinderToGallery(press)
            camera.capture(deviceOrientation, raw, press)
        }
        updateBusy()
    }

    /** 1.5.20: what the live preview showed at the shutter, for the preview calibration (paired with the RAW in onShot). */
    private class PreviewGrab(val at: Long) { @Volatile var bmp: Bitmap? = null }
    private val previewGrabs = java.util.concurrent.ConcurrentLinkedDeque<PreviewGrab>()

    private fun grabPreviewForCalibration() {
        // 1.5.206: only the phone's stream can teach what the phone's stream needs.
        if (renderer.grabCamera != null || renderer.rawInput) return
        val g = PreviewGrab(System.currentTimeMillis())
        previewGrabs.addLast(g)
        renderer.grabCamera = { bmp ->
            val w = 192; val h = maxOf(1, Math.round(w * bmp.height / bmp.width.toFloat()))
            g.bmp = try { Bitmap.createScaledBitmap(bmp, w, h, true) } catch (e: Exception) { null }
            if (g.bmp !== bmp) bmp.recycle()
        }
        glView.requestRender()
    }

    private fun takePreviewGrab(shotAt: Long): Bitmap? {
        while (true) {
            val g = previewGrabs.peekFirst() ?: return null
            previewGrabs.pollFirst()
            // A grab from long before this shot belongs to a shot that never arrived.
            if (shotAt - g.at <= 20_000L) return g.bmp
            g.bmp?.recycle()
        }
    }

    // ---------- night mode (1.1) ----------

    private fun startNight(kind: String = "night") {
        val plan: CameraController.FramePlan? = when (kind) {
            "nd" -> { val st = store.ndStops; val manual = manualShutterNs() != null
                // A chosen shutter speed is kept (each frame = it ÷ the frames); in auto the frames are made as long as the light allows.
                CameraController.FramePlan { e, i, isoMin, _, _, expMax -> if (manual) List(1 shl st) { e to i } else Creative.ndFrames(st, e, i, isoMin, expMax) } }
            "hdr" -> { val fr = store.hdrFrames; val sp = store.hdrSpread
                CameraController.FramePlan { e, i, isoMin, isoMax, expMin, expMax -> Creative.hdrFrames(fr, sp, e, i, isoMin, isoMax, expMin, expMax) } }
            else -> null
        }
        val focus = if (kind == "fs") fsPlan() else null
        if (focus != null && focus.size < 2) { capturing = false; updateBusy(); flash("Focus stack: widen the range on the ruler first"); return }
        val n = when (kind) { "nd" -> 1 shl store.ndStops; "hdr" -> store.hdrFrames; "fs" -> focus!!.size; else -> store.nightFrames }
        // 1.5.164: the Standard camera look, and lenses without RAW: merged from the phone's own pictures.
        val phoneLook = camera.phoneSession && lib.working.phone
        val pictures = phoneLook || (kind != "night" && mergesPictures())
        val evs = if (kind == "hdr") Creative.hdrEvs(store.hdrFrames, store.hdrSpread) else null
        val s = NightSession(
            kind = kind,
            total = n,
            stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()),
            keepFrames = kind == "night" && store.nightKeepFrames,
            // The Standard camera look has no film JPEG to choose against: the merged photo is the one for the gallery.
            gallery = if (kind == "night" && !phoneLook) store.nightGallery else "film",
            recipe = lib.working,
            name = (lib.active?.name ?: "No look") + if (lib.modified) " (edited)" else "",
            lk = look(),
            saveOrig = prefs.getBoolean("keepOriginal", false),
            keepDng = prefs.getBoolean("keepDng", true),
            opts = SaveOptions(
                p3 = prefs.getString("colorSpace", "srgb") == "p3",
                quality = prefs.getInt("jpegQuality", 95),
                calKey = calKey,
                frameRatio = Frames.ratioOf(store.frame),
            ),
            pictures = pictures, evs = evs,
        )
        night = s
        pending++
        flash(when (kind) { "nd" -> "Live ND · keep the phone still"; "hdr" -> "HDR · hold still"; "fs" -> "Focus stack · $n steps · keep still"; else -> "Night · hold still" })
        camera.captureNight(n, deviceOrientation, if (phoneLook) mergesRaw() else useRaw, plan, focus, jpegAll = pictures, evs = evs)
        // If the camera goes away mid-burst (app paused), merge what arrived instead of waiting forever.
        val frameMs = ((resolvedOrMetered()?.first ?: 100_000_000L).coerceAtLeast(if (kind == "fs") 66_666_666L else 33_333_333L) / 1_000_000L) +
            (if (pictures) camera.jpegStallMs else 0L) + (if (evs != null && camInfo?.manualSensor == false) 300L else 0L)
        glView.postDelayed({ if (night === s && !s.complete) { Log.w(TAG, "night: timed out with ${s.arrived}/${s.total}"); s.abort() } }, n * frameMs + 8000L)
        // 1.5.131: the shutter shows how long to hold still: the frames' time plus a little per frame for readout.
        shutterRing?.startHold(n * (frameMs + 12L) + 250L)
        lifecycleScope.launch {
            try {
                val (uri, thumbBmp) = developQueue.withLock { withContext(Dispatchers.Default) { s.run() } }
                if (s.opts.calKey == calKey) renderer.calibration = loadCalibration()
                lastUri = uri; thumbGen++
                thumb.setImageBitmap(thumbBmp)
                thumbCache.clear()
            } catch (t: Throwable) {
                Log.e(TAG, "$kind failed", t)
                Tr.toast(this@MainActivity, (if (kind == "night") "Night" else Creative.label(kind)) + " shot failed: ${t.message}", Toast.LENGTH_LONG).show()
            } finally {
                if (night === s) night = null
                shutterRing?.endHold()
                capturing = false
                pending--
                updateBusy()
                updateCreativeStatus()
            }
        }
    }

    override fun onNightJpeg(index: Int, jpeg: ByteArray?) {
        val s = night ?: return
        s.offerJpeg(index, jpeg)
        nightProgress(s)
    }

    override fun onNightFrame(frame: CameraController.NightFrame) {
        composite?.let { onCompositeFrame(it, frame); return }
        val s = night ?: return
        s.offer(frame)
        nightProgress(s)
    }

    private fun nightProgress(s: NightSession) {
        updateCreativeStatus()
        shutterRing?.holdProgress(s.arrived / s.total.toFloat())
        if (s.complete && !s.told) {
            s.told = true
            shutterRing?.endHold()
            // All frames are in: the phone can move; merging and development go on in the background.
            capturing = false
            if (store.haptics) glView.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            updateBusy()
        }
    }

    /** What developAndSave needs to know about a merged night shot. */
    private class NightOut(
        val stamp: String, val gallery: String, val folder: String,
        val frames: Int, val effective: Float,
        /** Merged RAW samples at the camera's scale, for the DNG (null: no DNG). */
        val dngSamples: ShortArray?,
        /** Merged pixels (JPEG night shots), sensor orientation. */
        val pixels: IntArray?, val pw: Int = 0, val ph: Int = 0,
        /** 1.5.45: DNG name ending (night · nd · multi · hdr) and its white level when it has headroom (HDR). */
        val suffix: String = "night", val dngWhite: Float? = null,
    )

    /**
     * Night mode (1.1): the frames of one press. They are aligned and merged as they arrive (the
     * reference is frame 0, the one with the phone's JPEG), each single frame is written to
     * Documents/Safelight/Night/SPK_<stamp>/ if wanted, and the merged frame is developed like any shot.
     */
    private inner class NightSession(
        val kind: String,
        val total: Int, val stamp: String, val keepFrames: Boolean, val gallery: String,
        val recipe: Recipe, val name: String, val lk: Look, val saveOrig: Boolean, val keepDng: Boolean, val opts: SaveOptions,
        /** 1.5.164: the photo is merged from the phone's own pictures ([RgbMerge]); RAW frames, if any, only make the DNG. */
        val pictures: Boolean = false, val evs: FloatArray? = null,
    ) {
        // The pictures wait on disk until all frames are in: next to the RAW merge there is no room for them.
        private val pics = HashMap<Int, kotlinx.coroutines.Deferred<java.io.File?>>()
        private val products = HashMap<Int, Double>()
        /** JPEGs still to come by themselves ([onNightJpeg]); known once the first frame shows whether there is RAW. */
        private var due = -1
        private val allPics = kotlinx.coroutines.CompletableDeferred<Unit>()
        private var lateJpegs = 0
        var told = false
        /** Everything the camera sends has arrived. */
        val complete get() = arrived >= total && (!pictures || due <= 0)

        fun offerJpeg(index: Int, jpeg: ByteArray?) {
            lateJpegs++
            if (jpeg != null) keepPicture(index, jpeg)
            checkPics()
        }
        private fun keepPicture(index: Int, jpeg: ByteArray) {
            pics[index] = lifecycleScope.async(Dispatchers.IO) {
                try { java.io.File(cacheDir, "merge_${stamp}_$index.jpg").also { it.writeBytes(jpeg) } } catch (e: Exception) { Log.w(TAG, "picture ${index + 1} not kept", e); null }
            }
        }
        private fun checkPics() {
            due = if (split) total - 1 - lateJpegs else 0
            if (complete) allPics.complete(Unit)
        }
        /** RAW and JPEG come apart ([CameraController.captureNight]). */
        private var split = false

        /** The photo from the kept pictures, first frame first. Null: the first one is missing. */
        private suspend fun mergePictures(pics: Map<Int, kotlinx.coroutines.Deferred<java.io.File?>>): RgbMerge? {
            var m: RgbMerge? = null
            try {
                for (i in 0 until total) {
                    val f = pics[i]?.await()
                    val px = f?.let { mergePixels(it.readBytes()) }
                    f?.delete()
                    if (px == null) { if (i == 0) return null else continue }
                    val (p, w, h) = px
                    val product = products[i] ?: evs?.getOrNull(i)?.let { Math.pow(2.0, it.toDouble()) } ?: 0.0
                    val cur = m
                    if (cur == null) m = when (kind) {
                        "nd" -> RgbLightStack(p, w, h, align = true)
                        "hdr" -> RgbHdr(p, w, h, product)
                        "fs" -> RgbFocusStack(p, w, h)
                        else -> RgbNight(p, w, h, lift = recipe.phone)
                    } else if (!cur.add(p, w, h, product)) Log.w(TAG, "$kind: picture ${i + 1} doesn't fit, skipped")
                }
            } finally { for (d in pics.values) try { d.await()?.delete() } catch (_: Exception) {} }
            return m
        }

        private val queue = kotlinx.coroutines.channels.Channel<CameraController.NightFrame>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        var arrived = 0; private set
        val folder = "$NIGHT_DIR/SPK_$stamp"

        /** Frames handed over but not merged yet; Live ND drops frames past [MAX_BACKLOG] instead of filling memory. */
        @Volatile var merged = 0
        var dropped = 0; private set

        fun offer(f: CameraController.NightFrame) {
            arrived++
            if (pictures && !f.failed) {
                if (f.index == 0) split = f.raw != null && total > 1
                val e = f.exposureNs; val i = f.iso
                // A lens that only takes brightness steps: the phone may make up a step in ways it doesn't report.
                if (e != null && i != null && camInfo?.manualSensor != false) products[f.index] = e.toDouble() * i
                f.jpeg?.let { keepPicture(f.index, it) }
                if (f.raw != null) split = total > 1
            }
            checkPics()
            if (kind == "nd" && f.index > 0 && arrived - 1 - merged > MAX_BACKLOG) { dropped++; Log.w(TAG, "nd: frame ${f.index + 1} dropped (merge behind)") }
            else queue.trySend(f)
            if (arrived >= total) queue.close()
        }

        fun abort() { queue.close(); allPics.complete(Unit) }

        suspend fun run(): Pair<Uri, Bitmap> {
            var ref: CameraController.NightFrame? = null
            val early = ArrayList<CameraController.NightFrame>()
            var bayer: RawStack? = null
            var rgb: RgbStack? = null
            if (keepFrames) ensureNomedia()

            suspend fun add(f: CameraController.NightFrame) {
                val r = f.raw
                if (r != null) {
                    val st = bayer ?: return
                    if (!st.add(r, (f.exposureNs ?: 0L).toDouble() * (f.iso ?: 0))) Log.w(TAG, "$kind: frame ${f.index + 1} doesn't fit, skipped")
                } else if (!pictures) {
                    val st = rgb ?: return
                    val px = decodeFrame(f.jpeg ?: return) ?: return
                    st.add(px.first, px.second, px.third)
                }
            }

            for (f in queue) {
                merged++
                if (f.failed) continue
                if (keepFrames) withContext(Dispatchers.IO) { saveFrame(f) }
                if (f.index == 0) {
                    ref = f
                    val r = f.raw
                    if (r != null) bayer = when (kind) {
                        "nd" -> MotionStack(r)
                        "hdr" -> HdrStack(r, (f.exposureNs ?: 1L).toDouble() * (f.iso ?: 100))
                        "fs" -> FocusStack(r)
                        else -> NightRawStack(r)
                    }
                    else if (!pictures) {
                        val px = decodeFrame(f.jpeg ?: continue) ?: continue
                        rgb = RgbStack(px.first, px.second, px.third)
                    }
                    early.forEach { add(it) }; early.clear()
                } else if (ref == null) early += f
                else add(f)
            }
            val rf = ref ?: error("the first frame didn't arrive")
            val jpeg = rf.jpeg ?: error("no JPEG from the first frame")
            val rs = rgb
            val out: NightOut
            val shot: CameraController.Shot
            if (pictures) {
                // The DNG's data first, then the RAW merge is let go: the pictures need the room.
                val merged = bayer?.merged()
                val dng = if (keepDng) bayer?.dngSamples() else null
                val white = bayer?.dngWhite
                bayer = null
                allPics.await()
                val m = mergePictures(withContext(Dispatchers.Main) { HashMap(pics) }) ?: error("the first picture didn't arrive")
                Log.i(TAG, "$kind: ${m.frames} pictures ${m.w}×${m.h}, effective ×${m.effectiveFrames()}, DNG ${dng != null}" + if (m is RgbHdr) ", steps ${m.gains.joinToString { "×%.2f".format(Locale.US, it) }}" else "")
                out = NightOut(stamp, gallery, folder, m.frames, m.effectiveFrames(), dng, m.merged(), m.w, m.h, suffix = kind, dngWhite = white)
                shot = CameraController.Shot(jpeg, merged, if (merged != null) rf.dng?.invoke() else null, rf.rotation, rf.mirror, rf.exposureNs, rf.iso, rf.exposureRatio, decode = rf.decode)
            } else if (bayer != null) {
                val bs = bayer!!
                val merged = bs.merged()
                Log.i(TAG, "$kind: ${bs.frames} RAW frames, effective ×${bs.effectiveFrames()}, dropped $dropped")
                if (dropped > 0) withContext(Dispatchers.Main) { flash("Live ND: ${bs.frames} of $total frames merged (the phone was busy)") }
                out = NightOut(stamp, gallery, folder, bs.frames, bs.effectiveFrames(), if (keepDng) bs.dngSamples() else null, null, suffix = kind, dngWhite = bs.dngWhite)
                shot = CameraController.Shot(jpeg, merged, rf.dng?.invoke(), rf.rotation, rf.mirror, rf.exposureNs, rf.iso, rf.exposureRatio, decode = rf.decode)
            } else if (rs != null) {
                Log.i(TAG, "night: ${rs.frames} JPEG frames, effective ×${rs.effectiveFrames()}, used ${rs.used}")
                out = NightOut(stamp, gallery, folder, rs.frames, rs.effectiveFrames(), null, rs.merged(), rs.w, rs.h)
                shot = CameraController.Shot(jpeg, null, null, rf.rotation, rf.mirror, rf.exposureNs, rf.iso, rf.exposureRatio, decode = rf.decode)
            } else error("nothing to merge")
            bayer = null; rgb = null
            return developAndSave(shot, recipe, name, lk, saveOrig, keepDng, opts, saveSample = true, night = out)
        }

        /** One single frame into the shot's folder: the DNG with RAW, else the phone's JPEG. Never in the gallery. */
        private fun saveFrame(f: CameraController.NightFrame) {
            val base = "SPK_${stamp}_%02d".format(Locale.US, f.index + 1)
            try {
                val r = f.raw
                val mk = f.dng
                if (r != null && mk != null) {
                    mk().use { c -> writeDocument("$base.dng", HIDDEN_MIME, f.rotation, folder) { CameraController.writeDng(c, r, it) } }
                } else if (r == null) {
                    val jp = f.jpeg ?: return
                    val bytes = withOrientation(jp, CameraController.exifOrientation(f.rotation, f.mirror))
                    writeDocument("$base.jpg", HIDDEN_MIME, f.rotation, folder) { it.write(bytes) }
                }
            } catch (e: Exception) { Log.w(TAG, "night frame ${f.index + 1} not saved", e) }
        }

        private fun decodeFrame(jpeg: ByteArray): Triple<IntArray, Int, Int>? {
            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inPreferredColorSpace = SRGB
            }) ?: return null
            val px = IntArray(bmp.width * bmp.height)
            bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            return Triple(px, bmp.width, bmp.height).also { bmp.recycle() }
        }
    }

    /** A .nomedia file keeps galleries out of the night frames folder (made once). */
    private fun ensureNomedia() {
        if (prefs.getBoolean("nightNomedia", false)) return
        try {
            writeDocument(".nomedia", HIDDEN_MIME, 0, NIGHT_DIR) {}
            prefs.edit().putBoolean("nightNomedia", true).apply()
        } catch (e: Exception) { Log.w(TAG, ".nomedia not created", e) }
    }

    private fun uprightBitmap(src: Bitmap, rotation: Int, mirror: Boolean): Bitmap = ShotPicture.upright(src, rotation, mirror)

    private fun xmpFor(recipe: Recipe, lookTitle: String, lk: Look, opts: SaveOptions) = XmpFields(
        engine = VERSION,
        lookName = lookTitle,
        recipe = recipe.encode(),
        shareCode = Recipe.shareCode(lookTitle, recipe),
        frame = opts.cond?.frame ?: store.frame,
        ev = Look.evLabel(lk.ev),
        wb = "warmth ${recipe.warmth}, tint ${recipe.tint}",
    )

    private class SaveOptions(val p3: Boolean, val quality: Int, val calKey: String, val frameRatio: Float = Frames.ratioOf("4:3"),
        /** 1.5.146: a single photo's camera and settings at the shutter; null (merges) = as they are now. */
        val cond: ShotStore.Conditions? = null)

    private fun cropToFrame(src: Bitmap, ratio: Float): Bitmap = ShotPicture.crop(src, ratio)

    private fun outBitmap(pixels: IntArray, w: Int, h: Int, p3: Boolean): Bitmap = ShotPicture.bitmap(pixels, w, h, p3)

    /** The phone's own JPEG doubles as a Lab sample (rotation kept in the name). */
    private fun addLabSample(shot: CameraController.Shot, stamp: String, opts: SaveOptions) {
        try {
            val ev = shot.exposureNs?.let { e -> shot.iso?.let { i ->
                AutoExposure.sceneEv((e / shot.exposureRatio.toDouble().coerceAtLeast(1e-6)).toLong(), i, opts.cond?.fNumber ?: camera.fNumber) + shot.compEv } } ?: Float.NaN
            store.addSample("SPK_${stamp}_r${shot.rotation}${if (shot.mirror) "m" else ""}.jpg", shot.jpeg, ev, shot.decode)
        } catch (e: Exception) { Log.w(TAG, "sample", e) }
    }

    /** One RAW frame through the film ([ShotPicture.raw]): the camera's present state stands in where the shot has none (merges). */
    private suspend fun developRaw(
        raw: RawFrame, shot: CameraController.Shot, recipe: Recipe, lk: Look, dk: Look, lut: Lut, seed: Int, sceneEv: Float, opts: SaveOptions,
        effective: Float, match: Boolean, crystal: Boolean, drop: Boolean,
    ): RawDeveloper.Result = ShotPicture.raw(raw, shot, recipe, lk, dk, lut, seed, sceneEv, opts.p3, opts.cond?.autoWb ?: (awbIndex == 0), sensorTurn(opts), effective, match, crystal, drop)

    /** How bright the scene was (from the metered exposure, before any manual change), EV. */
    private fun sceneEvOf(shot: CameraController.Shot, opts: SaveOptions): Float = ShotPicture.sceneEv(shot, opts.cond?.fNumber ?: camera.fNumber)

    private fun sensorTurn(opts: SaveOptions) = opts.cond?.sensorOrientation ?: camInfo?.sensorOrientation ?: 90

    private fun phoneBitmap(shot: CameraController.Shot, opts: SaveOptions, sample: Int, look: Look): Bitmap =
        ShotPicture.phone(shot, opts.frameRatio, sensorTurn(opts), sample, look)

    /**
     * 1.5.149: the finished photo of the Standard camera look, and its orientation tag: the phone's JPEG byte for byte
     * where the whole frame is kept and no filter is on, else filtered, turned and cut to the frame.
     */
    private fun phoneFile(shot: CameraController.Shot, opts: SaveOptions, look: Look): Pair<ByteArray, Int> {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeByteArray(shot.jpeg, 0, shot.jpeg.size, it) }
        if (shot.gnd == null && shot.diffuse.none { it.on } && !look.responseOn && phoneJpegAsIs(b.outWidth, b.outHeight, opts.frameRatio, shot.mirror)) return shot.jpeg to CameraController.exifOrientation(shot.rotation, false)
        val bm = phoneBitmap(shot, opts, 1, look)
        val out = java.io.ByteArrayOutputStream(8 shl 20)
        check(bm.compress(Bitmap.CompressFormat.JPEG, maxOf(opts.quality, 97), out)) { "JPEG not written" }
        bm.recycle()
        return out.toByteArray() to ExifInterface.ORIENTATION_NORMAL
    }

    private suspend fun developAndSave(
        shot: CameraController.Shot, recipe: Recipe, lookTitle: String, look: Look, saveOrig: Boolean, keepDng: Boolean, opts: SaveOptions, saveSample: Boolean = true,
        night: NightOut? = null, into: ShotStore.Entry? = null,
    ): Pair<Uri, Bitmap> = coroutineScope {
        // 1.5.149: the Standard camera look: the phone's JPEG is the photo. Without one (merges, a JPEG that never came) it
        // is developed plainly, as No look.
        val phone = if (recipe.phone && night == null && shot.jpeg.isNotEmpty()) phoneFile(shot, opts, look) else null
        // 1.5.164: a merge made from the phone's own pictures is the photo as it is.
        val merge = if (recipe.phone) night?.pixels else null
        val lk = if (recipe.phone) recipe.simLook(look.ev).copy(response = look.response, responseAmt = look.responseAmt) else look
        // 1.5.74: merges (night, Live ND, HDR, multi, composite, focus stack) get the filters that are on, as single photos do.
        if (night != null && shot.gnd == null && shot.diffuse.isEmpty()) applyFilters(shot)
        val taken = if (night == null) shot.takenAt else System.currentTimeMillis()
        val stamp = night?.stamp ?: shot.stamp ?: SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(taken))
        // 1.5.19: a queued RAW frame may be parked on disk; bring it back.
        val crystal = opts.cond?.crystal ?: store.crystalGrain(recipe)
        DevelopProgress.start(crystal && phone == null && merge == null && shot.raw != null && night?.pixels == null)
        shot.raw?.take()
        val jpegSpace = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            .also { if (shot.jpeg.isNotEmpty()) BitmapFactory.decodeByteArray(shot.jpeg, 0, shot.jpeg.size, it) }.outColorSpace?.name ?: "unknown"
        prefs.edit().putString("lastJpegColorSpace", jpegSpace).apply()
        val exifOrient = CameraController.exifOrientation(shot.rotation, shot.mirror)
        // Night: exactly one photo goes to the gallery — the film JPEG, or the phone's if chosen; the other stays with the frames.
        val phoneInGallery = night?.gallery == "phone"
        // Side files are written in parallel with development.
        val sideFiles = run {
            async(Dispatchers.IO) {
                var phoneUri: Uri? = null
                if ((saveOrig || phoneInGallery) && shot.jpeg.isNotEmpty()) try {
                    // 1.0.9: the orientation goes into the bytes before the file is published, so galleries draw it upright.
                    val bytes = withOrientation(shot.jpeg, exifOrient)
                    if (night == null || phoneInGallery) phoneUri = saveBytes(bytes, "SPK_${stamp}_phone.jpg", "image/jpeg", shot.rotation, taken)
                    else writeDocument("SPK_${stamp}_phone.jpg", HIDDEN_MIME, shot.rotation, night.folder) { it.write(bytes) }
                } catch (e: Exception) { Log.w(TAG, "phone JPEG not saved", e) }
                if (saveSample && shot.jpeg.isNotEmpty()) addLabSample(shot, stamp, opts)
                shot.dng?.use { creator ->
                    val raw = shot.raw
                    if (keepDng && raw != null) try {
                        val xmp = xmpFor(recipe, lookTitle, lk, opts)
                        val samples = night?.dngSamples
                        if (night != null && samples != null) saveDngAndXmp("SPK_${stamp}_${night.suffix}.dng", xmp, shot.rotation) { CameraController.writeDng(creator, raw.w, raw.h, samples, it, night.dngWhite) }
                        else if (night == null) saveDngAndXmp("SPK_${stamp}.dng", xmp, shot.rotation) { CameraController.writeDng(creator, raw, it) }
                    } catch (e: Exception) { Log.w(TAG, "DNG not saved", e) }
                }
                phoneUri
            }
        }

        val lut = Luts.get(this@MainActivity, recipe.base, opts.p3, recipe.paper)
        val seed = Random.nextInt()
        val raw = shot.raw
        // 1.5.86 (Tom: "at high ISOs the added grain only makes the pic look worse"): the sensor's own noise is grain
        // enough there, so the film grain backs off with the shot's ISO (a merge counts as its lower effective ISO).
        val dk = lk.copy(grain = lk.grain * Look.isoGrain(((shot.iso ?: 100) / (night?.effective ?: 1f)).toFloat(), lk.filmIso))
        val sceneEv = sceneEvOf(shot, opts)
        val nightTag = night?.let { " · night ×${it.frames}" } ?: ""
        val source: String
        var developed: Bitmap = if (phone != null) {
            source = "the phone's JPEG"
            phoneBitmap(shot, opts, 4, look)  // for the thumbnail only
        } else if (merge != null) {
            source = "the phone's JPEGs$nightTag"
            PhoneFilters.apply(merge, night!!.pw, night.ph, shot.gnd, sensorTurn(opts), shot.diffuse, look.response, look.responseAmt)
            cropToFrame(uprightBitmap(outBitmap(merge, night.pw, night.ph, false), shot.rotation, shot.mirror), opts.frameRatio)
        } else if (raw != null && night?.pixels == null) {
            source = "RAW$nightTag"
            // 1.5.47: a multiple exposure, composite or HDR merge doesn't look like its first frame's JPEG (Tom: the first
            // frame came out faint): no flare / exposure matching against it.
            val own = night?.suffix in setOf("multi", "composite", "hdr")
            val res = developRaw(raw, shot, recipe, lk, dk, lut, seed, sceneEv, opts, night?.effective ?: 1f, match = !own, crystal = crystal,
                drop = night == null && !keepDng && shot.dng == null)  // a saved photo: its samples are on disk, its DNG is written
            Log.i(TAG, "RAW developed, film exposure ×${res.norm}")
            if (night == null) learnFlashExposure(shot, res.norm)
            prefs.edit().putString("lastRawDiag", raw.diag + "flare offset ${"%.4f".format(raw.flare)}\nfilm exposure gain ×${"%.2f".format(res.norm)}, white balance warmth ${"%+.2f".format(raw.wbShift)}, scene EV ${"%.1f".format(sceneEv)} → ${"%.1f".format(AutoExposure.dimStops(sceneEv))} stops under grey  (look: ${recipe.encode()}, EV ${Look.evLabel(lk.ev)})").apply()
            // A merged night frame is as clean as a single frame at a lower ISO.
            // 1.3.16: only from shots where the phone's JPEG is a fair reference: not in the dark or at high ISO, where its
            // noise reduction, crushed toe and the RAW's noise make the fit mostly noise.
            // 1.5.20: learned from the live preview at the shutter (CalibrationSet). Shots in the dark or at high ISO are
            // kept but start switched off (Settings › Capture › Development › Preview calibration can switch them on).
            shot.previewGrab?.let { grab ->
                if (night == null) try {
                    learnFromPreview(opts.calKey, res, grab, shot, sceneEv, (shot.iso ?: 0) <= CAL_MAX_ISO && !(sceneEv < CAL_MIN_EV))
                } catch (e: Exception) { Log.w(TAG, "calibration", e) }
                grab.recycle(); shot.previewGrab = null
            }
            val iso = (shot.iso ?: 100) / (night?.effective ?: 1f)
            // 1.5.18: sharpened inside the RAW development (denoised brightness, before grain); only if it had no denoiser.
            if (res.lumaSharpened.not()) Sharpen.apply(res.pixels, res.width, res.height, lk.sharpen * Sharpen.isoScale(iso), lk.sharpenRadius)
            cropToFrame(outBitmap(res.pixels, res.width, res.height, opts.p3), opts.frameRatio) // already upright
        } else {
            source = "JPEG$nightTag"
            DevelopProgress.at(DevelopStep.FILM)
            // Oppo's JPEGs can be Display P3: convert to sRGB on decode, or the LUT
            // (which expects sRGB) sees wrong, washed-out colours.
            val decoded = night?.pixels?.let { px -> outBitmap(px, night.pw, night.ph, false) }
                ?: BitmapFactory.decodeByteArray(shot.jpeg, 0, shot.jpeg.size, BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inPreferredColorSpace = SRGB
                    inMutable = true
                })?.also { bm ->
                    // 1.5.56: the camera's own still NR/sharpening are off for photos without RAW: our denoise instead.
                    if (shot.ownStillNr && bm.isMutable) {
                        val bw = bm.width; val bh = bm.height; val bp = IntArray(bw * bh)
                        bm.getPixels(bp, 0, bw, 0, 0, bw, bh)
                        JpegDenoise.apply(bp, bw, bh, lk.nr)
                        bm.setPixels(bp, 0, bw, 0, 0, bw, bh)
                    }
                } ?: error("Couldn't decode capture")
            val cal = Calibration.parse(prefs.getString(opts.calKey, null))
            val px = Developer.develop(decoded, lut, dk, seed, cal, opts.p3, shot.exposureRatio * shot.meterBias, sceneEv, autoWb = opts.cond?.autoWb ?: (awbIndex == 0), decode = shot.decode ?: CamDecode.SRGB, warmOverride = shot.warm, iso = shot.iso ?: 0,
                gnd = shot.gnd, gndRotation = opts.cond?.sensorOrientation ?: camInfo?.sensorOrientation ?: 90, diffuse = shot.diffuse)
            val w = decoded.width; val h = decoded.height
            decoded.recycle()
            Sharpen.apply(px, w, h, lk.sharpen, lk.sharpenRadius)
            cropToFrame(uprightBitmap(outBitmap(px, w, h, opts.p3), shot.rotation, shot.mirror), opts.frameRatio)
        }

        // 1.5.0: the film border (Settings › Capture › Files), rendered through the same film as the photo.
        val border = opts.cond?.border ?: prefs.getString("filmBorder", FilmBorder.OFF) ?: FilmBorder.OFF
        if (border != FilmBorder.OFF && night == null && phone == null) try {
            val bw = developed.width; val bh = developed.height
            val bpx = IntArray(bw * bh).also { developed.getPixels(it, 0, bw, 0, 0, bw, bh) }
            val osz = FilmBorder.size(border, bw, bh)
            val frameNo = prefs.getInt("filmFrame", 0) % 36 + 1
            prefs.edit().putInt("filmFrame", frameNo).apply()
            val proc = LookProcessor(lut, dk.copy(vignette = 0f, halation = 0f), seed, osz[0], osz[1], null, opts.p3, minOf(bw, bh))
            val scratch = ThreadLocal.withInitial { FloatArray(3) }
            val out = FilmBorder.apply(bpx, bw, bh, border, FilmBorder.label(recipe.base), frameNo, isSlide(recipe.base)) { l, x, y ->
                proc.shade(l, l, l, l, l, l, x, y, scratch.get()!!)
            }
            val framed = outBitmap(out, osz[0], osz[1], opts.p3)
            developed.recycle()
            developed = framed
        } catch (e: Exception) { Log.w(TAG, "film border", e) }
        DevelopProgress.at(DevelopStep.SAVE)
        val filmName = "SPK_${stamp}_${recipe.base}.jpg"
        fun writePhoto(out: java.io.OutputStream) {
            if (phone != null) out.write(phone.first) else check(developed.compress(Bitmap.CompressFormat.JPEG, opts.quality, out)) { "JPEG not written" }
        }
        val turned = phone?.second ?: ExifInterface.ORIENTATION_NORMAL
        val desc = source + if (phone != null || merge != null) "" else if (opts.p3) " · Display P3" else " · sRGB"
        val filmUri = if (night != null && phoneInGallery) {
            // The film JPEG stays with the frames; the phone's JPEG is the gallery photo.
            val u = insertDocument(filmName, HIDDEN_MIME, 0, night.folder)
            try {
                contentResolver.openOutputStream(u)!!.use { developed.compress(Bitmap.CompressFormat.JPEG, opts.quality, it) }
                writeExif(u, shot, recipe, lookTitle, lk, desc, opts)
                contentResolver.update(u, ContentValues().apply { put(MediaStore.Files.FileColumns.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                try { contentResolver.delete(u, null, null) } catch (_: Exception) {}
                throw e
            }
            u
        } else if (into != null) {
            // 1.5.147: the gallery already shows this photo's quick picture. The finished file is made beside it first, so
            // the entry changes in one go and keeps its place (and its favourite mark).
            into.file.outputStream().use { writePhoto(it) }
            try { ExifInterface(into.file).also { fillExif(it, shot, recipe, lookTitle, lk, desc, opts, turned) }.saveAttributes() } catch (e: Exception) { Log.w(TAG, "EXIF copy failed", e) }
            val u = Uri.parse(into.uri)
            fun put(to: Uri) = contentResolver.openOutputStream(to, "wt")!!.use { out -> into.file.inputStream().use { it.copyTo(out, 1 shl 20) } }
            try { put(u); u } catch (e: Exception) {
                // The entry can't be written (any more): the finished photo gets its own, and the quick picture goes.
                Log.w(TAG, "gallery entry not replaced, saving anew", e)
                val n = insertPending(filmName, "image/jpeg", 0, taken)
                try { put(n); finishPending(n) } catch (e2: Exception) { try { contentResolver.delete(n, null, null) } catch (_: Exception) {}; throw e2 }
                try { contentResolver.delete(u, null, null) } catch (e2: Exception) { Log.w(TAG, "quick picture not removed", e2) }
                n
            }
        } else {
            val u = insertPending(filmName, "image/jpeg", 0, taken)
            try {
                contentResolver.openOutputStream(u)!!.use { writePhoto(it) }
                writeExif(u, shot, recipe, lookTitle, lk, desc, opts, turned)
                finishPending(u)
            } catch (e: Exception) {
                try { contentResolver.delete(u, null, null) } catch (_: Exception) {}
                throw e
            }
            u
        }

        val tw = 240
        val thumbBmp = Bitmap.createScaledBitmap(developed, tw, (tw * developed.height / developed.width.toFloat()).toInt(), true)
        developed.recycle()
        val phoneUri = sideFiles.await()
        (if (phoneInGallery) phoneUri ?: filmUri else filmUri) to thumbBmp
    }

    /** 1.5.20: one training pair (live preview at the shutter vs the RAW development), then a refit over the set. */
    /**
     * 1.5.31: the flash plan learns from its results. Development moves every photo by its own meter (res.norm); for
     * ordinary shots that move is about the same each time (kept as a reference). A flash photo moved further down than
     * that was over-exposed by the difference: the next flash plans that much less (and the other way round).
     */
    private fun learnFlashExposure(shot: CameraController.Shot, norm: Float) {
        if (norm <= 0f || Math.abs(shot.exposureRatio - 1f) > 0.01f) return
        val st = (Math.log(norm.toDouble()) / Math.log(2.0)).toFloat()
        if (!shot.flashLit) {
            val ref = if (prefs.contains("rawNormRef")) prefs.getFloat("rawNormRef", 0f) * 0.8f + st * 0.2f else st
            prefs.edit().putFloat("rawNormRef", ref).apply()
            return
        }
        val ref = prefs.getFloat("rawNormRef", 0f)
        val err = (st - ref).coerceIn(-2f, 2f)
        val bias = (prefs.getFloat("flashBias", 0f) + 0.6f * err).coerceIn(-4f, 4f)
        prefs.edit().putFloat("flashBias", bias).apply()
        camera.flashBiasStops = bias
        Log.i(TAG, "flash exposure: off by %+.2f st → plan bias %+.2f st".format(Locale.US, -err, bias))
    }

    private fun learnFromPreview(key: String, res: RawDeveloper.Result, grab: Bitmap, shot: CameraController.Shot, sceneEv: Float, on: Boolean) {
        if (shot.raw?.wbRebalanced == true) { Log.i(TAG, "calibration: skipped, the photo's white balance was corrected from the RAW"); return }
        val rawGrid = CalibrationSet.toGrid(res.block, res.mw, res.mh)
        val gw = grab.width; val gh = grab.height
        val codes = IntArray(gw * gh).also { grab.getPixels(it, 0, gw, 0, 0, gw, gh) }
        val (prev, match, ori) = CalibrationSet.previewGrid(codes, gw, gh, rawGrid)
        if (match < CalibrationSet.MIN_MATCH) { Log.i(TAG, "calibration: preview doesn't match the photo (${"%.2f".format(match)})"); return }
        CalibrationSet.matchLevel(rawGrid, prev)
        val set = CalibrationSet(CalibrationSet.dirFor(filesDir, key))
        // Light colour for the training's "lamps / daylight": blue ÷ red white-balance gain of this photo.
        val wbr = shot.raw?.let { f ->
            val r = f.cfaColor.indexOf(0); val b = f.cfaColor.indexOf(2)
            if (r < 0 || b < 0 || f.gains[r] <= 0f) Float.NaN else f.gains[b] / f.gains[r]
        } ?: Float.NaN
        set.add(shot.stamp ?: shot.takenAt.toString(), prev, rawGrid, grab, shot.takenAt, shot.iso ?: 0, sceneEv, match, wbr, ori)
        if (!on) set.setEnabled(shot.stamp ?: shot.takenAt.toString(), false)
        val (cal, st) = set.train()
        val was = CalibrationSet.Status.parse(prefs.getString(key + "_status", null))?.trained == true
        prefs.edit().putString(key, cal.serialize()).putString(key + "_status", st.serialize()).apply()
        Log.i(TAG, "calibration ($key): ${cal.shots} photos, match ${"%.2f".format(match)}, ${st.lines().joinToString(" | ")}")
        // 1.5.21 (Tom): say when training is done, so a preview that still differs is a real difference.
        if (st.trained && !was) runOnUiThread {
            Tr.toast(this, "Preview training done ✓  If the preview still differs from your photos now, that's a real difference.", Toast.LENGTH_LONG).show()
        }
    }

    /** A pending image in Pictures/Safelight. [rotation] fills the ORIENTATION column galleries read (1.0.9). */
    private fun insertPending(name: String, mime: String, rotation: Int = 0, taken: Long? = null): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Safelight")
            put(MediaStore.Images.Media.IS_PENDING, 1)
            put(MediaStore.Images.Media.ORIENTATION, rotation)
            // Always dated (1.0.9), so every file sorts by when it was taken.
            put(MediaStore.Images.Media.DATE_TAKEN, taken ?: System.currentTimeMillis())
        }
        return contentResolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: error("MediaStore insert failed")
    }

    /** A pending row in MediaStore.Files under Documents/Safelight (RAW and sidecar sit side by side for darktable). */
    private fun insertDocument(name: String, mime: String, rotation: Int = 0, folder: String = "Documents/Safelight"): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Files.FileColumns.DISPLAY_NAME, name)
            put(MediaStore.Files.FileColumns.MIME_TYPE, mime)
            put(MediaStore.Files.FileColumns.RELATIVE_PATH, folder)
            put(MediaStore.Files.FileColumns.IS_PENDING, 1)
            if (rotation != 0) put(MediaStore.MediaColumns.ORIENTATION, rotation)
        }
        return contentResolver.insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values) ?: error("MediaStore insert failed")
    }

    /** Insert into [folder] (Documents/Safelight), write, publish; on any failure remove the half-made row and rethrow. */
    private fun writeDocument(name: String, mime: String, rotation: Int = 0, folder: String = "Documents/Safelight", write: (java.io.OutputStream) -> Unit) {
        val u = insertDocument(name, mime, rotation, folder)
        try {
            contentResolver.openOutputStream(u)!!.use(write)
            contentResolver.update(u, ContentValues().apply { put(MediaStore.Files.FileColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            try { contentResolver.delete(u, null, null) } catch (_: Exception) {}
            throw e
        }
    }

    /**
     * Saves the DNG and its XMP sidecar together in Documents/Safelight. If the media store refuses the DNG
     * there (it may insist on image types living in Pictures), tries a generic type, then falls back to
     * Pictures/Safelight for the DNG; the XMP always goes to Documents.
     */
    private fun saveDngAndXmp(dngName: String, fields: XmpFields, rotation: Int = 0, write: (java.io.OutputStream) -> Unit) {
        var where = "Documents/Safelight"
        try {
            writeDocument(dngName, "image/x-adobe-dng", rotation, write = write)
        } catch (e1: Exception) {
            Log.w(TAG, "DNG into Documents refused, retrying with a generic type", e1)
            try {
                writeDocument(dngName, "application/octet-stream", rotation, write = write)
            } catch (e2: Exception) {
                Log.w(TAG, "DNG into Documents failed, falling back to Pictures/Safelight", e2)
                where = "Pictures/Safelight"
                val u = insertPending(dngName, "image/x-adobe-dng", rotation)
                contentResolver.openOutputStream(u)!!.use(write)
                finishPending(u)
            }
        }
        Log.i(TAG, "DNG saved in $where")
        try {
            val xmp = Xmp.sidecar(fields).toByteArray(Charsets.UTF_8)
            writeDocument("$dngName.xmp", "text/xml") { it.write(xmp) }
        } catch (e: Exception) { Log.w(TAG, "XMP sidecar failed", e) }
    }

    private fun finishPending(uri: Uri) {
        contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
    }

    private fun saveBytes(bytes: ByteArray, name: String, mime: String, rotation: Int = 0, taken: Long? = null): Uri {
        val uri = insertPending(name, mime, rotation, taken)
        try {
            contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
            finishPending(uri)
        } catch (e: Exception) {
            try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            throw e
        }
        return uri
    }

    /** The same JPEG with its EXIF orientation tag set (written through a temporary file), 1.0.9. */
    private fun withOrientation(jpeg: ByteArray, orientation: Int): ByteArray {
        val tmp = java.io.File.createTempFile("orient", ".jpg", cacheDir)
        return try {
            tmp.writeBytes(jpeg)
            ExifInterface(tmp).apply { setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString()); saveAttributes() }
            tmp.readBytes()
        } catch (e: Exception) {
            Log.w(TAG, "orientation tag failed", e); jpeg
        } finally { tmp.delete() }
    }

    private fun fillExif(dst: ExifInterface, shot: CameraController.Shot, recipe: Recipe, title: String, lk: Look, source: String, opts: SaveOptions, orientation: Int = ExifInterface.ORIENTATION_NORMAL) {
        val src = if (shot.jpeg.isEmpty()) null else ExifInterface(ByteArrayInputStream(shot.jpeg))
        if (src != null) for (tag in COPY_TAGS) src.getAttribute(tag)?.let { dst.setAttribute(tag, it) }
        else {
            val at = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(shot.takenAt))
            dst.setAttribute(ExifInterface.TAG_DATETIME, at); dst.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, at)
            dst.setAttribute(ExifInterface.TAG_MAKE, android.os.Build.MANUFACTURER); dst.setAttribute(ExifInterface.TAG_MODEL, android.os.Build.MODEL)
            opts.cond?.let { dst.setAttribute(ExifInterface.TAG_F_NUMBER, it.fNumber.toString()) }
        }
        shot.exposureNs?.let { dst.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (it / 1e9).toString()) }
        shot.iso?.let { dst.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it.toString()) }
        dst.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
        dst.setAttribute(ExifInterface.TAG_SOFTWARE, "Safelight $VERSION (spektrafilm 0.3.4 film data)")
        val base = baseById(recipe.base)
        val desc = "$title · base ${base.name} · from $source · EV ${Look.evLabel(lk.ev)} · WB ${opts.cond?.wbName ?: wbLabel()} · " +
            "${if (neutral && !recipe.phone) "neutral pipeline" else "phone rendering"} · ${Recipe.shareCode(title, recipe)}" +
            if (base.film) " — simulated with spektrafilm by Andrea Volpato (CC BY-SA 4.0)" else ""
        dst.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, desc)
    }

    private fun writeExif(uri: Uri, shot: CameraController.Shot, recipe: Recipe, title: String, lk: Look, source: String, opts: SaveOptions, orientation: Int = ExifInterface.ORIENTATION_NORMAL) {
        try {
            contentResolver.openFileDescriptor(uri, "rw")!!.use { pfd ->
                val dst = ExifInterface(pfd.fileDescriptor)
                fillExif(dst, shot, recipe, title, lk, source, opts, orientation)
                dst.saveAttributes()
            }
        } catch (e: Exception) {
            Log.w(TAG, "EXIF copy failed", e)
        }
    }

    companion object {
        /** Settings that change development everywhere (preview, photo, Lab); read on resume. */
        fun applyProcessingPrefs(p: android.content.SharedPreferences) {
            // 1.3.17: "Dim scenes" and "Bright areas" are no longer settings. Old stored values ("Lift to mid-grey",
            // "Let them glow") silently undid the exposure fixes on Tom's phone, so they are dropped and both stay on.
            if (p.contains("dimScenes") || p.contains("protectHighlights")) p.edit().remove("dimScenes").remove("protectHighlights").apply()
            AutoExposure.keepDimScenesDim = true
            // 1.5.53 (Tom): Natural is the auto white balance by default; once, move anyone left on another choice to it.
            if (!p.getBoolean("awbNatural1553", false)) p.edit().putString("autoWb", "natural").putBoolean("awbNatural1553", true).apply()
            AutoExposure.protectHighlights = true
            // 1.5.206 (Tom, 1 Jan: the viewfinder shouldn't rely on the RAW): Light for everyone, once; RAW sensor can be chosen again.
            if (!p.getBoolean("lightView15206", false)) p.edit().putString("viewfinder", "phone").putBoolean("lightView15206", true).apply()
            AutoWb.strength = AutoWb.STRENGTHS.firstOrNull { it.first == p.getString("autoWb", "natural") }?.second ?: 0.6f
            RawDeveloper.shadingLumaOnly = p.getString("lensColour", "camera") == "luma"
            Luts.finish = Luts.finishFrom(p)
            FilmHues.mode = FilmHues.from(p)
            Look.grainAuto = p.getBoolean("grainAuto", true)
        }

        private const val TAG = "SpektraCam"
        /** The diagnostics panel (1.3.4) is reachable only when this is true. */
        const val DIAG_MENU = false
        // 1.5.17 (Tom: saved photos, developed from RAW, now look very different from the live view): the preview learns
        // from more of the RAW photos (ISO ≤ 3200, scene EV ≥ 1; was ≤ 1600 and ≥ 4, so indoor shots never taught it).
        const val CAL_MAX_ISO = 3200
        const val CAL_MIN_EV = 1f
        /** 1.3.16: the preview meter's latest decision, for Camera info. */
        @Volatile var liveDiag: String = "—"
        /** 1.5.39: the front screen flash's last decision (Camera info). */
        @Volatile var screenFlashDiag: String = "not used yet"
        /** 1.4.2: who sets the white balance, and its live state (Camera info). */
        @Volatile var wbLive: String = "—"

        /**
         * 1.4.2, diagnostics: the darkest fifth of a frame (by luminance): mean R, G, B codes and the 2nd percentile per
         * channel, and the same for the brightest quarter. Shows whether the darks carry a colour the rest doesn't.
         */
        fun darkStats(bm: android.graphics.Bitmap): String {
            val w = bm.width; val h = bm.height
            val px = IntArray(w * h); bm.getPixels(px, 0, w, 0, 0, w, h)
            val lum = FloatArray(px.size) { val p = px[it]; 0.2126f * ((p shr 16) and 255) + 0.7152f * ((p shr 8) and 255) + 0.0722f * (p and 255) }
            val order = lum.indices.sortedBy { lum[it] }
            fun mean(ids: List<Int>): String {
                var r = 0.0; var g = 0.0; var b = 0.0
                for (i in ids) { val p = px[i]; r += (p shr 16) and 255; g += (p shr 8) and 255; b += p and 255 }
                val n = ids.size.coerceAtLeast(1)
                return "%.1f/%.1f/%.1f".format(java.util.Locale.US, r / n, g / n, b / n)
            }
            val dark = order.subList(0, order.size / 5); val light = order.subList(order.size * 3 / 4, order.size)
            val p2 = (0..2).map { c -> val v = px.map { (it shr (16 - 8 * c)) and 255 }.sorted(); v[v.size / 50] }
            return "darkest 20 % mean R/G/B ${mean(dark)} · brightest 25 % ${mean(light)} · 2nd percentile ${p2.joinToString("/")}"
        }
        /** From the build itself (1.5.203): written by hand, it had stayed at 1.5.196. */
        val VERSION: String get() = BuildConfig.VERSION_NAME
        private val EXPOSURE_IDS = listOf("ev", "shutter", "iso")
        /** Night mode: one folder per shot in here, kept out of galleries. */
        const val NIGHT_DIR = "Documents/Safelight/Night"
        /** 1.5.149: a look for QR codes this often, and how long a code stays offered after it left the view. */
        const val QR_EVERY_MS = 400L
        const val QR_KEEP_MS = 8000L
        /** A code closed with ✕ is offered again once it has been out of view this long. */
        const val QR_CLOSED_MS = 3000L
        /** Files that must not show up as photos: a generic type keeps MediaStore from listing them as images. */
        const val HIDDEN_MIME = "application/octet-stream"
        /** Height of one row of the tray's list layout (48dp row + 6dp gap). */
        private const val LIST_ROW_DP = 54f
        /** Shots allowed to wait for development (each holds a 25 MB RAW copy). */
        /** 1.5.19: was 2. Queued RAW frames wait on disk, so more shots can wait (Tom: shoot again right away). */
        private const val IN_BIN = ComputerLink.IN_BIN
        private const val GONE = ComputerLink.GONE
        /** 1.5.147: the quick gallery picture has half the photo's width and height. */
        /** 1.5.194: no touch, key or photo for this long: the camera rests. */
        /** 1.5.195: no touch and no turning of the phone for this long: half the viewfinder frames. */
        private const val SLOW_VIEW_MS = 5_000L
        /** Turning faster than this (rad/s, ~12°/s) is framing, not hand shake. */
        private const val TURN = 0.2f
        /** 1.5.45 Live ND: frames waiting to be merged before further ones are dropped (each ~24 MB). */
        private const val MAX_BACKLOG = 8
        /** A control the picked look has no use for. */
        private const val TILE_OFF_ALPHA = 0.38f
        /** 1.5.26: screen flash Auto fires below this scene EV; the screen stays white this long before the shot. */
        const val SCREEN_FLASH_EV = 6f
        const val SCREEN_FLASH_SETTLE_MS = 600L
        /** 1.5.40: how long a tap lights the screen. */
        const val SCREEN_PREFLASH_MS = 700L
        private val SRGB: ColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        private val P3: ColorSpace = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)

        private val MENU_ICON = mapOf(
            "quick" to R.drawable.ic_m_quick, "quick2" to R.drawable.ic_m_quick, "looks" to R.drawable.ic_m_looks, "recipe" to R.drawable.ic_m_looks, "base" to R.drawable.ic_m_looks, "wb" to R.drawable.ic_m_wb,
            "exp" to R.drawable.ic_m_exp, "focus" to R.drawable.ic_m_single, "drive" to R.drawable.ic_m_drive, "frame" to R.drawable.ic_m_frame,
            "display" to R.drawable.ic_m_display, "format" to R.drawable.ic_m_format, "creative" to R.drawable.ic_m_creative,
        )
        private val PIN_SHORT = mapOf("shutter" to "S", "iso" to "ISO", "wb" to "WB", "look" to "LOOK", "strength" to "STR", "ael" to "AE", "afl" to "AF")
        private val PAD_SHORT = mapOf("quick" to "Q", "quick2" to "Q2", "eyeaf" to "EYE", "faceaf" to "FACE", "looks" to "LOOK", "recipe" to "RCP", "wb" to "WB", "exp" to "EXP", "base" to "BASE",
            "focus" to "FOC", "drive" to "DRV", "creative" to "CRTV", "frame" to "FRM", "display" to "DSP", "format" to "FMT",
            "lock" to "AE·AF", "ael" to "AE-L", "afl" to "AF-L", "flip" to "FLIP", "lens" to "LENS", "timer" to "TMR", "raw" to "RAW",
            "next" to "NEXT", "prev" to "PREV", "nexttype" to "TYPE+", "prevtype" to "TYPE−", "nolook" to "NONE", "compare" to "CMP",
            "grid" to "GRID", "level" to "LVL", "histogram" to "HIST", "clipping" to "CLIP", "peaking" to "PEAK",
            "lab" to "LAB", "reset" to "RST")

        /** Label → Camera2 CONTROL_AWB_MODE. */
        val AWB_MODES = listOf(
            "Auto" to 1, "Daylight" to 5, "Cloudy" to 6, "Shade" to 8, "Tungsten" to 2, "Fluorescent" to 3,
            // 1.5.85 (Tom): Kelvin and tint (our own gains, CameraController.manualWb).
            "Custom" to -1,
        )
        const val CUSTOM_WB = 6
        /** 1.5.89 (Tom): Auto and Custom first, then the presets from warm to cool. */
        val WB_ORDER = listOf(0, CUSTOM_WB, 4, 5, 1, 2, 3)

        fun fmtShutter(ns: Long): String {
            val s = ns / 1e9
            return if (s >= 0.3) (if (s >= 10) "%.0f\"" else "%.1f\"").format(Locale.US, s).replace(".0\"", "\"") else "1/${Math.round(1 / s)}"
        }

        /** Third-stop shutter speeds, labelled the way cameras do. */
        val SHUTTERS: List<Pair<String, Long>> = listOf(
            "1/8000" to 1 / 8000.0, "1/6400" to 1 / 6400.0, "1/5000" to 1 / 5000.0, "1/4000" to 1 / 4000.0, "1/3200" to 1 / 3200.0,
            "1/2500" to 1 / 2500.0, "1/2000" to 1 / 2000.0, "1/1600" to 1 / 1600.0, "1/1250" to 1 / 1250.0, "1/1000" to 1 / 1000.0,
            "1/800" to 1 / 800.0, "1/640" to 1 / 640.0, "1/500" to 1 / 500.0, "1/400" to 1 / 400.0, "1/320" to 1 / 320.0,
            "1/250" to 1 / 250.0, "1/200" to 1 / 200.0, "1/160" to 1 / 160.0, "1/125" to 1 / 125.0, "1/100" to 1 / 100.0,
            "1/80" to 1 / 80.0, "1/60" to 1 / 60.0, "1/50" to 1 / 50.0, "1/40" to 1 / 40.0, "1/30" to 1 / 30.0,
            "1/25" to 1 / 25.0, "1/20" to 1 / 20.0, "1/15" to 1 / 15.0, "1/13" to 1 / 13.0, "1/10" to 1 / 10.0,
            "1/8" to 1 / 8.0, "1/6" to 1 / 6.0, "1/5" to 1 / 5.0, "1/4" to 1 / 4.0, "0.3\"" to 0.3, "0.4\"" to 0.4,
            "0.5\"" to 0.5, "0.6\"" to 0.6, "0.8\"" to 0.8, "1\"" to 1.0, "1.3\"" to 1.3, "1.6\"" to 1.6, "2\"" to 2.0,
            "2.5\"" to 2.5, "3.2\"" to 3.2, "4\"" to 4.0, "5\"" to 5.0, "6\"" to 6.0, "8\"" to 8.0, "10\"" to 10.0,
            "13\"" to 13.0, "15\"" to 15.0, "20\"" to 20.0, "25\"" to 25.0, "30\"" to 30.0,
        ).map { (l, s) -> l to (s * 1e9).toLong() }

        val ISOS = listOf(100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400)

        private val COPY_TAGS = listOf(
            ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
            ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL,
            ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_APERTURE_VALUE, ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
            ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_FLASH, ExifInterface.TAG_METERING_MODE,
            ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF,
            ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF,
        )
    }
}
