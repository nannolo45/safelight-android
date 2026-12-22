package dev.spektracam

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow

/**
 * The starting rendering of a look: one of the spektrafilm stocks (LUTs from assets). The only other
 * base is "neutral", generated here with the same input convention (log-encoded scene light, see [Lut.encodeIn])
 * and used solely by "No look"; it isn't offered as a choice.
 */
data class Base(val id: String, val name: String, val film: Boolean)

val NEUTRAL_BASE = Base("neutral", "No film", false)

/** The bases a look can use: the spektrafilm stocks. */
val FILM_BASES: List<Base> = STOCKS.map { Base(it.id, it.name, true) }

/**
 * 1.5.149 (Tom): the phone's own camera processing, no film at all ([Recipe.phone]). Only while a look on this base is
 * picked does the phone set exposure, white balance and picture; it isn't offered as a film stock.
 */
val PHONE_BASE = Base("camera", "Standard camera", false)

val BASES: List<Base> = listOf(NEUTRAL_BASE, PHONE_BASE) + FILM_BASES

/** Generated bases that existed in 0.8.0, mapped to the closest film stock. */
val LEGACY_BASES = mapOf("rich" to "ektar100", "soft" to "portra160", "muted" to "pro400h", "warmneg" to "gold200", "mono" to "doublex")

fun baseById(id: String): Base = BASES.firstOrNull { it.id == (LEGACY_BASES[id] ?: id) } ?: NEUTRAL_BASE

object BaseLuts {
    /** Shape of a generated base: saturation, log-space contrast, black lift, warm cast. */
    class Shape(val sat: Float, val contrast: Float, val lift: Float, val warm: Boolean = false)

    val SHAPES = mapOf(
        "neutral" to Shape(1f, 1f, 0f),
        "mono" to Shape(0f, 1.1f, 0f),   // kept for tests of the generator
    )

    /** Highlight roll-off white point (scene linear, mid-grey 0.18). */
    private const val WHITE = 2.88f
    private val MID_NORM = 0.18f / rolloff(0.18f)

    private fun rolloff(s: Float) = s * (1f + s / (WHITE * WHITE)) / (1f + s)

    /** Scene-linear channel → display-linear, mid-grey preserved. */
    fun tone(s: Float, contrast: Float, lift: Float): Float {
        val x = max(s, 1e-6f)
        val t = (ln(x / 0.18f) / ln(2f)) * contrast
        val c = 0.18f * 2f.pow(t)
        val y = (rolloff(c) * MID_NORM).coerceIn(0f, 1f)
        return lift + (1f - lift) * y
    }

    fun generate(id: String, p3: Boolean, size: Int = 33): Lut {
        val sh = SHAPES[id] ?: SHAPES.getValue("neutral")
        val data = FloatArray(size * size * size * 3)
        val c = FloatArray(3)
        val wr = if (sh.warm) 1.05f else 1f
        val wb = if (sh.warm) 0.92f else 1f
        val wn = 0.2126f * wr + 0.7152f + 0.0722f * wb
        var i = 0
        for (bi in 0 until size) for (gi in 0 until size) for (ri in 0 until size) {
            c[0] = Lut.decodeIn(ri / (size - 1f))
            c[1] = Lut.decodeIn(gi / (size - 1f))
            c[2] = Lut.decodeIn(bi / (size - 1f))
            val y = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2]
            for (k in 0..2) c[k] = max(0f, y + (c[k] - y) * sh.sat)
            if (sh.warm) { c[0] *= wr / wn; c[1] /= wn; c[2] *= wb / wn }
            for (k in 0..2) c[k] = tone(c[k], sh.contrast, sh.lift)
            if (p3) {
                val m = LookProcessor.SRGB_TO_P3
                val r = m[0] * c[0] + m[1] * c[1] + m[2] * c[2]
                val g = m[3] * c[0] + m[4] * c[1] + m[5] * c[2]
                val b = m[6] * c[0] + m[7] * c[1] + m[8] * c[2]
                c[0] = r; c[1] = g; c[2] = b
            }
            data[i++] = Lut.srgbEncode(c[0].coerceIn(0f, 1f))
            data[i++] = Lut.srgbEncode(c[1].coerceIn(0f, 1f))
            data[i++] = Lut.srgbEncode(c[2].coerceIn(0f, 1f))
        }
        return Lut(size, data)
    }

    /** Write a LUT as an Adobe .cube text file (red fastest), e.g. for export. */
    fun toCube(src: Lut, title: String): String = buildString {
        val lut = src.flattened()
        append("TITLE \"").append(title).append("\"\nLUT_3D_SIZE ").append(lut.size).append('\n')
        val d = lut.data
        var i = 0
        while (i < d.size) {
            append("%.6f %.6f %.6f\n".format(java.util.Locale.US, d[i], d[i + 1], d[i + 2])); i += 3
        }
    }
}
