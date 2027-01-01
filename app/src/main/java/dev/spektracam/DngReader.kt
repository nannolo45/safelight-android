package dev.spektracam

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 1.5.101 (Tom: develop older photos again with another look): reads a DNG that Safelight saved (Android DngCreator:
 * uncompressed 16-bit CFA strips, colour calibration, AsShotNeutral, lens-shading GainMaps in OpcodeList2) back into
 * a [RawFrame] that [RawDeveloper] develops exactly as at capture.
 *
 * Only what DngCreator writes is supported (one uncompressed CFA image, 2×2 pattern); anything else is refused with
 * a message instead of developing garbage.
 */
object DngReader {

    class Dng(
        val frame: RawFrame,
        /** EXIF orientation (1, 3, 6, 8; 2/4/5/7 mirrored). */
        val orientation: Int,
        val iso: Int?,
        val exposureNs: Long?,
        val fNumber: Float?,
        /** "yyyy:MM:dd HH:mm:ss" as written by the camera, or null. */
        val dateTime: String?,
        /** AsShotNeutral (camera RGB, G = 1): the light Safelight measured at capture. */
        val neutral: FloatArray,
        val cm1: FloatArray?, val cm2: FloatArray?, val fm1: FloatArray?, val fm2: FloatArray?,
        val ill1: Int, val ill2: Int,
    ) {
        /** The same samples balanced for another light [n] (camera RGB, G = 1): gains and colour matrix follow it. */
        fun withNeutral(n: FloatArray, f: RawFrame = frame): RawFrame {
            val rgbGain = FloatArray(3) { n[1] / n[it] }
            val ccm = SensorColor.ccm(fm1, fm2, cm1, cm2, ill1, ill2, n) ?: f.ccm
            return RawFrame(f.w, f.h, f.data, f.cfaColor, f.black, f.white, FloatArray(4) { rgbGain[f.cfaColor[it]] }, ccm, f.shading).also {
                it.noiseS = f.noiseS; it.noiseO = f.noiseO; it.diag = f.diag
            }
        }

        /** Colour temperature of [n] through the sensor's matrices (NaN without calibration). */
        fun kelvinOf(n: FloatArray): Float = SensorColor.cctOf(cm1, cm2, ill1, ill2, n)

        /** Clockwise rotation and mirror, as [RawDeveloper.develop] takes them. */
        val rotation: Int get() = when (orientation) { 6, 7 -> 90; 3, 4 -> 180; 8, 5 -> 270; else -> 0 }
        val mirror: Boolean get() = orientation in setOf(2, 4, 5, 7)
    }

    class Unsupported(msg: String) : Exception(msg)

    private class Entry(val tag: Int, val type: Int, val count: Int, val valueAt: Int)

    /** 1.5.206: everything but the samples of a DNG whose last [w] × [h] samples are the picture ([ShotStore]); its frame is empty. */
    fun header(f: java.io.File, w: Int, h: Int): Dng {
        val n = f.length() - w * h * 2L
        if (n !in 16L..(32L shl 20)) throw Unsupported("Not a DNG")
        return read(ByteArray(n.toInt()).also { b -> java.io.DataInputStream(f.inputStream()).use { it.readFully(b) } }, samples = false)
    }

