package dev.spektracam

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 1.5.157 (Tom): a new install starts with one favourite per film type; an existing library keeps its own. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StartFavourites15157Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE)

    @Test fun newInstallGetsOnePerType() {
        prefs.edit().clear().commit()
        val store = Store(ctx)
        store.seedBundledPacks()
        val lib = store.loadLibrary()
        val favs = lib.slots.map { lib.byId(it)!! }
        assertEquals(listOf("Portra 400", "CineStill 800T", "Kodak Tri-X 400", "Kodachrome 64", "Golden Haze"), favs.map { it.name })
        assertEquals("the first favourite is the look in use", lib.slots.first(), lib.activeId)
        val sets = favs.map { LookTypes.homeSet(LookTypes.kind(it)) }
        assertEquals(listOf(LookTypes.COLOUR, LookTypes.CINE, LookTypes.BW, LookTypes.SLIDE, LookTypes.STYLED), sets)
        assertTrue("no Standard camera", favs.none { it.recipe.phone })
        // Only once: a favourite taken out stays out.
        lib.unpin(lib.slots.last()); store.saveLibrary(lib)
        store.seedBundledPacks(); store.seedStartFavourites()
        assertEquals(4, store.loadLibrary().slots.size)
    }

    @Test fun existingLibraryKeepsItsFavourites() {
        prefs.edit().clear().commit()
        val store = Store(ctx)
        val lib = store.loadLibrary()
        prefs.edit().remove("startFavs1557").commit() // as for anyone who installed before 1.5.157
        lib.slots.clear(); lib.pin("film:velvia100"); store.saveLibrary(lib)
        store.seedBundledPacks()
        assertEquals(listOf("film:velvia100"), store.loadLibrary().slots)
    }
}
