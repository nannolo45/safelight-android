package dev.spektracam.desktop

import dev.spektracam.*
import java.awt.RenderingHints
import java.awt.color.ColorSpace
import java.awt.image.BufferedImage
import java.awt.image.ColorConvertOp
import java.awt.image.DataBufferInt
import java.awt.image.DirectColorModel
import java.awt.image.Raster
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageOutputStream

/** JPEGs in and out, as Android does them for the phone. */
object Pictures {
    class Small(val px: IntArray, val w: Int, val h: Int)

    /** The JPEG at 1/8 size in sRGB, each pixel the mean of its 8×8 block (what the phone's decoder gives at that size). */
    fun eighth(f: File): Small? {
        val src = (if (f.exists()) ImageIO.read(f) else null) ?: return null
        val n = src.raster.numBands; if (n < 3) return null
        val w = (src.width + 7) / 8; val h = (src.height + 7) / 8
        val out = BufferedImage(src.colorModel, src.colorModel.createCompatibleWritableRaster(w, h), false, null)
        val row = IntArray(src.width * 8 * n); val px = IntArray(n)
        for (y in 0 until h) {
            val rows = minOf(8, src.height - y * 8)
            src.raster.getPixels(0, y * 8, src.width, rows, row)
            for (x in 0 until w) {
                val cols = minOf(8, src.width - x * 8); px.fill(0)
                for (j in 0 until rows) for (i in 0 until cols) for (c in 0 until n) px[c] += row[(j * src.width + x * 8 + i) * n + c]
                for (c in 0 until n) px[c] = (px[c] + rows * cols / 2) / (rows * cols)
                out.raster.setPixel(x, y, px)
            }
        }
        val rgb = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        if (src.colorModel.colorSpace.isCS_sRGB) rgb.createGraphics().apply { drawImage(out, 0, 0, null); dispose() }
        else ColorConvertOp(ColorSpace.getInstance(ColorSpace.CS_sRGB), null).filter(out, rgb)
        return Small(rgb.getRGB(0, 0, w, h, null, 0, w), w, h)
    }

    /** Halved (each pixel the mean of four) while that keeps it at least 1/[by] of its size. */
    private fun halve(from: BufferedImage, by: Int): BufferedImage {
        var img = from; var k = by
        while (k >= 2) {
            val half = BufferedImage(maxOf(1, img.width / 2), maxOf(1, img.height / 2), BufferedImage.TYPE_INT_RGB)
            half.createGraphics().apply {
                setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                drawImage(img, 0, 0, half.width, half.height, null); dispose()
            }
            img = half; k /= 2
        }
        return img
    }

    /** A small picture for the window, upright by its EXIF turn. */
    fun thumb(f: File, side: Int): BufferedImage? = try {
        ImageIO.createImageInputStream(f).use { s ->
            val r = ImageIO.getImageReaders(s).asSequence().firstOrNull() ?: return null
            r.input = s
            val k = maxOf(1, minOf(r.getWidth(0), r.getHeight(0)) / side)
            // A few samples per thumbnail pixel, then their mean: single samples of a grainy photo look like snow.
            val fine = maxOf(1, k / 4)
            val small = halve(r.read(0, r.defaultReadParam.apply { setSourceSubsampling(fine, fine, 0, 0) }), k / fine)
            r.dispose()
            val turn = Exif.orientation(f)
            val rgb = BufferedImage(if (turn in 5..8) small.height else small.width, if (turn in 5..8) small.width else small.height, BufferedImage.TYPE_INT_RGB)
            rgb.createGraphics().apply {
                setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                when (turn) { 3 -> { translate(rgb.width, rgb.height); rotate(Math.PI) }; 6 -> { translate(rgb.width, 0); rotate(Math.PI / 2) }; 8 -> { translate(0, rgb.height); rotate(-Math.PI / 2) } }
                drawImage(small, 0, 0, null); dispose()
            }
            rgb
        }
    } catch (e: Exception) { null }

