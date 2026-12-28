package dev.spektracam

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 1.5.181: infrared and odd films ([FilmResponse]), their looks and the Infrared filter. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FilmResponse15181Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private fun mix(kind: Int, r: Float, g: Float, b: Float, amt: Float = 1f) = floatArrayOf(r, g, b).also { FilmResponse.apply(kind, amt, it) }
    private fun lum(c: FloatArray) = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2]

    @Test fun greyStaysWhereItIs() {
        for (i in FilmResponse.KINDS.indices) for (v in listOf(0.01f, 0.18f, 1f, 3f)) {
            val c = mix(i, v, v, v)
            assertEquals("kind $i at $v", v, lum(c), v * (if (i == FilmResponse.REDSCALE_NEON) 0.03f else 0.01f))
            if (i != FilmResponse.REDSCALE && i != FilmResponse.REDSCALE_NEON) for (k in 0..2) assertEquals("kind $i neutral", v, c[k], v * 1e-3f)
        }
    }

    @Test fun leavesAndSky() {
        val leaf = floatArrayOf(0.06f, 0.10f, 0.03f); val sky = floatArrayOf(0.2f, 0.35f, 0.7f)
        val a = mix(FilmResponse.AERO, leaf[0], leaf[1], leaf[2])
        assertTrue("leaves red: ${a.toList()}", a[0] > 2.5f * a[1] && a[0] > 2f * a[2])
        val s = mix(FilmResponse.AERO, sky[0], sky[1], sky[2])
        assertTrue("sky blue: ${s.toList()}", s[2] > 1.5f * s[1] && s[2] > 2f * s[0])
        assertTrue("leaves brighter, sky darker in B&W infrared", mix(FilmResponse.BW_IR, leaf[0], leaf[1], leaf[2])[1] > 2f * lum(leaf) && mix(FilmResponse.BW_IR, sky[0], sky[1], sky[2])[1] < 0.5f * lum(sky))
        val g = mix(FilmResponse.GOLD, leaf[0], leaf[1], leaf[2]); assertTrue(g[0] > 3f * g[2])
        val p = mix(FilmResponse.PURPLE, leaf[0], leaf[1], leaf[2]); assertTrue(p[0] > 1.5f * p[1] && p[2] > p[1])
        assertArrayEquals("amount 0", leaf, mix(FilmResponse.AERO, leaf[0], leaf[1], leaf[2], 0f), 0f)
    }

    @Test fun recipeAndPack() {
        val r = Recipe(base = "ektachrome100", response = 1, responseAmount = 60)
        assertEquals(r, Recipe.decode(r.encode()))
        assertFalse(Recipe(base = "portra400").encode().contains("ir="))
        assertEquals("an unknown response from a newer version falls back inside the list", FilmResponse.KINDS.lastIndex, Recipe.decode("b=portra400;ir=99")!!.response)
        val p = Recipe.parseShareCodes(ctx.assets.open("packs/Safelight-infrared-and-odd-films.txt").bufferedReader().readText())
        assertEquals(10, p.looks.size); assertEquals(0, p.skipped)
        assertTrue(p.looks.all { it.second.response > 0 && LookTypes.odd(it.second) })
        assertEquals("Infrared and odd films", importFolderName("Safelight-infrared-and-odd-films.txt"))
    }

    @Test fun filterGoesOnTopOfAnyLook() {
        val s = Store(ctx)
        val own = Recipe(base = "gold200", response = FilmResponse.REDSCALE).toLook(0f)
        assertSame(own, s.withInfrared(own))
        s.setFilter("ir", true); s.irKind = FilmResponse.BW_IR; s.irStrength = 50
        val l = s.withInfrared(own)
        assertEquals(FilmResponse.BW_IR, l.response); assertEquals(0.5f, l.responseAmt, 1e-6f)
        assertEquals(listOf("ir"), s.filters)
        assertEquals("a standard camera look gets it too", FilmResponse.BW_IR, s.withInfrared(Recipe(base = PHONE_BASE.id).toLook(0f)).response)
        s.setFilter("ir", false); assertSame(own, s.withInfrared(own))
    }

    @Test fun phonePicture() {
        val px = IntArray(16) { 0xFF50692F.toInt() }; val was = px.copyOf()
        PhoneFilters.apply(px, 4, 4, null, 0, emptyList()); assertArrayEquals(was, px)
        PhoneFilters.apply(px, 4, 4, null, 0, emptyList(), FilmResponse.AERO, 1f)
        val p = px[5]; assertTrue("red leaves %08x".format(p), ((p shr 16) and 255) > ((p shr 8) and 255) + 40)
    }

    /** Sample pictures: build/ir-src holds <name>_<w>x<h>.rgb files; writes build/ir/<name>_<look>.rgb. Skipped without them. */
    @Test fun samples() = runBlocking {
        val dir = File("build/ir-src").listFiles()?.filter { it.name.endsWith(".rgb") } ?: return@runBlocking
        val out = File("build/ir").apply { mkdirs() }
        val looks = listOf("Portra 400" to Recipe(base = "portra400", grain = 17, halation = 10)) +
            Recipe.parseShareCodes(ctx.assets.open("packs/Safelight-infrared-and-odd-films.txt").bufferedReader().readText()).looks
        for (f in dir) {
            val (w, h) = f.nameWithoutExtension.substringAfter('_').split('x').map { it.toInt() }
            val b = f.readBytes()
            for ((n, r) in looks) {
                val px = IntArray(w * h) { i -> (0xFF shl 24) or ((b[i * 3].toInt() and 255) shl 16) or ((b[i * 3 + 1].toInt() and 255) shl 8) or (b[i * 3 + 2].toInt() and 255) }
                Developer.processPixels(px, w, h, Luts.get(ctx, r.base), r.toLook(0f), 7, autoExposure = true,
                    diffuse = if (r.bloom > 0) listOf(Diffuse("bloom", r.bloom / 100f, 1)) else emptyList())
                val o = ByteBuffer.allocate(px.size * 3).order(ByteOrder.LITTLE_ENDIAN)
                for (p in px) { o.put((p shr 16).toByte()); o.put((p shr 8).toByte()); o.put(p.toByte()) }
                File(out, "${f.nameWithoutExtension}~$n.rgb").writeBytes(o.array())
            }
        }
    }
}