    fun read(bytes: ByteArray, samples: Boolean = true): Dng {
        if (bytes.size < 16) throw Unsupported("Not a DNG")
        val order = when {
            bytes[0] == 'I'.code.toByte() && bytes[1] == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
            bytes[0] == 'M'.code.toByte() && bytes[1] == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN
            else -> throw Unsupported("Not a DNG")
        }
        val bb = ByteBuffer.wrap(bytes).order(order)
        if ((bb.getShort(2).toInt() and 0xFFFF) != 42) throw Unsupported("Not a DNG")

        fun size(type: Int) = when (type) { 1, 2, 6, 7 -> 1; 3, 8 -> 2; 4, 9, 11 -> 4; 5, 10, 12 -> 8; else -> 1 }
        fun ifd(at: Int): Map<Int, Entry> {
            if (at < 8 || at + 2 > bytes.size) return emptyMap()
            val n = bb.getShort(at).toInt() and 0xFFFF
            val out = HashMap<Int, Entry>()
            for (i in 0 until n) {
                val e = at + 2 + i * 12
                if (e + 12 > bytes.size) break
                val tag = bb.getShort(e).toInt() and 0xFFFF
                val type = bb.getShort(e + 2).toInt() and 0xFFFF
                val count = bb.getInt(e + 4)
                val total = size(type).toLong() * count
                val where = if (total <= 4) e + 8 else bb.getInt(e + 8)
                out[tag] = Entry(tag, type, count, where)
            }
            return out
        }
        fun num(e: Entry, i: Int): Double = when (e.type) {
            1, 7 -> (bytes[e.valueAt + i].toInt() and 0xFF).toDouble()
            6 -> bytes[e.valueAt + i].toDouble()
            3 -> (bb.getShort(e.valueAt + i * 2).toInt() and 0xFFFF).toDouble()
            8 -> bb.getShort(e.valueAt + i * 2).toDouble()
            4 -> (bb.getInt(e.valueAt + i * 4).toLong() and 0xFFFFFFFFL).toDouble()
            9 -> bb.getInt(e.valueAt + i * 4).toDouble()
            5 -> { val n = bb.getInt(e.valueAt + i * 8).toLong() and 0xFFFFFFFFL; val d = bb.getInt(e.valueAt + i * 8 + 4).toLong() and 0xFFFFFFFFL; if (d == 0L) 0.0 else n.toDouble() / d }
            10 -> { val n = bb.getInt(e.valueAt + i * 8); val d = bb.getInt(e.valueAt + i * 8 + 4); if (d == 0) 0.0 else n.toDouble() / d }
            11 -> bb.getFloat(e.valueAt + i * 4).toDouble()
            12 -> bb.getDouble(e.valueAt + i * 8)
            else -> 0.0
        }
        fun Map<Int, Entry>.d(tag: Int, i: Int = 0) = this[tag]?.takeIf { i < it.count }?.let { num(it, i) }
        fun Map<Int, Entry>.arr(tag: Int, n: Int) = this[tag]?.takeIf { it.count >= n }?.let { e -> FloatArray(n) { num(e, it).toFloat() } }
        fun Map<Int, Entry>.text(tag: Int) = this[tag]?.takeIf { it.type == 2 }?.let { e ->
            String(bytes, e.valueAt, e.count.coerceAtMost(bytes.size - e.valueAt)).trimEnd('\u0000', ' ') }

        val ifd0 = ifd(bb.getInt(4))
        // The raw image: IFD0 for DngCreator, or a SubIFD whose NewSubfileType is 0 (full-resolution image).
        val image = if ((ifd0.d(TAG_SUBFILE)?.toInt() ?: 0) == 0 && ifd0.containsKey(TAG_STRIP_OFFSETS)) ifd0
            else ifd0[TAG_SUB_IFDS]?.let { s -> (0 until s.count).map { ifd(num(s, it).toInt()) }.firstOrNull { (it.d(TAG_SUBFILE)?.toInt() ?: 0) == 0 } }
            ?: throw Unsupported("No RAW image in this DNG")
        val exif = ifd0.d(TAG_EXIF_IFD)?.let { ifd(it.toInt()) } ?: emptyMap()

        val w = image.d(TAG_WIDTH)?.toInt() ?: throw Unsupported("No image width")
        val h = image.d(TAG_HEIGHT)?.toInt() ?: throw Unsupported("No image height")
        if ((image.d(TAG_COMPRESSION)?.toInt() ?: 1) != 1) throw Unsupported("Compressed DNGs aren't supported")
        if ((image.d(TAG_BITS)?.toInt() ?: 16) != 16) throw Unsupported("Only 16-bit DNGs are supported")
        if ((image.d(TAG_PHOTOMETRIC)?.toInt() ?: 32803) != 32803) throw Unsupported("Not a CFA (Bayer) DNG")
        val reps = image[TAG_CFA_REPEAT]?.let { e -> num(e, 0).toInt() to num(e, 1).toInt() } ?: (2 to 2)
        if (reps != 2 to 2) throw Unsupported("Unsupported colour filter pattern")
        val pat = image[TAG_CFA_PATTERN]?.takeIf { it.count >= 4 }?.let { e -> IntArray(4) { num(e, it).toInt() } }
            ?: throw Unsupported("No colour filter pattern")
        if (pat.any { it !in 0..2 }) throw Unsupported("Unsupported colour filter pattern")

        // Samples, strip by strip, row-contiguous.
        val offs = image[TAG_STRIP_OFFSETS]!!
        val counts = image[TAG_STRIP_COUNTS] ?: throw Unsupported("No strip sizes")
        val data = ShortArray(if (samples) w * h else 0)
        var k = 0
        if (samples) for (s in 0 until offs.count) {
            val at = num(offs, s).toLong().toInt()
            val n = (num(counts, s).toLong() / 2).toInt()
            if (at < 0 || at + n * 2L > bytes.size) throw Unsupported("The DNG is cut short")
            val sb = ByteBuffer.wrap(bytes, at, n * 2).order(order).asShortBuffer()
            val take = minOf(n, data.size - k)
            sb.get(data, k, take)
            k += take
        }
        if (k < data.size) throw Unsupported("The DNG is cut short")

        // Black level: BlackLevelRepeatDim (2×2) values, or one value for all.
        val blackE = image[TAG_BLACK]
        val black = FloatArray(4) { p -> blackE?.let { e -> num(e, if (e.count >= 4) p else 0).toFloat() } ?: 0f }
        val white = image.d(TAG_WHITE)?.toFloat() ?: 1023f

        // White balance: gains = green-normalised inverse of AsShotNeutral (Safelight writes its own light there).
        val neutral = ifd0.arr(TAG_AS_SHOT_NEUTRAL, 3)?.takeIf { n -> n.all { it > 0f } } ?: floatArrayOf(0.5f, 1f, 0.6f)
        val rgbGain = FloatArray(3) { neutral[1] / neutral[it] }
        val gains = FloatArray(4) { rgbGain[pat[it]] }

        val cm1 = ifd0.arr(TAG_CM1, 9); val cm2 = ifd0.arr(TAG_CM2, 9)
        val fm1 = ifd0.arr(TAG_FM1, 9); val fm2 = ifd0.arr(TAG_FM2, 9)
        val ill1 = ifd0.d(TAG_ILL1)?.toInt() ?: 21; val ill2 = ifd0.d(TAG_ILL2)?.toInt() ?: 17
        val ccm = SensorColor.ccm(fm1, fm2, cm1, cm2, ill1, ill2, neutral) ?: floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

        val shading = (image[TAG_OPCODES2] ?: ifd0[TAG_OPCODES2])?.let { gainMaps(bytes, it.valueAt, it.count, w, h) }

        val frame = RawFrame(w, h, data, pat, black, white, gains, ccm, shading)
        // Noise model from NoiseProfile (scale, offset per channel; averaged), else the same estimate as capture.
        val iso = exif.d(TAG_ISO)?.toInt() ?: ifd0.d(TAG_ISO)?.toInt()
        val np = (image[TAG_NOISE_PROFILE] ?: ifd0[TAG_NOISE_PROFILE])?.takeIf { it.count >= 2 }
        val isoF = (iso ?: 100).toFloat()
        val estS = 1.7e-4f * isoF / 100f
        val estO = (0.0052f * isoF / 6400f).coerceAtLeast(4e-4f).let { it * it }
        if (np != null) {
            val pairs = np.count / 2
            frame.noiseS = maxOf((0 until pairs).map { num(np, it * 2) }.average().toFloat(), estS)
            frame.noiseO = maxOf((0 until pairs).map { num(np, it * 2 + 1) }.average().toFloat(), estO)
        } else { frame.noiseS = estS; frame.noiseO = estO }
        frame.diag = "DNG ${w}x$h cfa ${pat.joinToString("")} black ${black.joinToString { "%.0f".format(it) }} white $white neutral ${neutral.joinToString { "%.3f".format(it) }} shading ${shading?.let { "${it.rows}x${it.cols}" } ?: "none"}\n"

        val expS = exif.d(TAG_EXPOSURE) ?: ifd0.d(TAG_EXPOSURE)
        return Dng(
            frame,
            orientation = ifd0.d(TAG_ORIENTATION)?.toInt() ?: 1,
            iso = iso,
            exposureNs = expS?.let { (it * 1e9).toLong() },
            fNumber = (exif.d(TAG_FNUMBER) ?: ifd0.d(TAG_FNUMBER))?.toFloat(),
            dateTime = exif.text(TAG_DATE_ORIGINAL) ?: ifd0.text(TAG_DATETIME),
            neutral = neutral, cm1 = cm1, cm2 = cm2, fm1 = fm1, fm2 = fm2, ill1 = ill1, ill2 = ill2,
        )
    }

