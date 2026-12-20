package dev.spektracam

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

/**
 * 1.3.5: Safelight's own auto exposure for photos (preview and stills).
 *
 * Diagnostics on 8 Dec (dark desk, 1.3.4): the phone's AE settled on ISO ~650 at 1/33 s because the stock camera brightens
 * shadows after capture, which the neutral pipeline turns off. 82 % of the 8-bit preview frame was at level 0, and the
 * film exposure then had to brighten it 64× (6 stops): hard black patches and contour bands. Brightening belongs in
 * front of the 8-bit rounding, so the sensor now gets the exposure the film exposure asks for and the film gain
 * stays near 1×. The phone's AE is only used to find a starting point, with flash (it plans the flash), and in video.
 *
 * Pure logic: [CameraController] feeds it the film gain the renderer metered and the frame's exposure × ISO.
 */
class PhotoAe(val minExpNs: Long, val maxExpNs: Long, val isoMin: Int, val isoMax: Int) {
    /** Exposure time (ns) × ISO currently asked for; 0 until [start]. */
    var product = 0.0; private set
    val running get() = product > 0.0

    fun start(expNs: Long, iso: Int) { product = expNs.toDouble() * iso; clampProduct() }
    fun stop() { product = 0.0 }

    private val minP get() = minExpNs.toDouble() * isoMin
    /**
     * 1.5.49 (Tom: like mirrorless cameras): the slowest shutter auto exposure uses before it raises the ISO
     * (0 = Auto, the program below). Past the top ISO the shutter still slows, down to this or 1/30 s.
     */
    @Volatile var minShutterNs = 0L
    private val slowestEff get() = maxOf(SLOWEST_NS, minShutterNs)
    private val maxP get() = minOf(maxExpNs, slowestEff).toDouble() * isoMax
    private fun clampProduct() { product = product.coerceIn(minP, maxP) }

    /**
     * Shutter and ISO for [product], like a program line. From dark to bright: the shutter slows only past the top ISO
     * (down to 1/30 s, or the minimum if slower); ISO falls at the base shutter (1/60 s on Auto, else the minimum) down to
     * [KNEE_ISO]; then 1.5.62 (Tom: the shutter "sticks" at the minimum when more light comes in) a diagonal where each
     * stop of extra light buys half a stop of shutter speed and half a stop of ISO, until base ISO; then shutter only.
     * Before 1.5.62 ISO went all the way to base at the base shutter (6 stops at ISO 6400), so a 1/60 minimum read
     * "1/60" from a dim room to a window-lit one. Auto keeps its slow part: 1/60 → 1/30 s at ISO 800, then ISO.
     */
    fun split(): Pair<Long, Int> {
        val p = product
        if (minShutterNs > 0L) {
            val s = minShutterNs.coerceIn(minExpNs, maxExpNs)
            val last = maxOf(s, minOf(slowestEff, maxExpNs))
            val knee = KNEE_ISO.coerceIn(isoMin, isoMax)
            return when {
                p <= s.toDouble() * knee -> bright(p, s, knee)
                p <= s.toDouble() * isoMax -> s to (p / s).toInt().coerceIn(isoMin, isoMax)
                else -> (p / isoMax).toLong().coerceIn(s, last) to isoMax
            }
        }
        val fast = maxOf(minExpNs, minOf(FAST_NS, maxExpNs))
        val slow = maxOf(fast, minOf(SLOW_NS, maxExpNs))
        val slowest = maxOf(slow, minOf(SLOWEST_NS, maxExpNs))
        val midIso = MID_ISO.coerceIn(isoMin, isoMax)
        return when {
            p <= fast.toDouble() * midIso -> bright(p, fast, midIso)
            p <= slow.toDouble() * midIso -> (p / midIso).toLong().coerceIn(fast, slow) to midIso
            p <= slow.toDouble() * isoMax -> slow to (p / slow).toInt().coerceIn(midIso, isoMax)
            else -> (p / isoMax).toLong().coerceIn(slow, slowest) to isoMax
        }
    }

