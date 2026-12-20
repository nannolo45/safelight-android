package dev.spektracam

import org.junit.Assume
import org.junit.Test
import java.io.File

class TrainingProbeTest {
    private fun copy(src: File, names: List<String>): File {
        val d = kotlin.io.path.createTempDirectory("tp").toFile()
        for (n in names) for (ext in listOf(".txt", ".pair")) File(src, n + ext).copyTo(File(d, n + ext))
        return d
    }

    @Test fun probe() {
        val root = System.getenv("TRAIN_DIR"); Assume.assumeTrue(root != null)
        for (cam in listOf("caln7_back", "caln7_front")) {
            val src = File(root, cam)
            val all = src.listFiles { f -> f.name.endsWith(".txt") }!!.map { it.name.removeSuffix(".txt") }.sorted()
            val work = copy(src, all)
            val set = CalibrationSet(work)
            val (cal, st) = set.train()
            println("== $cam: " + st.lines().joinToString(" | "))
            val on = set.list().filter { it.enabled }.sortedBy { it.taken }
            for (e in set.list().sortedBy { it.taken }) println("  ${e.name} iso ${e.iso} ev ${"%.1f".format(e.ev)} on ${e.enabled} auto ${e.auto} err ${"%.1f".format(e.err)} ori ${e.ori} wbr ${e.wbr}")
            println("  curve " + cal.curve.joinToString(",") { "%.2f".format(it) } + "  matrix " + cal.matrix.joinToString(",") { "%.2f".format(it) })
            val names = on.map { it.name }
            fun fitOf(ns: List<String>) = CalibrationSet(copy(src, ns)).fitAll()
            val full = fitOf(names)
            // newest-3 hold out, greys vs colours
            val newest = on.sortedByDescending { it.taken }.drop(3).map { it.name }
            val b = fitOf(newest)
            val oa = FloatArray(3); val ob = FloatArray(3)
            fun lv(v: Float) = Lut.srgbEncode(v.coerceIn(0f, 1f)) * 255f
            val sb = StringBuilder("  newest-3 greys:")
            for (k in 3..14) { val v = Lut.srgbDecode(k / 16f); val e = Lut.srgbEncode(v); full.apply(v, v, v, e, e, e, oa); b.apply(v, v, v, e, e, e, ob)
                sb.append(" " + (0..2).joinToString("/") { "%.0f".format(lv(oa[it]) - lv(ob[it])) }) }
            println(sb)
            // leave-one-out
            for (n in names) println("  without $n: ${"%.1f".format(CalibrationSet.difference(full, fitOf(names - n)))}")
            // random leave-3-out
            val rnd = java.util.Random(1); val ds = ArrayList<Float>()
            repeat(30) { val drop = names.shuffled(rnd).take(3); ds += CalibrationSet.difference(full, fitOf(names - drop.toSet())) }
            ds.sort(); println("  random leave-3-out: median ${"%.1f".format(ds[ds.size / 2])} max ${"%.1f".format(ds.last())} min ${"%.1f".format(ds.first())}")
            // half splits
            val hs = ArrayList<Float>()
            repeat(20) { val sh = names.shuffled(rnd); val a = sh.take(sh.size / 2); hs += CalibrationSet.difference(fitOf(a), fitOf(sh - a.toSet())) }
            hs.sort(); println("  half vs half: median ${"%.1f".format(hs[hs.size / 2])}")
        }
    }
}
