package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ln

/** 1.3.5: Safelight's own photo auto exposure. Camera like the Find X3 Neo: ISO 100–6400, 1/18029 s … 32 s. */
class PhotoAe135Test {
    private fun ae() = PhotoAe(55_466L, 32_000_000_000L, 100, 6400)

    @Test fun programLine() {
        val a = ae()
        a.start(1_000_000L, 100)                       // bright: 1/1000 s at ISO 100
        assertEquals(1_000_000L to 100, a.split())
        a.start(16_666_667L, 400)                      // 1.5.62: a stop under the knee, shutter and ISO share it
        val (e1, i1) = a.split()
        assertTrue("exp $e1", e1 in 11_500_000L..12_100_000L)   // ≈ 1/85 s
        assertTrue("iso $i1", i1 in 550..580)
        a.start(16_666_667L, 800)                      // at the knee: 1/60 s, ISO 800
        assertEquals(16_666_667L to 800, a.split())
        a.start(30_000_000L, 800)                      // between: shutter grows at ISO 800
        assertEquals(30_000_000L to 800, a.split())
        a.start(40_000_000L, 3200)                     // dark: the shutter stops at 1/30 s and ISO climbs
        assertEquals(33_333_333L to 3840, a.split())
        a.start(1_000_000_000L, 6400)                  // never past 1/30 s (1.3.16: slower shutters made a 15 fps, smeared preview)
        assertEquals(33_333_333L to 6400, a.split())
    }

    /** Tom's dark desk (diagnostics 8 Dec): phone AE ISO 650 at 1/33 s, film gain pinned at 64. */
    @Test fun darkDeskMovesTheSensorNotTheFilmGain() {
        val a = ae()
        val phone = 30_000_000.0 * 650
        a.start(30_000_000L, 650)
        // A simulated scene: the film gain needed falls exactly as the sensor exposure rises.
        val wanted = phone * 64.0
        repeat(40) { val g = (wanted / a.product).toFloat().coerceIn(1f / 16f, 64f); a.step(g, a.product) }
        val (exp, iso) = a.split()
        assertTrue("iso $iso", iso >= 5500)              // top ISO, within the dead band (0.2 stop since 1.5.1)
        assertEquals(33_333_333L, exp)                   // 1/30 s: the preview keeps 30 fps
        // The sensor does what it can (ISO 6400 at 1/30 s ≈ 3.4 stops more); the film brightens the rest (≈ 2.6 stops).
        val left = wanted / a.product
        assertTrue("film gain left ${"%.1f".format(left)}", left < 6.5)
    }

    @Test fun settlesWithoutPumping() {
        val a = ae()
        a.start(20_000_000L, 400)
        val wanted = 20_000_000.0 * 400 * 3.0
        var changes = 0
        repeat(60) {
            val g = (wanted / a.product).toFloat()
            if (a.step(g, a.product)) changes++
        }
        assertTrue("within the dead band", abs(ln(wanted / a.product) / ln(2.0)) < PhotoAe.DEAD_STOPS)
        assertTrue("$changes changes", changes < 12)
        // Settled: a gain of 1 changes nothing.
        assertFalse(a.step(1f, a.product))
    }
}
