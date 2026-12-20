package dev.spektracam

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.util.Log

/**
 * 1.5.58 (Tom: selfies still look beauty-filtered after 1.5.56 turned the camera's noise reduction and sharpening down).
 * Camera info on his OPPO lists two vendor session keys, com.oplus.fwkBeauty ("framework beauty", which ColorOS applies
 * to other apps' cameras) and com.oplus.makeup.state, on both cameras. Their type isn't documented, so each is set to 0
 * (off) in the first type the camera accepts, on the session parameters and on every request.
 */
object OplusBeauty {
    val NAMES = listOf("com.oplus.fwkBeauty", "com.oplus.makeup.state")
    private const val TAG = "OplusBeauty"

    /** What was set, for Camera info ("fwkBeauty=0 (Int)"), or why not. */
    @Volatile var status = "not tried"

    fun keys(c: CameraCharacteristics?): List<CaptureRequest.Key<*>> {
        if (c == null) return emptyList()
        val all = runCatching { c.availableSessionKeys }.getOrNull().orEmpty() + runCatching { c.availableCaptureRequestKeys }.getOrNull().orEmpty()
        return all.filter { it.name in NAMES }.distinctBy { it.name }
    }

    private val ZEROS: List<Pair<String, Any>> = listOf("Int" to 0, "Byte" to 0.toByte(), "int[]" to intArrayOf(0), "byte[]" to byteArrayOf(0),
        "Long" to 0L, "Boolean" to false, "Float" to 0f)

    /** Sets every beauty key the camera offers to off; returns a short report. */
    fun applyOff(b: CaptureRequest.Builder, keys: List<CaptureRequest.Key<*>>): String {
        if (keys.isEmpty()) return "none offered"
        return keys.joinToString { k ->
            @Suppress("UNCHECKED_CAST") val key = k as CaptureRequest.Key<Any>
            val short = k.name.substringAfterLast('.')
            val ok = ZEROS.firstOrNull { (_, v) -> runCatching { b.set(key, v) }.isSuccess }
            if (ok == null) { Log.w(TAG, "${k.name}: no type accepted"); "$short refused" } else "$short=0 (${ok.first})"
        }
    }
}
