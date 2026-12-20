package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.hypot
import kotlin.math.pow

/**
 * 1.4.4: renders every look (built-in stocks and the packs) through the current development on a synthetic chart
 * (grey ramp −7…+3 stops, 18 ColorChecker colours) and writes the measurements to build/lookaudit.tsv.
 */
class LookAudit144Test {
    private fun res(n: String) = javaClass.classLoader!!.getResource("packs/$n")!!.readText()
    private val luts = HashMap<String, Lut>()
    private fun lut(id: String) = luts.getOrPut(id) { File("src/main/assets/" + Luts.assetPath(id, false, Luts.FINISH_SCAN)).inputStream().use { Lut.parseBin(it) } }

    companion object {
        const val P = 8
        val STOPS = (-7..3).toList()
        val CC = arrayOf(
            intArrayOf(115, 82, 68), intArrayOf(194, 150, 130), intArrayOf(98, 122, 157), intArrayOf(87, 108, 67),
            intArrayOf(133, 128, 177), intArrayOf(103, 189, 170), intArrayOf(214, 126, 44), intArrayOf(80, 91, 166),
            intArrayOf(193, 90, 99), intArrayOf(94, 60, 108), intArrayOf(157, 188, 64), intArrayOf(224, 163, 46),
            intArrayOf(56, 61, 150), intArrayOf(70, 148, 73), intArrayOf(175, 54, 60), intArrayOf(231, 199, 31),
            intArrayOf(187, 86, 149), intArrayOf(8, 133, 161),
        )
        const val SCALE = 8f
        fun lin(c: Float) = if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
        fun enc(l: Float): Int {
            val v = l.coerceIn(0f, 1f)
            val e = if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f
            return Math.round(e * 255f).coerceIn(0, 255)
        }
        fun lab(r: Float, g: Float, b: Float): FloatArray {
            val R = lin(r); val G = lin(g); val B = lin(b)
            val x = (0.4124f * R + 0.3576f * G + 0.1805f * B) / 0.95047f
            val y = 0.2126f * R + 0.7152f * G + 0.0722f * B
            val z = (0.0193f * R + 0.1192f * G + 0.9505f * B) / 1.08883f
            fun f(t: Float) = if (t > 0.008856f) cbrt(t) else 7.787f * t + 16f / 116f
            return floatArrayOf(116f * f(y) - 16f, 500f * (f(x) - f(y)), 200f * (f(y) - f(z)))
        }
    }

    /** Patches: grey stops first, then the colours. Returns the mean output (0..1 sRGB) of each patch. */
    private fun render(r: Recipe): Array<FloatArray> = runBlocking {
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
        Array(n) { i ->
            val s = FloatArray(3)
            for (y in 2 until h - 2) for (x in 2 until P - 2) {
                val p = px[y * w + i * P + x]
                s[0] += ((p shr 16) and 0xFF) / 255f; s[1] += ((p shr 8) and 0xFF) / 255f; s[2] += (p and 0xFF) / 255f
            }
            val k = ((h - 4) * (P - 4)).toFloat()
            floatArrayOf(s[0] / k, s[1] / k, s[2] / k)
        }
    }

