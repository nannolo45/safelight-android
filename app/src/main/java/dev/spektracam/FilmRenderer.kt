package dev.spektracam

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.ln
import kotlin.math.max

/**
 * Live preview: camera frames (OES texture) → undo baked gain + EV → 3D LUT (hardware trilinear) → screen.
 */
class FilmRenderer(
    private val view: GLSurfaceView,
    private val onSurfaceTexture: (SurfaceTexture) -> Unit,
) : GLSurfaceView.Renderer {

    @Volatile var look: Look = Look()
    @Volatile var bypass: Boolean = false
    /** Linear gain for manual exposures longer than a preview frame (set by CameraController). */
    @Volatile var previewGain: Float = 1f
    /** 1.5.149: the phone's own picture is shown ([Recipe.phone]): [previewGain] acts on it directly. */
    @Volatile var phone = false
    /** Maps the phone's processed preview toward RAW-linear (fitted from RAW captures). */
    @Volatile var calibration: Calibration = Calibration.identity()
    /** Focus peaking and clipping stripes on the preview (never saved in photos). */
    @Volatile var peaking: Boolean = false
        set(v) { field = v; view.requestRender() }
    @Volatile var clipping: Boolean = false
        set(v) { field = v; view.requestRender() }
    /**
     * Histogram of what the photo will look like: 32 normalised luma bins + the clipped share (main thread).
     * Only computed while set.
     */
    @Volatile var onHistogram: ((FloatArray, Float) -> Unit)? = null
    private var frame = 0
    @Volatile private var bufferW = 4
    @Volatile private var bufferH = 3

    /** Rect of the drawn preview inside the view, in view pixels (left, top, width, height). */
    @Volatile var previewRect = IntArray(4)
        private set
    /** 1.5.11: called (GL thread) when [previewRect] changes, so overlays drawn over it follow (the Lab's live divider was left at the first frame's rect). */
    @Volatile var onPreviewRect: (() -> Unit)? = null
    /** Pixels at the bottom of the view covered by an open menu: the preview shrinks to fit above them (1.2.0). */
    @Volatile var bottomInset = 0

    private var program = 0
    private var meterProgram = 0
    private var meterFbo = 0
    private var meterTex = 0
    private val meterBuf: java.nio.ByteBuffer = ByteBuffer.allocateDirect(METER_W * METER_H * 4).order(ByteOrder.nativeOrder())
    private val meterLums = FloatArray(METER_W * METER_H)
    private val meterHi = FloatArray(METER_W * METER_H)
    private val histExecutor by lazy { java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "histogram").apply { isDaemon = true } } }
    private val histBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var histLut: Lut? = null
    /** Film auto-exposure gain from the meter pass (log-domain smoothed). Same rule as development. */
    @Volatile var autoGain = 1f
    /** 1.3.14: noise floor taken out before the film (calibrated linear, per channel), see AutoExposure.blackFloor. */
    private val floorS = FloatArray(3)
    @Volatile var lastEvUsed = Float.NaN
    /** 1.3.16: what the meter decided, for Settings › More › Camera info. */
    fun liveLine(): String = "scene EV %.1f → metered as %.1f → %.1f stops under grey · film gain %.2f · noise floor %.4f/%.4f/%.4f · ISO %d".format(
        java.util.Locale.US, sceneEv, lastEvUsed, AutoExposure.dimStops(lastEvUsed), lastMeterG, floorS[0], floorS[1], floorS[2], frameIso)

    // 1.3.3: per-frame camera metadata, matched to the drawn frame by sensor timestamp.
    private val fTs = LongArray(32)
    private val fExp = DoubleArray(32)
    private val fDec = arrayOfNulls<CamDecode>(32)
    private var fN = 0
    /** Camera thread: a preview frame's timestamp, exposure × ISO and the inverse of its reported tone curve (1.3.6). */
    fun noteFrame(ts: Long, expIso: Double, dec: CamDecode?) = synchronized(fTs) {
        val i = fN % fTs.size; fTs[i] = ts; fExp[i] = expIso; fDec[i] = dec; fN++
    }
    /** Exposure × ISO and log flag of the frame being drawn (the newest known when it isn't found). */
    private var curExp = 0.0
    private var curDec: CamDecode? = null
    private val curLog get() = curDec != null
    // 1.3.6: the decode of the current frame as a 256×1 texture (sRGB-encoded linear per channel), on unit 3.
    private var decTex = 0
    private var decUploaded: CamDecode? = null
    private fun bindDecode(prog: Int) {
        val d = curDec
        if (d != null && d !== decUploaded) {
            if (decTex == 0) {
                val t = IntArray(1); GLES30.glGenTextures(1, t, 0); decTex = t[0]
            }
            GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, decTex)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            val v = FloatArray(256 * 4) { i -> val k = i / 4; when (i % 4) { 3 -> 1f; else -> d.enc[i % 4][k] } }
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, 256, 1, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, floatBuf(*v))
            decUploaded = d
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (d != null) decTex else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uDec"), 3)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uDecOn"), if (d != null) 1 else 0)
    }
    private fun lookupFrame(ts: Long) = synchronized(fTs) {
        if (fN == 0) return@synchronized
        var best = (fN - 1) % fTs.size
        lastMatched = false
        for (k in 0 until minOf(fN, fTs.size)) if (fTs[k] == ts) { best = k; lastMatched = true; break }
        curExp = fExp[best]; curDec = if (matched) matchDec else if (diagNoCurve) null else fDec[best]
    }
    /**
     * 1.3.3: the film exposure as scene-referred gain (film gain × camera exposure). It glides every frame toward the
     * metered target, and the gain applied to a frame is this divided by that frame's own camera exposure: when the
     * phone's AE (or the highlight guard) changes ISO or shutter in a step, the picture no longer jumps and creeps back.
     */
    private var sceneGain = Double.NaN
    private var sceneTarget = Double.NaN
    /** 1.5.115: recent scene-referred readings (ln), for the median; and whether the gain is moving toward a new target. */
    private val tgtT = ArrayDeque<Long>()
    private val tgtV = ArrayDeque<Double>()
    private var gliding = false
    /** 1.5.0: highlight compression (stops, AutoExposure.compress): metered target and the value gliding toward it with the gain. */
    private var compTarget = 0f
    @Volatile var compNow = 0f
        private set
    private var lastGlideNs = 0L
    /** 1.5.3: the look's exposure match to No look (LookMatch), metered and gliding with the gain. */
    private var matchTarget = 1f
    @Volatile var matchNow = 1f
        private set

    // ---------- 1.3.4 diagnostics (Settings › More › Diagnostics) ----------
    /** Stage switches: calibration off, input dither off, film exposure fixed at 1, show the camera's own codes. */
    @Volatile var diagCalOff = false
    @Volatile var diagNoDither = false
    @Volatile var diagGainOne = false
    @Volatile var diagRaw = false
    /** Decode as plain sRGB instead of the camera's reported curve (to compare). */
    @Volatile var diagNoCurve = false
    /**
     * 1.5.115: frames come from the RAW viewfinder ([RawViewfinder]): sensor data, NegLog-coded, in sensor orientation.
     * The learned calibration (phone stream → RAW) has nothing to undo, and the picture is turned upright here.
     */
    @Volatile var rawInput = false
        set(v) { if (field != v) meterReset = true; field = v; rotateCw = v }
    /** 1.5.116: the input changed (phone stream ↔ RAW): the next meter starts afresh, as at launch. */
    @Volatile private var meterReset = false
    private fun effCal(): Calibration = if (diagCalOff || rawInput) Calibration.identity() else if (matched) matchCal else calibration

    // ---------- 1.5.206: the light viewfinder: the phone's stream corrected to look like the RAW ([ViewMatch]) ----------
    @Volatile private var pendingMatch: Triple<ViewMatch?, Float, Boolean>? = null
    private var matchFrom: ViewMatch? = null
    private var matchTo: ViewMatch? = null
    private var matchCur: ViewMatch? = null
    private var matchDec: CamDecode? = null
    private var matchCal = Calibration.identity()
    private var matchT = 1f
    private var matchShift = 0f
    private var lastMatchNs = 0L
    /** The phone's stream is being corrected: from here on it counts as the RAW viewfinder's picture. */
    private val matched get() = !rawInput && !phone && matchDec != null
    /** The picture is scene light as the RAW has it (the RAW viewfinder's, or the phone's corrected). */
    private val likeRaw get() = rawInput || matched
    /** Any thread: start from [v] at once (null = the phone's stream as it is, with the learned [calibration]). */
    fun startMatch(v: ViewMatch?) { pendingMatch = Triple(v, 0f, true); view.requestRender() }
    /** Any thread: glide to [v]; [shift] = how much brighter (ln) it makes the picture's middle, which the film exposure takes back. */
    fun glideMatch(v: ViewMatch, shift: Float) { pendingMatch = Triple(v, shift, false); view.requestRender() }

    /** Every frame, before it is metered or drawn. */
    private fun stepMatch() {
        val now = System.nanoTime()
        val dt = ((now - lastMatchNs) / 1e9f).coerceIn(0f, 0.1f); lastMatchNs = now
        pendingMatch?.let { (v, shift, atOnce) ->
            pendingMatch = null
            if (v == null) { if (matchDec != null) meterReset = true; matchTo = null; matchCur = null; matchDec = null; matchT = 1f; return }
            if (atOnce || matchCur == null) { setMatch(v); matchTo = v; matchT = 1f; meterReset = true }
            else {
                // What the last glide still owed goes into this one.
                matchShift = shift + matchShift * (1f - matchT)
                matchFrom = matchCur; matchTo = v; matchT = 0f
            }
        }
        val to = matchTo ?: return
        if (matchT >= 1f) return
        val step = minOf(dt / MATCH_GLIDE_S, 1f - matchT)
        matchT += step
        if (matchT > 0.999f) matchT = 1f
        setMatch(if (matchT >= 1f) to else matchFrom!!.mix(to, matchT))
        // The film exposure moves the other way in the same step: tones and colours change, the brightness doesn't jump.
        val d = (matchShift * step).toDouble(); val k = kotlin.math.exp(-d)
        if (!sceneGain.isNaN()) sceneGain *= k
        if (!sceneTarget.isNaN()) sceneTarget *= k
        for (i in tgtV.indices) tgtV[i] = tgtV[i] - d
    }
    private fun setMatch(v: ViewMatch) { matchCur = v; matchDec = v.decode(); matchCal = v.matrix() }

    /** Sensor timestamps of the frames to average onto the grid for [ViewMatcher]; the picture goes to [onGrid] (GL thread). */
    private val gridWanted = java.util.concurrent.ConcurrentLinkedDeque<Long>()
    @Volatile var onGrid: ((Long, FloatArray) -> Unit)? = null
    fun wantGrid(ts: Long) { gridWanted.addLast(ts); while (gridWanted.size > 4) gridWanted.pollFirst() }
    private var gridProgram = 0
    /** The phone's own codes, sRGB-decoded and averaged per cell, upright from the top. */
    private fun renderGrid(ts: Long) {
        val cb = onGrid ?: return
        if (gridProgram == 0) gridProgram = buildProgram(VS, GRID_FS)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, meterFbo)
        GLES30.glViewport(0, 0, METER_W, METER_H)
        GLES30.glUseProgram(gridProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(gridProgram, "uCam"), 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(gridProgram, "uTexMatrix"), 1, false, texMatrix, 0)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(gridProgram, "uCell"), 1f / METER_W, 1f / METER_H)
        bindQuad(gridProgram)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        meterBuf.position(0)
        GLES30.glReadPixels(0, 0, METER_W, METER_H, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, meterBuf)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        val dec = Developer.DEC
        cb(ts, FloatArray(METER_W * METER_H * 3) { o ->
            val i = o / 3
            dec[meterBuf.get(((METER_H - 1 - i / METER_W) * METER_W + i % METER_W) * 4 + o % 3).toInt() and 0xFF]
        })
    }

    /** A [grabCamera] picture as plain sRGB of the scene light shown, for the Lab (the camera's codes are in their own curve). */
    fun plain(bmp: android.graphics.Bitmap): android.graphics.Bitmap {
        val dec = curDec?.takeIf { likeRaw } ?: return bmp
        val m = effCal().matrix
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h) }
        fun code(v: Float) = Math.round(Lut.srgbEncode(v.coerceIn(0f, 1f)) * 255f)
        for (i in px.indices) {
            val r = dec.lin[0][(px[i] shr 16) and 0xFF]; val g = dec.lin[1][(px[i] shr 8) and 0xFF]; val b = dec.lin[2][px[i] and 0xFF]
            px[i] = (0xFF shl 24) or (code(m[0] * r + m[1] * g + m[2] * b) shl 16) or (code(m[3] * r + m[4] * g + m[5] * b) shl 8) or code(m[6] * r + m[7] * g + m[8] * b)
        }
        return android.graphics.Bitmap.createBitmap(px, w, h, android.graphics.Bitmap.Config.ARGB_8888)
    }
    private var lastMeterG = Float.NaN
    private var lastMatched = false
    private val logN = 600
    private val logRows = arrayOfNulls<String>(logN)
    private var logI = 0
    private val t0 = System.nanoTime()
    private fun logFrame(ts: Long) {
        logRows[logI % logN] = "%.1f,%d,%d,%.0f,%d,%.4f,%.4f,%.4f,%.4f,%.4f".format(java.util.Locale.US,
            (System.nanoTime() - t0) / 1e6, ts, if (lastMatched) 1 else 0, curExp, if (curLog) 1 else 0,
            autoGain, previewGain, sceneGain, sceneTarget, lastMeterG)
        logI++
    }
    /** The last [logN] drawn frames, oldest first. */
    fun frameLogCsv(): String = synchronized(logRows) {
        val sb = StringBuilder("ms,sensorTs,metadataMatched,expNsTimesIso,logCurve,autoGain,previewGain,sceneGain,sceneTarget,meterGain\n")
        val n = minOf(logI, logN)
        for (k in 0 until n) sb.append(logRows[(logI - n + k) % logN]).append('\n')
        sb.toString()
    }
    /** One line for the live panel. */
    fun diagLine(): String = "gain %.2f  target %.2f  meter %.2f  curve %s  matched %s".format(java.util.Locale.US,
        autoGain, if (sceneTarget.isNaN()) Double.NaN else sceneTarget / (if (curExp > 0) curExp else 1.0), lastMeterG,
        if (curLog) "reported" else "none", if (lastMatched) "yes" else "no")
    /** Set on any thread: the next drawn frame is read back twice, as the camera delivered it and as shown. */
    /** 1.3.5: metered film gain and the exposure × ISO of the frame it was metered on (GL thread). */
    @Volatile var onFilmGain: ((Float, Double) -> Unit)? = null
    @Volatile var dumpRequest: ((android.graphics.Bitmap, android.graphics.Bitmap) -> Unit)? = null
    /** 1.5.7: one camera-only frame (as on screen, no look) for the Lab's Camera source; called on the GL thread. */
    /** 1.5.7: metering mode ("average" / "centre" / "spot") and spot position (0..1 of the preview, v from the top). */
    @Volatile var meterMode = "average"
    @Volatile var spotU = 0.5f
    @Volatile var spotV = 0.5f
    /** Centre/spot's last shift from the whole-frame meter (×), carried to the photo (Shot.meterBias). */
    @Volatile var meterBias = 1f
        private set
    /** 1.5.48: graduated ND drawn into the preview (null = none); [dispAspect] = shown frame's width / height. */
    @Volatile var gnd: Gnd? = null
    /** 1.5.72: bloom / mist filters drawn into the preview (1.5.74: both may be on). */
    @Volatile var diffuse: List<Diffuse> = emptyList()
    @Volatile private var dispAspect = 0.75f
    /** 1.5.48: Live ND preview: frames averaged (1 = off). */
    @Volatile var motionAvg = 1
    /** 1.5.8: a second look (the Lab's side A) drawn left of [splitAt] (0..1 of the preview's width); null = none. */
    @Volatile var splitLook: Look? = null
    @Volatile var splitAt = 0.4f
    @Volatile private var pendingSplitLut: Lut? = null
    private var splitLut: Lut? = null
    private var splitTex = 0
    private var split2Tex = 0
    private var splitSize = 33
    private var splitFilm = false
    private var splitTwo = false
    @Volatile private var splitMatch = 1f
    private var lookOverride: Look? = null
    private var matchOverride: Float? = null
    fun setSplitLut(l: Lut) { synchronized(this) { pendingSplitLut = l }; view.requestRender() }
    @Volatile var grabCamera: ((android.graphics.Bitmap) -> Unit)? = null
    private fun readRect(r: IntArray): android.graphics.Bitmap {
        val (x, yTop, w, h) = r
        val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(x, viewH - yTop - h, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        val px = IntArray(w * h)
        for (yy in 0 until h) for (xx in 0 until w) {
            val i = ((h - 1 - yy) * w + xx) * 4
            px[yy * w + xx] = (0xFF shl 24) or ((buf.get(i).toInt() and 0xFF) shl 16) or ((buf.get(i + 1).toInt() and 0xFF) shl 8) or (buf.get(i + 2).toInt() and 0xFF)
        }
        return android.graphics.Bitmap.createBitmap(px, w, h, android.graphics.Bitmap.Config.ARGB_8888)
    }
    private var oesTex = 0
    private var lutTex = 0
    /** 1.3.11: second stage of a two-stage film LUT (print/scan), texture unit 4. */
    private var lut2Tex = 0
    private var lutTwo = false
    @Volatile private var curLut: Lut? = null
    private var lutSize = 33
    /** 1.3.9: the bound LUT is a film stock (phone highlights are then extended, see Developer.highlights). */
    private var lutFilm = false
    private var surfaceTexture: SurfaceTexture? = null
    private var viewW = 1
    private var viewH = 1
    private val texMatrix = FloatArray(16)
    private var pendingLut: Lut? = null

    private val quad: FloatBuffer = floatBuf(
        // x, y, u, v
        -1f, -1f, 0f, 0f,
        1f, -1f, 1f, 0f,
        -1f, 1f, 0f, 1f,
        1f, 1f, 1f, 1f,
    )

    /** The portrait image turned 90° counter-clockwise: what the encoder gets (the MP4 orientation hint turns it back). */
    private val rotQuad: FloatBuffer = floatBuf(
        1f, -1f, 0f, 0f,
        1f, 1f, 1f, 0f,
        -1f, -1f, 0f, 1f,
        -1f, 1f, 1f, 1f,
    )

    /**
     * 1.5.41: share of the upright image's width cut from each side before it goes to the encoder (0 = none). Set with
     * "HEVC + RAW", where the preview is 4:3 and the film copy matches the RAW negative's 16:9 band (0.125 each side).
     */
    @Volatile var recordCrop = 0f
    private var cropQuadFor = -1f
    private var cropQuadBuf: FloatBuffer? = null
    private fun cropQuad(c: Float): FloatBuffer {
        cropQuadBuf?.let { if (cropQuadFor == c) return it }
        val a = c; val b = 1f - c
        return floatBuf(
            1f, -1f, a, 0f,
            1f, 1f, b, 0f,
            -1f, -1f, a, 1f,
            -1f, 1f, b, 1f,
        ).also { cropQuadBuf = it; cropQuadFor = c }
    }

    fun setBufferSize(w: Int, h: Int) {
        bufferW = w; bufferH = h
        haloDirty = true
        diffDirty = true
        dirDirty = true
        tnrFresh = true
    }

    // ---------- 1.3.13: temporal noise reduction for the preview at high ISO ----------
    /** ISO of the newest preview frame (camera thread). */
    @Volatile var frameIso = 100
    private var tnrProgram = 0
    private val tnrTex = IntArray(2)
    private val tnrFbo = IntArray(2)
    private var tnrW = 0
    private var tnrH = 0
    private var tnrCur = 0
    private var tnrFresh = true
    private var tnrFrame = Long.MIN_VALUE
    private var drawTs = 0L
    private var tnrHalf = true
    private var tnrTen = false
    private var tenBroken = false
    /** Camera frames drawn so far (battery test). */
    @Volatile var framesDrawn = 0
        private set
    private var tnrBroken = false
    private var nrProgram = 0
    private var nr2Program = 0
    /** 1.4.3: our preview noise reduction is wanted (photo and video preview; the camera's NR is then off). */
    @Volatile var ownNr = true
    /** It ran on the last frame (false if its render target failed: the camera keeps its own NR). */
    @Volatile var nrWorking = false
        private set
    /** The live picture without its noise cleaning: the battery test (1.5.199) and Settings › App › Battery saving (1.5.203). */
    @Volatile var noNr = false

    /** Range sigma (camera codes) for [nrFs]: grows with the square root of ISO; 0 = off. */
    private fun nrSigma(): Float = if (!ownNr || noNr) 0f else nrSigmaFor(frameIso) * (if (rawInput) maxOf(nrBoost, RAW_NR_BOOST) else nrBoost)
    /**
     * 1.5.116 (Tom's 1.5.115 viewfinder next to Unspektrawesome's: ours ~1.5× noisier on the flat ceiling and wall):
     * the RAW viewfinder's log negative carries the same doubled noise as RAW video (see [nrBoost]).
     */
    private val RAW_NR_BOOST = 2.2f
    /**
     * 1.5.99 (Tom: developed RAW video very noisy in low light): the RAW negative's log codes carry about twice the
     * noise of the camera's own stream at the same ISO (measured on SFN_20261217_112249: 7–15 codes frame to frame in
     * the shadows), so Develop sets this to 2.2.
     */
    @Volatile var nrBoost = 1f
    /**
     * 1.5.100 (Tom: average the noise over several frames when developing): share of the previous developed frame kept
     * where nothing moved (0 = off; Develop sets [DEV_TNR_K]). Motion is judged against the negative's own noise
     * (local means of current vs. previous frame), so moving edges take the new frame at once instead of ghosting.
     */
    @Volatile var devTnr = 0f
    /** 1.5.212: set up to develop RAW video negatives ([NegativeDeveloper]) instead of showing a camera. */
    fun forNegatives(noGrain: Boolean) {
        calibration = Calibration.identity(); autoWbOn = false; ownWb = true; rotateCw = true; ownNr = true
        nrBoost = 2.2f; devTnr = DEV_TNR_K; meterMode = "average"; clipGrain = true; this.noGrain = noGrain
    }
    /** 1.5.100: start the running blend afresh (a new clip in Develop). */
    fun resetTemporal() { tnrFresh = true }
    private var devNrProgram = 0
    /** Between the two passes of Develop's noise cleaning. */
    private var devMidTex = 0
    private var devMidFbo = 0
    private var devMidSize = 0 to 0
    private fun devMid(w: Int, h: Int) {
        if (devMidTex != 0 && devMidSize == w to h) return
        if (devMidTex != 0) { GLES30.glDeleteTextures(1, intArrayOf(devMidTex), 0); GLES30.glDeleteFramebuffers(1, intArrayOf(devMidFbo), 0) }
        val t = IntArray(1); GLES30.glGenTextures(1, t, 0); devMidTex = t[0]; GLES30.glGenFramebuffers(1, t, 0); devMidFbo = t[0]
        GLES30.glActiveTexture(GLES30.GL_TEXTURE13)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, devMidTex)
        if (tnrHalf) GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
        else GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        for ((k, v) in listOf(GLES30.GL_TEXTURE_MIN_FILTER to GLES30.GL_LINEAR, GLES30.GL_TEXTURE_MAG_FILTER to GLES30.GL_LINEAR, GLES30.GL_TEXTURE_WRAP_S to GLES30.GL_CLAMP_TO_EDGE, GLES30.GL_TEXTURE_WRAP_T to GLES30.GL_CLAMP_TO_EDGE))
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, k, v)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, devMidFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, devMidTex, 0)
        devMidSize = w to h
    }
    /** Share of the previous frame kept where nothing moved: 0 up to ISO [TNR_ISO_LO], [TNR_MAX] from [TNR_ISO_HI]. */
    private fun tnrAmount(): Float {
        val iso = frameIso
        if (iso <= TNR_ISO_LO) return 0f
        val t = (ln(iso.toFloat() / TNR_ISO_LO) / ln(TNR_ISO_HI.toFloat() / TNR_ISO_LO)).coerceIn(0f, 1f)
        return TNR_MAX * t
    }

    /**
     * Blends the camera frame with the previous blended frame, in the camera's own codes and the view's orientation,
     * wherever the local mean hasn't changed by more than noise (so moving things follow the new frame at once).
     * Returns false (main pass reads the camera directly) when it isn't needed.
     */
    private fun renderTnr(srcW: Int, srcH: Int): Boolean {
        // 1.5.48: Live ND preview: a running average of the last ~[motionAvg] frames, everywhere (moving things blur
        // the way the merged frames will).
        val nd = motionAvg > 1
        val k = if (nd) 1f - 1f / motionAvg else tnrAmount()
        val sig = nrSigma()
        val dev = !nd && devTnr > 0f && sig > 0f
        val spatial = !nd && !dev && !TNR_ENABLED && sig > 0f
        if (!dev && (!spatial && (k <= 0f || !(TNR_ENABLED || nd))) || bypass || tnrBroken) { tnrFresh = true; nrWorking = false; return false }
        if (tnrFrame == drawTs) return true          // already done for this camera frame (diagnostics draw twice)
        // 1.5.198 (Tom: the battery): this pass reads 25 pixels for each one it makes. For the live picture it makes as many
        // as the screen shows, not the sensor's twice as many; the same noise is left (simulated: 0.0022 either way).
        val (imgW, imgH) = if (spatial && rec == null) nrSize(srcW, srcH, viewW, viewH) else srcW to srcH
        // 1.5.201: 10 bits a channel are plenty for the cleaned 8-bit picture and half the memory traffic of half floats.
        val ten = spatial && rec == null && !tenBroken
        if (tnrW != imgW || tnrH != imgH || tnrTex[0] == 0 || tnrTen != ten) {
            tnrTen = ten
            if (tnrTex[0] != 0) { GLES30.glDeleteTextures(2, tnrTex, 0); GLES30.glDeleteFramebuffers(2, tnrFbo, 0) }
            tnrW = imgW; tnrH = imgH
            GLES30.glGenTextures(2, tnrTex, 0); GLES30.glGenFramebuffers(2, tnrFbo, 0)
            for (i in 0..1) {
                GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tnrTex[i])
                if (ten) GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGB10_A2, imgW, imgH, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_INT_2_10_10_10_REV, null)
                else if (tnrHalf) GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, imgW, imgH, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
                else GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, imgW, imgH, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, tnrFbo[i])
                GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tnrTex[i], 0)
                if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                    GLES30.glDeleteTextures(2, tnrTex, 0); GLES30.glDeleteFramebuffers(2, tnrFbo, 0)
                    tnrTex[0] = 0; tnrTex[1] = 0; tnrW = 0
                    // Half-float targets aren't renderable everywhere: fall back to 8 bits, then give up.
                    if (ten) tenBroken = true
                    else if (tnrHalf) { tnrHalf = false; Log.w(TAG, "TNR: RGBA16F not renderable, using RGBA8") } else tnrBroken = true
                    tnrFresh = true
                    return false
                }
            }
            tnrFresh = true
        }
        val prev = tnrCur; val next = 1 - tnrCur
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, tnrFbo[next])
        GLES30.glViewport(0, 0, imgW, imgH)
        if (dev) {
            // 1.5.212: 5 samples across, then 5 down on that result, as the live picture since 1.5.202, instead of 25 at once.
            if (devNrProgram == 0) devNrProgram = buildProgram(VS, DEV_NR_FS)
            devMid(imgW, imgH)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, devMidFbo)
            GLES30.glUseProgram(nrProgram)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(nrProgram, "uCam"), 0)
            GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(nrProgram, "uTexMatrix"), 1, false, texMatrix, 0)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(nrProgram, "uTexel"), 1f / imgW, 1f / imgH)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(nrProgram, "uSig"), sig)
            bindQuad(nrProgram)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            val pr = devNrProgram
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, tnrFbo[next])
            GLES30.glUseProgram(pr)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE13)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, devMidTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pr, "uPass"), 13)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pr, "uCam"), 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tnrTex[prev])
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pr, "uPrev"), 5)
            GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(pr, "uTexMatrix"), 1, false, texMatrix, 0)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(pr, "uTexel"), 1f / imgW, 1f / imgH)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pr, "uSig"), sig)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pr, "uAmtY"), NR_LUMA)
            // Frame-to-frame noise of the negative per channel, from the same sigma (measured 1.5.99: G ≈ 0.6 σ, R/B ≈ 1.15 σ).
            GLES30.glUniform3f(GLES30.glGetUniformLocation(pr, "uNoise"), 1.15f * sig, 0.6f * sig, 1.15f * sig)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pr, "uK"), if (tnrFresh) 0f else devTnr)
            bindQuad(pr)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            tnrCur = next; tnrFresh = false; tnrFrame = drawTs; nrWorking = true
            return true
        }
        if (spatial) {
            // 1.4.3: our own spatial noise reduction (the phone's is off on the preview stream).
            for (pass in 0..1) {
                val pr = if (pass == 0) nrProgram else nr2Program
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, tnrFbo[if (pass == 0) prev else next])
                GLES30.glUseProgram(pr)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (pass == 0) 0 else tnrTex[prev])
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pr, "uPass"), 5)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(pr, "uCam"), 0)
                GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(pr, "uTexMatrix"), 1, false, texMatrix, 0)
                GLES30.glUniform2f(GLES30.glGetUniformLocation(pr, "uTexel"), 1f / srcW, 1f / srcH)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(pr, "uSig"), sig)
                GLES30.glUniform1f(GLES30.glGetUniformLocation(pr, "uAmtY"), NR_LUMA)
                bindQuad(pr)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            }
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            tnrCur = next; tnrFresh = false; tnrFrame = drawTs; nrWorking = true
            return true
        }
        GLES30.glUseProgram(tnrProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(tnrProgram, "uCam"), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tnrTex[prev])
        GLES30.glUniform1i(GLES30.glGetUniformLocation(tnrProgram, "uPrev"), 5)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(tnrProgram, "uTexMatrix"), 1, false, texMatrix, 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(tnrProgram, "uK"), if (tnrFresh) 0f else k)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(tnrProgram, "uMotion"), if (nd) 1 else 0)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(tnrProgram, "uTexel"), 1f / imgW, 1f / imgH)
        bindQuad(tnrProgram)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        tnrCur = next; tnrFresh = false; tnrFrame = drawTs
        return true
    }

    // ---------- halation: low-res highlight map + 3× box blur, exactly like Developer.blurHalo ----------
    @Volatile private var haloDirty = true
    private var haloProgram = 0
    private var boxProgram = 0
    private val haloTex = IntArray(2)
    private val haloFbo = IntArray(2)
    private var haloW = 0
    private var haloH = 0

    private fun ensureHaloTargets() {
        if (!haloDirty && haloW > 0) return
        haloDirty = false
        if (haloTex[0] != 0) { GLES30.glDeleteTextures(2, haloTex, 0); GLES30.glDeleteFramebuffers(2, haloFbo, 0) }
        haloW = (bufferW + HALO_FACTOR - 1) / HALO_FACTOR
        haloH = (bufferH + HALO_FACTOR - 1) / HALO_FACTOR
        GLES30.glGenTextures(2, haloTex, 0)
        GLES30.glGenFramebuffers(2, haloFbo, 0)
        for (i in 0..1) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, haloTex[i])
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, haloW, haloH, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, haloFbo[i])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, haloTex[i], 0)
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun bindQuad(prog: Int) {
        val aPos = GLES30.glGetAttribLocation(prog, "aPos")
        val aTex = GLES30.glGetAttribLocation(prog, "aTex")
        quad.position(0)
        GLES30.glVertexAttribPointer(aPos, 2, GLES30.GL_FLOAT, false, 16, quad)
        GLES30.glEnableVertexAttribArray(aPos)
        quad.position(2)
        GLES30.glVertexAttribPointer(aTex, 2, GLES30.GL_FLOAT, false, 16, quad)
        GLES30.glEnableVertexAttribArray(aTex)
    }

    /** Builds the blurred halation map (scaled ×¼ into RGBA8) in haloTex[0]. */
    private fun renderHalo(wbGain: FloatArray, lk: Look) {
        ensureHaloTargets()
        // 1. thresholded highlight luminance at 1/8 resolution (4 taps per cell, like the CPU's block mean)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, haloFbo[0])
        GLES30.glViewport(0, 0, haloW, haloH)
        GLES30.glUseProgram(haloProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(haloProgram, "uCam"), 0)
        bindDecode(haloProgram)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(haloProgram, "uTexMatrix"), 1, false, texMatrix, 0)
        val cal = effCal()
        GLES30.glUniform1fv(GLES30.glGetUniformLocation(haloProgram, "uCalCurve"), Calibration.NODES, cal.curve, 0)
        GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(haloProgram, "uCal"), 1, true, cal.matrix, 0)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(haloProgram, "uWb"), wbGain[0], wbGain[1], wbGain[2])
        GLES30.glUniform2f(GLES30.glGetUniformLocation(haloProgram, "uCell"), 0.25f / haloW, 0.25f / haloH)
        val hs = lk.halSrc
        GLES30.glUniform3f(GLES30.glGetUniformLocation(haloProgram, "uHalSrc"), hs[0], hs[1], hs[2])
        bindQuad(haloProgram)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        // 2. three horizontal + vertical box passes, radius as Developer.blurHalo
        val r = Developer.haloRadii(minOf(bufferW, bufferH), HALO_FACTOR, lk.halSpread).map { minOf(it, 16) }
        GLES30.glUseProgram(boxProgram)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(boxProgram, "uSrc"), 0)
        GLES30.glUniform3i(GLES30.glGetUniformLocation(boxProgram, "uR3"), r[0], r[1], r[2])
        bindQuad(boxProgram)
        repeat(3) {
            for (dir in 0..1) {
                val src = if (dir == 0) 0 else 1
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, haloFbo[1 - src])
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, haloTex[src])
                GLES30.glUniform2f(GLES30.glGetUniformLocation(boxProgram, "uStep"),
                    if (dir == 0) 1f / haloW else 0f, if (dir == 1) 1f / haloH else 0f)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            }
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    // ---------- 1.5.116: film edge effects (EdgeEffects): density grid of the frame + its blurred tail ----------
    @Volatile private var dirDirty = true
    private val dirTex = IntArray(3)
    private val dirFbo = IntArray(3)
    private var dirW = 0
    private var dirH = 0

    private fun tailW() = (dirW + 1) / 2
    private fun tailH() = (dirH + 1) / 2
    private fun ensureDirTargets() {
        if (!dirDirty && dirW > 0) return
        dirDirty = false
        if (dirTex[0] != 0) { GLES30.glDeleteTextures(3, dirTex, 0); GLES30.glDeleteFramebuffers(3, dirFbo, 0) }
        val cell = EdgeEffects.cell(minOf(bufferW, bufferH))
        // 1.5.201: the tail (a wide blur with a 6 % share) is made on half the grid, a quarter of the work.
        dirW = (bufferW + cell - 1) / cell
        dirH = (bufferH + cell - 1) / cell
        GLES30.glGenTextures(3, dirTex, 0)
        GLES30.glGenFramebuffers(3, dirFbo, 0)
        for (i in 0..2) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, dirTex[i])
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, if (i == 0) dirW else tailW(), if (i == 0) dirH else tailH(), 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dirFbo[i])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, dirTex[i], 0)
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    /**
     * With every film uniform already set on [program]: draws the frame's density grid (uDirPass) into dirTex[0],
     * blurs the tail into dirTex[2] (3 box passes, as EdgeEffects.build), then binds both for the real draw.
     */
    private fun renderEdge(ep: FloatArray, bindTarget: () -> Unit) {
        ensureDirTargets()
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dirFbo[0])
        GLES30.glViewport(0, 0, dirW, dirH)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uDirOn"), 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uDirPass"), 1)
        bindQuad(program)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        val short = minOf(bufferW, bufferH)
        val r = minOf(EdgeEffects.tailRadius(short, 2 * EdgeEffects.cell(short)), 16)
        GLES30.glViewport(0, 0, tailW(), tailH())
        GLES30.glUseProgram(boxProgram)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(boxProgram, "uSrc"), 0)
        GLES30.glUniform3i(GLES30.glGetUniformLocation(boxProgram, "uR3"), r, r, r)
        bindQuad(boxProgram)
        for (pass in 0 until 6) {
            val dir = pass % 2
            val src = if (pass == 0) 0 else if (dir == 0) 2 else 1
            val dst = if (dir == 0) 1 else 2
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, dirFbo[dst])
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, dirTex[src])
            GLES30.glUniform2f(GLES30.glGetUniformLocation(boxProgram, "uStep"),
                if (dir == 0) 1f / tailW() else 0f, if (dir == 1) 1f / tailH() else 0f)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glUseProgram(program)
        bindTarget()
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uDirPass"), 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uDirOn"), 1)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE10)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, dirTex[0])
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uDirN"), 10)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE11)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, dirTex[2])
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uDirT"), 11)
        GLES30.glUniform4f(GLES30.glGetUniformLocation(program, "uDirP"), ep[0] * ep[1], ep[2], EdgeEffects.TAIL_W, EdgeEffects.G_MONO)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uDirR"), ep[3], ep[4], ep[5])
    }

    // ---------- 1.5.72: diffusion filters (bloom / mist): two blurred RGB maps (~256 cells short side), as Diffuse.map ----------
    @Volatile private var diffDirty = true
    private var diffSrcProgram = 0
    private var diffBoxProgram = 0
    /** Per filter (up to 2): near map 0 (result) and 1 (scratch), far map 2 and 3; the second filter's at 4…7. */
    private val diffTex = IntArray(8)
    private val diffFbo = IntArray(8)
    private var diffW = 0
    private var diffH = 0
    /** The maps are half-float when the GPU can draw into that (Adreno can); else 8 bits holding sqrt(v / ENC). */
    private var diffEnc = false

    private fun ensureDiffTargets() {
        if (!diffDirty && diffW > 0) return
        diffDirty = false
        if (diffTex[0] != 0) { GLES30.glDeleteTextures(8, diffTex, 0); GLES30.glDeleteFramebuffers(8, diffFbo, 0) }
        val f = Diffuse.factorFor(minOf(bufferW, bufferH))
        diffW = (bufferW + f - 1) / f
        diffH = (bufferH + f - 1) / f
        GLES30.glGenTextures(8, diffTex, 0)
        GLES30.glGenFramebuffers(8, diffFbo, 0)
        // 1.5.72: half floats keep the veil's dark end smooth (8 bits stepped it); 8-bit sqrt only as a fallback.
        diffEnc = false
        for (attempt in 0..1) {
            allocDiff(half = attempt == 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, diffFbo[0])
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE) break
            Log.w(TAG, "half-float diffusion maps not drawable: 8-bit")
            diffEnc = true
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun allocDiff(half: Boolean) {
        for (i in 0..7) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, diffTex[i])
            if (half) GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, diffW, diffH, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
            else GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, diffW, diffH, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, diffFbo[i])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, diffTex[i], 0)
        }
    }

    /** Builds the near ([Diffuse.sigmaA]) and far ([Diffuse.sigmaB]) maps in diffTex[first] and diffTex[first + 2]. */
    private fun renderDiffusion(d: Diffuse, wbGain: FloatArray, first: Int) {
        ensureDiffTargets()
        val short = minOf(bufferW, bufferH)
        val cal = effCal()
        for (slot in 0..1) {
            val base = first + slot * 2
            // 1. weighted scene light per map cell (4 taps per cell)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, diffFbo[base])
            GLES30.glViewport(0, 0, diffW, diffH)
            GLES30.glUseProgram(diffSrcProgram)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(diffSrcProgram, "uCam"), 0)
            bindDecode(diffSrcProgram)
            GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(diffSrcProgram, "uTexMatrix"), 1, false, texMatrix, 0)
            GLES30.glUniform1fv(GLES30.glGetUniformLocation(diffSrcProgram, "uCalCurve"), Calibration.NODES, cal.curve, 0)
            GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(diffSrcProgram, "uCal"), 1, true, cal.matrix, 0)
            GLES30.glUniform3f(GLES30.glGetUniformLocation(diffSrcProgram, "uWb"), wbGain[0], wbGain[1], wbGain[2])
            GLES30.glUniform3f(GLES30.glGetUniformLocation(diffSrcProgram, "uFloor"), floorS[0], floorS[1], floorS[2])
            GLES30.glUniform1i(GLES30.glGetUniformLocation(diffSrcProgram, "uHl"), if (lutFilm) 1 else 0)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(diffSrcProgram, "uPhone"), if (phone && !rawInput) previewGain else 0f)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(diffSrcProgram, "uMist"), if (d.mist) 1 else 0)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(diffSrcProgram, "uEnc"), if (diffEnc) 1 else 0)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(diffSrcProgram, "uCell"), 0.25f / diffW, 0.25f / diffH)
            bindQuad(diffSrcProgram)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            // 2. three horizontal + vertical box passes (Diffuse.blur3)
            val r = d.radius(if (slot == 0) d.sigmaA else d.sigmaB, short).coerceAtMost(DIFF_MAX_R)
            GLES30.glUseProgram(diffBoxProgram)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(diffBoxProgram, "uSrc"), 0)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(diffBoxProgram, "uR"), r)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(diffBoxProgram, "uEnc"), if (diffEnc) 1 else 0)
            bindQuad(diffBoxProgram)
            repeat(3) {
                for (dir in 0..1) {
                    val src = base + dir
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, diffFbo[if (dir == 0) base + 1 else base])
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, diffTex[src])
                    GLES30.glUniform2f(GLES30.glGetUniformLocation(diffBoxProgram, "uStep"),
                        if (dir == 0) 1f / diffW else 0f, if (dir == 1) 1f / diffH else 0f)
                    GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                }
            }
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    fun setLut(lut: Lut) {
        histLut = lut
        synchronized(this) { pendingLut = lut }
        view.requestRender()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        program = buildProgram(VS, FS)
        gridProgram = 0
        // 1.5.153 (Tom: black viewfinder when the app opens with Standard camera): a sampler nobody has set reads unit 0,
        // the camera's own. Two kinds of sampler on one unit make GL refuse the whole draw, so nothing was shown until a
        // film look with edge effects had set the last two. Every sampler gets its own unit from the start.
        GLES30.glUseProgram(program)
        for ((name, unit) in SAMPLER_UNITS) GLES30.glUniform1i(GLES30.glGetUniformLocation(program, name), unit)
        NoiseTex.create(NOISE_UNIT)
        meterProgram = buildProgram(VS, METER_FS)
        haloProgram = buildProgram(VS, HALO_FS)
        diffSrcProgram = buildProgram(VS, DIFF_FS)
        diffBoxProgram = buildProgram(VS, DBOX_FS)
        diffDirty = true
        tnrProgram = buildProgram(VS, TNR_FS)
        nrProgram = buildProgram(VS, nrFs(true)); nr2Program = buildProgram(VS, nrFs(false))
        tnrTex[0] = 0; tnrTex[1] = 0; tnrW = 0; tnrH = 0
        devNrProgram = 0; devMidTex = 0; devMidFbo = 0
        boxProgram = buildProgram(VS, BOX_FS)
        blitProgram = buildProgram(VS, BLIT_FS)
        videoTex = 0; videoFbo = 0; videoW = 0; videoH = 0
        haloDirty = true
        dirTex[0] = 0; dirDirty = true
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0); meterTex = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, meterTex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, METER_W, METER_H, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glGenFramebuffers(1, ids, 0); meterFbo = ids[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, meterFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, meterTex, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        val t = IntArray(3)
        GLES30.glGenTextures(3, t, 0)
        oesTex = t[0]; lutTex = t[1]; lut2Tex = t[2]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        attachTexture()
    }

    /** Frames handed over by the camera and not taken yet. */
    private val waitingFrames = java.util.concurrent.atomic.AtomicInteger()
    /** 1.5.152: when the newest camera frame was drawn (uptime ms), for [ViewfinderWatch]. */
    @Volatile var lastFrameAt = 0L
        private set

    private fun attachTexture() {
        val st = SurfaceTexture(oesTex)
        waitingFrames.set(0)
        st.setOnFrameAvailableListener { waitingFrames.incrementAndGet(); view.requestRender() }
        surfaceTexture = st
        view.post { onSurfaceTexture(st) }
    }

    /** 1.5.152: a new, empty texture for the camera (GL thread); [onSurfaceTexture] opens the camera on it. */
    fun renewTexture() {
        val old = surfaceTexture ?: return
        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        val oldTex = oesTex
        oesTex = t[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        for (p in intArrayOf(GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_TEXTURE_MAG_FILTER))
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, p, GLES30.GL_LINEAR)
        for (p in intArrayOf(GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_TEXTURE_WRAP_T))
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, p, GLES30.GL_CLAMP_TO_EDGE)
        old.setOnFrameAvailableListener(null)
        old.release()
        GLES30.glDeleteTextures(1, intArrayOf(oldTex), 0)
        attachTexture()
    }

    /**
     * Takes the camera's newest frame. 1.5.152: every frame waiting, not one per draw. The phone's stream (unlike the RAW
     * viewfinder, which drops frames nobody takes) keeps the frames it made while the app was leaving; they stayed in the
     * queue, and with a full queue a newly opened camera gets no room for its first frame. While recording, and when a
     * negative is developed, every frame counts: one per draw, as before.
     */
    private fun takeFrame(st: SurfaceTexture): Boolean {
        val before = st.timestamp
        val every = rec != null || onDrawn != null
        val n = if (every) 1 else waitingFrames.getAndSet(0).coerceIn(1, MAX_QUEUE)
        var ok = false
        for (i in 0 until n) try { st.updateTexImage(); ok = true } catch (e: Exception) { Log.w(TAG, "updateTexImage failed", e) }
        val new = ok && st.timestamp != before
        // 1.5.210: two frames that come during one slow draw ask for only one more: the second stayed in the queue for the rest
        // of the clip, and with a few of them the camera had no room left and dropped new ones. Draw until the queue is empty.
        if (every) { if (rec != null && new && waitingFrames.updateAndGet { (it - 1).coerceIn(0, MAX_QUEUE) } > 0) view.requestRender() else waitingFrames.set(0) }
        if (new) { lastFrameAt = android.os.SystemClock.uptimeMillis(); framesDrawn++ }
        return ok
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewW = width; viewH = height
    }

    /** 1.5.27: developing a RAW video negative: frames come in sensor orientation, turned upright here like the camera's. */
    @Volatile var rotateCw = false
    private val rotTmp = FloatArray(16)
    /** 1.5.27: called (GL thread) after every draw with the timestamp of the frame drawn (the negative's development paces on it). */
    @Volatile var onDrawn: ((Long) -> Unit)? = null
    private var glChecks = 0
    /** The first GL error seen, or null. */
    @Volatile var glError: String? = null
        private set

    override fun onDrawFrame(gl: GL10?) {
        try { drawFrame() } finally { onDrawn?.invoke(drawTs) }
        // 1.5.153: a refused draw leaves no other trace than a black picture: Camera info shows it.
        if (glChecks++ % 30 == 0) GLES30.glGetError().let { e ->
            if (e != GLES30.GL_NO_ERROR && glError == null) { glError = "0x" + Integer.toHexString(e); Log.e(TAG, "GL error $glError") }
        }
    }

    private fun drawFrame() {
        synchronized(this) {
            pendingLut?.let { uploadLut(it); pendingLut = null }
            pendingSplitLut?.let { l ->
                if (splitTex == 0) { val t = IntArray(2); GLES30.glGenTextures(2, t, 0); splitTex = t[0]; split2Tex = t[1] }
                upload3d(splitTex, l); upload3d(split2Tex, l.print ?: Lut(1, floatArrayOf(0f, 0f, 0f)))
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                splitSize = l.size; splitFilm = l.film; splitTwo = l.print != null; splitLut = l
                pendingSplitLut = null
            }
        }
        val st = surfaceTexture ?: return
        if (!takeFrame(st)) return
        st.getTransformMatrix(texMatrix)
        if (rotateCw) { android.opengl.Matrix.multiplyMM(rotTmp, 0, texMatrix, 0, ROT_CW, 0); System.arraycopy(rotTmp, 0, texMatrix, 0, 16) }
        drawTs = st.timestamp
        if (gridWanted.remove(drawTs)) renderGrid(drawTs)
        stepMatch()
        lookupFrame(st.timestamp)
        if (frame % METER_EVERY == 0 && !bypass) meter()
        glide()
        synchronized(logRows) { logFrame(st.timestamp) }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, viewW, viewH)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        // The transform matrix already rotates to the device's natural (portrait) orientation;
        // if it swaps axes, the displayed aspect is the buffer's transposed.
        val swapped = abs(texMatrix[0]) < 0.5f
        val imgW = if (swapped) bufferH else bufferW
        val imgH = if (swapped) bufferW else bufferH
        dispAspect = imgW.toFloat() / imgH
        // An open menu covers the bottom of the view: fit the whole frame into the space above it.
        val availH = (viewH - bottomInset).coerceIn(viewH / 4, viewH)
        val scale = minOf(viewW.toFloat() / imgW, availH.toFloat() / imgH)
        val texelX = 1f / imgW
        val texelY = 1f / imgH
        val dw = (imgW * scale).toInt()
        val dh = (imgH * scale).toInt()
        val left = (viewW - dw) / 2
        val topFromTop = ((availH - dh) / 2).coerceAtLeast(0)
        val pr = previewRect
        if (pr[0] != left || pr[1] != topFromTop || pr[2] != dw || pr[3] != dh) {
            previewRect = intArrayOf(left, topFromTop, dw, dh)
            onPreviewRect?.invoke()
        }

        val r = rec
        if (r == null) {
            val dump = dumpRequest
            if (dump != null) {
                dumpRequest = null
                val wasRaw = diagRaw
                diagRaw = true
                drawLook(texelX, texelY, aids = false) {
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                    GLES30.glViewport(left, viewH - topFromTop - dh, dw, dh)
                }
                val rawBmp = readRect(previewRect)
                diagRaw = wasRaw
                drawLook(texelX, texelY, aids = false) {
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                    GLES30.glViewport(left, viewH - topFromTop - dh, dw, dh)
                }
                val shownBmp = readRect(previewRect)
                dump(rawBmp, shownBmp)
            }
            val grab = grabCamera
            if (grab != null) {
                grabCamera = null
                val wasRaw = diagRaw
                diagRaw = true
                drawLook(texelX, texelY, aids = false) {
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                    GLES30.glViewport(left, viewH - topFromTop - dh, dw, dh)
                }
                val camBmp = try { readRect(previewRect) } catch (e: Exception) { null }
                diagRaw = wasRaw
                if (camBmp != null) grab(camBmp)
            }
            // 1.5.8 (Lab, live): side A on the left of [splitAt], drawn with its own LUT and look; B on the right.
            val sl = splitLook
            if (sl != null && splitLut != null && splitTex != 0) {
                val xs = left + Math.round(dw * splitAt.coerceIn(0f, 1f))
                if (xs > left) {
                    val t1 = lutTex; val t2 = lut2Tex; val sz = lutSize; val fi = lutFilm; val tw = lutTwo
                    val cl = curLut
                    lutTex = splitTex; lut2Tex = split2Tex; lutSize = splitSize; lutFilm = splitFilm; lutTwo = splitTwo
                    curLut = splitLut  // 1.5.11: A's own develop/protect tables (B's fog on No look was the grey wash)
                    lookOverride = sl; matchOverride = splitMatch
                    drawLook(texelX, texelY, aids = false) {
                        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                        GLES30.glViewport(left, viewH - topFromTop - dh, dw, dh)
                        GLES30.glEnable(GLES30.GL_SCISSOR_TEST); GLES30.glScissor(0, 0, xs, viewH)
                    }
                    GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
                    lutTex = t1; lut2Tex = t2; lutSize = sz; lutFilm = fi; lutTwo = tw; curLut = cl
                    lookOverride = null; matchOverride = null
                }
                if (xs < left + dw) {
                    drawLook(texelX, texelY, aids = true) {
                        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                        GLES30.glViewport(left, viewH - topFromTop - dh, dw, dh)
                        GLES30.glEnable(GLES30.GL_SCISSOR_TEST); GLES30.glScissor(xs, 0, viewW - xs, viewH)
                    }
                    GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
                }
                return
            }
            drawLook(texelX, texelY, aids = true) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                GLES30.glViewport(left, viewH - topFromTop - dh, dw, dh)
            }
            return
        }

        // Recording: the look is drawn once, at the video's full size (upright, portrait), into an offscreen texture;
        // that is copied into the encoder (turned to landscape) and, scaled down with the focus aids, to the screen.
        // 1.5.122 (frame averaging, from the Unspektrawesome review): r.blend camera frames are averaged into each
        // recorded one (running mean with a constant blend alpha), stamped with the group's first frame.
        val n = r.blend.coerceAtLeast(1)
        val k = (blendIdx % n).toInt()
        // 1.5.209: the film is drawn smaller when it would cost the clip frames (VideoLoad); not in the middle of a blend.
        load?.frame(st.timestamp, exposureNs())
        if (k == 0) videoScale = load?.scale ?: 1f
        ensureVideoTarget(Math.round(imgW * videoScale / 2) * 2, Math.round(imgH * videoScale / 2) * 2)
        drawLook(texelX, texelY, aids = false) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, videoFbo)
            GLES30.glViewport(0, 0, videoW, videoH)
            // Every pixel is drawn anew: the GPU needn't read the last frame back first.
            if (k == 0) GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, COLOR0, 0)
            if (k > 0) {
                GLES30.glEnable(GLES30.GL_BLEND)
                GLES30.glBlendColor(0f, 0f, 0f, 1f / (k + 1))
                GLES30.glBlendFunc(GLES30.GL_CONSTANT_ALPHA, GLES30.GL_ONE_MINUS_CONSTANT_ALPHA)
            }
        }
        GLES30.glDisable(GLES30.GL_BLEND)
        if (k == 0) blendTs = st.timestamp
        blendIdx++
        // 1.5.124/125: own gyro stabilisation: the frame re-projected to the smoothed virtual camera, row by row.
        val gs = stab
        val fpx = stabFocal * maxOf(videoW, videoH)
        val rot = if (gs != null && fpx > 0f) gs.correction(st.timestamp, fpx, minOf(videoW, videoH) / 2f) else null
        val rows = if (rot != null && gs != null && gs.skewNs > 0) gs.readout(st.timestamp, 8) else null
        val pts = if (k == n - 1) r.frameTime(blendTs) else -1L
        if (pts >= 0 && encSurface != EGL14.EGL_NO_SURFACE) {
            val dpy = EGL14.eglGetCurrentDisplay()
            val ctx = EGL14.eglGetCurrentContext()
            val draw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
            val read = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
            if (EGL14.eglMakeCurrent(dpy, encSurface, encSurface, ctx)) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                val c = recordCrop
                if (rot != null) {
                    GLES30.glViewport(0, 0, r.mode.w, r.mode.h)
                    blitStab(if (c > 0f) cropQuad(c) else rotQuad, rot, fpx, aids = false, texelX, texelY, rows, gs)
                } else if (c > 0f) {
                    // 1.5.41: "HEVC + RAW": the film copy keeps only the negative's 16:9 band of the 4:3 preview, at the encoder's own size.
                    GLES30.glViewport(0, 0, r.mode.w, r.mode.h)
                    blit(cropQuad(c), aids = false, texelX, texelY)
                } else {
                    // 1.5.76: the encoder's own size (the camera can change mid-clip, scaled to fit; same shape).
                    GLES30.glViewport(0, 0, r.mode.w, r.mode.h)
                    blit(rotQuad, aids = false, texelX, texelY)
                }
                EGLExt.eglPresentationTimeANDROID(dpy, encSurface, pts)
                EGL14.eglSwapBuffers(dpy, encSurface)
                EGL14.eglMakeCurrent(dpy, draw, read, ctx)
            } else Log.w(TAG, "encoder surface not current: 0x" + Integer.toHexString(EGL14.eglGetError()))
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(left, viewH - topFromTop - dh, dw, dh)
        // 1.5.125: the screen shows the stabilised frame too while recording.
        if (rot != null) blitStab(quad, rot, fpx, aids = true, texelX, texelY, rows, gs) else blit(quad, aids = true, texelX, texelY)
    }

    /** The full look pass: halation map (if any), then [bindTarget] picks framebuffer and viewport, then the film shader. */
    private fun drawLook(texelX: Float, texelY: Float, aids: Boolean, bindTarget: () -> Unit) {
        val lkH = effLook()
        val tnrOn = renderTnr(Math.round(1f / texelX), Math.round(1f / texelY))
        val haloOn = lkH.halation > 0.001f && !bypass
        if (haloOn) {
            val wbH = lkH.wbGains(); val gH = previewGain * autoGain * (if (diagGainOne) 1f else (matchOverride ?: matchNow))
            renderHalo(floatArrayOf(wbH[0] * gH, wbH[1] * gH, wbH[2] * gH), lkH)
        }
        val dfs = if (bypass) emptyList() else diffuse.filter { it.on }.take(2)
        if (dfs.isNotEmpty()) {
            val wbD = lkH.wbGains(); val gD = previewGain * autoGain * (if (diagGainOne) 1f else (matchOverride ?: matchNow))
            for ((i, d) in dfs.withIndex()) renderDiffusion(d, floatArrayOf(wbD[0] * gD, wbD[1] * gD, wbD[2] * gD), i * 4)
        }
        bindTarget()
        GLES30.glUseProgram(program)
        for ((u, name) in listOf("uDiffA", "uDiffB", "uDiffC", "uDiffD").withIndex()) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE6 + u)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (u / 2 < dfs.size) diffTex[(u / 2) * 4 + (u % 2) * 2] else 0)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, name), 6 + u)
        }
        val d1 = dfs.getOrNull(0); val d2 = dfs.getOrNull(1)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uDiff"), d1?.loss ?: 0f, d1?.ka ?: 0f, d1?.kb ?: 0f)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uDiff2"), d2?.loss ?: 0f, d2?.ka ?: 0f, d2?.kb ?: 0f)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uDiffEnc"), if (diffEnc) 1 else 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (haloOn) haloTex[0] else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uHalo"), 2)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uCam"), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (tnrOn) tnrTex[tnrCur] else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uAcc"), 5)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uTnr"), if (tnrOn) 1 else 0)
        bindDecode(program)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uNoDither"), if (diagNoDither) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uShowRaw"), if (diagRaw) 1 else 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uLut"), 1)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lut2Tex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uLut2"), 4)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uTwo"), if (lutTwo) 1 else 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uTexMatrix"), 1, false, texMatrix, 0)
        val lk = lkH
        val wb = lk.wbGains()
        val pg = previewGain * autoGain * (if (diagGainOne) 1f else (matchOverride ?: matchNow))
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uWb"), wb[0] * pg, wb[1] * pg, wb[2] * pg)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uGain"), lk.lutGain())
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uComp"), if (diagGainOne) 0f else compNow)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uFloor"), floorS[0], floorS[1], floorS[2])
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uN"), lutSize.toFloat())
        // 1.5.117: the phone-clip highlight stretch and clip-neutral WB are for the phone stream; the RAW viewfinder keeps
        // its highlight colour, as the RAW photo does (RawDeveloper: no Developer.highlights, clipNeutral off).
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uHl"), if (lutFilm && !likeRaw) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uClipN"), if (likeRaw) 0f else 1f)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uDarkT"), Look.darkChromaT(frameIso))
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uStrength"), lk.strength)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uPhoneGain"), if (phone && !rawInput) previewGain else 1f)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uPhoneFx"), if (phone && !rawInput && (dfs.isNotEmpty() || gnd != null || lk.responseOn)) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uGrain"), if (noGrain) 0f else Look.isoGrain(frameIso.toFloat(), lk.filmIso) * (if (lutTwo) lk.grainDev * Look.GRAIN_T else lk.grainDev * Look.GRAIN_AMP))
        val dv = curLut?.develop(lk.push, lk.filtWarm, lk.filtTint)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uDevOn"), if (dv != null) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uPushLog"), if (lutTwo) 1f else Look.pushLog(lk.push))
        if (dv != null) {
            GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uFog"), dv[0], dv[1], dv[2])
            GLES30.glUniform4f(GLES30.glGetUniformLocation(program, "uDev"), dv[3], dv[4], dv[5], dv[6])
        }
        // 1.5.83: bleach bypass (Lut.bleach), in density after the development.
        val bb = curLut?.bleach(lk.bleach)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uBbOn"), if (bb != null) 1 else 0)
        if (bb != null) {
            GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uBbFloor"), bb[0], bb[1], bb[2])
            GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uBbW"), bb[3], bb[4], bb[5])
            GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uBb"), bb[6], bb[7])
        }
        // 1.5.115: paper preflash (Lut.preflash), in density after the bleach.
        val pf = curLut?.preflash(lk.preflash)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uPfOn"), if (pf != null) 1 else 0)
        if (pf != null) {
            GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uPfLo"), pf[0], pf[1], pf[2])
            GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uPfW"), pf[3], pf[4], pf[5])
            GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uPfK"), pf[6], pf[7], pf[8])
            GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uPfFix"), pf[9], pf[10], pf[11])
        }
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uHal"), lk.halation * Look.HAL_SCALE)
        lk.halTint.let { t -> GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uHalTint"), t[0], t[1], t[2]) }
        // 1.5.181: the film's colour response.
        val rk = if (lk.responseOn) FilmResponse.KINDS[lk.response] else null
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uRespSwing"), FilmResponse.swing(lk.response))
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uResp"), if (rk != null) lk.responseAmt else 0f, rk?.leaf ?: 0f)
        if (rk != null) {
            val m = rk.m
            GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(program, "uRespM"), 1, true, floatArrayOf(m[0], m[1], m[2], m[4], m[5], m[6], m[8], m[9], m[10]), 0)
            GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uRespIr"), m[3], m[7], m[11])
        }
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uSeed"), ((frame++ * 0.618034f) % 1f))
        // Ring offsets are in buffer texture units; scale x so rings are round in pixels.
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uAspect"), bufferH.toFloat() / bufferW)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uBypass"), if (bypass) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uContrast"), lk.contrast * Look.CONTRAST_MAX)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uSat"), 1f + Look.effSaturation(lk.saturation, lutFilm))
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uVib"), lk.vibrance)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uCurve"), lk.shadows * Look.CURVE_AMT, lk.highlights * Look.CURVE_AMT)
        val prot = curLut?.protect(lk.protect) ?: floatArrayOf(0f, 0f)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uProtect"), prot[0], prot[1])
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uMixOn"), if (lk.mixOn) 1 else 0)
        if (lk.mixOn) {
            val zero = FloatArray(12)
            GLES30.glUniform1fv(GLES30.glGetUniformLocation(program, "uMix"), 12, if (lk.mix.size == 12) lk.mix.toFloatArray() else zero, 0)
            GLES30.glUniform1fv(GLES30.glGetUniformLocation(program, "uMixHue"), 12, if (lk.mixHue.size == 12) lk.mixHue.toFloatArray() else zero, 0)
        }
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uFade"), lk.fade * Look.FADE_MAX)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uGlare"), lk.glare * Look.GLARE_MAX)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uToneOn"), if (lk.toneOn) 1 else 0)
        val toneSDir = Look.toneDir(lk.toneShadowHue)
        val toneHDir = Look.toneDir(lk.toneHighHue)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uToneS"), toneSDir[0], toneSDir[1], lk.toneShadow)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uToneH"), toneHDir[0], toneHDir[1], lk.toneHigh)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uToneBal"), lk.toneBalance)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uVig"), lk.vignette)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uSize"), bufferW.toFloat(), bufferH.toFloat())
        val gn = gnd
        GLES30.glUniform4f(GLES30.glGetUniformLocation(program, "uGnd"), gn?.nx ?: 0f, gn?.ny ?: 0f, gn?.stops ?: 0f, gn?.half ?: 0.01f)
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uGndC"), gn?.cu ?: 0.5f, gn?.cv ?: 0.5f, dispAspect)
        // The preview buffer is ~2.5× smaller than the photo: scale the radius, and soften the amount,
        // since detail at this size is only a hint (the Lab's 100% view shows the real result).
        val sharpScale = maxOf(0.6f, lk.sharpenRadius * bufferW / FULL_WIDTH)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uSharp"), lk.sharpen * 0.6f)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uSharpStep"), sharpScale / bufferW, sharpScale / bufferH)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uGrainCell"), if (rec != null) maxOf(1f, lk.grainSize * videoScale) else lk.grainSize)
        // 1.5.192: photo viewfinder: the grain as the shrunk photo shows it. Video keeps one grain per pixel of the clip.
        val pg2 = if (clipGrain || rec != null) null else previewGrainFor(lk)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uShrunk"), if (pg2 != null) 1 else 0)
        if (pg2 != null) {
            GLES30.glUniform3fv(GLES30.glGetUniformLocation(program, "uGrainCells"), 1, pg2.cells, 0)
            GLES30.glUniform3fv(GLES30.glGetUniformLocation(program, "uGrainAmps"), 1, pg2.amps, 0)
        }
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uLayerGrain"), lk.grainLayerR, lk.grainLayerG, lk.grainLayerB)
        val cc = crystalCurveFor(lk)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uCrystal"), if (cc != null) 1 else 0)
        if (cc != null) GLES30.glUniform3fv(GLES30.glGetUniformLocation(program, "uCrystalCurve"), 32, cc, 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uPeak"), if (peaking && aids) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uClip"), if (clipping && aids) 1 else 0)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uTexel"), texelX, texelY)
        val cal = effCal()
        GLES30.glUniform1fv(GLES30.glGetUniformLocation(program, "uCalCurve"), Calibration.NODES, cal.curve, 0)
        GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(program, "uCal"), 1, true, cal.matrix, 0)

        // 1.5.116: film edge effects need the frame's own density grid first (EdgeEffects).
        val ep = if (bypass || !lutTwo || diagRaw) null else curLut?.let { edgeParams(it, lk.edge) }
        if (ep != null) renderEdge(ep, bindTarget)
        else {
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uDirOn"), 0)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uDirPass"), 0)
        }
        bindQuad(program)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    private var edgeFor: Lut? = null
    private var edgeAmt = -1f
    private var edgeCache: FloatArray? = null
    private fun edgeParams(l: Lut, amount: Float): FloatArray? {
        if (l !== edgeFor || amount != edgeAmt) { edgeFor = l; edgeAmt = amount; edgeCache = EdgeEffects.params(l, amount) }
        return edgeCache
    }

    // ---------- video (1.1) ----------

    private var rec: VideoRecorder? = null
    private var encSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var blitProgram = 0
    private var videoFbo = 0
    private var videoTex = 0
    /** 1.5.209: set by the camera screen: clips may draw the film smaller to keep every frame, and remember by how much. Null (Develop): never. */
    @Volatile var loadPrefs: android.content.SharedPreferences? = null
    /** Exposure time of the newest frame, ns. */
    @Volatile var exposureNs: () -> Long = { 0L }
    private var load: VideoLoad? = null
    private var loadKey = ""
    @Volatile private var videoScale = 1f
    /** What the clip that runs, or the last one, drew; for Camera info and the battery test. */
    val loadDiag get() = load.let { l -> "film drawn at ${Math.round(videoScale * 100)} %" + if (l != null) ", ${l.frames} frames, ${l.lost} lost" else "" }
    val videoPercent get() = Math.round(videoScale * 100)
    /** What makes drawing the film heavy: the next clip like this starts where this one ended up. */
    private fun loadKey(m: VideoMode): String {
        val lk = effLook()
        return "vload210_${m.id}_" + listOf(lutTwo, lk.edge > 0f, lk.halation > 0.001f, lk.sharpen > 0f, !noGrain && lk.grain > 0.001f, lk.mixOn, rawInput, bypass).joinToString("") { if (it) "1" else "0" } + diffuse.count { it.on }
    }
    private var videoW = 0
    private var videoH = 0
    /** While recording, the film exposure moves slowly; with manual exposure or AE lock it stays put. */
    /** Mean linear brightness of the camera image (0…1), a few times a second on the GL thread: feeds the video auto-exposure. */
    @Volatile var onMeter: ((Float) -> Unit)? = null
    @Volatile var holdAutoGain = false
    /** 1.5.122: frame averaging: frames drawn into the current recording, and the first timestamp of the group. */
    private var blendIdx = 0L
    private var blendTs = 0L
    /**
     * 1.3.0: share of the camera frame at its ceiling (any channel ≥ 250 of 255, 64×48 cells) and the linear value
     * of its brightest two-hundredth, a few times a second on the GL thread: feeds the highlight guard
     * ([CameraController.onHighlights]), which turns the camera's exposure down until bright sources fit.
     */
    @Volatile var onHighlights: ((Float, Float) -> Unit)? = null
    /** The camera's AWB is on Auto: refine it (AutoWb) like the photo will. */
    @Volatile var autoWbOn = true
    /** Warmth added by AutoWb, smoothed like the exposure. */
    @Volatile var autoWarm = 0f
        private set
    /** 1.5.122: hold-to-record: the look's auto white balance stays where it was. */
    @Volatile var holdWb = false
    /** 1.4.2: the camera runs our white balance (CameraController.ownWb): the look's AutoWb stays at 0. */
    @Volatile var ownWb = false
    @Volatile var onWbCast: ((Float, Float) -> Unit)? = null
    private val meterRgb = FloatArray(METER_W * METER_H * 3)
    /** The look with the AutoWb correction, as every draw and the histogram use it. */
    private fun effLook(): Look = AutoWb.apply(lookOverride ?: look, autoWarm)
    /** Scene brightness (EV at ISO 100) from the camera's metering, so dim scenes stay dim as in the photo. */
    @Volatile var sceneEv = Float.NaN
    /** Video with "Film grain" off: the look without its grain, in the preview and in the clip alike. */
    @Volatile var noGrain = false
    /** 1.5.192: the picture is a clip (video mode, Develop), not a photo's viewfinder: grain per pixel, not [PreviewGrain]. */
    @Volatile var clipGrain = false
    val recording get() = rec != null

    /** GL thread (queueEvent): start drawing every new camera frame into [r]'s encoder. */
    fun attachRecorder(r: VideoRecorder): Boolean {
        val dpy = EGL14.eglGetCurrentDisplay()
        val ctx = EGL14.eglGetCurrentContext()
        val cfgId = IntArray(1)
        EGL14.eglQueryContext(dpy, ctx, EGL14.EGL_CONFIG_ID, cfgId, 0)
        val cfgs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val n = IntArray(1)
        EGL14.eglChooseConfig(dpy, intArrayOf(EGL14.EGL_CONFIG_ID, cfgId[0], EGL14.EGL_NONE), 0, cfgs, 0, 1, n, 0)
        if (n[0] < 1 || cfgs[0] == null) { Log.e(TAG, "no EGL config for the encoder"); return false }
        val surf = EGL14.eglCreateWindowSurface(dpy, cfgs[0], r.inputSurface, intArrayOf(EGL14.EGL_NONE), 0)
        if (surf == null || surf == EGL14.EGL_NO_SURFACE) { Log.e(TAG, "encoder surface failed 0x" + Integer.toHexString(EGL14.eglGetError())); return false }
        encSurface = surf
        rec = r
        blendIdx = 0L
        val p = loadPrefs
        loadKey = loadKey(r.mode)
        load = if (p != null) VideoLoad(r.mode.fps, p.getFloat(loadKey, 1f), p.getFloat(loadKey + "_max", 1f)) else null
        videoScale = load?.scale ?: 1f
        // Don't let the display's refresh hold back the encoder (matters at 60 fps and above).
        EGL14.eglSwapInterval(dpy, 0)
        return true
    }

    /** GL thread: stop feeding the encoder and free its surface. The caller then stops the recorder. */
    fun detachRecorder() {
        val dpy = EGL14.eglGetCurrentDisplay()
        if (encSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, encSurface)
        encSurface = EGL14.EGL_NO_SURFACE
        rec = null
        load?.let { l -> if (l.frames > l.fpsWorth) loadPrefs?.edit()?.putFloat(loadKey, l.keep())?.putFloat(loadKey + "_max", l.top)?.apply() }
        EGL14.eglSwapInterval(dpy, 1)
        if (videoTex != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(videoTex), 0); GLES30.glDeleteFramebuffers(1, intArrayOf(videoFbo), 0)
            videoTex = 0; videoFbo = 0; videoW = 0; videoH = 0
        }
    }

    private fun ensureVideoTarget(w: Int, h: Int) {
        if (videoTex != 0 && videoW == w && videoH == h) return
        if (videoTex != 0) { GLES30.glDeleteTextures(1, intArrayOf(videoTex), 0); GLES30.glDeleteFramebuffers(1, intArrayOf(videoFbo), 0) }
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0); videoTex = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, videoTex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glGenFramebuffers(1, ids, 0); videoFbo = ids[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, videoFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, videoTex, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        videoW = w; videoH = h
    }

    /** Copy the recorded frame with [q] (plain or turned), with focus peaking / clipping stripes for the screen. */
    /** 1.5.125: the look's stock when the photo develops crystal grain (null = fast grain), and whether it is B&W. */
    @Volatile var crystalStock: String? = null
    @Volatile var crystalBw = false
    private var ccKey: Any? = null
    private var ccVal: FloatArray? = null
    private var pgKey: Any? = null
    private var pgVal: PreviewGrain? = null
    /** 1.5.192: the photo's grain at the viewfinder's size for [lk], cached until the look, LUT, stock or size change. */
    private fun previewGrainFor(lk: Look): PreviewGrain? {
        val side = minOf(previewRect[2], previewRect[3])
        if (side <= 0 || lk.grain <= 0.001f) return null
        val l = curLut
        val stock = crystalStock
        val key = listOf(lk, l, stock, crystalBw, side, lutTwo)
        if (key == pgKey) return pgVal
        val e = if (stock == null || l == null || !lutTwo) null else try {
            LookProcessor(l, lk, 0, 8, 8, null).emulsion(PreviewGrain.PHOTO_SIDE, crystalBw, Emulsion.typeFor(stock), StockPhysics.of(stock)?.blurUm)
        } catch (e: Exception) { Log.w(TAG, "preview grain", e); null }
        pgVal = if (e != null) PreviewGrain.crystals(side, e) else if (lutTwo) PreviewGrain.fast(side, lk.grainSize) else PreviewGrain.single(side, lk.grainSize)
        pgKey = key
        return pgVal
    }
    /** The crystal grain's curve for [lk] with the current LUT, cached until the look, LUT or stock change. */
    private fun crystalCurveFor(lk: Look): FloatArray? {
        val stock = crystalStock ?: return null
        val l = histLut ?: return null
        val key = listOf(lk, l, stock, crystalBw)
        if (key == ccKey) return ccVal
        ccKey = key
        ccVal = try {
            LookProcessor(l, lk, 0, 8, 8, null).crystalCurve(32, 3000, crystalBw, Emulsion.typeFor(stock), StockPhysics.of(stock)?.blurUm)
        } catch (e: Exception) { Log.w(TAG, "crystal curve", e); null }
        return ccVal
    }

    /** 1.5.124: own gyro stabilisation of the recording ([GyroStab]) and the lens's focal length over the long side. */
    @Volatile var stab: GyroStab? = null
    @Volatile var stabFocal = 0f
    private var meshBuf: FloatBuffer? = null

    /**
     * The quad [q] (4 vertices, strip) drawn as a 12×12 mesh whose texture coordinates go through the stabiliser's
     * rotation [r] (virtual camera ray → real camera ray) with [GyroStab.ZOOM]: a re-projection of the frame.
     */
    private fun blitStab(q: FloatBuffer, r0: FloatArray, f: Float, aids: Boolean, texelX: Float, texelY: Float,
                         rows: Array<FloatArray>? = null, gs: GyroStab? = null) {
        val rr = FloatArray(9)
        val n = 12
        val v = FloatArray(16); q.position(0); q.get(v); q.position(0)
        val w = videoW.toFloat(); val h = videoH.toFloat()
        val buf = meshBuf ?: java.nio.ByteBuffer.allocateDirect(n * (n + 1) * 2 * 16).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer().also { meshBuf = it }
        buf.position(0)
        fun put(s: Float, t: Float) {
            fun bl(o: Int) = (1 - t) * ((1 - s) * v[o] + s * v[4 + o]) + t * ((1 - s) * v[8 + o] + s * v[12 + o])
            val u = bl(2); val vv = bl(3)
            // 1.5.125: rolling shutter: this point was read at its own moment: that moment's rotation.
            val r = if (rows != null && gs != null) {
                val p = gs.readoutAt(u).coerceIn(0f, 1f) * (rows.size - 1)
                val i0 = p.toInt().coerceAtMost(rows.size - 2); val fr = p - i0
                for (k in 0..8) rr[k] = rows[i0][k] * (1 - fr) + rows[i0 + 1][k] * fr
                rr
            } else r0
            val x = (u - 0.5f) * w / GyroStab.ZOOM; val y = (0.5f - vv) * h / GyroStab.ZOOM
            val dx = r[0] * x + r[1] * y + r[2] * f; val dy = r[3] * x + r[4] * y + r[5] * f; val dz = r[6] * x + r[7] * y + r[8] * f
            val zz = if (dz > 1e-3f) dz else 1e-3f
            buf.put(bl(0)); buf.put(bl(1)); buf.put(f * dx / zz / w + 0.5f); buf.put(0.5f - f * dy / zz / h)
        }
        for (row in 0 until n) for (col in 0..n) { val s0 = col.toFloat() / n; put(s0, row.toFloat() / n); put(s0, (row + 1).toFloat() / n) }
        blit(buf, aids, texelX, texelY, rows = n, perRow = 2 * (n + 1))
    }

    private fun blit(q: FloatBuffer, aids: Boolean, texelX: Float, texelY: Float, rows: Int = 1, perRow: Int = 4) {
        GLES30.glUseProgram(blitProgram)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(blitProgram, "uTexel"), texelX, texelY)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, videoTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(blitProgram, "uTex"), 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(blitProgram, "uPeak"), if (aids && peaking) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(blitProgram, "uClip"), if (aids && clipping) 1 else 0)
        val aPos = GLES30.glGetAttribLocation(blitProgram, "aPos")
        val aTex = GLES30.glGetAttribLocation(blitProgram, "aTex")
        q.position(0)
        GLES30.glVertexAttribPointer(aPos, 2, GLES30.GL_FLOAT, false, 16, q)
        GLES30.glEnableVertexAttribArray(aPos)
        q.position(2)
        GLES30.glVertexAttribPointer(aTex, 2, GLES30.GL_FLOAT, false, 16, q)
        GLES30.glEnableVertexAttribArray(aTex)
        for (row in 0 until rows) GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, row * perRow, perRow)
    }

    /** Render calibrated scene luminance at 64×48, read it back and update the film exposure. */
    private fun meter() {
        // 1.5.116 (Tom: black for the first seconds after launch): with the RAW viewfinder, meter only frames known to
        // be the RAW negative. A frame decoded with the phone's curve read the log negative as far too bright, the
        // first meter then set a gain stops too low, and the speed limit took seconds to climb back.
        if (meterReset) { meterReset = false; firstMeter = true; tgtT.clear(); tgtV.clear() }
        if (rawInput && curDec !== CamDecode.NEGATIVE) return
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, meterFbo)
        GLES30.glViewport(0, 0, METER_W, METER_H)
        GLES30.glUseProgram(meterProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(meterProgram, "uCam"), 0)
        bindDecode(meterProgram)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(meterProgram, "uTexMatrix"), 1, false, texMatrix, 0)
        val cal = effCal()
        GLES30.glUniform1fv(GLES30.glGetUniformLocation(meterProgram, "uCalCurve"), Calibration.NODES, cal.curve, 0)
        GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(meterProgram, "uCal"), 1, true, cal.matrix, 0)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(meterProgram, "uCell"), 0.25f / METER_W, 0.25f / METER_H)
        val aPos = GLES30.glGetAttribLocation(meterProgram, "aPos")
        val aTex = GLES30.glGetAttribLocation(meterProgram, "aTex")
        quad.position(0)
        GLES30.glVertexAttribPointer(aPos, 2, GLES30.GL_FLOAT, false, 16, quad)
        GLES30.glEnableVertexAttribArray(aPos)
        quad.position(2)
        GLES30.glVertexAttribPointer(aTex, 2, GLES30.GL_FLOAT, false, 16, quad)
        GLES30.glEnableVertexAttribArray(aTex)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        meterBuf.position(0)
        GLES30.glReadPixels(0, 0, METER_W, METER_H, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, meterBuf)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        val dec = Developer.DEC
        var anyClip = false
        for (i in 0 until METER_W * METER_H) {
            val r = dec[meterBuf.get(i * 4).toInt() and 0xFF]; val g = dec[meterBuf.get(i * 4 + 1).toInt() and 0xFF]; val b = dec[meterBuf.get(i * 4 + 2).toInt() and 0xFF]
            meterRgb[i * 3] = r; meterRgb[i * 3 + 1] = g; meterRgb[i * 3 + 2] = b
            meterLums[i] = 0.2126f * r + 0.7152f * g + 0.0722f * b
            // 1.3.18: the camera's own peak code (alpha) says whether the cell was clipped (AutoExposure.HI995).
            // 1.5.1: counted smoothly from ¾ of the clip up (AutoExposure.clipOver), not doubled in one step.
            // 1.5.115: decoded with the frame's own curve (the RAW viewfinder's NegLog: a clipped neutral is 1.0).
            val k = AutoExposure.clipOver((curDec?.lin?.get(1) ?: dec)[meterBuf.get(i * 4 + 3).toInt() and 0xFF])
            meterHi[i] = meterLums[i] * k
            if (k > 1f) anyClip = true
        }
        val hiL = if (anyClip) meterHi else null
        onMeter?.let { cb -> var sum = 0f; for (v in meterLums) sum += v; cb(sum / meterLums.size) }
        onHighlights?.let { cb ->
            val n = METER_W * METER_H
            val peaks = IntArray(n) { meterBuf.get(it * 4 + 3).toInt() and 0xFF }
            val clipped = peaks.count { it >= CLIP_CODE }
            peaks.sort()
            // Alpha is the camera's own code (log curve or sRGB): decode it with the frame's curve.
            val camDec = curDec?.lin?.get(1) ?: dec
            cb(clipped / n.toFloat(), camDec[peaks[(n * 0.995f).toInt().coerceAtMost(n - 1)]])
        }
        val cmp = FloatArray(1)
        var g = AutoExposure.gainFromLums(meterLums, sceneEv = sceneEv, hiLums = hiL, compOut = cmp)
        // 1.3.16: past the sensor's limit the scene is darker than its exposure says (AutoExposure.effectiveEv).
        var evUsed = sceneEv
        if (g > 1f) { evUsed = AutoExposure.effectiveEv(sceneEv, g); g = AutoExposure.gainFromLums(meterLums, sceneEv = evUsed, hiLums = hiL, compOut = cmp) }
        // 1.3.14: take the noise floor out of a pushed dark frame (same rule as the photo), smoothed like the WB.
        // 1.5.117 (Tom's ISO 1648 pair: wall teal, darker than Unspektrawesome): the noise-floor pedestal is the phone
        // stream's; the RAW viewfinder has its true black taken off already (as the RAW photo, which takes no floor).
        // Taking a "floor" off it as well made dark colours more saturated (the blue-grey wall went teal) and darker.
        val fl = if (likeRaw) FloatArray(3) else AutoExposure.blackFloor(meterRgb, METER_W * METER_H, g)
        if (!holdAutoGain || firstMeter) for (c in 0..2) floorS[c] = if (firstMeter) fl[c] else floorS[c] * 0.8f + fl[c] * 0.2f
        // White balance refinement, smoothed (and frozen with the exposure when that is held).
        // 1.4.1: Tom's recordings (8 Dec, panning a lamp-lit room): Safelight's colour swung R/G 0.9–3.2 frame to frame,
        // stock held 1.16–1.29. This estimate followed each frame's content within ~0.6 s, and very dark frames (noise
        // only) gave wild casts. Now it settles over ~2.5 s, ignores frames too dark to judge, and moves at most
        // AutoWb.MAX_STEP per meter.
        val n = METER_W * METER_H
        val med = meterLums.copyOf().also { it.sort() }[n / 2]
        val judge = autoWbOn && med >= AutoWb.MIN_MEDIAN
        // 1.5.51 (Tom, dim lamp-lit room at ISO 6400: green-grey, cyan in Neutral): the cast is judged on what is shown,
        // after the noise floor comes out. Judged with the floor in, a grey pedestal diluted the cast, so the loop
        // stopped short and taking the floor out on screen brought the rest of the tint back, stronger.
        val wbRgb = if (floorS[0] > 0f || floorS[1] > 0f || floorS[2] > 0f) FloatArray(n * 3) { i -> max(meterRgb[i] - floorS[i % 3], 0f) } else meterRgb
        val cast = if (judge) AutoWb.cast(wbRgb, n) else Float.NaN
        // 1.4.2: with our own camera white balance (PhotoWb) this is its only input, and the look adds nothing.
        onWbCast?.invoke(cast, if (judge) AutoWb.castGm(wbRgb, n) else Float.NaN)
        val ws = if (!autoWbOn) 0f else AutoWb.shiftFor(cast)
        if (!holdAutoGain || firstMeter) {
            if (firstMeter) autoWarm = if (cast.isNaN() || ownWb || !autoWbOn) 0f else ws
            else if (!autoWbOn || ownWb) autoWarm = 0f
            else if (!cast.isNaN() && !holdWb) autoWarm += ((ws - autoWarm) * AutoWb.SMOOTH).coerceIn(-AutoWb.MAX_STEP, AutoWb.MAX_STEP)
        }
        if (floorS[0] > 0f || floorS[1] > 0f || floorS[2] > 0f) {
            val l2 = FloatArray(METER_W * METER_H) { i ->
                0.2126f * max(meterRgb[i * 3] - floorS[0], 0f) + 0.7152f * max(meterRgb[i * 3 + 1] - floorS[1], 0f) + 0.0722f * max(meterRgb[i * 3 + 2] - floorS[2], 0f)
            }
            val h2 = if (hiL != null) FloatArray(l2.size) { i -> if (meterLums[i] > 0f) l2[i] * (meterHi[i] / meterLums[i]) else l2[i] } else null
            g = AutoExposure.gainFromLums(l2, sceneEv = evUsed, hiLums = h2, compOut = cmp)
        }
        // 1.5.7: centre / spot metering: the same rule on the weighted (or spot) samples; the photo gets the same shift.
        val mode = meterMode
        if (mode == "centre" || mode == "spot") {
            val (ls, hs) = AutoExposure.meterSamples(meterLums, hiL, METER_W, METER_H, mode, spotU, spotV)
            val gm = AutoExposure.gainFromLums(ls, sceneEv = evUsed, hiLums = hs)
            val lim = 2f.pow(AutoExposure.BIAS_MAX_STOPS)
            val b = if (g > 0f && gm > 0f) (gm / g).coerceIn(1f / lim, lim) else 1f
            meterBias = if (holdAutoGain && !firstMeter) meterBias else b
            g *= meterBias
        } else meterBias = 1f
        lastMeterG = g
        lastEvUsed = evUsed
        val mt = if (diagGainOne) 1f else LookMatch.gain(histLut, effLook(), LookMatch.level(evUsed))
        splitLook?.let { a -> splitMatch = if (diagGainOne) 1f else LookMatch.gain(splitLut, AutoWb.apply(a, autoWarm), LookMatch.level(evUsed)) }
        // 1.5.115 (Tom: the exposure "breathes" while moving; Unspektrawesome's doesn't): the scene-referred reading is
        // the median of the last [MEDIAN_NS], so one meter with a window edge or a lamp at the frame border can't move it.
        val rawT = ln(g.toDouble() * expRef())
        val nowNs = System.nanoTime()
        if (firstMeter || !holdAutoGain) {
            tgtT.addLast(nowNs); tgtV.addLast(rawT)
            while (tgtT.size > 1 && tgtT.first() < nowNs - MEDIAN_NS) { tgtT.removeFirst(); tgtV.removeFirst() }
        }
        val medT = if (tgtV.isEmpty()) rawT else tgtV.sorted().let { v -> (v[(v.size - 1) / 2] + v[v.size / 2]) * 0.5 }
        // 1.3.5: the camera's own AE (PhotoAe) moves the sensor exposure so that this gain comes back to 1.
        if (curExp > 0.0) onFilmGain?.invoke((kotlin.math.exp(medT) / expRef()).toFloat(), curExp)
        // Scene-referred target; [glide] moves towards it every frame (frozen when held).
        if (!holdAutoGain || firstMeter || sceneTarget.isNaN()) {
            sceneTarget = if (firstMeter) g * expRef() else kotlin.math.exp(medT)
            compTarget = cmp[0]
            matchTarget = mt
            if (firstMeter || sceneGain.isNaN()) { sceneGain = sceneTarget; compNow = compTarget; matchNow = matchTarget }
        }
        firstMeter = false
        if (onHistogram != null) publishHistogram()
    }

    private fun expRef(): Double = if (curExp > 0.0) curExp else 1.0

    /** Every frame: move the scene gain toward the target (time constant 0.3 s, 1.2 s while recording) and apply it. */
    private fun glide() {
        val now = System.nanoTime()
        val dt = if (lastGlideNs == 0L) 0.0 else ((now - lastGlideNs) / 1e9).coerceIn(0.0, 0.5)
        lastGlideNs = now
        if (sceneGain.isNaN() || sceneTarget.isNaN()) return
        if (diagGainOne) { autoGain = 1f; compNow = 0f; return }
        if (!holdAutoGain) {
            val tau = if (rec != null) 1.2 else 0.3
            val k = kotlin.math.exp(-dt / tau)
            // 1.5.115: a dead band with hysteresis (small differences are left alone until a real change starts a move,
            // which then runs to [SETTLED_STOPS]) and a speed limit, so the picture glides instead of breathing.
            val err = ln(sceneTarget / sceneGain) / LN2
            if (!gliding && kotlin.math.abs(err) > DEAD_STOPS_PREVIEW) gliding = true
            if (gliding) {
                // Big jumps (a new scene, a light switched on) catch up fast; only the last stops are speed-limited.
                val lim = maxOf(RATE_STOPS_S, (kotlin.math.abs(err) - FAST_STOPS).coerceAtLeast(0.0) * 6.0) * dt
                val step = (err * (1 - k)).coerceIn(-lim, lim)
                sceneGain *= kotlin.math.exp(step * LN2)
                if (kotlin.math.abs(err - step) < SETTLED_STOPS) gliding = false
            }
            compNow = (k * compNow + (1 - k) * compTarget).toFloat()
            matchNow = kotlin.math.exp(k * kotlin.math.ln(matchNow.toDouble()) + (1 - k) * kotlin.math.ln(matchTarget.toDouble())).toFloat()
        }
        autoGain = (sceneGain / expRef()).toFloat().coerceIn(1f / 64f, 256f)
    }

    /** Runs the metered scene through the same look as the photo (LookProcessor) off the GL thread. */
    private fun publishHistogram() {
        val lut = histLut ?: return
        if (!histBusy.compareAndSet(false, true)) return
        val rgb = FloatArray(METER_W * METER_H * 3)
        val dec = Developer.DEC
        for (i in 0 until METER_W * METER_H) for (c in 0..2) rgb[i * 3 + c] = dec[meterBuf.get(i * 4 + c).toInt() and 0xFF]
        val lk = effLook()
        val gain = previewGain * autoGain
        val ph = phone && !rawInput; val stretch = lut.film && !matched
        val fl = if (ph) FloatArray(3) else floorS.copyOf()
        val own = if (ph) previewGain else 1f
        val cp = compNow
        val mn = matchNow
        histExecutor.execute {
            try {
                val proc = LookProcessor(lut, lk, 0, METER_W, METER_H, null).also { it.comp = cp; it.match = mn }
                val f = FloatArray(3)
                val hc = FloatArray(3)
                val luma = FloatArray(METER_W * METER_H)
                val peak = FloatArray(METER_W * METER_H)
                for (y in 0 until METER_H) for (x in 0 until METER_W) {
                    val i = y * METER_W + x
                    val r = max(rgb[i * 3] - fl[0], 0f); val g = max(rgb[i * 3 + 1] - fl[1], 0f); val b = max(rgb[i * 3 + 2] - fl[2], 0f)
                    if (stretch) Developer.highlights(r, g, b, hc) else { hc[0] = r; hc[1] = g; hc[2] = b }
                    val p = proc.shade(hc[0] * gain, hc[1] * gain, hc[2] * gain, minOf(r * own, 1f), minOf(g * own, 1f), minOf(b * own, 1f), x, y, f)
                    val pr = ((p shr 16) and 0xFF) / 255f; val pg = ((p shr 8) and 0xFF) / 255f; val pb = (p and 0xFF) / 255f
                    luma[i] = 0.2126f * pr + 0.7152f * pg + 0.0722f * pb
                    peak[i] = maxOf(pr, maxOf(pg, pb))
                }
                val bins = Histogram.bins(luma)
                val clipped = Histogram.clippedFraction(peak)
                view.post { onHistogram?.invoke(bins, clipped) }
            } catch (e: Exception) {
                Log.w(TAG, "histogram failed", e)
            } finally { histBusy.set(false) }
        }
    }
    private var firstMeter = true

    private fun uploadLut(lut: Lut) {
        lutSize = lut.size
        lutFilm = lut.film
        lutTwo = lut.print != null
        curLut = lut
        upload3d(lutTex, lut)
        // A one-texel table keeps unit 4 complete when the LUT is single-stage (the shader doesn't read it then).
        upload3d(lut2Tex, lut.print ?: Lut(1, floatArrayOf(0f, 0f, 0f)))
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    private fun upload3d(tex: Int, lut: Lut) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, tex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB16F, lut.size, lut.size, lut.size, 0,
            GLES30.GL_RGB, GLES30.GL_FLOAT, floatBuf(*lut.data),
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
    }

    fun release() {
        onHistogram = null
        histExecutor.shutdown()
        surfaceTexture?.release()
        surfaceTexture = null
    }

    companion object {
        /** 1.5.115: steadier film exposure (after Unspektrawesome's AE): median window, dead band, settle point, top speed. */
        const val MEDIAN_NS = 400_000_000L
        /** 1.5.152: more frames than a camera queue ever holds. */
        private const val MAX_QUEUE = 64
        private val COLOR0 = intArrayOf(GLES30.GL_COLOR_ATTACHMENT0)
        /** 1.5.153: the texture unit of every sampler in [FS]; no two kinds of sampler may share one. */
        internal val SAMPLER_UNITS = mapOf("uCam" to 0, "uLut" to 1, "uHalo" to 2, "uDec" to 3, "uLut2" to 4, "uAcc" to 5,
            "uDiffA" to 6, "uDiffB" to 7, "uDiffC" to 8, "uDiffD" to 9, "uDirN" to 10, "uDirT" to 11, "uNoise" to NOISE_UNIT)
        private const val NOISE_UNIT = 12
        const val DEAD_STOPS_PREVIEW = 0.12
        /** 1.5.206: seconds a new [ViewMatch] takes to come in. */
        private const val MATCH_GLIDE_S = 0.35f
        const val SETTLED_STOPS = 0.03
        const val RATE_STOPS_S = 2.5
        /** 1.5.116: beyond this many stops off, the glide speeds up (6 stops/s per stop beyond). */
        const val FAST_STOPS = 1.0
        private val LN2 = ln(2.0)

        private const val TAG = "FilmRenderer"
        /** Texture coordinates turned 90° clockwise (column-major): (u, v) samples (1 − v, u). */
        private val ROT_CW = floatArrayOf(0f, 1f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, 0f, 1f)
        private const val METER_W = 64
        private const val METER_H = 48
        private const val METER_EVERY = 4
        /** Encoded level (of 255) from which a camera pixel counts as clipped. */
        const val CLIP_CODE = 250
        private const val HALO_FACTOR = 8
        /** Width of a full-resolution capture (Find X3 Neo main camera), for scaling detail to the preview. */
        private const val FULL_WIDTH = 4096f

        private const val HALO_FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform highp samplerExternalOES uCam;
uniform mat4 uTexMatrix;
uniform float uCalCurve[17];
uniform mat3 uCal;
uniform vec3 uWb;
uniform vec2 uCell;
uniform vec3 uHalSrc;
in vec2 vRaw;
out vec4 fragColor;
const vec3 LUM = vec3(0.2126, 0.7152, 0.0722);
vec3 dec(vec3 c) { return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(0.04045, c)); }
uniform sampler2D uDec;
uniform int uDecOn;
// 1.3.6: undo the tone curve the camera reported for this frame (CamDecode): code → sRGB-encoded linear, per channel.
vec3 camSrgb(vec3 c) {
    if (uDecOn == 0) return c;
    vec3 u = (c * 255.0 + 0.5) / 256.0;
    return vec3(texture(uDec, vec2(u.r, 0.5)).r, texture(uDec, vec2(u.g, 0.5)).g, texture(uDec, vec2(u.b, 0.5)).b);
}
vec3 camLin(vec3 c) { return dec(camSrgb(c)); }
float hl(vec2 p) {
    vec3 raw = clamp(texture(uCam, (uTexMatrix * vec4(p, 0.0, 1.0)).xy).rgb, 0.0, 1.0);
    vec3 c = camSrgb(raw);
    float xi = clamp(dot(c, LUM), 0.0, 1.0) * 16.0;
    int i0 = min(int(xi), 15);
    float cg = mix(uCalCurve[i0], uCalCurve[i0 + 1], xi - float(i0));
    vec3 lin = max(uCal * (camLin(raw) * cg), 0.0) * uWb;
    // 1.3.13: halation starts in the red-sensitive layer, so its source is mostly red light (Look.halSrc; 1.5.79: blue when inverted).
    return max(min(dot(lin, uHalSrc), 1.44) - 0.6, 0.0);
}
void main() {
    float h = 0.25 * (hl(vRaw + vec2(-uCell.x, -uCell.y)) + hl(vRaw + vec2(uCell.x, -uCell.y))
                    + hl(vRaw + vec2(-uCell.x, uCell.y)) + hl(vRaw + vec2(uCell.x, uCell.y)));
    // 1.5.79: the same source for each film layer (R, G, B); each is then blurred with its own spread.
    fragColor = vec4(vec3(clamp(h * 0.25, 0.0, 1.0)), 1.0);
}"""

        /** Longest box radius the diffusion blur shader loops over (map cells). */
        private const val DIFF_MAX_R = 48

        // 1.5.72: diffusion source: the main shader's scene-linear light (no dither), weighted as Diffuse.sourceWeight,
        // stored as sqrt(v / ENC) so the dark end keeps its steps in 8 bits.
        private const val DIFF_FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform highp samplerExternalOES uCam;
uniform mat4 uTexMatrix;
uniform float uCalCurve[17];
uniform mat3 uCal;
uniform vec3 uWb;
uniform vec3 uFloor;
uniform int uHl;
uniform float uPhone; // > 0: the phone's own picture, at this gain (PhoneFilters)
uniform int uMist;
uniform int uEnc;
uniform vec2 uCell;
in vec2 vRaw;
out vec4 fragColor;
const vec3 LUM = vec3(0.2126, 0.7152, 0.0722);
const float ENC = 16.0; // = Diffuse.ENC
vec3 dec(vec3 c) { return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(0.04045, c)); }
uniform sampler2D uDec;
uniform int uDecOn;
vec3 camSrgb(vec3 c) {
    if (uDecOn == 0) return c;
    vec3 u = (c * 255.0 + 0.5) / 256.0;
    return vec3(texture(uDec, vec2(u.r, 0.5)).r, texture(uDec, vec2(u.g, 0.5)).g, texture(uDec, vec2(u.b, 0.5)).b);
}
vec3 camLin(vec3 c) { return dec(camSrgb(c)); }
vec3 hl(vec3 x) {
    float m = max(x.r, max(x.g, x.b));
    if (m <= 0.6) return x;
    float t = clamp((m - 0.85) / 0.15, 0.0, 1.0);
    float w = t * t * (3.0 - 2.0 * t);
    float d = m - 0.6;
    return mix(x, vec3(m), w * w) * ((m + 6.25 * d * d) / m);
}
// Diffuse.sourceWeight
float diffW(float y) {
    float hot = smoothstep(0.9, 1.8, y);
    if (uMist == 1) return 1.0 + 1.0 * hot;
    return (0.05 + 0.95 * smoothstep(0.4, 1.2, y)) * (1.0 + 1.0 * hot);
}
vec3 src(vec2 p) {
    vec3 raw = clamp(texture(uCam, (uTexMatrix * vec4(p, 0.0, 1.0)).xy).rgb, 0.0, 1.0);
    vec3 c = camSrgb(raw);
    if (uPhone > 0.0) {
        vec3 p1 = clamp(dec(c) * uPhone, 0.0, 1.0);
        float pm = max(p1.r, max(p1.g, p1.b));
        if (pm > 0.6) p1 *= (pm + 6.25 * (pm - 0.6) * (pm - 0.6)) / pm;
        return p1 * diffW(dot(p1, LUM));
    }
    float xi = clamp(dot(c, LUM), 0.0, 1.0) * 16.0;
    int i0 = min(int(xi), 15);
    float cg = mix(uCalCurve[i0], uCalCurve[i0 + 1], xi - float(i0));
    vec3 cl = camLin(raw);
    if (uHl == 1) cl = hl(cl);
    vec3 lin = max(uCal * (cl * cg) - uFloor, 0.0) * uWb;
    return lin * diffW(dot(lin, LUM));
}
void main() {
    vec3 v = 0.25 * (src(vRaw + vec2(-uCell.x, -uCell.y)) + src(vRaw + vec2(uCell.x, -uCell.y))
                   + src(vRaw + vec2(-uCell.x, uCell.y)) + src(vRaw + vec2(uCell.x, uCell.y)));
    fragColor = vec4(uEnc == 1 ? sqrt(clamp(v / ENC, 0.0, 1.0)) : v, 1.0);
}"""

        // 1.5.72: box pass over an RGB diffusion map, in linear (half float, or 8-bit sqrt: decode, average, encode).
        private const val DBOX_FS = """#version 300 es
precision highp float;
uniform sampler2D uSrc;
uniform vec2 uStep;
uniform int uR;
uniform int uEnc;
in vec2 vRaw;
out vec4 fragColor;
void main() {
    vec3 acc = vec3(0.0);
    for (int k = -48; k <= 48; k++) {
        if (k < -uR || k > uR) continue;
        vec3 e = texture(uSrc, vRaw + uStep * float(k)).rgb;
        acc += uEnc == 1 ? e * e : e;
    }
    acc /= float(2 * uR + 1);
    fragColor = vec4(uEnc == 1 ? sqrt(acc) : acc, 1.0);
}"""

        // 1.5.79: halation box pass, one radius per film layer (R, G, B) = Developer.haloRadii.
        private const val BOX_FS = """#version 300 es
precision highp float;
uniform sampler2D uSrc;
uniform vec2 uStep;
uniform ivec3 uR3;
in vec2 vRaw;
out vec4 fragColor;
void main() {
    vec3 acc = vec3(0.0);
    int rm = max(uR3.x, max(uR3.y, uR3.z));
    for (int k = -rm; k <= rm; k++) {
        int ak = abs(k);
        vec3 e = texture(uSrc, vRaw + uStep * float(k)).rgb;
        acc += e * vec3(ak <= uR3.x ? 1.0 : 0.0, ak <= uR3.y ? 1.0 : 0.0, ak <= uR3.z ? 1.0 : 0.0);
    }
    fragColor = vec4(acc / vec3(float(2 * uR3.x + 1), float(2 * uR3.y + 1), float(2 * uR3.z + 1)), 1.0);
}"""

        // Calibrated linear RGB, sRGB-encoded into RGB (4 taps per cell, averaged in linear).
        private const val METER_FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform highp samplerExternalOES uCam;
