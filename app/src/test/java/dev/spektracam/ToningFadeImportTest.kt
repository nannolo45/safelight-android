package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.atan2

class ToningFadeImportTest {
    private fun luma(f: FloatArray) = 0.2126f * f[0] + 0.7152f * f[1] + 0.0722f * f[2]
    private fun tone(f: FloatArray, sh: Int, sa: Float, hh: Int, ha: Float, bal: Float = 0f) =
        Look.applyTone(f, Look.toneDir(sh), sa, Look.toneDir(hh), ha, bal)

    @Test fun roundTripKeepsNewKeys() {
        val r = Recipe(base = "gold200", toneShadowHue = 7, toneShadow = 60, toneHighHue = 2, toneHigh = 35, toneBalance = -3, fade = 40, contrast = 1)
        val enc = r.encode()
        assertTrue(enc, enc.contains("ts=7.60") && enc.contains("tl=2.35") && enc.contains("tb=-3") && enc.contains("f=40"))
        assertEquals(r, Recipe.decode(enc))
        assertEquals(r, Recipe.parseShareCode(Recipe.shareCode("X", r))!!.second)
    }

    @Test fun defaultsAreOmittedAndIdentity() {
        val enc = Recipe(base = "neutral").encode()
        assertEquals("b=neutral", enc)
        val lk = Recipe().toLook(0f)
        assertTrue(!lk.toneOn)
        assertEquals(0f, lk.fade, 0f)
    }

    @Test fun decodeClampsAndTolerates() {
        val r = Recipe.decode("b=neutral;ts=99.500;tl=x;tb=40;f=-5")!!
        assertEquals(11, r.toneShadowHue); assertEquals(100, r.toneShadow)
        assertEquals(0, r.toneHigh); assertEquals(5, r.toneBalance); assertEquals(0, r.fade)
    }

    @Test fun toneDirsAreUnitAndRedIsRed() {
        for (i in 0 until 12) { val d = Look.toneDir(i); assertEquals(1f, d[0] * d[0] + d[1] * d[1], 1e-4f) }
        val red = Look.toneDir(0)
        assertTrue(red[1] > 0.9f)   // Cr positive
        val blue = Look.toneDir(8)  // 240°
        assertTrue(blue[0] > 0.9f)
    }

    @Test fun zeroAmountIsIdentity() {
        val f = floatArrayOf(0.3f, 0.5f, 0.2f)
        tone(f, 3, 0f, 9, 0f, 2f)
        assertEquals(0.3f, f[0], 2e-6f); assertEquals(0.5f, f[1], 2e-6f); assertEquals(0.2f, f[2], 2e-6f)
    }

    @Test fun monoGreyGetsHueInShadowsAndLumaIsKept() {
        // Shadow toning towards orange-ish (index 1 = 30°): shadows warm, i.e. R > B.
        val f = floatArrayOf(0.2f, 0.2f, 0.2f)
        tone(f, 1, 1f, 8, 0f)
        assertTrue(f[0] > f[2] + 0.03f)
        assertEquals(0.2f, luma(f), 1e-4f)
        // Highlights untouched by a shadows-only tone (much weaker): bright grey stays nearly grey.
        val g = floatArrayOf(0.95f, 0.95f, 0.95f)
        tone(g, 1, 1f, 8, 0f)
        assertTrue(abs(g[0] - g[2]) < 0.01f)
        // Highlight tone towards blue (index 8) tints bright grey blue.
        val h = floatArrayOf(0.8f, 0.8f, 0.8f)
        tone(h, 1, 0f, 8, 1f)
        assertTrue(h[2] > h[0] + 0.03f)
        assertEquals(0.8f, luma(h), 1e-4f)
    }

    @Test fun balanceMovesTheSplit() {
        val a = floatArrayOf(0.5f, 0.5f, 0.5f); tone(a, 0, 1f, 8, 1f, -5f)
        val b = floatArrayOf(0.5f, 0.5f, 0.5f); tone(b, 0, 1f, 8, 1f, 5f)
        // Negative balance → more shadow (red) weight, positive → more highlight (blue) weight.
        assertTrue(a[0] - a[2] > b[0] - b[2])
    }

    @Test fun fadeMapsBlackToFloorAndWhiteStays() {
        assertEquals(0.2f, Look.applyFade(0f, 1f), 1e-6f)
        assertEquals(0.1f, Look.applyFade(0f, 0.5f), 1e-6f)
        assertEquals(1f, Look.applyFade(1f, 1f), 1e-6f)
        assertEquals(0.4f, Look.applyFade(0.4f, 0f), 0f)
        assertEquals(0.2f, Recipe(fade = 100).toLook(0f).fade * Look.FADE_MAX, 1e-6f)
    }

    private fun code(name: String, r: Recipe = Recipe(base = "neutral")) = Recipe.shareCode(name, r)

    @Test fun parseShareCodesHandlesCommentsBlanksJunkAndDuplicates() {
        val text = listOf(
            "# my looks", "", "   ",
            code("Warm"),
            "Here: " + code("Warm", Recipe(base = "gold200")) + "  ",
            "random junk line",
            "spk1:broken",
            code("Warm"),
            "#" + code("Commented"),
            code("Cool", Recipe(base = "ektar100", toneShadowHue = 8, toneShadow = 50)),
        ).joinToString("\r\n")
        val res = Recipe.parseShareCodes(text)
        assertEquals(listOf("Warm", "Warm (2)", "Warm (3)", "Cool"), res.looks.map { it.first })
        assertEquals(2, res.skipped)
        assertEquals("gold200", res.looks[1].second.base)
        assertEquals(50, res.looks[3].second.toneShadow)
    }

    @Test fun parseShareCodesAvoidsExistingNames() {
        val res = Recipe.parseShareCodes(code("Quiet") + "\n" + code("Quiet"), listOf("Quiet", "Quiet (2)"))
        assertEquals(listOf("Quiet (3)", "Quiet (4)"), res.looks.map { it.first })
        assertEquals(0, Recipe.parseShareCodes("").looks.size)
    }
}
