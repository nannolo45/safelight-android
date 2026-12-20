package dev.spektracam

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * The film's exposure, independent of how the phone meters or tone-maps: the log-average
 * (geometric mean) luminance of the scene is placed on middle grey. The same function runs on the
 * live preview (FilmRenderer meter pass) and at development (RAW and JPEG), so both agree.
 *
 * [ratio] carries manual camera exposure: (manual exposure × ISO) / (metered exposure × ISO).
 * At 1 (auto) the scene lands on middle grey; at 2 it is one stop brighter, and so on.
 */
object AutoExposure {
    const val TARGET = 0.18f
    private const val MIN_LUM = 1e-4f
    private const val MIN_GAIN = 1f / 16f
    // Not a limit on "lift": RAW data sits several stops under the preview's scale, so large gains are normal there.
    private const val MAX_GAIN = 64f
    /** Dark samples count at most this far under the median (4 stops; was 6). */
    private const val DARK_FLOOR = 16f
    /**
     * After the gain, the brightest tenth of the frame should start at or under [HI90], the brightest fiftieth under
     * [HI98], the brightest two-hundredth (a lamp, a lit window) under [HI995].
     * 1.3.15: the two brightest caps lowered (1.6 → 1.2, 2.4 → 1.3). They were set (1.3.0) for the old film LUT input,
     * whose white was 2.88 (+4 stops over grey); since 1.3.9/1.3.10 the Lab scan reaches white at 1.44 (+3 stops), so a
     * "protected" lamp or window still burnt out (Tom, bathroom at night, 8 Dec). [HI90] (diffuse white) is unchanged,
     * so ordinary scenes meter as before.
     */
    const val HI90 = 0.9f
    const val HI98 = 1.2f
    /**
     * 1.3.18: the brightest two-hundredth stays ~2¼ stops over mid-grey, under the camera's clip and ¾ stop inside the Lab scan's shoulder (white 1.44),
     * so a lamp shade keeps its ribs and texture like the stock camera (Tom, 8 Dec). Was 1.3 (just under white): shades
     * rendered flat. Samples the camera had already clipped count as [CLIP_OVER] (their real level is unknown, but over).
     */
    const val HI995 = 0.85f
    /** What a camera-clipped sample counts as for [HI995]: at least a stop over the camera's white. */
    const val CLIP_OVER = 2f
    /**
     * 1.5.1: how much a camera sample counts for [HI995]: 1 up to [CLIP_SOFT] × the clip level, rising smoothly to
     * [CLIP_OVER] at the clip. 1.3.18–1.5.0 doubled it in one step at the clip: a window right at the camera's clip
     * doubled and halved its metered level as the exposure moved by a few percent, the exposure followed, and the
     * picture hunted (Tom's recording, 9 Dec: ISO 444–527 on a still scene).
     */
    fun clipOver(m: Float, clipAt: Float = CLIP_LIN): Float {
        if (clipAt.isInfinite()) return 1f
        val t = ((m / clipAt - CLIP_SOFT) / (1f - CLIP_SOFT)).coerceIn(0f, 1f)
        return 1f + (CLIP_OVER - 1f) * t * t * (3f - 2f * t)
    }
    /**
     * 1.5.3: was 0.75 (ramp 0.72–0.955), which put [HI995] (0.85) inside the ramp: at the exposure the protect cap
     * settles on, the metered lamp moved ~4½ stops per stop of real light, so 2–3 % of noise or lamp flicker swung the
     * film gain by ~0.4 stop and the own AE chased it (the pulsing in Tom's 9 Dec recording; AePulse153Test). The ramp
     * now starts above the cap (0.86), so where the meter settles it reads the light 1:1.
     */
    const val CLIP_SOFT = 0.9f
    /** A camera sample (linear, any channel) at or above this is clipped (code 250 of 255). */
    const val CLIP_LIN = 0.955f
    /** How much of the excess is taken back: [PULL] of it (at most 2.5 stops) for broad bright areas; [PULL_PROTECT] (all of it, at most 1.5 stops) for small sources with Bright areas: Protect (1.3.1). */
    private const val PULL = 0.6
    private const val MAX_EXCESS_STOPS = 2.5
    private const val PULL_PROTECT = 1.0
    /**
     * 1.4.1: 3 (1.5 in 1.3.2–1.4.0). Tom's bedside lamp (8 Dec, ISO 3317) still burnt out: the dark room wanted
     * 3+ stops of lift and 1.5 stops of protection weren't enough. Tom prefers the stock camera's choice: the shade
     * keeps its texture and the room goes darker (a monitor at the frame's edge now costs the room ~2¼ stops).
     * 1.3.2: was 4. With the camera guard's stop on top, the room could end up 7 stops under the phone's exposure. */
    /**
     * 1.5.115: 1.5 (3 plus [protectHeadroom] since 1.4.1/1.5.19, up to ~7 stops). Tom (19 Dec) compared with
     * Unspektrawesome (at most 1 stop pulled for highlights, ~2 % allowed to clip) and found it more natural, steadier
     * and less contrasty: the deep pull dropped the room into the print's toe and swung the exposure as a window came
     * and went at the frame's edge. The lamp now keeps 1.5 stops of protection; highlight compression still gives
     * part of it back to the room.
     */
    private const val MAX_EXCESS_PROTECT = 1.5
    /** Protect bright areas (1.3.0). Always on since 1.3.17 (the "Bright areas" setting was removed); kept as a switch for tests. */
    @Volatile var protectHighlights = true

