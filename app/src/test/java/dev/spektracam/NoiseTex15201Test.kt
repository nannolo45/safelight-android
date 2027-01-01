package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.sqrt

/** 1.5.201: the live picture's noise tile must be as strong as the computed noise it replaces. */
class NoiseTex15201Test {
    @Test fun everyChannelIsUniformAndIndependent() {
        val b = NoiseTex.bytes(); val n = NoiseTex.SIZE * NoiseTex.SIZE
        val ch = Array(4) { c -> DoubleArray(n) { (b[it * 4 + c].toInt() and 255) / 255.0 - 0.5 } }
        for (c in 0..3) {
            assertEquals(0.0, ch[c].average(), 0.003)
            assertEquals("same strength as hash() - 0.5", 1 / sqrt(12.0), sqrt(ch[c].sumOf { it * it } / n), 0.003)
        }
        assertEquals(0.0, (0 until n).sumOf { ch[0][it] * ch[1][it] } / n * 12, 0.02)
        assertEquals("neighbours", 0.0, (0 until n - 1).sumOf { ch[0][it] * ch[0][it + 1] } / n * 12, 0.02)
    }
}
