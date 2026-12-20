package dev.spektracam

import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.5.51: a grey noise floor dilutes the cast the white balance sees; judged after the floor comes out, it's the shown one. */
class WbFloor1551Test {
    @Test fun floorHidesPartOfAGreenCast() {
        val n = 400
        val clean = FloatArray(n * 3) { i -> val l = 0.01f + 0.04f * ((i / 3) % 20) / 20f; when (i % 3) { 1 -> l * 1.15f; else -> l } }
        val floor = 0.02f
        val withFloor = FloatArray(n * 3) { clean[it] + floor }
        val shown = AutoWb.castGm(clean, n)
        val judged = AutoWb.castGm(withFloor, n)
        assertTrue("shown $shown judged $judged", shown > 0.1f && judged < shown * 0.7f)
    }
}
