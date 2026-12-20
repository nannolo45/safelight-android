package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickMenu2Test {
    @Test fun secondMenuDefaultsAreFullAndDifferent() {
        for (video in listOf(false, true)) {
            val d2 = QuickMenu.decode(null, video, second = true)
            assertEquals(QuickMenu.defaultFor(video).size, d2.size)
            assertEquals(d2.size, d2.distinct().size)
            val ok = QuickMenu.tilesFor(video).map { it.id }
            assertTrue(d2.all { it in ok })
            assertTrue(d2 != QuickMenu.defaultFor(video))
        }
    }
    @Test fun quick2IsAMenuAction() {
        assertTrue(Controls.isMenu("quick2"))
        assertEquals("Quick menu 2", Controls.actionName("quick2"))
    }
}
