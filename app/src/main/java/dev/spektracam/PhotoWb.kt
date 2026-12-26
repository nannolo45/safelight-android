package dev.spektracam

import kotlin.math.abs
import kotlin.math.exp

/**
 * 1.4.2: Safelight's own white balance for photos (preview and stills), as [PhotoAe] is for exposure.
 *
 * Until 1.4.1 two loops ran on top of each other: the phone's AWB moved its gains every frame, and [AutoWb] corrected
 * what was left. Panning a lamp-lit room, Tom's recording swung R/G 0.9–3.2 (stock: 1.16–1.29). Now the phone's AWB
 * only gives the starting point: then AWB is off, and the camera gets our gains and our colour matrix (from the
 * sensor's own calibration, [SensorColor.ccm]) on every frame. One loop moves them, slowly, from the preview meter.
 *
 * Gains are camera R, G, B (G = 1). The meter measures the cast left in the camera's picture: amber–blue as
 * [AutoWb.cast] (ln R/B of near-neutral surfaces) and green–magenta ([AutoWb.castGm]). Warm light keeps some warmth
 * ("Natural": [keepWarm]), as the stock camera does; "Neutral" takes it all out.
 */
class PhotoWb(start: FloatArray, settle: Boolean = false) {
    /**
     * 1.5.179 (Tom, Christmas: the first opening after an update showed a strong cyan cast that stayed; reopening
     * cleared it): the loop starts from the phone's AWB gains, which can be far off when the camera starts behind
     * the installer or the lock screen, and then crawled back at [FAST_STEP] per meter.
     * 1.5.180 (Tom: 1.5.179 hunted): 1.5.179 sped up every step of the first meters, and with the meter seeing the
     * new gains a few frames late it overshot back and forth. Now a new loop makes ONE correction: it leaves the
     * gains alone, skips [SETTLE_SKIP] meters, takes the median of the next [SETTLE_READS] casts (all read at the
     * start gains, so no delay can fool it) and, if that is a big cast, takes [SETTLE_SHARE] of it out at once.
     * Then the usual slow loop.
     */
    private var settleLeft = if (settle) SETTLE_SKIP + SETTLE_READS else 0
    private val settleAb = ArrayList<Float>(); private val settleGm = ArrayList<Float>()
    /** Camera gains R, G, B (G = 1). */
    val gains = floatArrayOf(start[0] / start[1], 1f, start[2] / start[1])

    /** Amber–blue cast to keep, from the light's colour temperature (none at 5000 K and above, [KEEP] at 2500 K). */
    var keepWarm = KEEP
    var version = 0
        private set

    /**
     * One meter's measurement: [ab] = ln(R/B) left on near-neutral surfaces, [gm] = ln(G/√(R·B)); NaN = too dark to
     * judge (nothing moves). [cct] = the light's colour temperature from the current gains. Returns true if the gains
     * moved enough to send to the camera.
     */
    fun step(ab: Float, gm: Float, cct: Float): Boolean {
        if (ab.isNaN() || gm.isNaN()) return false
        val keep = if (cct.isNaN()) 0f else keepWarm * ((5000f - cct) / 2500f).coerceIn(0f, 1f)
        val eAb = ab - keep
        val eGm = gm
        var dR = 0f; var dB = 0f
        // 1.5.57: a big cast (a new light) closes up to FAST_STEP per meter, ≈ 3× quicker; small ones stay slow and steady.
        if (settleLeft > 0) {
            settleLeft--
            if (settleLeft < SETTLE_READS) { settleAb += eAb; settleGm += eGm }
            if (settleLeft > 0) return false
            val mAb = settleAb.sorted()[settleAb.size / 2]; val mGm = settleGm.sorted()[settleGm.size / 2]
            if (abs(mAb) > FAST_AT) { val s = (mAb * SETTLE_SHARE).coerceIn(-SETTLE_MAX, SETTLE_MAX); dR -= s / 2f; dB += s / 2f }
            if (abs(mGm) > FAST_AT / 2) { val s = (mGm * SETTLE_SHARE).coerceIn(-SETTLE_MAX / 2, SETTLE_MAX / 2); dR += s; dB += s }
            if (dR == 0f && dB == 0f) return false
        } else {
            val cap = if (abs(eAb) > FAST_AT) FAST_STEP else MAX_STEP
            if (abs(eAb) > DEAD) { val s = (eAb * RATE).coerceIn(-cap, cap); dR -= s / 2f; dB += s / 2f }
            if (abs(eGm) > DEAD) { val s = (eGm * RATE).coerceIn(-MAX_STEP, MAX_STEP); dR += s; dB += s }
        }
        if (dR == 0f && dB == 0f) return false
        gains[0] = (gains[0] * exp(dR)).coerceIn(MIN_GAIN, MAX_GAIN)
        gains[2] = (gains[2] * exp(dB)).coerceIn(MIN_GAIN, MAX_GAIN)
        version++
        return true
    }

    /**
     * 1.5.57: take the gains a photo measured on its RAW frame when they differ noticeably (ln change > [ADOPT]) from
     * the loop's, so the preview follows the photo instead of crawling there. Returns true if the gains moved.
     */
    fun adopt(r: Float, b: Float): Boolean {
        if (!(r > 0f) || !(b > 0f)) return false
        if (abs(kotlin.math.ln(r / gains[0])) < ADOPT && abs(kotlin.math.ln(b / gains[2])) < ADOPT) return false
        gains[0] = r.coerceIn(MIN_GAIN, MAX_GAIN); gains[2] = b.coerceIn(MIN_GAIN, MAX_GAIN)
        version++
        return true
    }

    /** The camera-native neutral these gains balance (for the colour matrix and the colour temperature). */
    fun neutral() = floatArrayOf(1f / gains[0], 1f, 1f / gains[2])

    companion object {
        /** Share of the cast taken out per meter (7.5 a second: ≈ 1.5 s to settle). */
        const val RATE = 0.08f
        const val MAX_STEP = 0.02f
        const val DEAD = 0.03f
        const val FAST_AT = 0.3f
        const val FAST_STEP = 0.06f
        /** 1.5.180: a new loop's one correction: meters skipped, casts read, share taken out, largest move (ln). */
        const val SETTLE_SKIP = 3
        const val SETTLE_READS = 3
        const val SETTLE_SHARE = 0.8f
        const val SETTLE_MAX = 1.2f
        const val MIN_GAIN = 0.4f
        const val MAX_GAIN = 6f
        /** "Natural": ln(R/B) kept under tungsten light (≈ the stock camera's warm render of a lamp-lit room). */
        const val KEEP = 0.3f
        /** [adopt] only past this ln change (smaller gaps the loop closes itself). */
        const val ADOPT = 0.08f

        /** Colour temperature of the light these gains balance (camera-native neutral), K; NaN without calibration. */
        fun cct(cm1: FloatArray?, cm2: FloatArray?, ill1: Int, ill2: Int, neutral: FloatArray): Float {
            if (cm1 == null || cm2 == null) return Float.NaN
            val w = SensorColor.weight(cm1, cm2, ill1, ill2, neutral)
            val t1 = SensorColor.illuminantCct(ill1); val t2 = SensorColor.illuminantCct(ill2)
            return 1f / (w / t1 + (1f - w) / t2)
        }
    }
}
