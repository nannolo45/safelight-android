package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** 1.5.56: noise measured on the picture itself and taken out of flat areas; edges stay. */
class JpegDenoise1556Test {
    private fun img(seed: Long, sigma: Float): IntArray {
        val r = Random(seed); val w = 300; val h = 200
        return IntArray(w * h) { i -> val x = i % w
            val v = ((if (x < 150) 90f else 160f) + sigma * r.nextGaussian().toFloat()).let { Math.round(it).coerceIn(0, 255) }
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v }
    }

    @Test fun estimatesNoise() {
        val s = JpegDenoise.estimateSigma(img(1, 6f), 300, 200) * 255f
        assertEquals(6.0, s.toDouble(), 1.5)
    }

    @Test fun flatsCleanerEdgeKept() = runBlocking {
        val px = img(2, 6f); val before = px.copyOf()
        JpegDenoise.apply(px, 300, 200, 1f)
        fun std(a: IntArray) = (60 until 140).flatMap { y -> (40 until 110).map { y * 300 + it } }.map { (a[it] and 0xFF).toDouble() }.let { v -> val m = v.average(); Math.sqrt(v.sumOf { (it - m) * (it - m) } / v.size) }
        assertTrue("${std(before)} → ${std(px)}", std(px) < std(before) * 0.75)
        val lo = (20 until 180).map { px[it * 300 + 146] and 0xFF }.average(); val hi = (20 until 180).map { px[it * 300 + 153] and 0xFF }.average()
        assertTrue("edge $lo → $hi", hi - lo > 60)
    }
}
