package dev.spektracam

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.View
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Drawn over the preview (not clickable): crop mask, grid, level, histogram, metering zone,
 * focus frame, self-timer count and status badges. Everything stays inside [previewRect].
 */
class OverlayView(context: Context) : View(context) {
    /** Where the preview image sits in this view: x, y, w, h (from the renderer). */
    var previewRect: () -> IntArray = { IntArray(4) }

    var frameRatio = Frames.ratioOf("4:3"); set(v) { field = v; invalidate() }
    var grid = "off"; set(v) { field = v; invalidate() }
    var gridMirror = false; set(v) { field = v; invalidate() }
    var meteringMode = "average"; set(v) { field = v; invalidate() }
    var spotU = 0.5f; var spotV = 0.5f
    var focusU = 0.5f; var focusV = 0.5f
    /** Focus frame: drawn where autofocus is targeting (hidden in manual focus); accent colour while AE or AF is locked. */
    var showFocus = true; set(v) { field = v; invalidate() }
    var locked = false; set(v) { field = v; invalidate() }
    /** Detected faces (thin frames), and the face or eye autofocus follows (u0, v0, u1, v1); null = the plain focus frame. */
    var faces: List<FloatArray> = emptyList(); set(v) { field = v; invalidate() }
    var track: FloatArray? = null; set(v) { field = v; invalidate() }
    var trackEye = false; set(v) { field = v; invalidate() }
    var countdown = 0; set(v) { field = v; invalidate() }
    /** 1.5.29: the phone held sideways: badges, histogram, recording time and countdown turn upright (degrees, clockwise). */
    var uiRotation = 0; set(v) { if (v != field) { field = v; invalidate() } }
    /** Recording time ("00:42") with a red dot at the bottom of the frame; null when not recording. */
    var recText: String? = null; set(v) { if (v != field) { field = v; invalidate() } }
    var showClipping = false; set(v) { field = v; invalidate() }
    /** Chip text and whether it is drawn in the accent colour. */
    var badges: List<Pair<String, Boolean>> = emptyList(); set(v) { field = v; invalidate() }
    /** 1.5.33: with the phone sideways the look's name is shown here, upright, above the badges. */
    var lookTitle: String? = null; set(v) { if (v != field) { field = v; invalidate() } }

    var levelOn = false; set(v) { field = v; updateSensor() }
    /** Focus frame size (Settings › Display › Focus point size). */
    var afScale = 1f; set(v) { field = v; invalidate() }
    var resumed = false; set(v) { field = v; updateSensor() }

    private var bins: FloatArray? = null
    private var tilt = Float.NaN

