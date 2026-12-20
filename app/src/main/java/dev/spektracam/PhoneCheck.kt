package dev.spektracam

import android.app.ActivityManager
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.os.Environment
import android.os.StatFs
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * 1.5.134 (Tom, 20 Dec: "take inspiration from the other app how it checks for cameras, phone capabilities"): what this
 * phone gives Safelight, read once during setup, and the settings that follow from it.
 *
 * Every camera Safelight can use ([Lenses]) is read for what the film pipeline depends on: sensor data (RAW) and its
 * bit depth, how fast the RAW stream runs (the RAW viewfinder and film video need it at viewfinder speed), manual
 * exposure ranges, focus, the maker's colour data, flash and optical stabilisation. Then the phone itself: chip, memory,
 * graphics, Android, free space, and what video it can record.
 *
 * Nothing is opened or captured here: all of it comes from the camera's published characteristics, so it takes
 * milliseconds. [Lenses.verify] (opening unlisted cameras) is the only slow part and stays where it was.
 */
object PhoneCheck {

    /** ok = works fully · part = works with a limit · no = not offered (Safelight uses a fallback). */
    enum class Level { OK, PART, NO, INFO }

    class Item(val label: String, val value: String, val level: Level)

    class Group(val title: String, val tag: String?, val items: List<Item>)

    class Report(
        val groups: List<Group>,
        /** The back main camera gives sensor data. */
        val raw: Boolean,
        /** Frames per second of that camera's RAW stream at its largest size (0 = no RAW). */
        val rawFps: Float,
        /** What setup chose for this phone, one line each. */
        val choices: List<String>,
    )

    /** One camera's facts, read from its characteristics (kept apart so tests can feed them). */
    class CamFacts(
        val raw: Boolean,
        val rawBits: Int,
        val rawW: Int,
        val rawH: Int,
        val rawFps: Float,
        val minExposureNs: Long,
        val maxExposureNs: Long,
        val isoMin: Int,
        val isoMax: Int,
        /** Dioptres; 0 = fixed focus. */
        val minFocus: Float,
        val colourData: Boolean,
        val flash: Boolean,
        val ois: Boolean,
        /** INFO_SUPPORTED_HARDWARE_LEVEL. */
        val level: Int,
    )

    class PhoneFacts(
        val name: String,
        val chip: String,
        val ramGb: Float,
        val glEs: String,
        val android: String,
        val freeGb: Float,
        val bestVideo: String?,
        val hevc: Boolean,
        val hevc10: Boolean,
        val stabilise: Boolean,
    )

    @Volatile private var memo: Report? = null
    private var testFacts: Pair<Map<String, CamFacts>, PhoneFacts>? = null

    /** For tests: [cams] by lens key, and the phone. */
    fun useForTest(cams: Map<String, CamFacts>?, phone: PhoneFacts?) {
        testFacts = if (cams != null && phone != null) cams to phone else null
        memo = null
    }

    fun forget() { memo = null }

    @Volatile private var memoLang = false

    fun run(context: Context): Report {
        memo?.takeIf { memoLang == Tr.active }?.let { return it }
        memoLang = Tr.active
        val found = Lenses.get(context)
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val test = testFacts
        val facts = HashMap<String, CamFacts>()
        for (l in found.lenses) {
            val f = test?.first?.get(l.key) ?: if (test == null) runCatching { read(cm.getCameraCharacteristics(l.id)) }.getOrNull() else null
            if (f != null) facts[l.key] = f
        }
        val phone = test?.second ?: readPhone(context)
        return build(found, facts, phone).also { memo = it }
    }

    // ---------------------------------------------------------------- reading

