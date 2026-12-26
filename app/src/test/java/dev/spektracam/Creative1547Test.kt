package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Creative1547Test {
    @Test fun equalBalanceWeighsFramesTheSame() {
        for (n in 2..5) for (i in 0 until n) assertEquals(1f, Creative.multiWeight(i, n, 0), 1e-6f)
    }

    @Test fun balanceFavoursFirstOrLast() {
        assertTrue(Creative.multiWeight(0, 2, -100) > Creative.multiWeight(1, 2, -100))
        assertTrue(Creative.multiWeight(1, 3, 50) > Creative.multiWeight(0, 3, 50))
        for (b in Creative.BALANCES.map { it.first }) for (i in 0 until 4) assertTrue(Creative.multiWeight(i, 4, b) >= 0.1f)
    }

    @Test fun eachModeHasItsOwnTile() {
        assertEquals(listOf("nd", "multi", "hdr", "lc", "fs", "gnd", "bloom", "mist", "ir"), Creative.TILES.map { Creative.tileMode(it.first) })
        assertNull(Creative.tileMode("creative"))
        val tiles = QuickMenu.TILES.map { it.id }
        for ((t, _) in Creative.TILES) assertTrue(t, t in tiles)
    }
}
