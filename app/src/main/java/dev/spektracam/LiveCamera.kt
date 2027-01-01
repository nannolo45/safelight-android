package dev.spektracam

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.opengl.GLSurfaceView
import androidx.core.content.ContextCompat

/**
 * 1.5.8: the camera, live, inside the Lab (Tom: "have the preview be a live preview from the camera"). The same
 * renderer, own exposure, own white balance and calibration as the shoot screen, drawing the look being edited;
 * no capture, no video, back camera. The Lab shows it in place of the photo while its source is "Live".
 */
class LiveCamera(private val a: Activity) : CameraController.Listener {
    val view = GLSurfaceView(a)
    private val camera = CameraController(a, this)
    val renderer = FilmRenderer(view) { st -> texture = st; start() }
    private var texture: SurfaceTexture? = null
    private var running = false
    private var loadedLut: Lut? = null
    private var loadedA: Lut? = null

    init {
        view.setEGLContextClientVersion(3)
        view.setEGLConfigChooser(FilmRenderer.configChooser())
        view.preserveEGLContextOnPause = true
        view.setRenderer(renderer)
        view.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        renderer.onMeter = { camera.onBrightness(it) }
        renderer.onHighlights = { clipped, bright -> camera.onHighlights(clipped, bright) }
        camera.frameSink = { ts, e, log -> renderer.noteFrame(ts, e, log); renderer.frameIso = camera.frameIso }
        renderer.onFilmGain = { g, e -> camera.onFilmGain(g, e) }
        renderer.onWbCast = { ab, gm -> camera.onWbCast(ab, gm); renderer.ownWb = camera.ownWb }
        camera.highlightGuard = true
        val p = a.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
        renderer.meterMode = p.getString("metering", "average") ?: "average"
    }

    fun hasPermission() = ContextCompat.checkSelfPermission(a, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun resume() { if (running) return; running = true; view.onResume(); start() }
    fun pause() { if (!running) return; running = false; matcher.save(); camera.close(); view.onPause() }
    fun release() { running = false; matcher.release(); camera.release() }

    /** The look being edited (with the global adjustments: Recipe.toLook). */
    fun show(look: Look, lut: Lut) {
        if (lut !== loadedLut) { loadedLut = lut; renderer.setLut(lut) }
        renderer.look = look
        view.requestRender()
    }

    /** Side A of the split ([look] null = none); [lut] is A's LUT. */
    fun showA(look: Look?, lut: Lut?) {
        if (look == null || lut == null) { renderer.splitLook = null } else {
            if (lut !== loadedA) { loadedA = lut; renderer.setSplitLut(lut) }
            renderer.splitLook = look
        }
        view.requestRender()
    }

    private fun start() {
        val st = texture ?: return
        if (!running || !hasPermission()) return
        camera.neutral = true
        a.runOnUiThread { if (running) camera.open(false, st, a.getSharedPreferences("spektracam", Context.MODE_PRIVATE).getBoolean("useRaw", true), null) }
    }

    override fun onPreviewSize(width: Int, height: Int) = renderer.setBufferSize(width, height)
    override fun onRawViewfinder(on: Boolean) { renderer.rawInput = on; matcher.open(!on && camera.matching, true, false, null) }
    private val matcher by lazy { ViewMatcher(a.getSharedPreferences("spektracam", Context.MODE_PRIVATE), renderer, camera) }
    override fun onOpened(info: CameraController.Info) {
        val p = a.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
        renderer.calibration = Calibration.parse(p.getString("caln8_back", null))
        view.requestRender()
    }
    override fun onMetered(exposureNs: Long, iso: Int) {
        renderer.sceneEv = AutoExposure.sceneEv(exposureNs, iso, camera.fNumber) + camera.compEv
        renderer.ownNr = true
        camera.ownPreviewNr = renderer.nrWorking
    }
    override fun onPreviewGain(gain: Float) { renderer.previewGain = gain; view.requestRender() }
    override fun onShot(shot: CameraController.Shot) {}
    override fun onError(message: String) { a.runOnUiThread { Tr.toast(a, message, android.widget.Toast.LENGTH_SHORT).show() } }
    override fun onNeutralStatus(requested: Boolean, honoured: Boolean, detail: String) {}
}

/** 1.5.8: the divider over the Lab's live split (the renderer draws the two sides; this draws the line and takes drags). */
class LiveSplitOverlay(context: Context, private val renderer: FilmRenderer) : android.view.View(context) {
    private val line = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = Ui.PAPER; strokeWidth = Ui.dp(context, 2f).toFloat() }
    private val knob = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = Ui.PAPER }
    var active = false
        set(v) { field = v; invalidate() }
    init { contentDescription = "Before and after. Drag to move the divider."; renderer.onPreviewRect = { postInvalidate() } }

    override fun onDraw(c: android.graphics.Canvas) {
        if (!active) return
        val r = renderer.previewRect
        if (r[2] <= 0) { postInvalidateDelayed(100); return }
        val x = r[0] + r[2] * renderer.splitAt
        c.drawLine(x, r[1].toFloat(), x, (r[1] + r[3]).toFloat(), line)
        c.drawCircle(x, r[1] + r[3] / 2f, Ui.dp(context, 9f).toFloat(), knob)
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        if (!active) return false
        val r = renderer.previewRect
        if (r[2] <= 0) return false
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                renderer.splitAt = ((e.x - r[0]) / r[2]).coerceIn(0f, 1f)
                invalidate()
            }
        }
        return true
    }
}