    fun read(c: CameraCharacteristics): CamFacts {
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList().orEmpty()
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val raw = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps
        val rawSize = if (raw) map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height } else null
        val rawFps = rawSize?.let { s -> map?.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, s)?.takeIf { it > 0 }?.let { 1e9f / it } } ?: 0f
        val white = c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 0
        val manual = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps
        val exp = if (manual) c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) else null
        val iso = if (manual) c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) else null
        return CamFacts(
            raw = rawSize != null,
            rawBits = if (white > 0) (ln(white + 1.0) / ln(2.0)).roundToInt() else 0,
            rawW = rawSize?.width ?: 0, rawH = rawSize?.height ?: 0,
            rawFps = if (rawFps > 0f && rawFps < 1000f) rawFps else if (rawSize != null) 30f else 0f,
            minExposureNs = exp?.lower ?: 0L, maxExposureNs = exp?.upper ?: 0L,
            isoMin = iso?.lower ?: 0, isoMax = iso?.upper ?: 0,
            minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
            colourData = c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1) != null || c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1) != null,
            flash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true,
            ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.any { it == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON } == true,
            level = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: -1,
        )
    }

    private fun readPhone(context: Context): PhoneFacts {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val chip = if (Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL.isNotBlank() && Build.SOC_MODEL != Build.UNKNOWN)
            listOf(Build.SOC_MANUFACTURER, Build.SOC_MODEL).filter { it.isNotBlank() && it != Build.UNKNOWN }.joinToString(" ")
            else Build.HARDWARE
        val free = runCatching { StatFs(Environment.getExternalStorageDirectory().path).availableBytes / 1e9f }.getOrDefault(0f)
        val v = runCatching { VideoCaps.get(context, false) }.getOrNull()
        val best = v?.modes?.filter { !it.highSpeed }?.maxWithOrNull(compareBy({ it.w.toLong() * it.h }, { it.fps }))
        val hevc10 = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { ci ->
                ci.isEncoder && ci.supportedTypes.any { it.equals("video/hevc", true) } &&
                    ci.getCapabilitiesForType("video/hevc").profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 }
            }
        }.getOrDefault(false)
        return PhoneFacts(
            name = listOf(Build.MANUFACTURER.replaceFirstChar { it.uppercase() }, Build.MODEL).joinToString(" "),
            chip = chip,
            ramGb = mem.totalMem / 1e9f,
            glEs = am.deviceConfigurationInfo.glEsVersion,
            android = "Android ${Build.VERSION.RELEASE}",
            freeGb = free,
            bestVideo = best?.label,
            hevc = v?.hevc == true,
            hevc10 = hevc10,
            stabilise = v?.canStabilise == true,
        )
    }

    // ---------------------------------------------------------------- the report

    fun shutterName(ns: Long): String {
        if (ns <= 0) return "?"
        val s = ns / 1e9
        return if (s >= 1.0) "${if (s >= 10) s.roundToInt().toString() else "%.1f".format(java.util.Locale.US, s).removeSuffix(".0")} s"
            else "1/${(1 / s).roundToInt()} s"
    }

    fun build(found: Lenses.Found, facts: Map<String, CamFacts>, phone: PhoneFacts): Report {
        val groups = ArrayList<Group>()
        val back = found.side(false)
        val front = found.side(true)
        for (l in back + front) {
            val zoomLens = l.via == "zoom"
            val f = facts[l.key]
            val items = ArrayList<Item>()
            if (zoomLens || f == null) {
                // A lens reached by zooming the main camera: its sensor data comes with the main lens's colour.
                items += Item("Sensor data (RAW)", Tr.t("No: reached by zooming the main camera, so photos are JPEG"), Level.PART)
                items += Item("Exposure", Tr.t(if (l.manual) "Manual, as the main camera" else "Automatic only"), if (l.manual) Level.OK else Level.PART)
                groups += Group(title(l), l.short, items)
                continue
            }
            items += if (f.raw) Item("Sensor data (RAW)", listOfNotNull(
                    if (f.rawBits > 0) "${f.rawBits}-bit" else null,
                    if (f.rawW > 0) "%.0f MP".format(java.util.Locale.US, f.rawW * f.rawH / 1e6) else null).joinToString(" · "), Level.OK)
                else Item("Sensor data (RAW)", Tr.t("Not offered: looks develop from the phone's image"), Level.NO)
            if (f.raw) items += Item("RAW viewfinder and film video", when {
                f.rawFps >= 24f -> Tr.t("Smooth, {0} fps").replace("{0}", f.rawFps.roundToInt().coerceAtMost(30).toString())
                f.rawFps >= 12f -> Tr.t("Slow, {0} fps: the phone stream is smoother").replace("{0}", f.rawFps.roundToInt().toString())
                else -> Tr.t("Too slow: the phone stream is used")
            }, if (f.rawFps >= 24f) Level.OK else if (f.rawFps >= 12f) Level.PART else Level.NO)
            items += if (f.maxExposureNs > 0 && f.isoMax > 0)
                Item("Manual exposure", "${shutterName(f.minExposureNs)} – ${shutterName(f.maxExposureNs)} · ISO ${f.isoMin}–${f.isoMax}", Level.OK)
                else Item("Manual exposure", Tr.t("Not offered: automatic only"), Level.NO)
            items += if (f.minFocus > 0f) Item("Focus", Tr.t("Autofocus, down to {0} cm").replace("{0}", (100f / f.minFocus).roundToInt().toString()), Level.OK)
                else Item("Focus", Tr.t("Fixed focus"), Level.PART)
            if (f.raw) items += if (f.colourData) Item("Colour data", Tr.t("From the maker, used for RAW colour"), Level.OK)
                else Item("Colour data", Tr.t("Missing: Safelight uses standard colour"), Level.PART)
            if (!l.front || f.flash) items += Item("Flash", Tr.t(if (f.flash) "Yes" else "No (screen flash on the front camera)"), if (f.flash) Level.OK else Level.INFO)
            items += Item("Optical stabilisation", Tr.t(if (f.ois) "Yes" else "No"), if (f.ois) Level.OK else Level.INFO)
            groups += Group(title(l), l.short, items)
        }
        if (found.locked.isNotEmpty()) groups += Group("Kept for the phone's own camera app", null, listOf(
            Item(found.locked.joinToString(" · ") { Tr.t(it.substringBefore(' ')) + it.removePrefix(it.substringBefore(' ')) },
                Tr.t("This phone doesn't let other apps open these lenses."), Level.NO)))

        val gl = phone.glEs.toFloatOrNull() ?: 0f
        groups += Group(phone.name, null, listOf(
            Item("Chip", phone.chip, Level.INFO),
            Item("Memory", "%.0f GB".format(java.util.Locale.US, phone.ramGb), if (phone.ramGb >= 5.5f) Level.OK else Level.PART),
            Item("Graphics", "OpenGL ES ${phone.glEs}", if (gl >= 3.1f) Level.OK else Level.NO),
            Item("System", phone.android, Level.INFO),
            Item("Free space", Tr.t("{0} GB, about {1} photos with RAW").replace("{0}", "%.0f".format(java.util.Locale.US, phone.freeGb))
                .replace("{1}", (phone.freeGb * 1000f / 30f).roundToInt().let { if (it >= 1000) "${it / 100 * 100}" else "$it" }),
                if (phone.freeGb >= 4f) Level.OK else Level.PART),
        ))
        groups += Group("Video", null, listOfNotNull(
            Item("Best format", phone.bestVideo ?: "—", if (phone.bestVideo != null) Level.OK else Level.NO),
            Item("HEVC", Tr.t(if (phone.hevc10) "Yes, also 10-bit" else if (phone.hevc) "Yes" else "No: H.264 is used"), if (phone.hevc) Level.OK else Level.PART),
            Item("Stabilisation", Tr.t(if (phone.stabilise) "Yes" else "No"), if (phone.stabilise) Level.OK else Level.INFO),
        ))

        val main = back.firstOrNull { it.isMain } ?: back.firstOrNull()
        val mf = main?.let { facts[it.key] }
        val raw = mf?.raw == true
        val fps = mf?.rawFps ?: 0f
        val choices = ArrayList<String>()
        when {
            !raw -> {
                choices += "Photos develop from the phone's image: this camera gives apps no sensor data."
                choices += "Viewfinder and video use the phone stream."
            }
            fps < 12f -> {
                choices += "Photos develop from the sensor's RAW data, with a DNG kept beside each one."
                choices += "Viewfinder and video use the phone stream: the RAW stream is too slow to watch."
            }
            else -> {
                choices += "Photos develop from the sensor's RAW data, with a DNG kept beside each one."
                choices += "The viewfinder and film video are developed live from the RAW stream, with none of the phone's own processing."
            }
        }
        if (back.size > 1 || front.size > 1) choices += "A lens button (1×) next to the flip button switches between this phone's lenses."
        if (mf != null && mf.maxExposureNs == 0L) choices += "Exposure stays automatic: the camera has no manual controls for apps."
        return Report(groups, raw, fps, choices)
    }

    private fun title(l: Lenses.Lens) = if (l.front) Tr.t("Front camera") else when (l.kind) {
        "main" -> Tr.t("Main camera")
        "wide" -> Tr.t("Ultra-wide camera")
        "tele" -> Tr.t("Tele camera")
        "macro" -> Tr.t("Macro camera")
        else -> Tr.t("Camera")
    }

    /**
     * The settings that follow from the check. Only during first setup, and only where the person hasn't chosen
     * yet: a later run never undoes a choice made in Settings.
     */
    fun apply(context: Context, r: Report) {
        val prefs = context.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
        val e = prefs.edit()
        if (!r.raw) {
            if (!prefs.contains("useRaw")) e.putBoolean("useRaw", false)
            if (!prefs.contains("keepDng")) e.putBoolean("keepDng", false)
        }
        if (!r.raw || r.rawFps < 12f) {
            if (!prefs.contains("viewfinder")) e.putString("viewfinder", "phone")
            if (!prefs.contains("videoSource")) e.putString("videoSource", "phone")
        }
        e.putLong("phoneChecked", System.currentTimeMillis()).apply()
    }
}
