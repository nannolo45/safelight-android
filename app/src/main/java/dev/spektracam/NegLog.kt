package dev.spektracam

import kotlin.math.ln
import kotlin.math.pow

/**
 * 1.5.27: Safelight's log curve for the RAW video negative. Linear light is the RAW development's scale (white-balanced
 * sensor values, a neutral at the sensor's clip = 1.0, after the colour matrix); the curve holds 0 … [MAX] (one stop
 * over the clip, for saturated colours) with a soft toe: code = log2(1 + lin / K) / log2(1 + MAX / K).
 * K = 1/128 keeps the deep shadows nearly linear (noise doesn't explode into codes) and gives ~36 codes per stop
 * at the top in 8 bits. The recorder's shader and [CamDecode.NEGATIVE] use these same numbers.
 */
object NegLog {
    const val K = 1f / 128f
    const val MAX = 2f
    val RANGE: Float = (ln(1.0 + MAX / K) / ln(2.0)).toFloat()

    fun code(lin: Float): Float = (ln(1.0 + lin.coerceIn(0f, MAX) / K) / ln(2.0)).toFloat() / RANGE
    fun lin(code: Float): Float = K * (2.0.pow((code.coerceIn(0f, 1f) * RANGE).toDouble()) - 1.0).toFloat()

    /** Display names: negatives SFN_<stamp>.mp4, their developed copies SFL_<stamp>_<look>.mp4. */
    const val PREFIX = "SFN_"
}
