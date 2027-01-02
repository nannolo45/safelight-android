package dev.spektracam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.exifinterface.media.ExifInterface
import java.nio.ByteOrder
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Camera2 wrapper: one preview stream (into the film shader) plus full-resolution JPEG and RAW
 * readers. Handles manual ISO / shutter (with preview compensation), tap-to-focus and capture.
 */
class CameraController(private val context: Context, private val listener: Listener) {

    interface Listener {
        fun onPreviewSize(width: Int, height: Int)
        fun onOpened(info: Info)
        /** Auto-exposure values while AE runs (main thread). */
        fun onMetered(exposureNs: Long, iso: Int)
        /** Extra linear gain the preview shader must apply (manual exposures longer than a preview frame). */
        fun onPreviewGain(gain: Float)
        fun onShot(shot: Shot)
        /** 1.5.19: a single shot's exposure has ended (main thread); its images arrive later through [onShot]. */
        fun onExposureDone() {}
        fun onError(message: String)
        /** Whether the camera honours the neutral (plain sRGB) tone curve; reported once per open. */
        fun onNeutralStatus(requested: Boolean, honoured: Boolean, detail: String)
        /** The tapped focus region was dropped (8 s timeout, unlock, focus mode change): autofocus targets the centre again. */
        fun onFocusReset() {}
        /** 1.5.115: the live picture comes from the RAW viewfinder (true) or the phone's preview stream (false). */
        fun onRawViewfinder(on: Boolean) {}
        /** 1.5.122: the session has to be set up again (RAW video refused: the phone's stream next time). */
        fun onReopen() {}
        /** Faces found by the camera (main thread, ~15/s while face AF is on): rectangles (u0, v0, u1, v1) in the upright preview. */
        fun onFaces(faces: List<FloatArray>) {}
        /** One frame of a night burst (main thread), in capture order. A frame that failed arrives with neither raw nor jpeg. */
        fun onNightFrame(frame: NightFrame) {}
        /** 1.5.164: the phone's JPEG of frame [index] (1…) of a burst that also takes RAW; null: it was lost. */
        fun onNightJpeg(index: Int, jpeg: ByteArray?) {}
    }

    /**
     * Night mode (1.1): one frame of a burst taken with fixed exposure. Frame 0 (the reference) carries
     * the phone's JPEG; with RAW every frame carries its samples, without RAW every frame is a JPEG.
     * [dng] makes a DngCreator for this frame's metadata (the caller closes it); null without RAW.
     */
    class NightFrame(
        val index: Int,
        val total: Int,
        val jpeg: ByteArray?,
        val raw: RawFrame?,
        val dng: (() -> DngCreator)?,
        val rotation: Int,
        val mirror: Boolean,
        val exposureNs: Long?,
        val iso: Int?,
        val exposureRatio: Float,
        /** 1.3.6: inverse of the tone curve the camera reported for this frame. */
        val decode: CamDecode? = null,
    ) {
        val failed get() = jpeg == null && raw == null
    }

    class Info(
        val rawAvailable: Boolean,
        val isoRange: IntArray,
        val exposureRange: LongArray,
        val sensorOrientation: Int,
        val front: Boolean,
        /** Closest focus in dioptres (LENS_INFO_MINIMUM_FOCUS_DISTANCE); 0 = fixed focus, no manual focus. */
        val minFocusDiopters: Float = 0f,
        /** CONTROL_MAX_REGIONS_AE: how many metering regions the camera accepts (0 = none). */
        val maxAeRegions: Int = 0,
        /** Best STATISTICS_FACE_DETECT_MODE the camera offers: 0 = none, 1 = simple, 2 = full. */
        val faceDetectMode: Int = 0,
        /** 1.5.71: MANUAL_SENSOR: shutter and ISO can be set (our own AE and manual exposure need it). */
        val manualSensor: Boolean = true,
        /** 1.5.71: the lens in use ([Lenses.Lens.key]), or "" for the side's first camera. */
        val lensKey: String = "",
    ) {
        fun withoutRaw(faceDetectMode: Int = this.faceDetectMode) =
            Info(false, isoRange, exposureRange, sensorOrientation, front, minFocusDiopters, maxAeRegions, faceDetectMode, manualSensor, lensKey)
    }

    /**
     * A finished capture. [raw]/[dng] are null when RAW wasn't requested or available.
     * [dng] is ready to write the RAW data with writeDng(); the caller must close() it.
     */
    class Shot(
        /** The phone's JPEG; empty if the camera never sent it (1.5.146: a RAW photo develops without it). */
        jpeg: ByteArray,
        val raw: RawFrame?,
        val dng: DngCreator?,
        val rotation: Int,
        val mirror: Boolean,
        val exposureNs: Long?,
        val iso: Int?,
        /** (manual exposure × ISO) / metered; 1 in auto. Film exposure follows it. */
        val exposureRatio: Float = 1f,
        /** Exposure compensation the camera applied (the highlight guard's), EV: the scene is that much brighter than exposure and ISO say. */
        val compEv: Float = 0f,
        /** 1.3.6: the inverse of the tone curve the camera reported for this photo (null: not reported → sRGB). */
        val decode: CamDecode? = null,
        /** 1.5.19: when the shot reached the app (development may come much later, in the queue). */
        val takenAt: Long = System.currentTimeMillis(),
    ) {
        /** 1.4.1: the preview's white balance correction (AutoWb) when the shutter was pressed; set by the activity. */
        @Volatile var warm: Float? = null
        /** 1.5.56: taken with the camera's still NR at its lightest and no sharpening ([JpegDenoise] runs instead). */
        @Volatile var ownStillNr = false
        /** 1.5.7: centre/spot metering's shift from the whole-frame meter on screen (FilmRenderer.meterBias); set by the activity. */
        @Volatile var meterBias: Float = 1f
        var jpeg: ByteArray = jpeg
            private set
        /** 1.5.146: it is saved ([ShotStore]) and will be read back for development: free its images. */
        fun release() { jpeg = ByteArray(0); raw?.drop() }
        /** 1.5.146: which shutter press took it ([capture]'s press), 0 = not told. */
        @Volatile var press = 0L
        /** 1.5.19: file stamp, unique even for shots within the same second; set by the activity. */
        @Volatile var stamp: String? = null
        /** 1.5.20: the live preview (camera codes, upright, small) when the shutter was pressed; set by the activity. */
        @Volatile var previewGrab: android.graphics.Bitmap? = null
        /** 1.5.27: the flash lit it: its white balance is measured on the photo, not taken from the preview. */
        @Volatile var flashLit: Boolean = false
        /** 1.5.173: lit by the front screen flash and given the screen's white balance (no further estimate). */
        @Volatile var screenWb: Boolean = false
        /** 1.5.48: graduated ND to develop with (null = none). */
        @Volatile var gnd: Gnd? = null
        /** 1.5.72: bloom / mist filter to develop with (null = none). */
        @Volatile var diffuse: List<Diffuse> = emptyList()
    }

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    // All camera work is serialised on one long-lived thread, so open/close can never race.
    private val thread = HandlerThread("camera").also { it.start() }
    private val handler: Handler? = Handler(thread.looper)
    private val executor: Executor? = Executor { handler!!.post(it) }
    private val main = Handler(context.mainLooper)
    private var generation = 0
    private var rawWanted = true

    private var device: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    private var chars: CameraCharacteristics? = null
    /** 1.5.124: focal length over the sensor's long side (for the gyro stabiliser's projection); 0 = unknown. */
    val focalOverLong: Float get() {
        val c = chars ?: return 0f
        val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return 0f
        val ps = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0f
        return f / maxOf(ps.width, ps.height)
    }
    private var previewSurface: Surface? = null
    @Volatile private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var rawInSession = false

    // ---------- 1.5.115: RAW viewfinder ([RawViewfinder]) ----------
    /** Settings › Photo › Viewfinder = RAW (default): the live picture is developed from the sensor's RAW stream. */
    @Volatile var rawViewWanted = true
    /** 1.5.122: film video from the RAW stream (pref videoSource "raw" | "phone"); off for this camera once refused. */
    @Volatile var rawVideoWanted = true
    @Volatile private var rawVideoRefused = false
    /** The RAW viewfinder of this session (back camera, photo mode, RAW available); null = the phone's preview stream. */
    @Volatile var rawView: RawViewfinder? = null
        private set
    /** Why the RAW viewfinder couldn't start last time (Camera info). */
    @Volatile var rawViewError: String? = null
        private set
    /** The phone's preview stream, unused while the RAW viewfinder draws (the camera still needs a preview output). */
    private var idleReader: ImageReader? = null
    /** Still RAW frames by sensor timestamp (from onCaptureStarted), so the shared RAW reader can tell them from the stream's. */
    private val stillTs = HashSet<Long>()
    /** Still requests with a RAW target whose start hasn't been reported yet. */
    private var stillAwaiting = 0
    /** Frames that arrived while a still's start was still unknown (camera thread). */
    private val heldRaw = ArrayList<android.media.Image>()
    /** Who takes still RAW frames now. */
    private var rawStill: ((android.media.Image) -> Unit)? = null

    /** Sets who receives still RAW images (null = nobody). With the RAW viewfinder the reader's listener stays the router. */
    private fun setRawStill(r: ImageReader?, l: ((android.media.Image) -> Unit)?, h: Handler?) {
        if (r == null) return
        rawStill = l
        if (rawShared) return
        r.setOnImageAvailableListener(if (l == null) null else ImageReader.OnImageAvailableListener { rd ->
            while (true) { val img = try { rd.acquireNextImage() } catch (e: Exception) { null } ?: break; l(img) }
        }, h)
    }

    private val rawRouter = ImageReader.OnImageAvailableListener { rd ->
        while (true) { val img = try { rd.acquireNextImage() } catch (e: Exception) { null } ?: break; routeRaw(img) }
    }

    private fun routeRaw(img: android.media.Image) {
        val ts = img.timestamp
        if (ts == matchTs) { matchImg?.close(); matchImg = img; finishMatch(); return }
        if (stillTs.remove(ts)) { val l = rawStill; if (l != null) l(img) else img.close(); return }
        if (stillAwaiting > 0) {
            heldRaw += img
            // The reader holds 8: give the oldest to the viewfinder rather than stall the camera.
            if (heldRaw.size > 3) passToView(heldRaw.removeAt(0))
            return
        }
        passToView(img)
    }

    private fun passToView(img: android.media.Image) { val v = rawView; if (v != null && (!delivered.pending || settingUp)) v.onImage(img) else img.close() }

    /** A still request with a RAW target was submitted (camera thread). */
    private fun stillSubmitted(n: Int = 1) { if (rawShared) stillAwaiting += n }
    /** Its exposure started at [ts]: frames held meanwhile are sorted out. */
    private fun stillStarted(ts: Long) {
        if (!rawShared) return
        stillTs += ts
        if (stillTs.size > 64) stillTs.clear()
        stillAwaiting = (stillAwaiting - 1).coerceAtLeast(0)
        val held = ArrayList(heldRaw); heldRaw.clear()
        for (img in held) routeRaw(img)
    }
    private fun stillLost() {
        if (!rawShared) return
        stillAwaiting = (stillAwaiting - 1).coerceAtLeast(0)
        if (stillAwaiting == 0) { val held = ArrayList(heldRaw); heldRaw.clear(); for (img in held) passToView(img) }
    }

    // ---------- 1.5.206: the light viewfinder (Tom, 1 Jan: not from the RAW, but close to the photo) ----------
    /** Who compares the phone's stream with the RAW ([ViewMatcher]). All on the camera thread. */
    interface MatchSink {
        /** The frame taken at [ts] comes as both: keep the phone's picture of it. */
        fun started(ts: Long)
        /** Its RAW, averaged onto the grid ([RawGrid]). */
        fun raw(ts: Long, grid: FloatArray)
    }
    @Volatile var matchSink: MatchSink? = null
    /** The live picture is the phone's stream, and now and then a RAW frame comes with it to compare. */
    @Volatile var matching = false
        private set
    /** Milliseconds between two comparisons. */
    @Volatile var matchEvery = 0L
    /** One RAW reader serves stills and the live picture: [rawRouter] sorts its frames. */
    private val rawShared get() = rawView != null || matching
    private var matchNext = 0L
    private var matchAsked = 0L
    private var matchTs = -1L
    private var matchMeta: RawMeta? = null
    private var matchImg: android.media.Image? = null
    private var matchReader: RawMeta.Reader? = null
    private var matchCfa = IntArray(4)
    /** What went wrong first, for Camera info. */
    @Volatile var matchError: String? = null
        private set

    private fun dropMatch() {
        try { matchImg?.close() } catch (_: Exception) {}
        matchImg = null; matchMeta = null; matchTs = -1L; matchAsked = 0L
    }

