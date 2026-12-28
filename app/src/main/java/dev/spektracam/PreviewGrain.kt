package dev.spektracam

import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 1.5.192: the viewfinder's grain as the photo's grain looks once the photo is shrunk to the viewfinder's size.
 *
 * The preview used to draw one hard grain per screen pixel at the photo's full strength. A photo shown at that size
 * averages several of its pixels into one, so its grain is weaker and softer: about 0.81 of the strength on a 1080 px
 * wide preview at grain size 1. Here every part of the photo's grain is drawn at its true size on the screen, widened
 * by the averaging ([cell]) and weakened by it ([keep]). [KEEP_A] and [KEEP_P] are fitted to value noise averaged down
 * from 3072 px (within 0.025 for grains of 0.4 to 7 screen pixels).
 *
 * [cells]: size in screen pixels of the fine grain, the clumps and the colour grain. [amps]: their strengths, for
 * noise from [Developer.valueNoise] (or the shader's vnoise), relative to the photo's full-size grain.
 */
class PreviewGrain(val cells: FloatArray, val amps: FloatArray) {
    companion object {
        /** Short side of the photo that crystal grain is taken to be shrunk from. */
        const val PHOTO_SIDE = 3072
        private const val KEEP_A = 0.24f
        private const val KEEP_P = 1.75f
        /** Cell for grain finer than a pixel: neighbouring pixels are independent (irrational, so it doesn't beat). */
        private const val FINE = 0.3713907f
        /** Cell of value noise that is as soft as a dye cloud of σ 1 px, once averaged over the pixel. */
        private const val CLOUD_CELL = 3.4f
        private const val VN = Emulsion.VN_SD

        /** Size of a grain of [s] screen pixels after averaging over the pixel. */
        fun cell(s: Float): Float = sqrt(s * s + 0.5f)

        /** Share of its strength a grain of [s] screen pixels keeps after averaging over the pixel. */
        fun keep(s: Float): Float { val t = s.pow(KEEP_P); return t / (t + KEEP_A) }

        /** The fast grain ([Developer]) of size [grainSize], on a preview with short side [side] px. */
        fun fast(side: Int, grainSize: Float): PreviewGrain {
            val s = side / Look.GRAIN_CELLS * grainSize
            val s2 = s * Look.GRAIN_CLUMP_SIZE
            val n = LookProcessor.GRAIN_NORM_CPU
            val a = keep(s) * n
            return PreviewGrain(floatArrayOf(cell(s), cell(s2), cell(s)),
                floatArrayOf(a, Look.GRAIN_CLUMP_W * keep(s2) * n, Look.GRAIN_CHROMA * a))
        }

        /** The fast grain of looks without a separate print stage: one octave, weighted in the shader as [Developer] does. */
        fun single(side: Int, grainSize: Float): PreviewGrain {
            val s = side / Look.GRAIN_CELLS * grainSize
            val a = keep(s) * 1.6f
            return PreviewGrain(floatArrayOf(cell(s), cell(s), cell(s)), floatArrayOf(a * 0.8f, 0f, a * 0.35f))
        }

        /** Crystal grain [e], made for a photo of [PHOTO_SIDE]: the crystals average out, the clumps mostly stay. */
        fun crystals(side: Int, e: Emulsion): PreviewGrain {
            val k = (PHOTO_SIDE.toFloat() / side.coerceAtLeast(1)).coerceAtLeast(1f)
            val w = e.type.clumpW
            val s = e.clumpPx / k
            // Brightness and colour share together have the grain's strength, as in the fast grain.
            val n = 1f / sqrt((1f + w * w) * (1f + Look.GRAIN_CHROMA * Look.GRAIN_CHROMA)) / VN
            val fine = e.shrunk(1, k) * n
            val clump = w * keep(s) * n
            val chroma = if (e.chroma <= 0f) 0f else Look.GRAIN_CHROMA * sqrt(fine * fine + clump * clump)
            // Big dye clouds reach into the next pixel on the screen too.
            val cloud = CLOUD_CELL * e.cloudSigma[1].average().toFloat() / k
            return PreviewGrain(floatArrayOf(maxOf(FINE, cloud), cell(s), cell(s)), floatArrayOf(fine, clump, chroma))
        }

        /** Variance left, along one axis, of white noise blurred by a Gaussian of [sigma] px and averaged over [k] px. */
        fun axisVar(sigma: Float, k: Float): Float = (1.0 / sqrt(k * k + 4 * PI * sigma * sigma)).toFloat()
    }
}
