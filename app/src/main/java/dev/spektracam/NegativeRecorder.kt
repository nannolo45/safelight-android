package dev.spektracam

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.net.Uri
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
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 1.5.27: RAW video negative (Tom: record log and develop the film look afterwards, like JPEGs from RAW).
 *
 * The camera streams full RAW frames (4096×3072, measured steady at 30 fps on the Find X3 Neo) next to the preview.
 * Each frame is uploaded to the GPU; every 2×2 sensor block (R, G, G, B) becomes one output pixel ("binned", no
 * demosaic): black level off, lens shading, the camera's white-balance gains, the sensor's colour matrix (the same
 * numbers the RAW photo uses), then [NegLog]. A 16:9 band of the sensor gives 2048×1152. The frames go to the
 * hardware encoder (HEVC, high bitrate) as SFN_<stamp>.mp4 in Movies/Safelight, in sensor orientation with the usual
 * orientation hint. Exposure and ISO of every frame go to a small file (filesDir/negatives/<name>.txt), so the
 * development meters and exposes each frame exactly as the live preview did.
 *
 * The live preview keeps showing the look (from the normal preview stream). Nothing here touches the preview renderer.
 */
class NegativeRecorder(
    private val context: Context,
    fps: Int,
    withAudio: Boolean,
    orientationHint: Int,
    private val chars: CameraCharacteristics,
    private val fNumber: Float,
    private val rawW: Int,
    private val rawH: Int,
    onDone: (uri: Uri?, error: String?) -> Unit,
) {
    val outW = (rawW / 2) and 1.inv()
    val outH = ((rawW * 9 / 16) / 2) and 1.inv()
    private val cropRows = outH * 2
    private val offRow = ((rawH - cropRows) / 2) and 1.inv()

    val video = VideoRecorder(context, VideoMode(outW, outH, fps), true, QUALITY, withAudio, false, orientationHint,
        prefix = NegLog.PREFIX) { uri, err -> finishSidecar(uri != null); onDone(uri, err) }

    private val thread = HandlerThread("negative-gl").also { it.start() }
    private val gl = Handler(thread.looper)
    private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surf: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var rawTex = 0
    private var shadeTex = 0
    private var shadeKey = ""
    private var quad: java.nio.FloatBuffer? = null
    /** 1.5.211: the look on the shoot screen when filming began: what quick develop uses. */
    var shotLook: NegativeLook? = null
    @Volatile private var running = false
    @Volatile var dropped = 0
        private set
    @Volatile var drawn = 0
        private set
    private var seed = 0

    // ---------- per-frame metadata from the capture results (camera thread) ----------

    @Volatile private var meta: RawMeta? = null
    private val metaReader = RawMeta.Reader(chars)
    private val cfa = RawFrame.cfaColors(chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0)
    private val rggb = RawFrame.rggbIndex(chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0)
    private val expTs = LongArray(64); private val expNs = LongArray(64); private val expIso = IntArray(64); private var expN = 0
    private val sidecar = StringBuilder()

    /** Camera thread, every capture result while recording. */
    fun onResult(res: TotalCaptureResult) {
        val ts = res.get(CaptureResult.SENSOR_TIMESTAMP)
        val e = res.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val iso = res.get(CaptureResult.SENSOR_SENSITIVITY)
        if (ts != null && e != null && iso != null) synchronized(expTs) {
            val i = expN % expTs.size; expTs[i] = ts; expNs[i] = e; expIso[i] = iso; expN++
        }
        try { meta = metaReader.read(res); metaSeen++ } catch (t: Throwable) { Log.w(TAG, "meta", t); if (firstError == null) firstError = "colour data: ${t.message}" }
    }

    /** Exposure (ns) and ISO of the frame taken at [ts], or the newest known. */
    private fun exposureAt(ts: Long): Pair<Long, Int>? = synchronized(expTs) {
        if (expN == 0) return null
        for (k in 0 until minOf(expN, expTs.size)) if (expTs[k] == ts) return expNs[k] to expIso[k]
        val i = (expN - 1) % expTs.size
        expNs[i] to expIso[i]
    }

    // ---------- lifecycle ----------

    /** Create the file and the encoder, and set up the GPU. Throws if either fails ([video].diag says why). */
    fun start() {
        video.start()
        val ok = CountDownLatch(1)
        var err: String? = null
        gl.post {
            try { initGl() } catch (t: Throwable) { err = t.message ?: t.toString(); Log.e(TAG, "gl init", t) }
            ok.countDown()
        }
        if (!ok.await(3, TimeUnit.SECONDS)) err = err ?: "GPU setup timed out"
        if (err != null) {
            video.stop()
            gl.post { releaseGl() }
            thread.quitSafely()
            throw IllegalStateException("RAW video: $err")
        }
        Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (running && rawSeen == 0) {
                if (firstError == null) firstError = "the camera sent no RAW frame in 2 s"
                onNoFrames?.invoke()
            }
        }, 2500)
        sidecar.append("neg1 f=$fNumber w=$outW h=$outH k=${NegLog.K} max=${NegLog.MAX}\n")
        running = true
    }

    /**
     * Camera thread: a RAW frame. 1.5.32: its 16:9 band is copied into one of two buffers of our own (~4 ms) and the
     * image goes straight back to the camera, so the camera never waits for the GPU (1.5.27 handed the image itself
     * to the GPU thread: on Tom's phone the first frame never finished and the preview froze). No free buffer = dropped.
     */
    fun onImage(img: Image) {
        try {
            rawSeen++
            if (!running) return
            val buf = pool.poll() ?: run { dropped++; return }
            val t0 = System.nanoTime()
            val plane = img.planes[0]
            val rs = plane.rowStride
            val src = plane.buffer
            buf.clear()
            if (rs == rawW * 2) {
                src.position(offRow * rs); src.limit(offRow * rs + cropRows * rs)
                buf.put(src)
            } else for (r in 0 until cropRows) {
                src.limit((offRow + r) * rs + rawW * 2); src.position((offRow + r) * rs)
                buf.put(src)
            }
            buf.flip()
            val ts = img.timestamp
            copyMs.add((System.nanoTime() - t0) / 1e6)
            gl.post {
                try { if (running) draw(buf, ts) } catch (t: Throwable) {
                    Log.e(TAG, "draw", t); if (firstError == null) firstError = "$stage: ${t.javaClass.simpleName} ${t.message ?: ""}"
                } finally { stage = "idle"; pool.offer(buf) }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "copy", t); if (firstError == null) firstError = "copy: ${t.javaClass.simpleName} ${t.message ?: ""}"
        } finally { img.close() }
    }

    /** 1.5.36: what the camera reported going wrong while recording (failed captures, lost frames), for Camera info. */
    private val trouble = java.util.concurrent.ConcurrentHashMap<String, Int>()
    fun onCameraTrouble(what: String) { trouble.merge(what, 1, Int::plus) }
    @Volatile private var rawSeen = 0
    /** Called (main thread) when no RAW frame has arrived 2 s after the start: the recording should stop. */
    var onNoFrames: (() -> Unit)? = null

    /** Two frame buffers (the band of the sensor, 16 bits a sample). */
    private val pool = java.util.concurrent.ArrayBlockingQueue<ByteBuffer>(2).apply {
        repeat(2) { offer(ByteBuffer.allocateDirect(rawW * 2 * cropRows).order(ByteOrder.nativeOrder())) }
    }
    /** Timing per step (ms), for Camera info. */
    private class Stat { private val v = ArrayList<Double>(); @Synchronized fun add(x: Double) { if (v.size < 2000) v += x }
        @Synchronized fun text(): String { if (v.isEmpty()) return "—"; val s = v.sorted(); return "%.1f/%.1f".format(java.util.Locale.US, s[s.size / 2], s.last()) } }
    private val copyMs = Stat(); private val uploadMs = Stat(); private val drawMs = Stat(); private val swapMs = Stat()
    @Volatile private var stage = "idle"
    @Volatile private var stageAt = 0L
    @Volatile private var firstError: String? = null
    @Volatile private var metaSeen = 0

    /** Stop taking frames, finish the file in the background; onDone follows. */
    fun stop() {
        running = false
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        gl.post {
            releaseGl()
            if (stopped.compareAndSet(false, true)) video.stop()
            thread.quitSafely()
        }
        // A GPU step that never returns must not leave the file unfinished.
        Handler(android.os.Looper.getMainLooper()).postDelayed({ if (stopped.compareAndSet(false, true)) video.stop() }, 3000)
    }

    val diag get() = "RAW negative ${outW}×$outH from ${rawW}×$rawH, $drawn frames, $dropped dropped, colour data $metaSeen · " +
        "RAW frames in $rawSeen · " + (if (trouble.isEmpty()) "" else "camera: " + trouble.entries.joinToString { "${it.key} ×${it.value}" } + " · ") +
        "ms median/worst: copy ${copyMs.text()}, upload ${uploadMs.text()}, draw ${drawMs.text()}, encoder hand-over ${swapMs.text()}" +
        (if (stage != "idle") " · STUCK in $stage for ${(System.nanoTime() - stageAt) / 1_000_000} ms" else "") +
        (firstError?.let { " · error: $it" } ?: "") + " · ${video.diag}"

    private fun finishSidecar(ok: Boolean) {
        if (!ok || video.displayName.isEmpty()) return
        try {
            val dir = File(context.filesDir, "negatives").apply { mkdirs() }
            File(dir, video.displayName + ".txt").writeText(sidecar.toString())
            shotLook?.let { NegativeLook.save(context, video.displayName, it) }
        } catch (e: Exception) { Log.w(TAG, "sidecar", e) }
    }

    // ---------- GPU ----------

    private fun initGl() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        check(EGL14.eglInitialize(dpy, v, 0, v, 1)) { "no EGL display" }
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE,
        )
        val cfg = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        check(EGL14.eglChooseConfig(dpy, attrs, 0, cfg, 0, 1, n, 0) && n[0] > 0) { "no recordable EGL config" }
        ctx = EGL14.eglCreateContext(dpy, cfg[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        check(ctx != EGL14.EGL_NO_CONTEXT) { "no GL context" }
        surf = EGL14.eglCreateWindowSurface(dpy, cfg[0], video.inputSurface, intArrayOf(EGL14.EGL_NONE), 0)
        check(surf != null && surf != EGL14.EGL_NO_SURFACE) { "encoder surface refused (0x${Integer.toHexString(EGL14.eglGetError())})" }
        check(EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) { "makeCurrent failed" }
        EGL14.eglSwapInterval(dpy, 0)

        program = link(VS, FS)
        val t = IntArray(2)
        GLES30.glGenTextures(2, t, 0); rawTex = t[0]; shadeTex = t[1]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTex)
        // 1.5.32: the 16-bit samples as two 8-bit channels (low, high byte): a plain format every GPU uploads fast.
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RG8, rawW, cropRows)
        params(GLES30.GL_NEAREST)
        // No shading map yet: flat 1.0.
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, shadeTex)
        params(GLES30.GL_LINEAR)
        uploadShade(floatArrayOf(1f, 1f, 1f, 1f), 1, 1)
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
        // 1.5.38: always on unit 1. 1.5.36 uploaded it on unit 0 right after the RAW band, so in every frame that brought a
        // new shading map the shader read the 17×13 shading grid as the picture: black frames, every other one on Tom's phone.
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, shadeTex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
        val b = ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(v); position(0) }
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, cols, rows, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, b)
    }

    private fun mark(s: String) { stage = s; stageAt = System.nanoTime() }

    private fun draw(band: ByteBuffer, ts: Long) {
        val m = meta ?: run { dropped++; return }  // no colour data yet (first frame)
        val pts = video.frameTime(ts)
        if (pts < 0) return
        mark("upload")
        val t0 = System.nanoTime()
        if (m.shading != null && m.shKey != shadeKey) { uploadShade(m.shading, m.shRows, m.shCols); shadeKey = m.shKey }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, rawW, cropRows, GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, band)
        val t1 = System.nanoTime()
        uploadMs.add((t1 - t0) / 1e6)
        mark("draw")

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
        GLES30.glUniform1i(u("uOffRow"), offRow)
        GLES30.glUniform1i(u("uOutH"), outH)
        GLES30.glUniform3f(u("uLog"), NegLog.K, NegLog.MAX, NegLog.RANGE)
        GLES30.glUniform1ui(u("uSeed"), (seed++ * 7919) and 0xFFFF)
        val q = quad!!
        val aPos = GLES30.glGetAttribLocation(program, "aPos")
        GLES30.glVertexAttribPointer(aPos, 2, GLES30.GL_FLOAT, false, 8, q)
        GLES30.glEnableVertexAttribArray(aPos)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        val t2 = System.nanoTime()
        drawMs.add((t2 - t1) / 1e6)
        mark("encoder hand-over")
        EGLExt.eglPresentationTimeANDROID(dpy, surf, pts)
        EGL14.eglSwapBuffers(dpy, surf)
        swapMs.add((System.nanoTime() - t2) / 1e6)
        drawn++
        val ex = exposureAt(ts)
        if (ex != null) sidecar.append(pts / 1000).append(' ').append(ex.first).append(' ').append(ex.second).append('\n')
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
        private const val TAG = "NegativeRecorder"
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        /** Bitrate class for negatives (VideoPlan.bitrate): an intermediate to grade, so far above normal video. */
        const val QUALITY = "neg"

        const val VS = """#version 300 es
in vec2 aPos;
void main() { gl_Position = vec4(aPos, 0.0, 1.0); }
"""

        /** One output pixel = one 2×2 sensor block of the 16:9 band; row 0 of the image is the top of the band. */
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
uniform int uOffRow;
uniform int uOutH;
uniform vec3 uLog;
uniform uint uSeed;
out vec4 fragColor;
float hash(uvec2 p, uint s) {
    uint h = p.x * 1973u + p.y * 9277u + s * 26699u + uSeed * 104729u;
    h = (h ^ (h >> 13u)) * 1274126177u;
    h = h ^ (h >> 16u);
    return float(h & 65535u) / 65535.0;
}
void main() {
    ivec2 q = ivec2(gl_FragCoord.xy);
    int row = uOutH - 1 - q.y;
    ivec2 b = ivec2(q.x * 2, row * 2);
    vec2 uv = (vec2(float(b.x) + 1.0, float(b.y + uOffRow) + 1.0)) / uFull;
    vec4 sh = texture(uShade, uv);
    const vec2 W16 = vec2(255.0, 65280.0);
    vec4 v = floor(vec4(
        dot(texelFetch(uRaw, b, 0).rg, W16),
        dot(texelFetch(uRaw, b + ivec2(1, 0), 0).rg, W16),
        dot(texelFetch(uRaw, b + ivec2(0, 1), 0).rg, W16),
        dot(texelFetch(uRaw, b + ivec2(1, 1), 0).rg, W16)) + 0.5);
    vec4 n = (v - uBlack) / (vec4(uWhite) - uBlack) * uGain * sh;
    vec3 c = n.x * uSel[0] + n.y * uSel[1] + n.z * uSel[2] + n.w * uSel[3];
    vec3 cnt = uSel[0] + uSel[1] + uSel[2] + uSel[3];
    c = c / max(cnt, vec3(1.0));
    vec3 l = clamp(uCcm * c, vec3(0.0), vec3(uLog.y));
    vec3 code = log2(vec3(1.0) + l / uLog.x) / uLog.z;
    uvec2 p = uvec2(q);
    vec3 d = vec3(hash(p, 1u) + hash(p, 2u) - 1.0, hash(p, 3u) + hash(p, 4u) - 1.0, hash(p, 5u) + hash(p, 6u) - 1.0);
    fragColor = vec4(clamp(code + d / 255.0, 0.0, 1.0), 1.0);
}
"""
    }
}