    /** After every preview frame: asks for the next one as RAW too when it is time. Photos come first. */
    private fun askMatch() {
        if (testNoMatch || !matching || !rawInSession || video != null || matchSink == null) return
        val now = android.os.SystemClock.uptimeMillis()
        if (matchAsked != 0L) { if (now - matchAsked < MATCH_WAIT_MS) return; dropMatch(); matchNext = now + MATCH_WAIT_MS; return }
        if (now < matchNext || inFlight.isNotEmpty() || settingUp || stillAwaiting > 0 || heldRaw.isNotEmpty() || delivered.pending || torchMetering) return
        val s = session ?: return; val cd = device ?: return; val rr = rawReader ?: return
        try {
            val b = previewRequest(cd, null)
            b.addTarget(rr.surface)
            b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            matchAsked = now
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(ss: CameraCaptureSession, req: CaptureRequest, timestamp: Long, frameNumber: Long) {
                    if (ss !== session || matchAsked != now) return
                    matchTs = timestamp; matchSink?.started(timestamp)
                }
                override fun onCaptureCompleted(ss: CameraCaptureSession, req: CaptureRequest, result: TotalCaptureResult) {
                    if (ss !== session) return
                    // It is an ordinary frame of the live picture as well.
                    previewCallback.onCaptureCompleted(ss, req, result)
                    if (matchAsked != now) return
                    try { matchMeta = matchReader?.read(result) } catch (t: Throwable) { if (matchError == null) matchError = "colour data: ${t.message}" }
                    if (matchMeta == null) { dropMatch(); matchNext = now + MATCH_WAIT_MS } else finishMatch()
                }
                override fun onCaptureFailed(ss: CameraCaptureSession, req: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
                    if (matchAsked != now) return
                    if (matchError == null) matchError = "frame failed (${failure.reason})"
                    dropMatch(); matchNext = now + MATCH_WAIT_MS
                }
            }, handler)
        } catch (e: Exception) {
            Log.w(TAG, "RAW frame for the light viewfinder", e)
            if (matchError == null) matchError = e.toString()
            dropMatch(); matchNext = now + MATCH_WAIT_MS
        }
    }

    private fun finishMatch() {
        val img = matchImg ?: return; val meta = matchMeta ?: return; val ts = matchTs
        try {
            val p = img.planes[0]
            val grid = RawGrid.sample(p.buffer.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer(), img.width, img.height, p.rowStride / 2, meta, matchCfa, sensorOrientation, front)
            matchSink?.raw(ts, grid)
        } catch (t: Throwable) { Log.w(TAG, "RAW grid", t); if (matchError == null) matchError = "grid: $t" }
        dropMatch()
        matchNext = android.os.SystemClock.uptimeMillis() + matchEvery
    }

    private var front = false
    private var sensorOrientation = 90
    /** 1.5.125: sensor orientation, rolling-shutter skew (first to last row) and exposure of the latest frame. */
    val sensorDegrees: Int get() = sensorOrientation
    @Volatile var rsSkewNs = 0L
    /** 1.5.125: the stabiliser of the current recording, kept up to date with readout and exposure. */
    @Volatile var gyro: GyroStab? = null
    @Volatile var lastExposureNs = 0L

    // Manual exposure: null = auto for that value.
    /**
     * Neutral pipeline: ask the ISP for a plain sRGB tone curve (no vendor contrast / shadow lift),
     * on preview and stills, so the preview renders like RAW development.
     */
    @Volatile var neutral: Boolean = true
        set(v) { field = v; statusReported = false; handler?.post { updateRepeating() } }
    @Volatile private var statusReported = false
    private var tonemapModes = intArrayOf()
    private var maxCurvePoints = 0

    // ---------- flash (1.2.0) ----------

    /** off · auto · on · torch. Photos: auto/on fire the flash (after a metering pre-flash); torch is a steady light (photo and video). */
    @Volatile var flashMode = "off"
        set(v) { field = v; handler?.post { flashLocked = false; updateRepeating() } }
    /** 1.5.14 (Tom): with the flash on Auto or On, a tap fires the metering pre-flash once and holds its reading for the shot. */
    @Volatile var tapPreflash = true
    /** A tap's pre-flash has run: AE is locked on its flash exposure and the shot skips its own pre-flash. */
    @Volatile private var flashLocked = false
    /** Whether that pre-flash said the flash fires (Auto); On always fires. */
    @Volatile private var flashLockedFire = false
    private val FLASH_LOCK_TOKEN = Any()
    /** This camera has a flash unit (the front camera usually doesn't). */
    // 1.5.37 (Tom: the front flash didn't work): his phone's front camera says it has a flash unit (the phone's own
    // camera lights the screen for it); there's no LED. The front camera always uses Safelight's screen flash.
    val hasFlash get() = !front && chars?.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
    /** Last CONTROL_AE_STATE from the preview: FLASH_REQUIRED (4) means "auto" will fire. */
    @Volatile var lastAeState = 0
        private set
    /** The flash will fire for the next photo (for the badge / shutter). */
    val flashWillFire get() = hasFlash && video == null && (flashMode == "on" || (flashMode == "auto" && (
        if (ownFlash) ambientEv().let { !it.isNaN() && it < OwnFlash.AUTO_EV }
        else if (flashLocked) flashLockedFire else lastAeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED)))

    // ---------- 1.5.27: our own flash exposure ([OwnFlash]) ----------
    /** Our own AE runs: the flash photo is planned by us (shutter, ISO, a flash pulse in the same request). */
    private val ownFlash get() = paeTracking
    /** The room's scene EV from the preview's exposure (as the activity's sceneEv). */
    private fun ambientEv(): Float = AutoExposure.sceneEv(lastMeteredExp, lastMeteredIso, fNumber) + compEv
    /** A tap's pre-flash: the torch's light on this scene (rate, see [OwnFlash]) and when it was measured. */
    private class TorchReading(val rate: Double, val at: Long, val ambProduct: Double, val roomGains: FloatArray?, val led: FloatArray?,
                               val room: FloatArray? = null, val aim: FloatArray? = null)
    /** 1.5.196: where the phone points while a pre-flash reading is kept ([Aim]). */
    private val aim by lazy { Aim(context) }
    @Volatile private var torchReading: TorchReading? = null
    /**
     * 1.5.65: the pre-flash reading, if it still fits the scene ([FlashWb.stillValid]: same brightness and room white
     * balance, at most 2 min old). Then the flash fires at once; otherwise the shutter pre-flashes first.
     */
    private fun freshReading(): TorchReading? {
        val r = torchReading ?: return null
        val ae = pae ?: return null
        // 1.5.171 (Tom: in a nearly black room the quick shot reused the last pre-flash): too dark to tell whether
        // it is still the same scene, so the shutter measures again.
        if (!FlashWb.canCompare(ambientEv())) return null
        val ok = FlashWb.stillValid(android.os.SystemClock.uptimeMillis() - r.at, ae.product * meterOffset(), r.ambProduct, pwb?.gains?.copyOf(), r.roomGains)
        if (!ok) { if (android.os.SystemClock.uptimeMillis() - r.at > FlashWb.MAX_AGE_MS) aim.stop(); return null }
        // 1.5.196: a new subject under the same light: the phone turned away, or the room's colour on the meter moved.
        val now = aim.now
        val deg = if (r.aim != null && now != null) Aim.degrees(r.aim, now) else null
        val roomNow = pwb?.let { w -> lastAmbCast?.let { c -> FlashWb.lightNeutral(w.neutral(), c[0], c[1]) } }
        if (!FlashWb.sameView(deg, r.room, roomNow)) {
            Log.i(TAG, "pre-flash reading not reused: view changed (turned %s°, cast %s → %s)".format(java.util.Locale.US,
                deg?.let { "%.0f".format(java.util.Locale.US, it) } ?: "?", r.room?.let { "%.3f/%.3f".format(java.util.Locale.US, it[0], it[2]) } ?: "-",
                roomNow?.let { "%.3f/%.3f".format(java.util.Locale.US, it[0], it[2]) } ?: "-"))
            return null
        }
        return r
    }
    /**
     * 1.5.171 (Tom: switched Portra → CineStill and the flash didn't pre-flash again): a new look forgets the
     * pre-flash reading, so the next flash photo measures first.
     */
    fun forgetPreflash() { handler?.post { if (torchReading != null) { torchReading = null; aim.stop(); Log.i(TAG, "pre-flash reading dropped: look changed") } } }
    /** 1.5.65: the meter's last cast on the room (no torch), and the casts read on torch-lit pre-flash frames. */
    private var lastAmbCast: FloatArray? = null
    private var torchAmbCast: FloatArray? = null
    private var torchRoomNeutral: FloatArray? = null
    private var torchRoomGains: FloatArray? = null
    private val torchCasts = ArrayList<FloatArray>()
    /** 1.5.65: the LED's learned colour (camera-native neutral) for this camera, and how many measurements made it. */
    /** The opened camera's id (for the LED's learned colour). */
    @Volatile private var cameraId = ""
    /** 1.5.71: the lens to open for its side ([Lenses]); null or the other side = that side's first camera. */
    @Volatile var lens: Lenses.Lens? = null
    /** 1.5.71: CONTROL_ZOOM_RATIO of the open lens (1 = none; below 1 = a logical camera's ultra-wide). */
    @Volatile private var zoomRatio = 1f
    /** 1.5.71: the open camera takes a manual shutter and ISO (MANUAL_SENSOR). */
    @Volatile private var manualSensor = true
    /** 1.5.71: the open lens's id (for per-lens learned data such as the flash colour). */
    val openCameraId get() = cameraId
    private val ledPrefs by lazy { context.getSharedPreferences(FlashWb.PREFS, Context.MODE_PRIVATE) }
    /**
     * 1.5.173: a learned light per camera: the back LED (prefix "") and the front camera's screen flash ("s"). Stored
     * as r_/b_/n_ (+ prefix) and the camera id; Settings › Photo › Training shows them and can start them again
     * (it bumps "gen", read here before each use).
     */
    private inner class LearnedLight(val prefix: String) {
        var value: FloatArray? = null
        var count = 0
        private var camera: String? = null
        private var gen = -1
        fun load() {
            val id = cameraId; val g = ledPrefs.getInt("gen", 0)
            if (camera == id && gen == g) return
            camera = id; gen = g
            val r = ledPrefs.getFloat("${prefix}r_$id", 0f); val b = ledPrefs.getFloat("${prefix}b_$id", 0f)
            value = if (r > 0f && b > 0f) floatArrayOf(r, 1f, b) else null
            count = ledPrefs.getInt("${prefix}n_$id", 0)
        }
        fun learn(m: FloatArray) {
            val l = FlashWb.learn(value, count, m)
            value = l; count = (count + 1).coerceAtMost(1000)
            ledPrefs.edit().putFloat("${prefix}r_$cameraId", l[0]).putFloat("${prefix}b_$cameraId", l[2]).putInt("${prefix}n_$cameraId", count).apply()
        }
    }
    private val led = LearnedLight("")
    private val screenLight = LearnedLight("s")
    private val flashLed: FloatArray? get() { led.load(); return led.value }
    private val flashLedCount: Int get() = led.count
    /** One more measurement of the LED's colour (any thread; stored on the camera thread). */
    private fun learnFlashLed(n: FloatArray, from: String, keepGm: Boolean) {
        val ref = flashNeutral() ?: return
        led.load()
        // 1.5.172: a pre-flash teaches only amber–blue (the preview's green–magenta reading is unreliable); a RAW photo
        // lit mostly by the flash teaches both, within [FlashWb.bound]. Older learned values (flash_led2, held at
        // daylight's green and at most +0.3 warm) are dropped.
        val m = FlashWb.bound(if (keepGm) FlashWb.withGm(n, led.value ?: ref, ref) else n, ref)
        if (!FlashWb.plausible(led.value, led.count, m)) {
            Log.i(TAG, "flash LED colour from %s ignored: %.3f/%.3f is far from the learned %.3f/%.3f".format(java.util.Locale.US,
                from, m[0], m[2], led.value!![0], led.value!![2]))
            return
        }
        led.learn(m)
        val l = led.value!!
        Log.i(TAG, "flash LED colour from %s: %.3f/1/%.3f (clamped %.3f/%.3f, D65 %.3f/%.3f) → learned %.3f/%.3f after %d".format(java.util.Locale.US,
            from, n[0], n[2], m[0], m[2], ref[0], ref[2], l[0], l[2], led.count))
    }
    /** The flash's colour: the LED's learned one, else the calibration's daylight. */
    private fun ledNeutral(): FloatArray? {
        led.load()
        val ref = flashNeutral() ?: return null
        return led.value?.let { FlashWb.bound(it, ref) } ?: ref
    }
    /** 1.5.173: the front screen flash's colour: learned from screen-lit RAW selfies, else the calibration's daylight. */
    private fun screenNeutral(): FloatArray? {
        screenLight.load()
        val ref = flashNeutral() ?: return null
        return screenLight.value?.let { FlashWb.bound(it, ref, FlashWb.SCREEN_AB_MIN) } ?: ref
    }
    /** The torch is lit on the preview for the pre-flash; our AE and white balance hold still meanwhile. */
    @Volatile private var torchMetering = false
    private var torchAmbient = 0.0
    private var torchLitFrames = 0
    private var torchStart = 0L
    private val torchWants = ArrayList<Double>()
    private val TORCH_TOKEN = Any()
    /** A shot waiting for the pre-flash's reading (1.5.31: the shutter measures first when no tap did). */
    private var torchThen: (() -> Unit)? = null
    /** 1.5.31: learned correction of the flash plan, stops (from how far developed flash photos had to be moved). */
    @Volatile var flashBiasStops = 0f
    /** 1.5.42: the preview's last FLASH_STATE (−1 unknown). */
    @Volatile private var lastFlashState = -1

    /**
     * 1.5.42 (Tom's orange flash photo: 1/60 s ISO 400, the RAW at 0.5 % of white = the flash never fired, right after
     * the torch pre-flash): wait until the flash reports READY (at most [FLASH_READY_MS]) before the flash photo.
     */
    private fun whenFlashReady(then: () -> Unit) {
        val h = handler ?: run { then(); return }
        val start = android.os.SystemClock.uptimeMillis()
        fun poll() {
            val st = lastFlashState
            val waited = android.os.SystemClock.uptimeMillis() - start
            if (st == CaptureResult.FLASH_STATE_READY || st == -1 || st == CaptureResult.FLASH_STATE_UNAVAILABLE || waited > FLASH_READY_MS) {
                if (waited > 0) Log.i(TAG, "flash ready after $waited ms (state $st)")
                then()
            } else h.postDelayed({ poll() }, 30)
        }
        // After the torch: let a few frames with it off go by first.
        h.postDelayed({ poll() }, if (torchJustOff()) 120 else 0)
    }
    private var torchOffAt = 0L
    private fun torchJustOff() = android.os.SystemClock.uptimeMillis() - torchOffAt < 500

    /** Share of the light the flash photo's subject gets from the flash (by the plan's numbers), for its white balance. */
    private fun flashShare(): Float {
        val ae = pae ?: return 1f
        val pAmb = ae.product * meterOffset()
        val f = OwnFlash.flashRate(pAmb, freshReading()?.rate, ambientEv())
        // A manual shutter / ISO: the flash's share of the photo follows how long the room has to add up.
        val t = manualExposureNs
        val fs = if (t != null && t > 0) f * min(t, OwnFlash.WINDOW_NS).toDouble() / t else f
        return (fs / (1.0 / pAmb + fs)).toFloat().coerceIn(0f, 1f)
    }
    /** A note for the shot screen about the last flash photo (read once by the activity). */
    @Volatile var flashNote: String? = null

    /** Camera thread: light the torch for a few frames at a fixed exposure and read how much it adds. */
    private fun ownPreflash(then: (() -> Unit)? = null) {
        val h = handler ?: return
        val ae = pae ?: run { then?.invoke(); return }
        if (then != null) torchThen = then
        if (torchMetering) return
        torchAmbient = ae.product * meterOffset()
        torchLitFrames = 0; torchWants.clear()
        // 1.5.65: the room's colour at the start: the gains in use and the cast the meter still saw through them.
        torchCasts.clear()
        torchAmbCast = lastAmbCast
        torchRoomGains = pwb?.gains?.copyOf()
        torchRoomNeutral = pwb?.let { w -> torchAmbCast?.let { c -> FlashWb.lightNeutral(w.neutral(), c[0], c[1]) } ?: w.neutral() }
        torchStart = android.os.SystemClock.uptimeMillis()
        aim.start()   // 1.5.196: so the reading knows where the phone pointed
        torchMetering = true
        updateRepeating()
        h.postAtTime({ endTorchMetering(null) }, TORCH_TOKEN, torchStart + 900)
    }

    /** The meter's wanted product on a torch-lit frame (camera thread). */
    private fun torchSample(want: Double) {
        val lit = torchLitFrames >= 3 || android.os.SystemClock.uptimeMillis() - torchStart > 350
        if (!lit) return
        torchWants += want * meterOffset()
        if (torchWants.size >= 3) endTorchMetering(torchWants.sorted()[1])
    }

    private fun endTorchMetering(pTorch: Double?) {
        if (!torchMetering) return
        handler?.removeCallbacksAndMessages(TORCH_TOKEN)
        torchMetering = false
        torchOffAt = android.os.SystemClock.uptimeMillis()
        val rate = if (pTorch != null) OwnFlash.torchRate(torchAmbient, pTorch) else 0.0
        // 1.5.65: the white balance under the torch: the LED's colour from the mixed light and the torch's share of it.
        var led: FloatArray? = null
        val room = torchRoomNeutral; val gains = torchRoomGains
        if (pTorch != null && room != null && gains != null && torchCasts.isNotEmpty()) {
            val ab = torchCasts.map { it[0] }.sorted()[torchCasts.size / 2]
            val gm = torchCasts.map { it[1] }.sorted()[torchCasts.size / 2]
            val mixed = FlashWb.lightNeutral(floatArrayOf(1f / gains[0], 1f, 1f / gains[2]), ab, gm)
            val share = rate / (rate + 1.0 / torchAmbient)
            led = FlashWb.ledFromMix(mixed, room, share)
            Log.i(TAG, "pre-flash WB: %d casts, cast %.2f/%.2f, torch share %.2f, mixed %.3f/%.3f, room %.3f/%.3f → LED %s".format(java.util.Locale.US,
                torchCasts.size, ab, gm, share, mixed[0], mixed[2], room[0], room[2], led?.let { "%.3f/%.3f".format(java.util.Locale.US, it[0], it[2]) } ?: "too little torch light"))
            if (led != null) learnFlashLed(led, "pre-flash", keepGm = true)
        }
        torchCasts.clear()
        torchReading = if (pTorch != null) TorchReading(rate, android.os.SystemClock.uptimeMillis(), torchAmbient, gains, led, room?.copyOf(), aim.now) else null
        if (torchReading != null) aim.start() else aim.stop()
        Log.i(TAG, "pre-flash: room %.0f, torch %s → rate %.3g".format(java.util.Locale.US, torchAmbient, pTorch?.let { "%.0f".format(java.util.Locale.US, it) } ?: "no reading", rate))
        updateRepeating()
        torchThen?.let { t -> torchThen = null; t() }
    }

    /**
     * The preview's meter keeps dim rooms darker than middle grey ([AutoExposure.dimStops]); the flash photo is lit, so
     * its plan starts from the room placed on grey: wanted products are scaled up by that offset.
     */
    private fun meterOffset(): Double = Math.pow(2.0, AutoExposure.dimStops(ambientEv()).toDouble())

    /** The flash photo's shutter and ISO (null: our AE isn't running; the phone's flash AE takes the shot). */
    fun flashPlan(): Pair<Long, Int>? {
        val ae = pae ?: return null
        val c = chars ?: return null
        if (!ownFlash || !flashWillFire || !ae.running) return null
        if (manualExposureNs != null && manualIso != null) return null
        val isoR = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: return null
        val expR = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return null
        val pAmb = ae.product * meterOffset()
        val flash = OwnFlash.flashRate(pAmb, freshReading()?.rate, ambientEv())
        return OwnFlash.plan(pAmb * Math.pow(2.0, flashBiasStops.toDouble()), flash, manualExposureNs, manualIso, expR.lower, expR.upper, isoR.lower, isoR.upper)
    }

    /** 1.5.14: the tap's pre-flash (camera thread). AE is locked on the flash exposure for [FLASH_LOCK_MS] or until the shot. */
    private fun tapPreflashNow() {
        val h = handler ?: return
        if (!tapPreflash || !hasFlash || video != null || (flashMode != "auto" && flashMode != "on") || aeLock) return
        // 1.5.27: our own pre-flash (torch for a few frames), also with a manual shutter or ISO (only both manual needs none).
        // 1.5.65: also with both manual: the pre-flash now decides the flash's white balance too.
        if (ownFlash) { ownPreflash(); return }
        if (resolvedManual() != null) return
        h.removeCallbacksAndMessages(FLASH_LOCK_TOKEN)
        if (flashLocked) { flashLocked = false; updateRepeating() }
        precapture {
            flashLockedFire = flashMode == "on" || lastAeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
            flashLocked = true
            updateRepeating()
            h.postAtTime({ releaseFlashLock() }, FLASH_LOCK_TOKEN, android.os.SystemClock.uptimeMillis() + FLASH_LOCK_MS)
        }
    }

    /** 1.5.16 (Tom: "any tap on the screen to focus should trigger it"): called for every tap on the preview, whatever the focus mode or a face pick. */
    fun preflashOnTap() { handler?.post { tapPreflashNow() } }

    private fun releaseFlashLock() {
        handler?.removeCallbacksAndMessages(FLASH_LOCK_TOKEN)
        if (flashLocked) { flashLocked = false; updateRepeating() }
    }

    /** Preview and video: AE mode that lets the camera plan for the flash, or the steady torch. */
    private fun applyFlashPreview(b: CaptureRequest.Builder) {
        if (!hasFlash) return
        if (flashMode == "torch" || (torchMetering && video == null)) { b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH); return }
        b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
        if (video != null || b.get(CaptureRequest.CONTROL_AE_MODE) == CaptureRequest.CONTROL_AE_MODE_OFF) return
        when (flashMode) {
            "auto" -> b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
            "on" -> b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
        }
    }

    /** The still request: the camera's flash AE modes, or — with manual exposure — a single flash pulse. */
    private fun applyFlashStill(b: CaptureRequest.Builder, fire: Boolean) {
        if (!hasFlash) return
        if (flashMode == "torch") { b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH); return }
        if (!fire) { b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF); return }
        if (b.get(CaptureRequest.CONTROL_AE_MODE) == CaptureRequest.CONTROL_AE_MODE_OFF) b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE)
        else b.set(CaptureRequest.CONTROL_AE_MODE, if (flashMode == "on") CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH else CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
    }

    /**
     * Metering pre-flash: the camera fires a short pre-flash to measure how much flash the scene needs. Waits until
     * the AE leaves PRECAPTURE (at most 1.5 s), then [then] runs on the camera thread.
     */
    private fun precapture(then: () -> Unit) {
        val s = session; val cd = device; val h = handler
        if (s == null || cd == null || h == null) { then(); return }
        try {
            val b = cd.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(previewSurface!!)
            applyCommon(b, preview = true)
            applyExposure(b, preview = true)
            applyFlashPreview(b)
            b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            s.capture(b.build(), null, h)
        } catch (e: Exception) { Log.w(TAG, "precapture", e); then(); return }
        val start = android.os.SystemClock.uptimeMillis()
        var seen = false
        fun poll() {
            val st = lastAeState
            if (st == CaptureResult.CONTROL_AE_STATE_PRECAPTURE) seen = true
            val t = android.os.SystemClock.uptimeMillis() - start
            val done = (seen && st != CaptureResult.CONTROL_AE_STATE_PRECAPTURE) || (!seen && t > 400) || t > 1500
            if (done) then() else h.postDelayed({ poll() }, 20)
        }
        h.postDelayed({ poll() }, 40)
    }

    /** Camera2 CONTROL_AWB_MODE value (1 = auto). */
    @Volatile var awbMode: Int = CaptureRequest.CONTROL_AWB_MODE_AUTO
        set(v) { field = v; handler?.post { updateRepeating() } }
    @Volatile private var manualExposureNs: Long? = null
    @Volatile private var manualIso: Int? = null
    @Volatile private var focusRegion: MeteringRectangle? = null

    // Focus and metering modes (set from the UI, applied to preview and stills alike in applyCommon).
    @Volatile private var focusMode = "continuous"
    @Volatile private var focusDiopters = 0f
    @Volatile private var meteringMode = "average"
    @Volatile private var spotU = 0.5f
    @Volatile private var spotV = 0.5f
    @Volatile private var aeLock = false
    @Volatile private var afLock = false
    @Volatile private var minFocusDiopters = 0f
    /** 1.5.46: where the lens was focused in the last preview frame (dioptres; 0 = infinity), for focus stacking. */
    @Volatile var lastFocusDiopters = 0f
        private set
    /** Closest focus the lens reaches (dioptres), 0 = fixed focus. */
    val closestFocus get() = minFocusDiopters
    // Face AF (0.9.5): face detection on the preview, and the region autofocus follows (set from the UI).
    @Volatile private var faceWanted = false
    /** 1.5.58: this camera's OPPO beauty keys ([OplusBeauty]), looked up once per camera. */
    private val beautyKeys: List<CaptureRequest.Key<*>> get() { val c = chars; if (c !== beautyChars) { beautyChars = c; beautyCache = OplusBeauty.keys(c) }; return beautyCache }
    private var beautyChars: CameraCharacteristics? = null
    /** Session parameters carried the beauty keys; if such a session fails, it's retried once without them. */
    private var beautyInSession = false
    private var beautySessionRefused = false
    private var beautyCache: List<CaptureRequest.Key<*>> = emptyList()
    private var faceMode = 0
    @Volatile private var trackRect: FloatArray? = null
    @Volatile private var trackRegion: MeteringRectangle? = null
    @Volatile private var lastTrackTrigger = 0L
    // Manual focus needs a lens that can move; otherwise it behaves like continuous.
    private val effectiveFocusMode get() = if (focusMode == "manual" && minFocusDiopters <= 0f) "continuous" else focusMode
    /** The lens's f-number (for scene brightness). */
    @Volatile var fNumber = 1.8f
        private set
    @Volatile private var refExp = 10_000_000L
    @Volatile private var refIso = 100
    @Volatile private var lastMeteredExp = 10_000_000L
    @Volatile private var lastMeteredIso = 100
    /** ISO of the newest preview frame (1.3.13: drives the preview's temporal noise reduction). */
    val frameIso get() = lastMeteredIso

    /** Video (1.1): the mode to record, stabilisation (CONTROL_VIDEO_STABILIZATION_MODE value) and the AE fps range. */
    class VideoSetup(val mode: VideoMode, val stab: Int, val aeRange: IntRange?, /** off · std · high */ val nr: String = "std",
        /** Auto shutter held at this time (ns) with the ISO following ([VideoAe]); 0 = the phone's own auto-exposure. */ val shutterNs: Long = 0,
        /** 1.5.27: RAW video negative: a RAW stream next to a 1080p preview ([NegativeRecorder]). */ val negative: Boolean = false)

    /** Set while the camera runs for video: one stream at the video size, no stills. */
    @Volatile var video: VideoSetup? = null
        private set
    private var highSpeed = false

    // ---------- 1.5.27: RAW video negative ----------
    private var negReader: ImageReader? = null
    @Volatile private var negRec: NegativeRecorder? = null
    /** Size of the RAW stream in this video session, or null when there is none (photo, front camera, refused). */
    @Volatile var negativeRawSize: Size? = null
        private set
    val characteristics: CameraCharacteristics? get() = chars

    /** Start (non-null) or stop feeding RAW frames and capture results to [rec]. */
    fun setNegative(rec: NegativeRecorder?) {
        handler?.post {
            negRec = rec
            negReader?.setOnImageAvailableListener({ rd ->
                val img = try { rd.acquireNextImage() } catch (e: Exception) { null } ?: return@setOnImageAvailableListener
                val nr = negRec
                if (nr != null) nr.onImage(img) else img.close()
            }, handler)
            updateRepeating()
        }
    }

    private fun addNegative(b: CaptureRequest.Builder) {
        val nr = negReader
        if (nr != null && negRec != null) {
            b.addTarget(nr.surface)
            b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        }
    }

    // ---------- 1.5.149 (Tom): the phone's own processing ([Recipe.phone]) ----------
    /** The next [open] leaves exposure, white balance, noise reduction and sharpening to the phone. */
    @Volatile var phoneWanted = false
    /** The camera as it is open now runs that way. */
    @Volatile var phoneSession = false
        private set
    /** The exposure dial (EV) in that mode: the phone's own exposure compensation. */
    @Volatile var phoneEv = 0f
        set(v) { if (field != v) { field = v; if (phoneSession) handler?.post { updateRepeating() } } }
    private fun phoneSteps(): Int {
        val r = chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return 0
        return compSteps(phoneEv, compStepEv() ?: return 0, r.lower, r.upper)
    }

    fun open(facingFront: Boolean, texture: SurfaceTexture, wantRaw: Boolean, videoSetup: VideoSetup? = null) {
        handler!!.post { whenDelivered {
            closeOnThread()
            front = facingFront
            rawWanted = wantRaw && videoSetup == null
            val ph = phoneWanted
            phoneSession = ph
            rawViewWanted = !ph && context.getSharedPreferences("spektracam", Context.MODE_PRIVATE).getString("viewfinder", "phone").let { testRaw ?: (it == "raw") }
            rawVideoWanted = !rawVideoRefused && context.getSharedPreferences("spektracam", Context.MODE_PRIVATE).getString("videoSource", "raw").let { testRaw ?: (it != "phone") }
            video = videoSetup
            openOnThread(texture, ++generation)
        } }
    }

    @SuppressLint("MissingPermission")
    private fun openOnThread(texture: SurfaceTexture, gen: Int) {
        try {
            val wantFacing = if (front) CameraMetadata.LENS_FACING_FRONT else CameraMetadata.LENS_FACING_BACK
            val ln = lens?.takeIf { it.front == front }
            val id = ln?.id ?: manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == wantFacing }
                ?: manager.cameraIdList.first()
            val c = manager.getCameraCharacteristics(id)
            chars = c
            cameraId = id
            val zr = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            zoomRatio = ln?.zoom?.takeIf { it != 1f && zr != null }?.coerceIn(zr!!.lower, zr.upper) ?: 1f
            Log.i(TAG, "opening camera $id" + (ln?.let { " (${it.label} ${it.short}, ${it.via})" } ?: "") + if (zoomRatio != 1f) " zoom $zoomRatio" else "")
            torchReading = null
            hlSteps = 0
            fNumber = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 1.8f
            sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList() ?: emptyList()
            // 1.5.71: a lens without MANUAL_SENSOR (some ultra-wides, macros) keeps the phone's own auto exposure.
            manualSensor = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps &&
                c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) != null && c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) != null

            val vs = video
            // 1.5.71: no RAW through a zoom ratio: a logical camera's RAW of its other lens carries the main lens's colour data.
            val rawOk = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) && zoomRatio == 1f
            val neg = vs != null && vs.negative && !vs.mode.highSpeed && rawOk
            // 1.5.27: with the RAW negative the preview stream is 1080p (the RAW stream carries the picture).
            // 1.5.36: a 4:3 preview, as in photo mode and in Camera info's RAW test (with a 16:9 preview the camera delivered
            // no RAW frame at all on Tom's phone and stalled).
            val previewSize = if (vs != null && !neg) Size(vs.mode.w, vs.mode.h) else pick43(map.getOutputSizes(SurfaceTexture::class.java), 1920)
            val negSize = if (neg) map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height } else null
            negReader = negSize?.let { ImageReader.newInstance(it.width, it.height, ImageFormat.RAW_SENSOR, 5) }
            negativeRawSize = negSize
            val jpegSize = pick43(map.getOutputSizes(ImageFormat.JPEG), Int.MAX_VALUE)
            jpegStallMs = try { map.getOutputStallDuration(ImageFormat.JPEG, jpegSize) / 1_000_000L } catch (e: Exception) { 0L }
            // The RAW stream is only configured when it will be used: on some phones its presence
            // changes how the ISP renders the JPEG.
            val rawSize = if (rawWanted && rawOk)
                map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height } else null

            tonemapModes = c.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: intArrayOf()
            maxCurvePoints = c.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0
            statusReported = false
            // 1.5.115: the RAW viewfinder (back camera, photos, a lens with RAW and manual exposure).
            // 1.5.122 (Tom: no Oppo processing anywhere): video too, up to 30 fps and the binned RAW's size, unless the
            // RAW negative recorder already takes the RAW stream.
            val rawMax = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }
            val rawVideo = vs != null && rawVideoWanted && negReader == null &&
                rawMax != null && VideoPlan.rawFits(vs.mode, rawMax.width, rawMax.height)
            val viewRaw = if (rawViewWanted && (vs == null || rawVideo) && !front && rawOk && manualSensor) rawMax else null
            var rv: RawViewfinder? = null
            if (viewRaw != null) {
                rv = RawViewfinder(c, viewRaw.width, viewRaw.height, texture)
                if (!rv.start()) { Log.w(TAG, "RAW viewfinder failed: ${rv.firstError}"); rawViewError = rv.firstError; rv.stop(); rv = null }
                else rawViewError = null
            }
            rawView = rv; rv?.fps = viewFps
            // 1.5.206: without the RAW viewfinder, photos from RAW: the phone's stream, compared with a RAW frame now and then.
            matching = rv == null && vs == null && !phoneSession && rawSize != null && manualSensor
            matchError = null; matchNext = 0L; matchEvery = 0L; dropMatch()
            if (matching) { matchReader = RawMeta.Reader(c); matchCfa = RawFrame.cfaColors(c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0) }
            stillTs.clear(); stillAwaiting = 0; heldRaw.clear()
            if (rv != null) {
                // 1.5.201 (Tom's battery test: 178 mA): nobody looks at this stream, so for photos it is as small as it gets.
                val idle = pick43(map.getOutputSizes(SurfaceTexture::class.java), if (vs == null) 640 else 1920)
                // 1.5.210 (Tom's video test: 0 frames from RAW): 4:3 for video too. Next to a 16:9 stream his phone sends no RAW
                // frame at all and stalls: 1.5.36's finding for the RAW negative, missed here since 1.5.122.
                idleReader = ImageReader.newInstance(idle.width, idle.height, ImageFormat.PRIVATE, 3,
                    android.hardware.HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE).also { ir ->
                    ir.setOnImageAvailableListener({ r -> while (true) { val img = try { r.acquireNextImage() } catch (e: Exception) { null } ?: break; img.close() } }, handler)
                }
                previewSurface = idleReader!!.surface
                main.post { listener.onPreviewSize(rv.outW, rv.outH); listener.onRawViewfinder(true) }
            } else {
                // 1.5.206: as many pixels as the screen shows are enough for a photo's viewfinder.
                val size = if (matching) pick43(map.getOutputSizes(SurfaceTexture::class.java), LIGHT_WIDTH) else previewSize
                texture.setDefaultBufferSize(size.width, size.height)
                previewSurface = Surface(texture)
                main.post { listener.onPreviewSize(size.width, size.height); listener.onRawViewfinder(false) }
            }

            // 4 buffers: bursts copy and close each image at once, but frames can arrive back to back.
            jpegReader = if (vs != null) null else ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 4)
            // 1.5.115: with the RAW viewfinder the stream and the stills share the reader: 8 buffers.
            val rs = rawSize ?: viewRaw.takeIf { rv != null }
            rawReader = if (vs != null && rv == null) null else rs?.let { ImageReader.newInstance(it.width, it.height, ImageFormat.RAW_SENSOR, if (rv != null) 8 else if (matching) 6 else 2) }
            rawReader?.takeIf { rawShared }?.setOnImageAvailableListener(rawRouter, handler)

            val isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val expRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val rawCapable = rawOk
            minFocusDiopters = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            faceMode = bestFaceMode(c)
            trackRect = null; trackRegion = null
            val info = Info(
                rawAvailable = rawSize != null || (!rawWanted && rawCapable),
                isoRange = intArrayOf(isoRange?.lower ?: 100, isoRange?.upper ?: 3200),
                exposureRange = longArrayOf(expRange?.lower ?: 100_000L, expRange?.upper ?: 1_000_000_000L),
                sensorOrientation = sensorOrientation,
                front = front,
                minFocusDiopters = minFocusDiopters,
                maxAeRegions = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0,
                faceDetectMode = faceMode,
                manualSensor = manualSensor,
                lensKey = ln?.key ?: "",
            )

            manager.openCamera(id, executor!!, object : CameraDevice.StateCallback() {
                override fun onOpened(cd: CameraDevice) {
                    if (gen != generation) { cd.close(); return }
                    device = cd
                    if (vs != null) createVideoSession(vs, info) else createSession(withRaw = rawReader != null, info = info)
                }
                // 1.5.152: only this opening's own camera: a late goodbye from the one before must not take the new one down.
                override fun onDisconnected(cd: CameraDevice) {
                    cd.close()
                    if (gen == generation) { session = null; device = null }
                }
                override fun onError(cd: CameraDevice, error: Int) {
                    cd.close()
                    if (gen != generation) return
                    session = null; device = null
                    main.post { listener.onError("Camera error $error") }
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "open failed", e)
            main.post { listener.onError("Couldn't open camera: ${e.message}") }
        }
    }

    /** 1.5.58: OPPO's framework beauty and makeup off for the whole session ([OplusBeauty]). */
    private fun beautyOff(cd: CameraDevice, config: SessionConfiguration) {
        beautyInSession = false
        if (beautySessionRefused) { OplusBeauty.status = "session refused it; per photo only"; return }
        val keys = OplusBeauty.keys(chars)
        if (keys.isEmpty()) { OplusBeauty.status = "none offered"; return }
        try {
            val p = cd.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            val r = OplusBeauty.applyOff(p, keys)
            config.setSessionParameters(p.build())
            beautyInSession = true
            OplusBeauty.status = "session: $r"
            Log.i(TAG, "beauty off, session parameters: $r")
        } catch (e: Exception) { OplusBeauty.status = "session refused: ${e.message}"; Log.w(TAG, "beauty session parameters", e) }
    }

    private fun createSession(withRaw: Boolean, info: Info) {
        val cd = device ?: return
        val outputs = mutableListOf(OutputConfiguration(previewSurface!!), OutputConfiguration(jpegReader!!.surface))
        if (withRaw) outputs += OutputConfiguration(rawReader!!.surface)
        val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor!!, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                session = s
                rawInSession = withRaw
                if (!withRaw) matching = false
                val finalInfo = if (withRaw) info else info.withoutRaw()
                main.post { listener.onOpened(finalInfo) }
                updateRepeating()
            }
            override fun onConfigureFailed(s: CameraCaptureSession) {
                if (beautyInSession) {
                    Log.w(TAG, "session failed with the beauty-off parameters, retrying without them")
                    beautySessionRefused = true
                    createSession(withRaw, info); return
                }
                if (withRaw) {
                    Log.w(TAG, "RAW session failed, retrying without RAW")
                    createSession(false, info)
                } else main.post { listener.onError("Camera session failed") }
            }
        })
        beautyOff(cd, config)
        try { cd.createCaptureSession(config) } catch (e: CameraAccessException) {
            main.post { listener.onError("Camera session failed: ${e.message}") }
        }
    }

    /** 1.5.210: accepted, but no RAW frame comes: the phone's stream instead of a picture that stands still. */
    private fun watchRawVideo(s: CameraCaptureSession) {
        val rv = rawView ?: return
        handler?.postDelayed({
            if (session !== s || rawView !== rv || rv.drawn > 0) return@postDelayed
            Log.w(TAG, "no RAW frames for video; phone stream"); rawVideoRefused = true
            rawViewError = "no RAW frames in video: ${rv.diag}"
            main.post { listener.onError("Film video from RAW isn't possible in this mode; using the phone's video stream") }
            main.post { listener.onReopen() }
        }, RAW_VIDEO_WAIT_MS)
    }

    private fun createVideoSession(vs: VideoSetup, info: Info) {
        val cd = device ?: return
        val hs = vs.mode.highSpeed
        val outs = mutableListOf(OutputConfiguration(previewSurface!!))
        negReader?.let { outs += OutputConfiguration(it.surface) }
        // 1.5.122: film video from RAW: the RAW viewfinder's stream.
        val rawVid = rawView != null && rawReader != null
        if (rawVid) outs += OutputConfiguration(rawReader!!.surface)
        val config = SessionConfiguration(if (hs) SessionConfiguration.SESSION_HIGH_SPEED else SessionConfiguration.SESSION_REGULAR,
            outs, executor!!, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    rawInSession = rawVid
                    highSpeed = hs
                    val isoR = chars?.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                    val expR = chars?.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                    vae = if (!hs && vs.shutterNs > 0 && isoR != null && expR != null)
                        VideoAe(vs.shutterNs, vs.mode.frameNs, expR.lower, isoR.lower, isoR.upper) else null
                    vaeFrames = 0; vaeMeanAt = 0L
                    main.post { listener.onOpened(info.withoutRaw(if (hs) 0 else info.faceDetectMode)) }
                    updateRepeating()
                    if (rawVid) watchRawVideo(s)
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (beautyInSession) {
                        beautySessionRefused = true
                        createVideoSession(vs, info); return
                    }
                    if (rawVid) {
                        // 1.5.122: the RAW stream was refused for video: the phone's stream instead.
                        Log.w(TAG, "RAW video refused; phone stream"); rawVideoRefused = true
                        main.post { listener.onError("Film video from RAW isn't possible in this mode; using the phone's video stream") }
                        main.post { listener.onReopen() }; return
                    }
                    if (negReader != null) {
                        // 1.5.27: the RAW stream was refused: record normal video instead.
                        negReader?.close(); negReader = null; negativeRawSize = null
                        main.post { listener.onError("RAW video isn't possible in this mode; recording normal video") }
                        createVideoSession(vs, info); return
                    }
                    main.post { listener.onError("This camera can't record ${vs.mode.label}") }
                }
            })
        if (!hs) beautyOff(cd, config) else beautyInSession = false
        try { cd.createCaptureSession(config) } catch (e: Exception) {
            main.post { listener.onError("Video session failed: ${e.message}") }
        }
    }

    /** Video: fps range, stabilisation, continuous video focus, and manual shutter / ISO on the sensor itself. */
    private fun applyVideo(b: CaptureRequest.Builder, vs: VideoSetup) {
        val r = if (vs.mode.highSpeed) vs.mode.fps..vs.mode.fps else vs.aeRange ?: vs.mode.fps..vs.mode.fps
        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, android.util.Range(r.first, r.last))
        // 1.5.122: the phone's stabilisation doesn't reach the RAW stream (and would crop the preview it no longer shows).
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, if (rawView != null) 0 else vs.stab)
        // The camera's own noise reduction works on the sensor data over several frames, before our look: far better
        // than anything done afterwards. High-speed sessions keep the camera's own choice.
        if (!vs.mode.highSpeed) {
            val offered = chars?.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
            val want = when (vs.nr) {
                "off" -> listOf(CaptureRequest.NOISE_REDUCTION_MODE_OFF, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
                "high" -> listOf(CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
                else -> listOf(CaptureRequest.NOISE_REDUCTION_MODE_FAST, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            }
            want.firstOrNull { it in offered }?.let { b.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
        }
        if (b.get(CaptureRequest.CONTROL_AF_MODE) == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE && afAvailable(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO))
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        val frameNs = vs.mode.frameNs
        val ae = vae
        if (ae != null && !(manualExposureNs != null && manualIso != null)) {
            // Still taking over from the phone's auto-exposure: leave it on (applyExposure did).
            if (!ae.running) return
            val (exp, iso) = ae.split(manualExposureNs, manualIso)
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, frameNs)
            return
        }
        val m = resolvedManual() ?: return
        // The shutter can't stay open longer than a frame; with ISO on auto, ISO makes up for the shorter time.
        val exp = minOf(m.first, frameNs)
        val isoR = chars?.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val iso = if (manualIso == null && exp < m.first) (m.second.toDouble() * m.first / exp).toInt().let { if (isoR != null) it.coerceIn(isoR.lower, isoR.upper) else it } else m.second
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, frameNs)
    }

    // ---------- video auto-exposure with a fixed shutter (1.1.4), all on the camera thread ----------

    private var vae: VideoAe? = null
    /** 1.3.5: Safelight's own photo auto exposure ([PhotoAe]); null until the camera is open. Camera thread. */
    private var pae: PhotoAe? = null
    private var paeFrames = 0
    /** Photos run our own AE: not in video, not with manual exposure, not with flash on/auto (the phone plans the flash). */
    /** Our AE keeps tracking the right exposure in photos (also under manual, to know what "auto" would be). */
    /** 1.5.27: also with the flash on Auto / On: the flash photo is planned by us ([OwnFlash]). */
    private val paeWanted get() = video == null && manualSensor && !phoneSession
    private val paeTracking get() = paeWanted && pae?.running == true
    /** ...and sets the sensor when exposure is on auto. */
    private val paeActive get() = paeTracking && !isManual
    /** 1.3.7: the exposure × ISO auto exposure would use: ours when it runs, else the phone's last reading. */
    private fun meteredProduct(): Double = pae?.takeIf { paeTracking }?.product ?: (lastMeteredExp.toDouble() * lastMeteredIso)
    /** Shown by the live readout: whether Safelight or the phone sets the exposure. */
    val ownAe get() = paeActive
    private var vaeFrames = 0
    private var vaeMean = 0f
    private var vaeMeanAt = 0L
    private var vaeStepAt = 0L

    // ---------- highlight guard (1.3.0) ----------
    /** Highlight guard (always on since 1.3.17). Turns the camera's exposure down when bright sources clip. */
    @Volatile var highlightGuard: Boolean = true
        set(v) { field = v; handler?.post { if (!v && hlSteps != 0) { hlSteps = 0; updateRepeating() } } }
    /** The guard's exposure compensation, in the camera's steps (≤ 0). Camera thread. */
    private var hlSteps = 0
    private var hlStepAt = 0L
    /** Exposure compensation the camera reports for the latest preview frame, in EV (the guard's, as applied). */
    @Volatile var compEv = 0f
        private set

    private fun resultCompEv(res: CaptureResult): Float =
        if (res.get(CaptureResult.CONTROL_AE_MODE) == CaptureResult.CONTROL_AE_MODE_OFF) 0f
        else (res.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION) ?: 0) * (compStepEv() ?: 0f)

    private fun compStepEv(): Float? = chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat()?.takeIf { it > 0f }

    /** From the preview's meter (GL thread): share of the camera frame at its ceiling, linear value of its brightest 0.5 %. */
    fun onHighlights(clipped: Float, bright99: Float) {
        val h = handler ?: return
        h.post {
            val stepEv = compStepEv() ?: return@post
            val range = chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return@post
            // Off, in video (its own exposure), with manual exposure (the preview's AE only meters) or AE lock (held): no guard.
            val active = highlightGuard && video == null && !isManual && !paeActive && !phoneSession
            if (!active) { if (hlSteps != 0 && !aeLock) { hlSteps = 0; updateRepeating() }; return@post }
            val now = android.os.SystemClock.elapsedRealtime()
            // A change needs the AE a few frames to show; AE lock holds what there is.
            if (aeLock || now - hlStepAt < 350) return@post
            val next = HighlightGuard.next(hlSteps, clipped, bright99, stepEv, range.lower)
            if (next != hlSteps) { hlSteps = next; hlStepAt = now; updateRepeating() }
        }
    }

    /** Mean brightness of the camera image from the renderer (any thread). Drives [VideoAe] once it has taken over. */
    fun onBrightness(mean: Float) {
        val h = handler ?: return
        h.post {
            val now = android.os.SystemClock.elapsedRealtime()
            vaeMean = mean; vaeMeanAt = now
            val ae = vae ?: return@post
            // An AE lock holds the exposure; a change needs a few frames to show before the next one.
            if (!ae.running || aeLock || now - vaeStepAt < 300) return@post
            if (ae.step(mean, manualExposureNs, manualIso)) { vaeStepAt = now; updateRepeating() }
        }
    }

    /** Photo AE (1.3.5): while the phone's AE runs, take its exposure as the start once it has settled. */
    private fun paeAcquire(result: TotalCaptureResult, exp: Long, iso: Int) {
        if (!paeWanted) { paeFrames = 0; return }
        if (pae == null) {
            val c = chars ?: return
            val isoR = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: return
            val expR = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return
            pae = PhotoAe(expR.lower, expR.upper, isoR.lower, isoR.upper).also { it.minShutterNs = minShutterNs }
        }
        val ae = pae!!
        if (ae.running) return
        // Only from frames the phone's AE produced.
        if (result.get(CaptureResult.CONTROL_AE_MODE) == CaptureResult.CONTROL_AE_MODE_OFF) return
        paeFrames++
        val st = result.get(CaptureResult.CONTROL_AE_STATE)
        val settled = st == CaptureResult.CONTROL_AE_STATE_CONVERGED || st == CaptureResult.CONTROL_AE_STATE_LOCKED
        if ((settled && paeFrames >= 6) || paeFrames >= 45) {
            ae.start(exp, iso)
            if (hlSteps != 0) hlSteps = 0
            updateRepeating()
        }
    }

    /** From the preview's meter (GL thread): the film gain it wants on a frame taken at [frameProduct] (exposure × ISO). */
    fun onFilmGain(gain: Float, frameProduct: Double) {
        val h = handler ?: return
        h.post {
            val ae = pae ?: return@post
            if (!paeTracking || aeLock) return@post
            // 1.5.27: a torch-lit pre-flash frame is a reading for the flash, not a change of the room.
            if (torchMetering) { torchSample(frameProduct * gain); return@post }
            if (ae.step(gain, frameProduct)) updateRepeating()
        }
    }

    /** Flash mode, manual or video changed: hand exposure back to the phone's AE, or restart our own from it. */
    /** 1.5.49: slowest auto shutter before the ISO rises (0 = Auto); see [PhotoAe.minShutterNs]. */
    @Volatile var minShutterNs = 0L
        private set
    fun setMinShutter(ns: Long) { minShutterNs = ns; handler?.post { pae?.minShutterNs = ns; updateRepeating() } }

    fun resetPhotoAe() { handler?.post { pae?.stop(); paeFrames = 0; pwb = null; pwbFrames = 0; updateRepeating() } }

    // ---------- 1.4.2: our own white balance (PhotoWb) ----------
    /** Camera thread. Null until the phone's AWB has settled once (its gains are the starting point). */
    @Volatile private var pwb: PhotoWb? = null
    private var pwbFrames = 0
    private var pwbCcm: FloatArray? = null
    private var pwbCcmVersion = -1
    /** Settings › Auto white balance: "Camera's" leaves the phone in charge; Natural / Neutral are ours. */
    @Volatile var ownWbKeep = PhotoWb.KEEP
    /** 1.4.3: the renderer's noise reduction works: the preview stream is asked for none of the camera's. */
    @Volatile var ownPreviewNr = false
        set(v) { if (field != v) { field = v; handler?.post { updateRepeating() } } }
    @Volatile var ownWbAllowed = true
    private val manualPost get() = chars?.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING) == true
    private val pwbWanted get() = ownWbAllowed && paeWanted && awbMode == CaptureRequest.CONTROL_AWB_MODE_AUTO && manualPost && manualWb == null

    /**
     * 1.5.85 (Tom): white balance set in Kelvin and tint ([kelvin, tint]), or null. The camera's AWB is off and the
     * gains and colour matrix come from the sensor's calibration for that light ([SensorColor.neutralFor]); preview,
     * JPEG, RAW and the DNG's AsShotNeutral all use it. Needs manual post-processing (else the phone's AWB stays).
     */
    /** 1.5.89: colour temperature (K) of the white balance in use, from the latest frame's gains; NaN until known. */
    @Volatile var liveCct: Float = Float.NaN
    @Volatile var manualWb: FloatArray? = null
        set(v) { if (!(field contentEquals v)) { field = v; manualWbNeutral = null; handler?.post { updateRepeating() } } }
    @Volatile private var manualWbNeutral: FloatArray? = null
    private var manualWbCcm: FloatArray? = null
    val manualWbOn get() = manualWb != null && manualPost

    private fun applyManualWb(b: CaptureRequest.Builder) {
        val kt = manualWb ?: return
        if (manualWbNeutral == null) {
            val (i1, i2) = ill(); val m = calMats()
            val n = SensorColor.neutralFor(m[2], m[3], i1, i2, kt[0], kt[1]) ?: return
            manualWbCcm = SensorColor.ccm(m[0], m[1], m[2], m[3], i1, i2, n) ?: return
            manualWbNeutral = n
            Log.i(TAG, "manual WB %.0f K tint %.0f: neutral %.3f/1/%.3f".format(java.util.Locale.US, kt[0], kt[1], n[0], n[2]))
        }
        val n = manualWbNeutral ?: return; val ccm = manualWbCcm ?: return
        b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
        b.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
        b.set(CaptureRequest.COLOR_CORRECTION_GAINS, android.hardware.camera2.params.RggbChannelVector(1f / n[0], 1f, 1f, 1f / n[2]))
        val r = Array(9) { android.util.Rational(Math.round(ccm[it] * 10000f), 10000) }
        b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, android.hardware.camera2.params.ColorSpaceTransform(r))
    }
    private val pwbActive get() = pwbWanted && pwb != null
    /** 1.4.3: video keeps the camera's own (multi-frame) noise reduction, as its setting says. */
    val inVideo get() = video != null
    /** Shown by Camera info and the diagnostics: whether Safelight or the phone sets the white balance. */
    val ownWb get() = pwbActive
    @Volatile var wbDiag = "phone AWB"
        private set

    private fun calMats(): Array<FloatArray?> {
        val c = chars ?: return arrayOfNulls(4)
        fun m9(t: android.hardware.camera2.params.ColorSpaceTransform?) = t?.let { x -> FloatArray(9) { x.getElement(it % 3, it / 3).toFloat() } }
        return arrayOf(m9(c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)), m9(c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)),
            m9(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)), m9(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)))
    }
    private fun ill(): Pair<Int, Int> = (chars?.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: 21) to
        (chars?.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2) ?: 17).toInt()

    private fun pwbAcquire(result: TotalCaptureResult) {
        if (!pwbWanted) { pwbFrames = 0; if (pwb != null) { pwb = null; updateRepeating() }; return }
        if (pwb != null) return
        if (result.get(CaptureResult.CONTROL_AWB_MODE) == CaptureResult.CONTROL_AWB_MODE_OFF) return
        val g = result.get(CaptureResult.COLOR_CORRECTION_GAINS) ?: return
        pwbFrames++
        val st = result.get(CaptureResult.CONTROL_AWB_STATE)
        if ((st == CaptureResult.CONTROL_AWB_STATE_CONVERGED && pwbFrames >= 6) || pwbFrames >= 45) {
            pwb = PhotoWb(floatArrayOf(g.red, (g.greenEven + g.greenOdd) / 2f, g.blue), settle = true).also { it.keepWarm = ownWbKeep }
            Log.i(TAG, "own WB starts from the phone's AWB: %.2f/%.2f (AWB state %s after %d frames)".format(java.util.Locale.US, g.red, g.blue, st, pwbFrames))
            updateRepeating()
        }
    }

    /** From the preview's meter (GL thread): the cast left in the camera's picture (NaN: too dark to judge). */
    fun onWbCast(ab: Float, gm: Float) {
        val h = handler ?: return
        h.post {
            val wb = pwb
            if (wb == null || !pwbActive) {
                if (manualWbOn) { wbDiag = manualWb?.let { "set by hand: %.0f K, tint %.0f".format(java.util.Locale.US, it[0], it[1]) } ?: ""; return@post }
                wbDiag = "phone AWB (" + when {
                    !ownWbAllowed -> "Camera's white balance chosen"
                    awbMode != CaptureRequest.CONTROL_AWB_MODE_AUTO -> "white balance preset"
                    !manualPost -> "camera allows no manual colour"
                    !paeWanted -> "video or flash"
                    else -> "settling"
                } + ")"
                return@post
            }
            // 1.5.65: torch-lit pre-flash frames are a reading of the flash's colour, not a change of the room.
            if (torchMetering) {
                val lit = torchLitFrames >= 3 || android.os.SystemClock.uptimeMillis() - torchStart > 350
                if (lit && !ab.isNaN() && !gm.isNaN()) torchCasts += floatArrayOf(ab, gm)
                return@post
            }
            if (!ab.isNaN() && !gm.isNaN()) lastAmbCast = floatArrayOf(ab, gm)
            if (aeLock) return@post
            wb.keepWarm = ownWbKeep
            val (i1, i2) = ill(); val m = calMats()
            val cct = PhotoWb.cct(m[2], m[3], i1, i2, wb.neutral())
            if (wb.step(ab, gm, cct)) updateRepeating()
            wbDiag = "own WB gains %.2f/1/%.2f  %.0f K  cast %.2f/%.2f".format(java.util.Locale.US, wb.gains[0], wb.gains[2], cct, ab, gm)
        }
    }

    /**
     * 1.5.12: a DngCreator whose AsShotNeutral is the light's neutral when Safelight set the white balance (AWB off): the
     * HAL's SENSOR_NEUTRAL_COLOR_POINT, which DngCreator copies, isn't it then. 1.5.13: measured on the frame ([RawNeutral]).
     */
    private fun dngCreator(c: CameraCharacteristics, res: CaptureResult, rotation: Int, front: Boolean, frame: RawFrame?, flash: Boolean = false): DngCreator {
        val d = DngCreator(c, res).setOrientation(exifOrientation(rotation, front))
        try {
            val g = res.get(CaptureResult.COLOR_CORRECTION_GAINS)
            if (res.get(CaptureResult.CONTROL_AWB_MODE) == CaptureResult.CONTROL_AWB_MODE_OFF && g != null && frame != null) {
                val gg = (g.greenEven + g.greenOdd) / 2f
                // 1.5.66: a flash photo's white is the one the pre-flash decided (the frame's reading is fooled by a
                // scene of one colour, see [flashFrameWb]).
                val seed = floatArrayOf(gg / g.red, 1f, gg / g.blue)
                // 1.5.85: a white balance set in Kelvin is the photographer's: the DNG says that one too.
                val n = if (flash || manualWbOn) seed else RawNeutral.estimate(frame, seed)
                dngNeutrals[d] = n
                Log.i(TAG, "DNG AsShotNeutral %.3f/%.3f/%.3f (gains %.3f/%.3f, HAL %s)".format(java.util.Locale.US, n[0], n[1], n[2], gg / g.red, gg / g.blue,
                    res.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.joinToString { "%.3f".format(java.util.Locale.US, it.toFloat()) }))
            }
        } catch (e: Exception) { Log.w(TAG, "DNG neutral", e) }
        return d
    }

    /**
     * 1.5.57 (Tom's concert-hall photo, 12 Dec): the JPEG was strongly orange while his raw editor, on the DNG's own
     * white point, showed the walls nearly neutral. The DNG's neutral is measured on the RAW frame ([RawNeutral]); the
     * develop used the preview loop's gains, which hadn't caught up (about 0.5 ln R/B too warm). RAW photos under our
     * auto white balance now develop from the measured neutral, keeping Natural's warmth as the loop does, and the loop
     * takes the measured gains so the preview follows.
     */
    /**
     * 1.5.66 (Tom's flash photo on 1.5.65, 14 Dec: Safelight's JPEG had a bluish bowl next to the phone's own JPEG of the
     * same shot): 1.5.65 developed RAW flash photos from the white point measured on the frame ([RawNeutral]), and
     * learned the LED's colour from it. On a scene that is mostly warm wood that measurement reads the wood as the
     * light, so it cooled the picture by its full 0.3 ln allowance. A flash photo now develops from the white balance
     * the pre-flash decided (as the phone's own JPEG does) and the DNG says the same; the frame's reading is only logged.
     */
    private fun flashFrameWb(frame: RawFrame, n: FloatArray?, cap: InFlight) {
        val planned = cap.flashWb ?: return
        if (n == null || n.any { !(it > 0f) }) return
        // 1.5.172: a photo lit almost only by the flash shows the LED's colour on its own white things: it teaches
        // the LED's colour (the photo itself keeps the planned white balance, see 1.5.66).
        val read = try { RawNeutral.estimate(frame, planned) } catch (e: Exception) { null }
        Log.i(TAG, "flash photo WB: planned %.3f/%.3f, frame read %s, share %.2f".format(java.util.Locale.US, planned[0], planned[2],
            read?.let { "%.3f/%.3f".format(java.util.Locale.US, it[0] / it[1], it[2] / it[1]) } ?: "-", cap.flashShare))
        if (read != null && read.all { it > 0f } && cap.flashShare >= FlashWb.FRAME_LEARN_SHARE) {
            val nn = floatArrayOf(read[0] / read[1], 1f, read[2] / read[1])
            handler?.post { learnFlashLed(nn, "RAW flash photo", keepGm = false) }
        }
    }

    private fun rebalanceToFrame(frame: RawFrame, n: FloatArray?, c: CameraCharacteristics, adopt: Boolean = true) {
        val wb = pwb
        if (n == null) return
        if (adopt && (wb == null || !pwbActive)) return
        if (!adopt && !flashWbWanted) return
        val (i1, i2) = ill(); val m = calMats()
        val cct = PhotoWb.cct(m[2], m[3], i1, i2, n)
        val keep = if (cct.isNaN()) 0f else (wb?.keepWarm ?: ownWbKeep) * ((5000f - cct) / 2500f).coerceIn(0f, 1f)
        val gr = kotlin.math.exp(keep / 2f) / n[0]; val gb = kotlin.math.exp(-keep / 2f) / n[2]
        val before = floatArrayOf(frame.gains[frame.cfaColor.indexOf(0)], frame.gains[frame.cfaColor.indexOf(2)])
        val ccm = SensorColor.ccm(m[0], m[1], m[2], m[3], i1, i2, floatArrayOf(1f / gr, 1f, 1f / gb)) ?: return
        for (pos in 0..3) frame.gains[pos] = when (frame.cfaColor[pos]) { 0 -> gr; 2 -> gb; else -> 1f }
        ccm.copyInto(frame.ccm)
        frame.wbRebalanced = kotlin.math.abs(kotlin.math.ln(gr / before[0])) >= PhotoWb.ADOPT || kotlin.math.abs(kotlin.math.ln(gb / before[1])) >= PhotoWb.ADOPT
        Log.i(TAG, "RAW develop WB from the frame: gains %.3f/%.3f (loop %.3f/%.3f), %.0f K, keep %.2f".format(
            java.util.Locale.US, gr, gb, before[0], before[1], cct, keep))
        if (adopt && wb != null && c === chars) handler?.post { if (pwb === wb && wb.adopt(gr, gb)) updateRepeating() }
    }

    /** 1.5.31: the camera-native neutral of daylight (D65 from the sensor's calibration), for a flash-lit photo. */
    private fun flashNeutral(): FloatArray? {
        val m = calMats(); val (i1, i2) = ill()
        val t1 = SensorColor.illuminantCct(i1); val t2 = SensorColor.illuminantCct(i2)
        val cm = (if (t1 >= t2) m[2] else m[3]) ?: return null
        val n = SensorColor.mulVec(cm, floatArrayOf(0.9505f, 1f, 1.089f))
        if (n[1] <= 0f || n[0] <= 0f || n[2] <= 0f) return null
        return floatArrayOf(n[0] / n[1], 1f, n[2] / n[1])
    }

    /**
     * 1.5.144 (Tom: "switch to flash balance when using flash, irrespective of what the look says"): Settings ›
     * Photo › Flash white balance (on by default). On: a flash photo always gets the flash's white balance, also when
     * the look or the WB menu says Daylight, Tungsten or a Kelvin. Off: only with WB on Auto (as before).
     */
    @Volatile var flashWbOverLook = true
    /** 1.5.42: the flash's white balance whenever white balance is on Auto (also with "Camera's", which left the lamp's). */
    private val flashWbWanted get() = manualPost && !phoneSession && (flashWbOverLook || (awbMode == CaptureRequest.CONTROL_AWB_MODE_AUTO && manualWb == null))

    /** 1.5.65: the flash photo's planned neutral and flash share (for the RAW frame check), from [applyFlashWb]. */
    private var lastFlashWb: Pair<FloatArray, Float>? = null

    private fun applyFlashWb(b: CaptureRequest.Builder) {
        // 1.5.65: the LED's measured colour (learned from pre-flashes and RAW flash photos), else the calibration's D65.
        val nf = ledNeutral() ?: return
        // 1.5.42: mixed light: between the room's neutral (our white balance) and the flash's, by the flash's share.
        val share = flashShare()
        val na = pwb?.neutral()
        val n = if (na == null) nf else FlashWb.mix(nf, na, share)
        lastFlashWb = n to share
        Log.i(TAG, "flash share %.2f, LED %.3f/%.3f (%s)".format(java.util.Locale.US, share, nf[0], nf[2], if (flashLed != null) "learned from $flashLedCount" else "D65"))
        val (i1, i2) = ill(); val m = calMats()
        val ccm = SensorColor.ccm(m[0], m[1], m[2], m[3], i1, i2, n) ?: return
        b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
        b.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
        b.set(CaptureRequest.COLOR_CORRECTION_GAINS, android.hardware.camera2.params.RggbChannelVector(1f / n[0], 1f, 1f, 1f / n[2]))
        val r = Array(9) { android.util.Rational(Math.round(ccm[it] * 10000f), 10000) }
        b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, android.hardware.camera2.params.ColorSpaceTransform(r))
        Log.i(TAG, "flash WB gains %.2f/1/%.2f".format(java.util.Locale.US, 1f / n[0], 1f / n[2]))
    }

    /** AWB off, our gains and the sensor-calibrated colour matrix for them. */
    private fun applyOwnWb(b: CaptureRequest.Builder) {
        val wb = pwb ?: return
        if (pwbCcmVersion != wb.version || pwbCcm == null) {
            val (i1, i2) = ill(); val m = calMats()
            pwbCcm = SensorColor.ccm(m[0], m[1], m[2], m[3], i1, i2, wb.neutral())
            pwbCcmVersion = wb.version
        }
        val ccm = pwbCcm ?: return   // no calibration: leave the phone in charge
        b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
        b.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
        b.set(CaptureRequest.COLOR_CORRECTION_GAINS, android.hardware.camera2.params.RggbChannelVector(wb.gains[0], 1f, 1f, wb.gains[2]))
        val r = Array(9) { android.util.Rational(Math.round(ccm[it] * 10000f), 10000) }
        b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, android.hardware.camera2.params.ColorSpaceTransform(r))
    }

    /** While the phone's AE still runs: once it has settled, take its exposure and the brightness it gives as the start. */
    private fun vaeAcquire(result: TotalCaptureResult, exp: Long, iso: Int) {
        val ae = vae ?: return
        if (ae.running) return
        vaeFrames++
        val st = result.get(CaptureResult.CONTROL_AE_STATE)
        val settled = st == CaptureResult.CONTROL_AE_STATE_CONVERGED || st == CaptureResult.CONTROL_AE_STATE_LOCKED || st == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
        val fresh = android.os.SystemClock.elapsedRealtime() - vaeMeanAt < 500
        if (fresh && ((settled && vaeFrames >= 8) || vaeFrames >= 60)) {
            ae.start(exp, iso, vaeMean)
            vaeStepAt = android.os.SystemClock.elapsedRealtime()
            updateRepeating()
        }
    }

    /** One request (AF trigger): high-speed sessions only take bursts made for them. */
    private fun submitOnce(s: CameraCaptureSession, req: CaptureRequest) {
        if (s is android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession) s.captureBurst(s.createHighSpeedRequestList(req), null, handler)
        else s.capture(req, null, handler)
    }

    private fun pick43(sizes: Array<Size>, maxWidth: Int): Size {
        val ok = sizes.filter { abs(it.width * 3 - it.height * 4) < 8 && it.width <= maxWidth }
        return (ok.ifEmpty { sizes.toList() }).maxByOrNull { it.width * it.height }!!
    }

    fun close() {
        handler!!.post { whenDelivered { generation++; closeOnThread(); aim.stop() } }
    }

    // 1.5.148 (Tom opens the gallery right after the shutter): closing the camera threw away a shot still on its way.
    // Closing (and opening another camera, which closes this one) now waits until every shot has arrived.
    private val delivered = Delivered({ inFlight.isEmpty() && !settingUp }, { android.os.SystemClock.uptimeMillis() }) { ms, run -> handler!!.postDelayed(run, ms) }
    /** A capture was asked for but isn't requested yet (its pre-flash is running). */
    @Volatile private var settingUp = false

    // 1.5.197: a press is taken at once, also while the last photo's exposure runs, or refused; never kept.
    /** When the exposures asked for so far are over (uptime). */
    @Volatile private var sensorFreeAt = 0L
    /** Milliseconds until the sensor could start another photo; [ShutterGate.UNKNOWN] while a photo is being prepared. */
    fun sensorWait(): Long = if (settingUp || unstarted >= ShutterGate.MAX_UNSTARTED) ShutterGate.UNKNOWN else (sensorFreeAt - android.os.SystemClock.uptimeMillis()).coerceAtLeast(0L)
    /** Photos can be taken: the camera is open with its photo outputs. */
    val ready get() = session != null && jpegReader != null
    /** Photos asked for whose exposure hasn't begun: more than a few means the camera is behind, and another would come late. */
    @Volatile private var unstarted = 0
    private fun countUnstarted() { unstarted = inFlight.count { it.ts < 0 } }
    private fun sensorBusy(ns: Long?) { sensorFreeAt = ShutterGate.freeAt(sensorFreeAt, android.os.SystemClock.uptimeMillis(), ns) }

    private fun whenDelivered(run: () -> Unit) {
        delivered.whenDone(CLOSE_WAIT_MS + (manualExposureNs ?: 0L) / 1_000_000L, run)
        quiet()
    }

    /** While closing waits nobody draws the live picture: its frames must not fill the buffers the photo needs. */
    private fun quiet() {
        if (!delivered.pending) return
        if (settingUp) { handler!!.postDelayed({ quiet() }, 30L); return }  // the pre-flash still meters on them
        try { session?.stopRepeating() } catch (e: Exception) { Log.w(TAG, "stop live view", e) }
    }

    /** Runs actions, in order, once [done] says so or the wait is over; at once if nothing is waited for. One thread only. */
    class Delivered(private val done: () -> Boolean, private val now: () -> Long, private val later: (Long, Runnable) -> Unit) {
        private val waiting = ArrayDeque<() -> Unit>()
        private var until = 0L
        val pending get() = waiting.isNotEmpty()

        fun whenDone(maxMs: Long, run: () -> Unit) {
            if (waiting.isEmpty() && done()) { run(); return }
            waiting.addLast(run)
            if (waiting.size == 1) { until = now() + maxMs; tick() }
        }

        private fun tick() {
            if (!done() && now() < until) { later(30L, Runnable { tick() }); return }
            while (waiting.isNotEmpty()) waiting.removeFirst()()
        }
    }

    /** Close and stop the camera thread for good (activity destroyed). */
    fun release() {
        handler!!.post { generation++; closeOnThread(); thread.quitSafely() }
    }

    private fun closeOnThread() {
        // 1.5.19: shots still on their way: keep those that have their picture (a missing RAW → JPEG only), drop the rest.
        if (inFlight.isNotEmpty()) {
            inFlight.forEach { it.rawFailed = true }
            deliverReady()
            if (inFlight.isNotEmpty()) Log.w(TAG, "camera closed with ${inFlight.size} shot(s) unfinished")
            inFlight.clear(); inFlightCount = 0
        }
        settingUp = false; unstarted = 0; sensorFreeAt = 0L
        parkedJpeg.clear(); parkedRaw.clear()
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        session = null; device = null; highSpeed = false; vae = null; pae = null; pwb = null; pwbFrames = 0
        jpegReader?.close(); rawReader?.close(); jpegReader = null; rawReader = null
        negReader?.close(); negReader = null; negRec = null; negativeRawSize = null
        rawView?.stop(); rawView = null
        matching = false; dropMatch()
        heldRaw.forEach { try { it.close() } catch (_: Exception) {} }; heldRaw.clear(); stillTs.clear(); stillAwaiting = 0
        if (idleReader != null) { idleReader?.close(); idleReader = null; previewSurface = null }
        previewSurface?.release(); previewSurface = null
    }

    // ---------- exposure ----------

    /** Set manual values (null = auto). If only one is manual, the other follows the last meter reading. */
    fun setManual(exposureNs: Long?, iso: Int?) {
        // In video the sensor itself runs manual, so later readings are no meter: keep the last auto one.
        if (!isManual) { refExp = lastMeteredExp; refIso = lastMeteredIso }
        manualExposureNs = exposureNs
        manualIso = iso
        handler?.post { updateRepeating() }
    }

    /**
     * 1.5.195 (Tom: a cheaper live picture after some time unused): every second frame is used, so copying
     * it and drawing the film on it halve (left out in [RawViewfinder]; 1.5.203: the sensor itself slows where it can). The exposure stays the same. Photo mode only.
     */
    @Volatile var viewFps = 30
        private set
    @Volatile private var slowSensor = false
    /** 1.5.199: frames a second of the live picture ([ViewRate]); [sensor]: the sensor may slow down with it. */
    fun setViewFps(fps: Int, sensor: Boolean = false) {
        if (viewFps == fps && slowSensor == sensor) return
        slowSensor = sensor; viewFps = fps; rawView?.fps = fps
        handler?.post { if (session != null && video == null) updateRepeating() }
    }
    private fun viewFrameNs() = if (video == null) 1_000_000_000L / viewFps else 33_333_333L
    /** 1.5.208, battery test: the next openings take the live picture from the RAW sensor (true) or the phone's stream (false), whatever is set. */
    @Volatile var testRaw: Boolean? = null
    /** 1.5.208, battery test: the light viewfinder isn't compared with the RAW meanwhile. */
    @Volatile var testNoMatch = false
    /** Film video in [m] can come from this camera's RAW sensor. */
    fun rawVideoFits(m: VideoMode): Boolean = !front && !rawVideoRefused && chars?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.RAW_SENSOR)
        ?.maxByOrNull { it.width * it.height }?.let { VideoPlan.rawFits(m, it.width, it.height) } == true
    /** A session is open, for photos or video. */
    val running get() = session != null
    /** Where the live picture comes from right now, as the battery log names it. */
    val source get() = if (rawView != null) "RAW sensor" else if (matching) "Lightweight" else "phone's stream"

    val isManual get() = manualSensor && (manualExposureNs != null || manualIso != null)

    /** The (exposure, ISO) pair a capture would use, or null for full auto. */
    fun resolvedManual(): Pair<Long, Int>? {
        if (!isManual) return null
        val c = chars ?: return null
        val isoR = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!
        val expR = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!
        val metered = if (video != null) refExp.toDouble() * refIso else meteredProduct()
        val iso = manualIso ?: (metered / manualExposureNs!!).toInt()
        val exp = manualExposureNs ?: (metered / manualIso!!).toLong()
        return exp.coerceIn(expR.lower, expR.upper) to iso.coerceIn(isoR.lower, isoR.upper)
    }

    /**
     * The preview always runs auto-exposure, so the scene is metered continuously. Manual values are
     * applied to the still capture only; the preview shows their effect as a shader gain.
     */
    private fun applyExposure(b: CaptureRequest.Builder, preview: Boolean, flash: Boolean = false) {
        val ae = pae
        if (ae != null && preview && paeTracking && isManual) {
            // 1.3.7: manual exposure, shown by the sensor itself (as far as a live frame allows: at most 1/15 s, the
            // ISO making up the rest), not by brightening a frame the phone exposed for something else.
            val m = resolvedManual()
            if (m != null) {
                val exp = minOf(m.first, PhotoAe.SLOWEST_NS)
                val isoR = chars?.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                val iso = (m.second.toDouble() * m.first / exp).toInt().let { if (isoR != null) it.coerceIn(isoR.lower, isoR.upper) else it }
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(exp, viewFrameNs()))
                return
            }
        }
        if (ae != null && paeActive) {
            // 1.3.5: our own exposure, the same on the preview and the photo.
            val (exp, iso) = ae.split()
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(exp, if (preview) viewFrameNs() else 33_333_333L))
            return
        }
        val m = if (preview) null else resolvedManual() ?: (if (flash) null else phoneMinSplit())
        if (m == null) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            if (chars?.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true) b.set(CaptureRequest.CONTROL_AE_LOCK, aeLock || flashLocked)
            // 1.5.122: hold-to-record keeps the white balance too.
            if (chars?.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true) b.set(CaptureRequest.CONTROL_AWB_LOCK, awbLock)
            // Highlight guard: the same compensation on the preview and the photo it meters for.
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, if (phoneSession) phoneSteps() else if (video == null) hlSteps else 0)
            return
        }
        val (exp, iso) = m
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(exp, 33_333_333L))
        keepBoost(b)
    }

    /**
     * 1.5.167: Min shutter with the Standard camera look: the phone keeps metering on the preview; a photo it would take
     * slower than the minimum is taken at the minimum with more ISO, everything else still the phone's. Null: not needed.
     */
    private fun phoneMinSplit(): Pair<Long, Int>? {
        if (!phoneSession || video != null || !manualSensor || isManual) return null
        val c = chars ?: return null
        val isoR = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: return null
        val expR = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return null
        return minShutterSplit(lastMeteredExp, lastMeteredIso, minShutterNs, isoR.upper, expR.lower)
    }

    /** The phone's exposure can include digital gain after the RAW ([lastBoost], %): a photo with its exposure set needs the same. */
    @Volatile private var lastBoost = 100
    private fun keepBoost(b: CaptureRequest.Builder) {
        val r = chars?.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE) ?: return
        if (phoneSession && video == null) b.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, lastBoost.coerceIn(r.lower, r.upper))
    }

    /**
     * 1.3.3: per preview frame: its sensor timestamp, exposure × ISO and (1.3.6) the inverse of its reported tone curve
     * ([CamDecode]). Camera thread. The renderer matches it to the frame it draws.
     */
    @Volatile var frameSink: ((Long, Double, CamDecode?) -> Unit)? = null

    // 1.3.6: the camera's reported tone curve, inverted ([CamDecode]); rebuilt only when the curve changes.
    private var curveXs: Array<FloatArray>? = null
    private var curveYs: Array<FloatArray>? = null
    private var curveDec: CamDecode? = null
    /**
     * 1.3.8: the camera's image is read as plain sRGB again (null = sRGB everywhere), as every look was made for.
     * Inverting the curve the camera reports (1.3.6) lifted shadows about 2 stops and took ~25 % of the colour out:
     * that curve isn't the whole of the phone's processing (it overstated the shadow toe 3–4× against the RAW
     * calibration). The banding fix stays: no tone-curve request (FAST) and Safelight's own exposure.
     */
    @Synchronized private fun decodeOf(res: CaptureResult): CamDecode? {
        if (!CamDecode.USE_REPORTED) return null
        val c = res.get(CaptureResult.TONEMAP_CURVE) ?: return null
        val xs = Array(3) { ch -> FloatArray(c.getPointCount(ch)) { c.getPoint(ch, it).x } }
        val ys = Array(3) { ch -> FloatArray(c.getPointCount(ch)) { c.getPoint(ch, it).y } }
        val px = curveXs; val py = curveYs
        if (px != null && py != null && (0..2).all { xs[it].contentEquals(px[it]) && ys[it].contentEquals(py[it]) }) return curveDec
        curveXs = xs; curveYs = ys; curveDec = CamDecode.fromCurve(xs, ys)
        return curveDec
    }

    // ---------- 1.3.4 diagnostics ----------
    private val dRows = arrayOfNulls<String>(600)
    private var dI = 0
    @Volatile var diagLast = ""
        private set
    /** Per preview frame, as the camera reported it, oldest first. */
    fun frameLogCsv(): String = synchronized(dRows) {
        val sb = StringBuilder("sensorTs,expNs,iso,postRawBoostPct,aeCompSteps,aeState,tonemapMode,curveReported,digitalZoomCrop,awbMode,awbState,gainR,gainG,gainB\n")
        val n = minOf(dI, dRows.size)
        for (k in 0 until n) sb.append(dRows[(dI - n + k) % dRows.size]).append('\n')
        sb.toString()
    }
    /** Camera facts for the diagnostics file. */
    fun diagInfo(): String = "tonemap modes ${tonemapModes.joinToString()} · max curve points $maxCurvePoints · comp step ${compStepEv()} · guard steps $hlSteps" +
        " · own AE ${paeActive} (${pae?.split()?.let { "${it.first} ns, ISO ${it.second}" } ?: "-"})\n" +
        "tonemap curve the camera reports (green, first 12 points): $diagCurve"
    @Volatile private var diagCurve = "none"

    private fun applyCommon(b: CaptureRequest.Builder, preview: Boolean = false) {
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AWB_MODE, awbMode)
        if (manualWbOn) applyManualWb(b) else if (pwbActive) applyOwnWb(b)
        applyFocus(b)
        applyMetering(b)
        // Same field of view for preview and stills.
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        // 1.3.9: no phone sharpening on the preview stream (and so on video): photos are developed from RAW without it,
        // and its haloed edges were part of what made the film looks read as digital. Stills keep the phone's choice.
        if (preview && !phoneSession) {
            // 1.4.3: our own noise reduction runs on the preview (FilmRenderer.nrFs): the camera's is off there.
            // Not in high-speed video (no GL pass budget). Stills keep the camera's (JPEG); RAW has its own.
            val nrModes = chars?.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
            if (ownPreviewNr && video == null && !highSpeed && CaptureRequest.NOISE_REDUCTION_MODE_OFF in nrModes)
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
            val edges = chars?.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
            if (CaptureRequest.EDGE_MODE_OFF in edges) b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        }
        chars?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let {
            b.set(CaptureRequest.SCALER_CROP_REGION, Rect(0, 0, it.width(), it.height()))
        }
        // 1.5.71: a logical camera's other lens (ultra-wide below 1×, its tele above).
        if (zoomRatio != 1f) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
        beautyKeys.let { if (it.isNotEmpty()) OplusBeauty.applyOff(b, it) }
        if (neutral) {
            // 1.3.6: no tone curve request. This phone ignored ours and, in contrast-curve mode, applied one that sent
            // every shadow under ~5 % to black; its normal curve keeps them, and [CamDecode] undoes it per frame.
            b.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED)
            b.set(CaptureRequest.CONTROL_EFFECT_MODE, CaptureRequest.CONTROL_EFFECT_MODE_OFF)
        }
    }

    /**
     * 1.5.56 (Tom: beauty filters on the selfie camera): a photo without RAW (front camera, JPEG only) gets the camera's
     * lightest noise reduction and no edge sharpening; [JpegDenoise] and our sharpening do that work, as for RAW.
     */
    private fun applyOwnStillProcessing(b: CaptureRequest.Builder) {
        val nr = chars?.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
        listOf(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL, CaptureRequest.NOISE_REDUCTION_MODE_OFF).firstOrNull { it in nr }
            ?.let { b.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
        val edges = chars?.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
        if (CaptureRequest.EDGE_MODE_OFF in edges) b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        // No face-priority scene processing (some HALs smooth faces there).
        b.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED)
    }

    private fun neutralStatus(result: TotalCaptureResult) {
        if (statusReported) return
        statusReported = true
        val req = false // 1.3.6: no tone curve is requested any more (CamDecode undoes the reported one)
        val mode = result.get(CaptureResult.TONEMAP_MODE)
        val honoured = req && (mode == CaptureResult.TONEMAP_MODE_CONTRAST_CURVE || mode == CaptureResult.TONEMAP_MODE_PRESET_CURVE)
        val names = mapOf(0 to "CONTRAST_CURVE", 1 to "FAST", 2 to "HIGH_QUALITY", 3 to "GAMMA_VALUE", 4 to "PRESET_CURVE")
        val detail = "available: ${tonemapModes.joinToString { names[it] ?: "$it" }} · max curve points $maxCurvePoints · camera reports ${names[mode] ?: mode}"
        main.post { listener.onNeutralStatus(req, honoured, detail) }
    }

    private fun afAvailable(mode: Int) = chars?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.contains(mode) == true

    private fun applyFocus(b: CaptureRequest.Builder) {
        // A tapped point wins over the face / eye being followed.
        val r = focusRegion ?: trackRegion
        val mode = effectiveFocusMode
        when {
            mode == "manual" -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDiopters.coerceIn(0f, minFocusDiopters))
                return
            }
            // Single and locked: AUTO never moves the lens unless triggered, so it stays where it is.
            (mode == "single" || afLock || focusRegion != null) && afAvailable(CaptureRequest.CONTROL_AF_MODE_AUTO) ->
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            afAvailable(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) ->
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
        if (r != null && (chars?.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(r))
    }

    /** Average: the camera's default (whole frame); centre: middle half; spot: a small square at the spot point. */
    private fun applyMetering(b: CaptureRequest.Builder) {
        if ((chars?.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) <= 0) return
        val active = chars?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val rect = when (meteringMode) {
            "centre" -> Rect(active.left + active.width() / 4, active.top + active.height() / 4,
                active.right - active.width() / 4, active.bottom - active.height() / 4)
            "spot" -> sensorSquare(spotU, spotV, 0.03f)
            else -> null
        } ?: return
        b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX)))
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        private var n = 0
        private var lastGain = 1f
        override fun onCaptureFailed(s: CameraCaptureSession, req: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
            negRec?.onCameraTrouble("capture failed (reason ${failure.reason})")
        }
        override fun onCaptureBufferLost(s: CameraCaptureSession, req: CaptureRequest, target: android.view.Surface, frame: Long) {
            negRec?.onCameraTrouble(if (target == negReader?.surface) "RAW frame lost" else "preview frame lost")
        }
        override fun onCaptureCompleted(s: CameraCaptureSession, req: CaptureRequest, result: TotalCaptureResult) {
            askMatch()
            negRec?.onResult(result)
            rawView?.onResult(result)
            // 1.5.125: rolling-shutter readout time and exposure, for the gyro stabiliser.
            result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)?.let { rsSkewNs = it }
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastExposureNs = it }
            gyro?.let { g -> g.skewNs = rsSkewNs; g.exposureNs = lastExposureNs; g.sensorDegrees = sensorOrientation }
            neutralStatus(result)
            result.get(CaptureResult.CONTROL_AE_STATE)?.let { lastAeState = it }
            if (torchMetering && result.get(CaptureResult.FLASH_STATE) == CaptureResult.FLASH_STATE_FIRED) torchLitFrames++
            lastFlashState = result.get(CaptureResult.FLASH_STATE) ?: -1
            if (faceWanted && faceMode > 0 && (n % 2 == 0)) reportFaces(result)
            val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
            lastMeteredExp = exp; lastMeteredIso = iso
            lastBoost = result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100
            result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { lastFocusDiopters = it }
            compEv = (result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION) ?: 0) * (compStepEv() ?: 0f)
            frameSink?.let { sink ->
                val ts = result.get(CaptureResult.SENSOR_TIMESTAMP)
                if (ts != null) {
                    if (dI % 30 == 0) diagCurve = result.get(CaptureResult.TONEMAP_CURVE)?.let { c ->
                        val n = c.getPointCount(android.hardware.camera2.params.TonemapCurve.CHANNEL_GREEN)
                        "$n points: " + (0 until minOf(n, 12)).joinToString(" ") { val pt = c.getPoint(android.hardware.camera2.params.TonemapCurve.CHANNEL_GREEN, it); "%.5f>%.4f".format(java.util.Locale.US, pt.x, pt.y) }
                    } ?: "not reported"
                    // 1.5.115: the RAW viewfinder's frames are NegLog-coded, stamped with this same sensor timestamp.
                    val dec = if (rawView != null) CamDecode.NEGATIVE else decodeOf(result)
                    val log = dec != null
                    sink(ts, exp.toDouble() * iso, dec)
                    val boost = result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST)
                    val row = "$ts,$exp,$iso,${boost ?: ""},${result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION) ?: ""}," +
                        "${result.get(CaptureResult.CONTROL_AE_STATE) ?: ""},${result.get(CaptureResult.TONEMAP_MODE) ?: ""},${if (log) 1 else 0}," +
                        (result.get(CaptureResult.SCALER_CROP_REGION)?.flattenToString() ?: "").replace(',', ' ') + "," +
                        "${result.get(CaptureResult.CONTROL_AWB_MODE) ?: ""},${result.get(CaptureResult.CONTROL_AWB_STATE) ?: ""}," +
                        (result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { "%.3f,%.3f,%.3f".format(java.util.Locale.US, it.red, (it.greenEven + it.greenOdd) / 2f, it.blue) } ?: ",,")
                    synchronized(dRows) { dRows[dI % dRows.size] = row; dI++ }
                    diagLast = (if (paeActive) "own AE  " else "phone AE  ") + "ISO $iso  1/${if (exp > 0) Math.round(1e9 / exp) else 0}  boost ${boost ?: "—"}  comp ${result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION) ?: 0}"
                }
            }
            vaeAcquire(result, exp, iso)
            paeAcquire(result, exp, iso)
            pwbAcquire(result)
            if (n % 6 == 0) result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { g ->
                // 1.5.89 (Tom): the colour temperature the white balance is set for right now, shown in the WB menu.
                val gg = (g.greenEven + g.greenOdd) / 2f
                if (g.red > 0f && g.blue > 0f) { val (i1, i2) = ill(); val m = calMats(); liveCct = SensorColor.cctOf(m[2], m[3], i1, i2, floatArrayOf(gg / g.red, 1f, gg / g.blue)) }
            }
            if (n++ % 6 != 0) return
            // Shown and used as the photo will be taken.
            val (metE, metI) = phoneMinSplit() ?: (exp to iso)
            main.post { listener.onMetered(metE, metI) }
            val m = if (video != null) null else resolvedManual()
            // (manual × ISO) / what auto would use: the film exposure placed on the frame follows the manual offset.
            val gain = if (m == null) 1f
                else (m.first.toDouble() * m.second / meteredProduct()).toFloat().coerceIn(1f / 64f, 64f)
            if (abs(gain - lastGain) > 0.01f * lastGain) {
                lastGain = gain
                main.post { listener.onPreviewGain(gain) }
            }
        }
    }

    /** The live picture's request as it is now; a RAW viewfinder's target included. */
    private fun previewRequest(cd: CameraDevice, vs: VideoSetup?): CaptureRequest.Builder {
        val b = cd.createCaptureRequest(if (vs != null) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
        b.addTarget(previewSurface!!)
        // 1.5.115: the RAW viewfinder's frames come with every preview frame.
        val rrView = rawReader
        if (rawView != null && rawInSession && rrView != null) {
            b.addTarget(rrView.surface)
            b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        }
        applyCommon(b, preview = true)
        applyExposure(b, preview = true)
        if (vs != null) applyVideo(b, vs)
        // 1.5.203 (Tom's battery test: 79 mA less): the sensor slows too. Only with our own exposure: the phone's would
        // take the longer frames for longer shutter times, and the photo with them. Without [RawViewfinder] only the sensor can leave frames out.
        else if ((slowSensor || rawView == null) && viewFps <= ViewRate.SLOW && b.get(CaptureRequest.CONTROL_AE_MODE) == CaptureRequest.CONTROL_AE_MODE_OFF)
            ViewRate.sensorRange(chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty().map { it.lower..it.upper })
                ?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, android.util.Range(it.first, it.last)) }
        addNegative(b)
        applyFlashPreview(b)
        if (faceWanted && faceMode > 0 && !highSpeed) b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, faceMode)
        return b
    }

    private fun updateRepeating() {
        val s = session ?: return
        val cd = device ?: return
        try {
            val vs = video
            val b = previewRequest(cd, vs)
            if (s is android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession)
                s.setRepeatingBurst(s.createHighSpeedRequestList(b.build()), previewCallback, handler)
            else s.setRepeatingRequest(b.build(), previewCallback, handler)
        } catch (e: Exception) {
            Log.w(TAG, "repeating failed", e)
        }
    }

    // ---------- focus & metering ----------

    /** Focus mode: "single" · "continuous" · "manual" ([diopters] is used by manual only). */
    fun setFocusMode(mode: String, diopters: Float) {
        val changed = mode != focusMode
        focusMode = mode
        focusDiopters = diopters
        if (changed) { focusRegion = null; main.post { listener.onFocusReset() } }
        handler?.post {
            if (changed) handler.removeCallbacksAndMessages(FOCUS_TOKEN)
            updateRepeating()
            // Single focus: settle once now, then stay.
            if (changed && effectiveFocusMode == "single" && !afLock) triggerAf()
        }
    }

    /** Metering: "average" · "centre" · "spot" ((u, v) = the spot in the upright preview, 0..1). */
    fun setMetering(mode: String, u: Float, v: Float) {
        meteringMode = mode
        spotU = u.coerceIn(0f, 1f); spotV = v.coerceIn(0f, 1f)
        handler?.post { updateRepeating() }
    }

    @Volatile private var awbLock = false
    fun setAwbLock(on: Boolean) { awbLock = on; handler?.post { updateRepeating() } }

    fun setAeLock(on: Boolean) {
        aeLock = on
        handler?.post { updateRepeating() }
    }

    /** Lock keeps the current focus result: no new trigger and no return to continuous until unlocked. */
    fun setAfLock(on: Boolean) {
        afLock = on
        if (!on && effectiveFocusMode == "continuous") { focusRegion = null; main.post { listener.onFocusReset() } }
        handler?.post {
            handler.removeCallbacksAndMessages(FOCUS_TOKEN)
            updateRepeating()
        }
    }

    // ---------- face AF (0.9.5) ----------

    /** Switch camera-side face detection on or off (the preview results then arrive in Listener.onFaces). */
    fun setFaceDetect(on: Boolean) {
        if (faceWanted == on) return
        faceWanted = on
        if (!on) { trackRect = null; trackRegion = null }
        handler?.post { updateRepeating() }
    }

    /**
     * The face (or eye) autofocus follows: a rectangle (u0, v0, u1, v1) in the upright preview, or null to stop following.
     * A tapped focus point still wins; with an AF lock nothing moves. Single focus is re-triggered when the target moves.
     */
    fun setTrack(rect: FloatArray?) {
        if (afLock) return
        if (!Tracking.moved(trackRect, rect, 0.015f)) return
        trackRect = rect?.copyOf()
        val c = chars
        val active = c?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        trackRegion = if (rect == null || active == null) null else {
            val sr = FaceMap.rectToSensor(rect, sensorOrientation, front)
            val r = Rect(active.left + (sr[0] * active.width()).toInt(), active.top + (sr[1] * active.height()).toInt(),
                active.left + (sr[2] * active.width()).toInt(), active.top + (sr[3] * active.height()).toInt())
            if (r.width() < 8 || r.height() < 8) null else MeteringRectangle(r, MeteringRectangle.METERING_WEIGHT_MAX - 1)
        }
        handler?.post {
            updateRepeating()
            val now = android.os.SystemClock.uptimeMillis()
            if (trackRegion != null && effectiveFocusMode == "single" && focusRegion == null && now - lastTrackTrigger > 600) { lastTrackTrigger = now; triggerAf() }
        }
    }

    /** Forget a tapped focus point (the user picked a face instead): autofocus goes back to following the face. */
    fun releaseFocusPoint() {
        if (focusRegion == null) return
        focusRegion = null
        handler?.post { handler.removeCallbacksAndMessages(FOCUS_TOKEN); updateRepeating() }
    }

    private fun bestFaceMode(c: CameraCharacteristics): Int {
        val modes = c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES) ?: return 0
        return when {
            CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL in modes -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL
            CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE in modes -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE
            else -> 0
        }
    }

    private fun reportFaces(result: TotalCaptureResult) {
        val faces = result.get(CaptureResult.STATISTICS_FACES) ?: emptyArray()
        val active = chars?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val out = faces.filter { it.score >= 50 }.map { f ->
            val b = f.bounds
            FaceMap.rectToPreview(
                (b.left - active.left).toFloat() / active.width(), (b.top - active.top).toFloat() / active.height(),
                (b.right - active.left).toFloat() / active.width(), (b.bottom - active.top).toFloat() / active.height(),
                sensorOrientation, front,
            )
        }
        main.post { listener.onFaces(out) }
    }

    /** A square of half-size [halfFrac] × the short sensor side around (u, v) of the upright preview, in sensor coordinates. */
    private fun sensorSquare(u: Float, v: Float, halfFrac: Float): Rect? {
        val active = chars?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        val (sx, sy) = FaceMap.toSensor(u, v, sensorOrientation, front)
        val half = (min(active.width(), active.height()) * halfFrac).toInt()
        val cx = active.left + (sx * active.width()).toInt()
        val cy = active.top + (sy * active.height()).toInt()
        return Rect(
            (cx - half).coerceAtLeast(active.left), (cy - half).coerceAtLeast(active.top),
            (cx + half).coerceAtMost(active.right), (cy + half).coerceAtMost(active.bottom),
        )
    }

    private fun triggerAf() {
        val s = session ?: return
        val cd = device ?: return
        try {
            val vs = video
            val b = cd.createCaptureRequest(if (vs != null) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(previewSurface!!)
            // 1.5.115: the RAW viewfinder's frames come with every preview frame.
            val rrView = rawReader
            if (rawView != null && rawInSession && rrView != null) {
                b.addTarget(rrView.surface)
                b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            }
            applyCommon(b, preview = true)
            applyExposure(b, preview = true)
            if (vs != null) applyVideo(b, vs)
            addNegative(b)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            submitOnce(s, b.build())
        } catch (e: Exception) { Log.w(TAG, "focus failed", e) }
    }

    /**
     * (u, v): normalised point in the displayed, upright preview. Moves the spot-metering point, and
     * focuses there unless focus is manual or locked.
     */
    /** Half-size of the focus area (share of the sensor). Changing it re-focuses a point already set. */
    @Volatile var afHalf = 0.08f
    fun setAfSize(half: Float) {
        afHalf = half
        if (focusRegion != null) focusAt(spotU, spotV)
    }

    fun focusAt(u: Float, v: Float) {
        if (chars == null) return
        spotU = u.coerceIn(0f, 1f); spotV = v.coerceIn(0f, 1f)
        val mode = effectiveFocusMode
        val focus = mode != "manual" && !afLock
        if (focus) focusRegion = sensorSquare(u, v, afHalf)?.let { MeteringRectangle(it, MeteringRectangle.METERING_WEIGHT_MAX - 1) } ?: return
        handler?.post {
            updateRepeating()
            if (!focus) return@post
            triggerAf()
            handler.removeCallbacksAndMessages(FOCUS_TOKEN)
            // Continuous focus returns to continuous after a while; single focus stays where it settled.
            if (mode == "continuous") handler.postAtTime({ if (!afLock) { focusRegion = null; updateRepeating(); main.post { listener.onFocusReset() } } }, FOCUS_TOKEN, android.os.SystemClock.uptimeMillis() + 8000)
        }
    }

    // ---------- capture ----------

    /** The press of the capture being set up (camera thread). */
    private var pressNow = 0L

    /** [deviceOrientation]: OrientationEventListener degrees, rounded to 0/90/180/270. [press] comes back as [Shot.press]. */
    fun capture(deviceOrientation: Int, wantRaw: Boolean, press: Long = 0L, screenLit: Boolean = false) {
        val h = handler ?: return
        if (session != null) settingUp = true  // seen by a press that follows before the camera thread gets here
        h.post {
            pressNow = press
            screenNext = screenLit
            settingUp = session != null
            if (session == null) { main.post { listener.onError("The camera is still starting") }; return@post }
            // 1.5.27: our own flash: one request with our shutter / ISO and the flash pulse, fired at once (no pre-flash
            // sequence between the press and the picture). A pre-flash still running is cut short.
            // 1.5.31 (Tom's flowers: blown out without a tap): the flash photo needs a reading of how close the subject
            // is. Without a recent tap, the shutter lights the torch for a moment first (or waits for a tap's still
            // running); the flash itself then fires with the photo's own frame.
            // 1.5.65 (Tom: pre-flash, decide the white balance, then fire at once while it holds): a reading that still
            // fits the scene ([freshReading]) fires the flash straight away; otherwise the shutter pre-flashes first,
            // also with both shutter and ISO manual (only the white balance needs it then).
            if (ownFlash && flashWillFire && pae?.running == true) {
                val fresh = freshReading()
                val shoot = { if (manualExposureNs != null && manualIso != null) captureNow(deviceOrientation, wantRaw, true) else flashPlan().let { p ->
                    val longExp = manualExposureNs
                    if (p != null && longExp != null && longExp >= TRAIL_MIN_NS && trailPlan(longExp) != null) {
                        captureTrail(deviceOrientation, wantRaw, longExp, trailPlan(longExp)!!)
                    } else if (p != null) {
                        val m = manualExposureNs
                        if (m != null && p.first < m) flashNote = "Flash: shutter 1/${Math.round(1e9 / p.first)} s, slower would blow it out"
                        captureNow(deviceOrientation, wantRaw, true, p)
                    } else captureNow(deviceOrientation, wantRaw, flashWillFire)
                } }
                if (fresh != null && !torchMetering) { Log.i(TAG, "flash: reusing the pre-flash from ${(android.os.SystemClock.uptimeMillis() - fresh.at) / 1000} s ago"); whenFlashReady(shoot) }
                else ownPreflash { whenFlashReady(shoot) }
                return@post
            }
            // The phone's flash AE (our AE not running yet): its metering pre-flash first (not with manual exposure:
            // then it simply fires at full power).
            val fire = flashWillFire
            // 1.5.14: a tap's pre-flash already measured the scene (AE held on it): fire straight away, then let go.
            if (fire && resolvedManual() == null && !flashLocked) precapture { captureNow(deviceOrientation, wantRaw, true) }
            else captureNow(deviceOrientation, wantRaw, fire)
            if (flashLocked) h.postDelayed({ releaseFlashLock() }, 1500)
        }
    }

    /** 1.5.173: the next photo is lit by the front screen flash ([capture]'s screenLit). */
    private var screenNext = false

    /**
     * 1.5.173 (Tom: front screen-flash photos bluish; DNG SPK_20261224_015920, 1/30 ISO 6400): the photo took the
     * preview's lamp gains (AsShotNeutral 0.82/0.36) while the screen lit the face; the frame's own white sat at
     * 0.585/0.640, just past how far the frame measurement may move from its start, so it fell back to the lamp's.
     * A screen-lit photo now starts from the screen's colour (learned, else the calibration's daylight), mixed with
     * the room's in brighter rooms.
     */
    private fun applyScreenWb(b: CaptureRequest.Builder): FloatArray? {
        val ns = screenNeutral() ?: return null
        val ev = ambientEv()
        val share = if (ev.isNaN()) 1f else ((OwnFlash.AUTO_EV + 1f - ev) / 3f).coerceIn(0.5f, 1f)
        val na = pwb?.neutral()
        val n = if (na == null) ns else FlashWb.mix(ns, na, share)
        Log.i(TAG, "screen flash WB: screen %.3f/%.3f (%s), share %.2f → %.3f/%.3f".format(java.util.Locale.US, ns[0], ns[2],
            if (screenLight.value != null) "learned from ${screenLight.count}" else "D65", share, n[0], n[2]))
        val (i1, i2) = ill(); val m = calMats()
        val ccm = SensorColor.ccm(m[0], m[1], m[2], m[3], i1, i2, n) ?: return null
        b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
        b.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
        b.set(CaptureRequest.COLOR_CORRECTION_GAINS, android.hardware.camera2.params.RggbChannelVector(1f / n[0], 1f, 1f, 1f / n[2]))
        val r = Array(9) { android.util.Rational(Math.round(ccm[it] * 10000f), 10000) }
        b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, android.hardware.camera2.params.ColorSpaceTransform(r))
        return n
    }

    /** 1.5.173: a screen-lit RAW photo develops from its frame's white, measured from the screen's colour; dark rooms teach it. */
    private fun screenFrameWb(frame: RawFrame, cap: InFlight) {
        val planned = cap.flashWb ?: return
        val read = try { RawNeutral.estimate(frame, planned) } catch (e: Exception) { null } ?: return
        if (read.any { !(it > 0f) }) return
        val nn = floatArrayOf(read[0] / read[1], 1f, read[2] / read[1])
        Log.i(TAG, "screen flash photo WB: planned %.3f/%.3f, frame %.3f/%.3f, scene EV %.1f".format(java.util.Locale.US, planned[0], planned[2], nn[0], nn[2], cap.sceneEv))
        rebalanceToFrame(frame, nn, cap.chars, adopt = false)
        if (cap.sceneEv < FlashWb.SCREEN_LEARN_EV && cap.cameraId == cameraId) handler?.post {
            if (cap.cameraId != cameraId) return@post
            val ref = flashNeutral() ?: return@post
            screenLight.load()
            val m = FlashWb.bound(nn, ref, FlashWb.SCREEN_AB_MIN)
            screenLight.learn(m)
            Log.i(TAG, "screen flash colour learned %.3f/%.3f after %d".format(java.util.Locale.US, screenLight.value!![0], screenLight.value!![2], screenLight.count))
        }
    }

    private fun captureNow(deviceOrientation: Int, wantRaw: Boolean, fire: Boolean, flashPlan: Pair<Long, Int>? = null) {
        val h = handler ?: return
        run {
            val s = session ?: return
            val cd = device ?: return
            val c = chars ?: return
            if (jpegReader == null) return
            val useRaw = wantRaw && rawInSession
            // A planned flash photo is exposed for its own light: development meters it like an auto shot.
            val ratio = if (flashPlan != null) 1f else resolvedManual()?.let { (it.first.toDouble() * it.second / meteredProduct()).toFloat() } ?: 1f
            val rotation = if (front) (sensorOrientation - deviceOrientation + 360) % 360 else (sensorOrientation + deviceOrientation) % 360

            // 1.5.19: shots may overlap (Tom: the shutter was blocked until the photo had arrived). Every capture joins
            // [inFlight]; images and results are matched to captures in request order (each stream delivers in order).
            val cap = InFlight(useRaw, rotation, ratio, c, front, fire).also { it.roomGains = pwb?.gains?.let { g -> floatArrayOf(g[0], g[2]) }; it.press = pressNow }
            lastFlashWb = null
            val screen = screenNext && front && flashPlan == null
            screenNext = false
            cap.screen = screen; cap.sceneEv = ambientEv(); cap.cameraId = cameraId
            inFlight.addLast(cap)
            settingUp = false
            inFlightCount = inFlight.size; countUnstarted()
            jpegReader!!.setOnImageAvailableListener(jpegListener, h)
            if (useRaw) setRawStill(rawReader, rawStillHandler, h)

            try {
                val b = cd.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                b.addTarget(jpegReader!!.surface)
                if (useRaw) {
                    b.addTarget(rawReader!!.surface)
                    b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                }
                applyCommon(b)
                applyExposure(b, preview = false, flash = fire || flashPlan != null)
                if (!useRaw && !phoneSession) applyOwnStillProcessing(b)
                if (flashPlan != null) {
                    b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, flashPlan.first)
                    b.set(CaptureRequest.SENSOR_SENSITIVITY, flashPlan.second)
                    b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(flashPlan.first, 33_333_333L))
                    b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE)
                    // 1.5.31: the flash is daylight-coloured: the room's (lamp) gains turned flash-lit subjects cyan.
                    if (flashWbWanted) applyFlashWb(b)
                    Log.i(TAG, "own flash: 1/${Math.round(1e9 / flashPlan.first)} s ISO ${flashPlan.second}")
                } else {
                    applyFlashStill(b, fire)
                    // 1.5.65: both manual with the flash: the flash's white balance too (it used to keep the room's).
                    if (fire && ownFlash && flashWbWanted && flashMode != "torch") applyFlashWb(b)
                    if (cap.screen && flashWbWanted && manualPost) cap.flashWb = applyScreenWb(b)
                }
                b.set(CaptureRequest.JPEG_ORIENTATION, 0) // we rotate ourselves, RAW and JPEG alike
                b.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                // 1.5.65: what the flash's white balance planned, and the room's light, for the RAW frame's check.
                lastFlashWb?.let { (n, share) -> cap.flashWb = n; cap.flashShare = share; cap.roomLight = lastAmbCast?.let { c2 -> pwb?.let { w -> FlashWb.lightNeutral(w.neutral(), c2[0], c2[1]) } } ?: pwb?.neutral() }
                if (useRaw) stillSubmitted()
                // 1.5.141 (Tom: taps right after a shot went missing): the shutter is freed once, at the earlier of the
                // exposure's end (start + its known length) and the capture's result, which some phones send late.
                val freed = java.util.concurrent.atomic.AtomicBoolean(false)
                val freeShutter = { if (freed.compareAndSet(false, true)) main.post { listener.onExposureDone() } }
                val built = b.build()
                val knownExp = if (built.get(CaptureRequest.CONTROL_AE_MODE) == CaptureRequest.CONTROL_AE_MODE_OFF && !fire) built.get(CaptureRequest.SENSOR_EXPOSURE_TIME) else null
                val exposure = if (built.get(CaptureRequest.CONTROL_AE_MODE) == CaptureRequest.CONTROL_AE_MODE_OFF) built.get(CaptureRequest.SENSOR_EXPOSURE_TIME) else null
                sensorBusy(exposure)
                s.capture(built, object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureStarted(ss: CameraCaptureSession, req: CaptureRequest, timestamp: Long, frameNumber: Long) {
                        if (useRaw) stillStarted(timestamp)
                        captureStarted(cap, timestamp)
                        if (cap === inFlight.lastOrNull()) sensorFreeAt = ShutterGate.freeAt(0L, android.os.SystemClock.uptimeMillis(), exposure)
                        if (knownExp != null) main.postDelayed({ freeShutter() }, knownExp / 1_000_000L + EXPOSURE_READOUT_MS)
                    }
                    override fun onCaptureCompleted(ss: CameraCaptureSession, req: CaptureRequest, res: TotalCaptureResult) {
                        cap.result = res
                        if (cap.ts < 0) res.get(CaptureResult.SENSOR_TIMESTAMP)?.let { captureStarted(cap, it) }
                        // The exposure is over: the shutter is free while the images are still on their way.
                        freeShutter()
                        deliverReady()
                        h.postDelayed({ giveUpOn(cap) }, STILL_IMAGE_WAIT_MS)
                    }
                    override fun onCaptureFailed(ss: CameraCaptureSession, req: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
                        if (useRaw && !failure.wasImageCaptured()) stillLost()
                        dropCapture(cap)
                        main.post { listener.onError("Capture failed (${failure.reason})") }
                    }
                }, h)
            } catch (e: Exception) {
                Log.e(TAG, "capture failed", e)
                dropCapture(cap)
                main.post { listener.onError("Capture failed: ${e.message}") }
            }
        }
    }

    // ---------- 1.5.35: light trail (Tom: a slow shutter with the flash; the phone's LED can't flash briefly in one) ----------

    /**
     * The two frames of a light trail: the room for the whole slow shutter (no flash, a stop under its own exposure so
     * the subject stands out), then a short flash frame. Returns (ambient exp, ambient ISO, flash exp, flash ISO).
     */
    private fun trailPlan(longExp: Long): LongArray? {
        val ae = pae ?: return null
        val c = chars ?: return null
        val isoR = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: return null
        val expR = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return null
        val pAmb = ae.product * meterOffset()
        val flash = OwnFlash.flashRate(pAmb, freshReading()?.rate, ambientEv())
        // The flash frame: as an auto flash photo (a manual ISO is kept).
        val (tf, isoF) = OwnFlash.plan(pAmb * Math.pow(2.0, flashBiasStops.toDouble()), flash, null, manualIso, expR.lower, expR.upper, isoR.lower, isoR.upper)
        // The room's frame: the whole slow shutter, TRAIL_UNDER stops under the room's own exposure (the preview's).
        val t = longExp.coerceIn(expR.lower, expR.upper)
        val isoA = (manualIso ?: (ae.product * Math.pow(2.0, -TRAIL_UNDER) / t).toInt()).coerceIn(isoR.lower, isoR.upper)
        return longArrayOf(t, isoA.toLong(), tf, isoF.toLong())
    }

    /** One of the two frames of a light trail; [join] collects both. */
    private class TrailJoin { var flashExp = 0L; var flashIso = 0 }

    private fun captureTrail(deviceOrientation: Int, wantRaw: Boolean, longExp: Long, plan: LongArray) {
        val h = handler ?: return
        val s = session ?: return
        val cd = device ?: return
        val c = chars ?: return
        if (jpegReader == null) return
        val useRaw = wantRaw && rawInSession
        val rotation = if (front) (sensorOrientation - deviceOrientation + 360) % 360 else (sensorOrientation + deviceOrientation) % 360
        val join = TrailJoin().also { it.flashExp = plan[2]; it.flashIso = plan[3].toInt() }
        val amb = InFlight(useRaw, rotation, 1f, c, front, false).also { it.trail = join; it.trailPart = 0 }
        val fl = InFlight(useRaw, rotation, 1f, c, front, true).also { it.trail = join; it.trailPart = 1; it.press = pressNow }
        inFlight.addLast(amb); inFlight.addLast(fl)
        settingUp = false
        inFlightCount = inFlight.size; countUnstarted(); sensorBusy(plan[0] + plan[2])
        jpegReader!!.setOnImageAvailableListener(jpegListener, h)
        if (useRaw) setRawStill(rawReader, rawStillHandler, h)
        try {
            fun req(exp: Long, iso: Int, flash: Boolean): CaptureRequest {
                val b = cd.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                b.addTarget(jpegReader!!.surface)
                if (useRaw) { b.addTarget(rawReader!!.surface); b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON) }
                applyCommon(b)
                applyExposure(b, preview = false)
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(exp, 33_333_333L))
                b.set(CaptureRequest.FLASH_MODE, if (flash) CaptureRequest.FLASH_MODE_SINGLE else CaptureRequest.FLASH_MODE_OFF)
                // Both frames with the flash's white balance, so they add up as one picture.
                if (flashWbWanted) applyFlashWb(b)
                b.set(CaptureRequest.JPEG_ORIENTATION, 0)
                b.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                return b.build()
            }
            val ra = req(plan[0], plan[1].toInt(), false)
            val rf = req(plan[2], plan[3].toInt(), true)
            Log.i(TAG, "light trail: room 1/${Math.round(1e9 / plan[0])} s ISO ${plan[1]}, then flash 1/${Math.round(1e9 / plan[2])} s ISO ${plan[3]}")
            // The room first, the flash last: the sharp subject sits at the end of its trail (rear-curtain look).
            if (useRaw) stillSubmitted(2)
            s.captureBurst(listOf(ra, rf), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(ss: CameraCaptureSession, req: CaptureRequest, timestamp: Long, frameNumber: Long) {
                    if (useRaw) stillStarted(timestamp)
                    captureStarted(if (req === ra) amb else fl, timestamp)
                }
                override fun onCaptureCompleted(ss: CameraCaptureSession, req: CaptureRequest, res: TotalCaptureResult) {
                    val cap = if (req === ra) amb else fl
                    cap.result = res
                    if (cap.ts < 0) res.get(CaptureResult.SENSOR_TIMESTAMP)?.let { captureStarted(cap, it) }
                    if (cap === fl) main.post { listener.onExposureDone() }
                    deliverReady()
                    h.postDelayed({ giveUpOn(cap) }, STILL_IMAGE_WAIT_MS)
                }
                override fun onCaptureFailed(ss: CameraCaptureSession, req: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
                    dropCapture(amb); dropCapture(fl)
                    main.post { listener.onError("Capture failed (${failure.reason})") }
                }
            }, h)
        } catch (e: Exception) {
            Log.e(TAG, "trail capture failed", e)
            dropCapture(amb); dropCapture(fl)
            main.post { listener.onError("Capture failed: ${e.message}") }
        }
    }

    /** 1.5.19: a single shot between its request and its delivery (camera thread only). */
    private class InFlight(val useRaw: Boolean, val rotation: Int, val ratio: Float, val chars: CameraCharacteristics, val front: Boolean, val flash: Boolean = false) {
        /** 1.5.42: the room's white balance gains (R, B) at the press, used when the flash didn't fire. */
        var roomGains: FloatArray? = null
        /** 1.5.65: the flash photo's planned neutral, the flash's share in it, and the room light's own neutral. */
        var flashWb: FloatArray? = null
        var flashShare = 0f
        var roomLight: FloatArray? = null
        /** 1.5.35: part of a light trail (0 = the room's frame, 1 = the flash frame). */
        var trail: TrailJoin? = null
        var trailPart = 0
        /** 1.5.173: lit by the front screen flash; scene EV and camera at the press. */
        var screen = false
        var sceneEv = Float.NaN
        var cameraId = ""
        var press = 0L
        var jpeg: ByteArray? = null
        var raw: RawCopy? = null
        var result: TotalCaptureResult? = null
        var rawFailed = false
        /** 1.5.145: the sensor timestamp of its exposure (onCaptureStarted); its JPEG and RAW carry the same one. */
        var ts = -1L
        fun ready() = jpeg != null && result != null && (!useRaw || raw != null || rawFailed)
    }
    private val inFlight = ArrayDeque<InFlight>()
    /** Single shots requested whose images haven't all arrived (any thread may read it). */
    @Volatile var inFlightCount = 0
        private set
    /** RAW samples are turned into a frame + DNG metadata here, so the camera thread stays free for the next shot. */
    private val rawWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "raw-extract").also { it.priority = Thread.NORM_PRIORITY - 1 } }

    // 1.5.145 (Tom: a second photo taken while the first developed only came out when a later photo was taken): images
    // were handed to shots strictly in order, so one image the camera never sent (or sent late) left that shot waiting
    // and shifted every later image onto the wrong shot. Now each image goes to the shot with its own sensor timestamp;
    // one that arrives before its shot's start is parked until then, and a shot still missing a piece a moment after
    // its result is finished without it (RAW) or dropped with a note (JPEG) instead of waiting for the next shot.
    private val parkedJpeg = LinkedHashMap<Long, ByteArray>()
    private val parkedRaw = LinkedHashMap<Long, RawCopy>()

    private val jpegListener = ImageReader.OnImageAvailableListener { r ->
        while (true) {
            val img = try { r.acquireNextImage() } catch (e: Exception) { null } ?: break
            try {
                val buf = img.planes[0].buffer
                val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                val ts = img.timestamp
                val cap = inFlight.firstOrNull { it.ts == ts && it.jpeg == null }
                if (cap != null) cap.jpeg = bytes
                else { parkedJpeg[ts] = bytes; while (parkedJpeg.size > 4) parkedJpeg.remove(parkedJpeg.keys.first()) }
            } catch (e: OutOfMemoryError) { Log.e(TAG, "no memory for the phone's JPEG", e)  // giveUpOn develops the RAW alone
            } finally { img.close() }
        }
        deliverReady()
    }
    private val rawStillHandler: (android.media.Image) -> Unit = { img ->
        val ts = img.timestamp
        val cap = inFlight.firstOrNull { it.ts == ts && it.useRaw && it.raw == null && !it.rawFailed }
        try {
            val copy = copyRaw(img)
            if (cap != null) cap.raw = copy
            else { parkedRaw[ts] = copy; while (parkedRaw.size > 2) parkedRaw.remove(parkedRaw.keys.first()) }
        }
        // Throwable: out of memory too. The photo is then developed from the phone's JPEG; the app must not close (1.5.194).
        catch (e: Throwable) { Log.e(TAG, "RAW copy failed", e); cap?.rawFailed = true }
        finally { img.close() }
        deliverReady()
    }

    /** 1.5.145: its exposure started at [ts] (camera thread): images that came first are given to it. */
    private fun captureStarted(cap: InFlight, ts: Long) {
        cap.ts = ts; countUnstarted()
        parkedJpeg.remove(ts)?.let { if (cap.jpeg == null) cap.jpeg = it }
        parkedRaw.remove(ts)?.let { if (cap.useRaw && cap.raw == null) cap.raw = it }
        deliverReady()
    }

    /** 1.5.145: a shot whose result is in but an image isn't, [STILL_IMAGE_WAIT_MS] later (camera thread). */
    private fun giveUpOn(cap: InFlight) {
        if (cap !in inFlight || cap.ready()) return
        // A phone whose image timestamps don't match its results: the oldest unclaimed image is this shot's.
        if (cap.jpeg == null) parkedJpeg.keys.firstOrNull()?.let { k -> Log.w(TAG, "still: JPEG matched by order (ts $k vs ${cap.ts})"); cap.jpeg = parkedJpeg.remove(k) }
        if (cap.useRaw && cap.raw == null && !cap.rawFailed) {
            val k = parkedRaw.keys.firstOrNull()
            if (k != null) { Log.w(TAG, "still: RAW matched by order (ts $k vs ${cap.ts})"); cap.raw = parkedRaw.remove(k) }
            else { Log.w(TAG, "still: RAW never arrived, developing from the JPEG"); cap.rawFailed = true }
        }
        // 1.5.146: the RAW is the photo: without the phone's JPEG it is developed all the same.
        if (cap.jpeg == null && cap.raw != null) { Log.w(TAG, "still: JPEG never arrived, developing from the RAW alone"); cap.jpeg = ByteArray(0) }
        if (cap.jpeg == null) {
            Log.w(TAG, "still: JPEG never arrived, photo lost")
            dropCapture(cap)
            flashNote = "The camera didn't send that photo"
            main.post { listener.onExposureDone() }
        }
        deliverReady()
    }

    private fun dropCapture(cap: InFlight) {
        inFlight.remove(cap)
        inFlightCount = inFlight.size; countUnstarted()
    }

    /** Hands finished shots to the listener, oldest first (camera thread). */
    private fun deliverReady() {
        while (inFlight.isNotEmpty() && inFlight.first().ready()) {
            // 1.5.35: a light trail is delivered once both its frames are in, as one merged shot.
            val first = inFlight.first()
            if (first.trail != null) {
                val second = inFlight.getOrNull(1)
                if (second == null || second.trail !== first.trail) { inFlight.removeFirst(); continue }  // its partner failed
                if (!second.ready()) break
                inFlight.removeFirst(); inFlight.removeFirst()
                deliverTrail(first, second)
                continue
            }
            val cap = inFlight.removeFirst()
            val jb = cap.jpeg!!; val res = cap.result!!; val copy = cap.raw
            rawWorker.execute {
                var frame: RawFrame? = null
                var dng: DngCreator? = null
                if (copy != null) try {
                    frame = extractRaw(copy, cap.chars, res)
                    dng = dngCreator(cap.chars, res, cap.rotation, cap.front, frame, flash = cap.flash && cap.flashWb != null)
                    if (cap.screen && cap.flashWb != null && dng != null) screenFrameWb(frame, cap)
                    else if (!cap.flash && dng != null) rebalanceToFrame(frame, dngNeutrals[dng], cap.chars)
                    else if (cap.flash && dng != null && res.get(CaptureResult.FLASH_STATE).let { it == CaptureResult.FLASH_STATE_FIRED || it == CaptureResult.FLASH_STATE_PARTIAL || it == null }) flashFrameWb(frame, dngNeutrals[dng], cap)
                } catch (e: Throwable) { Log.e(TAG, "RAW handling failed", e); if (e is OutOfMemoryError) { frame = null; dng = null } }
                val shot = Shot(jb, frame, dng, cap.rotation, cap.front, res.get(CaptureResult.SENSOR_EXPOSURE_TIME), res.get(CaptureResult.SENSOR_SENSITIVITY), cap.ratio, resultCompEv(res), decodeOf(res))
                shot.ownStillNr = !cap.useRaw && res.get(CaptureResult.NOISE_REDUCTION_MODE).let { it == CaptureResult.NOISE_REDUCTION_MODE_MINIMAL || it == CaptureResult.NOISE_REDUCTION_MODE_OFF }
                val fired = res.get(CaptureResult.FLASH_STATE).let { it == CaptureResult.FLASH_STATE_FIRED || it == CaptureResult.FLASH_STATE_PARTIAL || it == null }
                shot.flashLit = cap.flash && fired
                shot.screenWb = cap.screen && cap.flashWb != null
                // 1.5.42: a flash that didn't fire leaves a room-lit photo: develop it with the room's white balance.
                if (cap.flash && !fired) {
                    Log.w(TAG, "flash photo: the flash did not fire (state ${res.get(CaptureResult.FLASH_STATE)})")
                    flashNote = "The flash didn't fire for that photo"
                    val g = cap.roomGains
                    if (g != null && frame != null) {
                        val arrangement = cap.chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
                        val rggb = RawFrame.rggbIndex(arrangement); val rg = floatArrayOf(g[0], 1f, 1f, g[1])
                        for (i in 0..3) frame.gains[i] = rg[rggb[i]]
                    }
                }
                shot.press = cap.press
                main.post { listener.onShot(shot) }
            }
        }
        inFlightCount = inFlight.size
    }

    private fun deliverTrail(amb: InFlight, fl: InFlight) {
        val join = fl.trail!!
        rawWorker.execute {
            val res = fl.result!!
            var frame: RawFrame? = null
            var dng: DngCreator? = null
            val a = amb.raw; val b = fl.raw
            if (a != null && b != null) try {
                val black = res.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
                val white = (res.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) ?: 1023)
                LightTrail.addRaw(a.data, b.data, b.w, FloatArray(4) { black?.get(it) ?: 64f }, white)
                frame = extractRaw(b, fl.chars, res)
                dng = dngCreator(fl.chars, res, fl.rotation, fl.front, frame, flash = true)
            } catch (e: Exception) { Log.e(TAG, "trail RAW", e) }
            val jpeg = try { LightTrail.addJpeg(amb.jpeg!!, fl.jpeg!!) } catch (e: Throwable) { Log.e(TAG, "trail JPEG", e); fl.jpeg!! }
            val shot = Shot(jpeg, frame, dng, fl.rotation, fl.front, join.flashExp, join.flashIso, 1f, resultCompEv(res), decodeOf(res))
            shot.flashLit = true
            shot.press = fl.press
            main.post { listener.onShot(shot) }
        }
    }

    /**
     * JPEG-only burst of [n] frames (never RAW). Each frame goes to Listener.onShot as it completes,
     * with raw = null / dng = null. Every Image is copied and closed at once so the reader can't stall.
     */
    fun captureBurst(n: Int, deviceOrientation: Int) {
        val h = handler ?: return
        if (n < 1) return
        h.post {
            val s = session ?: return@post
            val cd = device ?: return@post
            val reader = jpegReader ?: return@post
            val ratio = resolvedManual()?.let { (it.first.toDouble() * it.second / meteredProduct()).toFloat() } ?: 1f
            val rotation = if (front) (sensorOrientation - deviceOrientation + 360) % 360 else (sensorOrientation + deviceOrientation) % 360

            val jpegs = ArrayDeque<ByteArray>()
            val results = ArrayDeque<TotalCaptureResult>()
            var done = 0 // delivered + failed
            fun finishIfDone() {
                if (done >= n) reader.setOnImageAvailableListener(null, null)
            }
            fun deliver() {
                while (jpegs.isNotEmpty() && results.isNotEmpty()) {
                    val res = results.removeFirst()
                    val shot = Shot(jpegs.removeFirst(), null, null, rotation, front,
                        res.get(CaptureResult.SENSOR_EXPOSURE_TIME), res.get(CaptureResult.SENSOR_SENSITIVITY), ratio, resultCompEv(res), decodeOf(res))
                    done++
                    main.post { listener.onShot(shot) }
                }
                finishIfDone()
            }
            reader.setOnImageAvailableListener({ r ->
                while (true) {
                    val img = try { r.acquireNextImage() } catch (e: Exception) { null } ?: break
                    val buf = img.planes[0].buffer
                    jpegs.addLast(ByteArray(buf.remaining()).also { buf.get(it) })
                    img.close()
                }
                deliver()
            }, h)

            try {
                val b = cd.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                b.addTarget(reader.surface)
                applyCommon(b)
                applyExposure(b, preview = false)
                b.set(CaptureRequest.JPEG_ORIENTATION, 0)
                b.set(CaptureRequest.JPEG_QUALITY, 95.toByte()) // frames queue in memory until developed
                val req = b.build()
                s.captureBurst(List(n) { req }, object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(ss: CameraCaptureSession, rq: CaptureRequest, res: TotalCaptureResult) {
                        results.addLast(res); deliver()
                    }
                    override fun onCaptureFailed(ss: CameraCaptureSession, rq: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
                        done++; finishIfDone()
                        main.post { listener.onError("Burst frame failed (${failure.reason})") }
                    }
                }, h)
            } catch (e: Exception) {
                Log.e(TAG, "burst failed", e)
                reader.setOnImageAvailableListener(null, null)
                main.post { listener.onError("Burst failed: ${e.message}") }
            }
        }
    }

    /**
     * Night mode (1.1): [n] frames back to back at one fixed exposure (the manual values, else what
     * auto-exposure has just metered), so every frame matches for merging. With RAW, every frame is
     * RAW and only the first also asks for a JPEG (a full-size JPEG per frame would slow the burst).
     * Each frame goes to Listener.onNightFrame as soon as it is complete; Images are copied and closed at once.
     */
    /** 1.5.45: per-frame (exposure ns, ISO) for a creative burst, from the metered/manual (exp, iso) and the sensor's limits. */
    fun interface FramePlan { fun frames(exp: Long, iso: Int, isoMin: Int, isoMax: Int, expMin: Long, expMax: Long): List<Pair<Long, Int>> }

    /**
     * 1.5.46: [focus] = lens position per frame (dioptres, AF off) for a focus stack; [jpegFirst] false = no JPEG at all
     * with RAW (the later rounds of a live composite).
     * 1.5.164: [jpegAll] = every frame also as the phone's JPEG (merges of the phone's own pictures). [evs] = the brightness
     * step of each frame, for a lens that takes no exposure times ([manualSensor] false): the phone's exposure compensation
     * is used instead, with a few settling frames before each step. There, and for unplanned frames of the Standard camera
     * look, the phone's exposure is locked for the burst rather than replaced.
     */
    fun captureNight(n0: Int, deviceOrientation: Int, wantRaw: Boolean, plan: FramePlan? = null, focus: FloatArray? = null, jpegFirst: Boolean = true,
        jpegAll: Boolean = false, evs: FloatArray? = null) {
        val h = handler ?: return
        if (n0 < 1 && plan == null) return
        h.post {
            val s = session ?: return@post
            val cd = device ?: return@post
            val c = chars ?: return@post
            val jr = jpegReader ?: return@post
            val useRaw = wantRaw && rawInSession && rawReader != null
            val rr = if (useRaw) rawReader else null
            val minSplit = phoneMinSplit()
            val (exp, iso) = resolvedManual() ?: minSplit ?: run {
                val isoR = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                val expR = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                lastMeteredExp.coerceIn(expR?.lower ?: 1L, expR?.upper ?: Long.MAX_VALUE) to lastMeteredIso.coerceIn(isoR?.lower ?: 1, isoR?.upper ?: Int.MAX_VALUE)
            }
            val ratio = resolvedManual()?.let { (it.first.toDouble() * it.second / meteredProduct()).toFloat() } ?: 1f
            val rotation = if (front) (sensorOrientation - deviceOrientation + 360) % 360 else (sensorOrientation + deviceOrientation) % 360
            val isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val expRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val perFrame: List<Pair<Long, Int>> = plan?.frames(exp, iso, isoRange?.lower ?: 100, isoRange?.upper ?: 6400, expRange?.lower ?: 10_000L, expRange?.upper ?: 1_000_000_000L)
                ?: List(n0) { exp to iso }
            val n = perFrame.size
            if (n < 1) return@post
            val phoneAe = !manualSensor || (phoneSession && plan == null && !isManual && minSplit == null)

            // Everything is matched by sensor timestamp: results, RAW images and JPEGs can arrive in any interleaving.
            val results = HashMap<Long, TotalCaptureResult>()
            val raws = HashMap<Long, RawCopy>()
            val jpegs = HashMap<Long, ByteArray>()
            val order = ArrayList<Long>()          // timestamps in capture order (onCaptureStarted)
            val sent = HashSet<Long>()
            val byFrame = HashMap<Long, Long>()    // frame number → timestamp
            var failed = 0
            var finished = 0
            // With RAW, the later frames' JPEGs go out by themselves: a RAW copy held until its JPEG is ready (the phone takes
            // several frames for one) would fill the memory.
            val split = jpegAll && useRaw
            var jpegsDue = if (split) n - 1 else 0
            fun done() {
                if (finished + failed < n || jpegsDue > 0) return
                jr.setOnImageAvailableListener(null, null)
                setRawStill(rr, null, null)
                raws.clear()
            }
            fun jpegOut(idx: Int, bytes: ByteArray?) {
                jpegsDue--
                main.post { listener.onNightJpeg(idx, bytes) }
                done()
            }
            fun tryDeliver(ts: Long) {
                val idx = order.indexOf(ts)
                if (idx < 0) return
                if (split && idx > 0) jpegs.remove(ts)?.let { jpegOut(idx, it) }
                if (ts in sent) return
                val res = results[ts] ?: return
                val wantJpeg = !useRaw || (idx == 0 && jpegFirst)
                if (wantJpeg && jpegs[ts] == null) return
                if (useRaw && raws[ts] == null) return
                sent += ts
                var frame: RawFrame? = null
                raws.remove(ts)?.let { cp ->
                    try { frame = extractRaw(cp, c, res) } catch (e: Exception) { Log.e(TAG, "night RAW failed", e) }
                }
                val dngMaker: (() -> DngCreator)? = if (frame != null) {
                    { dngCreator(c, res, rotation, front, frame) }
                } else null
                val nf = NightFrame(idx, n, jpegs.remove(ts), frame, dngMaker, rotation, front,
                    res.get(CaptureResult.SENSOR_EXPOSURE_TIME), res.get(CaptureResult.SENSOR_SENSITIVITY), ratio, decodeOf(res))
                finished++
                main.post { listener.onNightFrame(nf) }
                done()
            }

            jr.setOnImageAvailableListener({ r ->
                while (true) {
                    val img = try { r.acquireNextImage() } catch (e: Exception) { null } ?: break
                    val buf = img.planes[0].buffer
                    val ts = img.timestamp
                    jpegs[ts] = ByteArray(buf.remaining()).also { buf.get(it) }
                    img.close()
                    tryDeliver(ts)
                }
            }, h)
            setRawStill(rr, { img ->
                // Copy and close right away: the reader only holds two images, and frame 0 waits for its JPEG.
                val ts = img.timestamp
                try { raws[ts] = copyRaw(img) } catch (e: Exception) { Log.e(TAG, "night RAW copy failed", e) } finally { img.close() }
                tryDeliver(ts)
            }, h)

            try {
                val aeStep = compStepEv(); val aeRange = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                fun lockPhone(b: CaptureRequest.Builder, ev: Float) {
                    b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    if (c.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true) b.set(CaptureRequest.CONTROL_AE_LOCK, true)
                    val base = if (phoneSession) phoneSteps() else hlSteps
                    b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, if (aeStep == null || aeRange == null) base
                        else (base + Math.round(ev / aeStep)).coerceIn(aeRange.lower, aeRange.upper))
                }
                /** The phone's exposure moves to [ev] over a few frames nobody keeps. */
                fun settle(ev: Float): CaptureRequest {
                    val b = cd.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    b.addTarget(previewSurface!!)
                    applyCommon(b, preview = true)
                    lockPhone(b, ev)
                    b.setTag(SETTLE)
                    return b.build()
                }
                fun request(withJpeg: Boolean, exp: Long, iso: Int, dioptres: Float? = null, ev: Float = 0f): CaptureRequest {
                    val b = cd.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                    if (withJpeg) b.addTarget(jr.surface)
                    if (rr != null) {
                        b.addTarget(rr.surface)
                        b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                    }
                    applyCommon(b)
                    if (phoneAe) lockPhone(b, ev) else {
                        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
                        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                        b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(exp, 33_333_333L))
                        keepBoost(b)
                    }
                    // Pictures that are merged must not change colour between two frames.
                    if ((jpegAll || rr == null) && c.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true) b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    b.set(CaptureRequest.JPEG_ORIENTATION, 0)
                    b.set(CaptureRequest.JPEG_QUALITY, (if (rr != null && !jpegAll) 100 else 95).toByte())
                    // Our own merge does the noise work; ask the ISP for its best single frame regardless.
                    b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                    if (dioptres != null) {
                        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        b.set(CaptureRequest.LENS_FOCUS_DISTANCE, dioptres.coerceIn(0f, max(0f, minFocusDiopters)))
                        // Give the lens a moment between steps (a frame of at least 1/15 s).
                        if (!phoneAe) b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(exp, 66_666_666L))
                    }
                    return b.build()
                }
                val reqs = ArrayList<CaptureRequest>()
                perFrame.forEachIndexed { i, (e, so) ->
                    val ev = evs?.getOrNull(i) ?: 0f
                    if (phoneAe && evs != null && i > 0 && ev != evs.getOrNull(i - 1)) repeat(SETTLE_FRAMES) { reqs += settle(ev) }
                    reqs += request((i == 0 && jpegFirst) || jpegAll || rr == null, e, so, focus?.getOrNull(i), ev)
                }
                if (rr != null) stillSubmitted(n)
                s.captureBurst(reqs, object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureStarted(ss: CameraCaptureSession, rq: CaptureRequest, timestamp: Long, frameNumber: Long) {
                        if (rq.tag === SETTLE) return
                        order += timestamp
                        byFrame[frameNumber] = timestamp
                        if (rr != null) stillStarted(timestamp)
                    }
                    override fun onCaptureCompleted(ss: CameraCaptureSession, rq: CaptureRequest, res: TotalCaptureResult) {
                        if (rq.tag === SETTLE) return
                        val ts = res.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                        if (ts !in order) order += ts
                        results[ts] = res
                        tryDeliver(ts)
                    }
                    override fun onCaptureFailed(ss: CameraCaptureSession, rq: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
                        if (rq.tag === SETTLE) return
                        if (rr != null && !failure.wasImageCaptured()) stillLost()
                        failed++
                        val nf = NightFrame(-1, n, null, null, null, rotation, front, null, null, ratio)
                        main.post { listener.onNightFrame(nf) }
                        if (split && jpegsDue > 0) jpegOut(-1, null)
                        done()
                    }
                    // 1.5.164: the camera dropped one picture of a frame: go on without that frame instead of waiting for it.
                    override fun onCaptureBufferLost(ss: CameraCaptureSession, rq: CaptureRequest, target: Surface, frameNumber: Long) {
                        if (rq.tag === SETTLE) return
                        val ts = byFrame[frameNumber] ?: return
                        if (split && target == jr.surface && order.indexOf(ts) > 0) { jpegOut(order.indexOf(ts), null); return }
                        if (!sent.add(ts)) return
                        Log.w(TAG, "night: a picture of frame ${order.indexOf(ts) + 1} was lost")
                        raws.remove(ts); jpegs.remove(ts)
                        failed++
                        main.post { listener.onNightFrame(NightFrame(-1, n, null, null, null, rotation, front, null, null, ratio)) }
                        done()
                    }
                }, h)
            } catch (e: Exception) {
                Log.e(TAG, "night burst failed", e)
                jr.setOnImageAvailableListener(null, null)
                setRawStill(rr, null, null)
                main.post { listener.onError("Night shot failed: ${e.message}") }
            }
        }
    }

    /** Extra time the camera needs per full-size JPEG in a burst, ms (its own figure). */
    @Volatile var jpegStallMs = 0L
        private set
    /** Marks the frames that only let the phone's exposure settle between two steps of a bracket. */
    private val SETTLE = Any()
    private val SETTLE_FRAMES = 8

    /** The samples of a RAW_SENSOR Image, copied out so the Image can be closed at once. */
    private class RawCopy(val w: Int, val h: Int, val rowStride: Int, val data: ShortArray)

    private fun copyRaw(img: Image): RawCopy {
        val w = img.width
        val h = img.height
        val plane = img.planes[0]
        val buf = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val rowStride = plane.rowStride
        val data = ShortArray(w * h)
        if (rowStride == w * 2) {
            buf.asShortBuffer().get(data)
        } else {
            val sb = buf.asShortBuffer()
            for (y in 0 until h) { sb.position(y * rowStride / 2); sb.get(data, y * w, w) }
        }
        return RawCopy(w, h, rowStride, data)
    }

    private fun extractRaw(img: Image, c: CameraCharacteristics, res: TotalCaptureResult): RawFrame = extractRaw(copyRaw(img), c, res)

    private fun extractRaw(copy: RawCopy, c: CameraCharacteristics, res: TotalCaptureResult): RawFrame {
        val w = copy.w
        val h = copy.h
        val data = copy.data

        val arrangement = c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
        val rggb = RawFrame.rggbIndex(arrangement)
        val black = res.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.let { d -> FloatArray(4) { d[it] } }
            ?: c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)!!.let { p -> FloatArray(4) { p.getOffsetForIndex(it % 2, it / 2).toFloat() } }
        val white = (res.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) ?: c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
        val g = res.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val rggbGains = if (g != null) floatArrayOf(g.red, g.greenEven, g.greenOdd, g.blue) else floatArrayOf(2f, 1f, 1f, 1.6f)
        val gains = FloatArray(4) { rggbGains[rggb[it]] }
        // Colour: prefer the sensor's factory calibration (forward matrices, as in DNG). The per-frame
        // COLOR_CORRECTION_TRANSFORM is used only if that is missing — this phone reports it as identity.
        fun m9(t: android.hardware.camera2.params.ColorSpaceTransform?) = t?.let { x -> FloatArray(9) { x.getElement(it % 3, it / 3).toFloat() } }
        // 1.5.12: with our own white balance (AWB off) the HAL's neutral point isn't the light the gains balance.
        val gainsNeutral = floatArrayOf(1f / rggbGains[0], 1f / ((rggbGains[1] + rggbGains[2]) / 2f), 1f / rggbGains[3])
        val neutralPt = if (g != null && res.get(CaptureResult.CONTROL_AWB_MODE) == CaptureResult.CONTROL_AWB_MODE_OFF) gainsNeutral
            else res.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.let { n -> FloatArray(3) { n[it].toFloat() } } ?: gainsNeutral
        val calCcm = SensorColor.ccm(
            m9(c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)), m9(c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)),
            m9(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)), m9(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)),
            c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: 21, (c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2) ?: 17).toInt(),
            neutralPt,
        )
        val reported = m9(res.get(CaptureResult.COLOR_CORRECTION_TRANSFORM))
        val ccmSource: String
        val ccm = when {
            calCcm != null -> { ccmSource = "sensor calibration (forward matrices)"; calCcm }
            reported != null && !SensorColor.isIdentity(reported) -> { ccmSource = "capture result"; reported }
            else -> { ccmSource = "NONE (identity)"; floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f) }
        }
        val shading = res.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)?.let { m ->
            val rows = m.rowCount; val cols = m.columnCount
            val arr = FloatArray(4 * rows * cols)
            for (pos in 0..3) for (r in 0 until rows) for (col in 0 until cols) {
                arr[pos * rows * cols + r * cols + col] = m.getGainFactor(rggb[pos], col, r)
            }
            RawFrame.Shading(rows, cols, arr)
        }
        // Diagnostics: everything that decides the RAW development, plus the actual sample statistics.
        val dyn = res.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.joinToString { "%.1f".format(it) } ?: "—"
        val stat = c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let { p -> (0..3).joinToString { p.getOffsetForIndex(it % 2, it / 2).toString() } } ?: "—"
        val pct = (0..3).joinToString(" | ") { pos ->
            val v = ArrayList<Int>()
            var y = pos / 2
            while (y < h) { var x = pos % 2; while (x < w) { v += data[y * w + x].toInt() and 0xFFFF; x += 16 }; y += 16 }
            v.sort()
            fun q(f: Double) = v[((v.size - 1) * f).toInt()]
            "pos$pos: ${q(0.0)}/${q(0.001)}/${q(0.01)}/${q(0.5)}/${q(0.999)}"
        }
        val diag = buildString {
            appendLine("cfa ${arrangement}  size ${w}x$h  rowStride ${copy.rowStride}")
            appendLine("black dynamic [$dyn]  static [$stat]  used [${black.joinToString { "%.1f".format(it) }}]")
            appendLine("white dynamic ${res.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) ?: "—"}  static ${c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: "—"}  used $white")
            appendLine("raw min/0.1%/1%/median/99.9%  $pct")
            appendLine("wb gains (R,Ge,Go,B) ${rggbGains.joinToString { "%.3f".format(it) }}")
            appendLine("ccm from $ccmSource: ${ccm.joinToString { "%.3f".format(it) }}")
            appendLine("reported ccm ${reported?.joinToString { "%.2f".format(it) } ?: "—"}  neutral ${neutralPt.joinToString { "%.3f".format(it) }}")
            appendLine("shading ${shading?.let { "${it.rows}x${it.cols}, centre≈${"%.2f".format(it.at(0, 0.5f, 0.5f))} corner≈${"%.2f".format(it.at(0, 0f, 0f))}" } ?: "none"}")
            // Colour part of the shading map: R/G and B/G at each corner relative to the centre (1.00 = no colour change).
            shading?.let { sh ->
                val cols = RawFrame.cfaColors(arrangement)
                val pr = cols.indexOf(0); val pg = cols.indexOf(1); val pb = cols.indexOf(2)
                fun ratio(p: Int, x: Float, y: Float) = sh.at(p, x, y) / sh.at(pg, x, y)
                val cr = ratio(pr, 0.5f, 0.5f); val cb = ratio(pb, 0.5f, 0.5f)
                val corners = listOf("TL" to (0f to 0f), "TR" to (1f to 0f), "BL" to (0f to 1f), "BR" to (1f to 1f))
                appendLine("shading colour vs centre (R/G, B/G): " + corners.joinToString(" ") { (n, p) ->
                    "$n ${"%.2f".format(ratio(pr, p.first, p.second) / cr)}/${"%.2f".format(ratio(pb, p.first, p.second) / cb)}" })
            }
            appendLine("post-raw boost ${res.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: "—"}  exposure ${res.get(CaptureResult.SENSOR_EXPOSURE_TIME)}ns  iso ${res.get(CaptureResult.SENSOR_SENSITIVITY)}")
        }
        // Noise model: the camera's profile if reported, else a typical 1/2" sensor scaled by ISO.
        val iso = (res.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100) * ((res.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100) / 100f)
        val prof = res.get(CaptureResult.SENSOR_NOISE_PROFILE)
        // The phone may under-report its noise, so never go below a typical sensor at this ISO (1.0.9).
        val estS = 1.7e-4f * iso / 100f
        val estO = (0.0052f * iso / 6400f).let { max(it, 4e-4f) * max(it, 4e-4f) }
        val (ns, no) = if (prof != null && prof.isNotEmpty())
            max(prof.map { it.first.toFloat() }.average().toFloat(), estS) to max(prof.map { it.second.toFloat() }.average().toFloat(), estO)
        else estS to estO
        val diag2 = diag + "noise model ${if (prof != null) "camera" else "estimated"}: shot ${"%.2e".format(ns)}  read σ ${"%.4f".format(kotlin.math.sqrt(no))}\n"
        return RawFrame(w, h, data, RawFrame.cfaColors(arrangement), black, white, gains, ccm, shading).also {
            it.diag = diag2; it.noiseS = ns; it.noiseO = no
        }
    }

    companion object {
        private const val RAW_VIDEO_WAIT_MS = 2500L
        /** 1.5.206: the light viewfinder's stream, at most this wide; how long a RAW frame for it may take. */
        private const val LIGHT_WIDTH = 1440
        private const val MATCH_WAIT_MS = 1500L
        /** 1.5.173: a learned flash colour for Settings: colour temperature (K), green–magenta offset and readings. */
        class LearnedInfo(val kelvin: Float, val gm: Double, val count: Int)
        /**
         * The learned colour ([prefix] "" = back LED, "s" = front screen) of the main camera facing [front], or null
         * when nothing is learned yet.
         */
        fun learnedInfo(ctx: Context, front: Boolean, prefix: String): LearnedInfo? = try {
            val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val want = if (front) CameraMetadata.LENS_FACING_FRONT else CameraMetadata.LENS_FACING_BACK
            val id = mgr.cameraIdList.firstOrNull { mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want }
            val p = ctx.getSharedPreferences(FlashWb.PREFS, Context.MODE_PRIVATE)
            val r = p.getFloat("${prefix}r_$id", 0f); val b = p.getFloat("${prefix}b_$id", 0f)
            if (id == null || r <= 0f || b <= 0f) null else {
                val c = mgr.getCameraCharacteristics(id)
                fun m9(t: android.hardware.camera2.params.ColorSpaceTransform?) = t?.let { x -> FloatArray(9) { x.getElement(it % 3, it / 3).toFloat() } }
                val cm1 = m9(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)); val cm2 = m9(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2))
                val i1 = (c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: 21); val i2 = (c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2) ?: 17).toInt()
                val n = floatArrayOf(r, 1f, b)
                val hiCm = if (SensorColor.illuminantCct(i1) >= SensorColor.illuminantCct(i2)) cm1 else cm2
                val d65 = hiCm?.let { SensorColor.mulVec(it, floatArrayOf(0.9505f, 1f, 1.089f)) }?.let { floatArrayOf(it[0] / it[1], 1f, it[2] / it[1]) }
                LearnedInfo(PhotoWb.cct(cm1, cm2, i1, i2, n), d65?.let { FlashWb.offsets(n, it).second } ?: 0.0, p.getInt("${prefix}n_$id", 0))
            }
        } catch (e: Exception) { null }
        /** Forget both learned flash colours (every camera); the camera reloads them before its next use. */
        fun forgetLearned(ctx: Context) {
            val p = ctx.getSharedPreferences(FlashWb.PREFS, Context.MODE_PRIVATE)
            val gen = p.getInt("gen", 0) + 1
            p.edit().clear().putInt("gen", gen).apply()
        }
        /** 1.5.141: sensor readout after the exposure, before the next photo may start. */
        private const val EXPOSURE_READOUT_MS = 40L
        /** 1.5.145: how long after its result a shot may wait for its JPEG / RAW before it is finished without them. */
        private const val STILL_IMAGE_WAIT_MS = 6000L
        /** The longest a closing camera waits for shots on their way, on top of a manual shutter. */
        private const val CLOSE_WAIT_MS = 8000L
        private const val TAG = "CameraController"

        /** sRGB OETF as Camera2 tonemap points (in, out pairs), denser in the shadows. */
        fun srgbCurve(points: Int): FloatArray {
            val n = points.coerceIn(2, 64)
            val out = FloatArray(n * 2)
            for (i in 0 until n) {
                val t = i / (n - 1f)
                val x = t * t
                out[i * 2] = x
                out[i * 2 + 1] = Lut.srgbEncode(x)
            }
            return out
        }

        /** Write a DNG from the copied RAW samples (any thread). */
        fun writeDng(creator: DngCreator, frame: RawFrame, out: java.io.OutputStream) = writeDng(creator, frame.w, frame.h, frame.data, out)

        /** Write a DNG from any samples of the frame's size (night mode writes the merged ones). */
        fun writeDng(creator: DngCreator, w: Int, h: Int, data: ShortArray, out0: java.io.OutputStream, white: Float? = null) {
            val n = dngNeutrals[creator]  // kept: a failed write is tried again elsewhere
            val out = if (n != null || white != null) DngNeutralStream(out0, n, white) else out0
            val buf = java.nio.ByteBuffer.allocateDirect(data.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            buf.asShortBuffer().put(data)
            buf.rewind()
            creator.writeByteBuffer(out, Size(w, h), buf, 0)
            if (out !== out0) out.close()  // flushes the patched head; out0 is closed by the caller
        }

        /** 1.5.12: AsShotNeutral to write for a DngCreator (our own white balance), see [DngNeutralStream]. */
        private val dngNeutrals = java.util.Collections.synchronizedMap(java.util.WeakHashMap<DngCreator, FloatArray>())
        private val FOCUS_TOKEN = Any()
        const val FLASH_LOCK_MS = 15_000L
        /** 1.5.35: a manual shutter at least this slow, with the flash, is taken as a light trail (two frames). */
        const val TRAIL_MIN_NS = 66_000_000L
        /** 1.5.42: longest wait for the flash to report READY before a flash photo. */
        const val FLASH_READY_MS = 700L
        /** The room's frame of a trail sits this many stops under the room's own exposure. */
        const val TRAIL_UNDER = 1.0

        /**
         * EXIF/DNG Orientation for a clockwise [rotation] followed by a horizontal [mirror] of the upright picture, the
         * same turn as RawDeveloper.Orient (the developed JPEG). 1.5.60 (Tom: vertical selfie DNGs upside down in
         * darktable): mirrored 90/270 were swapped (TRANSVERSE/TRANSPOSE), which is the right picture turned 180°.
         * Rotate 90 + mirror = TRANSPOSE (5, pixel (x, y) shows at (y, x)); rotate 270 + mirror = TRANSVERSE (7).
         */
        fun exifOrientation(rotation: Int, mirror: Boolean): Int = when (((rotation % 360) + 360) % 360) {
            90 -> if (mirror) ExifInterface.ORIENTATION_TRANSPOSE else ExifInterface.ORIENTATION_ROTATE_90
            180 -> if (mirror) ExifInterface.ORIENTATION_FLIP_VERTICAL else ExifInterface.ORIENTATION_ROTATE_180
            270 -> if (mirror) ExifInterface.ORIENTATION_TRANSVERSE else ExifInterface.ORIENTATION_ROTATE_270
            else -> if (mirror) ExifInterface.ORIENTATION_FLIP_HORIZONTAL else ExifInterface.ORIENTATION_NORMAL
        }
    }
}