    /**
     * 1.1.6: the plain log-average burnt out rooms at night. A black sofa or dark clothes dragged the average down, the
     * gain went up by stops, and everything lit (shelves, faces, lamps) clipped while the noise in the blacks was
     * amplified into coloured speckle. Now (a) very dark areas count for less, (b) the gain is taken back when it
     * would push the bright part of the frame past white. Evenly lit scenes
     * come out exactly as before.
     */
    /**
     * 1.1.7: how bright the scene really is, from the camera's metered exposure: EV at ISO 100
     * (log2(N²/t) − log2(ISO/100)). Daylight ≈ 12–15, a bright office ≈ 8, a living room at night ≈ 4–5, candlelight ≈ 2.
     */
    fun sceneEv(exposureNs: Long, iso: Int, fNumber: Float): Float {
        if (exposureNs <= 0 || iso <= 0 || fNumber <= 0f) return Float.NaN
        val t = exposureNs / 1e9
        return (ln(fNumber.toDouble() * fNumber / t) / ln(2.0) - ln(iso / 100.0) / ln(2.0)).toFloat()
    }

    /** Scenes at or above this EV are placed on middle grey; darker ones are kept darker, as the eye sees them. */
    /**
     * 1.5.19: was 8. Tom (10 Dec): rooms came out darker than on the stock camera and than they look; his hallway
     * (scene EV ≈ 5.6, no bright source) sat ~1.4 stops under the stock preview, a stop of it from this rule. The
     * 1.3.16 tightening was calibrated while "Dim scenes: Lift to mid-grey" was secretly on, and lamp rooms are now
     * held down by the highlight cap instead. Highlight protection is unchanged.
     */
    const val EV_FULL = 5.5f
    /** Stops darker per EV under [EV_FULL], and the most. 1.5.19: 0.4 (0.45 since 1.3.16). EV 4 → 0.6 stops under grey, EV 0 → 2.2, EV −2 → 3, at most 4. */
    const val DIM_SLOPE = 0.2f   // 1.5.118 (Tom, night pair vs Unspektrawesome, picked "halfway"): was 0.4
    /**
     * 1.3.16: was 0.35 per EV and at most 3 stops. Tom's stock-camera screenshots at night (8 Dec) sit 3½–4½ stops
     * under mid-grey (log-average 0.016 in a bathroom at EV 0, 0.007 in a lamp-lit bedroom); Safelight sat ~3 stops
     * brighter than both. EV 0 → 3.6 stops, EV −2 and darker → 4.5.
     */
    const val DIM_MAX = 2f   // 1.5.118: half of 4
    /** Keep dim scenes dim (1.1.7). Always on since 1.3.17 (the "Dim scenes" setting was removed); kept as a switch for tests. */
    @Volatile var keepDimScenesDim = true