uniform mat4 uTexMatrix;
uniform float uCalCurve[17];
uniform mat3 uCal;
uniform vec2 uCell;
in vec2 vRaw;
out vec4 fragColor;
const vec3 LUM = vec3(0.2126, 0.7152, 0.0722);
vec3 dec(vec3 c) { return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(0.04045, c)); }
uniform sampler2D uDec;
uniform int uDecOn;
// 1.3.6: undo the tone curve the camera reported for this frame (CamDecode): code → sRGB-encoded linear, per channel.
vec3 camSrgb(vec3 c) {
    if (uDecOn == 0) return c;
    vec3 u = (c * 255.0 + 0.5) / 256.0;
    return vec3(texture(uDec, vec2(u.r, 0.5)).r, texture(uDec, vec2(u.g, 0.5)).g, texture(uDec, vec2(u.b, 0.5)).b);
}
vec3 camLin(vec3 c) { return dec(camSrgb(c)); }
float peak = 0.0;
vec3 rgbAt(vec2 p) {
    vec3 raw = clamp(texture(uCam, (uTexMatrix * vec4(p, 0.0, 1.0)).xy).rgb, 0.0, 1.0);
    peak = max(peak, max(raw.r, max(raw.g, raw.b)));
    vec3 c = camSrgb(raw);
    float xi = clamp(dot(c, LUM), 0.0, 1.0) * 16.0;
    int i0 = min(int(xi), 15);
    float cg = mix(uCalCurve[i0], uCalCurve[i0 + 1], xi - float(i0));
    return max(uCal * (camLin(raw) * cg), 0.0);
}
void main() {
    vec3 l = 0.25 * (rgbAt(vRaw + vec2(-uCell.x, -uCell.y)) + rgbAt(vRaw + vec2(uCell.x, -uCell.y))
                   + rgbAt(vRaw + vec2(-uCell.x, uCell.y)) + rgbAt(vRaw + vec2(uCell.x, uCell.y)));
    l = clamp(l, 0.0, 1.0);
    vec3 e = mix(l * 12.92, 1.055 * pow(l, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, l));
    // Alpha: the brightest channel the camera delivered in this cell (encoded), for the highlight guard.
    fragColor = vec4(e, peak);
}"""

        // 1.5.206: the phone's own codes, 36 taps a cell averaged in (sRGB-decoded) light, for [ViewMatch].
        private const val GRID_FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform highp samplerExternalOES uCam;
uniform mat4 uTexMatrix;
uniform vec2 uCell;
in vec2 vRaw;
out vec4 fragColor;
vec3 dec(vec3 c) { return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(0.04045, c)); }
void main() {
    vec3 l = vec3(0.0);
    for (int j = 0; j < 6; j++) for (int i = 0; i < 6; i++) {
        vec2 p = vRaw + (vec2(float(i) + 0.5, float(j) + 0.5) / 6.0 - 0.5) * uCell;
        l += dec(clamp(texture(uCam, (uTexMatrix * vec4(p, 0.0, 1.0)).xy).rgb, 0.0, 1.0));
    }
    l /= 36.0;
    fragColor = vec4(mix(l * 12.92, 1.055 * pow(l, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, l)), 1.0);
}"""

        // Recorded frame → encoder or screen; on screen, peaking / clipping work on the developed image.
        private const val BLIT_FS = """#version 300 es
precision highp float;
uniform sampler2D uTex;
uniform int uPeak;
uniform int uClip;
uniform vec2 uTexel;
in vec2 vRaw;
out vec4 fragColor;
const vec3 LUM = vec3(0.2126, 0.7152, 0.0722);
float lum(vec2 p) { return dot(texture(uTex, p).rgb, LUM); }
void main() {
    vec3 o = texture(uTex, vRaw).rgb;
    if (uPeak == 1) {
        float sx = (lum(vRaw + vec2(uTexel.x, -uTexel.y)) + 2.0 * lum(vRaw + vec2(uTexel.x, 0.0)) + lum(vRaw + uTexel))
                 - (lum(vRaw - uTexel) + 2.0 * lum(vRaw - vec2(uTexel.x, 0.0)) + lum(vRaw + vec2(-uTexel.x, uTexel.y)));
        float sy = (lum(vRaw + vec2(-uTexel.x, uTexel.y)) + 2.0 * lum(vRaw + vec2(0.0, uTexel.y)) + lum(vRaw + uTexel))
                 - (lum(vRaw - uTexel) + 2.0 * lum(vRaw - vec2(0.0, uTexel.y)) + lum(vRaw + vec2(uTexel.x, -uTexel.y)));
        float edge = smoothstep(0.25, 0.35, sqrt(sx * sx + sy * sy));
        o = mix(o, vec3(1.0, 0.231, 0.420), edge);
    }
    if (uClip == 1 && max(o.r, max(o.g, o.b)) >= 0.98) {
        float stripe = mod(floor((gl_FragCoord.x + gl_FragCoord.y) / 6.0), 2.0);
        o = vec3(mix(0.04, 0.96, stripe));
    }
    fragColor = vec4(o, 1.0);
}"""

        /** EGL config that an encoder's input surface accepts (EGL_RECORDABLE_ANDROID), falling back to any RGB888 ES3 config. */
        fun configChooser() = GLSurfaceView.EGLConfigChooser { egl, display ->
            val recordable = 0x3142
            val es3 = 0x40
            fun pick(attrs: IntArray): javax.microedition.khronos.egl.EGLConfig? {
                val n = IntArray(1)
                egl.eglChooseConfig(display, attrs, null, 0, n)
                if (n[0] <= 0) return null
                val cfgs = arrayOfNulls<javax.microedition.khronos.egl.EGLConfig>(n[0])
                egl.eglChooseConfig(display, attrs, cfgs, n[0], n)
                val v = IntArray(1)
                fun attr(c: javax.microedition.khronos.egl.EGLConfig, a: Int) = if (egl.eglGetConfigAttrib(display, c, a, v)) v[0] else -1
                return cfgs.filterNotNull().firstOrNull { attr(it, EGL10.EGL_RED_SIZE) == 8 && attr(it, EGL10.EGL_GREEN_SIZE) == 8 && attr(it, EGL10.EGL_BLUE_SIZE) == 8 }
                    ?: cfgs.firstOrNull()
            }
            val base = intArrayOf(EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8, EGL10.EGL_RENDERABLE_TYPE, es3)
            pick(base + intArrayOf(recordable, 1, EGL10.EGL_NONE)) ?: pick(base + intArrayOf(EGL10.EGL_NONE))
                ?: error("No EGL config")
        }

        /**
         * 1.4.3: the preview's noise reduction is ours (Tom, 8 Dec: take over what the phone controls). Edge-aware,
         * 5×5 taps 1.5 px apart, in the camera's codes: colour noise is removed fully, luminance noise by [NR_LUMA]
         * (the film's grain replaces the rest). Range: [NR_SIG] × √(ISO/100) codes.
         */
        const val NR_SIG = 0.004f
        const val NR_LUMA = 0.6f
        fun nrSigmaFor(iso: Int): Float = if (iso <= 0) 0f else NR_SIG * kotlin.math.sqrt(iso / 100f)
        /** 1.5.198: the size the live picture is cleaned at: fitted into the view, never above the source's. */
        fun nrSize(srcW: Int, srcH: Int, viewW: Int, viewH: Int): Pair<Int, Int> =
            minOf(viewW.toFloat() / srcW, viewH.toFloat() / srcH).let { k ->
                if (viewW < 64 || viewH < 64 || k >= 1f) srcW to srcH else Math.round(srcW * k) to Math.round(srcH * k)
            }
        // 1.5.201: in half precision (distances in sigmas, sums of differences, so nothing is lost); positions stay in full.
        // 1.5.202 (Tom's battery test: still 184 mA): 5 samples across, then 5 down on that result, instead of 25 at once;
        // the second pass also reads the camera's own pixel, whose luminance keeps its share ([NR_LUMA]).
        private fun nrFs(first: Boolean) = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform highp samplerExternalOES uCam;