    @Test fun audit() {
        val sets = mutableListOf<Triple<String, String, Recipe>>()
        for (e in LookLibrary.FILM_LOOKS) sets += Triple("builtin", e.name, e.recipe)
        for (f in listOf("Safelight-film-pack-2.txt", "Safelight-Leica-looks-v2.txt", "Safelight-Leica-looks-v3.txt", "Safelight-film-pack-3.txt")) {
            val p = Recipe.parseShareCodes(res(f))
            for ((name, r) in p.looks) sets += Triple(f.removeSuffix(".txt"), name, r)
        }
        val extra = System.getProperty("lookaudit.codes") ?: System.getenv("LOOKAUDIT_CODES")
        if (extra != null && File(extra).exists()) {
            val p = Recipe.parseShareCodes(File(extra).readText())
            for ((name, r) in p.looks) sets += Triple("candidate", name, r)
        }
        val ref = HashMap<String, Array<FloatArray>>()
        val out = StringBuilder("set\tlook\tbase\tLblack\tLmid\tLwhite\tcast-3\tcastMid\tcast+2\tchroma\tchromaRatio\tdE\tskinHue\tclip\tcode\n")
        for ((set, name, r) in sets) {
            val m = render(r)
            val plain = ref.getOrPut(r.base) { render(Recipe(base = r.base)) }
            val labs = m.map { lab(it[0], it[1], it[2]) }
            val pl = plain.map { lab(it[0], it[1], it[2]) }
            val g = STOPS.size
            fun cast(i: Int) = labs[i].let { "%.1f/%.1f".format(it[1], it[2]) }
            val col = (g until labs.size)
            val chroma = col.map { hypot(labs[it][1], labs[it][2]) }.average()
            val chromaP = col.map { hypot(pl[it][1], pl[it][2]) }.average()
            val dE = col.map { val a = labs[it]; val b = pl[it]; hypot(hypot(a[0] - b[0], a[1] - b[1]), a[2] - b[2]) }.average()
            val skin = labs[g + 1].let { Math.toDegrees(atan2(it[2], it[1]).toDouble()) }
            val clip = col.count { i -> m[i].any { it > 0.995f } || m[i].any { it < 0.005f } }
            val nums = "%.1f\t%.1f\t%.1f".format(labs[0][0], labs[7][0], labs[10][0])
            val nums2 = "%.1f\t%.2f\t%.1f\t%.0f".format(chroma, if (chromaP > 0.5) chroma / chromaP else 0.0, dE, skin)
            out.append("$set\t$name\t${r.base}\t$nums\t${cast(4)}\t${cast(7)}\t${cast(9)}\t$nums2\t$clip\t${Recipe.shareCode(name, r)}\n")
        }
        File("build/lookaudit.tsv").writeText(out.toString())
    }

    private fun lstar(r: Recipe, i: Int) = render(r)[i].let { lab(it[0], it[1], it[2])[0] }

    /** Push/pull keeps the metered mid-grey (the push is in the exposure index); pull keeps a white. */
    @Test fun pushKeepsMidGrey() {
        for (b in listOf("portra800", "ektar100", "provia100f", "doublex")) {
            val mid = lstar(Recipe(base = b), 7)
            for (pu in listOf(-1, 1, 2)) assertEquals("$b push $pu", mid, lstar(Recipe(base = b, push = pu), 7), 2.5f)
            assertTrue("$b pull white", lstar(Recipe(base = b, push = -1), 10) > 88f)
        }
    }

    /** Highlight protection keeps black where the film puts it and mid-grey where it was. */
    @Test fun protectKeepsBlackAndMid() {
        for (b in listOf("portra160", "vision250d", "velvia100", "doublex")) for (p in 1..2) {
            val r = Recipe(base = b, protect = p); val o = Recipe(base = b)
            assertTrue("$b protect $p black", lstar(r, 0) < lstar(o, 0) + 3f)
            assertEquals("$b protect $p mid", lstar(o, 7), lstar(r, 7), 2.5f)  // 1.5.4: 2 → 2.5 (film saturation ×0.9 moved Vision3 250D by 0.04)
            assertTrue("$b protect $p white", lstar(r, 10) < lstar(o, 10) + 3f)
        }
    }

    /** Every shipped look lands in a sane range on the current engine (built-ins, film pack 3, Leica v3). */
    @Test fun shippedLooksAreSane() {
        val looks = LookLibrary.FILM_LOOKS.map { it.name to it.recipe } +
            Recipe.parseShareCodes(res("Safelight-film-pack-3.txt")).looks + Recipe.parseShareCodes(res("Safelight-Leica-looks-v3.txt")).looks + Recipe.parseShareCodes(res("Safelight-film-pack-4.txt")).looks
        for ((name, r) in looks) {
            val m = render(r).map { lab(it[0], it[1], it[2])[0] }
            assertTrue("$name black ${m[0]}", m[0] < 12.5f)
            assertTrue("$name mid ${m[7]}", m[7] in 45f..59f)
            assertTrue("$name white ${m[10]}", m[10] > 89f)
        }
    }

