package dev.spektracam

import kotlin.math.abs

/**
 * Maps the phone's processed image (preview stream / camera JPEG, decoded to linear) back toward
 * what the RAW pipeline sees: a tone-curve gain indexed by encoded luma, then a 3×3 colour matrix.
 *
 *   lin_raw ≈ M · (lin_jpeg · gain(luma_encoded))
 *
 * Fitted from the RAW + JPEG pair every RAW capture records, so the preview converges on what
 * RAW development will produce. Mirrored in the preview shader.
 */
class Calibration(val curve: FloatArray, val matrix: FloatArray, val shots: Int) {

    init {
        require(curve.size == NODES && matrix.size == 9)
    }

    fun gainAt(encodedLuma: Float): Float {
        val x = encodedLuma.coerceIn(0f, 1f) * (NODES - 1)
        val i = minOf(x.toInt(), NODES - 2)
        val t = x - i
        return curve[i] + (curve[i + 1] - curve[i]) * t
    }

    /** Linear phone RGB (with its encoded values for the luma lookup) → RAW-equivalent linear RGB. */
    fun apply(lr: Float, lg: Float, lb: Float, er: Float, eg: Float, eb: Float, out: FloatArray) {
        val g = gainAt(0.2126f * er + 0.7152f * eg + 0.0722f * eb)
        val r = lr * g; val gg = lg * g; val b = lb * g
        val m = matrix
        out[0] = maxOf(0f, m[0] * r + m[1] * gg + m[2] * b)
        out[1] = maxOf(0f, m[3] * r + m[4] * gg + m[5] * b)
        out[2] = maxOf(0f, m[6] * r + m[7] * gg + m[8] * b)
    }

    val isIdentity get() = shots == 0

    /** Running blend: new shots move the calibration 40 % of the way (first shot is taken as is). */
    fun blend(fit: Calibration): Calibration {
        if (shots == 0) return Calibration(fit.curve, fit.matrix, 1)
        val w = 0.4f
        return Calibration(
            FloatArray(NODES) { curve[it] + (fit.curve[it] - curve[it]) * w },
            FloatArray(9) { matrix[it] + (fit.matrix[it] - matrix[it]) * w },
            shots + 1,
        )
    }

    fun serialize(): String = (curve.toList() + matrix.toList()).joinToString(",") + ";" + shots

    companion object {
        const val NODES = 17
        private val LUM = floatArrayOf(0.2126f, 0.7152f, 0.0722f)

        fun identity() = Calibration(FloatArray(NODES) { 1f }, floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), 0)

        fun parse(s: String?): Calibration {
            if (s.isNullOrBlank()) return identity()
            return try {
                val (vals, n) = s.split(";")
                val f = vals.split(",").map { it.toFloat() }
                Calibration(sane(f.subList(0, NODES).toFloatArray()), f.subList(NODES, NODES + 9).toFloatArray(), n.toInt())
            } catch (e: Exception) { identity() }
        }

        /**
         * Fit from matching samples (3 floats each): [raw] = RAW-developed linear RGB (already exposure
         * matched), [jpeg] = the phone's image decoded to linear. Returns null if the data can't support a fit.
         */
        fun fit(raw: FloatArray, jpeg: FloatArray, n: Int): Calibration? {
            val enc = FloatArray(3)
            val idx = ArrayList<Int>()
            val ye = FloatArray(n)
            for (i in 0 until n) {
                val o = i * 3
                if (jpeg[o] > 0.92f || jpeg[o + 1] > 0.92f || jpeg[o + 2] > 0.92f) continue
                val jl = LUM[0] * jpeg[o] + LUM[1] * jpeg[o + 1] + LUM[2] * jpeg[o + 2]
                val rl = LUM[0] * raw[o] + LUM[1] * raw[o + 1] + LUM[2] * raw[o + 2]
                if (jl < 0.002f || rl < 1e-5f) continue
                for (c in 0..2) enc[c] = Lut.srgbEncode(jpeg[o + c])
                ye[i] = LUM[0] * enc[0] + LUM[1] * enc[1] + LUM[2] * enc[2]
                idx += i
            }
            if (idx.size < 200) return null

            // Alternate: tone curve given the matrix, then matrix given the curve. The curve is the
            // median ratio of RAW luminance to the matrix-predicted luminance per luma bin.
            var m = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
            var curve = FloatArray(NODES) { 1f }
            repeat(4) {
                curve = fitCurve(raw, jpeg, idx, ye, m) ?: return null
                m = fitMatrix(raw, jpeg, idx, ye, curve) ?: return null
            }
            for (k in 0..2) for (c in 0..2) {
                val v = m[k * 3 + c]
                if (k == c && (v < 0.3f || v > 3f)) return null
                if (k != c && abs(v) > 1.5f) return null
            }
            return Calibration(sane(curve), m, 1)
        }

