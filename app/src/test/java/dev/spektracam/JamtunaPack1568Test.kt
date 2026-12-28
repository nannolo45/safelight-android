package dev.spektracam

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 1.5.68: the jamtuna moods pack is bundled and reaches libraries that were seeded by 1.5.53 already. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class JamtunaPack1568Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
    private val names = listOf("Golden Haze", "Teal Dusk", "Mist", "Snow Light", "Night Alley", "Street Mono")

    @Test fun packParsesWithKnownBases() {
        val p = Recipe.parseShareCodes(ctx.assets.open("packs/Safelight-jamtuna-moods.txt").bufferedReader().readText())
        assertEquals(names, p.looks.map { it.first })
        for ((n, r) in p.looks) assertTrue("$n base ${r.base}", FILM_BASES.any { it.id == r.base })
        assertEquals("Jamtuna moods", importFolderName("Safelight-jamtuna-moods.txt"))
    }

    @Test fun newPackSeededAfterOldFlag() {
        val store = Store(ctx)
        store.loadLibrary().let { store.saveLibrary(it) }
        prefs.edit().putBoolean("packs1553", true).remove("packsSeeded").apply()
        val before = store.loadLibrary().looks.size
        store.seedBundledPacks()
        val lib = store.loadLibrary()
        assertEquals("only the packs added since: jamtuna 6 + film physics 3 (1.5.79) + bleach bypass 5 (1.5.84) + infrared and odd films 10 (1.5.181, 1.5.185) + lab scans 8 (1.5.190)", 32, lib.looks.size - before)
        assertTrue(lib.visibleFolders().any { it.name == "Film physics" })
        assertTrue(lib.visibleFolders().any { it.name == "Jamtuna moods" })
        store.seedBundledPacks()
        assertEquals("not twice", lib.looks.size, store.loadLibrary().looks.size)
    }
}
