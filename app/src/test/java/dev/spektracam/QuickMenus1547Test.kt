package dev.spektracam

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class QuickMenus1547Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun addRenameDeleteQuickMenus() {
        val store = Store(ctx)
        assertEquals(listOf(1, 2), store.quickNums)
        val k = store.addQuickMenu()!!
        assertEquals(3, k)
        store.setQuickName(3, "Night walk")
        assertTrue(Controls.isMenu("quick3"))
        assertEquals("Night walk", Controls.actionName("quick3"))
        assertTrue(Boxes.isItem("q3"))
        assertEquals("Q3", Boxes.short("q3"))
        // Tiles are its own.
        val tiles = store.qMenu(3, false).toMutableList(); val a = tiles[0]; tiles[0] = tiles[1]; tiles[1] = a
        store.setQMenu(3, false, tiles)
        assertEquals(tiles, store.qMenu(3, false))
        // Deleting 2 keeps 3's number (gestures on Q3 still work).
        store.deleteQuickMenu(2)
        assertEquals(listOf(1, 3), store.quickNums)
        assertFalse(Controls.isMenu("quick2"))
        assertTrue(Controls.isMenu("quick3"))
        store.deleteQuickMenu(1)
        assertEquals(listOf(1, 3), store.quickNums)
        repeat(20) { store.addQuickMenu() }
        assertEquals(Controls.MAX_QUICK, store.quickNums.size)
        assertNull(store.addQuickMenu())
    }

    @Test fun ids() {
        assertEquals(1, Controls.quickNum("quick"))
        assertEquals(4, Controls.quickNum("quick4"))
        assertNull(Controls.quickNum("looks"))
        assertEquals(1, Boxes.qBoxNum("q"))
        assertEquals(5, Boxes.qBoxNum("q5"))
        assertNull(Boxes.qBoxNum("quick"))
    }
}