    fun write(p: ComputerDevelop.Picture, job: ComputerJob, out: File) {
        val model = DirectColorModel(24, 0xFF0000, 0xFF00, 0xFF)
        val raster = Raster.createPackedRaster(DataBufferInt(p.pixels, p.pixels.size), p.w, p.h, p.w, intArrayOf(0xFF0000, 0xFF00, 0xFF), null)
        val img = BufferedImage(model, raster, false, null)
        val buf = ByteArrayOutputStream(8 shl 20)
        val w = ImageIO.getImageWritersByFormatName("jpeg").next()
        w.output = MemoryCacheImageOutputStream(buf)
        val par = w.defaultWriteParam.apply { compressionMode = ImageWriteParam.MODE_EXPLICIT; compressionQuality = job.quality.coerceIn(1, 100) / 100f }
        w.write(null, IIOImage(img, null, null), par)
        (w.output as MemoryCacheImageOutputStream).flush(); w.dispose()
        val b = buf.toByteArray()
        out.outputStream().buffered().use { o ->
            o.write(b, 0, 2)
            segment(o, 0xE1, "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + Exif.of(job))
            if (job.p3) segment(o, 0xE2, "ICC_PROFILE\u0000".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(1, 1) + P3Profile.bytes)
            o.write(b, 2, b.size - 2)
        }
    }

    private fun segment(o: java.io.OutputStream, id: Int, b: ByteArray) { val n = b.size + 2; o.write(0xFF); o.write(id); o.write(n shr 8); o.write(n and 255); o.write(b) }
}

/** The few EXIF fields of a finished photo. The phone fills in the rest (place, camera) from its own JPEG when it takes the photo back. */
object Exif {
    fun of(j: ComputerJob): ByteArray {
        val base = baseById(j.recipe.base)
        val at = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(j.takenAt))
        val desc = "${j.title} - base ${base.name} - from RAW - ${Recipe.shareCode(j.title, j.recipe)}" + if (base.film) " - simulated with spektrafilm by Andrea Volpato (CC BY-SA 4.0)" else ""
        fun ascii(s: String) = s.map { if (it.code in 32..126) it else '?' }.joinToString("").toByteArray(Charsets.US_ASCII) + 0
        fun short(v: Int) = bb(2).putShort(v.toShort()).array()
        fun ratio(a: Long, b: Long) = bb(8).putInt(a.toInt()).putInt(b.toInt()).array()
        class E(val tag: Int, val type: Int, val n: Int, val v: ByteArray)
        val exif = listOfNotNull(
            j.exposureNs?.let { E(0x829A, 5, 1, if (it < 1_000_000_000L) ratio(1_000_000L, (1e15 / it).toLong().coerceIn(1, Int.MAX_VALUE.toLong())) else ratio(it / 1_000_000, 1000)) },
            E(0x829D, 5, 1, ratio((j.fNumber * 100).toLong(), 100)),
            j.iso?.let { E(0x8827, 3, 1, short(it.coerceAtMost(65535))) },
            E(0x9003, 2, 20, ascii(at)))
        val d = ascii(desc); val sw = ascii("Safelight ${j.app} on a computer (spektrafilm 0.3.4 film data)")
        val ifd0 = listOf(E(0x010E, 2, d.size, d), E(0x0112, 3, 1, short(1)), E(0x0131, 2, sw.size, sw), E(0x0132, 2, 20, ascii(at)), E(0x8769, 4, 1, ByteArray(4)))
        fun size(l: List<E>) = 6 + 12 * l.size + l.sumOf { if (it.v.size > 4) it.v.size + (it.v.size and 1) else 0 }
        val at1 = 8 + size(ifd0)
        val b = bb(at1 + size(exif)).put("II".toByteArray()).putShort(42).putInt(8)
        for ((l, from) in listOf(ifd0 to 8, exif to at1)) {
            var data = from + 6 + 12 * l.size
            b.position(from); b.putShort(l.size.toShort())
            for (e in l) {
                b.putShort(e.tag.toShort()).putShort(e.type.toShort()).putInt(e.n)
                if (e.tag == 0x8769) b.putInt(at1)
                else if (e.v.size <= 4) b.put(e.v.copyOf(4))
                else { b.putInt(data); val p = b.position(); b.position(data); b.put(e.v); b.position(p); data += e.v.size + (e.v.size and 1) }
            }
            b.putInt(0)
        }
        return b.array()
    }
    private fun bb(n: Int): ByteBuffer = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)

    /** The orientation tag of a JPEG, 1 = upright. */
    fun orientation(f: File): Int = try {
        val b = f.inputStream().use { it.readNBytes(128 * 1024) }
        var i = 2; var r = 1
        while (i + 10 < b.size && b[i] == 0xFF.toByte()) {
            val id = b[i + 1].toInt() and 255; val n = ((b[i + 2].toInt() and 255) shl 8) or (b[i + 3].toInt() and 255)
            if (id == 0xDA) break
            if (id == 0xE1 && String(b, i + 4, 4, Charsets.US_ASCII) == "Exif") {
                val t = ByteBuffer.wrap(b, i + 10, minOf(n - 8, b.size - i - 10)).slice()
                t.order(if (t.get(0) == 'M'.code.toByte()) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN)
                val o = t.getInt(4)
                for (k in 0 until t.getShort(o)) if ((t.getShort(o + 2 + 12 * k).toInt() and 0xFFFF) == 0x0112) r = t.getShort(o + 10 + 12 * k).toInt()
                break
            }
            i += n + 2
        }
        if (r in 1..8) r else 1
    } catch (e: Exception) { 1 }
}

