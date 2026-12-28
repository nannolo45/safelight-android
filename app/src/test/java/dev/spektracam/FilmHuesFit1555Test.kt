package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * 1.5.55: fits FilmHues.FITTED (FIT_HUES=1 → build/filmhues.txt) and checks that the shipped corrections take most of
 * each stock's hue error away without changing its greys.
 */
class FilmHuesFit1555Test {
    private val P = 6
    private val SCALE = 8f
    private fun lut(id: String) = File("src/main/assets/" + Luts.assetPath(id, false, Luts.FINISH_SCAN)).inputStream().use { Lut.parseBin(it) }
    private val ref = LookAudit144Test.CC.map { LookAudit144Test.lab(it[0] / 255f, it[1] / 255f, it[2] / 255f) }
    /** Patches: the 18 colours at metered exposure, the same a stop under and over, and 3 greys. */
    private val inputs: List<FloatArray> = run {
        val l = ArrayList<FloatArray>()
        for (k in listOf(1f, 0.5f, 2f)) for (c in LookAudit144Test.CC) l += FloatArray(3) { LookAudit144Test.lin(c[it] / 255f) * k }
        for (g in listOf(0.05f, 0.18f, 0.6f)) l += floatArrayOf(g, g, g)
        l
    }

    private fun render(l: Lut, base: String, fix: FloatArray?): List<FloatArray> = runBlocking {
        val n = inputs.size; val w = n * P; val h = P
        val px = IntArray(w * h)
        for (i in 0 until n) {
            val rgb = inputs[i].map { LookAudit144Test.enc(it / SCALE) }
            val p = (0xFF shl 24) or (rgb[0] shl 16) or (rgb[1] shl 8) or rgb[2]
            for (y in 0 until h) for (x in 0 until P) px[y * w + i * P + x] = p
        }
        val lk0 = GlobalLook.apply(Recipe(base = base, grain = 0, halation = 0).ownLook(0f), true)
        val lk = if (fix == null) lk0 else lk0.copy(mixHue = fix.toList())
        Developer.processPixels(px, w, h, l, lk, 1, gainOverride = SCALE)
        List(n) { i -> val p = px[(h / 2) * w + i * P + P / 2]
            LookAudit144Test.lab(((p shr 16) and 0xFF) / 255f, ((p shr 8) and 0xFF) / 255f, (p and 0xFF) / 255f) }
    }

    private fun hue(l: FloatArray) = atan2(l[2], l[1])
    private fun mat(p: DoubleArray) = FloatArray(12) { p[it].toFloat().coerceIn(-1f, 1f) }

    /** Error against the scene's hue, at the film's own chroma and lightness. */
    private fun cost(out: List<FloatArray>, own: List<FloatArray>): Double {
        var c = 0.0
        val nc = LookAudit144Test.CC.size
        for (i in 0 until 3 * nc) {
            val r = ref[i % nc]; val o = own[i]; val x = out[i]
            val c0 = hypot(o[1], o[2]); val h = hue(r)
            val ta = c0 * cos(h); val tb = c0 * sin(h)
            c += (x[1] - ta) * (x[1] - ta) + (x[2] - tb) * (x[2] - tb) + 0.5 * (x[0] - o[0]) * (x[0] - o[0])
        }
        for (i in 3 * nc until out.size) c += 4.0 * (out[i][1] * out[i][1] + out[i][2] * out[i][2])
        return c / out.size
    }

    private fun resid(out: List<FloatArray>, own: List<FloatArray>, q: DoubleArray): DoubleArray {
        val nc = LookAudit144Test.CC.size
        val r = ArrayList<Double>()
        for (i in 0 until 3 * nc) {
            val rf = ref[i % nc]; val o = own[i]; val x = out[i]
            val c0 = hypot(o[1], o[2]); val h = hue(rf)
            // Reds, magenta and skin count double (Tom: reds turned orange).
            val wt = if ((i % nc) in setOf(1, 8, 14, 16)) 2.0 else 1.0
            r += wt * (x[1] - c0 * cos(h)); r += wt * (x[2] - c0 * sin(h))
        }
        for (v in q) r += 3.0 * v   // keep the corrections small (±1 = 30°)
        return r.toDoubleArray()
    }

