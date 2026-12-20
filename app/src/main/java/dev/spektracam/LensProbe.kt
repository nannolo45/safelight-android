package dev.spektracam

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * 1.5.35: looks for the phone's other lenses (ultra-wide, tele, macro). Camera2 lists only camera 0 (back
 * main) and 1 (front) to Safelight. Routes tried here:
 *  1. hidden camera ids (characteristics and a direct open of ids 2..9),
 *  2. the logical camera's zoom ratio range (a zoom below 1× = the ultra-wide behind camera 0),
 *  3. Oppo vendor keys (lens/zoom/SAT related; package-name session keys set to the stock camera's name),
 *  4. system properties that hold the "aux camera" allow list,
 *  5. OPPO's CameraUnit SDK (ColorOS camera capabilities for third-party apps; needs OPPO's authorisation).
 */
object LensProbe {

    private val LENSY = Regex("(?i)lens|physical|aux|sat|zoom|wide|macro|tele|multi|logical|master|slave|fov|switch|cameraid|camera\\.id|package|operation")

    private val PROPS = listOf(
        "vendor.camera.aux.packagelist", "persist.vendor.camera.privapp.list", "camera.aux.packagelist",
        "persist.camera.privapp.list", "vendor.camera.aux.packagelist2", "persist.vendor.camera.expose.aux",
        "persist.vendor.camera.extvideo.list", "ro.vendor.camera.aux.packagelist", "persist.sys.camera.packagename.list",
        "ro.product.name", "ro.build.display.id", "ro.build.version.oplusrom",
    )

    private val PACKAGES = listOf("com.oplus.camera", "com.oppo.camera", "com.coloros.ocs.opencapabilityservice", "com.oplus.ocs", "com.oplus.camera.unit.sdk")

    fun staticReport(context: Context): String {
        val sb = StringBuilder()
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val listed = cm.cameraIdList.toList()
        sb.appendLine("  listed ids: ${listed.joinToString()}")
        if (Build.VERSION.SDK_INT >= 30) sb.appendLine("  concurrent sets: ${runCatching { cm.concurrentCameraIds.joinToString { it.joinToString("+") } }.getOrElse { "— ($it)" }.ifEmpty { "none" }}")
        val hidden = (0..99).map { it.toString() }.filter { it !in listed && runCatching { cm.getCameraCharacteristics(it) }.isSuccess }
        sb.appendLine("  hidden ids that answer (0..99): ${hidden.ifEmpty { listOf("none") }.joinToString()}")
        for (id in listed + hidden) {
            val c = runCatching { cm.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList().orEmpty()
            sb.appendLine("  camera $id: facing ${c.get(CameraCharacteristics.LENS_FACING)} · focal ${c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString("/") { "%.2f".format(it) }} mm" +
                " · logical multi ${if (11 in caps) "YES" else "no"} · physical ${c.physicalCameraIds.ifEmpty { setOf("—") }.joinToString()}")
            val zr = if (Build.VERSION.SDK_INT >= 30) c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null
            sb.appendLine("    zoom ratio range ${zr?.let { "${it.lower}–${it.upper}" } ?: "—"} · max digital zoom ${c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)}" +
                " · min focus ${c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)} dpt")
            val pix = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            val phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            sb.appendLine("    sensor ${pix?.width}×${pix?.height} ${phys?.let { "%.2f×%.2f mm".format(it.width, it.height) }}")
            // Vendor characteristics about lenses, with their values.
            for (k in c.keys) {
                if (k.name.startsWith("android.") || !LENSY.containsMatchIn(k.name)) continue
                sb.appendLine("    r ${k.name} = ${show(runCatching { c.get(k) }.getOrElse { "($it)" })}")
            }
            val wr = c.availableCaptureRequestKeys.map { it.name }.filter { !it.startsWith("android.") && LENSY.containsMatchIn(it) }
            val ws = c.availableSessionKeys.orEmpty().map { it.name }.filter { !it.startsWith("android.") }
            if (wr.isNotEmpty()) sb.appendLine("    w ${wr.joinToString(" ")}")
            if (ws.isNotEmpty()) sb.appendLine("    s ${ws.joinToString(" ")}")
            val rk = c.availableCaptureResultKeys.map { it.name }.filter { !it.startsWith("android.") && LENSY.containsMatchIn(it) }
            if (rk.isNotEmpty()) sb.appendLine("    result ${rk.joinToString(" ")}")
        }
        sb.appendLine("  system properties:")
        for (p in PROPS) sb.appendLine("    $p = ${sysProp(p) ?: "(unreadable)"}")
        val pm = context.packageManager
        val libs = runCatching { pm.systemSharedLibraryNames?.filter { Regex("(?i)camera|oplus|oppo|ocs").containsMatchIn(it) } }.getOrNull()
        sb.appendLine("  system libraries: ${libs?.ifEmpty { listOf("none") }?.joinToString() ?: "—"}")
        for (p in PACKAGES) {
            val v = runCatching { @Suppress("DEPRECATION") pm.getPackageInfo(p, 0).versionName }.getOrNull()
            sb.appendLine("  package $p: ${v ?: "not visible"}")
        }
        return sb.toString()
    }

    private fun sysProp(name: String): String? = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        (cls.getMethod("get", String::class.java).invoke(null, name) as String).ifEmpty { "(empty)" }
    }.getOrNull()

