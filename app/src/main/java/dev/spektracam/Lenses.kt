package dev.spektracam

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 1.5.71 (Tom, 14 Dec: friends with other phones): every camera the phone lets an app use, per side.
 *
 * Three ways a phone hands out its extra lenses:
 *  1. its own camera id in the camera list (many Samsung, Xiaomi, Motorola phones): opened directly, so RAW, manual
 *     exposure, focus and flash follow that lens's own capabilities;
 *  2. an id that isn't listed but opens anyway (some older Xiaomi / OnePlus): found by trying ids 0–15 once, after
 *     the camera is allowed ([verify]). Ids that refuse (Tom's Find X3 Neo: 2–7, "system only") are reported as locked;
 *  3. a logical camera that switches lenses by itself with CONTROL_ZOOM_RATIO (Pixel, many others): ratios below 1
 *     reach the ultra-wide, the tele's own ratio (from its physical camera's focal length) reaches the tele.
 *     These run through the main camera's id, JPEG only (the RAW of a switched lens comes with the wrong lens's colour
 *     data), with everything else as the main camera.
 * A phone that only gives one camera per side (Tom's) gets no lens button and nothing changes.
 */
object Lenses {
    private const val TAG = "Lenses"
    private const val PREFS = "spektracam"
    private const val CACHE = "lenses1571"
    private const val HIDDEN_MAX = 15
    private const val SYSTEM_CAMERA = 14 // REQUEST_AVAILABLE_CAPABILITIES_SYSTEM_CAMERA (API 30)

    class Lens(
        /** Stable key for prefs and per-lens learned data: the id, plus "z<ratio>" for zoom-ratio lenses. */
        val key: String,
        val id: String,
        val front: Boolean,
        /** CONTROL_ZOOM_RATIO to set (1 = none). */
        val zoom: Float,
        /** Field of view relative to this side's main camera (0.6 = wider, 2 = tele). */
        val ratio: Float,
        /** main · wide · tele · macro */
        val kind: String,
        val raw: Boolean,
        val manual: Boolean,
        val flash: Boolean,
        val focus: Boolean,
        val megapixels: Float,
        /** How the phone hands it out: list · hidden · zoom */
        val via: String,
    ) {
        val isMain get() = kind == "main" && zoom == 1f
        /** "1×", "0.6×", "2×", "Macro". */
        val short: String get() = if (kind == "macro") "Macro" else fmtRatio(ratio)
        val label: String get() = when (kind) {
            "main" -> if (front) "Front" else "Main"
            "wide" -> "Ultra-wide"
            "tele" -> "Tele"
            "macro" -> "Macro"
            else -> "Lens"
        }
        /** What it can do, for the intro and the lens menu. */
        fun features(): String = listOfNotNull(
            if (megapixels >= 1f) "${megapixels.roundToInt()} MP" else null,
            if (raw) "RAW" else Tr.t("JPEG only"),
            Tr.t(if (manual) "manual exposure" else "auto exposure only"),
            if (focus) null else Tr.t("fixed focus"),
            if (flash) Tr.t("flash", "lens") else null,
        ).joinToString(" · ")

        fun encode() = listOf(key, id, if (front) 1 else 0, zoom, ratio, kind, if (raw) 1 else 0, if (manual) 1 else 0,
            if (flash) 1 else 0, if (focus) 1 else 0, megapixels, via).joinToString(",")

        companion object {
            fun decode(s: String): Lens? = runCatching {
                val p = s.split(",")
                Lens(p[0], p[1], p[2] == "1", p[3].toFloat(), p[4].toFloat(), p[5], p[6] == "1", p[7] == "1", p[8] == "1", p[9] == "1", p[10].toFloat(), p[11])
            }.getOrNull()
        }
    }

    /** What the phone offers: usable lenses per side, and lenses it keeps for its own camera app (labels). */
    class Found(val lenses: List<Lens>, val locked: List<String>, val verified: Boolean) {
        fun side(front: Boolean) = lenses.filter { it.front == front }.sortedBy { if (it.kind == "macro") 99f else it.ratio }
    }

    fun fmtRatio(r: Float): String {
        val near = r.roundToInt()
        // Teles are named by their round number (a 5.3× field of view is the "5×" lens).
        return if (r >= 0.95f && abs(r - near) < (if (r >= 2f) 0.35f else 0.12f)) "$near×" else "%.1f×".format(java.util.Locale.US, r).replace(".0×", "×")
    }

    // ---------------------------------------------------------------- description of one camera

    /** The plain facts of one camera that the lens list is worked out from (kept separate so tests can feed them). */
    class Cam(
        val id: String,
        val front: Boolean,
        val focalMm: Float,
        val sensorDiagMm: Float,
        val pixels: Long,
        val minFocus: Float,
        val raw: Boolean,
        val manual: Boolean,
        val flash: Boolean,
        val usable: Boolean,
        val system: Boolean,
        val logical: Boolean,
        val zoomMin: Float,
        val zoomMax: Float,
        val physical: List<Cam> = emptyList(),
    ) {
        /** 35 mm equivalent focal length. */
        val eq: Float get() = if (sensorDiagMm > 0f) focalMm * 43.27f / sensorDiagMm else focalMm * 7f
        val mp: Float get() = pixels / 1e6f
        val isMacro: Boolean get() = mp <= 5.5f && (minFocus == 0f || minFocus >= 15f)
    }

    fun describe(cm: CameraManager, id: String): Cam? = runCatching { describe(id, cm.getCameraCharacteristics(id), cm) }.getOrNull()

    private fun describe(id: String, c: CameraCharacteristics, cm: CameraManager?): Cam {
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList().orEmpty()
        val phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val pix = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val zr = if (Build.VERSION.SDK_INT >= 30) c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null
        val logical = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in caps
        val physical = if (logical && cm != null) c.physicalCameraIds.filter { it != id }.mapNotNull { p ->
            runCatching { describe(p, cm.getCameraCharacteristics(p), null) }.getOrNull()
        } else emptyList()
        return Cam(
            id = id,
            front = c.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT,
            focalMm = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f,
            sensorDiagMm = phys?.let { hypot(it.width, it.height) } ?: 0f,
            pixels = pix?.let { it.width.toLong() * it.height } ?: 0L,
            minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
            raw = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps,
            manual = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps &&
                c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) != null && c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) != null,
            flash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true,
            // A depth or other helper camera can't give a picture.
            usable = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE in caps && (pix?.let { it.width.toLong() * it.height } ?: 0L) >= 1_500_000L,
            system = SYSTEM_CAMERA in caps,
            logical = logical,
            zoomMin = zr?.lower ?: 1f,
            zoomMax = zr?.upper ?: 1f,
            physical = physical,
        )
    }

    // ---------------------------------------------------------------- the list

    /**
     * Works out the lens list from the cameras: [listed] in the phone's camera list order, [hidden] = ids that answer
     * but aren't listed, with [opens] saying which of those really open (null = not tried yet: left out).
     */
    fun build(listed: List<Cam>, hidden: List<Cam>, opens: Map<String, Boolean>?): Found {
        val out = ArrayList<Lens>()
        val locked = ArrayList<String>()
        for (front in listOf(false, true)) {
            val side = listed.filter { it.front == front && it.usable }
            val main = side.firstOrNull() ?: listed.firstOrNull { it.front == front } ?: continue
            val mainEq = main.eq.takeIf { it > 0f } ?: 26f
            fun lensOf(c: Cam, via: String): Lens {
                val r = (c.eq / mainEq).takeIf { it.isFinite() && it > 0f } ?: 1f
                val kind = when { c === main -> "main"; c.isMacro -> "macro"; r < 0.85f -> "wide"; r > 1.35f -> "tele"; else -> "main" }
                return Lens(c.id, c.id, front, 1f, if (c === main) 1f else r, kind, c.raw, c.manual, c.flash, c.minFocus > 0f, c.mp, via)
            }
            val mine = ArrayList<Lens>()
            mine += lensOf(main, "list")
            fun isDuplicate(l: Lens) = mine.any { m -> m.kind == l.kind && (l.kind == "macro" || abs(m.ratio / l.ratio - 1f) < 0.12f) }
            for (c in side) {
                if (c === main) continue
                val l = lensOf(c, "list")
                // A second "main" (a logical copy of the main camera) adds nothing.
                if (l.kind == "main" || isDuplicate(l)) continue
                mine += l
            }
            for (c in hidden.filter { it.front == front && it.usable }) {
                val l = lensOf(c, "hidden")
                if (l.kind == "main") continue
                if (c.system || opens?.get(c.id) == false) {
                    // Kept for the phone's own camera app. Report each kind once.
                    val name = if (l.kind == "macro") "Macro" else "${l.label} ${l.short}"
                    if (mine.none { it.kind == l.kind && abs(it.ratio / l.ratio - 1f) < 0.12f } && locked.none { it.startsWith(l.label) }) locked += name
                    continue
                }
                if (opens?.get(c.id) != true || isDuplicate(l)) continue
                mine += l
            }
            // Zoom ratios of a logical main camera: the ultra-wide below 1, a tele at its own ratio.
            if (main.zoomMin < 0.95f) {
                val physWide = main.physical.filter { it.usable }.map { it.eq / mainEq }.filter { it < 0.85f }.maxOrNull()
                val z = maxOf(main.zoomMin, physWide ?: main.zoomMin)
                val l = Lens("${main.id}z${"%.2f".format(java.util.Locale.US, z)}", main.id, front, z, z, "wide", false, main.manual, main.flash, main.minFocus > 0f, main.mp, "zoom")
                if (!isDuplicate(l)) mine += l
            }
            for (p in main.physical.filter { it.usable && !it.isMacro }) {
                val r = p.eq / mainEq
                if (r <= 1.35f || r > main.zoomMax + 0.01f) continue
                val z = (r * 10f).roundToInt() / 10f
                val l = Lens("${main.id}z${"%.2f".format(java.util.Locale.US, z)}", main.id, front, z, z, "tele", false, main.manual, main.flash, main.minFocus > 0f, p.mp, "zoom")
                if (!isDuplicate(l)) mine += l
            }
            out += mine
        }
        return Found(out, locked, opens != null || hidden.isEmpty())
    }

    // ---------------------------------------------------------------- on the phone

    @Volatile private var memo: Found? = null
    /** Tests: a made-up phone's lenses (null = look at the real cameras again). */
    fun useForTest(f: Found?) { memo = f }

    private fun fingerprint() = "${Build.FINGERPRINT}|v1"

    /** The lens list (cached per phone build). Hidden ids that weren't tried yet are left out until [verify] ran. */
    fun get(context: Context): Found {
        memo?.let { return it }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cached = prefs.getString(CACHE, null)
        if (cached != null) {
            val lines = cached.split("\n")
            if (lines.firstOrNull() == fingerprint()) {
                val lenses = lines.drop(1).filter { it.startsWith("L ") }.mapNotNull { Lens.decode(it.substring(2)) }
                val locked = lines.drop(1).filter { it.startsWith("X ") }.map { it.substring(2) }
                if (lenses.isNotEmpty()) return Found(lenses, locked, true).also { memo = it }
            }
        }
        return scan(context, null).also { memo = it }
    }

    private fun scan(context: Context, opens: Map<String, Boolean>?): Found {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val ids = runCatching { cm.cameraIdList.toList() }.getOrElse { emptyList() }
        val listed = ids.mapNotNull { describe(cm, it) }
        val hidden = (0..HIDDEN_MAX).map { it.toString() }.filter { it !in ids }.mapNotNull { describe(cm, it) }
        val f = build(listed, hidden, opens)
        Log.i(TAG, "lenses: " + f.lenses.joinToString { "${it.key} ${it.short} ${it.via}" } + " · locked " + f.locked.joinToString())
        return f
    }

    /**
     * Once the camera is allowed: tries the hidden ids that might be lenses, then stores the final list for this phone
     * build. [done] runs on a background thread. Without hidden candidates it finishes at once.
     */
    fun verify(context: Context, done: (Found) -> Unit) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (isVerified(app)) { done(get(app)); return }
        // Without the camera allowed every try would fail and the lenses would be reported as locked.
        if (androidx.core.content.ContextCompat.checkSelfPermission(app, android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            done(get(app)); return
        }
        synchronized(waiters) {
            waiters += done
            if (waiters.size > 1) return // a check is running already (the intro and the shoot screen can both ask)
        }
        Thread {
            val cm = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val ids = runCatching { cm.cameraIdList.toList() }.getOrElse { emptyList() }
            val candidates = (0..HIDDEN_MAX).map { it.toString() }.filter { it !in ids }.mapNotNull { describe(cm, it) }
                .filter { it.usable && !it.system }
            val th = HandlerThread("lenses").apply { start() }
            val opens = HashMap<String, Boolean>()
            for (c in candidates) opens[c.id] = tryOpen(cm, c.id, Handler(th.looper))
            th.quitSafely()
            val f = scan(app, opens)
            val text = buildString {
                append(fingerprint())
                for (l in f.lenses) append("\nL ").append(l.encode())
                for (x in f.locked) append("\nX ").append(x)
            }
            prefs.edit().putString(CACHE, text).apply()
            memo = f
            val all = synchronized(waiters) { waiters.toList().also { waiters.clear() } }
            all.forEach { it(f) }
        }.start()
    }
    private val waiters = ArrayList<(Found) -> Unit>()

    /** The hidden ids were tried on this phone build (or there were none to try). */
    fun isVerified(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(CACHE, null)?.startsWith(fingerprint() + "\n") == true

    /** Settings › Camera info: look again (after a system update the list can change). */
    fun forget(context: Context) {
        memo = null
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(CACHE).apply()
    }

    private fun tryOpen(cm: CameraManager, id: String, h: Handler): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        try {
            @Suppress("MissingPermission")
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { ok = true; d.close(); latch.countDown() }
                override fun onDisconnected(d: CameraDevice) { d.close(); latch.countDown() }
                override fun onError(d: CameraDevice, e: Int) { d.close(); latch.countDown() }
            }, h)
        } catch (t: Throwable) {
            Log.i(TAG, "camera $id refused: ${t.message}")
            return false
        }
        latch.await(2, TimeUnit.SECONDS)
        return ok
    }

    // ---------------------------------------------------------------- the chosen lens

    private fun prefKey(front: Boolean) = if (front) "lensFront" else "lensBack"

    /** The lens chosen for this side, or its main camera. */
    fun chosen(context: Context, front: Boolean): Lens? {
        val side = get(context).side(front)
        val key = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(prefKey(front), null)
        return side.firstOrNull { it.key == key } ?: side.firstOrNull { it.kind == "main" } ?: side.firstOrNull()
    }

    fun choose(context: Context, lens: Lens) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(prefKey(lens.front), lens.key).apply()
    }

    /** The next lens on this side, in the order wide → main → tele → macro, wrapping round. */
    fun next(context: Context, cur: Lens?, front: Boolean): Lens? {
        val side = get(context).side(front)
        if (side.size < 2) return null
        val i = side.indexOfFirst { it.key == cur?.key }
        return side[(i + 1).mod(side.size)]
    }
}
