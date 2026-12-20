package dev.spektracam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 1.5.24: what this phone offers for a "video negative" (Tom: record log / the widest format, develop the look after).
 * Three routes, in order of quality:
 *  1. vendor log or 10-bit HLG straight from the camera (DYNAMIC_RANGE_TEN_BIT, vendor request keys);
 *  2. RAW video: a repeating RAW_SENSOR stream, binned on the GPU and written as 10-bit log HEVC (needs RAW at 24–30 fps,
 *     a Main10 encoder that takes a surface and a 10-bit EGL config);
 *  3. a clean 8-bit stream (no look, no phone NR/sharpening, exposed for the highlights).
 * [staticReport] reads the tables; [liveTest] opens the back camera and measures what the RAW stream really delivers.
 */
object VideoNegProbe {

    private val LOGISH = Regex("(?i)log|hdr|hlg|gamma|10.?bit|tone|curve|dynamic|video|cine|profile|pq")

    fun staticReport(context: Context): String {
        val sb = StringBuilder()
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = VideoCaps.cameraId(cm, false)
        val c = cm.getCameraCharacteristics(id)
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList().orEmpty()
        sb.appendLine("Camera $id (back)")
        sb.appendLine("  10-bit output (HLG/HDR10): ${if (18 in caps) "YES" else "no"}")
        if (Build.VERSION.SDK_INT >= 33)
            sb.appendLine("  dynamic range profiles: ${c.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.supportedProfiles?.joinToString { "0x" + it.toString(16) } ?: "standard only"}")
        sb.appendLine("  tone map modes: ${c.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)?.joinToString() ?: "—"} · curve points ${c.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0}")

        // Vendor keys an app can read / set: a vendor log or HDR video switch would show here.
        val vChars = c.keys.map { it.name }.filterNot { it.startsWith("android.") }
        val vReq = c.availableCaptureRequestKeys.map { it.name }.filterNot { it.startsWith("android.") }
        val vSess = c.availableSessionKeys.orEmpty().map { it.name }.filterNot { it.startsWith("android.") }
        sb.appendLine("  vendor keys: ${vChars.size} readable, ${vReq.size} settable per request, ${vSess.size} per session")
        val hits = (vChars.map { "r $it" } + vReq.map { "w $it" } + vSess.map { "s $it" }).filter { LOGISH.containsMatchIn(it) }
        sb.appendLine("  vendor keys about log/HDR/tone/video: ${if (hits.isEmpty()) "none" else ""}")
        hits.forEach { sb.appendLine("    $it") }
        if (vReq.isNotEmpty()) sb.appendLine("  all settable vendor keys: ${vReq.joinToString(" ")}")

        // RAW as a video stream.
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        sb.appendLine("  RAW sizes: " + (map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.joinToString { s ->
            "${s.width}×${s.height} ≤${fps(map.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, s))}fps stall ${map.getOutputStallDuration(ImageFormat.RAW_SENSOR, s) / 1_000_000}ms"
        } ?: "none"))
        for (f in listOf(ImageFormat.RAW10, ImageFormat.RAW12, ImageFormat.RAW_PRIVATE, ImageFormat.YCBCR_P010)) {
            val s = runCatching { map?.getOutputSizes(f) }.getOrNull()
            if (!s.isNullOrEmpty()) sb.appendLine("  ${fmtName(f)} sizes: " + s.joinToString { "${it.width}×${it.height} ≤${fps(map!!.getOutputMinFrameDuration(f, it))}fps" })
        }
        if (Build.VERSION.SDK_INT >= 29) for ((uc, name) in listOf(2 to "RECORD", 5 to "RAW")) {
            val r = runCatching { c.getRecommendedStreamConfigurationMap(uc) }.getOrNull()
            sb.appendLine("  recommended for $name: ${r?.outputFormats?.joinToString { fmtName(it) } ?: "—"}")
        }

        // Encoder side of RAW video: HEVC Main10 from a surface, and a 10-bit EGL config to draw into it.
        val hevc = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { i ->
            i.isEncoder && i.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) }
        }
        for (i in hevc) {
            val cc = i.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
            sb.appendLine("  ${i.name}: profiles ${cc.profileLevels.map { it.profile }.distinct().joinToString { hevcProfile(it) }} · colour formats ${cc.colorFormats.joinToString()}")
        }
        sb.appendLine("  10-bit EGL config (RGBA 1010102, recordable): ${if (eglConfig1010102() != null) "yes" else "no"}")
        sb.appendLine("  Main10 encoder from a surface: ${main10Check()}")
        return sb.toString().trimEnd()
    }

    private fun fps(ns: Long) = if (ns <= 0) "?" else "%.0f".format(1e9 / ns)

    private fun fmtName(f: Int) = when (f) {
        ImageFormat.RAW_SENSOR -> "RAW16"; ImageFormat.RAW10 -> "RAW10"; ImageFormat.RAW12 -> "RAW12"
        ImageFormat.RAW_PRIVATE -> "RAW_PRIVATE"; ImageFormat.YCBCR_P010 -> "P010"; ImageFormat.YUV_420_888 -> "YUV"
        ImageFormat.PRIVATE -> "PRIVATE"; ImageFormat.JPEG -> "JPEG"; ImageFormat.HEIC -> "HEIC"; ImageFormat.DEPTH16 -> "DEPTH16"
        else -> "0x" + f.toString(16)
    }

    private fun hevcProfile(p: Int) = when (p) {
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain -> "Main"
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 -> "Main10"
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 -> "Main10-HDR10"
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus -> "Main10-HDR10+"
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMainStill -> "Still"
        else -> "#$p"
    }

    private fun eglConfig1010102(): EGLConfig? {
        val d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        if (!EGL14.eglInitialize(d, v, 0, v, 1)) return null
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 10, EGL14.EGL_GREEN_SIZE, 10, EGL14.EGL_BLUE_SIZE, 10, EGL14.EGL_ALPHA_SIZE, 2,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, 0x3142 /* EGL_RECORDABLE_ANDROID */, 1, EGL14.EGL_NONE,
        )
        val cfg = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        val ok = EGL14.eglChooseConfig(d, attrs, 0, cfg, 0, 1, n, 0) && n[0] > 0
        if (!ok) return null
        val r = IntArray(1)
        EGL14.eglGetConfigAttrib(d, cfg[0], EGL14.EGL_RED_SIZE, r, 0)
        return if (r[0] == 10) cfg[0] else null
    }

    /** Configure an HEVC Main10 encoder with surface input at 1920×1440 and draw one 10-bit EGL surface on it. */
    private fun main10Check(): String {
        val mime = MediaFormat.MIMETYPE_VIDEO_HEVC
        val info = VideoCaps.encodersFor(mime, 1920, 1440, 30).firstOrNull() ?: return "no HEVC encoder for 1920×1440"
        var codec: MediaCodec? = null
        return try {
            codec = MediaCodec.createByCodecName(info.name)
            val f = MediaFormat.createVideoFormat(mime, 1920, 1440).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                setInteger(MediaFormat.KEY_BIT_RATE, 60_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val got = codec.outputFormat.let { if (it.containsKey(MediaFormat.KEY_PROFILE)) hevcProfile(it.getInteger(MediaFormat.KEY_PROFILE)) else "profile not reported" }
            val surface = codec.createInputSurface()
            val d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val cfg = eglConfig1010102()
            val egl = if (cfg == null) "no 10-bit EGL config" else {
                val s = EGL14.eglCreateWindowSurface(d, cfg, surface, intArrayOf(EGL14.EGL_NONE), 0)
                if (s == null || s == EGL14.EGL_NO_SURFACE) "10-bit EGL surface refused (0x${Integer.toHexString(EGL14.eglGetError())})"
                else { EGL14.eglDestroySurface(d, s); "10-bit EGL surface OK" }
            }
            surface.release()
            "configured ($got) · $egl"
        } catch (t: Throwable) {
            "refused: ${t.javaClass.simpleName} ${t.message ?: ""}".trim()
        } finally {
            runCatching { codec?.release() }
        }
    }

    /**
     * Opens the back camera with a small PRIVATE preview stream plus the full RAW stream, as a repeating request, for two
     * phases (auto exposure at 30 fps; manual 1/100 s ISO 400 at 30 fps), and reports RAW frames per second, gaps and
     * how long copying one RAW frame takes. Runs on its own thread; [done] gets the text.
     */
    @SuppressLint("MissingPermission")
    fun liveTest(context: Context, done: (String) -> Unit) {
        val th = HandlerThread("rawprobe").apply { start() }
        val h = Handler(th.looper)
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = VideoCaps.cameraId(cm, false)
        val c = cm.getCameraCharacteristics(id)
        val map: StreamConfigurationMap = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val rawSize = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }
        val out = StringBuilder("RAW VIDEO TEST (${SimpleStamp.now()})\n")
        if (rawSize == null) { done("RAW VIDEO TEST: the back camera offers no RAW stream"); th.quitSafely(); return }
        val prevSize = map.getOutputSizes(ImageFormat.PRIVATE)?.filter { it.width <= 1920 && it.width * 3 == it.height * 4 }
            ?.maxByOrNull { it.width } ?: android.util.Size(1440, 1080)

        val rawReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 6)
        val prevReader = ImageReader.newInstance(prevSize.width, prevSize.height, ImageFormat.PRIVATE, 6)
        val copyBuf = ByteBuffer.allocateDirect(rawSize.width * rawSize.height * 2 + 4096)
        val rawTs = ArrayList<Long>(); val prevTs = ArrayList<Long>(); val copyMs = ArrayList<Double>(); val resFrameNs = ArrayList<Long>()
        val countingFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        rawReader.setOnImageAvailableListener({ r ->
            val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
            if (countingFlag.get()) {
                val t0 = SystemClock.elapsedRealtimeNanos()
                copyBuf.clear(); val src = img.planes[0].buffer
                if (src.remaining() <= copyBuf.capacity()) copyBuf.put(src)
                synchronized(rawTs) { rawTs += img.timestamp; copyMs += (SystemClock.elapsedRealtimeNanos() - t0) / 1e6 }
            }
            img.close()
        }, h)
        prevReader.setOnImageAvailableListener({ r ->
            val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
            if (countingFlag.get()) synchronized(prevTs) { prevTs += img.timestamp }
            img.close()
        }, h)

        val finished = CountDownLatch(1)
        fun finish(msg: String? = null) {
            msg?.let { out.appendLine(it) }
            finished.countDown()
        }

        var device: CameraDevice? = null
        Thread {
            try {
                cm.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(d: CameraDevice) {
                        device = d
                        @Suppress("DEPRECATION")
                        d.createCaptureSession(listOf(prevReader.surface, rawReader.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                Thread { runPhases(s, d, h) }.start()
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) = finish("session with preview + RAW refused by the camera")
                        }, h)
                    }
                    override fun onDisconnected(d: CameraDevice) { d.close(); finish("camera disconnected") }
                    override fun onError(d: CameraDevice, e: Int) { d.close(); finish("camera error $e (is another app using it?)") }

                    fun runPhases(s: CameraCaptureSession, d: CameraDevice, h: Handler) {
                        try {
                            val cb = object : CameraCaptureSession.CaptureCallback() {
                                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                                    if (countingFlag.get()) res.get(CaptureResult.SENSOR_FRAME_DURATION)?.let { synchronized(resFrameNs) { resFrameNs += it } }
                                }
                            }
                            for (phase in 0..1) {
                                val b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                                b.addTarget(prevReader.surface); b.addTarget(rawReader.surface)
                                if (phase == 0) {
                                    b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, 30))
                                } else {
                                    b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                                    b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, 10_000_000L)
                                    b.set(CaptureRequest.SENSOR_SENSITIVITY, 400)
                                    b.set(CaptureRequest.SENSOR_FRAME_DURATION, 33_333_333L)
                                }
                                s.setRepeatingRequest(b.build(), cb, h)
                                Thread.sleep(1200)            // settle
                                synchronized(rawTs) { rawTs.clear(); copyMs.clear() }
                                synchronized(prevTs) { prevTs.clear() }
                                synchronized(resFrameNs) { resFrameNs.clear() }
                                countingFlag.set(true)
                                Thread.sleep(3000)
                                countingFlag.set(false)
                                s.stopRepeating()
                                Thread.sleep(300)
                                out.appendLine(summary(if (phase == 0) "auto exposure, 30 fps asked" else "1/100 s ISO 400, 30 fps asked", rawSize, prevSize))
                            }
                        } catch (t: Throwable) {
                            out.appendLine("test failed: ${t.javaClass.simpleName} ${t.message ?: ""}")
                        }
                        finish()
                    }

                    fun summary(name: String, raw: android.util.Size, prev: android.util.Size): String {
                        val r = synchronized(rawTs) { rawTs.toList() to copyMs.toList() }
                        val p = synchronized(prevTs) { prevTs.toList() }
                        val fd = synchronized(resFrameNs) { resFrameNs.toList() }
                        fun rate(ts: List<Long>) = if (ts.size < 2) 0.0 else (ts.size - 1) * 1e9 / (ts.last() - ts.first())
                        fun maxGap(ts: List<Long>) = ts.zipWithNext { a, b -> b - a }.maxOrNull()?.div(1_000_000) ?: 0
                        val copy = r.second.sorted()
                        return "  $name: RAW ${raw.width}×${raw.height} %.1f fps (longest gap %d ms) · preview ${prev.width}×${prev.height} %.1f fps · camera frame time %s ms · copy one RAW frame median %.1f ms, worst %.1f ms".format(
                            java.util.Locale.US, rate(r.first), maxGap(r.first), rate(p),
                            fd.takeIf { it.isNotEmpty() }?.let { "%.1f".format(java.util.Locale.US, it.sorted()[it.size / 2] / 1e6) } ?: "?",
                            copy.getOrElse(copy.size / 2) { 0.0 }, copy.lastOrNull() ?: 0.0,
                        )
                    }
                }, h)
            } catch (t: Throwable) {
                finish("could not open the camera: ${t.message}")
            }
            if (!finished.await(20, TimeUnit.SECONDS)) out.appendLine("timed out")
            runCatching { device?.close() }
            Thread.sleep(300)
            runCatching { rawReader.close(); prevReader.close() }
            th.quitSafely()
            done(out.toString().trimEnd())
        }.start()
    }

    private object SimpleStamp {
        fun now(): String = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.US).format(java.util.Date())
    }
}