    private fun lm(l: Lut, id: String, own: List<FloatArray>): DoubleArray {
        var p = DoubleArray(12); var lambda = 1.0
        var r = resid(render(l, id, mat(p)), own, p); var e = r.sumOf { it * it }
        repeat(25) {
            val h = 0.02
            val jac = Array(12) { k -> val q = p.copyOf(); q[k] += h; val rk = resid(render(l, id, mat(q)), own, q); DoubleArray(r.size) { (rk[it] - r[it]) / h } }
            val a = Array(12) { i -> DoubleArray(12) { j -> var s = 0.0; for (t in r.indices) s += jac[i][t] * jac[j][t]; s } }
            val g = DoubleArray(12) { i -> var s = 0.0; for (t in r.indices) s += jac[i][t] * r[t]; s }
            var improved = false
            for (tries in 0 until 6) {
                val m = Array(12) { i -> DoubleArray(13) { j -> if (j < 12) a[i][j] + (if (i == j) lambda * (1.0 + a[i][i]) else 0.0) else -g[i] } }
                for (c in 0 until 12) { val piv = (c until 12).maxByOrNull { kotlin.math.abs(m[it][c]) }!!; val tmp = m[c]; m[c] = m[piv]; m[piv] = tmp
                    for (rr in 0 until 12) if (rr != c) { val f = m[rr][c] / m[c][c]; for (cc in c until 13) m[rr][cc] -= f * m[c][cc] } }
                val d = DoubleArray(12) { m[it][12] / m[it][it] }
                val q = DoubleArray(12) { (p[it] + d[it]).coerceIn(-1.0, 1.0) }
                val rq = resid(render(l, id, mat(q)), own, q); val eq = rq.sumOf { it * it }
                if (eq < e) { p = q; r = rq; e = eq; lambda *= 0.3; improved = true; break } else lambda *= 4.0
            }
            if (!improved) return p
        }
        return p
    }

    private fun meanDh(out: List<FloatArray>): Double {
        val nc = LookAudit144Test.CC.size
        return (0 until nc).map { val d = Math.toDegrees((hue(out[it]) - hue(ref[it])).toDouble()); kotlin.math.abs(((d + 540) % 360) - 180) }.average()
    }

    private fun nelderMead(f: (DoubleArray) -> Double, n: Int, step: Double, iters: Int): DoubleArray {
        val pts = Array(n + 1) { i -> DoubleArray(n).also { if (i > 0) it[i - 1] = step } }
        val vals = DoubleArray(n + 1) { f(pts[it]) }
        repeat(iters) {
            val idx = (0..n).sortedBy { vals[it] }
            val best = idx[0]; val worst = idx[n]; val second = idx[n - 1]
            val cen = DoubleArray(n); for (i in idx.dropLast(1)) for (k in 0 until n) cen[k] += pts[i][k] / n
            fun at(t: Double) = DoubleArray(n) { cen[it] + t * (pts[worst][it] - cen[it]) }
            val xr = at(-1.0); val fr = f(xr)
            if (fr < vals[best]) { val xe = at(-2.0); val fe = f(xe); if (fe < fr) { pts[worst] = xe; vals[worst] = fe } else { pts[worst] = xr; vals[worst] = fr } }
            else if (fr < vals[second]) { pts[worst] = xr; vals[worst] = fr }
            else { val xc = at(0.5); val fc = f(xc)
                if (fc < vals[worst]) { pts[worst] = xc; vals[worst] = fc }
                else for (i in 0..n) if (i != best) { for (k in 0 until n) pts[i][k] = pts[best][k] + 0.5 * (pts[i][k] - pts[best][k]); vals[i] = f(pts[i]) } }
        }
        return pts[(0..n).minByOrNull { vals[it] }!!]
    }

    private val stocks get() = LookLibrary.FILM_LOOKS.map { it.recipe.base }.distinct()

    @Test fun fit() {
        org.junit.Assume.assumeTrue(System.getenv("FIT_HUES") != null)
        val sb = StringBuilder()
        val only = System.getenv("FIT_HUES")!!.split(',')   // stock ids, or 1 for all
        for (id in stocks.filter { only == listOf("1") || it in only }) {
            val l = lut(id)
            val own = render(l, id, null)
            if (own.take(18).map { hypot(it[1], it[2]) }.average() < 5.0) continue   // black and white
            val p = lm(l, id, own)
            val m = mat(p)
            val after = render(l, id, m)
            println("$id dh %.1f → %.1f".format(meanDh(own), meanDh(after)))
            sb.append("        \"$id\" to floatArrayOf(${m.joinToString(", ") { "%.3ff".format(java.util.Locale.US, it) }}),  // dh %.1f° → %.1f°\n".format(java.util.Locale.US, meanDh(own), meanDh(after)))
        }
        File("build/filmhues.txt").writeText(sb.toString())
    }

    @Test fun shippedMatricesHelpAndKeepGreys() {
        for ((id, m) in FilmHues.FITTED) {
            val l = lut(id)
            val own = render(l, id, null); val fixed = render(l, id, m)
            assertTrue("$id ${meanDh(own)} → ${meanDh(fixed)}", meanDh(fixed) < meanDh(own) * 0.75)
            for (i in inputs.size - 3 until inputs.size) assertTrue("$id grey moved", hypot(fixed[i][1] - own[i][1], fixed[i][2] - own[i][2]) < 1.5 && kotlin.math.abs(fixed[i][0] - own[i][0]) < 1.0)
        }
    }
}
