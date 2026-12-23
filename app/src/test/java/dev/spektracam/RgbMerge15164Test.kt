package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** 1.5.164: the merges of finished pictures (Standard camera look, lenses without RAW), on made-up phone JPEGs. */
class RgbMerge15164Test {
    private val w = 768
    private val h = 576

    /** A phone's own rendering: filmic S-curve with a shoulder, which our merges don't know. */
    private fun phoneTone(l: Float): Float {
        val c = 1f - exp(-1.9f * l)
        val e = Lut.srgbEncode(c.coerceIn(0f, 1f))
        return (e + 0.10f * sin(2f * Math.PI.toFloat() * (e - 0.5f)) * 0.5f).coerceIn(0f, 1f)
    }

    /** Room (left dark, a lit wall) with a bright window that has its own pattern, and fine texture everywhere. Linear light. */
    private fun room(x: Int, y: Int): FloatArray {
        val tex = 1f + 0.25f * sin(x * 0.55f) * sin(y * 0.43f) + 0.2f * sin((x + 2 * y) * 0.09f)
        val window = x in 470..700 && y in 90..330 && abs(x - 585) > 6
        if (window) {
            val sky = 5.5f - 3f * (y - 90) / 240f
            val hill = y > 230 + 25 * sin(x * 0.03f)
            return if (hill) floatArrayOf(1.6f * tex, 2.4f * tex, 0.9f * tex) else floatArrayOf(sky * 0.75f * (0.9f + 0.1f * tex), sky * 0.9f, sky * 1.15f)
        }
        val fall = 0.02f + 0.42f * (x / w.toFloat()).pow(1.6f)
        return if (y > 430) floatArrayOf(fall * 0.7f * tex, fall * 0.4f * tex, fall * 0.22f * tex) else floatArrayOf(fall * tex, fall * 0.92f * tex, fall * 0.8f * tex)
    }

    private fun shoot(ev: Float, dx: Int = 0, dy: Int = 0, noise: Float = 0f, seed: Long = 1, scene: (Int, Int) -> FloatArray = ::room): IntArray {
        val rnd = Random(seed); val g = 2f.pow(ev)
        return IntArray(w * h) { i ->
            val c = scene((i % w) + dx, (i / w) + dy)
            var p = 0xFF
            for (k in 0..2) {
                val l = c[k] * g + noise * sqrt(c[k] * g + 0.01f) * rnd.nextGaussian().toFloat()
                p = (p shl 8) or Math.round(phoneTone(maxOf(0f, l)) * 255f)
            }
            p
        }
    }

    /** For a look by eye (build/rgbmerge). */
    private fun png(px: IntArray, name: String) = File("build/rgbmerge").apply { mkdirs() }.resolve("$name.ppm").outputStream().buffered().use { o ->
        o.write("P6 $w $h 255\n".toByteArray()); for (p in px) { o.write(p shr 16 and 0xFF); o.write(p shr 8 and 0xFF); o.write(p and 0xFF) }
    }
    private fun lum(px: IntArray, x0: Int, y0: Int, x1: Int, y1: Int): FloatArray {
        val out = ArrayList<Float>(); for (y in y0 until y1) for (x in x0 until x1) out += RgbMerge.luma(px[y * w + x]); return out.toFloatArray()
    }
    private fun sd(v: FloatArray): Float { val m = v.average(); return sqrt(v.sumOf { (it - m) * (it - m) } / v.size).toFloat() }
    /** Largest and average difference of two pictures, in codes, away from the border. */
    private fun diff(a: IntArray, b: IntArray, m: Int = 24): Float {
        var s = 0.0; var n = 0
        for (y in m until h - m) for (x in m until w - m) for (sh in listOf(16, 8, 0)) { s += abs((a[y * w + x] shr sh and 0xFF) - (b[y * w + x] shr sh and 0xFF)); n++ }
        return (s / n).toFloat()
    }

    // ---------- HDR ----------

    private fun hdr(evs: List<Float>, shifts: List<Pair<Int, Int>> = evs.map { 0 to 0 }, scene: List<(Int, Int) -> FloatArray> = evs.map { ::room }, products: Boolean = true): RgbHdr = runBlocking {
        val px = evs.mapIndexed { i, e -> shoot(e, shifts[i].first, shifts[i].second, 0.012f, i + 1L, scene[i]) }
        val m = RgbHdr(px[0], w, h, 1e9)
        for (i in 1 until px.size) assertTrue(m.add(px[i], w, h, if (products) 1e9 * 2.0.pow(evs[i].toDouble()) else 0.0))
        m
    }

