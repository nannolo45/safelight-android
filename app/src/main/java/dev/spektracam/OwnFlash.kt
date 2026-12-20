package dev.spektracam

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 1.5.27 (Tom: with the flash the ISO stayed very high, the shot came late after the press, slow shutter + flash didn't
 * work): Safelight plans the flash photo itself, like the rest of the exposure. The photo is a single request with our
 * own shutter and ISO and FLASH_MODE_SINGLE, so the flash fires with that very frame (no metering sequence between the
 * press and the picture), and the ISO counts the flash's light.
 *
 * Light is measured as "rate" = 1 / (exposure × ISO the meter wants): the brighter the scene, the higher. The metering
 * pre-flash (a tap) lights the torch for a few frames at a fixed exposure: the rate it adds is the torch's light on this
 * scene; the flash is [K] times the torch. Without a pre-flash the flash is assumed [guessStops] brighter than the room.
 */
object OwnFlash {
    /** Auto fires below this scene EV (about a lamp-lit room or darker), as for the screen flash. */
    const val AUTO_EV = 6f
    /** The flash LED against the torch (a guess: phone LEDs run ~3–5× the torch's current for a flash). */
    const val K = 4.0
    /**
     * The flash lights at most this long of an exposure. 1.5.31: Tom's slow-shutter flowers (1.5.28 counted 100 ms) came
     * out blown: the phone's LED stays lit far longer, so the whole exposure counts (the room still leaves its trail).
     */
    const val WINDOW_NS = 10_000_000_000L
    /** Auto shutter with the flash: short enough to hold a hand-held shot, the flash does the lighting. */
    const val SHUTTER_NS = 16_666_667L
    /** Slowest auto shutter with the flash (as the preview's own AE, see lowlight-root-cause). */
    const val SLOWEST_NS = 33_333_333L
    /** Kept under the measured exposure: a clipped face can't come back, a dark one can (RAW, development). */
    const val SAFETY_STOPS = 0.7
    /** A pre-flash reading is used for this long (as 1.5.14's lock). */
    const val MEASURE_MS = 15_000L

    /** Light the torch added, from the meter's wanted product without and with it. */
    fun torchRate(pAmb: Double, pTorch: Double): Double = if (pAmb <= 0 || pTorch <= 0) 0.0 else max(0.0, 1.0 / pTorch - 1.0 / pAmb)

    /** No pre-flash: the flash is assumed this many stops brighter than the room (darker room → the flash dominates). */
    fun guessStops(sceneEv: Float): Double = if (sceneEv.isNaN()) 2.0 else (1.0 + 0.6 * (AUTO_EV - sceneEv)).coerceIn(1.0, 4.0)

    /** The flash's light rate when it covers the whole exposure. */
    fun flashRate(pAmb: Double, torchRate: Double?, sceneEv: Float): Double =
        if (torchRate != null && torchRate > 0) K * torchRate else (2.0.pow(guessStops(sceneEv)) - 1.0) / pAmb

    /** Exposure × ISO wanted at shutter [t] (ns): the room for the whole exposure, the flash for its window. */
    fun product(pAmb: Double, flash: Double, t: Long): Double {
        val share = if (t <= 0) 1.0 else min(t, WINDOW_NS).toDouble() / t
        return 1.0 / (1.0 / pAmb + flash * share) * 2.0.pow(-SAFETY_STOPS)
    }

    /**
     * Shutter and ISO for the flash photo. A manual shutter (slow shutter + flash) or ISO is kept; the other value follows.
     * [pAmb] = the room's wanted exposure × ISO (placed on middle grey).
     */
    fun plan(pAmb: Double, flash: Double, manualExp: Long?, manualIso: Int?, expMin: Long, expMax: Long, isoMin: Int, isoMax: Int): Pair<Long, Int> {
        fun isoAt(t: Long) = (product(pAmb, flash, t) / t).toInt().coerceIn(isoMin, isoMax)
        if (manualExp != null) {
            var t = manualExp.coerceIn(expMin, expMax)
            if (manualIso == null) {
                // 1.5.32 (Tom's flowers: 1/4 s, the LED lit throughout, blown even at the lowest ISO): when the lowest
                // ISO is still more than half a stop too bright, the shutter is shortened to fit rather than clip.
                val p = product(pAmb, flash, t)
                if (p / t < isoMin / 1.41) t = (p / isoMin).toLong().coerceIn(expMin, t)
            }
            return t to (manualIso ?: isoAt(t)).coerceIn(isoMin, isoMax)
        }
        if (manualIso != null) {
            val iso = manualIso.coerceIn(isoMin, isoMax)
            var t = (product(pAmb, flash, SHUTTER_NS) / iso).toLong()
            repeat(3) { t = (product(pAmb, flash, t.coerceAtLeast(1L)) / iso).toLong() }
            return t.coerceIn(expMin, expMax) to iso
        }
        val p = product(pAmb, flash, SHUTTER_NS)
        var t = SHUTTER_NS.coerceIn(expMin, expMax)
        var iso = p / t
        if (iso < isoMin) { t = (p / isoMin).toLong().coerceIn(expMin, expMax); iso = isoMin.toDouble() }
        else if (iso > isoMax) { t = (p / isoMax).toLong().coerceIn(expMin, min(SLOWEST_NS, expMax)); iso = isoMax.toDouble() }
        return t to iso.toInt().coerceIn(isoMin, isoMax)
    }
}
