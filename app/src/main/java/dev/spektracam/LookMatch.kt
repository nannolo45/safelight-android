package dev.spektracam

import kotlin.math.ln
import kotlin.math.pow

/**
 * 1.5.3: a look renders the metered scene as bright as No look does.
 *
 * Tom (9 Dec, ColorPlus vs No look at the same 1/30 s ISO ~5000): the look needed +1⅔ EV to match. The meter places a
 * dim room a few stops under mid-grey (AutoExposure.dimStops); film stocks there sit about a stop under the neutral
 * base (the toe of the negative, and the print's black), so every look darkened the picture. The fix finds the light
 * multiplier k that makes the look's grey at the metered level come out as No look's, brightening by at most [MAX_STOPS],
 * and applies it with the white balance in the preview (uWb) and the photo (LookProcessor.match) alike. The look's own
 * EV and creative settings stay on top: the match is measured on the stock alone (push and protect included), so a
 * look made darker on purpose stays darker.
 */
object LookMatch {
    const val MAX_STOPS = 1.5f
    private const val MIN_LEVEL = 0.004f

    private class Entry(val lut: Lut, val look: Look, val proc: LookProcessor, val cache: HashMap<Int, Float> = HashMap())
    private val recent = ArrayList<Entry>()

    /** The rendered level the meter aims at for a scene at [ev] (AutoExposure.TARGET under the dim rule). */
    fun level(ev: Float): Float = AutoExposure.TARGET * 2f.pow(-AutoExposure.dimStops(ev))

    /** Display-linear luminance No look gives scene grey [s] (the neutral base's tone curve). */
    fun reference(s: Float): Float = BaseLuts.tone(s, 1f, 0f)

    @Synchronized fun gain(lut: Lut?, look: Look, level: Float): Float {
        if (lut == null || !lut.film) return 1f
        // The stock as developed (push, protect), not the look's creative settings: a look made moody with contrast,
        // fade or curves keeps that; only the film's own darker toe is evened out.
        val lk = Look(grain = 0f, halation = 0f, push = look.push, protect = look.protect)
        // 1.5.8: a few entries (the Lab's live split meters two looks every time).
        val e = recent.firstOrNull { it.lut === lut && it.look == lk } ?: Entry(lut, lk, LookProcessor(lut, lk, 0, 8, 8, null).also { it.clipNeutral = false }).also {
            recent.add(0, it); while (recent.size > 4) recent.removeAt(recent.size - 1)
        }
        val lv = level.coerceAtLeast(MIN_LEVEL)
        // Quarter-stop buckets, interpolated: smooth as the dim rule moves, cheap per meter.
        val pos = ln(lv) / ln(2f) * 4f
        val i0 = kotlin.math.floor(pos).toInt()
        val t = pos - i0
        val a = bucket(e, i0); val b = bucket(e, i0 + 1)
        return 2f.pow((ln(a) + (ln(b) - ln(a)) * t) / ln(2f))
    }

    private fun bucket(e: Entry, i: Int): Float = e.cache.getOrPut(i) { solve(e.proc, 2f.pow(i / 4f)) }

    private fun lum(p: LookProcessor, s: Float): Float {
        val f = FloatArray(3)
        p.shade(s, s, s, s, s, s, 0, 0, f)
        fun lin(v: Float): Float { val c = v.coerceIn(0f, 1f); return if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f) }
        return 0.2126f * lin(f[0]) + 0.7152f * lin(f[1]) + 0.0722f * lin(f[2])
    }

    /** k in 1…2^[MAX_STOPS] (only brightens: a stock that renders grey brighter than No look keeps that) with lum(level × k) = reference(level); bisection in stops (the look's curve rises with light). */
    fun solve(p: LookProcessor, level: Float): Float {
        val want = reference(level)
        var lo = 0f; var hi = MAX_STOPS
        if (lum(p, level * 2f.pow(hi)) <= want) return 2f.pow(hi)
        if (lum(p, level * 2f.pow(lo)) >= want) return 2f.pow(lo)
        repeat(14) {
            val m = (lo + hi) / 2f
            if (lum(p, level * 2f.pow(m)) < want) lo = m else hi = m
        }
        return 2f.pow((lo + hi) / 2f)
    }
}