    /** Stops under middle grey for a scene at [ev] (NaN = unknown → 0). */
    fun dimStops(ev: Float): Float =
        if (ev.isNaN() || !keepDimScenesDim) 0f else ((EV_FULL - ev) * DIM_SLOPE).coerceIn(0f, DIM_MAX)

    /**
     * 1.5.19: the 1.3.16–1.5.18 dim rule (EV 8, 0.45 per EV, at most 4.5). Tom likes how highlights are protected, so
     * the small-source pull may go as far below the new, brighter placement as it went below the old one plus 3 stops:
     * a lamp in a dark room ends exactly where it did in 1.5.18, only the room under it comes up.
     */
    fun protectHeadroom(ev: Float): Float =
        if (ev.isNaN() || !keepDimScenesDim) 0f
        else (((8f - ev) * 0.45f).coerceIn(0f, 4.5f) - dimStops(ev)).coerceAtLeast(0f)

    /**
     * [hiLums]: optional, the same samples for the small-source cap ([HI995]) with camera-clipped ones raised to
     * [CLIP_OVER] × their level. 1.3.5–1.3.17 the own AE never saw clipping: a clipped shade read 1.0, under the cap.
     */
    fun gainFromLums(lums: FloatArray, n: Int = lums.size, ratio: Float = 1f, sceneEv: Float = Float.NaN, hiLums: FloatArray? = null,
        /** 1.5.0: receives ([0]) the stops of highlight compression to apply with this gain ([compStops]); 0 when none. */
        compOut: FloatArray? = null): Float {
        compOut?.set(0, 0f)
        if (n <= 0) return ratio
        // Floor dark samples under the median (scale-invariant). An absolute floor let pure-black areas (the ISP's
        // crushed blacks, or RAW after black-offset removal) drag the average down by whole stops.
        val sorted = lums.copyOf(n); sorted.sort()
        val floor = max(MIN_LUM, sorted[n / 2] / DARK_FLOOR)
        var acc = 0.0
        for (i in 0 until n) acc += ln(max(lums[i], floor).toDouble())
        val geo = exp(acc / n)
        // The plain rule put every scene's log-average on middle grey: a dim room came out as bright as an office,
        // shadows and all. Dim scenes now stay dimmer (1.1.7).
        var g = TARGET * Math.pow(2.0, -dimStops(sceneEv).toDouble()) / geo
        val p90 = max(sorted[(n * 0.90f).toInt().coerceAtMost(n - 1)], MIN_LUM)
        val p98 = max(sorted[(n * 0.98f).toInt().coerceAtMost(n - 1)], MIN_LUM)
        // Broad bright areas (the brightest tenth / fiftieth: a monitor, a window, a lit wall): 60 % of the excess is
        // taken back, at most 2.5 stops, in both modes. 1.3.1: 1.3.0 took all of it back here too, and a dim room with
        // a monitor in it went black (the monitor is part of the scene, the phone's own camera shows the room).
        var pull = 0.0
        val capBroad = minOf(HI90 / p90, HI98 / p98).toDouble()
        if (capBroad < g) pull = (ln(g / capBroad) / ln(2.0)).coerceAtMost(MAX_EXCESS_STOPS) * PULL
        if (protectHighlights) {
            // 1.3.0, highlight priority: a small bright source in a dark frame (a lamp, a strip of light: under 2 % of
            // it) fell above the 98th percentile and nothing held it back. The brightest two-hundredth now stays in the
            // film's shoulder, and the whole of that excess is taken back.
            val hs = if (hiLums != null) hiLums.copyOf(n).also { it.sort() } else sorted
            val p995 = max(hs[(n * 0.995f).toInt().coerceAtMost(n - 1)], MIN_LUM)
            val capSmall = (HI995 / p995).toDouble()
            if (capSmall < g) pull = max(pull, (ln(g / capSmall) / ln(2.0)).coerceAtMost(MAX_EXCESS_PROTECT) * PULL_PROTECT)
        }
        g /= Math.pow(2.0, pull)
        compOut?.set(0, compStops(pull.toFloat()))
        return (g * ratio).toFloat().coerceIn(MIN_GAIN, MAX_GAIN)
    }

