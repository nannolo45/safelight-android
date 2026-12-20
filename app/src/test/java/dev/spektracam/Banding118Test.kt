package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** 1.1.8: dark gradients round to 8 bits without coloured bands. */
class Banding118Test {
    @Test fun ditherIsTriangularAndUnbiased() {
        var sum = 0.0; var min = 9f; var max = -9f
        val n = 200 * 200
        for (y in 0 until 200) for (x in 0 until 200) { val d = Developer.dither(x, y, 1); sum += d; min = minOf(min, d); max = maxOf(max, d) }
        assertEquals(0.0, sum / n, 0.01)
        assertTrue(min >= -1f); assertTrue(max < 1f); assertTrue(min < -0.9f); assertTrue(max > 0.9f)
        // Channels are independent.
        var same = 0
        for (x in 0 until 1000) if (abs(Developer.dither(x, 5, 0) - Developer.dither(x, 5, 1)) < 1e-3f) same++
        assertTrue(same < 10)
    }

    @Test fun smoothRampAveragesToTheTrueLevel() {
        // A level between two 8-bit codes, e.g. 20.3: undithered every pixel is 20 (error 0.3, the start of a band);
        // dithered, the local average stays at 20.3.
        val target = 20.3f
        var acc = 0.0
        for (y in 0 until 64) for (x in 0 until 64) acc += (target + 0.5f + Developer.dither(x, y, 0)).toInt()
        assertEquals(target.toDouble(), acc / 4096, 0.03)
    }

    @Test fun decodeDitheredIsUnbiased() {
        for (v in listOf(3, 20, 128, 250)) {
            var acc = 0.0
            for (y in 0 until 64) for (x in 0 until 64) acc += Developer.decodeDithered(v, Developer.dither(x, y, 3))
            assertEquals(Developer.DEC[v].toDouble(), acc / 4096, Developer.DEC[v] * 0.03 + 1e-4)
        }
        assertEquals(Developer.DEC[0], Developer.decodeDithered(0, 0f), 1e-7f)
        assertEquals(Developer.DEC[255], Developer.decodeDithered(255, 0f), 1e-7f)
    }
}
