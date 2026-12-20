package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/**
 * 1.5.72: bloom and mist filters (Diffuse / DiffMap) on the photo path. Also writes build/diffusion (PPM files): a night
 * scene and any PPM pictures put in build/diffusion-in, without filter, with bloom and with mist.
 */
class Diffusion1572Test {
    private fun lut(id: String) = File("src/main/assets/" + Luts.assetPath(id, false)).inputStream().use { Lut.parseBin(it) }

    @Test fun uniformLightStaysEven() {
        // A flat field spreads into a flat field: the map of a constant is the constant × its weight.
        for (d in listOf(Diffuse("bloom", 0.5f, 1), Diffuse("mist", 0.5f, 2))) {
            val m = Diffuse.map(d, 40, 30, 2, 80, 60) { _, _, o -> o[0] = 0.5f; o[1] = 0.5f; o[2] = 0.5f }
            val c = floatArrayOf(0.5f, 0.5f, 0.5f)
            m.apply(33, 17, c)
            val want = 0.5f * (1f - d.loss) + 0.5f * d.weight(0.5f) * (d.ka + d.kb)
            assertEquals(want, c[1], 1e-4f)
        }
    }

    @Test fun bloomKeepsShadowsMistLiftsThem() {
        // Dark frame with one bright lamp in the middle.
        val w = 200; val h = 150
        fun lit(x: Int, y: Int) = if (abs(x - 100) < 4 && abs(y - 75) < 4) 4f else 0.02f
        for (kind in listOf("bloom", "mist")) {
            val d = Diffuse(kind, 0.6f, 1)
            val m = Diffuse.map(d, w, h, 1, w, h) { x, y, o -> val v = lit(x, y); o[0] = v; o[1] = v; o[2] = v }
            val near = floatArrayOf(0.02f, 0.02f, 0.02f).also { m.apply(110, 75, it) }
            val far = floatArrayOf(0.02f, 0.02f, 0.02f).also { m.apply(5, 5, it) }
            assertTrue("$kind glows next to the lamp: ${near[1]}", near[1] > 0.05f)
            if (kind == "bloom") assertTrue("bloom leaves far shadows alone: ${far[1]}", abs(far[1] - 0.02f) < 0.004f)
            else assertTrue("mist lifts far shadows less than near: ${far[1]} < ${near[1]}", far[1] < near[1])
        }
    }

    @Test fun offIsOff() {
        val d = Diffuse("bloom", 0f, 1)
        assertTrue(!d.on)
        assertEquals(0f, d.loss); assertEquals(0f, d.ka); assertEquals(0f, d.kb)
    }

