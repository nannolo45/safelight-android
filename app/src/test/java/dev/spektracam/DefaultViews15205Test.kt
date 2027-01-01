package dev.spektracam

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 1.5.205 (Tom): his views are the defaults for photo and video, styled packs sit in Custom looks, two-finger defaults swapped. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DefaultViews15205Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
    private val store get() = Store(ctx)
    private val wanted = listOf("Favourites", "Recent", "Phone", "Colour", "Slide", "B&W", "Cine", "Infrared and odd films", "Lab scans", "Base stocks")

    @Before fun clean() { prefs.edit().clear().commit() }
    private fun names(on: Boolean, video: Boolean): List<String> = store.let { s -> val lib = s.loadLibrary()
        s.viewItems(lib, video).filter { it.on == on }.map { StripViews.name(it.id, lib, s.smartViews) } }

    @Test fun newInstall() {
        store.apply { seedBundledPacks(); updateBundledLooks(); defaultViews15205() }
        for (video in listOf(false, true)) {
            assertEquals(wanted, names(true, video))
            assertEquals(setOf("Film types", "Leica looks v3", "Custom looks"), names(false, video).toSet())
        }
        val lib = store.loadLibrary()
        val top = lib.folders.single { it.name == "Custom looks" }
        assertEquals(setOf("Jamtuna moods", "Film pack 3", "Film pack 4", "Bleach bypass", "Film physics"), lib.children(top.id).map { it.name }.toSet())
        assertEquals("all their looks are still there", 52, lib.subtreeLooks(top).size)
        val count = { id: String -> StripViews.smartLooks(lib, StripViews.DEFAULT_SMARTS.single { it.id == id }).size }
        assertEquals(listOf(97, 18, 32, 36), listOf(LookTypes.D_COLOUR, LookTypes.D_SLIDE, LookTypes.D_BW, LookTypes.D_CINE).map(count))
    }

    @Test fun arrangedListKeepsItsOrderAndVideoFollows() {
        store.seedBundledPacks()
        val lib = store.loadLibrary()
        store.smartViews = listOf(SmartView("s1", "Color", StripViews.SRC_ALL, LookTypes.ANY, LookTypes.ANY, LookTypes.CHROMA_COLOUR))
        val lab = LookTypes.VIEW_FOLDER + lib.folders.single { it.name == "Lab scans" }.id
        store.setViewItems(listOf(LookTypes.VIEW_RECENT, LookTypes.VIEW_FAV, "smart:s1", lab, LookTypes.VIEW_BASE).map { StripViews.Item(it, true) } +
            StripViews.Item(LookTypes.VIEW_TYPES, false) + StripViews.Item(LookTypes.VIEW_PHONE, false), video = false)
        store.defaultViews15205()
        for (video in listOf(false, true)) assertEquals(listOf("Recent", "Favourites", "Color", "Lab scans", "Base stocks", "Infrared and odd films"), names(true, video))
        assertEquals("no second set of smart views", listOf("s1"), store.smartViews.map { it.id })
        // Once: a view switched on afterwards stays on.
        store.setViewItems(store.viewItems(store.loadLibrary(), false).map { it.copy(on = true) }, video = false)
        store.defaultViews15205()
        assertTrue("Custom looks" in names(true, false)); assertFalse("Custom looks" in names(true, true))
    }

    @Test fun twoFingerDefaults() {
        assertEquals(listOf("flip", "video", "flip", "video"), "urdl".map { store.two(it) })
        // Saved with the old default: takes the new one. Anything else stays.
        prefs.edit().putString("two_u", "video").putString("two_r", "flip").putString("two_l", "looks").commit()
        store.twoFingers15205()
        assertEquals(listOf("flip", "video", "flip"), "urd".map { store.two(it) }); assertEquals("looks", store.two('l'))
        // Once: choosing the old way again afterwards stays.
        store.setTwo('r', "flip"); store.twoFingers15205()
        assertEquals("flip", store.two('r'))
    }
}
