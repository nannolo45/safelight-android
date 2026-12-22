package dev.spektracam

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** 1.5.149: the Standard camera look (the phone's own processing) and reading QR codes with it. */
class PhoneLook15149Test {
    private val id = LookLibrary.PHONE_ENTRY.id
    private fun lib() = LookLibrary.parse("l1|Mine|b=portra400;c=2", "", null, null)

    // ---------- the look ----------

    @Test fun builtInAndKept() {
        val l = lib()
        l.activate(id)
        assertTrue(l.active!!.builtIn && l.working.phone)
        val back = LookLibrary.parse(l.serializeLooks(), l.serializeSlots(), l.activeId, l.working.encode())
        assertEquals(id, back.activeId); assertTrue(back.working.phone); assertFalse(back.modified)
        assertEquals(PHONE_BASE.id, Recipe.decode(LookLibrary.PHONE_ENTRY.recipe.encode())!!.base)
        assertTrue(id in l.folderLooks(l.folderById(LookFolder.FILM)!!).map { it.id })
    }

    @Test fun nothingActsOnThePicture() {
        val r = Recipe(base = PHONE_BASE.id, contrast = 5, saturation = -5, grain = 100, halation = 100, sharpen = 100, vignette = 50, fade = 100, bleach = 100)
        val k = r.toLook(1f)
        assertEquals(1f, k.ev, 0f)
        assertEquals(LookLibrary.PHONE_ENTRY.recipe.toLook(1f), k)
        val w = 64; val h = 48
        val src = IntArray(w * h) { i -> (0xFF shl 24) or ((i * 7 % 256) shl 16) or ((i * 3 % 256) shl 8) or (i % 256) }
        val px = src.copyOf()
        kotlinx.coroutines.runBlocking { Developer.processPixels(px, w, h, BaseLuts.generate(PHONE_BASE.id, false), k, 1, Calibration.identity(), false, autoExposure = true) }
        for (i in px.indices) for (s in listOf(16, 8, 0)) assertTrue("pixel $i", abs(((px[i] shr s) and 255) - ((src[i] shr s) and 255)) <= 1)
    }

    @Test fun withoutAPhonePictureItIsNoLook() {
        assertEquals(Recipe.NONE.toLook(0.5f), LookLibrary.PHONE_ENTRY.recipe.simLook(0.5f))
        val film = LookLibrary.FILM_LOOKS.first().recipe
        assertEquals(film.toLook(0f), film.simLook(0f))
    }

    /** 1.5.150 (Tom): not under Film types at all any more; it has the Phone view (Views15150Test). */
    @Test fun onTheStripUnderAllOnly() {
        val l = lib()
        fun has(set: String, light: String = LookTypes.ANY, chroma: String = LookTypes.ANY) =
            StripViews.looks(l, emptyList(), LookTypes.VIEW_TYPES, set, light, chroma).any { it.id == id }
        assertFalse(has(LookTypes.ANY)); assertFalse(has(LookTypes.ANY, chroma = LookTypes.CHROMA_COLOUR))
        for (s in listOf(LookTypes.COLOUR, LookTypes.CINE, LookTypes.SLIDE, LookTypes.STYLED)) assertFalse(s, has(s))
        assertFalse(has(LookTypes.ANY, chroma = LookTypes.CHROMA_BW)); assertFalse(has(LookTypes.ANY, light = LookTypes.TUNGSTEN))
    }

    @Test fun pickingAStockLeavesIt() {
        val l = lib(); l.activate(id)
        l.changeStock("portra400")
        assertEquals("film:portra400", l.activeId); assertFalse(l.modified)
        l.activate("l1"); l.changeStock("gold200")
        assertEquals("l1", l.activeId); assertEquals("gold200", l.working.base); assertEquals(2, l.working.contrast)
        l.replace(id, recipe = Recipe(base = "gold200"))
        assertTrue(l.byId(id)!!.recipe.phone)
    }

    @Test fun exposureDialInCameraSteps() {
        assertEquals(6, compSteps(1f, 1f / 6f, -24, 24)); assertEquals(-3, compSteps(-1f, 1f / 3f, -9, 9))
        assertEquals(12, compSteps(3f, 1f / 6f, -12, 12)); assertEquals(0, compSteps(1f, 0f, -12, 12)); assertEquals(0, compSteps(2f, 0.5f, 0, 0))
    }

    @Test fun wholeFramesStayByteForByte() {
        assertTrue(phoneJpegAsIs(4096, 3072, Frames.ratioOf("4:3"), false))
        assertFalse(phoneJpegAsIs(4096, 3072, Frames.ratioOf("4:3"), true))
        assertFalse(phoneJpegAsIs(4096, 3072, Frames.ratioOf("16:9"), false))
        assertFalse(phoneJpegAsIs(-1, -1, Frames.ratioOf("4:3"), false))
    }

    // ---------- QR ----------

    /** A code [size] px wide, turned by [deg], in a 1080 × 1440 grey picture with noise. */
    private fun scene(text: String, size: Int, deg: Double, dark: Int = 30, light: Int = 205): IntArray {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 4))
        val w = 1080; val h = 1440; val a = Math.toRadians(deg); val rnd = java.util.Random(1)
        return IntArray(w * h) { i ->
            val x = i % w - w / 2.0; val y = i / w - h / 2.0
            val u = ((cos(a) * x + sin(a) * y) / size + 0.5) * m.width; val v = ((-sin(a) * x + cos(a) * y) / size + 0.5) * m.height
            val base = if (u >= 0 && v >= 0 && u < m.width && v < m.height) (if (m[u.toInt(), v.toInt()]) dark else light) else 120
            val c = (base + rnd.nextGaussian() * 8).toInt().coerceIn(0, 255)
            (0xFF shl 24) or (c shl 16) or (c shl 8) or c
        }
    }

    @Test fun readsCodes() {
        val t = "https://www.example.com/menu?table=12"
        for ((size, deg) in listOf(700 to 0.0, 220 to 0.0, 400 to 17.0, 400 to 90.0, 300 to 200.0)) assertEquals("$size px at $deg°", t, QrCodes.decode(scene(t, size, deg), 1080, 1440))
        assertEquals("light on dark", t, QrCodes.decode(scene(t, 400, 0.0, dark = 220, light = 20), 1080, 1440))
        assertNull(QrCodes.decode(IntArray(1080 * 1440) { 0xFF808080.toInt() }, 1080, 1440))
    }

    @Test fun knowsWhatACodeHolds() {
        QrCodes.parse("https://www.Example.com/a").let { assertEquals(QrCodes.Kind.LINK, it.kind); assertEquals("example.com", it.short) }
        assertEquals("the real host is shown", "evil.example", QrCodes.parse("https://bank.com@evil.example/login").short)
        assertEquals("https://www.example.com", QrCodes.parse("www.example.com").uri)
        QrCodes.parse("WIFI:T:WPA;S:Caf\\;e;P:p\\:a\\\\ss;H:true;;").let {
            assertEquals(QrCodes.Kind.WIFI, it.kind); assertEquals(QrCodes.Wifi("Caf;e", "p:a\\ss", "WPA", true), it.wifi); assertNull(it.uri)
        }
        assertEquals("", QrCodes.parse("WIFI:T:nopass;S:Guest;;").wifi!!.security)
        assertEquals(QrCodes.Kind.TEXT, QrCodes.parse("WIFI:broken").kind)
        assertEquals(QrCodes.Kind.PHONE, QrCodes.parse("tel:+3902123").kind)
        assertEquals("smsto:123", QrCodes.parse("SMSTO:123:hello").uri)
        assertEquals(QrCodes.Kind.PLACE, QrCodes.parse("geo:45.1,9.2?z=3").kind)
        for (s in listOf("javascript:alert(1)", "intent://x#Intent;end", "file:///sdcard/a", "just words")) QrCodes.parse(s).let { assertEquals(s, QrCodes.Kind.TEXT, it.kind); assertNull(it.uri) }
        assertNotNull(QrCodes.parse("https://").short)
    }
}