/** Display P3 as an ICC profile (Java has none): D50-adapted primaries and the sRGB curve. */
object P3Profile {
    val bytes: ByteArray by lazy {
        fun be(n: Int) = ByteBuffer.allocate(n)
        fun s15(vararg v: Double) = be(v.size * 4).also { b -> v.forEach { b.putInt(Math.round(it * 65536).toInt()) } }.array()
        fun xyz(vararg v: Double) = "XYZ ".toByteArray() + ByteArray(4) + s15(*v)
        fun text(s: String): ByteArray { val u = s.toByteArray(Charsets.UTF_16BE); return be(28 + u.size).put("mluc".toByteArray()).putInt(0).putInt(1).putInt(12).put("enUS".toByteArray()).putInt(u.size).putInt(28).put(u).array() }
        val trc = "para".toByteArray() + ByteArray(4) + byteArrayOf(0, 3, 0, 0) + s15(2.4, 1 / 1.055, 0.055 / 1.055, 1 / 12.92, 0.04045)
        val tags = listOf("desc" to text("Display P3"), "cprt" to text("No copyright, use freely"), "wtpt" to xyz(0.9642, 1.0, 0.8249),
            "rXYZ" to xyz(0.51512, 0.2412, -0.00105), "gXYZ" to xyz(0.29198, 0.69225, 0.04189), "bXYZ" to xyz(0.1571, 0.06657, 0.78407),
            "rTRC" to trc, "gTRC" to trc, "bTRC" to trc,
            "chad" to "sf32".toByteArray() + ByteArray(4) + s15(1.04788, 0.02292, -0.05022, 0.02959, 0.99048, -0.01707, -0.00925, 0.01508, 0.75168))
        val head = 128 + 4 + 12 * tags.size
        val size = head + tags.sumOf { (it.second.size + 3) / 4 * 4 }
        val b = be(size)
        b.putInt(size).putInt(0).putInt(0x04000000).put("mntrRGB XYZ ".toByteArray())
        for (v in intArrayOf(2022, 1, 1, 0, 0, 0)) b.putShort(v.toShort())
        b.put("acsp".toByteArray()); b.position(68); b.put(s15(0.9642, 1.0, 0.8249))
        b.position(128); b.putInt(tags.size)
        var at = head
        for ((n, d) in tags) { b.put(n.toByteArray()).putInt(at).putInt(d.size); val p = b.position(); b.position(at); b.put(d); b.position(p); at += (d.size + 3) / 4 * 4 }
        b.array()
    }
}
