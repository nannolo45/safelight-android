package dev.spektracam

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
 * doesn't move; redscale alone is meant to be red, and keeps grey's luminance. The preview shader (FilmRenderer respMix)
 * does the same with the same numbers.
 */
object FilmResponse {
    /** [m]: rows = the red-, green- and blue-recording layer, columns = red, green, blue, infrared. [leaf]: infrared of leaves × their green. */
    class Kind(val name: String, val note: String, val leaf: Float, vararg val m: Float) { val usesIr get() = m[3] + m[7] + m[11] > 0f }

    const val NORMAL = 0; const val AERO = 1; const val BW_IR = 2; const val GOLD = 3; const val PURPLE = 4; const val TURQUOISE = 5; const val REDSCALE = 6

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
    )
    /** The kinds the Infrared filter of the Creative modes offers, with their short chip names. */
    val FILTER_KINDS = listOf(AERO to "Aerochrome", BW_IR to "B&W", GOLD to "Gold")

    // Leaf detector and the infrared of everything else; mirrored in the shader.
    const val LEAF_LO = 0.08f
    const val LEAF_HI = 0.42f
    const val DARK = 0.004f

    /** Estimated infrared of scene-linear light, in the same units (a neutral grey's infrared is its own level). */
    fun infrared(r: Float, g: Float, b: Float, leaf: Float): Float {
        val t = ((minOf(g - 0.88f * r, 0.8f * (g - b)) / (g + DARK) - LEAF_LO) / (LEAF_HI - LEAF_LO)).coerceIn(0f, 1f)
        return maxOf(1.25f * r - 0.25f * b, 0.1f * r) + leaf * t * t * (3f - 2f * t) * g
    }

    /** Re-mixes scene light [c] in place; [amount] 0 … 1 blends from the normal film. */
    fun apply(kind: Int, amount: Float, c: FloatArray) {
        val k = KINDS.getOrNull(kind) ?: return
        if (kind == NORMAL || amount <= 0f) return
        val r = maxOf(c[0], 0f); val g = maxOf(c[1], 0f); val b = maxOf(c[2], 0f)
        val ir = infrared(r, g, b, k.leaf)
        for (i in 0..2) {
            val v = k.m[i * 4] * r + k.m[i * 4 + 1] * g + k.m[i * 4 + 2] * b + k.m[i * 4 + 3] * ir
            c[i] += (v - c[i]) * amount
        }
    }
}
