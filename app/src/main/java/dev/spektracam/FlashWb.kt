package dev.spektracam

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max

/**
 * 1.5.65 (Tom, 13 Dec: flash photos still had the wrong white balance; "pre-flash, decide the white balance, then flash
 * straight away if it hasn't changed"). Until 1.5.64 the pre-flash measured only how bright the torch made the scene;
 * the flash photo's colour was a mix of a *calculated* daylight (the sensor calibration's D65) and the room's gains, so
 * the LED's real colour was never looked at, and a shot taken straight away (cached tap reading) or with full manual
 * exposure had no measurement at all.
 *
 * Now the pre-flash also reads the white balance meter on the torch-lit frames. Knowing how much of that light was the
 * torch's (from the exposure reading), the LED's own colour follows; it is learned across shots (it is the phone's LED,
 * it doesn't change), and every flash photo mixes the LED's colour with the room's by the flash's share. A reading stays
 * valid while the scene does: same brightness (within [SCENE_STOPS]) and the room's white balance not drifting (within
 * [WB_DRIFT]), for at most [MAX_AGE_MS]. Then the flash fires at once; otherwise the shutter pre-flashes first.
 *
 * 1.5.66: RAW flash photos no longer re-measure their white on the frame (a scene of warm wood read as the light and
 * turned the picture blue) and no longer teach the LED's colour: only the pre-flash does.
 *
 * Neutrals are camera-native (R, 1, B): the camera RGB a white surface gives under that light.
 */
object FlashWb {
    /** Below this share of torch light in the pre-flash frames the LED's colour can't be told from the room's. */
    const val MIN_SHARE = 0.45
    /** The LED's measured neutral is kept within this (ln, per channel) of the calibration's daylight. */
    const val MAX_DEV = 0.35
    /** 1.5.67: the LED's amber–blue offset from daylight is kept within this (ln R/B: ≈ 4300–7500 K). */
    const val MAX_AB = 0.3
    /** Weight of a new measurement in the learned LED colour, once a few are in (first ones count more). */
    const val LEARN_MIN = 0.25
    /** A pre-flash reading is reused for at most this long... */
    const val MAX_AGE_MS = 120_000L
    /** ...while the room's brightness stays within this many stops... */
    const val SCENE_STOPS = 0.5
    /** ...and its white balance gains within this (ln). */
    const val WB_DRIFT = 0.1

    /**
     * The light's neutral from the gains in use and the cast the meter still sees through them ([ab] = ln R/B left on
     * near-neutral surfaces, [gm] = ln G/√(R·B), see [PhotoWb.step]).
     */
    fun lightNeutral(gainsNeutral: FloatArray, ab: Float, gm: Float): FloatArray {
        if (ab.isNaN() || gm.isNaN()) return gainsNeutral.copyOf()
        return floatArrayOf(gainsNeutral[0] * exp(ab / 2f - gm), 1f, gainsNeutral[2] * exp(-ab / 2f - gm))
    }

    /** Geometric mix: [share] of [a], the rest [b]. */
    fun mix(a: FloatArray, b: FloatArray, share: Float): FloatArray {
        val s = share.coerceIn(0f, 1f)
        return FloatArray(3) { if (it == 1) 1f else exp(s * ln(a[it]) + (1 - s) * ln(b[it])) }
    }

    /**
     * The LED's neutral from a frame lit by it and the room together ([mixed], with [share] of the light the LED's) and
     * the room's own [room] neutral. Null when the LED's share is too small to tell.
     */
    fun ledFromMix(mixed: FloatArray, room: FloatArray, share: Double): FloatArray? {
        if (share < MIN_SHARE || share > 1.0) return null
        val s = share.toFloat()
        val n = FloatArray(3) { if (it == 1) 1f else exp((ln(mixed[it]) - (1 - s) * ln(room[it])) / s) }
        return if (n.all { it.isFinite() && it > 0f }) n else null
    }

