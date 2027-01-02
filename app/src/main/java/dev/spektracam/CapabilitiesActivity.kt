package dev.spektracam

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.ImageFormat
import android.graphics.Typeface
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.media.MediaCodecList
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity

/** Reports what the phone's camera stack exposes to third-party apps, so we know which formats are possible. */
class CapabilitiesActivity : ComponentActivity() {

    private val prefs by lazy { getSharedPreferences("spektracam", MODE_PRIVATE) }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Themes.apply(this)
        val report = try { buildReport() } catch (t: Throwable) { "Report failed: $t" }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.ink))
            setPadding(dp(18f), dp(40f), dp(18f), dp(18f))
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(this).apply {
            text = "Camera info"
            textSize = 22f
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            setTextColor(getColor(R.color.paper))
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(pill("COPY") {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Safelight capabilities", report))
            Tr.toast(this, "Copied", Toast.LENGTH_SHORT).show()
        })
        // 1.4.2: a diagnostics capture of the live camera (frames, white balance, dark levels) for the next hunt.
        header.addView(pill("CAPTURE") {
            getSharedPreferences("spektracam", MODE_PRIVATE).edit().putBoolean("diagRequest", true).apply()
            Tr.toast(this, "Point the camera at the scene: the capture is saved in 2 seconds", Toast.LENGTH_LONG).show()
            finish()
        })
        header.addView(pill("SHARE") {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, report)
            }, "Share report"))
        })
        header.addView(TextView(this).apply {
            text = "✕"
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.paper))
            setBackgroundResource(R.drawable.round_btn)
            contentDescription = "Close camera info"
            setOnClickListener { finish() }
            layoutParams = LinearLayout.LayoutParams(dp(44f), dp(44f)).apply { marginStart = dp(8f) }
        })
        root.addView(header)
        // 1.5.24: measures whether RAW can run as a video stream (route to a developable "video negative").
        val testBtn = pill("TEST VIDEO FROM RAW (5 S)") {}
        testBtn.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40f)).apply { topMargin = dp(10f); bottomMargin = dp(6f) }
        testBtn.setOnClickListener {
            testBtn.isEnabled = false
            testBtn.text = Tr.t("Testing… keep the phone still")
            VideoNegProbe.liveTest(applicationContext) { res ->
                prefs.edit().putString("rawVideoTest", res).apply()
                runOnUiThread { recreate() }
            }
        }
        root.addView(testBtn)
        // 1.5.35: hunts for the other lenses (ultra-wide, tele, macro).
        val lensBtn = pill("TEST OTHER LENSES (15 S)") {}
        lensBtn.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40f)).apply { bottomMargin = dp(6f) }
        lensBtn.setOnClickListener {
            lensBtn.isEnabled = false
            lensBtn.text = Tr.t("Testing… keep the phone still")
            LensProbe.liveTest(applicationContext) { res ->
                prefs.edit().putString("lensTest", res).apply()
                runOnUiThread { recreate() }
            }
        }
        root.addView(lensBtn)
        // 1.5.199: what each part of the live picture costs; runs on the shoot screen.
        // 1.5.208 (Tom: "does it test video as well?"): one for photos, one for video.
        for ((label, kind) in listOf("TEST BATTERY, PHOTO (2 MIN)" to "photo", "TEST BATTERY, VIDEO (2 MIN)" to "video")) {
            val powerBtn = pill(label) {
                prefs.edit().putString("powerTestAsked", kind).apply()
                Tr.toast(this, "The test runs on the camera screen: put the phone down and wait until it says done", Toast.LENGTH_LONG).show()
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                finish()
            }
            powerBtn.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40f)).apply { bottomMargin = dp(6f) }
            root.addView(powerBtn)
        }


        val body = TextView(this).apply {
            text = report
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(getColor(R.color.paper))
            setTextIsSelectable(true)
        }
        root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun pill(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 12f
        letterSpacing = 0.1f
        gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        setTextColor(getColor(R.color.paper))
        setBackgroundResource(R.drawable.pill)
        setPadding(dp(14f), 0, dp(14f), 0)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36f)).apply { marginStart = dp(8f) }
        setOnClickListener { onClick() }
    }

    // ---------- report ----------

    private fun buildReport(): String {
        val cm = getSystemService(CAMERA_SERVICE) as CameraManager
        val sb = StringBuilder()
        sb.appendLine("${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        sb.appendLine("Last camera JPEG colour space: ${prefs.getString("lastJpegColorSpace", "— (take a photo first)")}")
        sb.appendLine("Neutral pipeline: ${prefs.getString("neutralStatus", "— (open the camera first)")}")
        sb.appendLine()
        sb.appendLine("HEAT (as the phone reports it)")
        sb.appendLine("${prefs.getString("lastThermal", "— (nothing recorded yet)")}; highest seen: ${prefs.getInt("thermalWorst", 0)}")
        sb.appendLine()
        sb.appendLine("BATTERY USE (whole phone, screen included, while not charging)")
        sb.appendLine(PowerLog.report(this))
        for (v in listOf(false, true)) prefs.getString(PowerLog.testKey(v), null)?.let { sb.appendLine("Battery test, $it") }
        sb.appendLine()
        sb.appendLine("LAST RECORDING START")
        sb.appendLine(prefs.getString("lastVideoDiag", "— (nothing recorded yet)"))
        sb.appendLine()
        sb.appendLine("VIDEO (back camera)")
        sb.appendLine(VideoCaps.get(this, false).detail)
        sb.appendLine("VIDEO (front camera)")
        sb.appendLine(VideoCaps.get(this, true).detail)
        sb.appendLine()
        sb.appendLine("VIDEO NEGATIVE: LOG, HLG OR RAW (1.5.24)")
        sb.appendLine(try { VideoNegProbe.staticReport(this) } catch (t: Throwable) { "probe failed: $t" })
        sb.appendLine(prefs.getString("rawVideoTest", "RAW VIDEO TEST: not run yet (button at the top)"))
        sb.appendLine()
        sb.appendLine("LENSES SAFELIGHT USES (1.5.71)")
        try {
            val f = Lenses.get(this)
            for (l in f.lenses) sb.appendLine("  ${if (l.front) "front" else "back"} ${l.short} ${l.label}: camera ${l.id}${if (l.zoom != 1f) " at zoom ${l.zoom}" else ""} (${l.via}) · ${l.features()}")
            sb.appendLine("  locked: ${f.locked.ifEmpty { listOf("none") }.joinToString()} · unlisted ids tried: ${Lenses.isVerified(this)}")
        } catch (t: Throwable) { sb.appendLine("  failed: $t") }
        sb.appendLine()
        sb.appendLine("OTHER LENSES (1.5.35)")
        sb.appendLine(try { LensProbe.staticReport(this) } catch (t: Throwable) { "probe failed: $t" })
        sb.appendLine(prefs.getString("lensTest", "OTHER LENSES TEST: not run yet (button at the top)"))
        sb.appendLine()
        sb.appendLine("EXPOSURE SETTINGS AND LIVE METER (1.3.16)")
        sb.appendLine("Dim scenes kept dim: ${AutoExposure.keepDimScenesDim} · bright areas protected: ${AutoExposure.protectHighlights} · RAW: ${prefs.getBoolean("useRaw", true)} · white balance: ${prefs.getString("autoWb", "natural")}")
        sb.appendLine("Light viewfinder: ${ViewMatcher.diag}")
        sb.appendLine("Preview calibration (back): ${prefs.getString("caln8_back", "none (not learned yet)")}")
        sb.appendLine("Last preview meter: ${MainActivity.liveDiag}")
        sb.appendLine("Screen flash (front): ${MainActivity.screenFlashDiag}")
        sb.appendLine("White balance: ${MainActivity.wbLive}")
        sb.appendLine()
        sb.appendLine("LAST RAW SHOT")
        sb.appendLine(prefs.getString("lastRawDiag", "— (take a RAW photo first)"))
        sb.appendLine("Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT} · build ${Build.DISPLAY}")
        sb.appendLine()

        val listed = cm.cameraIdList.toList()
        val all = LinkedHashMap<String, String>() // id -> how found
        listed.forEach { all[it] = "listed" }
        for (id in listed) {
            runCatching { cm.getCameraCharacteristics(id).physicalCameraIds }.getOrNull()?.forEach { all.putIfAbsent(it, "physical of $id") }
        }
        for (i in 0..31) {
            val id = i.toString()
            if (id !in all && runCatching { cm.getCameraCharacteristics(id) }.isSuccess) all[id] = "UNLISTED (opened by id)"
        }

        var anyRaw = false; var backRaw = false; var anyTenBit = false; var anyHeic = false; var anyUltraHigh = false
        val details = StringBuilder()
        for ((id, how) in all) {
            val c = runCatching { cm.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val caps = c.get(REQUEST_AVAILABLE_CAPABILITIES)?.toList() ?: emptyList()
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
                CameraMetadata.LENS_FACING_BACK -> "back"; CameraMetadata.LENS_FACING_FRONT -> "front"
                CameraMetadata.LENS_FACING_EXTERNAL -> "external"; else -> "?"
            }
            val level = when (c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                0 -> "LIMITED"; 1 -> "FULL"; 2 -> "LEGACY"; 3 -> "LEVEL_3"; 4 -> "EXTERNAL"; else -> "?"
            }
            val raw = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)
            val rawSizes = map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.sortedByDescending { it.width * it.height } ?: emptyList()
            val jpeg = map?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width * it.height }
            val yuv = map?.getOutputSizes(ImageFormat.YUV_420_888)?.maxByOrNull { it.width * it.height }
            val heic = map?.outputFormats?.contains(ImageFormat.HEIC) == true
            val tenBit = Build.VERSION.SDK_INT >= 33 && caps.contains(18)
            val ultra = caps.contains(16)
            val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString("/") { "%.2f".format(it) }
            val ap = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.joinToString("/") { "f%.1f".format(it) }
            val pix = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            val phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val exp = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)

            if (raw && rawSizes.isNotEmpty()) { anyRaw = true; if (facing == "back") backRaw = true }
            if (tenBit) anyTenBit = true
            if (heic) anyHeic = true
            if (ultra) anyUltraHigh = true

            details.appendLine("── Camera $id · $facing · $how")
            details.appendLine("  level        $level")
            details.appendLine("  lens         ${focal ?: "?"} mm  ${ap ?: ""}")
            details.appendLine("  sensor       ${pix?.let { "${it.width}×${it.height} (${mp(it.width, it.height)})" } ?: "?"}  ${phys?.let { "%.2f×%.2f mm".format(it.width, it.height) } ?: ""}")
            if (Build.VERSION.SDK_INT >= 31) {
                c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION)?.let {
                    details.appendLine("  max-res mode ${it.width}×${it.height} (${mp(it.width, it.height)})")
                }
            }
            details.appendLine("  JPEG max     ${jpeg?.let { "${it.width}×${it.height} (${mp(it.width, it.height)})" } ?: "—"}")
            details.appendLine("  YUV max      ${yuv?.let { "${it.width}×${it.height} (${mp(it.width, it.height)})" } ?: "—"}")
            details.appendLine("  RAW          ${if (raw && rawSizes.isNotEmpty()) "YES " + rawSizes.joinToString { "${it.width}×${it.height}" } else if (raw) "capability, but no RAW sizes" else "no"}")
            details.appendLine("  HEIC stream  ${if (heic) "yes" else "no"}")
            // 1.5.56 (Tom: beauty filters on the selfie camera): what the camera's own still processing offers, and any
            // vendor controls that sound like face retouching (named so we can switch them off).
            details.appendLine("  NR modes     ${c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.joinToString() ?: "—"}  edge modes ${c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.joinToString() ?: "—"}")
            val beauty = runCatching { (c.availableCaptureRequestKeys + c.availableSessionKeys).map { it.name }.distinct() }.getOrDefault(emptyList())
                .filter { n -> listOf("beaut", "face", "skin", "smooth", "retouch", "makeup", "portrait").any { n.lowercase().contains(it) } && !n.startsWith("android.") }
            details.appendLine("  vendor face  ${if (beauty.isEmpty()) "none offered to apps" else beauty.joinToString()}")
            if (beauty.isNotEmpty()) details.appendLine("  beauty off   last session: ${OplusBeauty.status}")
            details.appendLine("  10-bit       ${if (tenBit) "yes" else "no"}")
            if (tenBit && Build.VERSION.SDK_INT >= 33) {
                c.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.supportedProfiles?.let { set ->
                    details.appendLine("  HDR profiles ${set.joinToString { profileName(it) }}")
                }
            }
            details.appendLine("  ISO          ${iso?.let { "${it.lower}–${it.upper}" } ?: "?"}   shutter ${exp?.let { "${fmtExp(it.lower)}–${fmtExp(it.upper)}" } ?: "?"}")
            val faceModes = c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)?.toList().orEmpty()
            val faceBest = when { 2 in faceModes -> "FULL"; 1 in faceModes -> "SIMPLE"; else -> "none" }
            details.appendLine("  face detect  $faceBest (modes ${faceModes.joinToString { listOf("OFF", "SIMPLE", "FULL").getOrNull(it) ?: "#$it" }.ifEmpty { "—" }}, max ${c.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) ?: 0} faces)")
            details.appendLine("  capabilities ${caps.joinToString { CAP_NAMES[it] ?: "#$it" }}")
            details.appendLine()
        }

        val hevcEncoder = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any { it.equals("video/hevc", true) }
        }

        sb.appendLine("WHAT SPEKTRA CAM COULD SAVE ON THIS PHONE")
        sb.appendLine("  JPEG                 yes (current)")
        sb.appendLine("  HEIC (app-encoded)   ${if (hevcEncoder) "yes — HEVC encoder present" else "no HEVC encoder"}")
        sb.appendLine("  HEIC (from camera)   ${if (anyHeic) "yes" else "no"}")
        sb.appendLine("  16-bit TIFF/PNG      yes (app-encoded)")
        sb.appendLine("  DNG / RAW            ${if (backRaw) "YES — back camera exposes RAW" else if (anyRaw) "front camera only" else "NO — no camera exposes RAW to apps"}")
        sb.appendLine("  10-bit HDR capture   ${if (anyTenBit) "yes" else "no"}")
        sb.appendLine("  Full-res (50 MP) mode ${if (anyUltraHigh) "yes" else "no — apps get the binned resolution"}")
        sb.appendLine("  Ultra HDR JPEG       ${if (Build.VERSION.SDK_INT >= 34) "yes" else "no — needs Android 14"}")
        sb.appendLine()
        sb.append(details)
        return sb.toString()
    }

    private fun mp(w: Int, h: Int) = "%.1f MP".format(w * h / 1_000_000f)
    private fun fmtExp(ns: Long): String = if (ns >= 1_000_000_000L) "%.0fs".format(ns / 1e9) else "1/${Math.round(1e9 / ns)}"

    private fun profileName(p: Long): String = when (p) {
        DynamicRangeProfiles.STANDARD -> "SDR"
        DynamicRangeProfiles.HLG10 -> "HLG10"
        DynamicRangeProfiles.HDR10 -> "HDR10"
        DynamicRangeProfiles.HDR10_PLUS -> "HDR10+"
        else -> "Dolby/other($p)"
    }

    companion object {
        private val CAP_NAMES = mapOf(
            0 to "BACKWARD_COMPATIBLE", 1 to "MANUAL_SENSOR", 2 to "MANUAL_POST_PROCESSING", 3 to "RAW",
            4 to "PRIVATE_REPROCESSING", 5 to "READ_SENSOR_SETTINGS", 6 to "BURST_CAPTURE", 7 to "YUV_REPROCESSING",
            8 to "DEPTH_OUTPUT", 9 to "HIGH_SPEED_VIDEO", 10 to "MOTION_TRACKING", 11 to "LOGICAL_MULTI_CAMERA",
            12 to "MONOCHROME", 13 to "SECURE_IMAGE_DATA", 14 to "SYSTEM_CAMERA", 15 to "OFFLINE_PROCESSING",
            16 to "ULTRA_HIGH_RESOLUTION_SENSOR", 17 to "REMOSAIC_REPROCESSING", 18 to "DYNAMIC_RANGE_TEN_BIT",
            19 to "STREAM_USE_CASE", 20 to "COLOR_SPACE_PROFILES",
        )
    }
}
