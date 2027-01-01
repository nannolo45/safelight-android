package dev.spektracam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 1.5.207 (Tom: "make the film picker and the other pickers look nice, not just a list"): the lab's pickers. They open
 * under the photo and stay open while you try one after another on it; tiles are restyled in place.
 */
object LabPickers {
    /** Tiles of equal width, [cols] across. */
    fun tiles(c: Context, views: List<View>, cols: Int): LinearLayout = Ui.vstack(c, 6f).apply {
        for (r in views.indices step cols) addView(LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            for (i in 0 until cols) addView(views.getOrNull(r + i) ?: View(c),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { if (i > 0) marginStart = Ui.dp(c, 6f) })
        }, Ui.matchWrap())
    }

    /** A tile: a picture on top, its name and a line under it. */
    class Tile(c: Context, name: String, note: String?, picture: View, heightDp: Float, lines: Int = 2, onPick: () -> Unit) : LinearLayout(c) {
        init {
            orientation = VERTICAL
            val p = Ui.dp(c, 5f); setPadding(p, p, p, Ui.dp(c, 6f))
            addView(picture, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, heightDp)))
            addView(TextView(c).apply {
                text = name; textSize = 12.5f; setTextColor(Ui.PAPER); maxLines = lines; ellipsize = TextUtils.TruncateAt.END; gravity = if (note == null) Gravity.CENTER_HORIZONTAL else Gravity.START
            }, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = Ui.dp(c, 5f) })
            if (note != null) addView(TextView(c).apply { text = note; textSize = 11.5f; setTextColor(Ui.SOFT) })
            contentDescription = name
            setOnClickListener { onPick() }
            mark(false)
        }

        fun mark(on: Boolean) {
            isSelected = on
            background = Ui.rounded(if (on) Ui.SEL_FILL else Ui.CHIP, Ui.dp(context, Ui.R_CONTROL).toFloat(), if (on) Ui.ACCENT else Ui.LINE, Ui.dp(context, if (on) 2f else 1f))
        }
    }

    private fun clipped(v: View, c: Context) = v.apply { clipToOutline = true; outlineProvider = object : android.view.ViewOutlineProvider() {
        override fun getOutline(view: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, view.width, view.height, Ui.dp(c, 4f).toFloat())
    } }

    // ---------- film ----------

    /**
     * The looks as film canisters, in the swipe views of the shoot screen (Favourites, Recent, Colour…).
     * [first] = tiles that are always there, such as As shot; [pick] gets the tapped look.
     */
    class Film(private val c: Context, private val store: Store, private val lib: LookLibrary, private val first: () -> List<LookEntry>, private val pick: (LookEntry) -> Unit) {
        private val smarts = store.smartViews
        private val views: List<String> = store.viewItems(lib, false).filter { it.on && it.id != LookTypes.VIEW_TYPES && it.id != LookTypes.VIEW_PHONE }.map { it.id }.filter { looks(it).isNotEmpty() } + ALL
        private var view = store.prefs.getString("labView", null)?.takeIf { it in views } ?: views[0]
        private var query = ""
        private var chosen: String? = null
        private val chips = FlowLayout(c, Ui.dp(c, 6f), Ui.dp(c, 6f))
        private val body = Ui.vstack(c, 0f)
        private val shown = ArrayList<Pair<String, Tile>>()

        val content: View = Ui.vstack(c, 8f).apply { addView(chips, Ui.matchWrap()); addView(body, Ui.matchWrap()) }
        /** Goes beside the title. Typing looks through every look, whatever the view. */
        val search: View = EditText(c).apply {
            setSingleLine(); hint = Tr.t("Search looks"); textSize = 15f
            setTextColor(Ui.PAPER); setHintTextColor(Ui.MUTED)
            background = Ui.rounded(Ui.CHIP, Ui.dp(c, Ui.R_CONTROL).toFloat(), Ui.LINE, Ui.dp(c, 1f)); setPadding(Ui.dp(c, 12f), 0, Ui.dp(c, 12f), 0)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) { query = e?.toString().orEmpty().trim().lowercase(); fill() }
            })
        }

        private fun looks(v: String): List<LookEntry> = (if (v == ALL) StripViews.standard(StripViews.allLooks(lib)) else StripViews.viewLooks(lib, smarts, v, store.viewOrdering)).filter { !it.recipe.phone }

        fun fill() {
            chips.removeAllViews()
            for (v in views) {
                val on = v == view && query.isEmpty()
                chips.addView(Ui.chip(c, if (v == ALL) Tr.t("All") else StripViews.name(v, lib, smarts), on, 34f) {
                    view = v; store.prefs.edit().putString("labView", v).apply(); if (query.isNotEmpty()) (search as EditText).setText("") else fill()
                }.apply {
                    // The view's colour mark, as on the shoot screen.
                    val dot = Ui.rounded(if (v == ALL) Ui.SOFT else StripViews.colour(v, smarts), Ui.dp(c, 4f).toFloat()).apply { setBounds(0, 0, Ui.dp(c, 8f), Ui.dp(c, 8f)) }
                    setCompoundDrawables(dot, null, null, null); compoundDrawablePadding = Ui.dp(c, 6f); setPadding(Ui.dp(c, 10f), 0, Ui.dp(c, 10f), 0)
                }, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(c, 34f)))
            }
            shown.clear(); body.removeAllViews()
            val list = if (query.isEmpty()) first() + looks(view) else looks(ALL).filter { it.name.lowercase().contains(query) }
            if (list.isEmpty()) body.addView(Ui.label(c, "No look with this name", 13f, Ui.SOFT))
            body.addView(tiles(c, list.map { tile(it) }, 3), Ui.matchWrap())
            paint()
        }

        private fun tile(e: LookEntry): View {
            val k = LookTypes.kind(e)
            val f = FrameLayout(c)
            f.addView(ImageView(c).apply { scaleType = ImageView.ScaleType.FIT_XY; setImageDrawable(Canister.drawable(e)) }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            // Sun and moon as on the shoot screen's tiles.
            if (k.tungsten || k.daylight) f.addView(ImageView(c).apply {
                setImageResource(if (k.tungsten) R.drawable.ic_c_moon else R.drawable.ic_c_sun); imageTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
                background = Ui.rounded(0x99000000.toInt(), Ui.dp(c, 9f).toFloat()); Ui.dp(c, 2f).let { setPadding(it, it, it, it) }
                contentDescription = Tr.t(if (k.tungsten) "tungsten" else "daylight")
            }, FrameLayout.LayoutParams(Ui.dp(c, 18f), Ui.dp(c, 18f), Gravity.TOP or Gravity.END).apply { topMargin = Ui.dp(c, 7f); marginEnd = Ui.dp(c, 3f) })
            return Tile(c, e.name, null, clipped(f, c), 74f) { pick(e) }.also { it.tag = e.name; shown += e.name to it }
        }

        fun select(name: String?) { chosen = name; paint() }
        private fun paint() { for ((n, t) in shown) t.mark(n == chosen) }

        companion object { private const val ALL = "lab:all" }
    }

    // ---------- paper ----------

    /** Papers and lab scanners, each showing the same scene printed on it from the film in use. */
    class Papers(private val c: Context, private val scope: CoroutineScope, private val pick: (Int) -> Unit) {
        val content = Ui.vstack(c, 8f)
        private val shown = ArrayList<Pair<Paper, Tile>>()
        private val names = ArrayList<Pair<Paper, TextView>>()
        private val pictures = ArrayList<PrintDrawable>()
        private var base: String? = null
        private var job: Job? = null

        init {
            for ((title, scans) in listOf("Print papers" to false, "Lab scanners" to true)) {
                val of = PAPERS.withIndex().filter { (it.value.id in SCANNERS) == scans }
                content.addView(Ui.caps(c, title))
                content.addView(tiles(c, of.map { (i, p) ->
                    val d = PrintDrawable(!scans, Ui.dp(c, 1f).toFloat()); pictures += d
                    val own = Ui.label(c, "The film's own", 10.5f, Ui.ON).apply { background = Ui.rounded(Ui.ACCENT, Ui.dp(c, 3f).toFloat()); setPadding(Ui.dp(c, 5f), 0, Ui.dp(c, 5f), 0) }
                    names += p to own
                    val f = FrameLayout(c).apply {
                        addView(ImageView(c).apply { scaleType = ImageView.ScaleType.FIT_XY; setImageDrawable(d) }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                        addView(own, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
                    }
                    Tile(c, Tr.t(p.name), Tr.t(p.note), f, 104f) { pick(i) }.also { it.tag = p.id; shown += p to it }
                }, 2), Ui.matchWrap())
            }
        }

        /** [stock] = the film the scene is shot on; [cur] = the paper of all ticked photos, null when they differ. */
        fun show(stock: String, cur: Paper?) {
            for ((p, t) in shown) t.mark(p == cur)
            val own = ownPaper(stock)
            for ((p, v) in names) v.visibility = if (p == own) View.VISIBLE else View.GONE
            if (stock == base) return
            base = stock; job?.cancel()
            job = scope.launch {
                val src = Illustration.scene(240, 150)
                PAPERS.forEachIndexed { i, _ ->
                    val bm = withContext(Dispatchers.Default) {
                        try { Bitmap.createBitmap(Luts.render(c, src, Recipe(base = stock, paper = i + 1), 0f, Calibration.identity(), src.width), src.width, src.height, Bitmap.Config.ARGB_8888) }
                        catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null }
                    }
                    pictures[i].picture = bm
                }
            }
        }
    }

    /** A print: the picture on a sheet of photo paper with its white border, a little askew with a curled corner; a scan has no border. */
    class PrintDrawable(private val paper: Boolean, private val dp: Float) : Drawable() {
        var picture: Bitmap? = null
            set(v) { field = v; invalidateSelf() }
        private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val r = RectF()
        override fun draw(cv: Canvas) {
            val b = bounds; val w = b.width().toFloat(); val h = b.height().toFloat()
            if (w <= 0 || h <= 0) return
            cv.save(); cv.clipRect(b); cv.translate(b.left.toFloat(), b.top.toFloat())
            // The sheet keeps the scene's 8:5, as large as fits.
            val m = 5 * dp; val edge = if (paper) 6 * dp else 0f
            val pw = minOf(w - 2 * m, (h - 2 * m - 2 * edge) * 1.6f + 2 * edge); val ph = (pw - 2 * edge) / 1.6f + 2 * edge
            r.set((w - pw) / 2, (h - ph) / 2, (w + pw) / 2, (h + ph) / 2)
            if (paper) {
                cv.rotate(-1.2f, w / 2, h / 2)
                p.shader = null; p.color = 0x55000000; cv.drawRect(r.left + 2 * dp, r.top + 2.5f * dp, r.right + 2 * dp, r.bottom + 2.5f * dp, p)
                p.color = 0xFF000000.toInt() // the shadow was see-through, the sheet is not
                p.shader = LinearGradient(r.left, r.top, r.right, r.bottom, 0xFFFDFBF6.toInt(), 0xFFE6E1D7.toInt(), Shader.TileMode.CLAMP)
                cv.drawRect(r, p); p.shader = null
                r.inset(edge, edge)
            }
            p.color = 0xFF2A2724.toInt(); cv.drawRect(r, p)
            p.color = 0xFF000000.toInt()
            picture?.let { cv.drawBitmap(it, null, r, p) }
            if (!paper) {
                // Scanner: four corner marks.
                p.color = 0xFFFFFFFF.toInt(); p.style = Paint.Style.STROKE; p.strokeWidth = 1.5f * dp
                val l = 9 * dp; r.inset(4 * dp, 4 * dp)
                for ((x, sx) in listOf(r.left to 1f, r.right to -1f)) for ((y, sy) in listOf(r.top to 1f, r.bottom to -1f)) { cv.drawLine(x, y, x + sx * l, y, p); cv.drawLine(x, y, x, y + sy * l, p) }
                p.style = Paint.Style.FILL
            }
            cv.restore()
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
        @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    // ---------- white balance ----------

    /** The light the photo was taken in, each in its own colour, and the Kelvin slider under them. */
    class Light(private val c: Context, private val pick: (String, PhotoRedevelop.Wb) -> Unit, private val kelvin: (Int) -> Unit) {
        val content = Ui.vstack(c, 10f)
        private val shown = ArrayList<Pair<String, Tile>>()
        private val slider = Ui.vstack(c, 2f)

        init {
            content.addView(tiles(c, PhotoRedevelop.WB_CHOICES.map { (name, w) ->
                val k = if (w.mode == PhotoRedevelop.Wb.KELVIN && name != "Custom") "${w.kelvin} K" else null
                val pic = clipped(ImageView(c).apply { scaleType = ImageView.ScaleType.FIT_XY; setImageDrawable(LightDrawable(name)) }, c)
                Tile(c, Tr.t(name) + (k?.let { "\n$it" } ?: ""), null, pic, 52f) { pick(name, w) }.also { it.tag = name; shown += name to it }
            }, 4), Ui.matchWrap())
            content.addView(slider, Ui.matchWrap())
        }

        /** [name] = the choice of all ticked photos, null when they differ. */
        fun show(name: String?, k: Int) {
            for ((n, t) in shown) t.mark(n == name)
            slider.removeAllViews()
            slider.addView(Ui.slider(c, "Kelvin", 2500, 10000, k, 5500, valueWidthDp = 64f, fmt = { "$it K" }, step = 100, onDone = { kelvin(it) }) {}, Ui.matchWrap())
        }
    }

    /** A light source drawn in white on the colour of its light. */
    class LightDrawable(private val name: String) : Drawable() {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private fun colours(): Pair<Long, Long> = when (name) {
            "Tungsten" -> 0xFFE9963E to 0xFF8A4311
            "Fluorescent" -> 0xFF9DBB83 to 0xFF46643F
            "Daylight" -> 0xFFE3BC55 to 0xFF94702A
            "Cloudy" -> 0xFF8DA3B5 to 0xFF4B5D6E
            "Shade" -> 0xFF5B86C4 to 0xFF274672
            "Auto" -> 0xFF6A6560 to 0xFF35322F
            "Custom" -> 0xFF6F5A86 to 0xFF3A2D4A
            else -> 0xFF57524D to 0xFF2A2725
        }

        override fun draw(cv: Canvas) {
            val b = bounds; val w = b.width().toFloat(); val h = b.height().toFloat()
            if (w <= 0 || h <= 0) return
            val (top, bottom) = colours()
            cv.save(); cv.translate(b.left.toFloat(), b.top.toFloat())
            p.style = Paint.Style.FILL
            if (name == "Custom") p.shader = LinearGradient(0f, 0f, w, 0f, intArrayOf(0xFFE08A35.toInt(), 0xFFEFE3CC.toInt(), 0xFF4F7FC6.toInt()), null, Shader.TileMode.CLAMP)
            else p.shader = LinearGradient(0f, 0f, 0f, h, top.toInt(), bottom.toInt(), Shader.TileMode.CLAMP)
            cv.drawRect(0f, 0f, w, h, p); p.shader = null
            // The drawing, on a 24 x 24 grid.
            val s = h * 0.72f / 24f
            cv.translate(w / 2 - 12 * s, h / 2 - 12 * s); cv.scale(s, s)
            p.color = if (name == "Custom") 0xFF1B1916.toInt() else 0xFFFFFFFF.toInt(); p.strokeWidth = 1.8f; p.strokeCap = Paint.Cap.ROUND; p.strokeJoin = Paint.Join.ROUND
            fun line() { p.style = Paint.Style.STROKE }
            fun fill() { p.style = Paint.Style.FILL }
            fun cloud(dx: Float, dy: Float) = Path().apply { moveTo(7f + dx, 18f + dy); cubicTo(2f + dx, 18f + dy, 2f + dx, 11.5f + dy, 7f + dx, 11.5f + dy); cubicTo(8f + dx, 6f + dy, 16f + dx, 6f + dy, 17f + dx, 11f + dy); cubicTo(22f + dx, 11f + dy, 22f + dx, 18f + dy, 17f + dx, 18f + dy); close() }
            fun rays(cx: Float, cy: Float, r0: Float, r1: Float) { for (i in 0 until 8) { val a = Math.PI * i / 4; val x = Math.cos(a).toFloat(); val y = Math.sin(a).toFloat(); cv.drawLine(cx + x * r0, cy + y * r0, cx + x * r1, cy + y * r1, p) } }
            when (name) {
                "Tungsten" -> { fill(); cv.drawCircle(12f, 9.5f, 6.2f, p); cv.drawRect(9.2f, 13f, 14.8f, 17f, p); line(); cv.drawLine(9.5f, 19f, 14.5f, 19f, p); cv.drawLine(10.5f, 21.5f, 13.5f, 21.5f, p) }
                "Fluorescent" -> { fill(); cv.drawRoundRect(3f, 9f, 21f, 13f, 2f, 2f, p); line(); cv.drawLine(1f, 11f, 23f, 11f, p); for (x in listOf(6f, 12f, 18f)) cv.drawLine(x, 16.5f, x, 19.5f, p); cv.drawLine(7f, 5.5f, 17f, 5.5f, p) }
                "Daylight" -> { fill(); cv.drawCircle(12f, 12f, 4.6f, p); line(); rays(12f, 12f, 7.5f, 10.5f) }
                "Cloudy" -> { fill(); cv.drawPath(cloud(0f, 0f), p) }
                "Shade" -> { // A house with its shadow.
                    fill(); cv.drawPath(Path().apply { moveTo(2f, 11f); lineTo(9f, 4f); lineTo(16f, 11f); lineTo(14f, 11f); lineTo(14f, 20f); lineTo(4f, 20f); lineTo(4f, 11f); close() }, p)
                    p.alpha = 110; cv.drawPath(Path().apply { moveTo(14f, 20f); lineTo(14f, 11f); lineTo(23f, 20f); close() }, p); p.alpha = 255 }
                "Auto" -> { fill(); p.textAlign = Paint.Align.CENTER; p.typeface = android.graphics.Typeface.DEFAULT_BOLD; p.textSize = 13f; cv.drawText("AWB", 12f, 16.6f, p) }
                "Custom" -> { line(); cv.drawLine(1f, 12f, 23f, 12f, p); fill(); cv.drawCircle(14f, 12f, 4f, p) }
                else -> { // As shot: a camera.
                    line(); cv.drawRoundRect(2f, 7f, 22f, 20f, 2f, 2f, p); cv.drawCircle(12f, 13.5f, 4f, p); cv.drawPath(Path().apply { moveTo(8f, 7f); lineTo(9.5f, 4f); lineTo(14.5f, 4f); lineTo(16f, 7f) }, p) }
            }
            cv.restore()
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
        @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.OPAQUE
    }

    // ---------- the light table ----------

    /** A strip of film lying on a light table: the glow shines round its edges and through the sprocket holes. */
    class FilmStripDrawable(private val dp: Float) : Drawable() {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(cv: Canvas) {
            val b = bounds; val w = b.width().toFloat(); val h = b.height().toFloat()
            cv.save(); cv.translate(b.left.toFloat(), b.top.toFloat())
            p.color = FILM; cv.drawRect(0f, 0f, w, h, p)
            p.color = GLOW
            val step = 11 * dp
            for (y in listOf(4 * dp, h - (EDGE + 11) * dp)) { var x = 3 * dp; while (x < w) { cv.drawRoundRect(x, y, x + 6 * dp, y + 7 * dp, 1.5f * dp, 1.5f * dp, p); x += step } }
            cv.restore()
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
        @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.OPAQUE
        companion object {
            const val FILM = 0xFF17110C.toInt(); const val GLOW = 0xFFF3EEDF.toInt(); const val PRINT = 0xFFF0B45A.toInt()
            /** The holes' row, and the edge under it where the film's name is printed (dp). */
            const val HOLES = 15; const val EDGE = 17
        }
    }
}