    /**
     * 1.5.67 (Tom's 1.5.66 flash photos: white tiles and bowls mint green, shadows teal, ≈ +0.2 ln G): the pre-flash's
     * green–magenta reading, divided by the torch's share of the light, is too noisy to trust, and a phone LED sits
     * close to the daylight line anyway. Only the amber–blue part of a measurement away from [ref] (the calibration's
     * daylight) is kept, within [maxAb] (ln R/B); green–magenta stays the daylight's.
     */
    fun onDaylightLine(n: FloatArray, ref: FloatArray, maxAb: Double = MAX_AB): FloatArray {
        val ab = (ln(n[0] / ref[0]) - ln(n[2] / ref[2])).toDouble().coerceIn(-maxAb, maxAb).toFloat()
        return floatArrayOf(ref[0] * exp(ab / 2f), 1f, ref[2] * exp(-ab / 2f))
    }

    /**
     * 1.5.172 (Tom's DNG SPK_20261224_012107, a white duvet lit by the flash in a dark room, 1.5.170): the white sat at
     * camera R/G 0.54, B/G 0.47 against D65's 0.514 / 0.748: this phone's LED is ≈0.5 ln R/B warmer than daylight
     * (≈4200 K) and ≈0.2 ln greener. The learned colour had stopped at 1.5.67's +0.3 limit and kept daylight's
     * green–magenta, so the photo came out yellow-green. The LED's colour may now sit [AB_MIN]…[AB_MAX] (ln R/B) and
     * ±[GM_MAX] (ln G/√(R·B), + = greener) from the calibration's daylight [ref].
     */
    const val AB_MIN = -0.3
    const val AB_MAX = 0.8
    const val GM_MAX = 0.35
    /** Amber–blue and green–magenta offsets of [n] from [ref] (ln). */
    fun offsets(n: FloatArray, ref: FloatArray): Pair<Double, Double> {
        val ab = ln(n[0] / ref[0].toDouble()) - ln(n[2] / ref[2].toDouble())
        val gm = -0.5 * (ln(n[0] / ref[0].toDouble()) + ln(n[2] / ref[2].toDouble()))
        return ab to gm
    }
    /** The neutral [ab] / [gm] away from [ref]. */
    fun fromOffsets(ref: FloatArray, ab: Double, gm: Double): FloatArray =
        floatArrayOf((ref[0] * exp(ab / 2 - gm)).toFloat(), 1f, (ref[2] * exp(-ab / 2 - gm)).toFloat())
    /** [n] kept within the LED's allowed range around [ref]. */
    fun bound(n: FloatArray, ref: FloatArray, abMin: Double = AB_MIN): FloatArray {
        val (ab, gm) = offsets(n, ref)
        return fromOffsets(ref, ab.coerceIn(abMin, AB_MAX), gm.coerceIn(-GM_MAX, GM_MAX))
    }
    /** 1.5.173: a phone screen's white can be bluer than daylight (≈ 7000–9000 K). */
    const val SCREEN_AB_MIN = -0.6
    /** A screen-lit selfie teaches the screen's colour only in a room darker than this (scene EV): the screen's light then dominates. */
    const val SCREEN_LEARN_EV = 3f
    /** The learned flash colours (per camera id: r_/b_/n_ for the back LED, sr_/sb_/sn_ for the screen; gen = reset count). */
    const val PREFS = "flash_led3"
    /** [n]'s amber–blue with [gmFrom]'s green–magenta (both relative to [ref]): what a pre-flash reading may teach. */
    fun withGm(n: FloatArray, gmFrom: FloatArray, ref: FloatArray): FloatArray =
        fromOffsets(ref, offsets(n, ref).first, offsets(gmFrom, ref).second)
    /** A RAW flash photo teaches the LED's colour only when the flash gave at least this share of its light. */
    const val FRAME_LEARN_SHARE = 0.85