    @Test fun hdrBringsBackTheWindowAndKeepsTheRoom() = runBlocking {
        val one = shoot(0f, noise = 0.012f)
        val m = hdr(listOf(0f, -2f, 2f), listOf(0 to 0, 4 to -2, -6 to 4))
        val out = m.merged()
        png(one, "hdr-single"); png(shoot(-2f), "hdr-under"); png(shoot(2f), "hdr-over"); png(out, "hdr-merged")
        println("hdr steps ${m.gains}")
        // The sky was white; now it has its gradient, and it is still the brightest thing in the picture.
        val skyWas = lum(one, 480, 100, 570, 200); val sky = lum(out, 480, 100, 570, 200)
        val wall = lum(out, 710, 100, 760, 300)
        assertTrue("sky ${skyWas.average()} → ${sky.average()}", skyWas.average() > 0.975 && sky.average() < 0.985)
        val top = lum(out, 480, 95, 570, 110).average(); val low = lum(out, 480, 185, 570, 200).average()
        assertTrue("gradient $top $low", top > low + 0.01)
        assertTrue("sky over wall ${sky.average()} ${wall.average()}", sky.average() > wall.average() + 0.05)
        // Middle tones stay where the phone put them.
        val a = lum(one, 420, 120, 460, 300).average(); val b = lum(out, 420, 120, 460, 300).average()
        assertTrue("wall $a → $b", abs(a - b) < 0.07)
        // The hill behind the glass keeps its outline although the first frame shows next to nothing there: sky above, grass below.
        for (x in 480..690 step 7) if (abs(x - 585) > 12) {
            val edge = (230 + 25 * sin(x * 0.03f)).toInt()
            fun green(y: Int) = out[y * w + x].let { (it shr 8 and 0xFF) - (it and 0xFF) }
            assertTrue("outline at $x", green(edge - 8) < 0 && green(edge + 8) > 10)
        }
        // Shadows open a little, and never turn milky.
        val da = lum(one, 20, 100, 120, 400).average(); val db = lum(out, 20, 100, 120, 400).average()
        assertTrue("shadow $da → $db", db > da + 0.01 && db < da + 0.16)
    }

    @Test fun hdrDoesntNeedTheExposureTimes() = runBlocking {
        val a = hdr(listOf(0f, -2f, 2f)).merged(); val b = hdr(listOf(0f, -2f, 2f), products = false).merged()
        assertTrue("${diff(a, b)}", diff(a, b) < 1.0f)
    }

    @Test fun hdrOfOneExposureIsThePhoto() = runBlocking {
        // A lens that ignored the steps: the phone's picture comes out, not a flattened one.
        val one = shoot(0f, noise = 0.012f)
        val d = diff(one, hdr(listOf(0f, 0f, 0f)).merged())
        assertTrue("$d", d < 0.05f)
    }

    @Test fun hdrKeepsSomethingThatMovedOnce() = runBlocking {
        // A dark person walks along the wall between the frames.
        fun walker(px: Int): (Int, Int) -> FloatArray = { x, y -> if (x in px..px + 70 && y in 150..520) floatArrayOf(0.05f, 0.04f, 0.09f) else room(x, y) }
        val out = hdr(listOf(0f, -2f, 2f), scene = listOf(walker(300), walker(180), walker(400))).merged()
        png(out, "hdr-moved")
        val clean = hdr(listOf(0f, -2f, 2f)).merged()
        for (x in listOf(195, 415)) {
            val a = lum(out, x, 200, x + 40, 400).average(); val b = lum(clean, x, 200, x + 40, 400).average()
            assertTrue("ghost at $x: $a vs $b", abs(a - b) < 0.05)
        }
        // The wall's texture beside the walker stays whole.
        val t = lum(out, 60, 20, 280, 140); val c = lum(clean, 60, 20, 280, 140)
        val off = t.indices.map { abs(t[it] - c[it]) }.average()
        assertTrue("wall texture $off", off < 0.012)
    }

    @Test fun toneOnlyEverRises() {
        for (top in listOf(0f, 1f, 2.5f, 5f)) for (lift in listOf(0f, 0.4f, 0.8f)) {
            var last = -99f; var v = -12f
            while (v < top) { val t = RgbHdr.tone(v, top, lift); assertTrue("$top $lift at $v", t > last); last = t; v += 0.05f }
            assertTrue(RgbHdr.tone(top, top, 0f) <= 0.001f)
        }
        assertEquals(-2f + 0f, RgbHdr.tone(-1.6f, 0f, 0f) - 0.4f, 0.001f)
    }

    // ---------- night, Live ND, multiple exposure, composite, focus ----------

    @Test fun nightIsCleanerAndALittleBrighter() = runBlocking {
        val dim = { x: Int, y: Int -> room(x, y).let { c -> FloatArray(3) { minOf(c[it], 0.5f) * 0.10f } } }
        val fr = (0 until 8).map { shoot(0f, listOf(0, 2, -4, 6, 2, 0, -2, 4)[it], listOf(0, -2, 2, 4, 0, 2, -4, 2)[it], 0.05f, it + 1L, dim) }
        val m = RgbNight(fr[0], w, h, lift = true); for (i in 1..7) assertTrue(m.add(fr[i], w, h, 0.0))
        val plain = RgbNight(fr[0], w, h, lift = false); for (i in 1..7) plain.add(fr[i], w, h, 0.0)
        val out = m.merged(); val flat = plain.merged()
        png(fr[0], "night-single"); png(out, "night-merged")
        val clean = shoot(0f, scene = dim)
        assertTrue("noise ${diff(fr[0], clean)} → ${diff(flat, clean)}", diff(flat, clean) < 0.6f * diff(fr[0], clean))
        val a = lum(clean, 100, 100, 700, 500).average(); val b = lum(out, 100, 100, 700, 500).average()
        assertTrue("$a → $b", b > a + 0.03 && b < a + 0.15)
        assertTrue("effective ${m.effectiveFrames()}", m.effectiveFrames() > 4f)
    }

