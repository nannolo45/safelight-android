package dev.spektracam

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 1.5.188 (Tom, after AaronFilm's grain viewer): the developed crystals behind a photo, as if it were a 24 × 36 mm frame.
 * Every crystal has its fixed place in the frame (made from its 8 µm cell and the photo's [seed]), so zooming in or
 * coming back shows the same ones. Sizes, kinds and packing are the [Emulsion]'s; a crystal is developed when the
 * light at its place in the photo asks for it, so that seen from afar the crystals of a layer cover as much of the frame as that
 * layer's colour is bright. Undeveloped ones are gone, as after the fixer. It is a simulation from the finished
 * picture, not a record of the draws its development made.
 */
class CrystalField(type: Emulsion.Type, private val bw: Boolean, private val inverted: Boolean, private val seed: Int) {
    /** One layer for the silver of black and white film, else red, green, blue. */
    val layers = if (bw) 1 else 3
    private val med = FloatArray(3) { D0 * (if (bw) 1f else Emulsion.LAYER_SIZE[it]) }
    private val size = Array(3) { c -> FloatArray(SIZES) { med[c] * exp(type.sizeSigma * z((it + 0.5f) / SIZES)) } }
    private val meanArea = FloatArray(3) { c -> size[c].map { (PI * it * it / 4).toFloat() }.average().toFloat() }
    /** How many times over the crystals of a layer would cover the frame if all were developed. */
    private val stack = FloatArray(3) { c -> Emulsion.PACKING * Emulsion.THICK_UM / size[c].average().toFloat() }
    private val perCell = IntArray(3) { c -> (stack[c] / meanArea[c] * CELL * CELL).roundToInt() }

    /** Chance that a crystal of layer [c] is developed where the picture's linear light is [v]. */
    fun chance(c: Int, v: Float): Float = min(1f, -ln(1f - FULL * v.coerceIn(0f, 1f)) / stack[c])

    fun interface Light { /** Linear light (0 … 1) of layer [c] at a place in the frame, µm. */ fun at(x: Float, y: Float, c: Int): Float }
    fun interface Take { /** Diameter [d] and depth [h] (0 … 1 of its layer), µm. */ fun crystal(x: Float, y: Float, d: Float, h: Float) }

    /** Every developed crystal of layer [c] whose cell touches the rectangle, µm. */
    fun each(c: Int, x0: Float, y0: Float, x1: Float, y1: Float, light: Light, take: Take) {
        for (cy in floor((y0 - EDGE) / CELL).toInt()..floor((y1 + EDGE) / CELL).toInt()) for (cx in floor((x0 - EDGE) / CELL).toInt()..floor((x1 + EDGE) / CELL).toInt()) {
            // The light hardly changes over a cell (a photo pixel is about as big): its four corners are enough.
            val ox = cx * CELL; val oy = cy * CELL
            val a = chance(c, light.at(ox, oy, c)); val b = chance(c, light.at(ox + CELL, oy, c))
            val d = chance(c, light.at(ox, oy + CELL, c)); val e = chance(c, light.at(ox + CELL, oy + CELL, c))
            if (a + b + d + e <= 0f) continue
            var s = mix(cx * -7046029254386353131L xor (cy * -4417276706812531889L) xor (seed * 31L + c) * 1609587929392839161L)
            repeat(perCell[c]) {
                s += -7046029254386353131L
                val h = mix(s)
                val fx = (h and 0xFFFF) / 65536f; val fy = (h ushr 16 and 0xFFFF) / 65536f
                val u = (h ushr 32 and 0xFFFF) / 65536f
                val p = (a + (b - a) * fx) * (1f - fy) + (d + (e - d) * fx) * fy
                if (u < p) take.crystal(ox + fx * CELL, oy + fy * CELL, size[c][(h ushr 48 and (SIZES - 1L)).toInt()], (h ushr 54 and 0x3FF) / 1023f)
            }
        }
    }

    /**
     * Draws the crystals of the view whose top left corner is ([x0], [y0]) µm at [scale] screen pixels per µm into [out]
     * ([w] × [h], ARGB): each layer lights its own colour, so where all three lie over each other it is white.
     */
    fun draw(x0: Float, y0: Float, scale: Float, w: Int, h: Int, light: Light, out: IntArray, stop: () -> Boolean = { false }) {
        java.util.Arrays.fill(out, 0xFF000000.toInt())
        val band = 64
        java.util.stream.IntStream.range(0, (h + band - 1) / band).parallel().forEach { k ->
            if (stop()) return@forEach
            val by0 = k * band; val by1 = min(h, by0 + band)
            for (c in 0 until layers) {
                val bits = if (bw) 0xFFFFFF else 0xFF shl (16 - 8 * c)
                each(c, x0, y0 + by0 / scale, x0 + w / scale, y0 + by1 / scale, light) { x, y, d, _ ->
                    val px = (x - x0) * scale; val py = (y - y0) * scale; val r = d * 0.5f * scale
                    val r2 = r * r
                    for (yy in max(by0, kotlin.math.ceil(py - r - 0.5f).toInt())..min(by1 - 1, floor(py + r - 0.5f).toInt())) {
                        val dy = yy + 0.5f - py; val q = r2 - dy * dy
                        if (q <= 0f) continue
                        val half = kotlin.math.sqrt(q)
                        for (xx in max(0, kotlin.math.ceil(px - half - 0.5f).toInt())..min(w - 1, floor(px + half - 0.5f).toInt())) out[yy * w + xx] = out[yy * w + xx] or bits
                    }
                }
            }
        }
    }

    /** Where layer [c] lies above the film base, µm. */
    fun bottomOf(c: Int): Float = if (bw) 0f else (if (inverted) 2 - c else c) * (Emulsion.THICK_UM + 1f)
    val thick: Float get() = if (bw) Emulsion.THICK_UM * 2 else Emulsion.THICK_UM
    /** The whole emulsion's height, µm. */
    val height: Float get() = if (bw) thick else 3 * Emulsion.THICK_UM + 2f

    companion object {
        /** Median crystal, as in [GrainMicroscope]. */
        const val D0 = 1.1f
        const val CELL = 8f
        private const val EDGE = 3f
        private const val SIZES = 64
        /** Share of the frame a layer covers where the picture is at its brightest. */
        const val FULL = 0.85f

        private fun mix(v: Long): Long { var h = v; h = (h xor (h ushr 30)) * -4658895280553007687L; h = (h xor (h ushr 27)) * -7723592293110705685L; return h xor (h ushr 31) }

        /** Quantile of a normal distribution (Hastings), for the sizes. */
        private fun z(p: Float): Float {
            val q = min(p, 1f - p).coerceAtLeast(1e-6f); val t = kotlin.math.sqrt(-2f * ln(q))
            val v = t - (2.30753f + 0.27061f * t) / (1f + 0.99229f * t + 0.04481f * t * t)
            return if (p < 0.5f) -v else v
        }
    }
}

/** Zooms from the whole photo to its crystals, then lets the three layers be turned in 3D. */
class GrainZoomView(c: Context, private val photo: Bitmap, private val umPerPx: Float, private val field: CrystalField) : View(c) {
    /** Told when the zoom or the view changes. */
    var onChange: () -> Unit = {}

    private val frameW = photo.width * umPerPx; private val frameH = photo.height * umPerPx
    private var fit = 1f
    /** Screen pixels per µm, and the place in the frame (µm) at the middle of the view. */
    private var scale = 0f
    private var cx = frameW / 2; private var cy = frameH / 2
    val zoom get() = if (fit > 0f) scale / fit else 1f
    var solid = false
        private set
    private var yaw = 0.6f; private var pitch = 0.62f

    private val pic = Paint(Paint.FILTER_BITMAP_FLAG); private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = Ui.dp(c, 1f).toFloat() }
    private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = Ui.dp(c, 12f).toFloat(); typeface = Fonts.sansMedium }
    private fun d(v: Float) = Ui.dp(context, v).toFloat()
    private val mat = Matrix()

    // The last crystal picture: drawn off the main thread, moved with the view until the next one is ready.
    private class Shot(val bmp: Bitmap, val x0: Float, val y0: Float, val scale: Float)
    private var shot: Shot? = null
    private val worker = Executors.newSingleThreadExecutor()
    private val wanted = AtomicInteger()
    private val maxScale get() = min(width, height) / BOX

    private fun lin(v: Int): Float = Developer.DEC[v]
    /** The photo's linear light around the view, read once per picture (bilinear between its pixels). */
    private inner class Patch(x0: Float, y0: Float, x1: Float, y1: Float) : CrystalField.Light {
        private val ax = floor(x0 / umPerPx).toInt() - 2; private val ay = floor(y0 / umPerPx).toInt() - 2
        private val w = floor(x1 / umPerPx).toInt() + 3 - ax; private val h = floor(y1 / umPerPx).toInt() + 3 - ay
        private val v = FloatArray(w * h * 3)
        init {
            val l = ax.coerceIn(0, photo.width - 1); val t = ay.coerceIn(0, photo.height - 1)
            val r = (ax + w).coerceIn(l + 1, photo.width); val b = (ay + h).coerceIn(t + 1, photo.height)
            val px = IntArray((r - l) * (b - t)); photo.getPixels(px, 0, r - l, l, t, r - l, b - t)
            for (y in 0 until h) for (x in 0 until w) {
                val gx = ax + x; val gy = ay + y
                if (gx < l || gy < t || gx >= r || gy >= b) continue
                val q = px[(gy - t) * (r - l) + gx - l]; val i = (y * w + x) * 3
                v[i] = lin(q shr 16 and 255); v[i + 1] = lin(q shr 8 and 255); v[i + 2] = lin(q and 255)
                if (field.layers == 1) v[i] = 0.2126f * v[i] + 0.7152f * v[i + 1] + 0.0722f * v[i + 2]
            }
        }
        override fun at(x: Float, y: Float, c: Int): Float {
            val fx = (x / umPerPx - 0.5f - ax).coerceIn(0f, w - 1.001f); val fy = (y / umPerPx - 0.5f - ay).coerceIn(0f, h - 1.001f)
            val ix = fx.toInt(); val iy = fy.toInt(); val dx = fx - ix; val dy = fy - iy
            fun g(a: Int, b: Int) = v[(b * w + a) * 3 + c]
            return (g(ix, iy) * (1 - dx) + g(ix + 1, iy) * dx) * (1 - dy) + (g(ix, iy + 1) * (1 - dx) + g(ix + 1, iy + 1) * dx) * dy
        }
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        if (w == 0 || h == 0) return
        val z = zoom
        fit = min(w / frameW, h / frameH)
        scale = if (scale == 0f) fit else fit * z
        changed()
    }

    /** Moves to [z] × the whole frame, around the middle of the view or ([fx], [fy]) on it. */
    fun zoomTo(z: Float, fx: Float = width / 2f, fy: Float = height / 2f) {
        val was = scale
        val s = (fit * z).coerceIn(fit, maxScale)
        cx += (fx - width / 2f) * (1f / was - 1f / s); cy += (fy - height / 2f) * (1f / was - 1f / s)
        scale = s
        // Past the last step the slice under the view becomes a block to look at from the side.
        setSolid(fit * z > maxScale * 1.02f)
        changed()
    }

    fun step(dir: Int) {
        if (solid) { if (dir < 0) { setSolid(false); changed() }; return }
        val z = zoom * if (dir > 0) 2.5f else 0.4f
        zoomTo(if (dir > 0 && scale < maxScale * 0.99f) min(z, maxScale / fit) else z)
    }

    private fun changed() {
        cx = if (frameW * scale <= width) frameW / 2 else cx.coerceIn(width / 2f / scale, frameW - width / 2f / scale)
        cy = if (frameH * scale <= height) frameH / 2 else cy.coerceIn(height / 2f / scale, frameH - height / 2f / scale)
        if (scale >= FROM && !solid) request()
        onChange(); invalidate()
    }

    private fun request() {
        val n = wanted.incrementAndGet()
        val w = width; val h = height; val s = scale; val x0 = cx - w / 2f / s; val y0 = cy - h / 2f / s
        if (w <= 0 || h <= 0 || worker.isShutdown) return
        worker.execute {
            if (n != wanted.get()) return@execute
            val px = IntArray(w * h)
            field.draw(x0, y0, s, w, h, Patch(x0, y0, x0 + w / s, y0 + h / s), px) { n != wanted.get() }
            if (n != wanted.get()) return@execute
            val b = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
            post { shot = Shot(b, x0, y0, s); invalidate() }
        }
    }

    // ---------- the block in 3D ----------

    /** x, y (from the middle), height, diameter, layer: five numbers per crystal. */
    private var block = FloatArray(0)
    private var order = emptyArray<Int>()

    private fun setSolid(on: Boolean) {
        if (on == solid) return
        solid = on
        if (!on) return
        val x0 = cx - BOX / 2; val y0 = cy - BOX / 2
        val light = Patch(x0, y0, x0 + BOX, y0 + BOX)
        val list = ArrayList<Float>()
        for (c in 0 until field.layers) field.each(c, x0, y0, x0 + BOX, y0 + BOX, light) { x, y, dia, h ->
            if (x < x0 || y < y0 || x > x0 + BOX || y > y0 + BOX || list.size >= MAX_BLOCK * 5) return@each
            list += x - cx; list += y - cy; list += field.bottomOf(c) + h * field.thick - field.height / 2; list += dia; list += c.toFloat()
        }
        block = list.toFloatArray()
        order = Array(block.size / 5) { it }
        performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
    }
    val crystalsInBlock get() = block.size / 5

    private val oval = RectF()
    private fun drawBlock(cv: Canvas) {
        cv.drawColor(0xFF08080A.toInt())
        val k = min(width, height) / (BOX * 1.45f)
        val mx = width / 2f; val my = height / 2f
        val cyaw = cos(yaw); val syaw = sin(yaw); val cp = cos(pitch); val sp = sin(pitch)
        // Seen from above at [pitch]: across, and up the screen; depth decides what is in front.
        fun sx(x: Float, y: Float) = mx + (x * cyaw - y * syaw) * k
        fun sy(x: Float, y: Float, h: Float) = my + ((x * syaw + y * cyaw) * sp - h * cp) * k
        val b = BOX / 2; val half = field.height / 2
        line.color = 0x66FFFFFF
        val cor = arrayOf(-b to -b, b to -b, b to b, -b to b)
        for (h in floatArrayOf(-half, half)) for (i in 0..3) { val (x, y) = cor[i]; val (x2, y2) = cor[(i + 1) % 4]; cv.drawLine(sx(x, y), sy(x, y, h), sx(x2, y2), sy(x2, y2, h), line) }
        for ((x, y) in cor) cv.drawLine(sx(x, y), sy(x, y, -half), sx(x, y), sy(x, y, half), line)
        val a = block
        fun depth(i: Int) = (a[i * 5] * syaw + a[i * 5 + 1] * cyaw) * cp + a[i * 5 + 2] * sp
        val z = FloatArray(a.size / 5) { depth(it) }
        order.sortWith { m, n -> z[m].compareTo(z[n]) }
        val far = b * 1.5f + half
        for (i in order) {
            val r = a[i * 5 + 3] * 0.5f * k
            val px = sx(a[i * 5], a[i * 5 + 1]); val py = sy(a[i * 5], a[i * 5 + 1], a[i * 5 + 2])
            val t = (0.55f + 0.45f * (z[i] + far) / (2 * far)).coerceIn(0.4f, 1f)
            val col = colour(a[i * 5 + 4].toInt())
            p.color = Color.rgb((Color.red(col) * t).toInt(), (Color.green(col) * t).toInt(), (Color.blue(col) * t).toInt())
            // Flat plates lie in the film: seen at an angle they are ellipses.
            val ry = r * max(sp, 0.16f)
            oval.set(px - r, py - ry, px + r, py + ry); cv.drawOval(oval, p)
        }
    }

    fun colour(layer: Int) = if (field.layers == 1) 0xFFD8D8D6.toInt() else COLOURS[layer]

    // ---------- drawing ----------

    override fun onDraw(cv: Canvas) {
        if (solid) { drawBlock(cv); drawScale(cv, min(width, height) / (BOX * 1.45f)); drawLocator(cv); return }
        cv.drawColor(Color.BLACK)
        val x0 = cx - width / 2f / scale; val y0 = cy - height / 2f / scale
        mat.setScale(umPerPx * scale, umPerPx * scale); mat.postTranslate(-x0 * scale, -y0 * scale)
        cv.drawBitmap(photo, mat, pic)
        val s = shot
        if (s != null && scale >= FROM) {
            // The photo gives way to its crystals between FROM and FULLY.
            pic.alpha = (255 * ((ln(scale / FROM)) / ln(FULLY / FROM)).coerceIn(0f, 1f)).toInt()
            mat.setScale(scale / s.scale, scale / s.scale); mat.postTranslate((s.x0 - x0) * scale, (s.y0 - y0) * scale)
            cv.drawBitmap(s.bmp, mat, pic); pic.alpha = 255
        }
        drawScale(cv, scale); drawLocator(cv)
    }

    private fun drawScale(cv: Canvas, pxPerUm: Float) {
        val um = SCALES.last { it * pxPerUm <= width * 0.3f || it == SCALES.first() }
        val len = um * pxPerUm; val x = d(16f); val y = height - d(16f)
        val label = if (um >= 1000f) "${(um / 1000).toInt()} mm" else "${um.toInt()} µm"
        p.color = 0x99000000.toInt(); cv.drawRoundRect(x - d(8f), y - d(26f), x + max(len, tp.measureText(label)) + d(8f), y + d(8f), d(4f), d(4f), p)
        p.color = Color.WHITE; cv.drawRect(x, y - d(2f), x + len, y, p)
        tp.color = Color.WHITE; cv.drawText(label, x, y - d(8f), tp)
    }

    /** The whole frame, small, with the place being looked at. */
    private fun drawLocator(cv: Canvas) {
        if (zoom < 1.5f) return
        val h = d(84f); val w = h * photo.width / photo.height
        val k = min(1f, d(110f) / w)
        val r = RectF(width - d(12f) - w * k, height - d(12f) - h * k, width - d(12f), height - d(12f))
        cv.drawBitmap(photo, null, r, pic)
        line.color = 0xCCFFFFFF.toInt(); cv.drawRect(r, line)
        val x = r.left + r.width() * cx / frameW; val y = r.top + r.height() * cy / frameH
        line.color = Ui.ACCENT
        cv.drawLine(x, r.top, x, r.bottom, line); cv.drawLine(r.left, y, r.right, y, line)
    }

    // ---------- touch ----------

    private val pinch = ScaleGestureDetector(c, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(g: ScaleGestureDetector): Boolean {
            if (solid) { if (g.scaleFactor < 0.94f) { setSolid(false); changed(); return true }; return false }
            zoomTo(zoom * g.scaleFactor, g.focusX, g.focusY); return true
        }
    }).apply { isQuickScaleEnabled = false }
    private var lx = 0f; private var ly = 0f; private var id = -1

    override fun onTouchEvent(e: MotionEvent): Boolean {
        pinch.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { id = e.getPointerId(0); lx = e.x; ly = e.y }
            MotionEvent.ACTION_MOVE -> {
                val i = e.findPointerIndex(id)
                if (i >= 0 && e.pointerCount == 1) {
                    val dx = e.getX(i) - lx; val dy = e.getY(i) - ly
                    if (solid) { yaw -= dx / width * 3f; pitch = (pitch + dy / height * 3f).coerceIn(0.05f, 1.55f); invalidate() }
                    else if (abs(dx) + abs(dy) > 0f) { cx -= dx / scale; cy -= dy / scale; changed() }
                    lx = e.getX(i); ly = e.getY(i)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> { val k = if (e.actionIndex == 0) 1 else 0; id = e.getPointerId(k); lx = e.getX(k); ly = e.getY(k) }
            MotionEvent.ACTION_UP -> performClick()
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }
    override fun onDetachedFromWindow() { wanted.incrementAndGet(); worker.shutdown(); super.onDetachedFromWindow() }

    companion object {
        /** Side of the block shown in 3D, µm; the closest flat view is as wide. */
        const val BOX = 44f
        const val MAX_BLOCK = 9000
        /** Screen pixels per µm at which crystals start to show, and at which only they are left. */
        const val FROM = 2f
        const val FULLY = 6f
        private val SCALES = floatArrayOf(5f, 10f, 20f, 50f, 100f, 200f, 500f, 1000f, 2000f, 5000f, 10000f)
        val COLOURS = intArrayOf(0xFFE8352B.toInt(), 0xFF35D052.toInt(), 0xFF3B5BF0.toInt())
    }
}

/** The grain zoom's screen: opened by holding the last photo on the shoot screen, or from Develop. Off unless switched on (Tom: it is heavy). */
class GrainZoomActivity : ComponentActivity() {
    private fun dp(v: Float) = Ui.dp(this, v)
    private lateinit var root: FrameLayout
    private lateinit var wait: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Themes.apply(this)
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        wait = Ui.label(this, "Opening the photo…", 14f, Ui.SOFT)
        root.addView(wait, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(button("✕", "Close") { finish() }, FrameLayout.LayoutParams(dp(48f), dp(48f), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(12f), dp(12f), 0) })
        setContentView(root)
        val uri = intent.data
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { load(uri!!) }.getOrNull() }
            if (r == null) wait.text = Tr.t("This photo can't be opened") else show(r)
        }
    }

    internal class Photo(val bmp: Bitmap, val umPerPx: Float, val name: String)

    private fun load(uri: Uri): Photo {
        val name = contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: ""
        val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.setTargetColorSpace(android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB))
            // 16 MP is plenty: past it only the crystals matter.
            val k = kotlin.math.sqrt(MAX_PX / (info.size.width.toDouble() * info.size.height))
            if (k < 1.0) d.setTargetSize((info.size.width * k).toInt(), (info.size.height * k).toInt())
        }
        return Photo(bmp, 24000f / min(bmp.width, bmp.height), name)
    }

    internal fun show(ph: Photo) {
        root.removeView(wait)
        val stock = stockOf(ph.name)
        if (stock == "camera" || stock == "phone") {
            root.addView(Ui.label(this, "Standard camera photos have no film, so no grain to zoom into.", 14f, Ui.SOFT).apply { gravity = Gravity.CENTER; setPadding(dp(32f), 0, dp(32f), 0) },
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            return
        }
        // A photo developed again is named after its look: then the picture itself tells.
        val bw = stock in BW_STOCKS || grey(ph.bmp)
        val field = CrystalField(if (bw) Emulsion.CUBIC_BW else Emulsion.typeFor(stock ?: ""), bw, false, ph.name.hashCode())
        val v = GrainZoomView(this, ph.bmp, ph.umPerPx, field)
        v.contentDescription = Tr.t("Zoom into the grain")
        root.addView(v, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply { topMargin = dp(68f); bottomMargin = dp(76f) })
        val head = TextView(this).apply { textSize = 15f; typeface = Fonts.sansSemi; setTextColor(Ui.PAPER); Tr.skip(this) }
        val legend = TextView(this).apply { textSize = 12f; setTextColor(Ui.SOFT); Tr.skip(this) }
        val top = Ui.vstack(this, 2f).apply { addView(head); addView(legend) }
        root.addView(top, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply { setMargins(dp(16f), dp(14f), dp(68f), 0) })
        fun paint() {
            head.text = Tr.t("Zoom") + " ${zoomLabel(v.zoom)}×" + if (v.solid) " · 3D" else ""
            legend.text = when {
                v.solid && bw -> Tr.t("Developed silver") + " · 0–${field.height.toInt()} µm"
                v.solid -> android.text.SpannableStringBuilder().also { sb ->
                    for (c in 0..2) {
                        if (c > 0) sb.append("   ")
                        val a = sb.length
                        sb.append(Tr.t(listOf("Red", "Green", "Blue")[c])).append(" ${field.bottomOf(c).toInt()}–${(field.bottomOf(c) + field.thick).toInt()} µm")
                        sb.setSpan(android.text.style.ForegroundColorSpan(LEGEND[c]), a, sb.length, 0)
                    }
                }
                else -> Tr.t(if (v.zoom < 1.5f) "Pinch in to reach the crystals" else "As if the photo were a 24 × 36 mm frame")
            }
        }
        v.onChange = { paint() }
        val bar = android.widget.LinearLayout(this).apply { gravity = Gravity.CENTER }
        bar.addView(button("−", "Zoom out") { v.step(-1) }, android.widget.LinearLayout.LayoutParams(dp(64f), dp(48f)).apply { marginEnd = dp(12f) })
        bar.addView(button("+", "Zoom in") { v.step(1) }, android.widget.LinearLayout.LayoutParams(dp(64f), dp(48f)))
        root.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(76f), Gravity.BOTTOM))
        paint()
    }

    private fun button(t: String, desc: String, click: () -> Unit) = TextView(this).apply {
        text = t; textSize = 20f; gravity = Gravity.CENTER; setTextColor(Ui.PAPER); contentDescription = Tr.t(desc)
        background = Ui.rounded(Ui.CHIP, dp(Ui.R_CONTROL).toFloat(), Ui.LINE, dp(1f)); setOnClickListener { click() }
    }

    companion object {
        const val PREF = "grainZoom"
        private const val MAX_PX = 16e6
        private val LEGEND = intArrayOf(0xFFFF6A5E.toInt(), 0xFF5BE07A.toInt(), 0xFF7F98FF.toInt())
        fun on(c: Context) = c.getSharedPreferences("spektracam", Context.MODE_PRIVATE).getBoolean(PREF, false)
        fun open(c: Context, photo: Uri) = c.startActivity(Intent(c, GrainZoomActivity::class.java).setData(photo).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        fun zoomLabel(z: Float) = if (z < 10f) String.format(java.util.Locale.US, "%.1f", z).removeSuffix(".0") else z.roundToInt().toString()
        /** No colour anywhere (a few hundred places looked at). */
        fun grey(b: Bitmap): Boolean {
            for (j in 0 until 20) for (i in 0 until 20) {
                val p = b.getPixel((i * 2 + 1) * b.width / 40, (j * 2 + 1) * b.height / 40)
                val r = Color.red(p); val g = Color.green(p); val u = Color.blue(p)
                if (max(r, max(g, u)) - min(r, min(g, u)) > 8) return false
            }
            return true
        }
        /** The film a photo was developed on, from its file name (SPK_date_time_film.jpg). */
        fun stockOf(name: String): String? = name.substringBeforeLast('.').split('_').drop(1).firstOrNull { t -> t.isNotEmpty() && !t[0].isDigit() }
    }
}
