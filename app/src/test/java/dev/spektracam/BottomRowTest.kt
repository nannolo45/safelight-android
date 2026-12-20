package dev.spektracam

import dev.spektracam.BottomRow.Slot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.9.6: what sits either side of the shutter, and the pref migration. */
class BottomRowTest {
    @Test fun lockOffShowsOnlyThePad() {
        assertEquals(BottomRow.Layout(Slot.NONE, Slot.PAD), BottomRow.decide("off", "pad", false, true))
        assertEquals(BottomRow.Layout(Slot.NONE, Slot.NONE), BottomRow.decide("off", "pad", false, false))
        assertEquals(BottomRow.Layout(Slot.NONE, Slot.PAD), BottomRow.decide("off", "lock", true, true))
    }

    @Test fun lockInTheRightSlotHidesThePad() {
        for (swap in listOf(false, true)) for (padOn in listOf(false, true))
            assertEquals(BottomRow.Layout(Slot.NONE, Slot.LOCK), BottomRow.decide("both", "lock", swap, padOn))
    }

    @Test fun padRightWithLockLeftAndSwap() {
        assertEquals(BottomRow.Layout(Slot.LOCK, Slot.PAD), BottomRow.decide("ae", "pad", false, true))
        assertEquals(BottomRow.Layout(Slot.PAD, Slot.LOCK), BottomRow.decide("ae", "pad", true, true))
        assertTrue(BottomRow.decide("af", "pad", true, true).bothShown)
        // pad switched off: the lock stays left of the shutter, nothing to swap
        assertEquals(BottomRow.Layout(Slot.LOCK, Slot.NONE), BottomRow.decide("both", "pad", true, false))
        assertFalse(BottomRow.decide("both", "pad", true, false).bothShown)
        assertFalse(BottomRow.decide("both", "lock", false, true).bothShown)
    }

    @Test fun migration() {
        assertEquals("lock", Controls.migrateLockSlot("pad", false))
        assertEquals("pad", Controls.migrateLockSlot("pad", true))
        assertEquals("pad", Controls.migrateLockSlot("shutter", false))
        assertEquals("pad", Controls.migrateLockSlot(null, false))
    }
}