        /** Most a node may sit from the curve's median, either way (1.3.7). */
        // 1.5.17: 1.3 → 2. The RAW development is now the reference Tom wants on screen (its shadows sit ≈1.4 stops above
        // the phone stream's in his 10 Dec pair); 1.3 couldn't follow. The 1.3.16 drift came from flare-bug RAWs, since fixed.
        const val MAX_SPREAD = 2f

        /**
         * 1.3.7: the tone curve may only bend the phone's image gently. The fits made while the phone crushed its
         * shadows reached 4.3× at black and 0.42× at white (a 10× swing), lifting and stretching the darkest levels.
         * Now every node stays within [MAX_SPREAD] of the median, and the corrected brightness never falls as the
         * phone's brightness rises (no reversed or flattened tones).
         * 1.3.16: 2 → 1.3. A 2× spread either way still let a learned curve lift the shadows 2 stops against the
         * highlights on the preview only: the preview drifted with every RAW photo taken, unseen by any test.
         */
        fun sane(curve: FloatArray): FloatArray {
            val med = curve.sorted()[curve.size / 2].coerceIn(0.25f, 4f)
            val out = FloatArray(curve.size) { curve[it].coerceIn(med / MAX_SPREAD, med * MAX_SPREAD) }
            for (i in 2 until out.size) {
                val l0 = Lut.srgbDecode((i - 1) / (out.size - 1f)); val l1 = Lut.srgbDecode(i / (out.size - 1f))
                val min = out[i - 1] * l0 / l1
                if (out[i] < min) out[i] = min
            }
            return out
        }

        private fun fitCurve(raw: FloatArray, jpeg: FloatArray, idx: List<Int>, ye: FloatArray, m: FloatArray): FloatArray? {
            val bins = Array(NODES) { ArrayList<Float>() }
            for (i in idx) {
                val o = i * 3
                val pr = m[0] * jpeg[o] + m[1] * jpeg[o + 1] + m[2] * jpeg[o + 2]
                val pg = m[3] * jpeg[o] + m[4] * jpeg[o + 1] + m[5] * jpeg[o + 2]
                val pb = m[6] * jpeg[o] + m[7] * jpeg[o + 1] + m[8] * jpeg[o + 2]
                val pl = LUM[0] * pr + LUM[1] * pg + LUM[2] * pb
                val rl = LUM[0] * raw[o] + LUM[1] * raw[o + 1] + LUM[2] * raw[o + 2]
                if (pl < 1e-4f) continue
                val b = Math.round(ye[i] * (NODES - 1)).coerceIn(0, NODES - 1)
                bins[b] += (rl / pl).coerceIn(0.2f, 5f)
            }
            val node = FloatArray(NODES) { Float.NaN }
            var valid = 0
            for (b in 0 until NODES) if (bins[b].size >= 8) {
                bins[b].sort(); node[b] = bins[b][bins[b].size / 2]; valid++
            }
            if (valid < 4) return null
            for (b in 0 until NODES) if (node[b].isNaN()) {
                var d = 1
                while (true) {
                    val lo = b - d; val hi = b + d
                    if (lo >= 0 && !node[lo].isNaN()) { node[b] = node[lo]; break }
                    if (hi < NODES && !node[hi].isNaN()) { node[b] = node[hi]; break }
                    d++
                }
            }
            return FloatArray(NODES) { b ->
                val a = node[maxOf(0, b - 1)]; val c = node[minOf(NODES - 1, b + 1)]
                (a + 2 * node[b] + c) / 4f
            }
        }

        private fun fitMatrix(raw: FloatArray, jpeg: FloatArray, idx: List<Int>, ye: FloatArray, curve: FloatArray): FloatArray? {
            val tmp = Calibration(curve, floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), 1)
            val ata = DoubleArray(9)
            val atb = Array(3) { DoubleArray(3) }
            for (i in idx) {
                val o = i * 3
                val g = tmp.gainAt(ye[i])
                val a = doubleArrayOf((jpeg[o] * g).toDouble(), (jpeg[o + 1] * g).toDouble(), (jpeg[o + 2] * g).toDouble())
                for (r in 0..2) {
                    for (c in 0..2) ata[r * 3 + c] += a[r] * a[c]
                    for (k in 0..2) atb[k][r] += a[r] * raw[o + k]
                }
            }
            val lambda = 0.01 * (ata[0] + ata[4] + ata[8]) / 3
            for (d in 0..2) ata[d * 4] += lambda
            val m = FloatArray(9)
            for (k in 0..2) {
                val rhs = DoubleArray(3) { atb[k][it] + if (it == k) lambda else 0.0 }
                val sol = solve3(ata, rhs) ?: return null
                for (c in 0..2) m[k * 3 + c] = sol[c].toFloat()
            }
            return m
        }

        private fun solve3(a: DoubleArray, b: DoubleArray): DoubleArray? {
            fun det(m: DoubleArray) = m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * m[7] - m[4] * m[6])
            val d = det(a)
            if (abs(d) < 1e-12) return null
            return DoubleArray(3) { col ->
                val m = a.copyOf()
                for (r in 0..2) m[r * 3 + col] = b[r]
                det(m) / d
            }
        }
    }
}
