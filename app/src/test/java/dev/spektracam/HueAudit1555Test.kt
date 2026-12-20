package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.pow

/** 1.5.55: hue/chroma of the 18 ColorChecker colours through No look and every stock (both finishes) → build/hueaudit.tsv. */
class HueAudit1555Test {
    private val P = 8
    private val SCALE = 8f
    private var faithful = false
    private fun lut(id: String, fin: String): Lut = if (id == "neutral") BaseLuts.generate("neutral", false)
        else File("src/main/assets/" + Luts.assetPath(id, false, fin)).inputStream().use { Lut.parseBin(it) }

    private fun render(r: Recipe, fin: String): List<FloatArray> = runBlocking {
        val cc = LookAudit144Test.CC; val n = cc.size
        val w = n * P; val h = P
        val px = IntArray(w * h)
        for (i in 0 until n) {
            val rgb = cc[i].map { LookAudit144Test.enc(LookAudit144Test.lin(it / 255f) / SCALE) }
            val p = (0xFF shl 24) or (rgb[0] shl 16) or (rgb[1] shl 8) or rgb[2]
            for (y in 0 until h) for (x in 0 until P) px[y * w + i * P + x] = p
        }
        val rec = r.copy(grain = 0, halation = 0, vignette = 0)
        FilmHues.mode = if (faithful) FilmHues.FAITHFUL else FilmHues.FILM
        val lk = rec.toLook(0f)
        FilmHues.mode = FilmHues.FILM
        Developer.processPixels(px, w, h, lut(rec.base, fin), lk, 1, gainOverride = SCALE)
        List(n) { i ->
            val s = FloatArray(3)
            for (y in 2 until h - 2) for (x in 2 until P - 2) { val p = px[y * w + i * P + x]
                s[0] += ((p shr 16) and 0xFF) / 255f; s[1] += ((p shr 8) and 0xFF) / 255f; s[2] += (p and 0xFF) / 255f }
            val k = ((h - 4) * (P - 4)).toFloat()
            LookAudit144Test.lab(s[0] / k, s[1] / k, s[2] / k)
        }
    }

    @Test fun audit() {
        val names = listOf("dark skin", "light skin", "blue sky", "foliage", "blue flower", "bluish green", "orange", "purplish blue",
            "moderate red", "purple", "yellow green", "orange yellow", "blue", "green", "red", "yellow", "magenta", "cyan")
        val ref = LookAudit144Test.CC.map { LookAudit144Test.lab(it[0] / 255f, it[1] / 255f, it[2] / 255f) }
        fun hue(l: FloatArray) = Math.toDegrees(atan2(l[2], l[1]).toDouble())
        fun dh(a: Double, b: Double) = ((a - b + 540.0) % 360.0) - 180.0
        val sb = StringBuilder("finish\tlook\t" + names.joinToString("\t") + "\tmeanAbsDh\n")
        sb.append("ref\tinput hue\t" + ref.joinToString("\t") { "%.0f".format(hue(it)) } + "\t\n")
        val looks = listOf("No look" to Recipe(base = "neutral")) + LookLibrary.FILM_LOOKS.map { it.name to it.recipe }
        for (fai in listOf(false, true)) for (fin in listOf(Luts.FINISH_SCAN, Luts.FINISH_PRINT)) for ((name, r) in looks) {
            faithful = fai
            if ((fin == Luts.FINISH_PRINT || fai) && r.base == "neutral") continue
            val out = try { render(r, fin) } catch (e: Exception) { continue }
            val d = out.indices.map { dh(hue(out[it]), hue(ref[it])) }
            val c = out.indices.map { hypot(out[it][1], out[it][2]) / hypot(ref[it][1], ref[it][2]) }
            sb.append((if (fai) "F-" else "") + "$fin\t$name\t" + d.indices.joinToString("\t") { "%+.0f/%.2f".format(d[it], c[it]) } + "\t%.1f\n".format(d.map { kotlin.math.abs(it) }.average()))
        }
        File("build/hueaudit.tsv").writeText(sb.toString())
    }
}
