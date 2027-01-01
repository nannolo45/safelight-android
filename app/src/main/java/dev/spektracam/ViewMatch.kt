package dev.spektracam

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/**
 * 1.5.206 (Tom, 1 Jan: the viewfinder shouldn't rely on the RAW, but on something lighter that still comes close to the
 * photo): how the phone's preview stream is turned into what the RAW viewfinder would show.
 *
 *   linear RAW ≈ [m] · ( sRGB-decode(code) · exp([curve] at code) ),   the curve being the same for the three channels.
 *
 * Found while the camera runs ([ViewMatcher]): about once a second one frame is asked for both as the phone's preview and
 * as RAW, both are averaged onto the same [GW]×[GH] grid, and [fit] finds the curve and matrix between them. Unlike the
 * learned [Calibration] (preview and RAW of two different moments, one answer for every scene) it sees the same frame
 * twice, at its true brightness, and follows whatever the phone does to this scene.
 *
 * On Tom's 25 training photos of 11 Dec (back camera, even parts of the picture, screen levels of 255, half of them
 * within / nine in ten within): the phone's stream as it is 4.2 / 18.7, one fixed answer 2.5 / 6.1, this fit 2.0 / 5.0.
 */
class ViewMatch(val curve: FloatArray, val m: FloatArray) {
    init { require(curve.size == NODES && m.size == 9) }

    /** ln gain at an sRGB code (0…1). */
    fun at(code: Float): Float {
        val x = code.coerceIn(0f, 1f) * (NODES - 1)
        val i = minOf(x.toInt(), NODES - 2)
        return curve[i] + (curve[i + 1] - curve[i]) * (x - i)
    }

    /** The curve as the renderer's decode table: rises all the way, so no tone is reversed. */
    fun decode(): CamDecode {
        val t = FloatArray(256)
        for (k in 0..255) { t[k] = Developer.DEC[k] * exp(at(k / 255f)); if (k > 0 && t[k] < t[k - 1]) t[k] = t[k - 1] }
        return CamDecode.of(Array(3) { t }, "match")
    }
    /** The matrix, in the form the shaders take it (with a flat curve). */
    fun matrix() = Calibration(FloatArray(Calibration.NODES) { 1f }, m, 1)

    fun apply(lin: FloatArray): FloatArray {
        val out = FloatArray(lin.size)
        for (i in 0 until lin.size / 3) {
            val o = i * 3
            val r = lin[o] * exp(at(Lut.srgbEncode(lin[o]))); val g = lin[o + 1] * exp(at(Lut.srgbEncode(lin[o + 1]))); val b = lin[o + 2] * exp(at(Lut.srgbEncode(lin[o + 2])))
            for (c in 0..2) out[o + c] = maxOf(0f, m[c * 3] * r + m[c * 3 + 1] * g + m[c * 3 + 2] * b)
        }
        return out
    }

    fun mix(to: ViewMatch, t: Float) = ViewMatch(FloatArray(NODES) { curve[it] + (to.curve[it] - curve[it]) * t }, FloatArray(9) { m[it] + (to.m[it] - m[it]) * t })

    fun serialize() = (curve.toList() + m.toList()).joinToString(",")

    companion object {
        const val NODES = 17
        /** The grid, upright as on screen: [GW] across, [GH] down. */
        const val GW = 64
        const val GH = 48
        private val LUM = floatArrayOf(0.2126f, 0.7152f, 0.0722f)
        /** How firmly the curve stays smooth, and curve and matrix stay with the start values where the picture says nothing. */
        private const val SMOOTH = 3f
        private const val KEEP = 0.1f
        private const val KEEP_M = 0.05f
        private const val MAX_LN = 1.8f

        fun identity() = ViewMatch(FloatArray(NODES), floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f))

        /** Start values: from Tom's training photos for his phone's main cameras, so the first frames are close already. */
        fun start(model: String, front: Boolean, mainLens: Boolean): ViewMatch? = when {
            model != "CPH2207" || !mainLens -> null
            front -> ViewMatch(floatArrayOf(1.206f, 1.061f, 0.870f, 0.644f, 0.430f, 0.259f, 0.141f, 0.069f, 0.029f, 0.010f, 0.004f, 0.003f, 0.004f, 0.003f, 0.001f, -0.002f, -0.004f), floatArrayOf(0.809f, -0.044f, 0.024f, -0.059f, 0.863f, 0.007f, -0.020f, -0.049f, 0.878f))
            else -> ViewMatch(floatArrayOf(0.853f, 0.737f, 0.580f, 0.392f, 0.215f, 0.068f, -0.044f, -0.119f, -0.163f, -0.177f, -0.169f, -0.144f, -0.108f, -0.067f, -0.024f, 0.018f, 0.060f), floatArrayOf(0.925f, 0.022f, -0.011f, 0.004f, 0.981f, -0.048f, 0.018f, 0.029f, 0.884f))
        }

