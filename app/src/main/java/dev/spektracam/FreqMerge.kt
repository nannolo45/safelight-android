package dev.spektracam

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 1.5.121 (Tom picked "all of them" from the Unspektrawesome review): the night merge in the frequency domain, after
 * the published HDR+ method (Hasinoff et al. 2016), written from the paper.
 *
 * Each Bayer colour plane is cut into 16×16 tiles that overlap by half, under a raised-cosine window that sums to
 * one. A tile of the added frame (at its aligned place) and the reference tile are taken to frequencies; per
 * frequency the added frame counts fully where the two differ by about the noise and is pulled to the reference where
 * they differ by much more: A = |D|² / (|D|² + K·σ²). Moving things are therefore turned down per frequency and per
 * tile, under smooth windows, with no per-pixel decisions that leave patches or outlines, while the noise of the
 * still parts is averaged at every frequency. The result goes back to pixels and is overlap-added into [sum].
 */
object FreqMerge {
    const val N = 16
    private const val STRIDE = N / 2
    /** Rejection strength (HDR+ uses a small multiple of the noise variance; higher keeps more of the added frame). */
    const val K = 16f

    /** Raised cosine with w(n) + w(n + 8) = 1, so the overlapped windows add up to one everywhere. */
    val WIN = FloatArray(N) { n -> (0.5 - 0.5 * cos(2 * PI * (n + 0.5) / N)).toFloat() }
    /** Σ w² over a 2-D tile: noise variance of one frequency coefficient per unit of pixel variance. */
    private val WIN2: Float = WIN.sumOf { it.toDouble() * it }.let { (it * it).toFloat() }
    private val COS = FloatArray(N) { cos(2 * PI * it / N).toFloat() }
    private val SIN = FloatArray(N) { sin(2 * PI * it / N).toFloat() }
    private val REV = IntArray(N) { Integer.reverse(it) ushr (32 - 4) }

    /** In-place 16-point FFT of re/im at [off], step [st]; [inv] = inverse (without the 1/N). */
    private fun fft16(re: FloatArray, im: FloatArray, off: Int, st: Int, inv: Boolean, tr: FloatArray, ti: FloatArray) {
        for (i in 0 until N) { tr[REV[i]] = re[off + i * st]; ti[REV[i]] = im[off + i * st] }
        var len = 2
        while (len <= N) {
            val half = len / 2; val step = N / len
            var i = 0
            while (i < N) {
                for (j in 0 until half) {
                    val c = COS[j * step]; val s = if (inv) SIN[j * step] else -SIN[j * step]
                    val a = i + j; val b = a + half
                    val xr = tr[b] * c - ti[b] * s; val xi = tr[b] * s + ti[b] * c
                    tr[b] = tr[a] - xr; ti[b] = ti[a] - xi
                    tr[a] += xr; ti[a] += xi
                }
                i += len
            }
            len *= 2
        }
        for (i in 0 until N) { re[off + i * st] = tr[i]; im[off + i * st] = ti[i] }
    }

    /** 2-D FFT of a 16×16 tile (rows, then columns). */
    fun fft2(re: FloatArray, im: FloatArray, inv: Boolean, tr: FloatArray, ti: FloatArray) {
        for (r in 0 until N) fft16(re, im, r * N, 1, inv, tr, ti)
        for (c in 0 until N) fft16(re, im, c, N, inv, tr, ti)
    }

