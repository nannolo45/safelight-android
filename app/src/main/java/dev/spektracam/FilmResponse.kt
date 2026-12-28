package dev.spektracam

import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 1.5.181 (Tom: "crazy stocks like Aero and maybe ir mode"): films whose layers don't see red, green and blue the usual
 * way. The scene light is re-mixed into the three layers before the film, so everything after it (the stock's own
 * curves and dyes, halation, grain, print) works as on any other film.
 *
 * Infrared: the phone's sensor sits behind an infrared-cut filter, so there is no infrared in the picture, not even in
 * the RAW. It is ESTIMATED from the colour ([infrared]): leaves and grass (green clearly over red and blue) reflect
 * several times more infrared than green light, blue sky almost none, skin and warm surfaces a bit more than red.
 * A green car therefore lights up as a tree does, which real infrared film would not do.
 *
 * Each layer's share of (red, green, blue, infrared) adds up to 1, so a neutral grey stays neutral and the metering
 * doesn't move; the redscales alone are meant to colour it, and keep grey's luminance. The preview shader (FilmRenderer respMix)
 * does the same with the same numbers.
 */
object FilmResponse {
    /** [m]: rows = the red-, green- and blue-recording layer, columns = red, green, blue, infrared. [leaf]: infrared of leaves × their green. */
    class Kind(val name: String, val note: String, val leaf: Float, vararg val m: Float) { val usesIr get() = m[3] + m[7] + m[11] > 0f }

    const val NORMAL = 0; const val AERO = 1; const val BW_IR = 2; const val GOLD = 3; const val PURPLE = 4; const val TURQUOISE = 5; const val REDSCALE = 6; const val REDSCALE_NEON = 7

    /** Index = [Recipe.response]; append only (share codes hold the index). */
    val KINDS: List<Kind> = listOf(
        Kind("Normal", "The film sees colours as it was made to.", 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f),
        Kind("Aerochrome", "False-colour infrared: leaves turn red and pink, red things yellow, skies deep blue.", 3.4f,
            0f, 0f, 0f, 1f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f),
        Kind("B&W infrared", "A deep red filter on infrared film: white leaves, dark skies.", 3f,
            0.1f, 0f, 0f, 0.9f, 0.1f, 0f, 0f, 0.9f, 0.1f, 0f, 0f, 0.9f),
        Kind("Infrared gold", "Colour infrared with red and blue swapped: golden leaves, blue skies.", 3f,
            0f, 0f, 0f, 1f, 0.2f, 0f, 0f, 0.8f, 1f, 0f, 0f, 0f),
        Kind("Purple", "Greens turn purple, blue skies teal.", 2.5f,
            0.6f, 0f, 0f, 0.4f, 0.45f, 0f, 0.55f, 0f, 0f, 0.4f, 0.4f, 0.2f),
        Kind("Turquoise", "Warm colours turn blue, blue skies orange, greens emerald.", 0f,
            0f, 0.2f, 0.8f, 0f, 0f, 0.9f, 0.1f, 0f, 0.85f, 0.15f, 0f, 0f),
        Kind("Redscale", "Film loaded back to front: everything in reds and oranges.", 0f,
            2.1f, 0f, 0f, 0f, 0.15f, 0.6f, 0f, 0f, 0f, 0.05f, 0.05f, 0f),
        // 1.5.185 (after AaronFilm's Redscale 3900K): behind the film base the red layer comes first and also takes the blue
        // light its yellow filter would have stopped, the green layer second, and next to nothing is left for the blue one.
        // Greys turn yellow (redder by lamplight, greener by daylight); red and green signs keep their own colour.
        Kind("Redscale neon", "Film loaded back to front: greys turn yellow, red and green lights keep their colour.", 0f,
            1.10f, 0.03f, 0.11f, 0f, 0.04f, 0.88f, 0.105f, 0f, 0f, 0.005f, 0.01f, 0f),
    )
    /** The kinds the Infrared filter of the Creative modes offers, with their short chip names. */
    val FILTER_KINDS = listOf(AERO to "Aerochrome", BW_IR to "B&W", GOLD to "Gold")

    // Leaf detector and the infrared of everything else; mirrored in the shader.
    const val LEAF_LO = 0.08f
    const val LEAF_HI = 0.42f
    const val DARK = 0.004f

    /**
     * Grain of the blue-recording layer under this response: loaded back to front, that layer lies behind the red and
     * green ones and hardly any of its crystals catch light, so it has next to no grain (it showed as blue specks in the blacks).
     */
    fun blueGrain(kind: Int, amount: Float): Float = if (kind == REDSCALE_NEON) 1f - 0.9f * amount.coerceIn(0f, 1f) else 1f

    /** Estimated infrared of scene-linear light, in the same units (a neutral grey's infrared is its own level). */
    fun infrared(r: Float, g: Float, b: Float, leaf: Float): Float {
        val t = ((minOf(g - 0.88f * r, 0.8f * (g - b)) / (g + DARK) - LEAF_LO) / (LEAF_HI - LEAF_LO)).coerceIn(0f, 1f)
        return maxOf(1.25f * r - 0.25f * b, 0.1f * r) + leaf * t * t * (3f - 2f * t) * g
    }

    /**
     * 1.5.187 (Tom: "Didn't he say the stock gave unpredictable results? They seem pretty consistent"): how far Redscale
     * neon leans to the side the light is on already, in stops per stop between the red and the green layer. Lamplight
     * takes the whole picture to red, green and cool light to green; most in the shadows, while highlights stay yellow.
     * It only follows the scene (no chance in it), so the viewfinder shows what the photo will be.
     */
    fun swing(kind: Int): Float = if (kind == REDSCALE_NEON) 2f else 0f
    // Mirrored in the shader (respMix): the balance it turns around (a 3900 K grey, stops), and where it levels off.
    const val SWING_MID = 0.25f
    const val SWING_RANGE = 1.2f
    /** This much more swing in the deep shadows (4 stops and more under mid-grey) than in the highlights (from +1 stop). */
    const val SWING_DEEP = 0.5f

    private fun lean(c: FloatArray, amount: Float) {
        val d = (log2((c[0] + DARK) / (c[1] + DARK)) - SWING_MID) / SWING_RANGE
        val t = ((log2((0.2126f * c[0] + 0.7152f * c[1] + DARK) / 0.18f) + 4f) / 5f).coerceIn(0f, 1f)
        val half = 0.5f * amount * (1f + SWING_DEEP * (1f - t * t * (3f - 2f * t))) * SWING_RANGE * d / sqrt(1f + d * d)
        val k = 2f.pow(half)
        c[0] *= k; c[1] /= k
    }

    /** Re-mixes scene light [c] in place; [amount] 0 … 1 blends from the normal film. */
    fun apply(kind: Int, amount: Float, c: FloatArray) {
        val k = KINDS.getOrNull(kind) ?: return
        if (kind == NORMAL || amount <= 0f) return
        val r = maxOf(c[0], 0f); val g = maxOf(c[1], 0f); val b = maxOf(c[2], 0f)
        val ir = infrared(r, g, b, k.leaf)
        val o0 = c[0]; val o1 = c[1]; val o2 = c[2]
        for (i in 0..2) c[i] = k.m[i * 4] * r + k.m[i * 4 + 1] * g + k.m[i * 4 + 2] * b + k.m[i * 4 + 3] * ir
        swing(kind).let { if (it > 0f) lean(c, it) }
        c[0] = o0 + (c[0] - o0) * amount; c[1] = o1 + (c[1] - o1) * amount; c[2] = o2 + (c[2] - o2) * amount
    }
}