        fun parse(s: String?): ViewMatch? = try {
            val f = s!!.split(",").map { it.toFloat() }
            require(f.size == NODES + 9 && f.all { it.isFinite() })
            ViewMatch(f.subList(0, NODES).toFloatArray(), f.subList(NODES, NODES + 9).toFloatArray()).takeIf { sane(it) }
        } catch (e: Exception) { null }

        private fun sane(v: ViewMatch) = v.curve.all { it.isFinite() && abs(it) <= MAX_LN } &&
            (0..8).all { k -> val x = v.m[k]; x.isFinite() && if (k % 4 == 0) x in 0.4f..2.2f else abs(x) <= 0.8f }

        private fun lum(a: FloatArray, o: Int) = LUM[0] * a[o] + LUM[1] * a[o + 1] + LUM[2] * a[o + 2]

        /** 1 in even parts of the picture, near 0 at edges, where the two grids needn't cover quite the same spot. */
        fun evenness(raw: FloatArray, w: Int, h: Int): FloatArray {
            val l = FloatArray(w * h) { ln(maxOf(1e-3f, lum(raw, it * 3))) / 0.6931472f }
            return FloatArray(w * h) { i ->
                val x = i % w; val y = i / w
                val gx = (l[y * w + minOf(w - 1, x + 1)] - l[y * w + maxOf(0, x - 1)]) / 2f
                val gy = (l[minOf(h - 1, y + 1) * w + x] - l[maxOf(0, y - 1) * w + x]) / 2f
                1f / (1f + (gx * gx + gy * gy) / (0.15f * 0.15f))
            }
        }

        /**
         * Curve and matrix that turn [phone] (linear, sRGB-decoded) into [raw] (linear), both [w]×[h]×3 of the same frame.
         * Parts of the tone scale or colours the picture doesn't hold stay with [start]. Null if it can't tell.
         */
        fun fit(phone: FloatArray, raw: FloatArray, w: Int, h: Int, start: ViewMatch): ViewMatch? {
            val n = w * h
            val even = evenness(raw, w, h)
            val ok = BooleanArray(n) { i -> maxOf(phone[i * 3], phone[i * 3 + 1], phone[i * 3 + 2]) < 0.98f && lum(raw, i * 3) > 3e-4f }
            if (ok.count { it } < n / 10) return null
            val code = FloatArray(n * 3) { Lut.srgbEncode(phone[it]) }
            var g = start.curve.copyOf(); var m = start.m.copyOf()
            val want = FloatArray(n * 3); val use = BooleanArray(n * 3); val res = FloatArray(n * 3)
            val q = FloatArray(n * 3); val err = FloatArray(n)
            repeat(6) {
                // 1. The curve, per channel in the phone's own colours: RAW taken back through the matrix.
                val inv = invert(m) ?: return null
                val cur = ViewMatch(g, m)
                var cnt = 0
                for (i in 0 until n) for (c in 0..2) {
                    val o = i * 3 + c
                    val t = inv[c * 3] * raw[i * 3] + inv[c * 3 + 1] * raw[i * 3 + 1] + inv[c * 3 + 2] * raw[i * 3 + 2]
                    use[o] = ok[i] && phone[o] > 0.0015f && t > 3e-4f
                    if (use[o]) { want[o] = ln(t / phone[o]); res[o] = want[o] - cur.at(code[o]); cnt++ }
                }
                if (cnt < n / 5) return null
                val s = 1.5f * median(FloatArray(cnt).also { a -> var k = 0; for (o in res.indices) if (use[o]) a[k++] = abs(res[o]) }) + 1e-3f
                val a = Array(NODES) { DoubleArray(NODES) }; val b = DoubleArray(NODES); var sum = 0.0
                for (o in res.indices) if (use[o]) {
                    val wt = (even[o / 3] / maxOf(1f, abs(res[o]) / s)).toDouble()
                    val x = code[o].coerceIn(0f, 1f) * (NODES - 1); val k = minOf(x.toInt(), NODES - 2); val t = (x - k).toDouble()
                    a[k][k] += wt * (1 - t) * (1 - t); a[k][k + 1] += wt * t * (1 - t); a[k + 1][k] += wt * t * (1 - t); a[k + 1][k + 1] += wt * t * t
                    // Solved for the step away from the start values.
                    val d = want[o] - start.at(code[o])
                    b[k] += wt * (1 - t) * d; b[k + 1] += wt * t * d; sum += wt
                }
                val u = sum / NODES
                if (u <= 0.0) return null
                for (k in 0 until NODES) a[k][k] += u * KEEP
                for (k in 0 until NODES - 2) { val d = doubleArrayOf(1.0, -2.0, 1.0); for (i in 0..2) for (j in 0..2) a[k + i][k + j] += u * SMOOTH * d[i] * d[j] }
                val st = solve(a, b) ?: return null
                g = FloatArray(NODES) { start.curve[it] + st[it].toFloat() }
                // 2. The matrix, given the curve: errors counted relative to each spot's brightness.
                val now = ViewMatch(g, m)
                for (o in q.indices) q[o] = phone[o] * exp(now.at(code[o]))
                for (i in 0 until n) { val o = i * 3; val y = maxOf(0.02f, lum(raw, o))
                    err[i] = (0..2).maxOf { c -> abs(m[c * 3] * q[o] + m[c * 3 + 1] * q[o + 1] + m[c * 3 + 2] * q[o + 2] - raw[o + c]) } / y }
                val s2 = 1.5f * median(FloatArray(ok.count { it }).also { z -> var k = 0; for (i in 0 until n) if (ok[i]) z[k++] = err[i] }) + 1e-3f
                val ata = Array(3) { DoubleArray(3) }; val atb = Array(3) { DoubleArray(3) }
                for (i in 0 until n) if (ok[i]) {
                    val o = i * 3; val y = maxOf(0.02f, lum(raw, o)).toDouble()
                    val wt = even[i] / (y * y) / maxOf(1f, err[i] / s2)
                    for (r in 0..2) { for (c in 0..2) { ata[r][c] += wt * q[o + r] * q[o + c]; atb[c][r] += wt * q[o + r] * raw[o + c] } }
                }
                val lam = KEEP_M * (ata[0][0] + ata[1][1] + ata[2][2]) / 3
                for (r in 0..2) ata[r][r] += lam
                val nm = FloatArray(9)
                for (c in 0..2) {
                    val x = solve(Array(3) { ata[it].copyOf() }, DoubleArray(3) { atb[c][it] + lam * start.m[c * 3 + it] }) ?: return null
                    for (k in 0..2) nm[c * 3 + k] = x[k].toFloat()
                }
                m = nm
            }
            return ViewMatch(FloatArray(NODES) { g[it].coerceIn(-MAX_LN, MAX_LN) }, m).takeIf { sane(it) }
        }

