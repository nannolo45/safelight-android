package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/**
 * 1.3.7: the Display P3 photo (P3 LUTs, P3 output) must look like the sRGB preview for colours both can show:
 * develop the same image both ways with the camera's decode, convert the P3 result back to sRGB, compare.
 */
class P3Parity137Test {
    private val fast: CamDecode = run {
        val x = floatArrayOf(0f, .03226f, .06452f, .09677f, .12903f, .16129f, .19355f, .22581f, .25806f, .29032f, .32258f, .35484f, 1f)
        val y = floatArrayOf(0f, .0802f, .1711f, .2600f, .3363f, .3891f, .4340f, .4761f, .5181f, .5513f, .5836f, .6139f, 1f)
        CamDecode.fromCurve(Array(3) { x }, Array(3) { y })!!
    }
    // Inverse of LookProcessor.SRGB_TO_P3.
    private val p3ToSrgb = floatArrayOf(1.2249401f, -0.2249404f, 0f, -0.0420569f, 1.0420571f, 0f, -0.0196376f, -0.0786361f, 1.0982735f)

    private fun lut(id: String, p3: Boolean): Lut {
        val b = baseById(id)
        return if (b.film) File("src/main/assets/" + Luts.assetPath(b.id, p3)).inputStream().use { Lut.parseBin(it) }
        else BaseLuts.generate(b.id, p3)
    }

    @Test fun p3MatchesSrgb() = runBlocking {
        val w = 64; val h = 16
        // Greys and moderate colours (well inside sRGB, so neither output clips).
        val src = IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            val v = 8 + x * 3
            val (r, g, b) = when (y % 4) { 0 -> Triple(v, v, v); 1 -> Triple(v, v * 3 / 4, v / 2); 2 -> Triple(v / 2, v * 3 / 4, v); else -> Triple(v * 3 / 4, v, v * 3 / 4) }
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val report = StringBuilder(); var worst = 0.0
        for (id in listOf("neutral") + FILM_BASES.map { it.id }) {
            val look = Look(grain = 0f, halation = 0f)
            val a = src.copyOf(); val p = src.copyOf()
            Developer.processPixels(a, w, h, lut(id, false), look, 1, gainOverride = 1f, decode = fast)
            Developer.processPixels(p, w, h, lut(id, true), look, 1, p3 = true, gainOverride = 1f, decode = fast)
            var sum = 0.0; var max = 0.0
            for (i in a.indices) {
                val lin = FloatArray(3) { c -> Lut.srgbDecode(((p[i] shr (16 - 8 * c)) and 255) / 255f) }
                for (c in 0..2) {
                    val m = p3ToSrgb
                    val s = Lut.srgbEncode((m[c * 3] * lin[0] + m[c * 3 + 1] * lin[1] + m[c * 3 + 2] * lin[2]).coerceIn(0f, 1f)) * 255f
                    val d = abs(s - ((a[i] shr (16 - 8 * c)) and 255)).toDouble()
                    sum += d; max = maxOf(max, d)
                }
            }
            val mean = sum / (a.size * 3)
            worst = maxOf(worst, mean)
            report.append("%-12s mean %.2f max %.1f\n".format(id, mean, max))
        }
        println(report)
        assertTrue("P3 photo differs from the sRGB preview:\n$report", worst < 2.0)
    }
}