    /**
     * 1.5.0, highlight compression (Tom, 9 Dec: "do both"). Since 1.4.1 a lamp in a dark room takes up to 3 stops off
     * the whole exposure, so the shade keeps its texture, but the room goes much darker than on the stock camera (which
     * tone-maps locally). Now part of that protection, [COMP] of it and at most [COMP_MAX] stops, is given back to
     * everything under the highlights, and the highlights are rolled off by the same amount ([compress]): the lamp lands
     * where the full pull put it, the room comes back up.
     * 1.5.1: the pull for broad bright areas counts too. Tom's daylight room (9 Dec): a window behind curtains took
     * ~1½ stops off the room through the broad rule, which 1.5.0 didn't give back, and the film looks sank the room
     * into their toe. The stock camera keeps that room up (local tone mapping); this is our global equivalent.
     */
    const val COMP = 0.6f
    const val COMP_MAX = 1.5f
    /** Width of the roll-off under the protected highlight level, in stops (at least; 2× the compression if more). */
    const val COMP_WIDTH = 2.5f
    /**
     * Highlights at and above this level (after the protected exposure) end where the full pull put them. Not [HI995]
     * itself: a camera-clipped lamp is metered as [CLIP_OVER] × its level, so its real pixels sit a stop under HI995,
     * and would otherwise be lifted with the room.
     */
    const val COMP_TOP = HI995 / CLIP_OVER
    /** Highlight compression is on (kept as a switch for tests). */
    @Volatile var compressHighlights = true

    /** The compression for [protectPull] stops of small-source protection. */
    fun compStops(protectPull: Float): Float =
        if (!compressHighlights || protectPull <= 0f) 0f else (protectPull * COMP).coerceAtMost(COMP_MAX)