    /**
     * Merge [f] (aligned by [plan]) against [ref] and add the result, black removed, to [sum] (full-size Bayer).
     * Returns the frame's average share (0 = all rejected, 1 = all used).
     */
    suspend fun add(ref: RawFrame, f: RawFrame, plan: NightAlign.Plan, sum: FloatArray): Float {
        val w = ref.w; val cw = w / 2; val ch = ref.h / 2
        val range = max(1f, ref.white - ref.black.average().toFloat())
        val rd = ref.data; val fd = f.data
        val tilesX = (cw + STRIDE - 1) / STRIDE + 1
        val tilesY = (ch + STRIDE - 1) / STRIDE + 1
        val shares = DoubleArray(4 * tilesY); val counts = IntArray(4 * tilesY)
        for (p in 0 until 4) {
            val j = p / 2; val i = p % 2
            val rb = ref.black[p]; val fb = f.black[p]
            // Tile rows two apart don't overlap, so each parity runs in parallel without clashes.
            for (parity in 0..1) {
                val rows = (tilesY - parity + 1) / 2
                Developer.parallelRows(rows) { r0, r1 ->
                    val ar = FloatArray(N * N); val ai = FloatArray(N * N)
                    val br = FloatArray(N * N); val bi = FloatArray(N * N)
                    val tr = FloatArray(N); val ti = FloatArray(N)
                    for (rr in r0 until r1) {
                        val ty = 2 * rr + parity
                        val y0 = ty * STRIDE - STRIDE
                        for (tx in 0 until tilesX) {
                            val x0 = tx * STRIDE - STRIDE
                            val ccx = (x0 + STRIDE).coerceIn(0, cw - 1); val ccy = (y0 + STRIDE).coerceIn(0, ch - 1)
                            val t = plan.tile(ccx, ccy)
                            val sx = plan.sx[t]; val sy = plan.sy[t]
                            var mean = 0f
                            for (y in 0 until N) {
                                val py = (y0 + y).coerceIn(0, ch - 1); val qy = py + sy
                                for (x in 0 until N) {
                                    val px = (x0 + x).coerceIn(0, cw - 1); val qx = px + sx
                                    val wgt = WIN[y] * WIN[x]
                                    val rv = (rd[(2 * py + j) * w + 2 * px + i].toInt() and 0xFFFF) - rb
                                    // Where the added frame doesn't reach, the reference stands in (no difference there).
                                    val fv = if (qx in 0 until cw && qy in 0 until ch) (fd[(2 * qy + j) * w + 2 * qx + i].toInt() and 0xFFFF) - fb else rv
                                    mean += rv
                                    val k = y * N + x
                                    ar[k] = rv * wgt; ai[k] = 0f; br[k] = fv * wgt; bi[k] = 0f
                                }
                            }
                            mean /= N * N
                            val share: Float
                            run {
                                fft2(ar, ai, false, tr, ti); fft2(br, bi, false, tr, ti)
                                val x = max(0f, mean / range)
                                val sigma2 = (ref.noiseS * x + ref.noiseO) * range * range * WIN2
                                val ks = K * sigma2
                                var keep = 0f
                                for (k in 0 until N * N) {
                                    val dr = ar[k] - br[k]; val di = ai[k] - bi[k]
                                    val d2 = dr * dr + di * di
                                    val a = d2 / (d2 + ks)
                                    br[k] += a * dr; bi[k] += a * di
                                    keep += 1f - a
                                }
                                share = keep / (N * N)
                                fft2(br, bi, true, tr, ti)
                                val inv = 1f / (N * N)
                                for (k in 0 until N * N) br[k] *= inv
                            }
                            for (y in 0 until N) {
                                val py = y0 + y
                                if (py < 0 || py >= ch) continue
                                for (x in 0 until N) {
                                    val px = x0 + x
                                    if (px < 0 || px >= cw) continue
                                    sum[(2 * py + j) * w + 2 * px + i] += br[y * N + x]
                                }
                            }
                            shares[p * tilesY + ty] += share.toDouble(); counts[p * tilesY + ty]++
                        }
                    }
                }
            }
        }
        // Odd edges (none on real sensors): the reference fills in.
        for (y in 0 until ref.h) for (x in 0 until w) if (x >= 2 * cw || y >= 2 * ch) {
            val i = y * w + x
            sum[i] += (rd[i].toInt() and 0xFFFF) - ref.black[(y and 1) * 2 + (x and 1)]
        }
        return (shares.sum() / max(1, counts.sum())).toFloat().let { min(1f, max(0f, it)) }
    }
}
