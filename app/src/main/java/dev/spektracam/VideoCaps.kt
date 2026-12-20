package dev.spektracam

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log

/** What this phone can record: modes from the camera's stream tables, filtered by the hardware encoders. */
class VideoCaps(
    val modes: List<VideoMode>,
    val aeRanges: List<IntRange>,
    val hevc: Boolean,
    /** Highest bitrate the chosen encoders accept (bit/s). */
    val maxBpsHevc: Int,
    val maxBpsAvc: Int,
    /** CONTROL_VIDEO_STABILIZATION_MODE values offered (0 off, 1 on, 2 preview stabilization). */
    val stabModes: IntArray,
    val oisModes: IntArray,
    /** SENSOR_INFO_TIMESTAMP_SOURCE: 1 = realtime (elapsedRealtimeNanos), 0 = unknown. */
    val timestampSource: Int,
    val detail: String,
) {
    val canStabilise get() = stabModes.any { it == 1 || it == 2 }
    /** Preview stabilization (Android 13+) steadies every stream the same way, so the preview shows what is recorded. */
    val stabMode get() = if (2 in stabModes) 2 else if (1 in stabModes) 1 else 0

    companion object {
        private const val TAG = "VideoCaps"
        private val cache = HashMap<String, VideoCaps>()

        fun get(context: Context, front: Boolean): VideoCaps = get(context, front, null)

        /** 1.5.71: per lens ([id] = its camera id; null = the side's first camera). */
        fun get(context: Context, front: Boolean, id: String?): VideoCaps = synchronized(cache) {
            cache.getOrPut(id ?: if (front) "front" else "back") { probe(context, front, id) }
        }

        fun cameraId(manager: CameraManager, front: Boolean): String {
            val want = if (front) CameraMetadata.LENS_FACING_FRONT else CameraMetadata.LENS_FACING_BACK
            return manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want }
                ?: manager.cameraIdList.first()
        }

        /** The hardware encoder for [mime] that takes [w]×[h] at [fps], or null. */
        fun encoderFor(mime: String, w: Int, h: Int, fps: Int): MediaCodecInfo? = encodersFor(mime, w, h, fps).firstOrNull()

        /**
         * Every hardware encoder for [mime] that takes [w]×[h] at [fps], best first. Special-purpose variants are left out:
         * constant-quality ones (".cq", they refuse a bitrate), secure ones and still-image (HEIC) ones.
         * Encoders that offer variable bitrate come first.
         */
        fun encodersFor(mime: String, w: Int, h: Int, fps: Int): List<MediaCodecInfo> =
            hwEncoders(mime).filter { info ->
                val n = info.name.lowercase()
                if (n.endsWith(".cq") || ".cq." in n || "secure" in n || "heic" in n) return@filter false
                val vc = info.getCapabilitiesForType(mime).videoCapabilities ?: return@filter false
                // Frames are encoded landscape (w ≥ h).
                vc.isSizeSupported(w, h) && vc.areSizeAndRateSupported(w, h, fps.toDouble())
            }.sortedByDescending { info ->
                val ec = info.getCapabilitiesForType(mime).encoderCapabilities
                ec?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) == true ||
                    ec?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true
            }

        private fun hwEncoders(mime: String): List<MediaCodecInfo> =
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(mime, true) } &&
                    (Build.VERSION.SDK_INT < 29 || info.isHardwareAccelerated)
            }

        private fun maxBps(mime: String): Int = hwEncoders(mime).maxOfOrNull {
            it.getCapabilitiesForType(mime).videoCapabilities?.bitrateRange?.upper ?: 0
        } ?: 0

        private fun probe(context: Context, front: Boolean, lensId: String?): VideoCaps {
            val sb = StringBuilder()
            try {
                val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                val id = lensId ?: cameraId(manager, front)
                val c = manager.getCameraCharacteristics(id)
                val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
                val streams = map.getOutputSizes(SurfaceTexture::class.java).orEmpty().map {
                    VideoPlan.Stream(it.width, it.height, map.getOutputMinFrameDuration(SurfaceTexture::class.java, it))
                }
                val ae = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty().map { it.lower..it.upper }
                val hs = try {
                    map.highSpeedVideoSizes.orEmpty().map { s ->
                        VideoPlan.HighSpeed(s.width, s.height, map.getHighSpeedVideoFpsRangesFor(s).filter { it.lower == it.upper }.map { it.upper })
                    }
                } catch (e: Exception) { emptyList() }
                val hevcMime = MediaFormat.MIMETYPE_VIDEO_HEVC
                val avcMime = MediaFormat.MIMETYPE_VIDEO_AVC
                val hevc = hwEncoders(hevcMime).isNotEmpty()
                val modes = VideoPlan.modes(streams, ae, hs) { w, h, f ->
                    encoderFor(hevcMime, w, h, f) != null || encoderFor(avcMime, w, h, f) != null
                }
                val stab = c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: intArrayOf()
                val ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf()
                val tsSrc = c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ?: 0

                sb.appendLine("Modes: " + modes.joinToString { it.label + if (it.highSpeed) " (high speed)" else "" }.ifEmpty { "none" })
                sb.appendLine("16:9 streams: " + streams.filter { it.w * 9 == it.h * 16 }.joinToString { "${it.w}×${it.h} ≤${"%.0f".format(1e9 / it.minFrameNs)}fps" })
                sb.appendLine("AE fps ranges: " + ae.joinToString { "${it.first}–${it.last}" })
                sb.appendLine("High speed: " + hs.joinToString { "${it.w}×${it.h} ${it.rates.joinToString("/")}" }.ifEmpty { "none" })
                sb.appendLine("Stabilisation: " + stab.joinToString { when (it) { 0 -> "off"; 1 -> "on"; 2 -> "preview"; else -> "$it" } } +
                    " · OIS: " + ois.joinToString { if (it == 1) "on" else "off" })
                sb.appendLine("Timestamps: " + if (tsSrc == 1) "realtime" else "unknown")
                if (Build.VERSION.SDK_INT >= 33) {
                    val dr = c.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.supportedProfiles?.joinToString { "0x" + it.toString(16) }
                    sb.appendLine("Dynamic range profiles: ${dr ?: "standard only"}")
                }
                for (mime in listOf(hevcMime, avcMime)) for (info in hwEncoders(mime)) {
                    val vc = info.getCapabilitiesForType(mime).videoCapabilities
                    sb.appendLine("${info.name}: up to ${vc?.supportedWidths?.upper}×${vc?.supportedHeights?.upper}, ${(vc?.bitrateRange?.upper ?: 0) / 1_000_000} Mbit/s")
                }
                return VideoCaps(modes, ae, hevc, maxBps(hevcMime), maxBps(avcMime), stab, ois, tsSrc, sb.toString().trim())
            } catch (e: Exception) {
                Log.e(TAG, "probe failed", e)
                return VideoCaps(emptyList(), emptyList(), false, 0, 0, intArrayOf(), intArrayOf(), 0, "Probe failed: ${e.message}")
            }
        }
    }
}