uniform highp sampler2D uPass;
uniform highp mat4 uTexMatrix;
uniform highp vec2 uTexel;
uniform highp float uSig;
uniform float uAmtY;
in highp vec2 vRaw;
out vec4 fragColor;
const vec3 LUM = vec3(0.2126, 0.7152, 0.0722);
void main() {
    highp vec2 q = (uTexMatrix * vec4(vRaw, 0.0, 1.0)).xy;
""" + (if (first) "    highp vec2 p = q, o = uTexMatrix[0].xy * uTexel.x * 1.5;\n" else "    highp vec2 p = vRaw, o = vec2(0.0, uTexel.y * 1.5);\n") + """    vec3 c = texture(SRC, p).rgb;
    float yc = dot(c, LUM);
    float ks = 0.70710678 / uSig;
    float wy = 1.0, dy = 0.0, wc = 1.0;
    vec3 sc = c - yc;
    for (int i = -2; i <= 2; i++) {
        if (i == 0) continue;
        vec3 s = texture(SRC, p + o * float(i)).rgb;
        float ys = dot(s, LUM);
        float d = ys - yc;
        float t = min(abs(d) * ks, 16.0);
        float w1 = exp(-float(i * i) / 2.88 - t * t);
        float w2 = exp(-0.25 * t * t);
        wy += w1; dy += w1 * d;
        wc += w2; sc += w2 * (s - ys);
    }
    float y = yc + dy / wy;
""".replace("SRC", if (first) "uCam" else "uPass") + (if (first) "" else "    y = mix(dot(texture(uCam, q).rgb, LUM), y, uAmtY);\n") + """    fragColor = vec4(clamp(vec3(y) + sc / wc, 0.0, 1.0), 1.0);
}"""
        /** 1.5.100: Develop's temporal share (≈ the last 6–7 frames where nothing moved). */
        const val DEV_TNR_K = 0.85f
        /**
         * 1.5.100: Develop's noise reduction: the spatial pass of [nrFs], then a running blend with the previous result.
         * Motion: 3×3 local means (2 texels apart) of the raw current frame vs. the previous result, in units of the
         * mean's noise (uNoise / 3): under 2 keeps [uK] of the previous, over 4.5 takes the new frame only.
         * Tried on SFN_20261217_112249 in numpy: frame-to-frame flicker 0.037 → 0.002, edges kept on a slow pan.
         */
        private val DEV_NR_FS = nrFs(false).replace("uniform float uAmtY;", "uniform float uAmtY;\nuniform highp sampler2D uPrev;\nuniform highp vec3 uNoise;\nuniform float uK;")
            .replace("    fragColor = vec4(clamp(vec3(y) + sc / wc, 0.0, 1.0), 1.0);\n}", DEV_TNR)
        // 1.5.212: local means over 3x3, two pixels apart, of this frame and the last result, in units of the mean's noise.
        private const val DEV_TNR = """    vec3 sp = clamp(vec3(y) + sc / wc, 0.0, 1.0);
    if (uK <= 0.0) { fragColor = vec4(sp, 1.0); return; }
    highp vec3 cm = vec3(0.0), pm = vec3(0.0);
    for (int j = -1; j <= 1; j++) for (int i = -1; i <= 1; i++) {
        highp vec2 a = vRaw + vec2(float(i), float(j)) * uTexel * 2.0;
        cm += texture(uCam, (uTexMatrix * vec4(a, 0.0, 1.0)).xy).rgb; pm += texture(uPrev, a).rgb;
    }
    highp vec3 d = abs(cm - pm) / 9.0 / max(uNoise / 3.0, vec3(1e-4));
    float m = max(d.r, max(d.g, d.b));
    float k = uK * (1.0 - smoothstep(2.0, 4.5, m));
    fragColor = vec4(mix(sp, texture(uPrev, vRaw).rgb, k), 1.0);
}"""
        const val TNR_ENABLED = false
        const val TNR_ISO_LO = 800
        const val TNR_ISO_HI = 3200
        /** 1.3.14: off. 1.3.13 ghosted badly in a dark room (absolute motion thresholds; dark scenes barely change). */
        const val TNR_MAX = 0f

        /**
         * 1.3.13: temporal noise reduction (preview only). Motion test on 5-tap local means of the camera codes: a change
         * under ~1.5 % keeps [uK] of the previous frame, over ~5 % takes the new frame only (no ghosting on movement).
         */
        private const val TNR_FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform highp samplerExternalOES uCam;
uniform mat4 uTexMatrix;
uniform sampler2D uPrev;
uniform float uK;
uniform int uMotion;
uniform vec2 uTexel;
in vec2 vRaw;
out vec4 fragColor;
vec3 cur(vec2 p) { return clamp(texture(uCam, (uTexMatrix * vec4(p, 0.0, 1.0)).xy).rgb, 0.0, 1.0); }
vec3 prv(vec2 p) { return texture(uPrev, p).rgb; }
void main() {
    vec3 c = cur(vRaw);
    if (uK <= 0.0) { fragColor = vec4(c, 1.0); return; }
    vec3 p = prv(vRaw);
    if (uMotion == 1) { fragColor = vec4(mix(c, p, uK), 1.0); return; }
    vec2 dx = vec2(uTexel.x * 1.5, 0.0), dy = vec2(0.0, uTexel.y * 1.5);
    vec3 cm = (c + cur(vRaw + dx) + cur(vRaw - dx) + cur(vRaw + dy) + cur(vRaw - dy)) * 0.2;
    vec3 pm = (p + prv(vRaw + dx) + prv(vRaw - dx) + prv(vRaw + dy) + prv(vRaw - dy)) * 0.2;
    vec3 d = abs(cm - pm);
    float m = max(d.r, max(d.g, d.b));
    float k = uK * (1.0 - smoothstep(0.015, 0.05, m));
    fragColor = vec4(mix(c, p, k), 1.0);
}"""

        private const val VS = """#version 300 es
in vec2 aPos;
in vec2 aTex;
out vec2 vRaw;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vRaw = aTex;
}"""

        // Mirrors Developer.processPixels: calibration → WB → halation → exposure → base LUT → protect → contrast → shadows/highlights → saturation → colour mix → vignette → (sharpen, approximate) → grain → strength.
        internal const val FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform highp samplerExternalOES uCam;
