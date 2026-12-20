package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.5.71: the lens list worked out from what each phone reports. */
class Lenses1571Test {
    private fun cam(id: String, front: Boolean, focal: Float, diag: Float, mp: Float, minFocus: Float = 10f, raw: Boolean = true, manual: Boolean = true,
                    flash: Boolean = !front, system: Boolean = false, logical: Boolean = false, zMin: Float = 1f, zMax: Float = 10f, phys: List<Lenses.Cam> = emptyList()) =
        Lenses.Cam(id, front, focal, diag, (mp * 1e6).toLong(), minFocus, raw, manual, flash, true, system, logical, zMin, zMax, phys)

    // Tom's Find X3 Neo (1.5.35 report): 0 main, 1 front listed; 2 ultra-wide, 3 tele, 4 macro, 5/7 main, 6 tele hidden and refused.
    private val tomMain = cam("0", false, 4.71f, 7.4f, 50f, zMax = 10f)
    private val tomFront = cam("1", true, 3.3f, 5.6f, 32f, minFocus = 0f, raw = false)
    private val tomHidden = listOf(
        cam("2", false, 1.90f, 6.2f, 16.3f),
        cam("3", false, 6.30f, 4.9f, 13.1f),
        cam("4", false, 1.77f, 4.0f, 1.9f, minFocus = 0f),
        cam("5", false, 4.71f, 7.4f, 50f), cam("6", false, 6.30f, 4.9f, 13.1f), cam("7", false, 4.71f, 7.4f, 50f),
    )

    @Test fun tomsPhoneKeepsOneCameraPerSideAndReportsTheLockedOnes() {
        val before = Lenses.build(listOf(tomMain, tomFront), tomHidden, null)
        assertEquals(listOf("0"), before.side(false).map { it.id })
        assertEquals(listOf("1"), before.side(true).map { it.id })
        assertFalse(before.verified)
        val after = Lenses.build(listOf(tomMain, tomFront), tomHidden, tomHidden.associate { it.id to false })
        assertEquals(listOf("0"), after.side(false).map { it.id })
        assertTrue(after.verified)
        assertEquals(3, after.locked.size)
        assertTrue(after.locked.toString(), after.locked.any { it.startsWith("Ultra-wide 0.") })
        assertTrue(after.locked.toString(), after.locked.any { it.startsWith("Tele") })
        assertTrue(after.locked.toString(), "Macro" in after.locked)
    }

    @Test fun listedLensesAreUsedDirectly() {
        // A Samsung-like phone: main, ultra-wide, 3× tele and front all listed; a logical copy of the main is skipped.
        val main = cam("0", false, 6.3f, 9.8f, 50f)
        val uw = cam("2", false, 2.2f, 6.1f, 12f, minFocus = 0f, raw = true, manual = false, flash = false)
        val tele = cam("3", false, 7.0f, 3.6f, 10f)
        val copy = cam("4", false, 6.3f, 9.8f, 50f)
        val f = Lenses.build(listOf(main, cam("1", true, 3f, 5f, 12f), uw, tele, copy), emptyList(), null)
        val back = f.side(false)
        assertEquals(listOf("2", "0", "3"), back.map { it.id })
        assertEquals("0.6×", back[0].short)
        assertEquals("wide", back[0].kind)
        assertFalse(back[0].manual); assertFalse(back[0].focus); assertFalse(back[0].flash)
        assertEquals("3×", back[2].short)
        assertTrue(f.verified)
    }

    @Test fun logicalCameraGetsZoomRatioLenses() {
        // A Pixel-like phone: one logical back camera (0.7–20 zoom) made of wide, ultra-wide and 5× tele.
        val pw = cam("2", false, 6.9f, 12.3f, 50f)
        val pu = cam("3", false, 2.0f, 6.6f, 48f)
        val pt = cam("4", false, 18f, 6.1f, 48f)
        val main = cam("0", false, 6.9f, 12.3f, 50f, logical = true, zMin = 0.7f, zMax = 20f, phys = listOf(pw, pu, pt))
        val f = Lenses.build(listOf(main, cam("1", true, 2.7f, 5f, 10f)), emptyList(), null)
        val back = f.side(false)
        assertEquals(3, back.size)
        assertEquals(0.7f, back[0].zoom, 0.01f)
        assertEquals("0", back[0].id)
        assertFalse("no RAW through a zoom ratio", back[0].raw)
        assertTrue(back[1].isMain)
        assertEquals("tele", back[2].kind)
        assertEquals("5×", back[2].short)
    }

    @Test fun hiddenIdsThatOpenAreUsed() {
        val main = cam("0", false, 5.6f, 9.0f, 48f)
        val uw = cam("5", false, 1.8f, 5.5f, 8f)
        val f = Lenses.build(listOf(main, cam("1", true, 3f, 5f, 16f)), listOf(uw), mapOf("5" to true))
        assertEquals(listOf("5", "0"), f.side(false).map { it.id })
        assertEquals("hidden", f.side(false)[0].via)
        assertTrue(f.locked.isEmpty())
    }

    @Test fun encodeRoundTrips() {
        val f = Lenses.build(listOf(tomMain, tomFront), emptyList(), null)
        for (l in f.lenses) {
            val d = Lenses.Lens.decode(l.encode())!!
            assertEquals(l.key, d.key); assertEquals(l.front, d.front); assertEquals(l.ratio, d.ratio, 1e-4f); assertEquals(l.raw, d.raw)
        }
        assertEquals("0.6×", Lenses.fmtRatio(0.6f))
        assertEquals("2×", Lenses.fmtRatio(2.04f))
        assertEquals("2.5×", Lenses.fmtRatio(2.5f))
    }
}