    private fun night(w: Int, h: Int): IntArray = IntArray(w * h) { i ->
        val x = i % w; val y = i / w
        var r = 10 + y * 18 / h; var g = 12 + y * 16 / h; var b = 22 + y * 14 / h
        // a lit window and a door
        if (x in 120..260 && y in 170..300) { r = 220; g = 170; b = 110 }
        if (x in 300..330 && y in 230..420) { r = 70; g = 60; b = 50 }
        // street lamps and a neon strip
        for ((lx, ly) in listOf(450 to 140, 600 to 160, 700 to 190)) { val dx = x - lx; val dy = y - ly; if (dx * dx + dy * dy < 49) { r = 255; g = 250; b = 235 } }
        if (y in 330..336 && x in 420..720) { r = 255; g = 70; b = 150 }
        // ground and a figure
        if (y > 430) { r = 30; g = 28; b = 26 }
        if (x in 560..590 && y in 330..470) { r = 8; g = 8; b = 9 }
        (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
    }

    private fun readPpm(f: File): Triple<IntArray, Int, Int>? {
        val b = f.readBytes()
        val head = String(b, 0, minOf(64, b.size), Charsets.US_ASCII).split(Regex("\\s+"))
        if (head[0] != "P6") return null
        val w = head[1].toInt(); val h = head[2].toInt()
        val off = b.size - w * h * 3
        return Triple(IntArray(w * h) { i -> val o = off + i * 3
            (0xFF shl 24) or ((b[o].toInt() and 0xFF) shl 16) or ((b[o + 1].toInt() and 0xFF) shl 8) or (b[o + 2].toInt() and 0xFF) }, w, h)
    }

    private fun writePpm(f: File, px: IntArray, w: Int, h: Int) {
        val head = "P6\n$w $h\n255\n".toByteArray(Charsets.US_ASCII)
        val b = ByteArray(head.size + w * h * 3)
        System.arraycopy(head, 0, b, 0, head.size)
        for (i in px.indices) { val o = head.size + i * 3; b[o] = (px[i] shr 16).toByte(); b[o + 1] = (px[i] shr 8).toByte(); b[o + 2] = px[i].toByte() }
        f.writeBytes(b)
    }

    @Test fun renderSamples() = runBlocking {
        val out = File("build/diffusion").apply { mkdirs() }
        val inputs = ArrayList<Pair<String, Triple<IntArray, Int, Int>>>()
        inputs += "night" to Triple(night(768, 512), 768, 512)
        File("build/diffusion-in").listFiles()?.filter { it.name.endsWith(".ppm") }?.sortedBy { it.name }?.forEach { f ->
            readPpm(f)?.let { inputs += f.nameWithoutExtension to it }
        }
        val variants = listOf<Pair<String, Diffuse?>>("a_none" to null, "b_bloom40" to Diffuse("bloom", 0.4f, 1), "c_bloom100L" to Diffuse("bloom", 1f, 2),
            "d_mist35" to Diffuse("mist", 0.35f, 1), "e_mist75W" to Diffuse("mist", 0.75f, 2))
        val lt = lut("portra400")
        val look = LookLibrary.filmDefault("portra400").toLook(0f).copy(grain = 0f)
        for ((name, img) in inputs) {
            val (src, w, h) = img
            for (v in variants) {
                val px = src.copyOf()
                Developer.processPixels(px, w, h, lt, look, 1, autoExposure = true, diffuse = listOfNotNull(v.second))
                writePpm(File(out, "${name}_${v.first}.ppm"), px, w, h)
            }
        }
    }
}

/**
 * 1.5.72: writes build/diffparity/case.json: a test image (camera codes) and the CPU's diffusion maps for it
 * (Diffuse.map over every pixel, sRGB decode, highlight stretch, white balance × gain). An outside script runs the
 * preview's DIFF_FS + DBOX_FS passes on the same image in headless WebGL2 and compares the maps.
 */
class DiffusionParity1572Test {
    @Test fun writeCase() {
        val w = 256; val h = 192
        val rnd = java.util.Random(3)
        val px = IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            val (r, g, b) = when {
                (x - 60) * (x - 60) + (y - 50) * (y - 50) < 36 -> Triple(255, 250, 240)
                x in 150..200 && y in 100..140 -> Triple(240, 190, 120)
                y > 160 -> Triple(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256))
                else -> Triple(20 + x / 8, 25 + y / 8, 40)
            }
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val wb = floatArrayOf(1.1f * 2f, 2f, 0.9f * 2f)
        val dl = CamDecode.SRGB.lin
        val c = FloatArray(3)
        val sb = StringBuilder("{\"w\":$w,\"h\":$h,\"wb\":[${wb.joinToString(",")}],\"px\":[")
        sb.append(px.joinToString(",") { (it and 0xFFFFFF).toString() }).append("],\"cases\":[")
        val cases = listOf(Diffuse("bloom", 0.5f, 1), Diffuse("mist", 0.5f, 2))
        for ((n, d) in cases.withIndex()) {
            val m = Diffuse.map(d, w, h, 1, w, h) { x, y, o ->
                val p = px[y * w + x]
                Developer.highlights(dl[0][(p shr 16) and 0xFF], dl[1][(p shr 8) and 0xFF], dl[2][p and 0xFF], c)
                for (k in 0..2) o[k] = c[k] * wb[k]
            }
            if (n > 0) sb.append(",")
            sb.append("{\"mist\":${if (d.mist) 1 else 0},\"mw\":${m.mw},\"mh\":${m.mh},\"ra\":${d.radius(d.sigmaA, h)},\"rb\":${d.radius(d.sigmaB, h)},")
            sb.append("\"a\":[${m.a!!.joinToString(",") { "%.5g".format(java.util.Locale.US, it) }}],")
            sb.append("\"b\":[${m.b!!.joinToString(",") { "%.5g".format(java.util.Locale.US, it) }}]}")
        }
        sb.append("]}")
        File("build/diffparity").apply { mkdirs() }.resolve("case.json").writeText(sb.toString())
    }
}
