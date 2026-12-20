package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Test

class LutTest {
    private val lut = javaClass.classLoader!!.getResourceAsStream("portra400.cube").use { Lut.parseCube(it) }
    private val ref = javaClass.classLoader!!.getResourceAsStream("ref.txt").bufferedReader().readLines()

    @Test fun parses() = assertEquals(33, lut.size)

    @Test fun tetrahedralMatchesColourScience() {
        val out = FloatArray(3)
        var n = 0
        for (l in ref.filter { it.startsWith("T ") }) {
            val v = l.split(" ").drop(1).map { it.toFloat() }
            lut.sample(v[0], v[1], v[2], out)
            for (c in 0..2) assertEquals("point $l ch $c", v[3 + c], out[c], 1e-4f)
            n++
        }
        assertEquals(500, n)
    }

    @Test fun fullPipelineMatchesReference() {
        val out = FloatArray(3)
        var maxErr = 0f
        for (l in ref.filter { it.startsWith("P ") }) {
            val v = l.split(" ").drop(1)
            val table = Lut.inputTable(v[0].toFloat())
            lut.sample(table[v[1].toInt()], table[v[2].toInt()], table[v[3].toInt()], out)
            for (c in 0..2) maxErr = maxOf(maxErr, kotlin.math.abs(out[c] - v[4 + c].toFloat()))
        }
        // < 0.1 of an 8-bit code value
        assert(maxErr < 0.0004f) { "max error $maxErr" }
    }
}