uniform highp sampler3D uLut;
uniform highp sampler3D uLut2;
uniform int uTwo;
uniform int uDevOn;
uniform float uPushLog;
const float MID_CODE = 7.0 / 13.0;
uniform vec3 uFog;
uniform vec4 uDev;
uniform int uBbOn;
uniform int uPfOn;
// 1.5.116: film edge effects (EdgeEffects): density grid pass, grid + tail, (sign x scale, mono, tail weight, mono gain).
uniform int uDirPass;
uniform int uDirOn;
uniform sampler2D uDirN;
uniform sampler2D uDirT;
uniform vec4 uDirP;
uniform float uGlare;
uniform vec3 uDirR;
const mat3 DIR_G = mat3(0.336, 0.353, 0.302, 0.154, 0.319, 0.353, 0.168, 0.226, 0.273); // EdgeEffects.G, columns = source layer
uniform vec3 uPfLo;
uniform vec3 uPfW;
uniform vec3 uPfK;
uniform vec3 uPfFix;
uniform vec3 uBbFloor;
uniform vec3 uBbW;
uniform vec2 uBb;
uniform sampler2D uAcc;
uniform int uTnr;
uniform vec3 uFloor;
uniform mat4 uTexMatrix;
uniform vec3 uWb;
uniform float uGain;
// 1.5.0: highlight compression in stops (AutoExposure.compress); 0 = off.
uniform float uComp;
uniform float uN;
uniform float uStrength;
uniform float uPhoneGain;
uniform float uGrain;
uniform float uHal;
uniform sampler2D uHalo;
uniform vec3 uHalTint;
uniform sampler2D uDiffA;
uniform sampler2D uDiffB;
uniform sampler2D uDiffC;
uniform sampler2D uDiffD;
uniform vec3 uDiff2;
// 1.5.72 diffusion filter (Diffuse / DiffMap): loss, near weight, far weight; all 0 = off.
uniform vec3 uDiff;
uniform int uDiffEnc;
// 1.5.181 film response (FilmResponse): amount (0 = off) and leaf infrared; what each layer takes of red, green, blue; of infrared.
uniform vec2 uResp;
uniform mat3 uRespM;
uniform vec3 uRespIr;
uniform float uRespSwing;
uniform float uSeed;
uniform float uAspect;
uniform int uBypass;
uniform int uNoDither;
uniform int uShowRaw;
uniform int uPhoneFx;
uniform float uContrast;
uniform float uSat;
uniform float uVib;
uniform vec2 uCurve;
uniform float uCalCurve[17];
uniform mat3 uCal;
uniform vec2 uProtect;
uniform float uMix[12];
uniform float uMixHue[12];
uniform int uMixOn;
uniform float uFade;
uniform int uToneOn;
uniform vec3 uToneS;
uniform vec3 uToneH;
uniform float uToneBal;
uniform float uVig;
uniform vec2 uSize;
uniform vec4 uGnd;
uniform vec3 uGndC;
uniform float uSharp;
uniform vec2 uSharpStep;
uniform float uGrainCell;
// 1.5.192: grain as the shrunk photo shows it (PreviewGrain): sizes and strengths of fine grain, clumps, colour.
uniform int uShrunk;
uniform highp sampler2D uNoise;
const float NOISE_SIZE = 512.0; // = NoiseTex.SIZE
// Triangular dither of +-1; from the tile in clips too since 1.5.209.
vec3 triTile(ivec2 a, ivec2 b) {
    ivec2 p = ivec2(gl_FragCoord.xy);
    return texelFetch(uNoise, (p + a) & 511, 0).rgb + texelFetch(uNoise, (p + b) & 511, 0).gba - 1.0;
}
uniform vec3 uGrainCells;
uniform vec3 uGrainAmps;
// 1.5.102: grain weight per layer (R, G, B) of the base stock (Look.grainLayerR…; Developer gl0…).
uniform vec3 uLayerGrain;
// 1.5.125: crystal grain's strength across density per layer (relative to mid-grey), 32 steps; uCrystal = 0: fast grain.
uniform int uCrystal;
uniform vec3 uCrystalCurve[32];
vec3 crystalAt(vec3 d) {
    vec3 p = clamp(d, 0.0, 1.0) * 31.0;
    ivec3 i = ivec3(min(floor(p), vec3(30.0)));
    vec3 t = p - vec3(i);
    return vec3(mix(uCrystalCurve[i.r].r, uCrystalCurve[i.r + 1].r, t.r),
                mix(uCrystalCurve[i.g].g, uCrystalCurve[i.g + 1].g, t.g),
                mix(uCrystalCurve[i.b].b, uCrystalCurve[i.b + 1].b, t.b));
}
uniform int uHl;
uniform float uClipN;
uniform float uDarkT;
const float CLIP_LO = 0.9;
const float COMP_TOP_LOG = -1.2344653; // log2(AutoExposure.COMP_TOP)
const float COMP_WIDTH = 2.5;       // = AutoExposure.COMP_WIDTH
uniform int uPeak;
uniform int uClip;
uniform vec2 uTexel;
in vec2 vRaw;
out vec4 fragColor;
const vec3 LUM = vec3(0.2126, 0.7152, 0.0722);
const float DITHER_IN = 1.0; // = Developer.DITHER_IN
// 1.1.8: triangular dither of ±1 step of 8 bits, independent per channel, so dark smooth gradients don't break
// into coloured bands when the screen (or the video encoder) rounds to 8 bits. Same as the photo's (Developer.dither).
vec3 dither(vec3 o) {
    return o + triTile(ivec2(0, 0), ivec2(171, 293)) / 255.0;
}
vec3 dec(vec3 c) { return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(0.04045, c)); }
uniform sampler2D uDec;
uniform int uDecOn;
// 1.3.6: undo the tone curve the camera reported for this frame (CamDecode): code → sRGB-encoded linear, per channel.
vec3 camSrgb(vec3 c) {
    if (uDecOn == 0) return c;
    vec3 u = (c * 255.0 + 0.5) / 256.0;
    return vec3(texture(uDec, vec2(u.r, 0.5)).r, texture(uDec, vec2(u.g, 0.5)).g, texture(uDec, vec2(u.b, 0.5)).b);
}
vec3 camLin(vec3 c) { return dec(camSrgb(c)); }
vec3 inDither(vec3 c) {
    if (uNoDither == 1) return c;
    return clamp(c + triTile(ivec2(89, 401), ivec2(347, 67)) * (DITHER_IN / 255.0), 0.0, 1.0);
}
float hueOf(vec3 c) {
    float mx = max(c.r, max(c.g, c.b));
    float mn = min(c.r, min(c.g, c.b));
    float d = mx - mn;
    if (d < 1e-4) return -1.0;
    float h;
    if (mx == c.r) { h = (c.g - c.b) / d; if (h < 0.0) h += 6.0; }
    else if (mx == c.g) h = (c.b - c.r) / d + 2.0;
    else h = (c.r - c.g) / d + 4.0;
    return h * 60.0;
}
vec3 enc(vec3 l) { return mix(l * 12.92, 1.055 * pow(l, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, l)); }
// 1.3.9: LUT input = log2 of scene light, mid-grey 0.18, -7 … +6 stops, linear toe to black below -6 (Lut.encodeIn).
const float TOE_LIN = 0.0028125; // 0.18 * 2^-6
vec3 lutIn(vec3 l) {
    vec3 lg = clamp((log2(max(l, vec3(TOE_LIN)) / 0.18) + 7.0) / 13.0, 0.0, 1.0);
    vec3 toe = max(l, vec3(0.0)) / TOE_LIN / 13.0;
    return mix(toe, lg, step(TOE_LIN, l));
}
// 1.3.9: film looks: fade towards white near the phone's clip and stretch its white one stop up (Developer.highlights).
vec3 hl(vec3 x) {
    float m = max(x.r, max(x.g, x.b));
    if (m <= 0.6) return x;
    float t = clamp((m - 0.85) / 0.15, 0.0, 1.0);
    float w = t * t * (3.0 - 2.0 * t);
    float d = m - 0.6;
    return mix(x, vec3(m), w * w) * ((m + 6.25 * d * d) / m);
}
// 1.3.13: at high ISO the camera codes come from the temporally blended copy (same orientation as vRaw).
vec3 camRaw(vec2 p) {
    if (uTnr == 1) return clamp(texture(uAcc, p).rgb, 0.0, 1.0);
    return clamp(texture(uCam, (uTexMatrix * vec4(p, 0.0, 1.0)).xy).rgb, 0.0, 1.0);
}
vec3 cam(vec2 p) { return camSrgb(camRaw(p)); }
vec3 contrastFn(vec3 v, float k) {
    v = clamp(v, 0.0, 1.0);
    if (k > 0.0) { vec3 s = v * v * (3.0 - 2.0 * v); return v + (s - v) * k; }
    vec3 inv = 0.5 - sin(asin(1.0 - 2.0 * v) / 3.0);
    return v + (inv - v) * (-k);
}
float camLuma(vec2 p) { return dot(cam(p), LUM); }
vec3 printOf(vec3 d) { return texture(uLut2, (clamp(d, 0.0, 1.0) * (uN - 1.0) + 0.5) / uN).rgb; }
// 1.3.13: grain in the negative's density (between the two LUTs), sized from the print's local slope so the picture's
// grain is about even across tones and fades where the print saturates. Same rule as LookProcessor (Look.GRAIN_T).
// uGrain = grain × GRAIN_T here. uShrunk: the photo viewfinder (PreviewGrain); otherwise one grain cell per pixel (clips).
// The grid moves every frame, so it can't show as a pattern.
vec2 grainAt() { return gl_FragCoord.xy + vec2(fract(uSeed * 7.31), fract(uSeed * 3.77)) * 32.0; }
vec3 shrunkGrain(vec2 p) {
    // 1.5.201: value noise read from the tile (NoiseTex), shifted anew every frame.
    vec2 o = vec2(fract(uSeed * 7.31), fract(uSeed * 3.77));
    float n = uGrainAmps.x * (texture(uNoise, p / (uGrainCells.x * NOISE_SIZE) + o).r - 0.5);
    if (uGrainAmps.y > 0.0) n += uGrainAmps.y * (texture(uNoise, p / (uGrainCells.y * NOISE_SIZE) + o.yx + 0.29).g - 0.5);
    return vec3(n) + uGrainAmps.z * (texture(uNoise, p / (uGrainCells.z * NOISE_SIZE) + o + 0.53).rgb - 0.5);
}
// 1.5.209: a clip's grain, one cell per pixel, from the tile as well: independent values per cell (r; gba for colour).
ivec2 clipCell() { return ivec2(floor(gl_FragCoord.xy / uGrainCell)); }
vec4 clipNoise(ivec2 q) {
    return texelFetch(uNoise, (q + ivec2(fract(uSeed * 7.31) * NOISE_SIZE, fract(uSeed * 3.77) * NOISE_SIZE)) & 511, 0) - 0.5;
}
vec3 filmGrain(vec3 d) {
    float y0 = dot(printOf(d), LUM);
    float y1 = dot(printOf(d + 0.01), LUM);
    float slope = max(abs(y1 - y0) / 0.01, 0.5);
    // Unit variance: per-cell hash 0.289, clump octave 0.6 × 0.192, colour 0.35 × 0.289, in quadrature.
    vec3 k = uCrystal == 1 ? crystalAt(d) : vec3(1.0);
    if (uShrunk == 1) return d + uGrain / slope * uLayerGrain * k * shrunkGrain(grainAt());
    float sig = uGrain / slope / 0.3266;
    ivec2 q = clipCell();
    vec4 h = clipNoise(q);
    float n = h.r + 0.6 * (texture(uNoise, vec2(q) / (2.3 * NOISE_SIZE) + vec2(fract(uSeed * 5.17), fract(uSeed * 9.43))).g - 0.5);
    return d + sig * uLayerGrain * k * (vec3(n) + 0.35 * h.gba);
}
// Preview-only aids: focus peaking (Sobel on the camera's luma) and clipping stripes. Never in photos.
vec3 aids(vec3 o) {
    if (uPeak == 1) {
        float tl = camLuma(vRaw + vec2(-uTexel.x, -uTexel.y));
        float tc = camLuma(vRaw + vec2(0.0, -uTexel.y));
        float tr = camLuma(vRaw + vec2(uTexel.x, -uTexel.y));
        float ml = camLuma(vRaw + vec2(-uTexel.x, 0.0));
        float mr = camLuma(vRaw + vec2(uTexel.x, 0.0));
        float bl = camLuma(vRaw + vec2(-uTexel.x, uTexel.y));
        float bc = camLuma(vRaw + vec2(0.0, uTexel.y));
        float br = camLuma(vRaw + vec2(uTexel.x, uTexel.y));
        float sx = (tr + 2.0 * mr + br) - (tl + 2.0 * ml + bl);
        float sy = (bl + 2.0 * bc + br) - (tl + 2.0 * tc + tr);
        float edge = smoothstep(0.25, 0.35, sqrt(sx * sx + sy * sy));
        o = mix(o, vec3(1.0, 0.231, 0.420), edge);
    }
    if (uClip == 1 && max(o.r, max(o.g, o.b)) >= 0.98) {
        float stripe = mod(floor((gl_FragCoord.x + gl_FragCoord.y) / 6.0), 2.0);
        o = vec3(mix(0.04, 0.96, stripe));
    }
    return o;
}
// 1.5.48 graduated ND (Gnd.factor): u right, v down in the shown frame.
float gndF() {
    float gd = (vRaw.x - uGndC.x) * uGndC.z * uGnd.x + ((1.0 - vRaw.y) - uGndC.y) * uGnd.y;
    return exp2(-uGnd.z * smoothstep(-uGnd.w, uGnd.w, gd));
}
// 1.5.72: bloom / mist filter on the scene light (DiffMap.apply); 1.5.74: both may be on.
vec3 diffMix(vec3 l) {
    vec3 da = texture(uDiffA, vRaw).rgb; vec3 db = texture(uDiffB, vRaw).rgb;
    vec3 dc = texture(uDiffC, vRaw).rgb; vec3 dd = texture(uDiffD, vRaw).rgb;
    if (uDiffEnc == 1) { da = 16.0 * da * da; db = 16.0 * db * db; dc = 16.0 * dc * dc; dd = 16.0 * dd * dd; }
    return l * (1.0 - uDiff.x - uDiff2.x) + uDiff.y * da + uDiff.z * db + uDiff2.y * dc + uDiff2.z * dd;
}
// 1.5.181: FilmResponse.apply (infrared estimated from the colour).
vec3 respMix(vec3 l) {
    vec3 x = max(l, vec3(0.0));
    float leaf = smoothstep(0.08, 0.42, min(x.g - 0.88 * x.r, 0.8 * (x.g - x.b)) / (x.g + 0.004));
    float ir = max(1.25 * x.r - 0.25 * x.b, 0.1 * x.r) + uResp.y * leaf * x.g;
    vec3 m = uRespM * x + uRespIr * ir;
    // 1.5.187: FilmResponse.lean.
    if (uRespSwing > 0.0) {
        float d = (log2((m.r + 0.004) / (m.g + 0.004)) - 0.25) / 1.2;
        float t = smoothstep(-4.0, 1.0, log2((0.2126 * m.r + 0.7152 * m.g + 0.004) / 0.18));
        float k = exp2(0.5 * uRespSwing * (1.0 + 0.5 * (1.0 - t)) * 1.2 * d / sqrt(1.0 + d * d));
        m.r *= k; m.g /= k;
    }
    return mix(l, m, uResp.x);
}
// 1.5.167: the filters on the phone's own picture (PhoneFilters: expand, filter, compress).
vec3 phoneFx(vec3 x) {
    float m = max(x.r, max(x.g, x.b));
    if (m > 0.6) x *= (m + 6.25 * (m - 0.6) * (m - 0.6)) / m;
    if (uGnd.z > 0.0) x *= gndF();
    if (uDiff.x + uDiff.y + uDiff.z > 0.0) x = diffMix(x);
    if (uResp.x > 0.0) x = respMix(x);
    m = max(x.r, max(x.g, x.b));
    if (m > 0.6) x *= (0.6 + (sqrt(1.0 + 25.0 * (m - 0.6)) - 1.0) / 12.5) / m;
    return clamp(x, 0.0, 1.0);
}
void main() {
    vec3 raw = camRaw(vRaw);
    vec3 c = camSrgb(raw);
    // 1.3.4 diagnostics: the camera's own codes, untouched (log curve or sRGB as delivered).
    if (uShowRaw == 1) { fragColor = vec4(raw, 1.0); return; }
    if (uBypass == 1) { fragColor = vec4(aids(c), 1.0); return; }
    float xi = clamp(dot(c, LUM), 0.0, 1.0) * 16.0;
    int i0 = min(int(xi), 15);
    float cg = mix(uCalCurve[i0], uCalCurve[i0 + 1], xi - float(i0));
    // 1.3.0: the camera frame is 8 bits; once the exposure gain stretches dark levels, its steps showed as blotches
    // and bands even with No look. Dithered by one step before decoding, exactly like the photo (Developer.decodeDithered).
    // 1.3.3: dithered in the camera's own code steps, then decoded with its curve.
    vec3 cl = camLin(inDither(raw));
    // 1.4.2: no colour in the noise-only darks (Look.darkChroma).
    if (uDarkT > 0.0) { float yd = dot(cl, LUM); cl = mix(vec3(yd), cl, smoothstep(0.25 * uDarkT, uDarkT, yd)); }
    // 1.3.18: where the camera clipped there is no colour left; the WB gains tinted that white cyan under lamps.
    // Near clip the gains fade to their neutral (luminance) mean (Developer.LookProcessor.shade, same rule: the
    // camera's own level, before the highlight stretch and without the dither).
    float cw = 0.0;
    if (uClipN > 0.0) { vec3 c0 = dec(c); cw = smoothstep(CLIP_LO, 1.0, max(c0.r, max(c0.g, c0.b))) * uClipN; }
    if (uHl == 1) cl = hl(cl);
    vec3 lin = max(uCal * (cl * cg) - uFloor, 0.0) * mix(uWb, vec3(dot(uWb, LUM)), cw);
    if (uGnd.z > 0.0) {
        lin *= gndF();
    }
    if (uDiff.x + uDiff.y + uDiff.z > 0.0) lin = diffMix(lin); // before halation
    if (uResp.x > 0.0) lin = respMix(lin);
    if (uHal > 0.001) {
        // 1.5.79: one map per film layer, each with its own spread and share (Look.halTint).
        vec3 h = texture(uHalo, vRaw).rgb * 4.0;
        lin += uHal * h * uHalTint;
    }
    if (uComp > 0.0) {
        // Lift everything by uComp stops, roll the luminance off under the protected level (AutoExposure.compRoll).
        lin *= exp2(uComp);
        float cu = log2(max(dot(lin, LUM), 1e-6));
        float ctop = COMP_TOP_LOG + uComp;
        float cwid = max(COMP_WIDTH, 2.0 * uComp);
        lin *= exp2(-uComp * smoothstep(ctop - cwid, ctop, cu));
    }
    vec3 e = lutIn(lin * uGain);
    // 1.4.3: push/pull on a one-stage stock (Double-X): contrast of the log exposure around mid-grey (Look.pushLog).
    if (uPushLog != 1.0 && uTwo == 0) e = clamp(MID_CODE + (e - MID_CODE) * uPushLog, 0.0, 1.0);
    vec3 f = texture(uLut, (e * (uN - 1.0) + 0.5) / uN).rgb;
    // 1.3.11: two-stage film: the negative gives density, the print (or scan) stage turns it into the picture.
    if (uTwo == 1) {
        // 1.4.0: development (push/pull) and print filtration, in density (Lut.develop).
        if (uDevOn == 1) f = clamp(uFog + (f - uFog) * uDev.x + uDev.yzw, 0.0, 1.0);
        if (uDirPass == 1) { fragColor = vec4(f, 1.0); return; }
        if (uDirOn == 1) {
            // 1.5.116: what the neighbours' inhibitor differs from this pixel's own comes off the log exposure; develop again.
            vec3 dx = (mix(texture(uDirN, vRaw).rgb, texture(uDirT, vRaw).rgb, uDirP.z) - f) * uDirR;
            vec3 ds = uDirP.y > 0.5 ? vec3(uDirP.w * (dx.r + dx.g + dx.b) / 3.0) : DIR_G * dx;
            e = clamp(e - uDirP.x * ds, 0.0, 1.0);
            f = texture(uLut, (e * (uN - 1.0) + 0.5) / uN).rgb;
            if (uDevOn == 1) f = clamp(uFog + (f - uFog) * uDev.x + uDev.yzw, 0.0, 1.0);
        }
        // 1.5.83: bleach bypass: neutral silver density with the dyes, mid-grey's silver taken off (Lut.applyBleach).
        if (uBbOn == 1) {
            vec3 bbD = max(f - uBbFloor, 0.0) * uBbW;
            float bbS = uBb.x * (bbD.r + bbD.g + bbD.b) / 3.0 - uBb.y;
            f = clamp(f + bbS / uBbW, 0.0, 1.0);
        }
        // 1.5.115: paper preflash: an even flash added to the light through the negative (Lut.applyPreflash).
        if (uPfOn == 1) {
            vec3 pfD = uPfLo + f * uPfW;
            vec3 pfD2 = -log(exp(-pfD * 2.302585) + uPfK) / 2.302585;
            f = clamp((pfD2 - uPfLo) / uPfW + uPfFix, 0.0, 1.0);
        }
        if (uGrain > 0.0005) f = filmGrain(f);
        f = printOf(f);
        // 1.5.116: scanner / enlarger glare: even stray light over the print or scan (Look.applyGlare).
        if (uGlare > 0.0) f = enc(dec(clamp(f, 0.0, 1.0)) * (1.0 - uGlare) + uGlare);
    }
    if (uProtect.x != 0.0) {
        // 1.4.4: lift above the film's black that restores mid-grey after protection (Lut.protect, Look.applyProtect).
        f = clamp(f, 0.0, 1.0);
        vec3 pt = clamp((f - uProtect.y) / (1.0 - uProtect.y), 0.0, 1.0);
        pt = uProtect.y + (1.0 - uProtect.y) * pt * (1.0 + uProtect.x) / (1.0 + uProtect.x * pt);
        f = mix(f, pt, step(uProtect.y, f));
    }
    if (uContrast != 0.0) f = contrastFn(f, uContrast);
    if (uCurve != vec2(0.0)) {
        vec3 u = 1.0 - f;
        f = clamp(f + uCurve.x * f * u * u * u + uCurve.y * f * f * f * u, 0.0, 1.0);
    }
    if (uFade > 0.0) f = uFade + (1.0 - uFade) * clamp(f, 0.0, 1.0);
    if (uSat != 1.0) { float fy = dot(f, LUM); f = clamp(fy + (f - fy) * uSat, 0.0, 1.0); }
    if (uVib != 0.0) { float vc = clamp(max(f.r, max(f.g, f.b)) - min(f.r, min(f.g, f.b)), 0.0, 1.0); float vy = dot(f, LUM); f = clamp(vy + (f - vy) * (1.0 + uVib * (1.0 - vc) * (1.0 - vc)), 0.0, 1.0); }
    if (uMixOn == 1) {
        float hu = hueOf(f);
        if (hu >= 0.0) {
            float p = hu / 30.0;
            int m0 = int(p) % 12;
            int m1 = (m0 + 1) % 12;
            float t = fract(p);
            float mxK = 1.0 + (uMix[m0] * (1.0 - t) + uMix[m1] * t) * 0.6;
            float mxAng = (uMixHue[m0] * (1.0 - t) + uMixHue[m1] * t) * 0.5235988;
            float mxCa = cos(mxAng);
            float mxSa = sin(mxAng);
            float mxY = dot(f, LUM);
            float mxCb = (f.b - mxY) / 1.8556 * mxK;
            float mxCr = (f.r - mxY) / 1.5748 * mxK;
            float mxR = mxY + 1.5748 * (mxCb * mxSa + mxCr * mxCa);
            float mxB = mxY + 1.8556 * (mxCb * mxCa - mxCr * mxSa);
            float mxG = (mxY - 0.2126 * mxR - 0.0722 * mxB) / 0.7152;
            f = clamp(vec3(mxR, mxG, mxB), 0.0, 1.0);
        }
    }
    if (uToneOn == 1) {
        float tnY = dot(f, LUM);
        float tnT = clamp(tnY + uToneBal * 0.1, 0.0, 1.0);
        float tnWh = tnT * tnT * (3.0 - 2.0 * tnT);
        float tnWs = 1.0 - tnWh;
        float tnKs = tnWs * uToneS.z * 0.12;
        float tnKh = tnWh * uToneH.z * 0.12;
        float tnCb = (f.b - tnY) / 1.8556 + tnKs * uToneS.x + tnKh * uToneH.x;
        float tnCr = (f.r - tnY) / 1.5748 + tnKs * uToneS.y + tnKh * uToneH.y;
        float tnR = tnY + 1.5748 * tnCr;
        float tnB = tnY + 1.8556 * tnCb;
        float tnG = (tnY - 0.2126 * tnR - 0.0722 * tnB) / 0.7152;
        f = clamp(vec3(tnR, tnG, tnB), 0.0, 1.0);
    }
    if (uVig != 0.0) {
        // Pixel centres, normalised like the photo's (LookProcessor: corner pixel centre = 1).
        vec2 d = (vRaw - 0.5) * uSize;
        vec2 hc = max(uSize - 1.0, vec2(1.0)) * 0.5;
        float r2 = dot(d, d) / dot(hc, hc);
        f *= 1.0 - uVig * 0.6 * r2 * r2;
    }
    if (uSharp > 0.0) {
        float yc = dot(c, LUM);
        // 1.5.209: the neighbours' mean goes through the camera's curve once, not each of them.
        float yb = dot(camSrgb(0.25 * (camRaw(vRaw + vec2(uSharpStep.x, 0.0)) + camRaw(vRaw - vec2(uSharpStep.x, 0.0))
                                     + camRaw(vRaw + vec2(0.0, uSharpStep.y)) + camRaw(vRaw - vec2(0.0, uSharpStep.y)))), LUM);
        float dd = yc - yb;
        float ramp = clamp((abs(dd) - 0.0059) / 0.0059, 0.0, 1.0);
        f += vec3(dd * uSharp * ramp);
    }
    if (uGrain > 0.0005 && uTwo == 0) {
        float y = clamp(dot(f, LUM), 0.0, 1.0);
        float w = (0.15 + 3.4 * y * (1.0 - y)) * uGrain;
        if (uShrunk == 1) f += w * shrunkGrain(grainAt());
        else {
            vec4 h = clipNoise(clipCell());
            f += w * (vec3(h.r * 0.8) + h.gba * 0.35);
        }
    }
    // 1.5.149: manual exposure on the phone's own picture (strength 0).
    if (uPhoneGain != 1.0) c = enc(clamp(dec(c) * uPhoneGain, 0.0, 1.0));
    if (uPhoneFx == 1) c = enc(phoneFx(dec(clamp(c, 0.0, 1.0))));
    // 1.5.152: at strength 0 the film side isn't mixed in at all (0 x an invalid value would still be black).
    fragColor = vec4(aids(dither(uStrength > 0.0 ? mix(c, clamp(f, 0.0, 1.0), uStrength) : c)), 1.0);
}"""

        private fun floatBuf(vararg v: Float): FloatBuffer =
            ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(v); position(0)
            }

        private fun compile(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) error("Shader compile failed: " + GLES30.glGetShaderInfoLog(s))
            return s
        }

        private fun buildProgram(vs: String, fs: String): Int {
            val p = GLES30.glCreateProgram()
            GLES30.glAttachShader(p, compile(GLES30.GL_VERTEX_SHADER, vs))
            GLES30.glAttachShader(p, compile(GLES30.GL_FRAGMENT_SHADER, fs))
            GLES30.glLinkProgram(p)
            val ok = IntArray(1)
            GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) error("Program link failed: " + GLES30.glGetProgramInfoLog(p))
            return p
        }
    }
}
