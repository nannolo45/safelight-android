package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Diagnostic: dark grey ramps (camera codes 0…96) through the full photo pipeline (Developer.processPixels, the CPU
 * mirror of the preview shader) at film gains 1…16, No look and Portra 400. Looks for plateaus (crushed levels),
 * non-monotonic steps and steps much larger than the gain explains.
 */
class PipelineRamp133Test {
    private val portra = javaClass.classLoader!!.getResourceAsStream("portra400.cube").use { Lut.parseCube(it) }
    private val neutral = BaseLuts.generate("neutral", false)

    private fun meanOut(lut: Lut, code: Int, gain: Float, cal: Calibration = Calibration.identity()): Double = runBlocking {
        val w = 32; val h = 32
        val px = IntArray(w * h) { (0xFF shl 24) or (code shl 16) or (code shl 8) or code }
        Developer.processPixels(px, w, h, lut, Look(grain = 0f, halation = 0f), seed = 1, cal = cal, gainOverride = gain)
        px.sumOf { (0.2126 * ((it shr 16) and 255) + 0.7152 * ((it shr 8) and 255) + 0.0722 * (it and 255)) } / px.size
    }

    @Test fun ramps() {
        val report = StringBuilder()
        for ((name, lut) in listOf("neutral" to neutral, "portra400" to portra)) for (gain in listOf(1f, 2f, 4f, 8f, 16f)) {
            val m = DoubleArray(97) { meanOut(lut, it, gain) }
            var plateaus = 0; var backs = 0; var maxStep = 0.0
            for (v in 2..96) {
                val d = m[v] - m[v - 1]
                if (m[v] < 254.0 && d < 0.05) plateaus++
                if (d < -0.05) backs++
                maxStep = maxOf(maxStep, d)
            }
            report.append("%-9s gain %4.1f  out@1,2,4,8,16,32,64 = %s  plateaus %d  backwards %d  max step %.2f\n".format(
                name, gain, listOf(1, 2, 4, 8, 16, 32, 64).joinToString(",") { "%.1f".format(m[it]) }, plateaus, backs, maxStep))
            assertTrue("$name gain $gain: output goes backwards", backs == 0)
            // No look must not flatten any dark level (film stocks have a real toe, so only No look is checked).
            if (name == "neutral") assertTrue("$name gain $gain: $plateaus flat steps", plateaus == 0)
        }
        println(report)
    }
}
