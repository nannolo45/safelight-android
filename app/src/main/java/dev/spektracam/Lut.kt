package dev.spektracam

import java.io.InputStream
import kotlin.math.pow

/**
 * A 3D LUT in Adobe .cube layout: RGB triplets, red index fastest.
 * 1.3.9: input is log-encoded scene-linear light ([encodeIn]: mid-grey 0.18, [LOG_LO]…[LOG_HI] stops), output
 * sRGB- or P3-encoded. [film] marks a spektrafilm stock (as opposed to the generated neutral base).
 */
class Lut(
    val size: Int, val data: FloatArray, val film: Boolean = false,
    /**
     * 1.3.11: two-stage film LUT. When set, [data] is the negative (scene light → normalised cmy_film density code,
     * density = [dMin] + code × ([dMax] − [dMin])) and this is the print/scan stage (density code → output RGB).
     */
    val print: Lut? = null,
    val dMin: FloatArray? = null,
    val dMax: FloatArray? = null,
) {

    init {
        require(data.size == size * size * size * 3) { "LUT data size mismatch" }
    }


    /** The whole chain as one LUT (for export); this LUT itself when it is single-stage. */
    fun flattened(): Lut {
        val p = print ?: return this
        val o = FloatArray(data.size); val t = FloatArray(3)
        var i = 0
        while (i < data.size) { p.sample(data[i], data[i + 1], data[i + 2], t); o[i] = t[0]; o[i + 1] = t[1]; o[i + 2] = t[2]; i += 3 }
        return Lut(size, o, film)
    }

    /** The whole chain (negative, then print when two-stage). x,y,z in [0,1]. Writes RGB into out[0..2]. */
    /**
     * 1.4.0: film development between the stages (two-stage stocks only): density code d → p + (d − p)·k + off.
     * 1.4.4: the pivot p is mid-grey's density, not the fog. A push is exposed at the pushed speed and developed longer,
     * so the metered mid-grey stays where it was and only the contrast around it grows (shadows thin out to the fog,
     * highlights get denser). Pivoting on the fog made +1 a stop brighter, +2 almost white and −1 grey (look audit).
     * Returns [pivot r, g, b, k, off r, g, b] or null (one-stage LUT, or nothing to do). The direction of each channel's
     * filtration is measured on the print table, so negatives and slides (positives) both come out warmer for + warmth.
     */
    fun develop(push: Float, warm: Float, tint: Float): FloatArray? {
        val pr = print ?: return null
        val lo = dMin ?: return null; val hi = dMax ?: return null
        if (push == 0f && warm == 0f && tint == 0f) return null
        val mid = FloatArray(3); val g = encodeIn(0.18f); sampleOwn(g, g, g, mid)
        val a = FloatArray(3); val b = FloatArray(3)
        val want = floatArrayOf(warm, -tint * 0.7f + warm * 0.15f, -warm)   // + = more of that output channel
        val out = FloatArray(7)
        for (c in 0..2) out[c] = mid[c]
        out[3] = 1f + Look.PUSH_K * push
        for (c in 0..2) {
            pr.sample(mid[0], mid[1], mid[2], a)
            val m = mid.copyOf(); m[c] += 0.02f; pr.sample(m[0], m[1], m[2], b)
            val sign = if (b[c] >= a[c]) 1f else -1f
            out[4 + c] = sign * want[c] * Look.FILT_D / (hi[c] - lo[c]).coerceAtLeast(0.1f)
        }
        return out
    }

    /**
     * 1.5.83: bleach bypass (skip bleach). The bleach normally turns the developed silver back into halide so the fixer
     * can wash it out, leaving only the dyes. Skipped (in part, [amount] 0…1), the silver stays in the film next to the
     * dye. Each layer developed silver in proportion to its dye density above the film's own minimum, and silver is
     * neutral grey, so the film gains, in every channel alike, [Look.BLEACH_K] × amount × the mean dye density above
     * minimum. That neutral density is what makes the look: less colour (grey mixed into the dyes) and more contrast
     * (the density range grows where there is most dye). As a lab would, the printer light is corrected so the metered
     * mid-grey stays where it was: the silver of mid-grey is taken off everywhere. Works on negatives (denser highlights
     * → brighter, harder whites in the print, deeper blacks) and on slides (silver in the shadows → darker, inkier
     * shadows) alike. Two-stage stocks only: a black-and-white film's image is silver already.
     * Returns [floor r, g, b, density per code unit r, g, b, k, mid-grey silver] or null.
     */
    fun bleach(amount: Float): FloatArray? {
        if (amount <= 0.001f) return null
        print ?: return null
        val lo = dMin ?: return null; val hi = dMax ?: return null
        val a = FloatArray(3); val b = FloatArray(3)
        sampleOwn(0f, 0f, 0f, a); sampleOwn(1f, 1f, 1f, b)
        val out = FloatArray(8)
        for (c in 0..2) { out[c] = minOf(a[c], b[c]); out[3 + c] = (hi[c] - lo[c]).coerceAtLeast(0.1f) }
        out[6] = Look.BLEACH_K * amount.coerceIn(0f, 1f)
        val g = encodeIn(0.18f); sampleOwn(g, g, g, a)
        out[7] = silver(out, a)
        return out
    }

    private fun silver(b: FloatArray, f: FloatArray): Float {
        var s = 0f
        for (c in 0..2) s += maxOf(f[c] - b[c], 0f) * b[3 + c]
        return b[6] * s / 3f
    }

    /** Applies [bleach]'s result to a density code triple in place (after [applyDevelop], before grain). */
    fun applyBleach(b: FloatArray, f: FloatArray) {
        val s = silver(b, f) - b[7]
        for (c in 0..2) f[c] = (f[c] + s / b[3 + c]).coerceIn(0f, 1f)
    }

    /**
     * 1.5.115: paper preflash (after spektrafilm/Unspektrawesome's print preflash). Before the print is exposed through
     * the negative, the paper gets a short even flash of light. The paper sees the light through the negative,
     * 10^−density, so the flash counts where little comes through, under the dense highlights: they print a touch
     * greyer and keep more detail, while the shadows (thin negative, lots of light) barely change. [amount] 1 = as
     * much light again as comes through the negative at 2½ stops over mid-grey. As a lab would, the printer light is
     * corrected so mid-grey stays put. Negatives only (a slide is scanned, not printed).
     * Returns [low r, g, b, range r, g, b, flash r, g, b, mid fix r, g, b] or null.
     */
    fun preflash(amount: Float): FloatArray? {
        if (amount <= 0.001f) return null
        print ?: return null
        val lo = dMin ?: return null; val hi = dMax ?: return null
        val a = FloatArray(3); val b = FloatArray(3)
        val e = encodeIn(0.18f * 5.657f); sampleOwn(e, e, e, b)
        sampleOwn(0f, 0f, 0f, a)
        if (b[1] <= a[1]) return null   // density falls with light: a positive
        val out = FloatArray(12)
        for (c in 0..2) {
            out[c] = lo[c]; out[3 + c] = (hi[c] - lo[c]).coerceAtLeast(0.1f)
            out[6 + c] = amount.coerceIn(0f, 2f) * 10f.pow(-(lo[c] + b[c] * out[3 + c]))
        }
        val g = encodeIn(0.18f); val m = FloatArray(3); sampleOwn(g, g, g, m)
        val m2 = m.copyOf(); flashCodes(out, m2, fix = false)
        for (c in 0..2) out[9 + c] = m[c] - m2[c]
        return out
    }

    private fun flashCodes(p: FloatArray, f: FloatArray, fix: Boolean) {
        for (c in 0..2) {
            val d = p[c] + f[c] * p[3 + c]
            val d2 = -kotlin.math.log10(10f.pow(-d) + p[6 + c])
            f[c] = ((d2 - p[c]) / p[3 + c] + if (fix) p[9 + c] else 0f).coerceIn(0f, 1f)
        }
    }

    /** Applies [preflash]'s result to a density code triple in place (after the bleach). */
    fun applyPreflash(p: FloatArray, f: FloatArray) = flashCodes(p, f, fix = true)

    private val protectCache = HashMap<Int, FloatArray>()

    /**
     * 1.4.4: highlight protection for [stops] (0–2) of less exposure into this table: [k, black]. The output is
     * lifted back above the table's own black, t = (f − b)/(1 − b) → t·(1 + k)/(1 + k·t), so mid-grey lands where it did
     * without protection, black stays black, shadows get back about what the protection took and white stays white. The fixed gamma on 0…1 (Look.PROTECT_GAMMA) was set for the old
     * LUTs with black at 0; on the lab-scan finish it lifted black from L 7 to L 19 (look audit, "L · Pure").
     */
    fun protect(stops: Int): FloatArray = synchronized(protectCache) {
        protectCache.getOrPut(stops.coerceIn(0, 2)) {
            val p = stops.coerceIn(0, 2)
            if (p == 0) return@getOrPut floatArrayOf(0f, 0f)
            val o = FloatArray(3)
            sample(0f, 0f, 0f, o); val b = o[1].coerceIn(0f, 0.5f)
            val m0 = encodeIn(0.18f); sample(m0, m0, m0, o); val a = ((o[1] - b) / (1f - b)).coerceIn(1e-3f, 0.999f)
            val m1 = encodeIn(0.18f / (1 shl p)); sample(m1, m1, m1, o); val c = ((o[1] - b) / (1f - b)).coerceIn(1e-3f, 0.999f)
            floatArrayOf(((a - c) / (c * (1f - a))).coerceIn(0f, 8f), b)
        }
    }

    /** Applies [develop]'s result to a density code triple in place. */
    fun applyDevelop(dv: FloatArray, f: FloatArray) {
        for (c in 0..2) f[c] = (dv[c] + (f[c] - dv[c]) * dv[3] + dv[4 + c]).coerceIn(0f, 1f)
    }

    fun sample(x: Float, y: Float, z: Float, out: FloatArray) {
        sampleOwn(x, y, z, out)
        // 1.3.11: second stage (the print or scan) reads the negative's density code.
        print?.sample(out[0], out[1], out[2], out)
    }

    /** Tetrahedral interpolation of this table only (for a two-stage LUT: scene light → density code). */
    fun sampleOwn(x: Float, y: Float, z: Float, out: FloatArray) {
        val n1 = size - 1
        val fx = x.coerceIn(0f, 1f) * n1
        val fy = y.coerceIn(0f, 1f) * n1
        val fz = z.coerceIn(0f, 1f) * n1
        val x0 = minOf(fx.toInt(), n1 - 1)
        val y0 = minOf(fy.toInt(), n1 - 1)
        val z0 = minOf(fz.toInt(), n1 - 1)
        val dx = fx - x0
        val dy = fy - y0
        val dz = fz - z0
        val sx = 3
        val sy = 3 * size
        val sz = 3 * size * size
        val b = x0 * sx + y0 * sy + z0 * sz
        val c000 = b
        val c111 = b + sx + sy + sz
        val d = data
        for (ch in 0..2) {
            val v000 = d[c000 + ch]
            val v111 = d[c111 + ch]
            val r = if (dx >= dy) {
                if (dy >= dz) { // x > y > z
                    val v100 = d[b + sx + ch]; val v110 = d[b + sx + sy + ch]
                    v000 + dx * (v100 - v000) + dy * (v110 - v100) + dz * (v111 - v110)
                } else if (dx >= dz) { // x > z > y
                    val v100 = d[b + sx + ch]; val v101 = d[b + sx + sz + ch]
                    v000 + dx * (v100 - v000) + dz * (v101 - v100) + dy * (v111 - v101)
                } else { // z > x > y
                    val v001 = d[b + sz + ch]; val v101 = d[b + sx + sz + ch]
                    v000 + dz * (v001 - v000) + dx * (v101 - v001) + dy * (v111 - v101)
                }
            } else {
                if (dz >= dy) { // z > y > x
                    val v001 = d[b + sz + ch]; val v011 = d[b + sy + sz + ch]
                    v000 + dz * (v001 - v000) + dy * (v011 - v001) + dx * (v111 - v011)
                } else if (dz >= dx) { // y > z > x
                    val v010 = d[b + sy + ch]; val v011 = d[b + sy + sz + ch]
                    v000 + dy * (v010 - v000) + dz * (v011 - v010) + dx * (v111 - v011)
                } else { // y > x > z
                    val v010 = d[b + sy + ch]; val v110 = d[b + sx + sy + ch]
                    v000 + dy * (v010 - v000) + dx * (v110 - v010) + dz * (v111 - v110)
                }
            }
            out[ch] = r
        }
    }

    companion object {
        /**
         * 1.3.9: the LUT input is log2 of scene-linear light (film frame, mid-grey 0.18) from [LOG_LO] to [LOG_HI] stops,
         * with a linear toe to black below [LOG_LO] + 1 stop (so the deepest shadows of a stretched dark frame stay apart).
         * Before, it was sRGB-encoded light ÷ 2.88, which ended 4 stops over grey.
         */
        const val LOG_LO = -7f
        const val LOG_HI = 6f
        private const val LOG_SPAN = LOG_HI - LOG_LO
        /** Top of the linear toe: its code and its light. */
        const val TOE_CODE = 1f / LOG_SPAN
        val TOE_LIN = 0.18f * 2f.pow(LOG_LO + 1f)
        private const val INV_LN2 = 1.442695f

        /** Scene-linear light (film frame) → LUT input coordinate. Same as `lutIn` in the preview shader. */
        fun encodeIn(l: Float): Float {
            if (l < TOE_LIN) return if (l <= 0f) 0f else l / TOE_LIN * TOE_CODE
            val c = ((kotlin.math.ln(l / 0.18f) * INV_LN2) - LOG_LO) / LOG_SPAN
            return if (c >= 1f) 1f else c
        }

        /** LUT input coordinate → scene-linear light (the inverse of [encodeIn]). */
        fun decodeIn(c: Float): Float = if (c < TOE_CODE) maxOf(0f, c) / TOE_CODE * TOE_LIN else 0.18f * 2f.pow(LOG_LO + c * LOG_SPAN)

        /**
         * Film LUT files, baked by tools/lutbake from spektrafilm. Both start with a 4-byte magic, size (int32 LE) and the
         * input range in stops (2 × float32 LE, must be [LOG_LO], [LOG_HI]); tables are size³ RGB uint16 LE (value / 65535),
         * red fastest.
         * - "SFL3" (1.3.9): one table, scene light → output.
         * - "SFL4" (1.3.11): density range dMin[3], dMax[3] (float32), then the negative table (scene light → density
         *   code) and the print table (density code → output).
         */
        fun parseBin(input: InputStream): Lut {
            val bytes = input.readBytes()
            val bb = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            require(bytes.size >= 16 && bytes[0] == 'S'.code.toByte() && bytes[1] == 'F'.code.toByte() &&
                bytes[2] == 'L'.code.toByte() && (bytes[3] == '3'.code.toByte() || bytes[3] == '4'.code.toByte())) { "Not a Safelight film LUT" }
            val two = bytes[3] == '4'.code.toByte()
            bb.position(4)
            val size = bb.int
            val lo = bb.float; val hi = bb.float
            require(lo == LOG_LO && hi == LOG_HI) { "LUT input range $lo…$hi, expected $LOG_LO…$LOG_HI" }
            val n = size * size * size * 3
            val dMin = if (two) FloatArray(3) { bb.float } else null
            val dMax = if (two) FloatArray(3) { bb.float } else null
            require(bytes.size == bb.position() + n * 2 * (if (two) 2 else 1)) { "LUT size mismatch" }
            fun table() = FloatArray(n).also { for (i in 0 until n) it[i] = (bb.short.toInt() and 0xFFFF) / 65535f }
            val first = table()
            if (!two) return Lut(size, first, film = true)
            val print = Lut(size, table(), film = true)
            return Lut(size, first, film = true, print = print, dMin = dMin, dMax = dMax)
        }

        /** 1.5.117: a print table on another paper (SFP1: magic, size, uint16 table; tools/lutbake/bake_paper.py). */
        fun parsePaper(input: InputStream): Lut {
            val bytes = input.readBytes()
            val bb = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            require(bytes.size >= 8 && String(bytes, 0, 4, Charsets.US_ASCII) == "SFP1") { "Not a Safelight paper table" }
            bb.position(4)
            val size = bb.int
            val n = size * size * size * 3
            require(bytes.size == 8 + n * 2) { "Paper table size mismatch" }
            return Lut(size, FloatArray(n) { (bb.short.toInt() and 0xFFFF) / 65535f }, film = true)
        }

        fun parseCube(input: InputStream): Lut {
            var size = 0
            var data: FloatArray? = null
            var i = 0
            input.bufferedReader().useLines { lines ->
                for (raw in lines) {
                    val line = raw.trim()
                    if (line.isEmpty() || line[0] == '#') continue
                    val c = line[0]
                    if (c.isLetter()) {
                        if (line.startsWith("LUT_3D_SIZE")) {
                            size = line.substringAfter("LUT_3D_SIZE").trim().toInt()
                            data = FloatArray(size * size * size * 3)
                        }
                        continue
                    }
                    val arr = data ?: error("LUT_3D_SIZE missing before data")
                    val parts = line.split(' ', '\t').filter { it.isNotEmpty() }
                    arr[i++] = parts[0].toFloat()
                    arr[i++] = parts[1].toFloat()
                    arr[i++] = parts[2].toFloat()
                }
            }
            val arr = data ?: error("No LUT data")
            require(i == arr.size) { "Expected ${arr.size} values, got $i" }
            return Lut(size, arr)
        }

        fun srgbDecode(c: Float): Float =
            if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()

        fun srgbEncode(l: Float): Float =
            if (l <= 0.0031308f) l * 12.92f else (1.055 * l.toDouble().pow(1.0 / 2.4) - 0.055).toFloat()

        /** Per-channel 8-bit sRGB → LUT input coordinate table, including exposure (the film sees mid-grey at 0.18). */
        fun inputTable(ev: Float): FloatArray {
            val gain = 2f.pow(ev)
            return FloatArray(256) { v -> encodeIn(srgbDecode(v / 255f) * gain) }
        }
    }
}