    /** 1.5.173: Settings' words for a learned light's green–magenta offset (ln G/√(R·B) from daylight); null = neutral. */
    fun tintWords(gm: Double): String? = when {
        gm >= 0.15 -> "green"
        gm >= 0.05 -> "a little green"
        gm <= -0.15 -> "magenta"
        gm <= -0.05 -> "a little magenta"
        else -> null
    }
    /** Colour temperature rounded for display (to 100 K). */
    fun roundK(k: Float): Int = if (k.isNaN() || k <= 0f) 0 else Math.round(k / 100f) * 100

    /** [n] moved to within [dev] (ln, per channel) of [ref]. */
    fun clampToward(n: FloatArray, ref: FloatArray, dev: Double): FloatArray =
        FloatArray(3) { if (it == 1) 1f else ref[it] * exp(ln(n[it] / ref[it]).toDouble().coerceIn(-dev, dev)).toFloat() }

    /** The learned LED colour after one more measurement ([count] measurements so far). */
    fun learn(old: FloatArray?, count: Int, new: FloatArray): FloatArray {
        if (old == null || count <= 0) return new.copyOf()
        val w = max(LEARN_MIN, 1.0 / (count + 1)).toFloat()
        return mix(new, old, w)
    }

    /**
     * 1.5.171: below this scene EV (a nearly dark room) the meter can't tell one scene from another (the exposure sits
     * at its limit), so a pre-flash reading is never reused there.
     */
    const val REUSE_MIN_EV = 2f
    fun canCompare(sceneEv: Float): Boolean = sceneEv >= REUSE_MIN_EV

    /**
     * 1.5.196 (Tom: the flash fired at once although the scene had completely changed): a new subject under the same
     * room light can keep the room's brightness and white balance. So a reading also needs the phone to point where it
     * did (within [AIM_DEG]) and the room's light as the meter reads it (the gains' neutral moved by the cast still
     * seen, [lightNeutral], so the loop's own moves don't count) to match within [CAST_DRIFT] ln. Unknown = no objection.
     */
    const val AIM_DEG = 12f
    const val CAST_DRIFT = 0.12f
    fun sameView(aimDeg: Float?, roomThen: FloatArray?, roomNow: FloatArray?): Boolean {
        if (aimDeg != null && aimDeg > AIM_DEG) return false
        if (roomThen != null && roomNow != null &&
            (abs(ln(roomNow[0] / roomThen[0])) > CAST_DRIFT || abs(ln(roomNow[2] / roomThen[2])) > CAST_DRIFT)) return false
        return true
    }

    /**
     * 1.5.196 (Tom: a flash photo came out completely yellow): one odd measurement (a blue wall read as the light)
     * moved the learned LED colour by a quarter each time. Once [OUTLIER_AFTER] measurements agree, one further from
     * the learned colour than [OUTLIER] ln (R or B) is ignored.
     */
    const val OUTLIER_AFTER = 3
    const val OUTLIER = 0.25
    fun plausible(learned: FloatArray?, count: Int, new: FloatArray): Boolean {
        if (learned == null || count < OUTLIER_AFTER) return true
        return abs(ln(new[0] / learned[0].toDouble())) <= OUTLIER && abs(ln(new[2] / learned[2].toDouble())) <= OUTLIER
    }

    /** A pre-flash reading taken [ageMs] ago at room product [prodThen] and gains [gainsThen] still holds now. */
    fun stillValid(ageMs: Long, prodNow: Double, prodThen: Double, gainsNow: FloatArray?, gainsThen: FloatArray?): Boolean {
        if (ageMs < 0 || ageMs > MAX_AGE_MS) return false
        if (prodNow <= 0 || prodThen <= 0) return false
        if (abs(ln(prodNow / prodThen)) / ln(2.0) > SCENE_STOPS) return false
        if (gainsNow != null && gainsThen != null) {
            if (abs(ln(gainsNow[0] / gainsThen[0])) > WB_DRIFT || abs(ln(gainsNow[2] / gainsThen[2])) > WB_DRIFT) return false
        }
        return true
    }
}