    /** 1.4.8: for each pack look, the plain stock that renders closest to it (colour patches and grey ramp, mean ΔE). */
    @Test fun nearestStock() {
        if (System.getenv("LOOKAUDIT_NEAREST") == null) return
        val plain = FILM_BASES.associate { b -> b.id to render(Recipe(base = b.id)).map { lab(it[0], it[1], it[2]) } }
        val out = StringBuilder("look\tbase\tdE(base)\tnearest\tdE(nearest)\n")
        for (f in listOf("Safelight-film-pack-3.txt", "Safelight-Leica-looks-v3.txt")) for ((name, r) in Recipe.parseShareCodes(res(f)).looks) {
            val m = render(r).map { lab(it[0], it[1], it[2]) }
            fun d(id: String) = m.indices.map { i -> val a = m[i]; val b = plain.getValue(id)[i]; hypot(hypot(a[0] - b[0], a[1] - b[1]), a[2] - b[2]) }.average()
            val best = plain.keys.minBy { d(it) }
            out.append("$name\t${r.base}\t%.1f\t$best\t%.1f\n".format(d(r.base), d(best)))
        }
        File("build/nearest.tsv").writeText(out.toString())
    }

    /**
     * 1.4.8: refit a look onto another base: coordinate descent over push, print filtration, contrast, shadows,
     * highlights, saturation, warmth, tint (mix, toning, fade, grain kept) to the look's current rendering.
     * LOOKAUDIT_REFIT = "name>base,name>base"; writes build/refit.tsv.
     */
    @Test fun refit() {
        val spec = System.getenv("LOOKAUDIT_REFIT") ?: return
        val looks = (Recipe.parseShareCodes(res("Safelight-film-pack-3.txt")).looks + Recipe.parseShareCodes(res("Safelight-Leica-looks-v3.txt")).looks).toMap()
        val out = StringBuilder()
        for (job in spec.split(",")) {
            val (name, base) = job.split(">")
            val key = looks.keys.first { it == name || it.endsWith(" " + name) }
            val r0 = looks.getValue(key)
            val target = render(r0).map { lab(it[0], it[1], it[2]) }
            fun cost(r: Recipe): Double {
                val m = render(r).map { lab(it[0], it[1], it[2]) }
                val de = m.indices.map { i -> val a = m[i]; val b = target[i]; hypot(hypot(a[0] - b[0], a[1] - b[1]), a[2] - b[2]).toDouble() }.average()
                // Prefer film controls: a small price for each digital step.
                val dig = kotlin.math.abs(r.contrast) + kotlin.math.abs(r.shadows) + kotlin.math.abs(r.highlights) + kotlin.math.abs(r.saturation) + kotlin.math.abs(r.warmth) + kotlin.math.abs(r.tint)
                return de + 0.08 * dig
            }
            data class P(val get: (Recipe) -> Int, val set: (Recipe, Int) -> Recipe, val lo: Int, val hi: Int)
            val ps = listOf(
                P({ it.push }, { r, v -> r.copy(push = v) }, -2, 2), P({ it.printWarmth }, { r, v -> r.copy(printWarmth = v) }, -6, 6),
                P({ it.printTint }, { r, v -> r.copy(printTint = v) }, -6, 6), P({ it.contrast }, { r, v -> r.copy(contrast = v) }, -3, 5),
                P({ it.shadows }, { r, v -> r.copy(shadows = v) }, -4, 4), P({ it.highlights }, { r, v -> r.copy(highlights = v) }, -3, 3),
                P({ it.saturation }, { r, v -> r.copy(saturation = v) }, -5, 3), P({ it.warmth }, { r, v -> r.copy(warmth = v) }, -4, 4),
                P({ it.tint }, { r, v -> r.copy(tint = v) }, -4, 4))
            var best = r0.copy(base = base); var bc = cost(best)
            var improved = true; var rounds = 0
            while (improved && rounds < 6) {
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
            val m = render(best).map { lab(it[0], it[1], it[2]) }
            val de = m.indices.map { i -> val a = m[i]; val b = target[i]; hypot(hypot(a[0] - b[0], a[1] - b[1]), a[2] - b[2]).toDouble() }.average()
            out.append("$name\t$base\t%.2f\t${Recipe.shareCode(name, best)}\n".format(de))
        }
        File("build/refit.tsv").writeText(out.toString())
    }
}