    private fun show(v: Any?): String {
        val s = when (v) {
            null -> "null"
            is ByteArray -> if (v.all { it in 32..126 || it.toInt() == 0 }) "\"" + String(v).trimEnd('\u0000') + "\"" else v.joinToString(",")
            is IntArray -> v.joinToString(",", "[", "]")
            is FloatArray -> v.joinToString(",", "[", "]")
            is LongArray -> v.joinToString(",", "[", "]")
            is DoubleArray -> v.joinToString(",", "[", "]")
            is Array<*> -> v.joinToString(",", "[", "]")
            else -> v.toString()
        }
        return if (s.length > 160) s.take(160) + "…(${s.length})" else s
    }

    // ---------- live test ----------

    /** Runs every route on a background thread; [done] gets the report (on that thread). */
    fun liveTest(context: Context, done: (String) -> Unit) {
        Thread {
            val out = StringBuilder("OTHER LENSES TEST (${java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.US).format(java.util.Date())})\n")
            val th = HandlerThread("lensprobe").apply { start() }
            val h = Handler(th.looper)
            try {
                val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                val listed = cm.cameraIdList.toSet()
                // 1. open ids that aren't listed
                out.appendLine("1. opening ids that aren't listed:")
                for (i in 0..9) {
                    val id = i.toString()
                    if (id in listed) continue
                    out.appendLine("   $id: ${tryOpen(cm, id, h)}")
                }
                // 2+3. camera 0 zoom ratios, plain and with the stock camera's package name in the vendor keys
                val back = listed.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK } ?: "0"
                out.appendLine("2. camera $back, zoom ratios (focal length the camera reports per request):")
                out.append(zoomTest(cm, back, h, vendor = false))
                out.appendLine("3. same, with Oppo package/operation session keys set like the stock camera:")
                out.append(zoomTest(cm, back, h, vendor = true))
            } catch (t: Throwable) {
                out.appendLine("   failed: $t")
            }
            // 5. CameraUnit
            out.appendLine("4. OPPO CameraUnit SDK:")
            out.append(try { cameraUnitTest(context) } catch (t: Throwable) { "   failed: $t\n" })
            th.quitSafely()
            done(out.toString())
        }.start()
    }

    private fun tryOpen(cm: CameraManager, id: String, h: Handler): String {
        val latch = CountDownLatch(1)
        var res = "no answer in 2 s"
        try {
            @Suppress("MissingPermission")
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    val c = runCatching { cm.getCameraCharacteristics(id) }.getOrNull()
                    res = "OPENED (focal ${c?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString()})"
                    d.close(); latch.countDown()
                }
                override fun onDisconnected(d: CameraDevice) { res = "disconnected"; d.close(); latch.countDown() }
                override fun onError(d: CameraDevice, e: Int) { res = "error $e"; d.close(); latch.countDown() }
            }, h)
        } catch (t: Throwable) {
            return "refused: ${t.javaClass.simpleName} ${t.message}"
        }
        latch.await(2, TimeUnit.SECONDS)
        return res
    }

    private fun zoomTest(cm: CameraManager, id: String, h: Handler, vendor: Boolean): String {
        val sb = StringBuilder()
        val c = cm.getCameraCharacteristics(id)
        val ratios = mutableListOf(1f, 0.5f, 0.6f, 2f, 5f)
        if (Build.VERSION.SDK_INT >= 30) c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { ratios.add(1, it.lower); ratios += it.upper }
        val reader = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 4)
        reader.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, h)
        val exec = Executor { h.post(it) }
        val opened = CountDownLatch(1)
        var dev: CameraDevice? = null
        try {
            @Suppress("MissingPermission")
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { dev = d; opened.countDown() }
                override fun onDisconnected(d: CameraDevice) { d.close(); opened.countDown() }
                override fun onError(d: CameraDevice, e: Int) { sb.appendLine("   camera error $e"); d.close(); opened.countDown() }
            }, h)
            opened.await(3, TimeUnit.SECONDS)
            val d = dev ?: return sb.append("   camera didn't open\n").toString()
            val sessionBuilder = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            val setKeys = StringBuilder()
            if (vendor) {
                for (k in c.availableSessionKeys.orEmpty() + c.availableCaptureRequestKeys) {
                    val n = k.name
                    val v: Any = when {
                        n.contains("packageName", true) || n.contains("caller.package", true) -> "com.oplus.camera"
                        n.contains("is.sdk.camera.package", true) -> 1
                        n.contains("operation.mode", true) -> 0x8001 // ColorOS "SAT" / photo operation mode (guess)
                        else -> null
                    } ?: continue
                    setKeys.append(" ").append(n).append('=').append(setVendor(sessionBuilder, k, v))
                }
                sb.appendLine("   set:${setKeys.ifEmpty { " (no such keys)" }}")
            }
            sessionBuilder.addTarget(reader.surface)
            val sessLatch = CountDownLatch(1)
            var session: CameraCaptureSession? = null
            val cfg2 = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(reader.surface)), exec,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) { session = s; sessLatch.countDown() }
                    override fun onConfigureFailed(s: CameraCaptureSession) { sessLatch.countDown() }
                })
            cfg2.sessionParameters = sessionBuilder.build()
            d.createCaptureSession(cfg2)
            sessLatch.await(3, TimeUnit.SECONDS)
            val s = session ?: return sb.append("   session refused\n").also { d.close() }.toString()
            for (z in ratios.distinct()) {
                val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                b.addTarget(reader.surface)
                if (vendor) for (k in c.availableCaptureRequestKeys) {
                    val n = k.name
                    val v: Any = when {
                        n.contains("packageName", true) || n.contains("caller.package", true) -> "com.oplus.camera"
                        n.contains("is.sdk.camera.package", true) -> 1
                        else -> null
                    } ?: continue
                    setVendor(b, k, v)
                }
                if (Build.VERSION.SDK_INT >= 30) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, z)
                var last: TotalCaptureResult? = null
                val cb = object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) { last = res }
                }
                try { s.setRepeatingRequest(b.build(), cb, h) } catch (t: Throwable) { sb.appendLine("   ${z}×: refused $t"); continue }
                Thread.sleep(1200)
                val r = last
                if (r == null) { sb.appendLine("   ${z}×: no result"); continue }
                val vend = r.keys.filter { !it.name.startsWith("android.") && LENSY.containsMatchIn(it.name) }
                    .joinToString(" ") { "${it.name.substringAfterLast('.')}=${show(runCatching { r.get(it) }.getOrNull())}" }
                val phys = if (Build.VERSION.SDK_INT >= 31) runCatching { r.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) }.getOrNull() else null
                sb.appendLine("   ${z}×: zoom ${if (Build.VERSION.SDK_INT >= 30) r.get(CaptureResult.CONTROL_ZOOM_RATIO) else "?"} · focal ${r.get(CaptureResult.LENS_FOCAL_LENGTH)} mm · crop ${r.get(CaptureResult.SCALER_CROP_REGION)}" +
                    (phys?.let { " · physical $it" } ?: "") + (if (vend.isNotEmpty()) " · $vend" else ""))
            }
            runCatching { s.stopRepeating(); s.close() }
            d.close()
        } catch (t: Throwable) {
            sb.appendLine("   failed: ${t.javaClass.simpleName} ${t.message}")
            dev?.close()
        } finally {
            Thread.sleep(300)
            reader.close()
        }
        return sb.toString()
    }

    /** Sets a vendor key whose value type we don't know: tries String bytes, Int, Int array. */
    @Suppress("UNCHECKED_CAST")
    private fun setVendor(b: CaptureRequest.Builder, k: CaptureRequest.Key<*>, v: Any): String {
        val tries: List<Any> = when (v) {
            is String -> listOf((v + "\u0000").toByteArray(), v)
            is Int -> listOf(v, intArrayOf(v), byteArrayOf(v.toByte()))
            else -> listOf(v)
        }
        for (t in tries) {
            try {
                b.set(k as CaptureRequest.Key<Any>, t)
                return t.javaClass.simpleName
            } catch (_: Throwable) {}
        }
        // Typed copies of the key (the listed key may carry a different type).
        for (t in tries) {
            try {
                val cls = t.javaClass
                val key = CaptureRequest.Key::class.java.getConstructor(String::class.java, Class::class.java).newInstance(k.name, cls) as CaptureRequest.Key<Any>
                b.set(key, t)
                return "new " + cls.simpleName
            } catch (_: Throwable) {}
        }
        return "type?"
    }

    private fun cameraUnitTest(context: Context): String {
        val sb = StringBuilder()
        val latch = CountDownLatch(1)
        val main = Handler(Looper.getMainLooper())
        var client: com.oplus.ocs.camera.CameraUnitClient? = null
        main.post {
            try {
                sb.appendLine("   async auth supported: ${runCatching { com.oplus.ocs.camera.CameraUnitClient.isSupportAsyncAuthenticate(context) }.getOrElse { "($it)" }}")
                val cl = com.oplus.ocs.camera.CameraUnit.getCameraClient(context)
                client = cl
                if (cl == null) { sb.appendLine("   no client (the phone's CameraUnit library refused or is missing)"); latch.countDown(); return@post }
                sb.appendLine("   client version ${runCatching { cl.version }.getOrElse { "($it)" }}")
                cl.addOnConnectionSucceedListener({ sb.appendLine("   AUTHORISED"); latch.countDown() }, main)
                cl.addOnConnectionFailedListener({ r -> sb.appendLine("   not authorised: code ${r.errorCode} ${r.errorMessage}"); latch.countDown() }, main)
            } catch (t: Throwable) {
                sb.appendLine("   failed: ${t.javaClass.simpleName} ${t.message}"); latch.countDown()
            }
        }
        if (!latch.await(6, TimeUnit.SECONDS)) sb.appendLine("   no answer from the authorisation in 6 s")
        val cl = client
        if (cl != null) {
            sb.appendLine("   camera types: ${runCatching { cl.allSupportCameraType?.joinToString() }.getOrElse { "(${it.javaClass.simpleName} ${it.message})" }}")
            sb.appendLine("   modes: ${runCatching { cl.allSupportCameraMode?.entries?.joinToString("; ") { "${it.key}: ${it.value.joinToString()}" } }.getOrElse { "(${it.javaClass.simpleName} ${it.message})" }}")
            for (type in listOf("rear_wide", "rear_tele", "rear_macro", "rear_sat")) {
                val info = runCatching { cl.getCameraDeviceInfo(type, "photo_mode") }
                sb.appendLine("   $type: ${info.fold({ i -> if (i == null) "—" else "focal ${runCatching { i.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString() }.getOrNull()} · picture ${runCatching { i.supportPictureSize?.maxByOrNull { it.width * it.height } }.getOrNull()}" }, { "(${it.javaClass.simpleName} ${it.message})" })}")
            }
        }
        runCatching { com.oplus.ocs.camera.CameraUnitClient.release() }
        return sb.toString()
    }
}