        /** How far [v]'s picture is from the RAW in the even parts, in screen levels (of 255): the middle value. */
        fun error(v: ViewMatch, phone: FloatArray, raw: FloatArray, w: Int, h: Int): Float = errors(v.apply(phone), raw, w, h).let { if (it.isEmpty()) 0f else it[it.size / 2] }

        /** Sorted screen-level differences (largest channel) of [shown] and [raw] in the even parts of the picture. */
        fun errors(shown: FloatArray, raw: FloatArray, w: Int, h: Int): FloatArray {
            val even = evenness(raw, w, h)
            val e = ArrayList<Float>()
            for (i in 0 until w * h) if (even[i] > 0.3f) e += (0..2).maxOf { c ->
                abs(Lut.srgbEncode(shown[i * 3 + c].coerceIn(0f, 1f)) - Lut.srgbEncode(raw[i * 3 + c].coerceIn(0f, 1f))) * 255f }
            return e.toFloatArray().also { it.sort() }
        }

        /** Middle brightness (ln) of the picture through [v]. */
        fun level(v: ViewMatch, phone: FloatArray): Float = v.apply(phone).let { o -> median(FloatArray(o.size / 3) { ln(maxOf(1e-5f, lum(o, it * 3))) }) }

        /** [raw] mirrored sideways ([f] bit 0) and / or upside down (bit 1). */
        fun flip(raw: FloatArray, w: Int, h: Int, f: Int): FloatArray = if (f == 0) raw else FloatArray(raw.size) { o ->
            val i = o / 3; val x = i % w; val y = i / w
            raw[((if (f and 2 != 0) h - 1 - y else y) * w + (if (f and 1 != 0) w - 1 - x else x)) * 3 + o % 3]
        }

        private fun median(a: FloatArray): Float { if (a.isEmpty()) return 0f; a.sort(); return a[a.size / 2] }

        private fun invert(m: FloatArray): FloatArray? {
            val out = FloatArray(9)
            for (c in 0..2) {
                val x = solve(Array(3) { r -> DoubleArray(3) { m[r * 3 + it].toDouble() } }, DoubleArray(3) { if (it == c) 1.0 else 0.0 }) ?: return null
                for (r in 0..2) out[r * 3 + c] = x[r].toFloat()
            }
            return out
        }

