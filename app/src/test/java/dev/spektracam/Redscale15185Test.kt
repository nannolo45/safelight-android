package dev.spektracam

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 1.5.185: Redscale 3900K and how it reaches a library whose pack is already there. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Redscale15185Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val file = "Safelight-infrared-and-odd-films.txt"
    private val name = "Redscale 3900K"
    private fun recipe() = Recipe.parseShareCodes(ctx.assets.open("packs/$file").bufferedReader().readText()).looks.first { it.first == name }.second

    @Test fun coloursOnThePicture() = runBlocking {
        val r = recipe()
        assertEquals(3900, r.wbKelvin); assertEquals(MainActivity.CUSTOM_WB, r.wb); assertTrue(LookTypes.odd(r))
        // grey, green light, red light, blue
        val src = intArrayOf(0xFF808080.toInt(), 0xFF28C850.toInt(), 0xFFD03020.toInt(), 0xFF3050C0.toInt())
        val out = src.map { c ->
            val px = IntArray(64 * 64) { c }
            Developer.processPixels(px, 64, 64, Luts.get(ctx, r.base), r.toLook(0f).copy(grain = 0f), 7, gainOverride = 1f)
            val p = px[32 * 64 + 32]; intArrayOf((p shr 16) and 255, (p shr 8) and 255, p and 255)
        }
        val (grey, green, red, blue) = out
        assertTrue("grey is yellow ${grey.toList()}", grey[0] > grey[2] + 60 && grey[1] > grey[2] + 40)
        assertTrue("green stays green ${green.toList()}", green[1] > green[0] + 30 && green[1] > green[2] + 60)
        assertTrue("red stays red ${red.toList()}", red[0] > red[1] + 80 && red[0] > red[2] + 80)
        assertTrue("no blue left ${blue.toList()}", blue[2] < maxOf(blue[0], blue[1]))
    }

    @Test fun joinsTheFolderOfASeededPack() {
        val s = Store(ctx)
        s.seedBundledPacks()
        // As a library from 1.5.184: the pack is there, this look isn't.
        s.loadLibrary().let { l -> l.remove(l.looks.first { it.name == name }.id); s.saveLibrary(l) }
        val n = s.loadLibrary().looks.size
        s.updateBundledLooks()
        val lib = s.loadLibrary()
        assertEquals(n + 1, lib.looks.size)
        val e = lib.looks.first { it.name == name }
        val top = lib.folders.first { it.name == importFolderName(file) }
        assertTrue(lib.children(top.id).any { it.name == "Odd films" && lib.inFolder(it, e.id) })
        // Once only: deleted by hand, it stays away.
        lib.remove(e.id); s.saveLibrary(lib); s.updateBundledLooks()
        assertEquals(n, s.loadLibrary().looks.size)
    }

    @Test fun blueLayerHasHardlyAnyGrain() {
        val r = recipe()
        assertTrue(r.toLook(0f).grainLayerB < 0.2f * r.copy(response = 0).toLook(0f).grainLayerB)
        assertEquals(Recipe(base = "gold200").toLook(0f).grainLayerB, Recipe(base = "gold200", response = FilmResponse.REDSCALE).toLook(0f).grainLayerB, 0f)
    }
}
