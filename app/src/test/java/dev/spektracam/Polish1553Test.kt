package dev.spektracam

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 1.5.53: the film packs ship with the app and are added once, without doubling looks already there. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Polish1553Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun bundledPacksAddedOnceWithoutDuplicates() {
        val store = Store(ctx)
        // One pack look already in the library under the same name.
        val lib0 = store.loadLibrary()
        val first = Recipe.parseShareCodes(ctx.assets.open("packs/Safelight-film-pack-4.txt").bufferedReader().readText()).looks.first()
        lib0.add(first.first, first.second); store.saveLibrary(lib0)
        val before = store.loadLibrary().looks.size
        store.seedBundledPacks()
        val lib = store.loadLibrary()
        val names = lib.looks.map { it.name }
        assertTrue("about 80 looks added (9 infrared and odd films since 1.5.181, 8 lab scans since 1.5.190): ${lib.looks.size - before}", lib.looks.size - before in 65..95)
        assertEquals("no look doubled", names.size, names.distinct().size)
        assertTrue(lib.visibleFolders().any { it.name == "Film pack 4" })
        store.seedBundledPacks()
        assertEquals("second run adds nothing", lib.looks.size, store.loadLibrary().looks.size)
    }

    @Test fun naturalIsTheAutoWbDefault() {
        val p = ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
        p.edit().putString("autoWb", "camera").apply()
        MainActivity.applyProcessingPrefs(p)
        assertEquals("natural", p.getString("autoWb", null))
        p.edit().putString("autoWb", "neutral").apply()
        MainActivity.applyProcessingPrefs(p)
        assertEquals("a later choice is kept", "neutral", p.getString("autoWb", null))
    }
}
