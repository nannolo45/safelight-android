package dev.spektracam

import dev.spektracam.LookAudit144Test.Companion.CC
import dev.spektracam.LookAudit144Test.Companion.P
import dev.spektracam.LookAudit144Test.Companion.SCALE
import dev.spektracam.LookAudit144Test.Companion.STOPS
import dev.spektracam.LookAudit144Test.Companion.enc
import dev.spektracam.LookAudit144Test.Companion.lab
import dev.spektracam.LookAudit144Test.Companion.lin
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File
import kotlin.math.hypot
import kotlin.math.pow

/**
 * 1.5.2: looks from t3mujinpack (MIT, github.com/t3mujin/t3mujinpack). Its HaldCLUTs are display-space filters, so
 * they aren't used as such: the difference between two of its stocks (e.g. Agfa Vista 200 − Kodak Gold 200, per chart
 * patch in Lab, from tools/t3mujin/deltas.py) is added to our film engine's rendering of the matching stock, and a
 * recipe on our engine is fitted to that (film controls first). T3M_JOBS = the deltas TSV; writes build/t3m.tsv.
 */
class T3mujinFit152Test {
    private val luts = HashMap<String, Lut>()
    private fun lut(id: String) = luts.getOrPut(id) { File("src/main/assets/" + Luts.assetPath(id, false, Luts.FINISH_SCAN)).inputStream().use { Lut.parseBin(it) } }

    private fun render(r: Recipe): List<FloatArray> = runBlocking {
        val n = STOPS.size + CC.size
        val w = n * P; val h = P
        val px = IntArray(w * h)
        for (i in 0 until n) {
            val rgb = if (i < STOPS.size) { val v = enc(0.18f * 2f.pow(STOPS[i]) / SCALE); intArrayOf(v, v, v) }
            else CC[i - STOPS.size].map { enc(lin(it / 255f) / SCALE) }.toIntArray()
            val p = (0xFF shl 24) or (rgb[0] shl 16) or (rgb[1] shl 8) or rgb[2]
            for (y in 0 until h) for (x in 0 until P) px[y * w + i * P + x] = p
        }
        val rec = r.copy(grain = 0, halation = 0, vignette = 0)
        Developer.processPixels(px, w, h, lut(rec.base), rec.toLook(0f), 1, gainOverride = SCALE)
        List(n) { i ->
            val s = FloatArray(3)
            for (y in 2 until h - 2) for (x in 2 until P - 2) {
                val p = px[y * w + i * P + x]
                s[0] += ((p shr 16) and 0xFF) / 255f; s[1] += ((p shr 8) and 0xFF) / 255f; s[2] += (p and 0xFF) / 255f
            }
            val k = ((h - 4) * (P - 4)).toFloat()
            lab(s[0] / k, s[1] / k, s[2] / k)
        }
    }

    private fun de(m: List<FloatArray>, t: List<FloatArray>, bw: Boolean) = m.indices.map { i ->
        val a = m[i]; val b = t[i]
        (if (bw) kotlin.math.abs(a[0] - b[0]) else hypot(hypot(a[0] - b[0], a[1] - b[1]), a[2] - b[2])).toDouble()
    }.average()

    @Test fun fit() {
        val jobs = System.getenv("T3M_JOBS") ?: return
        val starts = System.getenv("T3M_STARTS")?.let { File(it).readLines().associate { l -> l.substringBefore('\t') to l.substringAfter('\t', "") } } ?: emptyMap()
        val out = StringBuilder()
        for (line in File(jobs).readLines()) {
            if (line.isBlank()) continue
            val (name, base, ref, ds) = line.split('\t')
            val bw = base in BW_STOCKS
            val delta = ds.split(';').map { t -> t.split(',').map { it.toFloat() } }
            val target = render(Recipe(base = ref)).mapIndexed { i, l ->
                // Grey stops over the display's white say nothing (the filter's input was clipped there).
                if (i < STOPS.size && STOPS[i] > 1) l else floatArrayOf(l[0] + delta[i][0], l[1] + delta[i][1], l[2] + delta[i][2])
            }
            val start = starts[name]?.takeIf { it.isNotBlank() }?.let { Recipe.decode(it) } ?: Recipe(base = base)
            fun cost(r: Recipe): Double {
                val dig = kotlin.math.abs(r.contrast) + kotlin.math.abs(r.shadows) + kotlin.math.abs(r.highlights) + kotlin.math.abs(r.saturation) + kotlin.math.abs(r.warmth) + kotlin.math.abs(r.tint)
                return de(render(r), target, bw) + 0.08 * dig
            }
            data class Pm(val get: (Recipe) -> Int, val set: (Recipe, Int) -> Recipe, val lo: Int, val hi: Int)
            val ps = mutableListOf(
                Pm({ it.push }, { r, v -> r.copy(push = v) }, -2, 2),
                Pm({ it.contrast }, { r, v -> r.copy(contrast = v) }, -3, 5),
                Pm({ it.shadows }, { r, v -> r.copy(shadows = v) }, -4, 4), Pm({ it.highlights }, { r, v -> r.copy(highlights = v) }, -3, 3))
            if (!bw) ps += listOf(
                Pm({ it.printWarmth }, { r, v -> r.copy(printWarmth = v) }, -6, 6), Pm({ it.printTint }, { r, v -> r.copy(printTint = v) }, -6, 6),
                Pm({ it.saturation }, { r, v -> r.copy(saturation = v) }, -5, 3), Pm({ it.warmth }, { r, v -> r.copy(warmth = v) }, -4, 4),
                Pm({ it.tint }, { r, v -> r.copy(tint = v) }, -4, 4))
            var best = start; var bc = cost(best)
            val d0 = de(render(start), target, bw)
            var improved = true; var rounds = 0
            while (improved && rounds < 8) {
                improved = false; rounds++
                for (p in ps) for (dv in listOf(-1, 1)) {
                    while (true) {
                        val v = p.get(best) + dv
                        if (v < p.lo || v > p.hi) break
                        val c = p.set(best, v); val cc = cost(c)
                        if (cc < bc - 1e-4) { best = c; bc = cc; improved = true } else break
                    }
                }
            }
            out.append("$name\t%.2f\t%.2f\t${best.encode()}\n".format(d0, de(render(best), target, bw)))
        }
        File("build/t3m.tsv").writeText(out.toString())
    }
}
