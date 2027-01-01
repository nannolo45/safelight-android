package dev.spektracam

import android.opengl.GLES30
import java.nio.ByteBuffer

/**
 * 1.5.201 (Tom's battery test: the film step drew 276 mA): random numbers for the live picture's grain and dither, read
 * from a tile instead of computed anew for every pixel. Bilinear sampling of the tile is the same value noise
 * (Developer.valueNoise); the tile is shifted at random every frame, so it can't show as a pattern.
 */
object NoiseTex {
    const val SIZE = 512

    /** SIZE x SIZE x RGBA, each byte uniform and independent. */
    fun bytes(): ByteArray = ByteArray(SIZE * SIZE * 4).also { java.util.Random(19991L).nextBytes(it) }

    /** A new texture in the current context, bound to [unit]. */
    fun create(unit: Int): Int {
        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        val b = ByteBuffer.allocateDirect(SIZE * SIZE * 4).put(bytes()); b.position(0)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, SIZE, SIZE, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, b)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_REPEAT)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_REPEAT)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)  // or the next texture made would take the unit
        return t[0]
    }
}
