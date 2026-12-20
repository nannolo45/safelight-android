package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.5.58: high-ISO RAW keeps more texture (selfies at ISO 3100–4100 looked beauty-filtered). */
class Selfie1558Test {
    @Test fun keepRisesWithIso() {
        assertEquals(LumaDenoise.KEEP, LumaDenoise.keepForIso(400f), 1e-6f)
        assertEquals(LumaDenoise.KEEP, LumaDenoise.keepForIso(800f), 1e-6f)
        assertEquals(LumaDenoise.KEEP_HIGH, LumaDenoise.keepForIso(4096f), 1e-6f)
        val mid = LumaDenoise.keepForIso(1600f)
        assertTrue(mid > LumaDenoise.KEEP && mid < LumaDenoise.KEEP_HIGH)
    }

    @Test fun higherKeepLeavesMoreFineTexture() {
        // Texture as big as the noise: a fine checker of amplitude σ on a flat field.
        val w = 128; val h = 128; val sigma = 0.02f
        fun texture(keep: Float): Float {
            val y = FloatArray(w * h) { i -> 0.4f + if (((i % w) + (i / w)) % 2 == 0) sigma else -sigma }
            val orig = y.copyOf()
            LumaDenoise.denoiseTile(y, FloatArray(w * h) { sigma }, w, h, LumaDenoise.SCALE, keep)
            var s = 0f; for (i in y.indices) s += kotlin.math.abs(y[i] - 0.4f)
            return s / y.size / sigma
        }
        assertTrue(texture(LumaDenoise.KEEP_HIGH) > texture(LumaDenoise.KEEP) + 0.15f)
    }
}

/** 1.5.59: a selfie's skin doesn't pull the preview's white balance (the photo's, from the RAW, ignores it). */
class SelfieWb1559Test {
    /** Neutral walls (35 %), skin (40 %), dark sweater, all under [castLn]. */
    private fun selfie(castLn: Float): FloatArray {
        val r = java.util.Random(5); val n = 3000
        val k = kotlin.math.exp(castLn / 2.0).toFloat()
        val out = FloatArray(n * 3)
        for (i in 0 until n) {
            val l = 0.05f + 0.25f * r.nextFloat()
            val (rr, gg, bb) = when (i % 20) {
                in 0..6 -> Triple(l, l, l)                                   // walls
                in 7..14 -> Triple(l * 1.5f, l, l * 0.73f)                   // skin
                in 15..17 -> Triple(l * 0.1f, l * 0.1f, l * 0.13f)            // sweater (dark)
                else -> Triple(l * 0.7f, l * 0.6f, l * 0.5f)                 // hair
            }
            out[i * 3] = rr * k; out[i * 3 + 1] = gg; out[i * 3 + 2] = bb / k
        }
        return out
    }

    @Test fun skinDoesNotReadAsACast() {
        org.junit.Assert.assertEquals(0f, AutoWb.cast(selfie(0f), 3000), 0.08f)
        org.junit.Assert.assertEquals(0.5f, AutoWb.cast(selfie(0.5f), 3000), 0.1f)
    }
}
