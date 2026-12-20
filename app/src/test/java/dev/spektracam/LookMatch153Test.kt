package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.ln

/** 1.5.3: a look renders the metered level as bright as No look (Tom: ColorPlus needed +1⅔ EV at ISO ~5000). */
class LookMatch153Test {
    private fun lut(id: String, finish: String) = File("src/main/assets/" + Luts.assetPath(id, false, finish)).inputStream().use { Lut.parseBin(it) }

    @Test fun filmGreyMatchesNoLook() {
        val sb = StringBuilder()
        for (finish in listOf(Luts.FINISH_SCAN, Luts.FINISH_PRINT)) for (id in listOf("c200", "portra400", "ektar100", "doublex", "provia100f")) {
            val l = try { lut(id, finish) } catch (e: Exception) { continue }
            val look = Look(grain = 0f, halation = 0f)
            for (ev in listOf(8f, 4f, 1f, -2f)) {
                val lv = LookMatch.level(ev)
                val k = LookMatch.gain(l, look, lv)
                assertTrue("$id $finish ev $ev k $k", k >= 1f && k <= 2.83f)
                val p = LookProcessor(l, look, 0, 8, 8, null).also { it.clipNeutral = false; it.match = k }
                val f = FloatArray(3); p.shade(lv, lv, lv, lv, lv, lv, 0, 0, f)
                fun lin(v: Float) = if (v <= 0.04045f) v / 12.92f else Math.pow((v + 0.055) / 1.055, 2.4).toFloat()
                val y = 0.2126f * lin(f[0]) + 0.7152f * lin(f[1]) + 0.0722f * lin(f[2])
                val want = LookMatch.reference(lv)
                val stops = ln(y / want) / ln(2f)
                sb.append("$id $finish ev $ev level %.4f k %.2f (%.2f st) off %.2f st\n".format(lv, k, ln(k) / ln(2f), stops))
                if (k < 2.8f && k > 1.01f) assertEquals("$id $finish ev $ev", 0f, stops, 0.08f)
            }
        }
        System.err.println(sb)
    }

    @Test fun noLookIsUntouched() {
        val n = BaseLuts.generate("neutral", false, 17)
        assertEquals(1f, LookMatch.gain(n, Look(), 0.02f), 0f)
    }
}