    /**
     * 1.5.62: the bright side, for [p] ≤ [base] × [knee]. Between [knee] and base ISO the shutter and the ISO share the
     * light (half a stop each per stop), so the shutter leaves [base] as soon as the scene brightens past the knee;
     * below base ISO the shutter alone shortens.
     */
    private fun bright(p: Double, base: Long, knee: Int): Pair<Long, Int> {
        val ratio = knee.toDouble() / isoMin                       // ISO stops of the diagonal, as a ratio (≥ 1)
        val diagEnd = maxOf(minExpNs.toDouble(), base / ratio)     // shutter where the diagonal meets base ISO
        val pLow = diagEnd * isoMin
        val pKnee = base.toDouble() * knee
        if (p <= pLow || pKnee <= pLow) return (p / isoMin).toLong().coerceIn(minExpNs, base) to isoMin
        val t = ln(p / pLow) / ln(pKnee / pLow)                    // 0 at base ISO … 1 at the knee
        val exp = diagEnd * (base / diagEnd).pow(t)
        return exp.toLong().coerceIn(minExpNs, base) to (p / exp).toInt().coerceIn(isoMin, knee)
    }

    /** 1.5.3: share of the error corrected per step; halved when the error changes sign (see [step]). */
    var frac = FRAC; private set
    private var lastSign = 0
    private var waits = 0

    /**
     * One correction: the renderer metered film gain [gain] on a frame taken at [frameProduct] (exposure × ISO). The
     * exposure that needs no film gain is [frameProduct] × [gain]. Small errors are left alone, larger ones corrected by
     * [frac] (60 % at most). Returns true when shutter or ISO changed.
     *
     * 1.5.3, the root cause of the pulsing (Tom's recording, 9 Dec: the viewfinder swung ~0.6 stop about twice a second
     * at a still lamp-lit scene). A sample near the camera's clip counts up to [AutoExposure.CLIP_OVER] × its level, so
     * there the metered brightness moves ~4½ stops per stop of sensor exposure instead of 1. Correcting 60 % of that
     * error overshoots (0.6 × 4.5 ≈ 2.7 > 2: every step lands further away on the other side), and the meter also ran
     * every 4 frames on frames still taken at the old exposure. Smoothing the clip ramp in 1.5.1 didn't change the
     * slope enough. Now: (1) no correction until the metered frame shows the exposure last asked for (at most
     * [MAX_WAIT] meters), and (2) when the error changes sign the share is halved (bisection), so any steepness
     * settles; it grows back while the error keeps its sign.
     */
    fun step(gain: Float, frameProduct: Double): Boolean {
        if (!running || gain <= 0f || frameProduct <= 0.0) return false
        val (e0, i0) = split()
        val asked = e0.toDouble() * i0
        if (abs(ln(frameProduct / asked) / ln(2.0)) > SETTLE_STOPS && waits < MAX_WAIT) { waits++; return false }
        waits = 0
        val want = (frameProduct * gain).coerceIn(minP, maxP)
        val stops = (ln(want / product) / ln(2.0)).coerceIn(-3.0, 3.0)
        if (abs(stops) < DEAD_STOPS) { lastSign = 0; return false }
        val sign = if (stops > 0) 1 else -1
        frac = if (lastSign != 0 && sign != lastSign) maxOf(frac * 0.5, MIN_FRAC) else minOf(frac * 1.5, FRAC)
        lastSign = sign
        val before = split()
        product *= 2.0.pow(stops * frac)
        clampProduct()
        return split() != before
    }

    companion object {
        const val FAST_NS = 16_666_667L   // 1/60 s
        /**
         * 1.3.16: the program stops at 1/30 s (was 1/25, then 1/15 s at full ISO). The preview frame lasts as long as the
         * shutter, so in the dark it ran at 15 fps with 60 ms of hand shake smeared into every frame: the "ghosting" Tom
         * saw after the frame blending was already off. The film exposure makes up the rest (and dim scenes stay dim).
         */
        const val SLOW_NS = 33_333_333L   // 1/30 s
        const val SLOWEST_NS = 33_333_333L   // 1/30 s
        const val MID_ISO = 800
        /** 1.5.62: with a minimum shutter, the ISO where the shutter starts to get faster again as light rises. */
        const val KNEE_ISO = 800
        /** 1.5.1: was 0.1. Tom's recording (9 Dec): ISO hunted 444–527 at a still scene; the film gain (scene-referred, gliding) covers what the sensor leaves. */
        const val DEAD_STOPS = 0.2
        const val FRAC = 0.6
        const val MIN_FRAC = 0.08
        /** The metered frame counts as taken at the asked exposure within this (the HAL rounds ISO and shutter). */
        const val SETTLE_STOPS = 0.08
        /** Meters to wait for that frame before correcting anyway (a HAL that clamps never shows it). */
        const val MAX_WAIT = 4
    }
}
