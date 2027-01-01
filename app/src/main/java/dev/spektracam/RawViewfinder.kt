package dev.spektracam

import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 1.5.115: the RAW viewfinder (Tom, 19 Dec: "let's not rely on Oppo's baked-in solutions for anything at all").
 *
 * Until now the live picture started from the phone's processed preview stream: the ISP's tone curve (which ignores
 * the flat one we ask for), its sharpening and its colour, undone only roughly by the learned calibration, then the
 * film on top. Unspektrawesome showed the difference: the same stock from sensor data looks softer and truer.
 *
 * Here the camera's RAW stream (the same frames the RAW photo is developed from) is binned 2×2 on the GPU exactly as
 * the RAW video negative is ([NegativeRecorder]: black level, lens shading, white-balance gains, the sensor's colour
 * matrix, [NegLog]) and drawn into the renderer's input texture, stamped with the frame's sensor timestamp so the
 * renderer finds its exposure. The renderer decodes it with [CamDecode.NEGATIVE], as it does when developing a
 * negative. The phone's own preview stream still runs (the camera needs it) but nobody looks at it.
 *
 * Like the RAW photo ([RawDeveloper.normalise]) a clipped photosite never turns coloured: every channel is capped
 * where the first one clips at that spot.
 */
class RawViewfinder(
    chars: CameraCharacteristics,
    private val rawW: Int,
    private val rawH: Int,
    private val target: SurfaceTexture,
) {
    val outW = (rawW / 2) and 1.inv()
    val outH = (rawH / 2) and 1.inv()

    private val thread = HandlerThread("raw-viewfinder").also { it.start() }
    private val gl = Handler(thread.looper)
    private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surf: EGLSurface = EGL14.EGL_NO_SURFACE
    private var outSurface: Surface? = null
    private var program = 0
    private var rawTex = 0
    private var shadeTex = 0
    private var shadeKey = ""
    private var quad: java.nio.FloatBuffer? = null
    @Volatile var running = false
        private set
    @Volatile var drawn = 0
        private set
    @Volatile var dropped = 0
        private set
    @Volatile var firstError: String? = null
        private set
    @Volatile private var meta: RawMeta? = null
    private var seed = 0
    private val cfa = RawFrame.cfaColors(chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0)
    private val metaOf = RawMeta.Reader(chars)

    /** Camera thread: every preview capture result (its white balance, colour matrix and shading map). */
    fun onResult(res: TotalCaptureResult) {
        try { meta = metaOf.read(res) } catch (t: Throwable) { if (firstError == null) firstError = "colour data: ${t.message}" }
    }

    fun start(): Boolean {
        val ok = java.util.concurrent.CountDownLatch(1)
        gl.post {
            try { initGl(); running = true } catch (t: Throwable) { firstError = t.message ?: t.toString(); Log.e(TAG, "gl init", t); releaseGl() }
            ok.countDown()
        }
        ok.await(3, java.util.concurrent.TimeUnit.SECONDS)
        return running
    }

    /** Releases the GPU and the renderer's input surface before returning (at most 1 s), so the camera can draw into it again. */
    fun stop() {
        running = false
        val done = java.util.concurrent.CountDownLatch(1)
        gl.post { try { releaseGl() } finally { done.countDown(); thread.quitSafely() } }
        done.await(1, java.util.concurrent.TimeUnit.SECONDS)
    }

    /** Two frame buffers; the camera's image goes back at once (no free buffer = the frame is dropped). */
    private val pool = java.util.concurrent.ArrayBlockingQueue<ByteBuffer>(2).apply {
        repeat(2) { offer(ByteBuffer.allocateDirect(rawW * 2 * rawH).order(ByteOrder.nativeOrder())) }
    }

    /**
     * 1.5.202 (Tom's battery test: 15 frames asked for, 30 still shown): the camera doesn't keep to the frame length it is
     * given, so frames above [fps] are handed back here, before they are copied, sent to the GPU and drawn.
     */
    @Volatile var fps = 30
    private var lastTs = 0L
    @Volatile var skipped = 0
        private set

    /** Camera thread: a RAW frame of the repeating stream. Always closes [img]. */
    fun onImage(img: Image) {
        try {
            if (!running) return
            if (!ViewRate.show(lastTs, img.timestamp, fps)) { skipped++; return }
            lastTs = img.timestamp
            val buf = pool.poll() ?: run { dropped++; return }
            val plane = img.planes[0]
            val rs = plane.rowStride
            val src = plane.buffer
            buf.clear()
            if (rs == rawW * 2) { src.position(0); src.limit(rawH * rs); buf.put(src) }
            else for (r in 0 until rawH) { src.limit(r * rs + rawW * 2); src.position(r * rs); buf.put(src) }
            buf.flip()
            val ts = img.timestamp
            gl.post {
                try { if (running) draw(buf, ts) } catch (t: Throwable) {
                    Log.e(TAG, "draw", t); if (firstError == null) firstError = "${t.javaClass.simpleName} ${t.message ?: ""}"
                } finally { pool.offer(buf) }
            }
        } catch (t: Throwable) {
            if (firstError == null) firstError = "copy: ${t.message}"
        } finally { img.close() }
    }

    val diag get() = "RAW viewfinder ${outW}×$outH from ${rawW}×$rawH: $drawn drawn, $dropped dropped, $skipped skipped" + (firstError?.let { " · error: $it" } ?: "")

    // ---------- GPU ----------

    private fun initGl() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        check(EGL14.eglInitialize(dpy, v, 0, v, 1)) { "no EGL display" }
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL14.EGL_NONE,
        )
        val cfg = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        check(EGL14.eglChooseConfig(dpy, attrs, 0, cfg, 0, 1, n, 0) && n[0] > 0) { "no EGL config" }
        ctx = EGL14.eglCreateContext(dpy, cfg[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        check(ctx != EGL14.EGL_NO_CONTEXT) { "no GL context" }
        target.setDefaultBufferSize(outW, outH)
        val s = Surface(target)
        outSurface = s
        surf = EGL14.eglCreateWindowSurface(dpy, cfg[0], s, intArrayOf(EGL14.EGL_NONE), 0)
        check(surf != null && surf != EGL14.EGL_NO_SURFACE) { "viewfinder surface refused (0x${Integer.toHexString(EGL14.eglGetError())})" }
        check(EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) { "makeCurrent failed" }
        EGL14.eglSwapInterval(dpy, 0)
        program = link(NegativeRecorder.VS, FS)
        val t = IntArray(2)
        GLES30.glGenTextures(2, t, 0); rawTex = t[0]; shadeTex = t[1]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTex)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RG8, rawW, rawH)
        params(GLES30.GL_NEAREST)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, shadeTex)
        params(GLES30.GL_LINEAR)
        uploadShade(floatArrayOf(1f, 1f, 1f, 1f), 1, 1)
        NoiseTex.create(2)
        quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0)
        }
        val err = GLES30.glGetError()
        check(err == GLES30.GL_NO_ERROR) { "GL error 0x${Integer.toHexString(err)} in setup" }
    }

    private fun params(filter: Int) {
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    private fun uploadShade(v: FloatArray, rows: Int, cols: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, shadeTex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
        val b = ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(v); position(0) }
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, cols, rows, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, b)
    }

    private fun draw(raw: ByteBuffer, ts: Long) {
        val m = meta ?: run { dropped++; return }
        if (m.shading != null && m.shKey != shadeKey) { uploadShade(m.shading, m.shRows, m.shCols); shadeKey = m.shKey }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, rawW, rawH, GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, raw)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, outW, outH)
        GLES30.glUseProgram(program)
        fun u(name: String) = GLES30.glGetUniformLocation(program, name)
        GLES30.glUniform1i(u("uRaw"), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, shadeTex)
        GLES30.glUniform1i(u("uShade"), 1)
        val sel = FloatArray(12)
        for (p in 0..3) sel[p * 3 + cfa[p]] = 1f
        GLES30.glUniform3fv(u("uSel"), 4, sel, 0)
        GLES30.glUniform4f(u("uBlack"), m.black[0], m.black[1], m.black[2], m.black[3])
        GLES30.glUniform1f(u("uWhite"), m.white)
        GLES30.glUniform4f(u("uGain"), m.gains[0], m.gains[1], m.gains[2], m.gains[3])
        GLES30.glUniformMatrix3fv(u("uCcm"), 1, true, m.ccm, 0)
        GLES30.glUniform2f(u("uFull"), rawW.toFloat(), rawH.toFloat())
        GLES30.glUniform1i(u("uOutH"), outH)
        GLES30.glUniform3f(u("uLog"), NegLog.K, NegLog.MAX, NegLog.RANGE)
        GLES30.glUniform1i(u("uNoise"), 2)
        seed++
        GLES30.glUniform2i(u("uShift"), (seed * 197) and 511, (seed * 331) and 511)
        val q = quad!!
        val aPos = GLES30.glGetAttribLocation(program, "aPos")
        GLES30.glVertexAttribPointer(aPos, 2, GLES30.GL_FLOAT, false, 8, q)
        GLES30.glEnableVertexAttribArray(aPos)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        // The renderer looks the frame's exposure up by this timestamp (the sensor's, as for the camera's own frames).
        EGLExt.eglPresentationTimeANDROID(dpy, surf, ts)
        EGL14.eglSwapBuffers(dpy, surf)
        drawn++
    }

    private fun releaseGl() {
        if (dpy == EGL14.EGL_NO_DISPLAY) return
        try {
            if (program != 0) GLES30.glDeleteProgram(program)
            if (rawTex != 0) GLES30.glDeleteTextures(2, intArrayOf(rawTex, shadeTex), 0)
        } catch (_: Throwable) {}
        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf)
        if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx)
        surf = EGL14.EGL_NO_SURFACE; ctx = EGL14.EGL_NO_CONTEXT; dpy = EGL14.EGL_NO_DISPLAY
        outSurface?.release(); outSurface = null
    }

    private fun link(vs: String, fs: String): Int {
        fun sh(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src); GLES30.glCompileShader(s)
            val ok = IntArray(1); GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: " + GLES30.glGetShaderInfoLog(s) }
            return s
        }
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, sh(GLES30.GL_VERTEX_SHADER, vs)); GLES30.glAttachShader(p, sh(GLES30.GL_FRAGMENT_SHADER, fs))
        GLES30.glLinkProgram(p)
        val ok = IntArray(1); GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "link: " + GLES30.glGetProgramInfoLog(p) }
        return p
    }

    companion object {
        private const val TAG = "RawViewfinder"

        /**
         * One output pixel = one 2×2 sensor block of the whole frame (row 0 = the sensor's top), as [NegativeRecorder.FS],
         * plus the RAW photo's clip rule: every channel is capped where the first one clips at that spot.
         */
        const val FS = """#version 300 es
precision highp float;
precision highp int;
uniform highp sampler2D uRaw;
uniform sampler2D uShade;
uniform vec3 uSel[4];
uniform vec4 uBlack;
uniform float uWhite;
uniform vec4 uGain;
uniform mat3 uCcm;
uniform vec2 uFull;
uniform int uOutH;
uniform vec3 uLog;
uniform sampler2D uNoise;
uniform ivec2 uShift;
out vec4 fragColor;
void main() {
    ivec2 q = ivec2(gl_FragCoord.xy);
    int row = uOutH - 1 - q.y;
    ivec2 b = ivec2(q.x * 2, row * 2);
    vec2 uv = (vec2(float(b.x) + 1.0, float(b.y) + 1.0)) / uFull;
    vec4 sh = texture(uShade, uv);
    const vec2 W16 = vec2(255.0, 65280.0);
    vec4 v = floor(vec4(
        dot(texelFetch(uRaw, b, 0).rg, W16),
        dot(texelFetch(uRaw, b + ivec2(1, 0), 0).rg, W16),
        dot(texelFetch(uRaw, b + ivec2(0, 1), 0).rg, W16),
        dot(texelFetch(uRaw, b + ivec2(1, 1), 0).rg, W16)) + 0.5);
    vec4 k = uGain * sh;
    vec4 n = min((v - uBlack) / (vec4(uWhite) - uBlack), vec4(1.0)) * k;
    float cap = min(min(k.x, k.y), min(k.z, k.w));
    n = min(n, vec4(cap));
    vec3 c = n.x * uSel[0] + n.y * uSel[1] + n.z * uSel[2] + n.w * uSel[3];
    vec3 cnt = uSel[0] + uSel[1] + uSel[2] + uSel[3];
    c = c / max(cnt, vec3(1.0));
    vec3 l = clamp(uCcm * c, vec3(0.0), vec3(uLog.y));
    vec3 code = log2(vec3(1.0) + l / uLog.x) / uLog.z;
    // 1.5.201: the dither's random numbers come from a tile (NoiseTex), shifted every frame.
    vec3 d = texelFetch(uNoise, (q + uShift) & 511, 0).rgb + texelFetch(uNoise, (q + uShift.yx + ivec2(171, 293)) & 511, 0).gba - 1.0;
    fragColor = vec4(clamp(code + d / 255.0, 0.0, 1.0), 1.0);
}
"""
    }
}
