package dev.spektracam

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/** Small view builders shared by the screens, so they all look alike. */
object Ui {
    // Colours come from the active theme (Theme.kt); names kept from 0.9 so every screen follows the theme.
    val INK: Int get() = Themes.current.app        // background
    val PAPER: Int get() = Themes.current.ink      // main text
    val MUTED: Int get() = Themes.current.mute
    val SOFT: Int get() = Themes.current.dim
    val ACCENT: Int get() = Themes.current.accent
    /** 1.5.154 (Tom): EV, shutter and ISO set by hand; red in every theme (not every accent is), readable on the dark shoot screen. */
    const val MANUAL = 0xFFFF4D40.toInt()
    val ON: Int get() = Themes.current.onAccent    // text/icons on an accent fill
    val CHIP: Int get() = Themes.current.c2
    val CARD: Int get() = Themes.current.card
    val C3: Int get() = Themes.current.c3
    val LINE: Int get() = Themes.current.line

    /**
     * 1.5.128 (Tom: "I still don't see a true metal and black leather colour combo"): the theme's body covering, tiled,
     * in the given background colour; null for themes without one, or when Appearance › Body texture is Plain (1.5.129).
     */
    fun leather(c: Context, base: Int = Themes.current.app): android.graphics.drawable.Drawable? {
        val kind = Themes.current.texture ?: return null
        if (c.getSharedPreferences("spektracam", Context.MODE_PRIVATE).getString(TEXTURE_PREF, "on") == "plain") return null
        // Titanium is a light finish: on the (always dark) shoot screen it stays plain.
        if ((kind == "titanium" || kind == "chrome") && Themes.current.dark) return null
        // 1.5.163: a chrome body's light palette: the page is satin chrome, finely brushed.
        val bmp = leatherTiles.getOrPut("$kind/$base") { when (kind) { "titanium" -> grainTile(base, 0.035f); "chrome" -> brushedTile(base, 256, 0.035f); else -> leatherTile(base, kind) } }
        return android.graphics.drawable.BitmapDrawable(c.resources, bmp).apply {
            setTileModeXY(android.graphics.Shader.TileMode.REPEAT, android.graphics.Shader.TileMode.REPEAT)
        }
    }
    const val TEXTURE_PREF = "bodyTexture"
    private val leatherTiles = HashMap<String, android.graphics.Bitmap>()