        /** Gaussian elimination with pivoting; changes its arguments. */
        private fun solve(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
            val n = b.size
            for (c in 0 until n) {
                var p = c
                for (r in c + 1 until n) if (abs(a[r][c]) > abs(a[p][c])) p = r
                if (abs(a[p][c]) < 1e-12) return null
                if (p != c) { val t = a[p]; a[p] = a[c]; a[c] = t; val u = b[p]; b[p] = b[c]; b[c] = u }
                for (r in c + 1 until n) { val f = a[r][c] / a[c][c]; if (f != 0.0) { for (k in c until n) a[r][k] -= f * a[c][k]; b[r] -= f * b[c] } }
            }
            for (c in n - 1 downTo 0) { for (k in c + 1 until n) b[c] -= a[c][k] * b[k]; b[c] /= a[c][c] }
            return b
        }
    }
}

/** One RAW frame averaged onto the viewfinder's grid: the numbers the RAW viewfinder ([RawViewfinder.FS]) would show. */
object RawGrid {
    /**
     * [raw]: the sensor's samples, [stride] shorts a row. Upright, [gw]×[gh]×3 linear. Of every cell [QX]×[QY] of the 2×2
     * colour blocks are read, spread evenly, which is plenty to average the noise and takes a few milliseconds.
     */
    fun sample(raw: java.nio.ShortBuffer, w: Int, h: Int, stride: Int, meta: RawMeta, cfa: IntArray, orientation: Int, front: Boolean,
               gw: Int = ViewMatch.GW, gh: Int = ViewMatch.GH): FloatArray {
        val out = FloatArray(gw * gh * 3)
        val cnt = IntArray(3); for (p in 0..3) cnt[cfa[p]]++
        val k = FloatArray(4); val v = FloatArray(4); val c = FloatArray(3)
        val at = intArrayOf(0, 1, stride, stride + 1)
        for (gy in 0 until gh) for (gx in 0 until gw) {
            val (x0, y0) = FaceMap.toSensor(gx / gw.toFloat(), gy / gh.toFloat(), orientation, front)
            val (x1, y1) = FaceMap.toSensor((gx + 1) / gw.toFloat(), (gy + 1) / gh.toFloat(), orientation, front)
            val l = minOf(x0, x1); val t = minOf(y0, y1); val cw = abs(x1 - x0); val ch = abs(y1 - y0)
            shade(meta, l + cw / 2, t + ch / 2, k)
            for (p in 0..3) k[p] *= meta.gains[p]
            val cap = minOf(minOf(k[0], k[1]), minOf(k[2], k[3]))
            c.fill(0f)
            for (j in 0 until QY) {
                val by = (((t + ch * (j + 0.5f) / QY) * h).toInt() and 1.inv()).coerceIn(0, h - 2)
                for (i in 0 until QX) {
                    val bx = (((l + cw * (i + 0.5f) / QX) * w).toInt() and 1.inv()).coerceIn(0, w - 2)
                    val o = by * stride + bx
                    for (p in 0..3) v[p] = minOf(minOf(((raw.get(o + at[p]).toInt() and 0xFFFF) - meta.black[p]) / (meta.white - meta.black[p]), 1f) * k[p], cap)
                    for (p in 0..3) c[cfa[p]] += v[p]
                }
            }
            for (q in 0..2) c[q] /= (QX * QY * maxOf(1, cnt[q])).toFloat()
            val d = (gy * gw + gx) * 3; val m = meta.ccm
            for (q in 0..2) out[d + q] = (m[q * 3] * c[0] + m[q * 3 + 1] * c[1] + m[q * 3 + 2] * c[2]).coerceIn(0f, NegLog.MAX)
        }
        return out
    }

    private const val QX = 6
    private const val QY = 6

    /** The lens-shading gains at ([x], [y]) of the sensor, like the GPU's linear texture lookup. */
    private fun shade(m: RawMeta, x: Float, y: Float, out: FloatArray) {
        val s = m.shading ?: run { out.fill(1f); return }
        val fx = (x * m.shCols - 0.5f).coerceIn(0f, m.shCols - 1f); val fy = (y * m.shRows - 0.5f).coerceIn(0f, m.shRows - 1f)
        val x0 = fx.toInt(); val y0 = fy.toInt(); val x1 = minOf(x0 + 1, m.shCols - 1); val y1 = minOf(y0 + 1, m.shRows - 1)
        val tx = fx - x0; val ty = fy - y0
        for (p in 0..3) {
            val a = s[(y0 * m.shCols + x0) * 4 + p] * (1 - tx) + s[(y0 * m.shCols + x1) * 4 + p] * tx
            val b = s[(y1 * m.shCols + x0) * 4 + p] * (1 - tx) + s[(y1 * m.shCols + x1) * 4 + p] * tx
            out[p] = a * (1 - ty) + b * ty
        }
    }
}