    @Test fun nightLeavesABrightPictureAlone() {
        assertEquals(0f, RgbNight.liftStops(0.45f, 8f), 0f)
        assertEquals(0f, RgbNight.liftStops(0.05f, 1f), 0.001f)
        assertEquals(RgbNight.MAX_LIFT, RgbNight.liftStops(0.05f, 8f), 0.001f)
        val c = RgbNight.curve(0.05f, 8f); assertEquals(0f, c(0f), 1e-4f); assertEquals(1f, c(1f), 2e-3f)
    }

    @Test fun liveNdBlursWhatMovesAndHoldsTheRest() = runBlocking {
        fun ball(k: Int): (Int, Int) -> FloatArray = { x, y -> if (x in 100 + 25 * k..124 + 25 * k && y in 450..500) floatArrayOf(1f, 1f, 1f) else room(x, y) }
        val dx = listOf(0, 2, 4, 2, 0, -2, -4, -2)
        val px = (0 until 8).map { shoot(0f, 0, 0, 0.01f, it + 1L) { x, y -> ball(it)(x + dx[it], y) } }
        val m = RgbLightStack(px[0], w, h, align = true); for (i in 1..7) m.add(px[i], w, h, 0.0)
        val out = m.merged(); png(out, "nd")
        val still = shoot(0f)
        assertTrue("rest ${diff(out, still)}", lum(out, 420, 120, 460, 300).zip(lum(still, 420, 120, 460, 300)).map { abs(it.first - it.second) }.average() < 0.012)
        // The ball is an even streak, not eight balls.
        val streak = lum(out, 130, 470, 270, 480)
        assertTrue("streak ${streak.average()} ± ${sd(streak)}", sd(streak) < 0.05f && streak.average() > lum(still, 130, 470, 270, 480).average() + 0.05)
    }

    @Test fun multipleExposureBlends() = runBlocking {
        val a = IntArray(16) { 0xFF000000.toInt() }; val b = IntArray(16) { 0xFFFFFFFF.toInt() }
        suspend fun m(blend: String, wt: (Int) -> Float = { 1f }) = RgbLightStack(a, 4, 4, blend, weight = wt).also { it.add(b, 4, 4, 0.0) }.merged()[5] and 0xFF
        assertEquals(188, m("add")); assertEquals(255, m("lighten")); assertEquals(0, m("darken"))
        assertTrue(m("add") { Creative.multiWeight(it, 2, 100) } > 200)
        assertFalse(RgbLightStack(a, 4, 4).add(b, 2, 8, 0.0))
    }

    @Test fun manyFramesDontDrift() = runBlocking {
        val px = IntArray(64 * 64) { (0xFF shl 24) or ((it % 256) * 0x010101) }
        val m = RgbLightStack(px, 64, 64); repeat(63) { m.add(px, 64, 64, 0.0) }
        assertArrayEquals(px, m.merged())
        val (p, pw, ph) = m.preview(8); assertEquals(8 to 8, pw to ph); assertEquals(px[8], p[1])
    }

    @Test fun focusStackTakesTheSharpHalves() = runBlocking {
        val sharp = shoot(0f)
        fun soft(from: Int, to: Int) = sharp.copyOf().also { o ->
            for (y in 8 until h - 8) for (x in maxOf(8, from) until minOf(w - 8, to)) {
                var r = 0; var g = 0; var b = 0
                for (j in -4..4) for (i in -4..4) { val p = sharp[(y + j) * w + x + i]; r += p shr 16 and 0xFF; g += p shr 8 and 0xFF; b += p and 0xFF }
                o[y * w + x] = (0xFF shl 24) or (r / 81 shl 16) or (g / 81 shl 8) or b / 81
            }
        }
        val left = soft(w / 2, w); val right = soft(0, w / 2)
        val m = RgbFocusStack(left, w, h); assertTrue(m.add(right, w, h, 0.0))
        val out = m.merged(); png(left, "focus-a"); png(right, "focus-b"); png(out, "focus")
        assertTrue("${diff(left, sharp)} ${diff(right, sharp)} → ${diff(out, sharp)}", diff(out, sharp) < 0.35f * minOf(diff(left, sharp), diff(right, sharp)))
    }

    @Test fun bigPicturesAreShrunkToTheMemory() {
        val mb = 1L shl 20
        assertEquals(1, RgbMerge.sampleFor(12_600_000, 512 * mb))
        assertEquals(1, RgbMerge.sampleFor(16_000_000, 512 * mb))
        assertEquals(2, RgbMerge.sampleFor(50_000_000, 512 * mb))
        assertEquals(2, RgbMerge.sampleFor(12_600_000, 256 * mb))
    }
}