    /**
     * Applies [stops] of highlight compression to linear RGB (exposure already applied) in place: everything is lifted
     * by 2^stops, then luminance from [COMP_WIDTH] stops under the protected level ([COMP_TOP] + the lift) rolls off by
     * the same amount, so that level and everything above it end where they were. Hue-preserving (one factor for all
     * three channels); monotonic. The preview shader (FilmRenderer, uComp) does exactly the same.
     */
    fun compress(c: FloatArray, stops: Float) {
        if (stops <= 0f) return
        val s = Math.pow(2.0, stops.toDouble()).toFloat()
        val y = (0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2]) * s
        val k = s * compRoll(y, stops)
        c[0] *= k; c[1] *= k; c[2] *= k
    }

    /** The roll-off factor (≤ 1) for lifted luminance [y]. */
    fun compRoll(y: Float, stops: Float): Float {
        val u = ln(max(y, 1e-6f).toDouble()) / ln(2.0)
        val top = ln(COMP_TOP.toDouble()) / ln(2.0) + stops
        val width = max(COMP_WIDTH, 2f * stops).toDouble()
        val t = ((u - (top - width)) / width).coerceIn(0.0, 1.0)
        val ss = t * t * (3 - 2 * t)
        return Math.pow(2.0, -stops * ss).toFloat()
    }

    /**
     * 1.3.14: the noise floor of a pushed dark frame. At ISO 6400 the preview stream's darkest areas aren't black: noise
     * clipped at zero and the ISP's offset leave a floor, highest in blue (the channel with the most gain under lamps),
     * and the film exposure then lifted it into a grey-lavender veil over the whole room (Tom, 8 Dec, vs the stock camera).
     * Per channel: the 2nd percentile of the metered cells, at most half that channel's median, taken out in proportion
     * to how far the exposure is pushed past the sensor ([push] = film gain: none at 1×, all of it from 4×).
     */
    fun blackFloor(rgb: FloatArray, n: Int, push: Float): FloatArray {
        val out = FloatArray(3)
        if (n < 20 || push <= 1f) return out
        val s = (ln(push.toDouble()) / ln(2.0) / 2.0).coerceIn(0.0, 1.0).toFloat()
        val ch = FloatArray(n)
        for (c in 0..2) {
            for (i in 0 until n) ch[i] = rgb[i * 3 + c]
            ch.sort()
            out[c] = s * min(max(ch[(n * 0.02f).toInt()], 0f), 0.5f * ch[n / 2])
        }
        // 1.4.1: the same amount from every channel (the smallest). Per channel, green (least noisy) lost the most
        // relative to its level and dark frames turned magenta, more or less as the frame's content changed.
        val m = min(out[0], min(out[1], out[2]))
        out[0] = m; out[1] = m; out[2] = m
        return out
    }

    /**
     * 1.3.16: the scene EV from the camera's exposure stops being the scene's once the sensor is at its limit (ISO max,
     * 1/30 s): the film gain then brightens further, so the scene is that much darker than the exposure says. [push] is
     * that film gain (preview / JPEG domain); returns the EV to meter with.
     */
    fun effectiveEv(sceneEv: Float, push: Float): Float =
        if (sceneEv.isNaN() || push <= 1f) sceneEv else sceneEv - (ln(push.toDouble()) / ln(2.0)).toFloat()

    /** From linear RGB triplets. */
    /** [clipAt]: camera level counted as clipped (JPEG / preview); RAW passes infinity (its highlights are real). */
    fun gainFromRgb(rgb: FloatArray, n: Int, ratio: Float = 1f, sceneEv: Float = Float.NaN, clipAt: Float = CLIP_LIN, compOut: FloatArray? = null): Float {
        val lums = FloatArray(n) { i -> 0.2126f * rgb[i * 3] + 0.7152f * rgb[i * 3 + 1] + 0.0722f * rgb[i * 3 + 2] }
        var any = false
        val hi = FloatArray(n) { i ->
            val m = max(rgb[i * 3], max(rgb[i * 3 + 1], rgb[i * 3 + 2]))
            val k = clipOver(m, clipAt)
            if (k > 1f) any = true
            lums[i] * k
        }
        return gainFromLums(lums, n, ratio, sceneEv, if (any) hi else null, compOut)
    }

    /**
     * 1.5.7: centre-weighted and spot metering for Safelight's own exposure. The meter grid ([w]×[h], row 0 at the
     * bottom) is re-sampled: centre repeats the cells inside a centred ellipse (half the frame's width and height)
     * three more times, so they carry about two thirds of the weight; spot keeps only the cells within [SPOT_R] of
     * ([u], [v]) (0..1, v from the top) and drops the highlight cap. Returns the samples and their hi values (null =
     * no cap).
     */
    fun meterSamples(lums: FloatArray, hi: FloatArray?, w: Int, h: Int, mode: String, u: Float, v: Float): Pair<FloatArray, FloatArray?> {
        val idx = ArrayList<Int>(lums.size * 2)
        when (mode) {
            "centre" -> for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x; idx += i
                val dx = ((x + 0.5f) / w - 0.5f) / 0.25f; val dy = ((y + 0.5f) / h - 0.5f) / 0.25f
                if (dx * dx + dy * dy <= 1f) { idx += i; idx += i; idx += i }
            }
            "spot" -> {
                val cx = u.coerceIn(0f, 1f); val cy = 1f - v.coerceIn(0f, 1f)
                var r = SPOT_R
                while (idx.isEmpty() || idx.size < 4) {
                    idx.clear()
                    for (y in 0 until h) for (x in 0 until w) {
                        val dx = (x + 0.5f) / w - cx; val dy = ((y + 0.5f) / h - cy) * h / w
                        if (dx * dx + dy * dy <= r * r) idx += y * w + x
                    }
                    r *= 1.5f
                }
            }
            else -> return lums to hi
        }
        val l = FloatArray(idx.size) { lums[idx[it]] }
        val hh = if (hi == null || mode == "spot") null else FloatArray(idx.size) { hi[idx[it]] }
        return l to hh
    }
    /** Spot radius, as a share of the frame's width. */
    const val SPOT_R = 0.06f
    /** How far centre/spot may move the exposure from the whole-frame meter (stops). */
    const val BIAS_MAX_STOPS = 3f
}
