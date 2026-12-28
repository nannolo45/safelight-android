package dev.spektracam

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 1.5.80 physical emulsion ("Develop", Settings › Photo › Film grain: Crystals). The negative as three stacked layers
 * of silver-halide crystals, as in Tom's AaronFilm video:
 *
 * - **Layers** (top to bottom): blue-, green-, red-sensitive, the red one on the base ([Look.halInvert] reverses the
 *   order). Light spreads as it goes down through the emulsion (irradiation, [SCATTER_UM] per depth), so the deepest
 *   layer is the softest; this is applied to the scene light before the film's own curve.
 * - **Crystals**: log-normal sizes (median [d0] µm, [SIZE_SIGMA]) in [CLASSES] size classes, packed through each
 *   layer's thickness ([PACKING], [THICK_UM]). A crystal becomes developable when it has caught [HITS] photons (the latent-image speck); bigger crystals
 *   catch more, so they develop first: shadows are carried by a few big crystals (coarse grain), highlights by many
 *   small ones as well (finer grain).
 * - **Development**: each developed crystal turns into a dye cloud ([CLOUD_X] × its size, × the look's grain size) whose
 *   dye is proportional to its silver (∝ size³). The cloud spreads the crystal's dye over the pixels around it.
 *
 * Pixel by pixel this is exact without drawing every crystal: crystals sit at random (Poisson), each develops
 * independently, so the number of developed crystals of a class in a pixel is Poisson with mean
 * crystals × P(≥ HITS photons). Drawing that number is the same, statistically, as simulating each of the thousands
 * of crystals in the pixel, and keeps a 12 MP photo at a few seconds. [GrainMicroscope] draws the individual crystals.
 *
 * The film's mean response stays spektrafilm's: the photon exposure of each pixel is chosen so that the expected
 * developed share equals the negative's density code there (+ [FOG]). The crystal size is set so that the grain at
 * mid-grey is as strong as the look's Grain asks ([forLook]): the Grain slider means the same as with the fast grain,
 * which the preview keeps. Like the fast grain it is evened over the print's slope (Tom's scans: even grain).
 * Crystals are not spread evenly: they gather in clumps, which Tom's scans show at 25–32 µm ([CLUMP_UM], [Type.clumpW]).
 * 1.5.81: the crystals' kind follows the stock ([typeFor]): tabular for modern colour film, cubic for black and white
 * and Kodachrome.
 * Colour: the layers are independent, but scans of Tom's negatives show colour grain at about a third of the
 * brightness grain, so the colour part is scaled by [chroma].
 */
