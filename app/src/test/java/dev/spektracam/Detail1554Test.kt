package dev.spektracam

import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.sqrt

/** 1.5.54: garrote denoise keeps fine texture; detail boost raises texture, not flat-area noise. */
class Detail1554Test {
    private val w = 256; private val h = 256; private val sigma = 0.01f

    private fun texture(seed: Long): FloatArray {
        val r = Random(seed); val t = FloatArray(w * h) { r.nextGaussian().toFloat() }
        // ~1.5 px blobs: a 3×3 box blur twice
        repeat(2) { val c = t.copyOf(); for (y in 1 until h - 1) for (x in 1 until w - 1) { var a = 0f; for (dy in -1..1) for (dx in -1..1) a += c[(y + dy) * w + x + dx]; t[y * w + x] = a / 9f } }
        val m = t.average().toFloat(); var v = 0.0; for (i in t.indices) { t[i] -= m; v += t[i] * t[i].toDouble() }
        val s = (2f * sigma / sqrt(v / t.size)).toFloat(); for (i in t.indices) t[i] *= s
        return t
    }
    private fun noise(seed: Long) = Random(seed).let { r -> FloatArray(w * h) { sigma * r.nextGaussian().toFloat() } }
    private val inner = (40 until 216).flatMap { y -> (40 until 216).map { y * w + it } }
    private fun gain(out: FloatArray, t: FloatArray): Double { var a = 0.0; var b = 0.0; for (i in inner) { a += (out[i] - 0.2f) * t[i]; b += t[i] * t[i].toDouble() }; return a / b }
    private fun std(out: FloatArray): Double { val m = inner.sumOf { out[it].toDouble() } / inner.size; return sqrt(inner.sumOf { (out[it] - m) * (out[it] - m) } / inner.size) }

    private fun softDenoise(y: FloatArray, strength: Float) {
        // the 1.5.53 soft threshold, for comparison
        val n = y.size; var c = y.copyOf(); var nxt = FloatArray(n); val tmp = FloatArray(n); val out = FloatArray(n)
        for (j in 0 until LumaDenoise.LEVELS) {
            LumaDenoise.smooth(c, nxt, tmp, w, h, 1 shl j)
            val t = LumaDenoise.K[j] * strength * LumaDenoise.NORM[j] * sigma
            for (i in 0 until n) { val d = c[i] - nxt[i]; val a = kotlin.math.abs(d) - t; if (a > 0f) out[i] += if (d > 0f) a else -a }
            val s = c; c = nxt; nxt = s
        }
        for (i in 0 until n) { val den = out[i] + c[i]; y[i] = den + 0.2f * (y[i] - den) }
    }

    @Test fun garroteKeepsMoreTextureWithLessNoise() {
        val t = texture(1); val nz = noise(2)
        val old = FloatArray(w * h) { 0.2f + t[it] + nz[it] }; softDenoise(old, 0.65f)
        val new = FloatArray(w * h) { 0.2f + t[it] + nz[it] }; LumaDenoise.denoiseTile(new, FloatArray(w * h) { sigma }, w, h, LumaDenoise.SCALE)
        val oldFlat = FloatArray(w * h) { 0.2f + nz[it] }; softDenoise(oldFlat, 0.65f)
        val newFlat = FloatArray(w * h) { 0.2f + nz[it] }; LumaDenoise.denoiseTile(newFlat, FloatArray(w * h) { sigma }, w, h, LumaDenoise.SCALE)
        assertTrue("texture ${gain(old, t)} → ${gain(new, t)}", gain(new, t) > gain(old, t) + 0.03)
        assertTrue("flat noise ${std(oldFlat)} → ${std(newFlat)}", std(newFlat) <= std(oldFlat) * 1.02)
    }

    @Test fun boostRaisesTextureMoreThanNoise() {
        val t = texture(3); val nz = noise(4)
        val b = Sharpen.detailBoost(30 / 100f * Sharpen.AMOUNT_MAX, 1.5f)
        val plain = FloatArray(w * h) { 0.2f + t[it] + nz[it] }; LumaDenoise.denoiseTile(plain, FloatArray(w * h) { sigma }, w, h, LumaDenoise.SCALE)
        val sharp = FloatArray(w * h) { 0.2f + t[it] + nz[it] }; LumaDenoise.denoiseTile(sharp, FloatArray(w * h) { sigma }, w, h, LumaDenoise.SCALE, boost = b)
        val flatP = FloatArray(w * h) { 0.2f + nz[it] }; LumaDenoise.denoiseTile(flatP, FloatArray(w * h) { sigma }, w, h, LumaDenoise.SCALE)
        val flatS = FloatArray(w * h) { 0.2f + nz[it] }; LumaDenoise.denoiseTile(flatS, FloatArray(w * h) { sigma }, w, h, LumaDenoise.SCALE, boost = b)
        val tg = gain(sharp, t) / gain(plain, t); val ng = std(flatS) / std(flatP)
        assertTrue("texture ×$tg noise ×$ng", tg > 1.12 && ng < tg)
    }

    @Test fun boostWorksWithNoiseReductionOff() {
        val t = texture(5)
        val y = FloatArray(w * h) { 0.2f + t[it] }
        LumaDenoise.denoiseTile(y, FloatArray(w * h) { sigma }, w, h, 0f, boost = Sharpen.detailBoost(0.5f, 1.5f))
        assertTrue(gain(y, t) > 1.1)
    }

    @Test fun isoShareIsGentle() {
        assertTrue(Sharpen.rawIsoScale(1034f) > 0.85f && Sharpen.rawIsoScale(400f) == 1f && Sharpen.rawIsoScale(6400f) == 0.6f)
    }
}
