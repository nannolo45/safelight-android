package dev.spektracam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.sqrt

/**
 * 1.5.80 grain microscope (Settings › Photo › Film grain): one slice of each layer of the [Emulsion] under a
 * microscope, every crystal drawn at its size. Light grows from left to right (about 6 stops). The layers are drawn in
 * their order in the film, top first: blue-sensitive (yellow dye), green-sensitive (magenta), red-sensitive (cyan, on
 * the base). Tap: before development (latent image: crystals that caught 4 photons are marked) / after development
 * (those crystals have become dye clouds). The bottom strip is the three dyes together: the negative.
 * Drawn from the same crystal model the Crystals setting develops with; not a photo (Tom's rule for setting previews).
 */
class GrainMicroscope(c: Context) : View(c) {
    /** 1.5.81: tap cycles tabular developed → tabular before development → cubic developed → cubic before. */
    private var state = 0
    private val developed get() = state % 2 == 0
    private val types = listOf(Emulsion.TABULAR, Emulsion.CUBIC_BW)
    private val type get() = types[state / 2]
    private val emu = Emulsion(1.1f, 24000f / 3072f, 1f, 1f, 11)
    private val widthUm = 60f
    private val layerUm = 9f
    private class Crystal(val x: Float, val y: Float, val d: Float, val hit: Boolean, val turn: Float)
    /** Per crystal kind, per layer, top first: crystals of one slice. */
    private val allSlices: List<List<List<Crystal>>> = types.map { build(it) }
    private val slices get() = allSlices[state / 2]
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = Ui.dp(c, 10.5f).toFloat() }

    init { setOnClickListener { state = (state + 1) % 4; invalidate() } }

    private fun build(t: Emulsion.Type): List<List<Crystal>> {
        val rnd = java.util.Random(1579)
        return (0..2).map { depth ->
            val layer = if (depth == 0) 2 else if (depth == 1) 1 else 0 // B, G, R top to bottom
            val out = ArrayList<Crystal>()
            // One monolayer: PACKING of the area, sizes log-normal around the layer's median.
            val d0 = emu.d0 * Emulsion.LAYER_SIZE[layer]
            var covered = 0f
            while (covered < Emulsion.PACKING * widthUm * layerUm) {
                val d = d0 * kotlin.math.exp(t.sizeSigma * rnd.nextGaussian().toFloat())
                val x = rnd.nextFloat() * widthUm; val y = rnd.nextFloat() * layerUm
                // Exposure ramp: 6 stops across, photons/µm² so that the left edge is nearly blank.
                val logH = -0.3f + 1.8f * x / widthUm
                val lambda = Math.pow(10.0, logH.toDouble()) * Math.PI * d * d / 4
                out += Crystal(x, y, d, poisson(rnd, lambda) >= Emulsion.HITS, rnd.nextFloat() * 60f)
                covered += (Math.PI * d * d / 4).toFloat()
            }
            out
        }
    }

    private val shape = android.graphics.Path()

    /** A crystal seen from above: tabular = flat hexagonal plate, cubic = a cube's square face. */
    private fun crystal(cv: Canvas, cx: Float, cy: Float, r: Float, turn: Float) {
        val n = if (type.id == "tabular") 6 else 4
        shape.reset()
        for (i in 0 until n) {
            val a = Math.toRadians((turn + i * 360.0 / n)).toFloat()
            val px = cx + r * kotlin.math.cos(a); val py = cy + r * kotlin.math.sin(a)
            if (i == 0) shape.moveTo(px, py) else shape.lineTo(px, py)
        }
        shape.close()
        cv.drawPath(shape, fill)
    }

    private fun poisson(r: java.util.Random, mean: Double): Int {
        if (mean > 40) return (mean + sqrt(mean) * r.nextGaussian()).toInt()
        val l = kotlin.math.exp(-mean); var k = 0; var p = r.nextDouble()
        while (p > l) { k++; p *= r.nextDouble() }
        return k
    }

    override fun onDraw(cv: Canvas) {
        val pad = Ui.dp(context, 2f).toFloat()
        val labelH = tp.textSize * 1.5f
        val rowH = (height - 4 * labelH - 3 * pad) / 4f
        val s = width / widthUm // px per µm
        val dyes = intArrayOf(Color.rgb(235, 200, 40), Color.rgb(205, 45, 140), Color.rgb(20, 170, 205))
        val bw = type.id == "cubicBw"
        if (bw) for (i in 0..2) dyes[i] = Color.rgb(70, 70, 72)
        val names = if (bw) listOf(Tr.t(type.name) + ": " + Tr.t("top of the emulsion"), "Middle", "Bottom (on the base) → developed silver")
            else listOf(Tr.t(type.name) + ": " + Tr.t("blue-sensitive layer (top) → yellow dye"), "Green-sensitive layer → magenta dye", "Red-sensitive layer (on the base) → cyan dye")
        tp.color = Ui.SOFT
        var top = 0f
        for (row in 0..2) {
            cv.drawText(if (row == 0) names[0] else Tr.t(names[row]), 0f, top + tp.textSize * 1.1f, tp)
            val y0 = top + labelH
            val sy = rowH / layerUm
            fill.color = Color.rgb(22, 22, 24); cv.drawRect(0f, y0, width.toFloat(), y0 + rowH, fill)
            val clip = cv.save()
            cv.clipRect(0f, y0, width.toFloat(), y0 + rowH)
            for (cr in slices[row]) {
                val cx = cr.x * s; val cy = y0 + cr.y * sy
                if (developed && cr.hit) {
                    fill.color = dyes[row]; fill.alpha = 150
                    cv.drawCircle(cx, cy, cr.d * type.cloudX * 0.5f * s, fill)
                    fill.color = Color.rgb(30, 30, 30); fill.alpha = 255
                    crystal(cv, cx, cy, cr.d * 0.35f * s, cr.turn)
                } else {
                    fill.color = if (cr.hit) Color.rgb(245, 245, 235) else Color.rgb(120, 120, 125)
                    crystal(cv, cx, cy, cr.d * 0.5f * s, cr.turn)
                }
            }
            cv.restoreToCount(clip)
            top = y0 + rowH + pad
        }
        // The negative: the three dyes stacked (each layer's clouds over white, multiplied).
        cv.drawText(Tr.t(if (developed) (if (bw) "The negative: all the silver (tap: before development)" else "The negative: all three dyes (tap: before development)")
            else "Before development: white = crystals that caught 4 photons (tap)"), 0f, top + tp.textSize * 1.1f, tp)
        val y0 = top + labelH
        fill.color = Color.rgb(250, 246, 236); fill.alpha = 255
        cv.drawRect(0f, y0, width.toFloat(), y0 + rowH, fill)
        if (developed) {
            val sy = rowH / layerUm
            val clip = cv.save()
            cv.clipRect(RectF(0f, y0, width.toFloat(), y0 + rowH))
            for (row in 0..2) for (cr in slices[row]) if (cr.hit) {
                fill.color = dyes[row]; fill.alpha = 70
                cv.drawCircle(cr.x * s, y0 + cr.y * sy, cr.d * type.cloudX * 0.5f * s, fill)
            }
            cv.restoreToCount(clip)
        }
        line.color = Ui.SOFT; line.strokeWidth = Ui.dp(context, 1f).toFloat()
        // Scale bar: 10 µm.
        val bar = 10f * s
        cv.drawLine(width - bar - pad, y0 + rowH - pad * 3, width - pad, y0 + rowH - pad * 3, line.apply { color = Color.rgb(40, 40, 40) })
        cv.drawText("10 µm", width - bar - pad, y0 + rowH - pad * 4, tp.apply { color = Color.rgb(40, 40, 40) })
    }

    override fun onTouchEvent(e: MotionEvent): Boolean { if (e.action == MotionEvent.ACTION_UP) performClick(); return true }
    override fun performClick(): Boolean { super.performClick(); return true }
}
