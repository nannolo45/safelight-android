package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnFlash1527Test {
    private val room = 33_333_333.0 * 6400 // dark room: 1/30 s at ISO 6400
    private fun plan(flash: Double, exp: Long? = null, iso: Int? = null) =
        OwnFlash.plan(room, flash, exp, iso, 10_000L, 1_000_000_000L, 50, 12800)

    @Test fun flashLowersTheIso() {
        val torch = OwnFlash.torchRate(room, room / 4) // the torch tripled the light on the subject
        val (t, iso) = plan(OwnFlash.flashRate(room, torch, 3f))
        assertEquals(OwnFlash.SHUTTER_NS, t)
        assertTrue("ISO $iso", iso in 300..1100)
    }

    @Test fun guessWithoutPreflashStillLowersIso() {
        val (_, iso) = plan(OwnFlash.flashRate(room, null, 3f))
        assertTrue("ISO $iso", iso < 1200)
        val (_, isoBright) = plan(OwnFlash.flashRate(room, null, 5.5f))
        assertTrue(isoBright > iso)
    }

    @Test fun slowShutterKeepsItsShutterAndLetsTheRoomIn() {
        val flash = OwnFlash.flashRate(room, OwnFlash.torchRate(room, room / 4), 3f)
        val (t, iso) = plan(flash, exp = 250_000_000L)
        assertEquals(250_000_000L, t)
        // Room exposure a few stops under its own (a faint trail), the flash-lit subject on grey.
        val roomStops = Math.log(room / (t.toDouble() * iso)) / Math.log(2.0)
        assertTrue("room $roomStops st under", roomStops in 3.0..6.0)
        assertTrue(iso >= 50)
    }

    @Test fun manualIsoFindsTheShutter() {
        val flash = OwnFlash.flashRate(room, OwnFlash.torchRate(room, room / 4), 3f)
        val (t, iso) = plan(flash, iso = 400)
        assertEquals(400, iso)
        val want = OwnFlash.product(room, flash, t)
        assertEquals(1.0, t.toDouble() * iso / want, 0.05)
    }

    @Test fun noTorchLightMeansNoChange() {
        assertEquals(0.0, OwnFlash.torchRate(room, room * 1.1), 0.0)
    }

    @Test fun closeSubjectShortensASlowShutterInsteadOfClipping() {
        // Torch alone made the subject 6 stops brighter than the room: the flash at 1/4 s can't fit at ISO 50.
        val flash = OwnFlash.flashRate(room, OwnFlash.torchRate(room, room / 64), 3f)
        val (t, iso) = plan(flash, exp = 250_000_000L)
        assertTrue("shutter $t", t < 250_000_000L)
        assertEquals(1.0, t.toDouble() * iso / OwnFlash.product(room, flash, t), 0.1)
    }
}
