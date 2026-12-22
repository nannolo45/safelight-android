package dev.spektracam

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 1.5.150 (Tom): the Standard camera look has its own Phone view and stays out of film views; Favourites picker list. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Views15150Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun phoneLookHasItsOwnViewOnly() {
        val store = Store(ctx); val lib = store.loadLibrary()
        val phoneId = LookLibrary.PHONE_ENTRY.id
        fun ids(view: String, chroma: String = LookTypes.ANY) = StripViews.looks(lib, emptyList(), view, LookTypes.ANY, LookTypes.ANY, chroma).map { it.id }
        assertEquals(listOf(phoneId), ids(LookTypes.VIEW_PHONE))
        assertEquals(listOf(phoneId), ids(LookTypes.VIEW_PHONE, LookTypes.CHROMA_COLOUR))
        assertFalse(phoneId in ids(LookTypes.VIEW_TYPES)); assertFalse(phoneId in ids(LookTypes.VIEW_BASE))
        assertTrue(LookTypes.VIEW_PHONE in store.viewItems(lib).map { it.id })
        // Smart views: a "Color" view (colour filter) and an any-type view leave it out; Phone in Film type brings it in.
        fun smart(type: String, chroma: String) = StripViews.smartLooks(lib, SmartView("x", "", StripViews.SRC_ALL, type, LookTypes.ANY, chroma)).map { it.id }
        assertFalse(phoneId in smart(LookTypes.ANY, LookTypes.CHROMA_COLOUR))
        assertFalse(phoneId in smart(LookTypes.ANY, LookTypes.ANY))
        assertEquals(listOf(phoneId), smart(LookTypes.PHONE, LookTypes.ANY))
        val mixed = smart(LookTypes.PHONE + "+" + LookTypes.CINE, LookTypes.CHROMA_COLOUR)
        assertTrue(phoneId in mixed && mixed.size > 1)
        // Favourites still take it when you put it there.
        lib.addToFolder(LookFolder.QUICK, phoneId)
        assertTrue(phoneId in ids(LookTypes.VIEW_FAV))
    }

    @Test fun favouritesPickerFiltersAndSorts() {
        val lib = Store(ctx).loadLibrary()
        val all = FavouritesPicker.list(lib, "", LookTypes.ANY, LookTypes.ANY, FavouritesPicker.SORT_NAME, false)
        assertEquals(all.map { it.name.lowercase() }.sorted(), all.map { it.name.lowercase() })
        val cine = FavouritesPicker.list(lib, "", LookTypes.CINE, LookTypes.CHROMA_BW, FavouritesPicker.SORT_SPEED, false)
        assertTrue(cine.isNotEmpty() && cine.all { LookTypes.kind(it).let { k -> k.bw && k.sub == LookTypes.CINE } })
        assertEquals(listOf(LookLibrary.PHONE_ENTRY.id), FavouritesPicker.list(lib, "", LookTypes.PHONE, LookTypes.ANY, FavouritesPicker.SORT_TYPE, false).map { it.id })
        assertTrue(FavouritesPicker.list(lib, "portra", LookTypes.ANY, LookTypes.ANY, FavouritesPicker.SORT_TYPE, false).all { "portra" in it.name.lowercase() })
        val pick = all.last(); lib.addToFolder(LookFolder.QUICK, pick.id)
        val quick = lib.folderById(LookFolder.QUICK)!!
        val favs = FavouritesPicker.list(lib, "", LookTypes.ANY, LookTypes.ANY, FavouritesPicker.SORT_NAME, true)
        val n = favs.count { lib.inFolder(quick, it.id) }
        assertTrue(lib.inFolder(quick, pick.id) && favs.take(n).all { lib.inFolder(quick, it.id) } && pick in favs.take(n))
    }
}