    /**
     * A smaller frame with the same 2×2 colour pattern: each site is the mean of the [k]×[k] same-colour sites of its
     * 2k×2k block (k = 2 halves width and height). For fast previews; noise drops with the averaging, as it should.
     */
    fun binned(f: RawFrame, k: Int): RawFrame {
        if (k <= 1) return f
        val ow = (f.w / (2 * k)) * 2; val oh = (f.h / (2 * k)) * 2
        val out = ShortArray(ow * oh)
        val src = f.data
        for (y in 0 until oh) {
            val py = y and 1; val by = (y shr 1) * 2 * k
            for (x in 0 until ow) {
                val px = x and 1; val bx = (x shr 1) * 2 * k
                var sum = 0
                for (j in 0 until k) {
                    val row = (by + 2 * j + py) * f.w + bx + px
                    for (i in 0 until k) sum += src[row + 2 * i].toInt() and 0xFFFF
                }
                out[y * ow + x] = (sum / (k * k)).toShort()
            }
        }
        val n = (k * k).toFloat()
        return RawFrame(ow, oh, out, f.cfaColor, f.black, f.white, f.gains, f.ccm, f.shading).also {
            it.noiseS = f.noiseS / n; it.noiseO = f.noiseO / n; it.diag = f.diag
        }
    }