class Emulsion(
    /** Median crystal diameter of the green layer, µm. */
    val d0: Float,
    /** µm per pixel (24 mm short side). */
    val umPerPx: Float,
    /** Cloud size multiplier ([Look.grainSize]). */
    private val cloudMul: Float,
    /** Colour share of the grain (1 = independent layers, 0 = one layer for all three: black and white). */
    val chroma: Float,
    private val seed: Int,
    /** Layer order reversed ([Look.halInvert]). */
    val inverted: Boolean = false,
    /** The print's brightness slope at mid-grey ([LookProcessor.fromEmulsion] evens the grain over the slope). */
    val midSlope: Float = 1f,
    /** 1.5.81: the kind of crystals of the stock ([typeFor]). */
    val type: Type = TABULAR,
    /** 1.5.82: the stock's total blur σ (µm) at the top, middle and bottom layer, from its MTF ([StockPhysics.blurUm]). */
    private val blurUm: FloatArray? = null,
    /** 1.5.102: grain weight of each layer (R, G, B) after the colour mix ([StockPhysics.layerGrain]); null = even. */
    private val layerGrain: FloatArray? = null,
) {
    /**
     * 1.5.81: crystal kind of a stock. [sizeSigma]: spread of sizes. [dyeExp]: image-forming material per crystal ∝
     * size^dyeExp (flat tabular plates hold silver ∝ area × a thin, fairly fixed thickness; cubic grains ∝ volume).
     * [cloudX]: dye cloud (or, in black and white, developed silver filament) size / crystal size. [clumpW]: clumping.
     */
    data class Type(val id: String, val name: String, val sizeSigma: Float, val dyeExp: Float, val cloudX: Float, val clumpW: Float)

    /** Per layer (R, G, B): crystal diameters per class (µm), crystals per pixel per class, dye per crystal, normaliser. */
    private val diam = Array(3) { c -> FloatArray(CLASSES) { k -> d0 * LAYER_SIZE[c] * exp(type.sizeSigma * Z[k]) } }
    private val area = Array(3) { c -> FloatArray(CLASSES) { k -> (PI * diam[c][k] * diam[c][k] / 4).toFloat() } }
    val perPx = Array(3) { c ->
        // Crystals stack through the layer's thickness: a monolayer at PACKING, THICK_UM / diameter deep.
        val meanA = area[c].average().toFloat()
        val stack = THICK_UM / diam[c].average().toFloat()
        FloatArray(CLASSES) { PACKING * stack * umPerPx * umPerPx / meanA / CLASSES }
    }
    private val dye = Array(3) { c -> FloatArray(CLASSES) { k -> Math.pow(diam[c][k].toDouble(), type.dyeExp.toDouble()).toFloat() } }
    private val dyeAll = FloatArray(3) { c -> (0 until CLASSES).sumOf { k -> (perPx[c][k] * dye[c][k]).toDouble() }.toFloat() }
    /** Gaussian sigma (px) of each class's dye cloud. */
    val cloudSigma = Array(3) { c -> FloatArray(CLASSES) { k -> type.cloudX * cloudMul * diam[c][k] * 0.5f / umPerPx * 0.6f } }
    private val kernels = Array(3) { c -> Array(CLASSES) { k -> gauss1(cloudSigma[c][k]) } }
    /** Irradiation sigma (px) of each layer (R, G, B), by its depth. */
    val scatterSigma = FloatArray(3) { c ->
        val b = blurUm ?: return@FloatArray SCATTER_UM[depth(c)] / umPerPx
        // 1.5.82: the datasheet MTF is the whole layer (light spread + dye clouds); the clouds already blur, the rest is light.
        val cloudUm = cloudSigma[c].average().toFloat() * umPerPx
        sqrt(max(b[depth(c)] * b[depth(c)] - cloudUm * cloudUm, MIN_SCATTER_UM * MIN_SCATTER_UM)) / umPerPx
    }
    private val scatterKernels = Array(3) { gauss1(scatterSigma[it]) }
    /** Clump size, px. */
    val clumpPx = max(1f, CLUMP_UM * cloudMul / umPerPx)
    val cloudMargin = kernels.maxOf { ks -> ks.maxOf { it.size / 2 } }
    val scatterMargin = scatterKernels.maxOf { it.size / 2 }

    /** Depth of layer c (0 = top). */
    fun depth(c: Int): Int = if (inverted) c else 2 - c

    // log10 photon exposure (photons / µm²) → expected developed dye share, per layer; and its inverse.
    private val tabN = 512
    private val logH0 = -4f
    private val logH1 = 5f
    /** P(developable) per layer, class and exposure step. */
    private val pTab = Array(3) { c -> Array(CLASSES) { k -> FloatArray(tabN) { i -> pHit(Math.pow(10.0, (logH0 + (logH1 - logH0) * i / (tabN - 1)).toDouble()) * area[c][k]).toFloat() } } }
    private val share = Array(3) { c -> FloatArray(tabN) { i ->
        var s = 0.0
        for (k in 0 until CLASSES) s += perPx[c][k] * dye[c][k] * pTab[c][k][i]
        (s / dyeAll[c]).toFloat()
    } }

    /** Exposure, as a fractional step of the tables, at which layer [c] develops share [f]. */
    fun exposureStep(c: Int, f: Float): Float {
        val t = share[c]
        if (f <= t[0]) return 0f
        if (f >= t[tabN - 1]) return (tabN - 1).toFloat()
        var lo = 0; var hi = tabN - 1
        while (hi - lo > 1) { val m = (lo + hi) ushr 1; if (t[m] < f) lo = m else hi = m }
        return lo + (f - t[lo]) / (t[hi] - t[lo]).coerceAtLeast(1e-9f)
    }

    /** Photon exposure (log10, photons/µm²) at table step [step]. */
    fun logExposureAt(step: Float): Float = logH0 + (logH1 - logH0) * step / (tabN - 1)

    /** Probability that a crystal of class k in layer c is developable at table step [step]. */
    fun pDev(c: Int, k: Int, step: Float): Float {
        val t = pTab[c][k]
        val i = min(step.toInt(), tabN - 2)
        return t[i] + (t[i + 1] - t[i]) * (step - i)
    }

    /** Developed share for density code [u] ([FOG] = share at the film's dMin). */
    fun shareFor(u: Float): Float = (FOG + (1f - FOG) * u.coerceIn(0f, 1f)).coerceAtMost(SHARE_MAX)

    /**
     * Grain of rows [ty0]..[ty1]: the deviation of each layer's developed dye from its mean, in density-code units,
     * into [dev] (3 per pixel, (ty1 − ty0) × w). [u] holds the density codes of rows [uy0]..[uy1] (3 per pixel) and
     * must reach [cloudMargin] rows past the strip where the picture has them.
     */
    fun render(u: FloatArray, w: Int, uy0: Int, uy1: Int, ty0: Int, ty1: Int, dev: FloatArray) {
        val m = cloudMargin
        val ry0 = max(uy0, ty0 - m); val ry1 = min(uy1, ty1 + m)
        val rows = ry1 - ry0
        val field = FloatArray(rows * w)
        val tmp = FloatArray(rows * w)
        val acc = FloatArray(3 * (ty1 - ty0) * w)
        val varAcc = FloatArray((ty1 - ty0) * w)
        val step = FloatArray(rows * w)
        val layers = if (chroma <= 0f) 1 else 3
        for (c in 0 until layers) {
            // Black and white: the green layer stands for the single emulsion.
            val cu = if (layers == 1) 1 else c
            for (y in ry0 until ry1) for (x in 0 until w) step[(y - ry0) * w + x] = exposureStep(c, shareFor(u[((y - uy0) * w + x) * 3 + cu]))
            java.util.Arrays.fill(varAcc, 0f)
            for (k in 0 until CLASSES) {
                val n = perPx[c][k]
                val wk = dye[c][k] / dyeAll[c] / (1f - FOG)
                val g2 = kernels[c][k].let { kk -> val g = kk.sumOf { (it * it).toDouble() }.toFloat(); g * g }
                for (y in ty0 until ty1) for (x in 0 until w) varAcc[(y - ty0) * w + x] += n * pDev(c, k, step[(y - ry0) * w + x]) * wk * wk * g2
                for (y in ry0 until ry1) {
                    val rng = Rng(y, c * CLASSES + k, seed)
                    for (x in 0 until w) {
                        val p = pDev(c, k, step[(y - ry0) * w + x])
                        val mean = n * p
                        val cnt = rng.poisson(x, mean)
                        field[(y - ry0) * w + x] = (cnt - mean) * wk
                    }
                }
                blur(field, tmp, w, rows, kernels[c][k])
                for (y in ty0 until ty1) {
                    val src = (y - ry0) * w; val dst = (y - ty0) * w
                    for (x in 0 until w) acc[(dst + x) * 3 + c] += field[src + x]
                }
            }
            // Clumps: crystals gather unevenly, so the grain also varies at [CLUMP_UM] (Tom's scans).
            val cp = clumpPx
            for (y in ty0 until ty1) for (x in 0 until w) {
                val i = (y - ty0) * w + x
                val z = Developer.valueNoise(x / cp, y / cp, seed + 97 * (c + 1)) / VN_SD
                acc[i * 3 + c] += sqrt(varAcc[i]) * type.clumpW * z
            }
        }
        val n = (ty1 - ty0) * w
        if (layers == 1) {
            for (i in 0 until n) { dev[i * 3] = acc[i * 3]; dev[i * 3 + 1] = acc[i * 3]; dev[i * 3 + 2] = acc[i * 3] }
        } else {
            val lw = layerGrain ?: EVEN
            for (i in 0 until n) {
                val r = acc[i * 3]; val g = acc[i * 3 + 1]; val b = acc[i * 3 + 2]
                val mean = (r + g + b) / 3f
                dev[i * 3] = (mean + chroma * (r - mean)) * lw[0]
                dev[i * 3 + 1] = (mean + chroma * (g - mean)) * lw[1]
                dev[i * 3 + 2] = (mean + chroma * (b - mean)) * lw[2]
            }
        }
    }

    /** Irradiation: blur of each layer's scene light (3 per pixel, [rows] × [w]) with its depth's spread, in place. */
    fun scatter(light: FloatArray, w: Int, rows: Int) {
        val plane = FloatArray(rows * w); val tmp = FloatArray(rows * w)
        for (c in 0..2) {
            if (scatterKernels[c].size <= 1) continue
            for (i in 0 until rows * w) plane[i] = light[i * 3 + c]
            blur(plane, tmp, w, rows, scatterKernels[c])
            for (i in 0 until rows * w) light[i * 3 + c] = plane[i]
        }
    }

    /** Standard deviation of the grain (density code) of layer c at density code [u], from the model (no sampling). */
    fun sigma(c: Int, u: Float): Float {
        val st = exposureStep(c, shareFor(u))
        var v = 0.0
        for (k in 0 until CLASSES) {
            val wk = dye[c][k] / dyeAll[c] / (1f - FOG)
            val g = kernels[c][k].sumOf { (it * it).toDouble() }
            v += perPx[c][k] * pDev(c, k, st) * wk * wk * g * g
        }
        return sqrt(v * (1 + type.clumpW * type.clumpW)).toFloat()
    }

    /** 1.5.192: share of the crystals' own grain (without the clumps) of layer [c] left when [k] × [k] pixels become one, at mid density. */
    fun shrunk(c: Int, k: Float): Float {
        val st = exposureStep(c, shareFor(0.5f))
        var full = 0.0; var small = 0.0
        for (i in 0 until CLASSES) {
            val v = (perPx[c][i] * pDev(c, i, st) * dye[c][i] * dye[c][i]).toDouble()
            val g = kernels[c][i].sumOf { (it * it).toDouble() }
            val s = PreviewGrain.axisVar(cloudSigma[c][i], k)
            full += v * g * g
            small += v * minOf(g * g, (s * s).toDouble())
        }
        return if (full <= 0.0) 1f else sqrt(small / full).toFloat()
    }

    /** Small per-row generator; a pixel's draws depend only on (x, y, stream, seed), so strips don't show. */
    private class Rng(y: Int, stream: Int, seed: Int) {
        private val base = y.toLong() * -3335678366873096957L + stream * 0x632BE59BD9B4E019L + seed.toLong() * -4658895280553007687L
        private var s = 0L
        private fun next(): Float {
            s += -7046029254386353131L
            var z = s
            z = (z xor (z ushr 30)) * -4658895280553007687L
            z = (z xor (z ushr 27)) * -7723592293110705685L
            z = z xor (z ushr 31)
            return (z ushr 40).toFloat() / (1 shl 24).toFloat()
        }
        fun poisson(x: Int, mean: Float): Float {
            // Hash (finalise) the start; y has its own multiplier (sharing x's made the draws depend on x + y: diagonal stripes).
            var h = base + x.toLong() * 0x9E3779B97F4A7C15uL.toLong()
            h = (h xor (h ushr 33)) * -49064778989728563L
            h = (h xor (h ushr 33)) * -4265267296055464877L
            s = h xor (h ushr 33)
            if (mean <= 0f) return 0f
            if (mean > 25f) {
                // Normal with the Poisson's mean and variance (sum of four uniforms, var 1/3 each → scaled).
                val g = (next() + next() + next() + next() - 2f) * 1.7320508f
                return max(0f, mean + sqrt(mean) * g)
            }
            val l = exp(-mean)
            var k = 0
            var p = next()
            while (p > l && k < 200) { k++; p *= next() }
            return k.toFloat()
        }
    }

    companion object {
        /** Size classes, at the quartile midpoints of a normal (equal counts). */
        const val CLASSES = 4
        private val Z = floatArrayOf(-1.15f, -0.32f, 0.32f, 1.15f)
        /**
         * Modern colour films (Kodak's T-Grain, Fuji's equivalents, Vision3, slides): flat tabular crystals of fairly even
         * size; their silver is ∝ area × a thin plate, so big ones weigh less and the grain is finer and more even.
         */
        val TABULAR = Type("tabular", "Tabular crystals (modern colour film)", 0.3f, 2.3f, 3.2f, 0.85f)
        /** Older cubic / cubo-octahedral crystals (Double-X, Tri-X, Kodachrome): wide size spread, silver ∝ volume. */
        val CUBIC = Type("cubic", "Cubic crystals (Kodachrome)", 0.5f, 3f, 2.6f, 1.15f)
        /** Black and white: cubic crystals whose image is the developed silver itself (filaments ~1.6× the crystal), no dye. */
        val CUBIC_BW = Type("cubicBw", "Cubic crystals, silver image (black and white)", 0.5f, 3f, 1.6f, 1.15f)

        /** The crystal kind of a stock. */
        fun typeFor(stock: String): Type = when (stock) {
            in BW_STOCKS -> CUBIC_BW
            "kodachrome64", "kodachrome25" -> CUBIC
            else -> TABULAR
        }

        /** Size spread of the default (tabular) crystals; each [Type] has its own. */
        const val SIZE_SIGMA = 0.3f
        /** Crystal size relative to the green layer (R, G, B): the blue layer has the largest, fastest crystals. */
        val LAYER_SIZE = floatArrayOf(0.95f, 1f, 1.15f)
        /** Share of a crystal monolayer's area covered by crystals (projected). */
        const val PACKING = 0.6f
        /** Thickness of each colour layer, µm (crystals stack through it). */
        const val THICK_UM = 5f
        /** Photons a crystal must catch to become developable (the latent-image speck of ~4 silver atoms). */
        const val HITS = 4
        /** Dye cloud diameter / crystal diameter of the default (tabular) crystals; each [Type] has its own. */
        const val CLOUD_X = 3.2f
        /** Irradiation spread by depth (top, middle, bottom), µm. */
        val SCATTER_UM = floatArrayOf(1.5f, 3.5f, 6f)
        /** 1.5.82: least light spread kept when a stock's clouds alone already match its MTF, µm. */
        const val MIN_SCATTER_UM = 0.5f
        /** Clump size (µm, × the look's grain size), from Tom's scans (clumps ≈ 25–32 µm); its share is per [Type]. */
        const val CLUMP_UM = 28f
        /** Standard deviation of [Developer.valueNoise] at a random position. */
        const val VN_SD = 0.192f
        /** Developed share at the film's dMin (fog), and the largest modelled. */
        const val FOG = 0.04f
        const val SHARE_MAX = 0.995f
        const val D_MIN = 0.05f
        const val D_MAX = 8f

        /** P(Poisson(λ) ≥ [HITS]). */
        fun pHit(lambda: Double): Double {
            if (lambda <= 0.0) return 0.0
            var term = exp(-lambda); var cdf = term
            for (i in 1 until HITS) { term *= lambda / i; cdf += term }
            return (1.0 - cdf).coerceIn(0.0, 1.0)
        }

        /** Normalised 1-D Gaussian, radius 3σ (a single tap below σ 0.15). */
        fun gauss1(sigma: Float): FloatArray {
            if (sigma < 0.15f) return floatArrayOf(1f)
            val r = min(ceil(3f * sigma).toInt(), 12)
            val k = FloatArray(2 * r + 1) { val d = it - r; exp(-d * d / (2f * sigma * sigma)) }
            val s = k.sum(); for (i in k.indices) k[i] /= s
            return k
        }

        /** Separable blur of [a] ([w] × [h]) with [k], edges clamped; [tmp] same size. */
        fun blur(a: FloatArray, tmp: FloatArray, w: Int, h: Int, k: FloatArray) {
            if (k.size <= 1) return
            val r = k.size / 2
            for (y in 0 until h) { val o = y * w
                for (x in 0 until w) { var s = 0f; for (j in -r..r) s += a[o + (x + j).coerceIn(0, w - 1)] * k[j + r]; tmp[o + x] = s } }
            for (y in 0 until h) for (x in 0 until w) {
                var s = 0f; for (j in -r..r) s += tmp[(y + j).coerceIn(0, h - 1) * w + x] * k[j + r]; a[y * w + x] = s
            }
        }

        /**
         * The emulsion for [look] on a photo with short side [shortSide] px, or null without grain. The crystal size is
         * found so that the green layer's grain at mid-grey ([midU], density code) is the look's: GRAIN_T × grain / slope,
         * as the fast grain.
         */
        fun forLook(look: Look, shortSide: Int, seed: Int, bw: Boolean, midU: FloatArray, midSlope: Float, type: Type = TABULAR, blurUm: FloatArray? = null): Emulsion? {
            if (look.grainDev <= 0.001f) return null
            val um = 24000f / shortSide.coerceAtLeast(1)
            val slope = max(midSlope, Look.GRAIN_MIN_SLOPE)
            val target = look.grainDev * Look.GRAIN_T / slope
            val chroma = if (bw) 0f else CHROMA
            // The colour mix changes the grain's size per channel: mean of three + chroma × the rest.
            val mixVar = if (bw) 1f else (1f / 3f + chroma * chroma * 2f / 3f)
            // 1.5.102: the green layer's own weight, as the fast grain gives it (Look.grainLayerG).
            val lw = if (bw) null else floatArrayOf(look.grainLayerR, look.grainLayerG, look.grainLayerB)
            fun sd(d: Float) = Emulsion(d, um, look.grainSize, chroma, seed, look.halInvert, 1f, type).sigma(1, midU[1]) * sqrt(mixVar) * (lw?.get(1) ?: 1f)
            var lo = ln(D_MIN); var hi = ln(D_MAX)
            repeat(28) { val m = (lo + hi) / 2; if (sd(exp(m)) < target) lo = m else hi = m }
            return Emulsion(exp((lo + hi) / 2), um, look.grainSize, chroma, seed, look.halInvert, slope, type, blurUm, lw)
        }

        private val EVEN = floatArrayOf(1f, 1f, 1f)

        /** Colour share of the grain ([Look.GRAIN_CHROMA]-like, from Tom's scans). */
        val CHROMA = Look.GRAIN_CHROMA / sqrt(2f)
    }
}