    /**
     * 1.5.129: embossed pebble grain. Worley cells make rounded pebbles (high in the middle, low at the seams); the
     * height is lit from the top left, so each pebble gets a bright and a dark side. Tiles without seams.
     */
    private fun leatherTile(base: Int, kind: String): android.graphics.Bitmap {
        // cells per tile, relief, horizontal stretch
        val (cells, amp, sx) = when (kind) {
            "vulcanite" -> Triple(200, 21f, 1f); "fine" -> Triple(170, 21f, 1f); "pebble" -> Triple(100, 25f, 1f)
            "pebble-s" -> Triple(130, 23f, 1f); "coarse" -> Triple(55, 27f, 1f); "grain" -> Triple(140, 21f, 1.9f)
            "matte" -> Triple(180, 15f, 1f); "tan" -> Triple(100, 23f, 1f); else -> Triple(140, 21f, 1f)
        }
        val n = 160
        val rnd = java.util.Random(1959)
        val px = FloatArray(cells) { rnd.nextFloat() * n }; val py = FloatArray(cells) { rnd.nextFloat() * n }
        val h = FloatArray(n * n)
        val r = n / Math.sqrt(cells.toDouble()).toFloat()
        for (y in 0 until n) for (x in 0 until n) {
            var d1 = 1e9f; var d2 = 1e9f
            for (i in 0 until cells) {
                var dx = Math.abs(x - px[i]); if (dx > n / 2) dx = n - dx
                var dy = Math.abs(y - py[i]); if (dy > n / 2) dy = n - dy
                dx /= sx
                val d = dx * dx + dy * dy
                if (d < d1) { d2 = d1; d1 = d } else if (d < d2) d2 = d
            }
            val e = ((Math.sqrt(d2.toDouble()) - Math.sqrt(d1.toDouble())).toFloat() / (r * 0.5f)).coerceIn(0f, 1f)
            h[y * n + x] = Math.pow(e.toDouble(), 0.55).toFloat()
        }
        val out = IntArray(n * n)
        for (y in 0 until n) for (x in 0 until n) {
            val hx = h[y * n + (x + 1) % n] - h[y * n + (x + n - 1) % n]
            val hy = h[((y + 1) % n) * n + x] - h[((y + n - 1) % n) * n + x]
            val lit = -(hx + hy) * 0.7071f            // light from the top left
            val shade = (lit * amp * 2.2f + (h[y * n + x] - 0.6f) * amp * 0.35f + (rnd.nextFloat() - 0.5f) * 2f).toInt()
            fun ch(sh: Int) = (((base shr sh) and 0xFF) + shade).coerceIn(0, 255)
            out[y * n + x] = (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }
        return android.graphics.Bitmap.createBitmap(out, n, n, android.graphics.Bitmap.Config.ARGB_8888)
    }

    /** 1.5.129: brushed metal: long horizontal streaks over [base] (or transparent white/black streaks when [base] is 0). */
    private fun brushedTile(base: Int, w: Int, strength: Float): android.graphics.Bitmap {
        val hgt = 64
        val rnd = java.util.Random(77)
        val row = FloatArray(hgt) { rnd.nextFloat() - 0.5f }
        // slow variation along each streak
        val wave = Array(hgt) { FloatArray(w) }
        for (y in 0 until hgt) { var v = 0f; for (x in 0 until w) { v = v * 0.97f + (rnd.nextFloat() - 0.5f) * 0.12f; wave[y][x] = v } }
        val out = IntArray(w * hgt)
        for (y in 0 until hgt) for (x in 0 until w) {
            val v = (row[y] * 0.8f + wave[y][x]) * strength * 255f
            out[y * w + x] = if (base == 0) {
                val a = (Math.abs(v) * 2.2f).toInt().coerceIn(0, 255)
                if (v > 0) (a shl 24) or 0xFFFFFF else (a shl 24)
            } else {
                fun ch(sh: Int) = (((base shr sh) and 0xFF) + v.toInt()).coerceIn(0, 255)
                (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
            }
        }
        return android.graphics.Bitmap.createBitmap(out, w, hgt, android.graphics.Bitmap.Config.ARGB_8888)
    }
    private var streaks: android.graphics.Bitmap? = null
    private var finestreaks: android.graphics.Bitmap? = null
    private var grains: android.graphics.Bitmap? = null

    /** 1.5.130: bead-blasted metal: fine even grain, no direction (titanium). [base] 0 = transparent white/black specks. */
    private fun grainTile(base: Int, strength: Float): android.graphics.Bitmap {
        val n = 128; val rnd = java.util.Random(31)
        val out = IntArray(n * n)
        for (i in 0 until n * n) {
            val v = (rnd.nextFloat() - 0.5f) * strength * 255f * 2f
            out[i] = if (base == 0) {
                val a = (Math.abs(v) * 2f).toInt().coerceIn(0, 255); if (v > 0) (a shl 24) or 0xFFFFFF else (a shl 24)
            } else {
                fun ch(sh: Int) = (((base shr sh) and 0xFF) + v.toInt()).coerceIn(0, 255)
                (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
            }
        }
        return android.graphics.Bitmap.createBitmap(out, n, n, android.graphics.Bitmap.Config.ARGB_8888)
    }

    /**
     * 1.5.129: the satin-chrome top plate: a vertical gradient, brushed streaks, a dark lower edge and, on SLRs, the
     * pentaprism hump rising from the middle. [radius] > 0: an inset plate (Settings header) with the cards' corners.
     */
    class PlateDrawable(private val c: Context, private val radius: Float, private val hump: Int) : android.graphics.drawable.Drawable() {
        private val t = Themes.current
        private val hi = t.plate; private val lo = blend(t.plate, 0xFF000000.toInt(), 0.72f)
        // 1.5.130: the surface follows the real body: satin chrome (fine brushing), brushed (SX-70), blasted titanium, gloss paint.
        private val streak: android.graphics.Bitmap? = when (t.metal) {
            "brushed" -> streaks ?: brushedTile(0, 256, 0.10f).also { streaks = it }
            "satin" -> finestreaks ?: brushedTile(0, 256, 0.045f).also { finestreaks = it }
            "blasted" -> grains ?: grainTile(0, 0.05f).also { grains = it }
            // 1.5.163: on a metal body's light palette the header plate is its black covering (leatherette, vulcanite...).
            "leather" -> leatherTiles.getOrPut("plate/${t.cover}/${t.plate}") { leatherTile(t.plate, t.cover ?: "matte") }
            else -> null
        }
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val sp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            streak?.let { shader = android.graphics.BitmapShader(it, android.graphics.Shader.TileMode.REPEAT, android.graphics.Shader.TileMode.REPEAT) }
        }
        private val humpH = if (hump > 0 && radius == 0f) dp(c, 9f) else 0
        override fun draw(cv: Canvas) {
            val b = bounds
            val path = android.graphics.Path()
            val top = (b.top + humpH).toFloat()
            if (radius > 0f) path.addRoundRect(RectF(b), radius, radius, android.graphics.Path.Direction.CW)
            else {
                path.addRect(b.left.toFloat(), top, b.right.toFloat(), b.bottom.toFloat(), android.graphics.Path.Direction.CW)
                if (humpH > 0) {
                    val w = dp(c, hump.toFloat()).toFloat(); val cx = b.exactCenterX()
                    val hp = android.graphics.Path().apply {
                        moveTo(cx - w / 2, top + 1); lineTo(cx - w * 0.28f, b.top.toFloat()); lineTo(cx + w * 0.28f, b.top.toFloat()); lineTo(cx + w / 2, top + 1); close()
                    }
                    path.op(hp, android.graphics.Path.Op.UNION)
                }
            }
            if (t.metal == "leather") {
                // The covering itself, with a soft shade toward the lower edge.
                cv.drawPath(path, sp)
                p.shader = android.graphics.LinearGradient(0f, b.top.toFloat(), 0f, b.bottom.toFloat(), 0x10FFFFFF, 0x30000000, android.graphics.Shader.TileMode.CLAMP)
                cv.drawPath(path, p)
            } else {
            p.shader = android.graphics.LinearGradient(0f, b.top.toFloat(), 0f, b.bottom.toFloat(), hi, lo, android.graphics.Shader.TileMode.CLAMP)
            cv.drawPath(path, p)
            if (streak != null) cv.drawPath(path, sp)
            }
            if (t.metal == "paint") {
                // Gloss enamel: a soft reflection across the upper part, no grain.
                val y0 = b.top + (b.height() - humpH) * 0.18f + humpH; val y1 = b.top + (b.height() - humpH) * 0.55f + humpH
                p.shader = android.graphics.LinearGradient(0f, y0, 0f, y1, intArrayOf(0x00FFFFFF, 0x1AFFFFFF, 0x00FFFFFF), null, android.graphics.Shader.TileMode.CLAMP)
                cv.drawPath(path, p); p.shader = null
            }
            if (t.wear != 0) drawWear(cv, path, b)
            // engraved edges: a light line on top, a dark one at the bottom
            p.shader = null; p.style = Paint.Style.STROKE; p.strokeWidth = dp(c, 1f).toFloat()
            if (radius > 0f) {
                p.color = blend(t.plateInk, t.plate, 0.45f); cv.drawPath(path, p)
            } else {
                p.color = blend(t.plateInk, t.plate, 0.55f)
                cv.drawLine(b.left.toFloat(), b.bottom - p.strokeWidth / 2, b.right.toFloat(), b.bottom - p.strokeWidth / 2, p)
                if (humpH > 0) { p.color = 0x55000000; p.strokeWidth = dp(c, 0.8f).toFloat()
                    val w = dp(c, hump.toFloat()).toFloat(); val cx = b.exactCenterX()
                    cv.drawLine(cx - w / 2, top + 1, cx - w * 0.28f, b.top.toFloat() + 0.5f, p); cv.drawLine(cx + w / 2, top + 1, cx + w * 0.28f, b.top.toFloat() + 0.5f, p) }
            }
            p.style = Paint.Style.FILL
        }
        /** Black paint worn through to the brass: rubbed patches along the edges and the corners, densest at the ends. */
        private fun drawWear(cv: Canvas, path: android.graphics.Path, b: android.graphics.Rect) {
            cv.save(); cv.clipPath(path)
            val rnd = java.util.Random(1984)
            val wp = Paint(Paint.ANTI_ALIAS_FLAG)
            val u = dp(c, 1f).toFloat()
            fun patch(x: Float, y: Float, w: Float, h: Float) {
                wp.shader = android.graphics.RadialGradient(x, y, Math.max(w, h), intArrayOf((0x9A shl 24) or (t.wear and 0xFFFFFF), (0x38 shl 24) or (t.wear and 0xFFFFFF), 0), floatArrayOf(0f, 0.5f, 1f), android.graphics.Shader.TileMode.CLAMP)
                cv.save(); cv.scale(1f, h / w, x, y); cv.drawCircle(x, y, w, wp); cv.restore()
            }
            val l = b.left.toFloat(); val r = b.right.toFloat(); val tp = b.top.toFloat() + humpH; val bt = b.bottom.toFloat()
            // the two ends, where the hands rub most
            for (i in 0 until 5) { patch(l + rnd.nextFloat() * 4 * u, tp + rnd.nextFloat() * (bt - tp), (2 + rnd.nextFloat() * 4) * u, (1 + rnd.nextFloat() * 2.5f) * u)
                patch(r - rnd.nextFloat() * 4 * u, tp + rnd.nextFloat() * (bt - tp), (2 + rnd.nextFloat() * 4) * u, (1 + rnd.nextFloat() * 2.5f) * u) }
            // the top and bottom edges: thin rubbed lines here and there
            for (i in 0 until 6) {
                patch(l + rnd.nextFloat() * (r - l), tp + 0.6f * u, (5 + rnd.nextFloat() * 14) * u, 0.7f * u)
                patch(l + rnd.nextFloat() * (r - l), bt - 1.4f * u, (5 + rnd.nextFloat() * 16) * u, 0.7f * u) }
            cv.restore()
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
        @Suppress("OVERRIDE_DEPRECATION") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }

    /** 1.5.129: a black bar with the theme's thin stripe along its bottom (Nikon F3); null without a stripe. */
    fun stripeBar(c: Context, base: Int): android.graphics.drawable.Drawable? {
        val st = Themes.current.stripe.takeIf { it != 0 } ?: return null
        return android.graphics.drawable.LayerDrawable(arrayOf(GradientDrawable().apply { setColor(st) }, GradientDrawable().apply { setColor(base) }))
            .apply { setLayerInset(1, 0, 0, 0, dp(c, 2f)) }
    }

    /** 1.5.129: the model's mark for the top plate: Leica's red dot, the Pen F's gothic F, the Zorki's Cyrillic name. */
    /**
     * 1.5.131 (Tom: "the red dot is misaligned"): the model's mark as a drawable whose bounds are the glyph's own ink
     * box, so a text view (drawableEnd) or an ImageView centres it exactly on the text's middle, not on font metrics.
     */
    fun markDrawable(c: Context, ink: Int): android.graphics.drawable.Drawable? = when (Themes.current.mark) {
        "dot" -> GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFFFF6B6B.toInt(), 0xFFD7262E.toInt(), 0xFF8E1218.toInt())).apply {
            shape = GradientDrawable.OVAL; gradientType = GradientDrawable.RADIAL_GRADIENT; gradientRadius = dp(c, 6f).toFloat(); setGradientCenter(0.35f, 0.3f)
            setSize(dp(c, 9f), dp(c, 9f)); setBounds(0, 0, dp(c, 9f), dp(c, 9f))
        }
        "F" -> GlyphMark("F", ink, TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 22f, c.resources.displayMetrics),
            androidx.core.content.res.ResourcesCompat.getFont(c, R.font.unifraktur_cook), 0f, dp(c, 1f).toFloat())
        "zorki" -> GlyphMark("\u0417\u041e\u0420\u041a\u0418\u0419-4", ink, TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 8.5f, c.resources.displayMetrics),
            Typeface.DEFAULT, 0.2f, dp(c, 1f).toFloat())
        else -> null
    }

    /** Engraved text drawn inside its own visual bounds (top of the cap height to the baseline). */
    class GlyphMark(private val text: String, ink: Int, size: Float, face: Typeface?, spacing: Float, private val drop: Float) : android.graphics.drawable.Drawable() {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; textSize = size; typeface = face; letterSpacing = spacing }
        private val hi = Paint(p).apply { color = 0x73FFFFFF }
        private val box = android.graphics.Rect().also { p.getTextBounds(text, 0, text.length, it) }
        init { setBounds(0, 0, box.width() + 2, box.height() + drop.toInt() + 1) }
        override fun getIntrinsicWidth() = box.width() + 2
        override fun getIntrinsicHeight() = box.height() + drop.toInt() + 1
        override fun draw(canvas: Canvas) {
            val x = bounds.left - box.left.toFloat() + 1; val y = bounds.top - box.top.toFloat()
            canvas.drawText(text, x, y + drop, hi); canvas.drawText(text, x, y, p)
        }
        override fun setAlpha(alpha: Int) { p.alpha = alpha; hi.alpha = alpha * 0x73 / 255 }
        override fun setColorFilter(cf: android.graphics.ColorFilter?) { p.colorFilter = cf }
        @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }

    /** The mark at the end of a text line ([tv]'s own drawableEnd), centred on the text: the shoot screen's look name. */
    fun applyMark(tv: TextView, ink: Int) {
        val raw = markDrawable(tv.context, ink) ?: return
        // A text view centres its drawables on the whole line box (ascent to descent); the eye reads the middle of the
        // capitals, a little lower. Shift the mark by the difference so it sits level with the letters.
        val fm = tv.paint.fontMetrics
        val box = if (tv.includeFontPadding) fm.bottom - fm.top else fm.descent - fm.ascent
        val base = if (tv.includeFontPadding) -fm.top else -fm.ascent
        val cap = android.graphics.Rect().also { tv.paint.getTextBounds("H", 0, 1, it) }.height()
        val off = Math.round(2 * ((base - cap / 2f) - box / 2f))
        val w = raw.bounds.width(); val h = raw.bounds.height()
        val d = object : android.graphics.drawable.Drawable() {
            override fun draw(canvas: Canvas) {
                val n = canvas.save(); canvas.translate(bounds.left.toFloat(), bounds.top + off.coerceAtLeast(0).toFloat())
                raw.setBounds(0, 0, w, h); raw.draw(canvas); canvas.restoreToCount(n)
            }
            override fun getIntrinsicWidth() = w
            override fun getIntrinsicHeight() = h + kotlin.math.abs(off)
            override fun setAlpha(alpha: Int) { raw.alpha = alpha }
            override fun setColorFilter(cf: android.graphics.ColorFilter?) { raw.colorFilter = cf }
            @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        }.apply { setBounds(0, 0, w, h + kotlin.math.abs(off)) }
        tv.setCompoundDrawablesRelative(null, null, d, null); tv.compoundDrawablePadding = dp(tv.context, 9f)
        tv.gravity = Gravity.CENTER_VERTICAL or Gravity.START
    }

    /** The mark as a vertically centred view for a horizontal row (Settings header). */
    fun markView(c: Context, ink: Int): View? = markDrawable(c, ink)?.let { d ->
        ImageView(c).apply {
            setImageDrawable(d); scaleType = ImageView.ScaleType.CENTER
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(c, 8f); marginEnd = dp(c, 8f); gravity = Gravity.CENTER_VERTICAL }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
    }

    /**
     * 1.5.163 (Tom: "some writings in settings don't follow the accent colour"): platform widgets take the fixed red of
     * android:colorAccent (text fields' line, cursor and selection handles, check boxes, progress bars, links). This
     * dresses them in the current accent; run on every layout of a screen (Themes.apply) and on dialogs.
     */
    private val accentized = java.util.WeakHashMap<View, Int>()
    fun accentize(v: View) {
        if (v is ViewGroup) for (i in 0 until v.childCount) accentize(v.getChildAt(i))
        if (accentized[v] == ACCENT) return
        accentized[v] = ACCENT
        val acc = ColorStateList.valueOf(ACCENT)
        when (v) {
            is android.widget.EditText -> {
                // 1.5.166 (Tom: unreadable): never the background: Settings' fields draw their own dark surface, and a tint
                // filled it solid accent. Only the cursor, the handles and the selection take the accent.
                v.highlightColor = (ACCENT and 0x00FFFFFF) or 0x55000000
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    v.textCursorDrawable = GradientDrawable().apply { setColor(ACCENT); setSize(dp(v.context, 2f), 1) }
                    v.textSelectHandle?.mutate()?.setTint(ACCENT); v.textSelectHandleLeft?.mutate()?.setTint(ACCENT); v.textSelectHandleRight?.mutate()?.setTint(ACCENT)
                }
            }
            is android.widget.CompoundButton -> if (v !is android.widget.Switch && v.buttonTintList == null) v.buttonTintList = acc
            is SeekBar -> {}   // sliders draw their own track and thumb in the theme
            is android.widget.ProgressBar -> if (v.progressDrawable !is GradientDrawable) {
                if (v.progressTintList == null) v.progressTintList = acc
                if (v.indeterminateTintList == null) v.indeterminateTintList = acc
            }
            else -> {}
        }
        if (v is TextView) v.setLinkTextColor(ACCENT_TEXT)
    }

    /** Mix of [a] and [b] (t = share of a). */
    fun blend(a: Int, b: Int, t: Float): Int {
        fun ch(sh: Int) = ((((a shr sh) and 0xFF) * t + ((b shr sh) and 0xFF) * (1 - t)).toInt()).coerceIn(0, 255)
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }
    /**
     * 1.5.3: selected chips and segments are tinted with the accent and edged in it, not filled solid (Tom: "some of
     * the accents are a bit overbearing", on Darkroom's red). Solid accent stays for the one main action on a screen.
     */
    val SEL_FILL: Int get() = blend(ACCENT, CHIP, 0.26f)
    /** Accent for text and icons on the theme's background: lifted toward the text colour on dark themes. */
    val ACCENT_TEXT: Int get() = if (Themes.current.dark) blend(ACCENT, PAPER, 0.8f) else ACCENT

    /** Titles and emphasis: IBM Plex Sans SemiBold (was condensed bold). */
    val condensed: Typeface get() = Fonts.sansSemi
    /** Values (EV, shutter speed, ISO, K, counters): IBM Plex Mono. */
    val mono: Typeface get() = Fonts.monoMedium
    fun loadFonts(c: Context) = Fonts.load(c)

    /** Crisp corners (1.0): controls 6 dp, cards 10 dp. 1.5.127: each theme sets its own (camera bodies 0–8 dp). */
    val R_CONTROL: Float get() = Themes.current.rControl
    val R_CARD: Float get() = Themes.current.rCard

    /**
     * 1.5.127: the satin-chrome top plate of the chrome camera themes (shoot screen's top bar, Settings header):
     * the plate colour with a darker hairline under it.
     */
    /** The top plate (1.5.127); 1.5.129: brushed satin chrome with the prism hump on SLR themes. [radius] > 0: inset header. */
    fun plate(c: Context, radius: Float = 0f): android.graphics.drawable.Drawable? {
        if (Themes.current.plate == 0) return null
        return PlateDrawable(c, radius, Themes.current.hump)
    }
    /** A control sitting on the top plate: a slightly darker chrome, edged. */
    fun onPlate(c: Context, oval: Boolean = false): GradientDrawable {
        val t = Themes.current
        return GradientDrawable().apply {
            if (oval) shape = GradientDrawable.OVAL else cornerRadius = dp(c, R_CONTROL).toFloat()
            setColor(blend(t.plateInk, t.plate, 0.08f)); setStroke(dp(c, 1f), blend(t.plateInk, t.plate, 0.3f))
        }
    }

    fun dp(c: Context, v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.resources.displayMetrics).toInt()

    fun rounded(color: Int, radiusPx: Float, strokeColor: Int = 0, strokePx: Int = 0) = GradientDrawable().apply {
        setColor(color); cornerRadius = radiusPx
        if (strokePx > 0) setStroke(strokePx, strokeColor)
    }

    fun label(c: Context, text: String, size: Float = 12f, color: Int = SOFT) = TextView(c).apply {
        this.text = text; textSize = size; setTextColor(color)
    }

    fun caps(c: Context, text: String, color: Int = MUTED) = TextView(c).apply {
        this.text = text.uppercase(); textSize = 10f; letterSpacing = 0.14f; setTextColor(color)
    }

    /** A rounded chip; [on] = selected (accent background). */
    /** 1.5.131: a chip with a small drawing before its text (camera themes: the body's outline), tinted like the text. */
    fun iconChip(c: Context, text: String, icon: Int?, on: Boolean, heightDp: Float = 36f, onClick: () -> Unit) = chip(c, text, on, heightDp, onClick).apply {
        icon?.let { c.getDrawable(it)?.mutate() }?.let { d ->
            d.setTint(if (on) ACCENT_TEXT else SOFT)
            d.setBounds(0, 0, dp(c, 22f), dp(c, 13f))
            setCompoundDrawables(d, null, null, null); compoundDrawablePadding = dp(c, 7f)
            setPadding(dp(c, 10f), 0, dp(c, 13f), 0)
        }
    }

    /** The language choice (1.5.160): Automatic on its own line, the languages below it in equal widths. */
    fun languages(c: Context, current: String, onPick: (String) -> Unit): View = vstack(c, 6f).apply {
        val on = Tr.CHOICES.firstOrNull { it.first == current }?.first ?: "auto"
        for (part in listOf(Tr.CHOICES.take(1), Tr.CHOICES.drop(1))) addView(LinearLayout(c).apply {
            part.forEachIndexed { i, (code, name) ->
                addView(chip(c, name, code == on) { if (code != on) onPick(code) }.apply { setPadding(dp(c, 4f), 0, dp(c, 4f), 0) },
                    LinearLayout.LayoutParams(0, dp(c, 38f), 1f).apply { if (i > 0) marginStart = dp(c, 6f) })
            }
        }, matchWrap())
    }

    fun chip(c: Context, text: String, on: Boolean, heightDp: Float = 36f, onClick: () -> Unit) = TextView(c).apply {
        this.text = text
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(PAPER)
        background = rounded(if (on) SEL_FILL else CHIP, dp(c, R_CONTROL).toFloat(), if (on) ACCENT else LINE, dp(c, 1f))
        setPadding(dp(c, 13f), 0, dp(c, 13f), 0)
        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END // a chip never wraps onto a second line
        isSelected = on
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(c, heightDp)).apply { marginEnd = dp(c, 6f) }
    }

    /** One horizontally scrolling row of views. */
    /** A sideways strip; it scrolls by itself when something is dragged to its ends (1.2.1). */
    fun strip(c: Context, views: List<View>): HorizontalScrollView = DragHScrollView(c).apply {
        isHorizontalScrollBarEnabled = false
        addView(LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; views.forEach { addView(it) } })
    }

    /** A wrapping-free row of equal-width chips (for 2–4 choices). */
    fun segmented(c: Context, names: List<String>, selected: Int, onPick: (Int) -> Unit): LinearLayout =
        LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            names.forEachIndexed { i, n ->
                addView(chip(c, n, i == selected, 34f) { onPick(i) }.apply {
                    // Equal-width buttons: shrink the text 1-2sp before ever clipping ("AE + AF" used to break onto two lines).
                    setPadding(dp(c, 4f), 0, dp(c, 4f), 0)
                    setAutoSizeTextTypeUniformWithConfiguration(10, 13, 1, TypedValue.COMPLEX_UNIT_SP)
                    layoutParams = LinearLayout.LayoutParams(0, dp(c, 34f), 1f).apply { marginEnd = if (i < names.lastIndex) dp(c, 4f) else 0 }
                    background = rounded(if (i == selected) SEL_FILL else CHIP, dp(c, R_CONTROL).toFloat(), if (i == selected) ACCENT else LINE, dp(c, 1f))
                })
            }
        }

    /**
     * Label · slider · value. [min]..[max] are the shown units; [onChange] fires while dragging,
     * [onDone] when released. Tapping the value resets to [default].
     * 1.5.20 (Tom: sliders moved by accident): [step] 0 = automatic, 5 for wide ranges (40 units or more, the % sliders),
     * 1 for short ones (EV thirds, warmth/tint, ±5 tone sliders). A stored value off the grid stays as it is until moved.
     */
    /** 1.5.20: Settings › Appearance › Sliders: − / + buttons instead of a slider bar (pref sliderButtons). */
    @Volatile var sliderButtons = false

    fun slider(
        c: Context, name: String, min: Int, max: Int, value: Int, default: Int,
        fmt: (Int) -> String = { signed(it, min < 0) },
        labelWidthDp: Float = 92f,
        valueWidthDp: Float = 44f,
        step: Int = 0,
        onDone: (Int) -> Unit = {},
        /** 1.5.92: a value the active look sets: drawn as an accent tick on the track. */
        mark: Int? = null,
        onChange: (Int) -> Unit,
    ): LinearLayout {
        val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val valueView = TextView(c).apply {
            textSize = 15f; typeface = mono; gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setTextColor(if (value != default) ACCENT else PAPER); text = fmt(value)
            contentDescription = "Reset $name"
        }
        val st = if (step > 0) step else if (max - min >= 40) 5 else 1
        fun toV(p: Int) = (min + p * st).coerceAtMost(max)
        fun toP(v: Int) = Math.round((v - min) / st.toFloat())
        val bar = (if (mark == null) SeekBar(c) else object : SeekBar(c) {
            private val tick = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = ACCENT }
            override fun onDraw(cv: android.graphics.Canvas) {
                val w = width - paddingLeft - paddingRight
                val x = paddingLeft + w * (((mark ?: min).coerceIn(min, max) - min) / (max - min).toFloat())
                val h = dp(c, 7f).toFloat(); val cy = height / 2f; val hw = dp(c, 1.5f).toFloat()
                cv.drawRoundRect(x - hw, cy - h, x + hw, cy + h, hw, hw, tick)
                super.onDraw(cv)
            }
        }).apply {
            if (mark != null) contentDescription = "$name, the look's value " + fmt(mark)
            this.max = (max - min + st - 1) / st
            progress = toP(value)
            progressTintList = ColorStateList.valueOf(ACCENT)
            thumbTintList = ColorStateList.valueOf(PAPER)
            progressBackgroundTintList = ColorStateList.valueOf(MUTED)
            if (mark == null) contentDescription = name
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    val v = toV(p)
                    valueView.text = fmt(v)
                    valueView.setTextColor(if (v != default) ACCENT else PAPER)
                    onChange(v)
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                // 1.5.74: posted. onDone often rebuilds the panel holding this slider; removing it while it still handles
                // its own touch crashed the app (Tom: changing a filter's strength closed Safelight).
                override fun onStopTrackingTouch(sb: SeekBar) { val v = toV(sb.progress); sb.post { onDone(v) } }
            })
        }
        // 1.5.20 (Tom): double tap the slider or its value to reset; hold the value to type an exact number.
        fun setExact(v: Int) {
            val x = v.coerceIn(min, max)
            bar.progress = toP(x)   // fires onChange with the nearest step…
            valueView.text = fmt(x); valueView.setTextColor(if (x != default) ACCENT else PAPER)
            if (toV(toP(x)) != x) onChange(x)   // …then the exact value
            onDone(x)
        }
        val gd = android.view.GestureDetector(c, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: android.view.MotionEvent) = true
            override fun onDoubleTap(e: android.view.MotionEvent): Boolean { setExact(default); return true }
            override fun onLongPress(e: android.view.MotionEvent) {
                valueView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                val input = android.widget.EditText(c).apply {
                    inputType = android.text.InputType.TYPE_CLASS_NUMBER or (if (min < 0) android.text.InputType.TYPE_NUMBER_FLAG_SIGNED else 0)
                    setText(bar.let { toV(it.progress) }.toString()); selectAll(); setSingleLine()
                }
                val d = TrAlert(c).setTitle(name).setMessage("$min to $max")
                    .setView(android.widget.FrameLayout(c).apply { setPadding(dp(c, 20f), dp(c, 8f), dp(c, 20f), 0); addView(input) })
                    .setPositiveButton("OK") { _, _ -> input.text.toString().trim().removePrefix("+").toIntOrNull()?.let { setExact(it) } }
                    .setNegativeButton("Cancel", null).create()
                d.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
                d.show()
            }
        })
        valueView.setOnTouchListener { _, e -> gd.onTouchEvent(e) }
        val barTap = DoubleTap.Detector(c)
        @Suppress("ClickableViewAccessibility")
        bar.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> barTap.down(e)
                android.view.MotionEvent.ACTION_UP -> if (barTap.up(e)) bar.post { setExact(default) }
            }
            false   // the SeekBar still handles the touch
        }
        if (labelWidthDp > 0) row.addView(label(c, name), LinearLayout.LayoutParams(dp(c, labelWidthDp), ViewGroup.LayoutParams.WRAP_CONTENT))
        if (sliderButtons) {
            // The bar still holds the value; − and + move it one step (held: keeps going).
            fun stepBtn(txt: String, d: Int) = chip(c, txt, false, 36f) {}.apply {
                textSize = 18f; minWidth = dp(c, 48f)
                val h = android.os.Handler(android.os.Looper.getMainLooper())
                val rep = object : Runnable { override fun run() { bar.progress = (bar.progress + d).coerceIn(0, bar.max); h.postDelayed(this, 90) } }
                setOnTouchListener { v, e ->
                    when (e.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN -> { v.isPressed = true; bar.progress = (bar.progress + d).coerceIn(0, bar.max); h.postDelayed(rep, 450) }
                        android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> { v.isPressed = false; h.removeCallbacks(rep); val x = toV(bar.progress); v.post { onDone(x) } }
                    }
                    true
                }
                contentDescription = (if (d < 0) "Less " else "More ") + name
            }
            row.addView(stepBtn("−", -1))
            valueView.gravity = Gravity.CENTER
            row.addView(valueView, LinearLayout.LayoutParams(0, dp(c, 36f), 1f))
            row.addView(stepBtn("+", 1))
        } else {
            row.addView(bar, LinearLayout.LayoutParams(0, dp(c, 36f), 1f))
            row.addView(valueView, LinearLayout.LayoutParams(dp(c, valueWidthDp), dp(c, 36f)))
        }
        return row
    }

    /** One option of an icon row: a drawable ([iconRes]), a frame-shape icon ([aspect] > 0), or text only. */
    class IconOpt(val label: String, val iconRes: Int = 0, val aspect: Float = 0f)

    /** Draws a small stroked landscape rectangle of the given long:short [aspect]. */
    private class RatioIcon(c: Context, private val aspect: Float, color: Int) : View(c) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(c, 1.6f).toFloat(); this.color = color }
        override fun onDraw(canvas: Canvas) {
            val inset = paint.strokeWidth / 2
            val w = width - 2 * inset
            val h = minOf(height - 2 * inset, w / aspect)
            val top = (height - h) / 2
            canvas.drawRoundRect(RectF(inset, top, inset + w, top + h), 2f, 2f, paint)
        }
    }

    /** A 46dp-high button: 20dp icon above a one-line 11sp label. Returns the view and a function that repaints it for a new state. */
    private fun iconButton(c: Context, o: IconOpt, on: Boolean): Pair<LinearLayout, (Boolean) -> Unit> {
        val tv = TextView(c).apply {
            text = o.label; textSize = 11f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; gravity = Gravity.CENTER
            setAutoSizeTextTypeUniformWithConfiguration(8, 11, 1, TypedValue.COMPLEX_UNIT_SP)
        }
        val icon: View? = when {
            o.aspect > 0f -> RatioIcon(c, o.aspect, if (on) ON else PAPER)
            o.iconRes != 0 -> ImageView(c).apply { setImageResource(o.iconRes) }
            else -> null
        }
        val box = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            icon?.let { addView(it, LinearLayout.LayoutParams(dp(c, 20f), dp(c, 20f)).apply { gravity = Gravity.CENTER_HORIZONTAL }) }
            addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            contentDescription = o.label
        }
        val paint = { v: Boolean ->
            box.background = rounded(if (v) ACCENT else CHIP, dp(c, R_CONTROL).toFloat(), if (v) ACCENT else LINE, dp(c, 1f))
            box.isSelected = v
            tv.setTextColor(if (v) ON else PAPER)
            (icon as? ImageView)?.imageTintList = ColorStateList.valueOf(if (v) ON else PAPER)
        }
        paint(on)
        return box to paint
    }

    /** Standalone toggle button in the icon style; [onToggle] gets the new state. */
    fun iconToggle(c: Context, o: IconOpt, on: Boolean, widthDp: Float, onToggle: (Boolean) -> Unit): View {
        var state = on
        val (box, paint) = iconButton(c, o, on)
        box.setOnClickListener { state = !state; paint(state); onToggle(state) }
        box.layoutParams = LinearLayout.LayoutParams(dp(c, widthDp), dp(c, 46f))
        return box
    }

    private fun iconRow(c: Context, label: String?, buttons: List<View>): LinearLayout = LinearLayout(c).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        if (label != null) addView(label(c, label), LinearLayout.LayoutParams(dp(c, 74f), ViewGroup.LayoutParams.WRAP_CONTENT))
        buttons.forEachIndexed { i, b ->
            addView(b, LinearLayout.LayoutParams(0, dp(c, 46f), 1f).apply { marginEnd = if (i < buttons.lastIndex) dp(c, 4f) else 0 })
        }
    }

    /** Equal-width icon buttons, one selected; the row is usually rebuilt by [onPick]'s caller. */
    fun iconSegmented(c: Context, label: String?, items: List<IconOpt>, selected: Int, onPick: (Int) -> Unit): LinearLayout =
        iconRow(c, label, items.mapIndexed { i, o ->
            iconButton(c, o, i == selected).first.apply { setOnClickListener { onPick(i) } }
        })

    /** Equal-width icon buttons that toggle independently (Lock, Show rows). */
    fun iconToggles(c: Context, label: String?, items: List<IconOpt>, states: List<Boolean>, onToggle: (Int, Boolean) -> Unit): LinearLayout =
        iconRow(c, label, items.mapIndexed { i, o ->
            var on = states[i]
            val (box, paint) = iconButton(c, o, on)
            box.setOnClickListener { on = !on; paint(on); onToggle(i, on) }
            box
        })

    /**
     * The three Format rows (Save / Colour / Quality), shared by the tray and Settings so they can't drift.
     * [onRawEnabled] runs when RAW is chosen while Develop-from-RAW was off; [onChanged] after every pick.
     */
    fun formatRows(c: Context, prefs: android.content.SharedPreferences, onRawEnabled: () -> Unit, onChanged: () -> Unit): List<View> {
        val raw = prefs.getBoolean("keepDng", true) && prefs.getBoolean("useRaw", true)
        val save = iconSegmented(c, "Save", listOf(IconOpt("JPEG", R.drawable.ic_m_jpeg), IconOpt("JPEG + RAW", R.drawable.ic_m_raw)), if (raw) 1 else 0) { i ->
            val wasRaw = prefs.getBoolean("useRaw", true)
            prefs.edit().putBoolean("keepDng", i == 1).apply { if (i == 1) putBoolean("useRaw", true) }.apply()
            if (i == 1 && !wasRaw) onRawEnabled()
            onChanged()
        }
        val p3 = prefs.getString("colorSpace", "srgb") == "p3"
        val colour = iconSegmented(c, "Colour", listOf(IconOpt("sRGB", R.drawable.ic_m_srgb), IconOpt("Display P3", R.drawable.ic_m_p3)), if (p3) 1 else 0) { i ->
            prefs.edit().putString("colorSpace", if (i == 1) "p3" else "srgb").apply(); onChanged()
        }
        val q = prefs.getInt("jpegQuality", 95)
        val quality = iconSegmented(c, "Quality", listOf(IconOpt("Standard", R.drawable.ic_m_q1), IconOpt("Fine", R.drawable.ic_m_q2), IconOpt("Max", R.drawable.ic_m_q3)),
            if (q < 93) 0 else if (q < 98) 1 else 2) { i ->
            prefs.edit().putInt("jpegQuality", intArrayOf(90, 95, 100)[i]).apply(); onChanged()
        }
        return listOf(save, colour, quality)
    }

    /** Label · [−] value [+], for small whole-number settings. [onChange] gets the new value (already inside [min]..[max]). */
    fun stepper(c: Context, label: String, value: Int, min: Int, max: Int, labelColor: Int = SOFT, onChange: (Int) -> Unit): LinearLayout {
        fun btn(t: String, desc: String, enabled: Boolean, target: Int) = TextView(c).apply {
            text = t; textSize = 18f; gravity = Gravity.CENTER; setTextColor(PAPER); contentDescription = desc
            background = rounded(CHIP, dp(c, R_CONTROL).toFloat(), LINE, dp(c, 1f)); alpha = if (enabled) 1f else 0.3f
            if (enabled) setOnClickListener { onChange(target) }
        }
        return LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(label(c, label, 12f, labelColor), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(btn("\u2212", "Fewer: $label", value > min, value - 1), LinearLayout.LayoutParams(dp(c, 40f), dp(c, 34f)))
            addView(TextView(c).apply { text = "$value"; textSize = 15f; typeface = mono; gravity = Gravity.CENTER; setTextColor(PAPER) },
                LinearLayout.LayoutParams(dp(c, 36f), dp(c, 34f)))
            addView(btn("+", "More: $label", value < max, value + 1), LinearLayout.LayoutParams(dp(c, 40f), dp(c, 34f)))
        }
    }

    /**
     * Layout of the Looks tray (Grid / Row / List) and how many looks fit per page, shared by the tray's
     * inline panel and the LAYOUT tab of the Looks screen. [onChanged] runs after every change.
     */
    fun looksLayoutPanel(c: Context, store: Store, onChanged: () -> Unit): LinearLayout {
        val layouts = Store.LOOKS_LAYOUTS
        val cur = store.looksLayout
        val col = vstack(c, 8f)
        // 1.5.90 (Tom): subfolders off by default: each folder is one set of looks.
        col.addView(segmented(c, listOf("Folders", "With subfolders"), if (store.looksSubfolders) 1 else 0) { store.looksSubfolders = it == 1; onChanged() })
        col.addView(segmented(c, listOf("Film strip", "Grid", "Row", "List"), layouts.indexOf(cur)) { store.looksLayout = layouts[it]; onChanged() })
        col.addView(stepper(c, "Rows in the grid", store.looksGridRows, LooksDensity.GRID_ROWS.first, LooksDensity.GRID_ROWS.last, if (cur == "grid") ACCENT else SOFT) { store.looksGridRows = it; onChanged() })
        col.addView(stepper(c, "Looks across (grid and row)", store.looksGridCols, LooksDensity.GRID_COLS.first, LooksDensity.GRID_COLS.last, if (cur != "list") ACCENT else SOFT) { store.looksGridCols = it; onChanged() })
        col.addView(stepper(c, "Rows in the list", store.looksListRows, LooksDensity.LIST_ROWS.first, LooksDensity.LIST_ROWS.last, if (cur == "list") ACCENT else SOFT) { store.looksListRows = it; onChanged() })
        return col
    }

    /** Placeholder swatch colour of a film base until the look's thumbnail is rendered. */
    fun stockColour(baseId: String): Int {
        if (baseId == "neutral") return 0xFF5A5650.toInt()
        if (baseId == PHONE_BASE.id) return 0xFF4E626B.toInt()
        val h = ((baseId.hashCode() and 0x7fffffff) % 360).toFloat()
        return android.graphics.Color.HSVToColor(floatArrayOf(h, 0.42f, 0.72f))
    }

    fun signed(v: Int, withSign: Boolean = true): String =
        if (!withSign) v.toString() else when { v > 0 -> "+$v"; v < 0 -> "−${-v}"; else -> "±0" }

    fun vstack(c: Context, gapDp: Float = 0f) = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        if (gapDp > 0) {
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            dividerDrawable = GradientDrawable().apply { setSize(1, dp(c, gapDp)); setColor(0) }
        }
    }

    fun matchWrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
}
