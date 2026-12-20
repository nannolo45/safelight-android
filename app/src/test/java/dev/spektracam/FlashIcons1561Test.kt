package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FlashIcons1561Test {
    @Test fun everyStateHasItsOwnIcon() {
        val modes = listOf("off", "auto", "on", "torch")
        val all = modes.map { FlashIcons.back(it) } + modes.map { FlashIcons.screen(it) }
        assertEquals(8, all.toSet().size)
    }

    @Test fun badgesResolveToTheirIcons() {
        for (m in listOf("off", "auto", "on", "torch")) {
            assertEquals(FlashIcons.back(m), FlashIcons.forBadge(FlashIcons.backBadge(m)))
            assertEquals(FlashIcons.screen(m), FlashIcons.forBadge(FlashIcons.screenBadge(m)))
        }
        assertNull(FlashIcons.forBadge("AE-L"))
        assertNull(FlashIcons.forBadge(MainActivity.NIGHT_HINT))
    }
}