    private val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private var listening = false
    private var lastNs = 0L
    private var isLevel = false
    private var drawnTilt = Float.NaN
    private var drawnLevel = false
    /** Shown angle: changes in 0.1° steps only when the smoothed angle has moved 0.15° away, so the number doesn't flicker. */
    private var shown = Float.NaN
    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val ax = e.values[0]; val ay = e.values[1]
            if (hypot(ax, ay) < 2f) { if (!tilt.isNaN()) postInvalidateOnAnimation(); tilt = Float.NaN; shown = Float.NaN; drawnTilt = Float.NaN; return } // lying flat: no horizon
            var t = Math.toDegrees(atan2(ax.toDouble(), ay.toDouble())).toFloat()
            t -= (t / 90f).roundToInt() * 90f // upright or sideways: tilt from the nearest edge
            // Low-pass with a ~0.15 s time constant, whatever the sensor rate.
            val dt = if (lastNs == 0L) 1f else ((e.timestamp - lastNs) / 1e9f).coerceIn(0f, 0.5f)
            lastNs = e.timestamp
            val k = dt / (0.15f + dt)
            tilt = if (tilt.isNaN() || abs(t - tilt) > 45f) t else tilt + k * (t - tilt)
            if (shown.isNaN() || abs(tilt - shown) > 0.15f) shown = (tilt * 10f).roundToInt() / 10f
            isLevel = if (isLevel) abs(tilt) < 0.8f else abs(tilt) < 0.4f
            // 1.5.194: a still phone redraws nothing (it was redrawn ~50 times a second).
            if (drawnTilt.isNaN() || abs(tilt - drawnTilt) > 0.05f || isLevel != drawnLevel) { drawnTilt = tilt; drawnLevel = isLevel; postInvalidateOnAnimation() }
        }
        override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}
    }

    fun setHistogram(b: FloatArray?) { bins = b; invalidate() }

    private fun updateSensor() {
        val want = levelOn && resumed
        if (want && !listening) {
            // Gravity (fused, no hand shake) when the phone has it, else the accelerometer; ~50 updates a second.
            val s = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            lastNs = 0L
            listening = s != null && sensors.registerListener(sensorListener, s, SensorManager.SENSOR_DELAY_GAME)
        } else if (!want && listening) {
            sensors.unregisterListener(sensorListener); listening = false; tilt = Float.NaN
        }
        invalidate()
    }

    override fun onDetachedFromWindow() {
        if (listening) { sensors.unregisterListener(sensorListener); listening = false }
        super.onDetachedFromWindow()
    }

    private fun dp(v: Float) = Ui.dp(context, v).toFloat()

    /** 1.5.45: multiple-exposure ghost (upright to the screen, the preview's shape) and its opacity. */
    var ghost: android.graphics.Bitmap? = null
        set(v) { field = v; invalidate() }
    var ghostAlpha = 0.45f
    /** 1.5.48: graduated ND line to draw (null = none). */
    var gnd: Gnd? = null
        set(v) { field = v; invalidate() }

    /** Graduated ND handles in view pixels: centre, rotate handle, unit normal (towards the dark side). */
    fun gndGeometry(g: Gnd): FloatArray {
        val pr = previewRect()
        val w = pr[2].toFloat(); val h = pr[3].toFloat()
        val cx = pr[0] + g.cu * w; val cy = pr[1] + g.cv * h
        val tx = -g.ny; val ty = g.nx
        val r = minOf(w, h) * 0.36f
        return floatArrayOf(cx, cy, cx + tx * r, cy + ty * r, g.nx, g.ny, h)
    }

    private fun drawGnd(canvas: Canvas, full: RectF) {
        val g = gnd ?: return
        val geo = gndGeometry(g)
        val cx = geo[0]; val cy = geo[1]; val nx = geo[4]; val ny = geo[5]; val h = geo[6]
        val tx = -ny; val ty = nx
        val len = full.width() + full.height()
        canvas.save()
        canvas.clipRect(full)
        stroke.pathEffect = null
        stroke.strokeWidth = dp(1.5f)
        stroke.color = (Ui.ACCENT and 0xFFFFFF) or 0xE6000000.toInt()
        canvas.drawLine(cx - tx * len, cy - ty * len, cx + tx * len, cy + ty * len, stroke)
        // The fade's edges.
        val off = g.half * h
        if (off > dp(3f)) {
            stroke.strokeWidth = dp(1f)
            stroke.color = (Ui.PAPER and 0xFFFFFF) or 0x66000000
            stroke.pathEffect = android.graphics.DashPathEffect(floatArrayOf(dp(6f), dp(5f)), 0f)
            for (s in floatArrayOf(-1f, 1f)) {
                val ox = nx * off * s; val oy = ny * off * s
                canvas.drawLine(cx + ox - tx * len, cy + oy - ty * len, cx + ox + tx * len, cy + oy + ty * len, stroke)
            }
            stroke.pathEffect = null
        }
        // Centre (drag to move) and the round handle (drag to turn).
        fill.color = Ui.ACCENT
        canvas.drawCircle(cx, cy, dp(7f), fill)
        stroke.strokeWidth = dp(2f); stroke.color = Ui.ACCENT
        canvas.drawCircle(geo[2], geo[3], dp(11f), stroke)
        fill.color = (Ui.INK and 0xFFFFFF) or 0x99000000.toInt()
        canvas.drawCircle(geo[2], geo[3], dp(9f), fill)
        // How much the dark side is cut.
        text.textSize = dp(12f); text.color = Ui.PAPER
        val lx = cx + nx * (off + dp(22f)); val ly = cy + ny * (off + dp(22f))
        canvas.drawText("−" + (if (g.stops % 1f == 0f) "${g.stops.toInt()}" else "${g.stops}") + " EV", lx, ly + dp(4f), text)
        canvas.restore()
        stroke.strokeWidth = dp(1f)
    }
    private val ghostPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1f) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Ui.condensed; textAlign = Paint.Align.CENTER }

    override fun onDraw(canvas: Canvas) {
        val pr = previewRect()
        if (pr[2] <= 0 || pr[3] <= 0) return
        // 1.5.45: multiple exposure — the frames taken so far, faint over the live preview.
        ghost?.let { g -> if (!g.isRecycled) { ghostPaint.alpha = (ghostAlpha * 255).toInt().coerceIn(0, 255); canvas.drawBitmap(g, null, RectF(pr[0].toFloat(), pr[1].toFloat(), (pr[0] + pr[2]).toFloat(), (pr[1] + pr[3]).toFloat()), ghostPaint) } }
        val c = Frames.cropRect(pr[2], pr[3], frameRatio)
        val crop = RectF(pr[0] + c[0].toFloat(), pr[1] + c[1].toFloat(), pr[0] + c[0] + c[2].toFloat(), pr[1] + c[1] + c[3].toFloat())
        val full = RectF(pr[0].toFloat(), pr[1].toFloat(), (pr[0] + pr[2]).toFloat(), (pr[1] + pr[3]).toFloat())

        if (crop.width() < full.width() - 1 || crop.height() < full.height() - 1) {
            fill.color = 0xC70E0D0C.toInt()
            canvas.drawRect(full.left, full.top, full.right, crop.top, fill)
            canvas.drawRect(full.left, crop.bottom, full.right, full.bottom, fill)
            canvas.drawRect(full.left, crop.top, crop.left, crop.bottom, fill)
            canvas.drawRect(crop.right, crop.top, full.right, crop.bottom, fill)
            stroke.color = (Ui.PAPER and 0xFFFFFF) or 0x66000000; stroke.pathEffect = null
            canvas.drawRect(crop, stroke)
        }
        drawGnd(canvas, full)
        drawGrid(canvas, crop)
        drawMetering(canvas, full)
        if (showFocus) drawFocusFrame(canvas, full)
        if (levelOn) drawLevel(canvas, crop)
        // 1.5.29: the text layer is drawn in the phone's own frame when it is held sideways.
        canvas.save()
        val ui = uiRotation
        if (ui != 0) {
            val cx = crop.centerX(); val cy = crop.centerY()
            canvas.rotate(ui.toFloat(), cx, cy)
            if (ui == 90 || ui == 270) crop.set(cx - crop.height() / 2, cy - crop.width() / 2, cx + crop.height() / 2, cy + crop.width() / 2)
        }
        badgeTurn = ui; badgeCx = crop.centerX(); badgeCy = crop.centerY()
        val inset = dp(8f)
        val hist = bins
        val histW = dp(104f)
        if (hist != null) drawHistogram(canvas, hist, crop.right - inset - histW, crop.top + inset, histW, dp(52f))
        var badgeTop = crop.top + inset
        lookTitle?.let { t ->
            text.textSize = dp(18f); text.textAlign = Paint.Align.LEFT; text.color = Ui.PAPER
            text.setShadowLayer(dp(4f), 0f, 0f, 0xCC000000.toInt())
            canvas.drawText(t, crop.left + inset, badgeTop - text.ascent(), text)
            text.clearShadowLayer(); text.textAlign = Paint.Align.CENTER
            badgeTop += dp(28f)
        }
        drawBadges(canvas, crop.left + inset, badgeTop, crop.width() - 2 * inset - if (hist != null) histW + inset else 0f)
        recText?.let { t0 -> val t = Tr.t(t0)
            text.textSize = dp(15f); text.typeface = Ui.mono
            val w = text.measureText(t) + dp(34f); val h = dp(28f)
            val cx = crop.centerX(); val y = crop.bottom - inset - h
            fill.color = 0xCC0E0D0C.toInt()
            canvas.drawRoundRect(cx - w / 2, y, cx + w / 2, y + h, dp(4f), dp(4f), fill)
            fill.color = 0xFFD93A2B.toInt()
            canvas.drawCircle(cx - w / 2 + dp(13f), y + h / 2, dp(5f), fill)
            text.color = Ui.PAPER
            canvas.drawText(t, cx + dp(9f), y + h / 2 - (text.ascent() + text.descent()) / 2, text)
            text.typeface = Ui.condensed
        }
        if (countdown > 0) {
            text.textSize = dp(120f); text.color = Ui.PAPER; text.setShadowLayer(dp(8f), 0f, 0f, 0xFF000000.toInt())
            canvas.drawText(countdown.toString(), crop.centerX(), crop.centerY() + dp(42f), text)
            text.clearShadowLayer()
        }
        canvas.restore()
    }

    private fun drawGrid(canvas: Canvas, r: RectF) {
        if (grid == "off") return
        stroke.color = 0x73F2EDE4; stroke.pathEffect = null; stroke.strokeWidth = dp(1f)
        GuideDraw.draw(canvas, r, grid, gridMirror, stroke)
    }

    private fun drawMetering(canvas: Canvas, full: RectF) {
        if (meteringMode == "average") return
        stroke.color = 0xB3F2EDE4.toInt(); stroke.strokeWidth = dp(1.5f)
        if (meteringMode == "centre") {
            stroke.pathEffect = DashPathEffect(floatArrayOf(dp(6f), dp(5f)), 0f)
            canvas.drawCircle(full.centerX(), full.centerY(), dp(80f), stroke)
        } else {
            stroke.pathEffect = null
            canvas.drawCircle(full.left + spotU * full.width(), full.top + spotV * full.height(), dp(13f), stroke)
        }
        stroke.pathEffect = null; stroke.strokeWidth = dp(1f)
    }

    /** ≈62dp square, 1.5dp stroke, 5dp radius; kept fully inside the preview. Follows a face (its rectangle) or an eye (a small box, accent). */
    private fun drawFocusFrame(canvas: Canvas, full: RectF) {
        val t = track
        if (t != null) {
            stroke.pathEffect = null
            stroke.color = (Ui.PAPER and 0xFFFFFF) or 0x66000000; stroke.strokeWidth = dp(1f)
            for (f in faces) if (f !== t && !(trackEye)) canvas.drawRoundRect(full.left + f[0] * full.width(), full.top + f[1] * full.height(), full.left + f[2] * full.width(), full.top + f[3] * full.height(), dp(5f), dp(5f), stroke)
            val l = full.left + t[0] * full.width(); val tp = full.top + t[1] * full.height()
            val r = full.left + t[2] * full.width(); val b = full.top + t[3] * full.height()
            stroke.color = if (trackEye || locked) Ui.ACCENT else Ui.PAPER; stroke.strokeWidth = dp(1.5f)
            if (trackEye) {
                // The eye: a frame about 26 × 22dp however big the face is.
                val cx = (l + r) / 2; val cy = (tp + b) / 2
                canvas.drawRoundRect(cx - dp(13f), cy - dp(11f), cx + dp(13f), cy + dp(11f), dp(4f), dp(4f), stroke)
            } else canvas.drawRoundRect(l, tp, r, b, dp(5f), dp(5f), stroke)
            stroke.strokeWidth = dp(1f)
            return
        }
        val h = dp(31f) * afScale
        val x = (full.left + focusU * full.width()).coerceIn(full.left + h, full.right - h)
        val y = (full.top + focusV * full.height()).coerceIn(full.top + h, full.bottom - h)
        stroke.color = if (locked) Ui.ACCENT else Ui.PAPER; stroke.pathEffect = null; stroke.strokeWidth = dp(1.5f)
        canvas.drawRoundRect(x - h, y - h, x + h, y + h, dp(5f), dp(5f), stroke)
        stroke.strokeWidth = dp(1f)
    }

    private fun drawLevel(canvas: Canvas, r: RectF) {
        if (tilt.isNaN()) return
        val level = isLevel
        val col = if (level) 0xFF7FD18B.toInt() else Ui.PAPER
        stroke.color = col; stroke.pathEffect = null; stroke.strokeWidth = dp(2f)
        canvas.save()
        canvas.rotate(-tilt, r.centerX(), r.centerY())
        canvas.drawLine(r.centerX() - dp(100f), r.centerY(), r.centerX() + dp(100f), r.centerY(), stroke)
        canvas.restore()
        stroke.strokeWidth = dp(1f)
        text.textSize = dp(13f); text.color = col
        canvas.drawText(if (level) Tr.t("LEVEL") else String.format(Locale.US, "%+.1f°", if (shown.isNaN()) tilt else shown), r.centerX(), r.centerY() + dp(24f), text)
    }

    private fun drawHistogram(canvas: Canvas, b: FloatArray, x: Float, y: Float, w: Float, h: Float) {
        fill.color = 0xB30E0D0C.toInt()
        canvas.drawRoundRect(x, y, x + w, y + h, dp(6f), dp(6f), fill)
        val pad = dp(4f)
        val bw = (w - 2 * pad) / b.size
        for (i in b.indices) {
            val bh = (h - 2 * pad) * b[i]
            fill.color = if (showClipping && i >= b.size - 2) 0xFFFF3B6B.toInt() else 0xE6F2EDE4.toInt()
            canvas.drawRect(x + pad + i * bw + 0.5f, y + h - pad - bh, x + pad + (i + 1) * bw - 0.5f, y + h - pad, fill)
        }
    }

    /** 1.5.55: where each badge was drawn (before the turn by [badgeTurn] about [badgeCx], [badgeCy]), for taps ([badgeAt]). */
    private val badgeRects = ArrayList<Pair<String, RectF>>()
    private var badgeTurn = 0
    private var badgeCx = 0f; private var badgeCy = 0f

    /**
     * The badge (its label as given) under ([x], [y]) in this view's coordinates, or null. The chips are only 24 dp high:
     * a tap within 12 dp counts, for the nearest one. 1.5.165: also with the phone held sideways.
     */
    fun badgeAt(x: Float, y: Float): String? {
        val p = floatArrayOf(x, y)
        if (badgeTurn != 0) android.graphics.Matrix().apply { setRotate(-badgeTurn.toFloat(), badgeCx, badgeCy) }.mapPoints(p)
        fun away(r: RectF) = maxOf(r.left - p[0], p[0] - r.right, r.top - p[1], p[1] - r.bottom)
        return badgeRects.minByOrNull { away(it.second) }?.takeIf { away(it.second) <= dp(12f) }?.first
    }

    private val badgeIcons = HashMap<Int, android.graphics.drawable.Drawable>()
    private fun badgeIcon(res: Int) = badgeIcons.getOrPut(res) { context.getDrawable(res)!!.mutate() }

    private fun drawBadges(canvas: Canvas, x0: Float, y0: Float, maxW: Float) {
        badgeRects.clear()
        if (badges.isEmpty()) return
        text.textSize = dp(13f); text.textAlign = Paint.Align.LEFT
        val padX = dp(8f); val chipH = dp(24f); val gap = dp(5f)
        var x = 0f; var y = 0f
        for ((label0, accent) in badges) {
            // 1.5.61: flash badges are icons (FlashIcons), drawn in the same chip.
            val iconRes = FlashIcons.forBadge(label0)
            val iconSz = dp(18f)
            val label = if (iconRes != null) "" else Tr.t(label0)
            val w = if (iconRes != null) iconSz + 2 * dp(7f) else text.measureText(label) + 2 * padX
            if (x > 0 && x + w > maxW) { x = 0f; y += chipH + gap }
            fill.color = 0xCC0E0D0C.toInt()
            canvas.drawRoundRect(x0 + x, y0 + y, x0 + x + w, y0 + y + chipH, chipH / 2, chipH / 2, fill)
            badgeRects += label0 to RectF(x0 + x, y0 + y, x0 + x + w, y0 + y + chipH)
            text.color = if (accent) Ui.ACCENT else Ui.PAPER
            if (iconRes != null) {
                val d = badgeIcon(iconRes)
                d.setTint(text.color)
                val l = (x0 + x + (w - iconSz) / 2).toInt(); val t = (y0 + y + (chipH - iconSz) / 2).toInt()
                d.setBounds(l, t, l + iconSz.toInt(), t + iconSz.toInt())
                d.draw(canvas)
            } else canvas.drawText(label, x0 + x + padX, y0 + y + chipH / 2 - (text.ascent() + text.descent()) / 2, text)
            x += w + gap
        }
        text.textAlign = Paint.Align.CENTER
    }
}