    /**
     * OpcodeList2 GainMap opcodes (DNG 1.3 §6.2.2, always big-endian) → [RawFrame.Shading]. DngCreator writes one map
     * per 2×2 CFA position (Top/Left = row/column phase, pitch 2) over the whole image. Missing positions → null.
     */
    fun gainMaps(bytes: ByteArray, at: Int, len: Int, w: Int, h: Int): RawFrame.Shading? {
        if (at < 0 || at + 4 > bytes.size) return null
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val end = minOf(bytes.size, at + len)
        val n = bb.getInt(at)
        var p = at + 4
        var rows = 0; var cols = 0
        val maps = arrayOfNulls<FloatArray>(4)
        repeat(n) {
            if (p + 16 > end) return@repeat
            val id = bb.getInt(p); val size = bb.getInt(p + 12)
            val q = p + 16
            if (id == 9 && q + 76 <= end) {
                val top = bb.getInt(q); val left = bb.getInt(q + 4)
                val rowPitch = bb.getInt(q + 24); val colPitch = bb.getInt(q + 28)
                val mv = bb.getInt(q + 32); val mh = bb.getInt(q + 36)
                val planes = bb.getInt(q + 72)
                if (rowPitch == 2 && colPitch == 2 && top in 0..1 && left in 0..1 && mv > 0 && mh > 0 && q + 76 + mv * mh * planes * 4 <= end) {
                    if (rows == 0) { rows = mv; cols = mh }
                    if (rows == mv && cols == mh) {
                        maps[top * 2 + left] = FloatArray(mv * mh) { bb.getFloat(q + 76 + it * planes * 4) }
                    }
                }
            }
            p = q + size
        }
        if (maps.any { it == null } || rows < 1 || cols < 1) return null
        val all = FloatArray(4 * rows * cols)
        for (pos in 0..3) System.arraycopy(maps[pos]!!, 0, all, pos * rows * cols, rows * cols)
        return RawFrame.Shading(rows, cols, all)
    }

    private const val TAG_SUBFILE = 0x00FE
    private const val TAG_WIDTH = 0x0100
    private const val TAG_HEIGHT = 0x0101
    private const val TAG_BITS = 0x0102
    private const val TAG_COMPRESSION = 0x0103
    private const val TAG_PHOTOMETRIC = 0x0106
    private const val TAG_STRIP_OFFSETS = 0x0111
    private const val TAG_ORIENTATION = 0x0112
    private const val TAG_STRIP_COUNTS = 0x0117
    private const val TAG_DATETIME = 0x0132
    private const val TAG_SUB_IFDS = 0x014A
    private const val TAG_CFA_REPEAT = 0x828D
    private const val TAG_CFA_PATTERN = 0x828E
    private const val TAG_EXPOSURE = 0x829A
    private const val TAG_FNUMBER = 0x829D
    private const val TAG_EXIF_IFD = 0x8769
    private const val TAG_ISO = 0x8827
    private const val TAG_DATE_ORIGINAL = 0x9003
    private const val TAG_BLACK = 0xC61A
    private const val TAG_WHITE = 0xC61D
    private const val TAG_CM1 = 0xC621
    private const val TAG_CM2 = 0xC622
    private const val TAG_AS_SHOT_NEUTRAL = 0xC628
    private const val TAG_ILL1 = 0xC65A
    private const val TAG_ILL2 = 0xC65B
    private const val TAG_OPCODES2 = 0xC741
    private const val TAG_NOISE_PROFILE = 0xC761
    private const val TAG_FM1 = 0xC714
    private const val TAG_FM2 = 0xC715
}
