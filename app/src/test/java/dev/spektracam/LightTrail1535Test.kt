package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Test

class LightTrail1535Test {
    @Test fun rawFramesAddAboveBlackAndClip() {
        val black = floatArrayOf(64f, 64f, 64f, 64f)
        val room = shortArrayOf(64, 164, 600, 1000)
        val flash = shortArrayOf(100, 164, 600, 64)
        LightTrail.addRaw(room, flash, 2, black, 1023)
        assertEquals(100, flash[0].toInt())          // room at black adds nothing
        assertEquals(264, flash[1].toInt())          // 100 + 100 above black
        assertEquals(1023, flash[2].toInt())         // clipped at white
        assertEquals(1000, flash[3].toInt())         // flash frame at black: the room alone
    }
}
