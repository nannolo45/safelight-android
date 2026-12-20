package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 1.5.0: the film border around saved photos (FilmBorder). */
class FilmBorder150Test {
    private val grey = { l: Float, _: Int, _: Int -> val c = (20 + l * 200).toInt().coerceIn(0, 255); (0xFF shl 24) or (c shl 16) or (c shl 8) or c }
    private fun g(p: Int) = (p shr 8) and 0xFF

    @Test fun sizesFollowA35mmFrame() {
        // 3000 px short side = 24 mm: 125 px a mm.
        assertEquals(listOf(4500 + 250, 3000 + 250), FilmBorder.size(FilmBorder.EDGE, 4500, 3000).toList())
        assertEquals(listOf(4500 + 250, 3000 + 2 * 688), FilmBorder.size(FilmBorder.STRIP, 4500, 3000).toList())
        // Portrait: the strip runs down the photo.
        assertEquals(listOf(3000 + 2 * 688, 4500 + 250), FilmBorder.size(FilmBorder.STRIP, 3000, 4500).toList())
        assertEquals(listOf(4500, 3000), FilmBorder.size(FilmBorder.OFF, 4500, 3000).toList())
    }

    @Test fun everyStockLabelCanBePrinted() {
        for (s in STOCKS) for (c in FilmBorder.label(s.id) + "0123456789>A ") assertTrue("${s.id}: '$c'", FilmBorder.Font.has(c))
        assertEquals("PORTRA 800", FilmBorder.label("portra800p2"))
        assertEquals("TRI-X", FilmBorder.label("trix"))
    }

    @Test fun stripKeepsThePhotoAndDrawsHolesAndMarkings() = runBlocking {
        val w = 600; val h = 400 // 16.7 px a mm
        val src = IntArray(w * h) { (0xFF shl 24) or 0x808080 }
        val sz = FilmBorder.size(FilmBorder.STRIP, w, h); val ow = sz[0]; val oh = sz[1]
        val out = FilmBorder.apply(src, w, h, FilmBorder.STRIP, "PORTRA 400", 12, slide = false, shade = grey)
        val ix = (ow - w) / 2; val iy = (oh - h) / 2
        // The photo is untouched away from its corners; its corners are rounded off.
        assertEquals(0x80, g(out[(iy + 200) * ow + ix + 300]))
        assertEquals(0x80, g(out[(iy + 1) * ow + ix + 300]))
        assertTrue(g(out[iy * ow + ix]) < 0x80)
        // Unexposed rebate is the film's black (the shade of no light).
        val s = h / 24f
        val rebateY = (4.5f * s).toInt()
        assertEquals(20, g(out[rebateY * ow + ix + 300]))
        // Perforations: a negative's are the deepest black; 8 a frame (38 mm with the gaps), the same on both edges.
        val holeY = ((2.0f + 0.99f) * s).toInt()
        fun holes(y: Int): Int { var n = 0; var inHole = false; for (x in 0 until ow) { val d = g(out[y * ow + x]) < 10; if (d && !inHole) n++; inHole = d }; return n }
        assertEquals(8, holes(holeY))
        assertEquals(8, holes(oh - 1 - holeY))
        // Edge markings: exposed light in the band between the film's edge and the holes.
        var lit = 0
        for (y in (0.5f * s).toInt()..(1.55f * s).toInt()) for (x in 0 until ow) if (g(out[y * ow + x]) > 60) lit++
        assertTrue("lit $lit", lit > 200)
        // A slide's perforations show the scanner's light.
        val sl = FilmBorder.apply(src, w, h, FilmBorder.STRIP, "VELVIA 100", 1, slide = true, shade = grey)
        var bright = 0
        for (x in 0 until ow) if (g(sl[holeY * ow + x]) > 230) bright++
        assertTrue("bright $bright", bright > 50)
    }

    @Test fun edgeIsAThinBandOfFilmBlack() = runBlocking {
        val w = 400; val h = 600
        val src = IntArray(w * h) { (0xFF shl 24) or 0x808080 }
        val sz = FilmBorder.size(FilmBorder.EDGE, w, h)
        val out = FilmBorder.apply(src, w, h, FilmBorder.EDGE, "X", 1, slide = false, shade = grey)
        assertEquals(20, g(out[0]))
        assertEquals(0x80, g(out[(sz[1] / 2) * sz[0] + sz[0] / 2]))
        assertEquals(FilmBorder.OFF, FilmBorder.STYLES[0])
    }

    /** Writes example borders through real looks to build/filmborder/ (set FILMBORDER_SAMPLES=1). */
    @Test fun samples() = runBlocking {
        if (System.getenv("FILMBORDER_SAMPLES") == null) return@runBlocking
        val dir = File("build/filmborder").apply { mkdirs() }
        for ((id, style) in listOf("portra400" to FilmBorder.STRIP, "velvia100" to FilmBorder.STRIP, "doublex" to FilmBorder.STRIP, "portra400" to FilmBorder.EDGE)) {
            val lut = File("src/main/assets/" + Luts.assetPath(id, false, Luts.FINISH_SCAN)).inputStream().use { Lut.parseBin(it) }
            val w = 1200; val h = 800
            // A soft colour gradient scene.
            val px = IntArray(w * h) { i ->
                val x = i % w / w.toFloat(); val y = i / w / h.toFloat()
                val r = (60 + 150 * x).toInt(); val gg = (70 + 120 * (1 - y)).toInt(); val b = (90 + 100 * y * (1 - x)).toInt()
                (0xFF shl 24) or (r shl 16) or (gg shl 8) or b
            }
            val look = Recipe(base = id).toLook(0f).copy(halation = 0f)
            Developer.processPixels(px, w, h, lut, look, 3, autoExposure = true)
            val sz = FilmBorder.size(style, w, h)
            val proc = LookProcessor(lut, look.copy(vignette = 0f), 3, sz[0], sz[1], null, false, minOf(w, h))
            val sc = ThreadLocal.withInitial { FloatArray(3) }
            val out = FilmBorder.apply(px, w, h, style, FilmBorder.label(id), 12, isSlide(id)) { l, x, y -> proc.shade(l, l, l, l, l, l, x, y, sc.get()!!) }
            val bytes = ByteArray(sz[0] * sz[1] * 3)
            for (i in out.indices) { bytes[i * 3] = (out[i] shr 16).toByte(); bytes[i * 3 + 1] = (out[i] shr 8).toByte(); bytes[i * 3 + 2] = out[i].toByte() }
            File(dir, "$id-$style.ppm").outputStream().use { it.write("P6\n${sz[0]} ${sz[1]}\n255\n".toByteArray()); it.write(bytes) }
        }
    }
}
