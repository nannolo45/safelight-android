package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.min
import kotlin.math.sqrt

/** 1.5.192: the viewfinder's grain ([PreviewGrain]) against the photo's own grain, averaged down to the viewfinder. */
class PreviewGrain15192Test {
    private val photo = PreviewGrain.PHOTO_SIDE

    /** Average of [src] (n × n) over pixels [k] wide, as an exact area shrink. */
    private fun shrink(src: FloatArray, n: Int, k: Float): Pair<FloatArray, Int> {
        val m = (n / k).toInt()
        fun line(get: (Int) -> Float, i: Int): Float {
            var s = 0f; var x = i * k; val end = min((i + 1) * k, n.toFloat())
            while (end - x > 1e-3f) { val p = min((x + 1e-4f).toInt(), n - 1); val e = min(end, p + 1f); s += get(p) * (e - x); x = e }
            return s / k
        }
        val tmp = FloatArray(m * n)
        for (y in 0 until n) for (i in 0 until m) tmp[y * m + i] = line({ src[y * n + it] }, i)
        return FloatArray(m * m) { o -> line({ tmp[it * m + o % m] }, o / m) } to m
    }

    /** Standard deviation, and how alike side-by-side pixels are. */
    private fun stats(a: FloatArray, m: Int): Pair<Float, Float> {
        val mean = a.average()
        var v = 0.0; var c = 0.0; var n = 0
        for (i in a.indices) v += (a[i] - mean) * (a[i] - mean)
        for (y in 0 until m) for (x in 0 until m - 1) { c += (a[y * m + x] - mean) * (a[y * m + x + 1] - mean); n++ }
        v /= a.size
        return sqrt(v).toFloat() to (c / n / v).toFloat()
    }

    /** What the shader draws (FilmRenderer.shrunkGrain). */
    private fun drawn(g: PreviewGrain, m: Int, colour: Boolean): FloatArray = FloatArray(m * m) { i ->
        val x = (i % m).toFloat(); val y = (i / m).toFloat()
        if (colour) g.amps[2] * Developer.valueNoise(x / g.cells[2], y / g.cells[2], 17)
        else g.amps[0] * Developer.valueNoise(x / g.cells[0], y / g.cells[0], 0) + g.amps[1] * Developer.valueNoise(x / g.cells[1], y / g.cells[1], 5)
    }

    private fun check(name: String, src: FloatArray, n: Int, side: Int, g: PreviewGrain, colour: Boolean, tol: Float) {
        val (a, m) = shrink(src, n, photo.toFloat() / side)
        val (sp, cp) = stats(a, m); val (sg, cg) = stats(drawn(g, m, colour), m)
        println("GRAIN $name colour=$colour photo %.4f alike %.2f, viewfinder %.4f alike %.2f".format(sp, cp, sg, cg))
        assertEquals("$name strength", 1f, sg / sp, tol)
        assertEquals("$name softness", cp, cg, 0.1f)
    }

    @Test fun fastGrainMatchesTheShrunkPhoto() {
        val n = 1000; val norm = LookProcessor.GRAIN_NORM_CPU
        for (gs in Recipe.GRAIN_SIZES) for (side in intArrayOf(720, 1080, 1440)) {
            val cell = photo / Look.GRAIN_CELLS * gs; val c2 = cell * Look.GRAIN_CLUMP_SIZE
            val lum = FloatArray(n * n) { norm * (Developer.valueNoise(it % n / cell, it / n / cell, 1) + Look.GRAIN_CLUMP_W * Developer.valueNoise(it % n / c2, it / n / c2, 6)) }
            val g = PreviewGrain.fast(side, gs)
            check("fast $gs on $side", lum, n, side, g, false, 0.08f)
            if (side == 1080) check("fast $gs on $side", FloatArray(n * n) { norm * Look.GRAIN_CHROMA * Developer.valueNoise(it % n / cell, it / n / cell, 18) }, n, side, g, true, 0.08f)
        }
    }

    @Test fun crystalGrainMatchesTheShrunkPhoto() {
        val n = 800; val um = 24000f / photo
        for ((type, d) in listOf(Emulsion.TABULAR to 1.1f, Emulsion.TABULAR to 2f, Emulsion.CUBIC_BW to 1.5f)) for (gs in Recipe.GRAIN_SIZES) {
            val bw = type == Emulsion.CUBIC_BW
            val e = Emulsion(d, um, gs, if (bw) 0f else Emulsion.CHROMA, 11, false, 1f, type)
            val dev = FloatArray(3 * n * n)
            e.render(FloatArray(3 * n * n) { 0.5f }, n, 0, n, 0, n, dev)
            // Relative to the strength the look asks for (Emulsion.forLook).
            val mixVar = if (bw) 1f else 1f / 3f + Emulsion.CHROMA * Emulsion.CHROMA * 2f / 3f
            val ref = e.sigma(1, 0.5f) * sqrt(mixVar)
            val lum = FloatArray(n * n) { (dev[it * 3] + dev[it * 3 + 1] + dev[it * 3 + 2]) / 3f / ref }
            check("${type.id} $d µm ×$gs", lum, n, 1080, PreviewGrain.crystals(1080, e), false, 0.15f)
        }
    }

    @Test fun neverStrongerThanThePhoto() {
        for (gs in Recipe.GRAIN_SIZES) for (side in intArrayOf(480, 1080, 1440, 2160)) {
            val g = PreviewGrain.fast(side, gs)
            assertTrue(sqrt(g.amps.sumOf { (it * it).toDouble() }) * Emulsion.VN_SD <= 1.0)
        }
    }
}
