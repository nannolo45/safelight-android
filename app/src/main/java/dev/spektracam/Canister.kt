package dev.spektracam

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable

/**
 * 1.5.103 (Tom): a drawn 35 mm film canister for every look, shown on the look tiles instead of the photo
 * preview when Settings › Looks & Lab › Look tiles is Film canister. Colours only hint at the film's maker
 * (no logos or brand marks): the body and band come from the look's name, else from its base stock.
 */
object Canister {
    /** Body, band and an optional thin accent stripe (0 = none). */
    data class Style(val body: Int, val band: Int, val accent: Int = 0)

    private fun c(v: Long) = v.toInt()

    // 1.5.107 (Tom: closer to the real cassettes, consistent by brand). Each maker keeps one design and the stock
    // changes only its colours: Kodak = yellow trade dress (Portra cream/gold, pro B&W black), Kodak motion
    // picture = grey can with the stock's label colour, Fujifilm = green (pro films white, Fujichrome by stock),
    // Ilford = white with black (Delta black with white), CineStill = full colour with a black band.
    private val K_YELLOW = c(0xFFF4B61A); private val K_RED = c(0xFFD2301F); private val BLACK = c(0xFF161616); private val WHITE = c(0xFFF3F1EC)
    private val F_GREEN = c(0xFF1E8A4C); private val CINE_GREY = c(0xFF4A4C50)

    /** Name keywords → colours, first match wins (looks are named after the film they emulate). */
    private val BY_NAME: List<Pair<List<String>, Style>> = listOf(
        // Not films: Leica-inspired looks in plain black.
        listOf("l ·") to Style(BLACK, c(0xFF9A9A9A)),
        // CineStill: full-colour cassettes, black band.
        listOf("cinestill 800t") to Style(c(0xFFC8312B), BLACK, WHITE),
        listOf("cinestill 400d") to Style(c(0xFFE7883A), BLACK, WHITE),
        listOf("cinestill 50d") to Style(c(0xFFF2C230), BLACK, WHITE),
        // Kodak motion picture (Vision3, Verita, Double-X): grey can, label colour by stock.
        listOf("double-x") to Style(CINE_GREY, WHITE, BLACK),
        listOf("50d") to Style(CINE_GREY, c(0xFFF0B323), K_RED),
        listOf("250d") to Style(CINE_GREY, c(0xFFE8833A), K_RED),
        listOf("200t") to Style(CINE_GREY, c(0xFF3B6FB8), K_RED),
        listOf("500t") to Style(CINE_GREY, c(0xFF9E2F45), K_RED),
        listOf("verita") to Style(CINE_GREY, c(0xFFE9E1CF), K_RED),
        // Kodak still films: yellow trade dress.
        listOf("portra") to Style(c(0xFFF2ECDF), c(0xFFE0A72A), BLACK),
        listOf("ektar") to Style(K_YELLOW, K_RED, BLACK),
        listOf("gold 2") to Style(K_YELLOW, c(0xFFE07A1F), K_RED),
        listOf("ultramax") to Style(K_YELLOW, c(0xFF3B4BA8), K_RED),
        listOf("colorplus") to Style(K_YELLOW, K_RED, c(0xFF3B4BA8)),
        listOf("pro image") to Style(K_YELLOW, c(0xFF2E9A8E), K_RED),
        listOf("tri-x") to Style(K_YELLOW, BLACK, K_RED),
        listOf("t-max") to Style(BLACK, K_YELLOW, K_RED),
        listOf("kodachrome") to Style(K_YELLOW, K_RED, BLACK),
        listOf("ektachrome", "elite chrome") to Style(BLACK, K_YELLOW, c(0xFF2F7FD0)),
        // Fujifilm: green; pro negatives white with green; Fujichrome by stock; Acros black.
        listOf("400h", "160ns", "industrial") to Style(WHITE, F_GREEN, BLACK),
        listOf("natura") to Style(BLACK, F_GREEN, c(0xFFB0303A)),
        listOf("velvia") to Style(c(0xFF7A2E73), WHITE, F_GREEN),
        listOf("provia") to Style(c(0xFF2668B0), WHITE, F_GREEN),
        listOf("astia") to Style(c(0xFFC85E86), WHITE, F_GREEN),
        listOf("acros", "neopan") to Style(BLACK, F_GREEN, WHITE),
        listOf("c200", "superia", "x-tra", "fuji") to Style(F_GREEN, WHITE, c(0xFFD2301F)),
        // Ilford / Harman: white with black; Delta black with white.
        listOf("delta") to Style(BLACK, WHITE, c(0xFFE4572E)),
        listOf("phoenix") to Style(c(0xFFE86A2E), BLACK, WHITE),
        listOf("hp5", "fp4", "pan f", "ortho", "ilford") to Style(WHITE, BLACK, c(0xFFE4572E)),
        // Others.
        listOf("fomapan") to Style(c(0xFF2F5FA8), WHITE),
        listOf("agfa", "apx") to Style(c(0xFFD63B2F), WHITE),
        // 1.5.181: infrared and odd films.
        listOf("aerochrome") to Style(c(0xFFD6265E), K_YELLOW, BLACK),
        listOf("hie ") to Style(BLACK, K_YELLOW, c(0xFFB3123A)),
        listOf("rollei") to Style(BLACK, c(0xFFB3123A), WHITE),
        listOf("sfx") to Style(WHITE, c(0xFFB3123A), BLACK),
        listOf("infrared") to Style(c(0xFFD9A520), BLACK, c(0xFF2F5FA8)),
        listOf("redscale") to Style(c(0xFFC23A16), c(0xFFF08A2C), BLACK),
        listOf("lomochrome purple") to Style(c(0xFF7B3FA0), c(0xFFE7E2D2)),
        listOf("lomochrome turquoise") to Style(c(0xFF1F9AA0), c(0xFFE7E2D2)),
        listOf("lomochrome") to Style(c(0xFF5E7F5A), c(0xFFE7E2D2)),
        listOf("lomography") to Style(BLACK, c(0xFFE04E39), c(0xFF3BA4D8)),
    )

    fun style(name: String, base: String): Style {
        val n = name.lowercase()
        BY_NAME.firstOrNull { (keys, _) -> keys.any { n.contains(it) } }?.let { return it.second }
        // A look named something else (moods, your own): its base stock's canister.
        val stock = STOCKS.firstOrNull { it.id == base }?.name?.lowercase()
        if (stock != null) BY_NAME.firstOrNull { (keys, _) -> keys.any { stock.contains(it) } }?.let { return it.second }
        return Style(c(0xFF5A5650), c(0xFFF2E2DC))
    }

    fun drawable(e: LookEntry): Drawable {
        val k = LookTypes.kind(e)
        if (e.recipe.phone) return PhoneTileDrawable(LookTypes.colour(LookTypes.homeSet(k)))
        return CanisterDrawable(style(e.name, e.recipe.base), if (k.iso > 0) k.iso.toString() else "", LookTypes.colour(LookTypes.homeSet(k)))
    }
}

/** A canister standing up with its film leader out to the right, on a dark ground with the type's colour edge on top. */
class CanisterDrawable(private val st: Canister.Style, private val iso: String, private val typeColour: Int) : Drawable() {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()

    private fun lum(c: Int) = (0.2126f * ((c shr 16) and 255) + 0.7152f * ((c shr 8) and 255) + 0.0722f * (c and 255)) / 255f
    private fun shade(c: Int, f: Float): Int {
        fun ch(v: Int) = (v * f).toInt().coerceIn(0, 255)
        return (c and 0xFF000000.toInt()) or (ch((c shr 16) and 255) shl 16) or (ch((c shr 8) and 255) shl 8) or ch(c and 255)
    }

    override fun draw(cv: Canvas) {
        val b = bounds
        val w = b.width().toFloat(); val h = b.height().toFloat()
        if (w <= 0 || h <= 0) return
        cv.save(); cv.translate(b.left.toFloat(), b.top.toFloat())
        p.shader = null; p.style = Paint.Style.FILL
        p.color = 0xFF1A1312.toInt(); cv.drawRect(0f, 0f, w, h, p)
        // A 135 cassette standing up: about 0.6 of its height wide, the spool knob on top, the leader out of the felt lip.
        val ch = h * 0.74f; val cw = minOf(ch * 0.6f, w * 0.48f)
        val cx = w * 0.42f; val top = (h - ch) / 2f + h * 0.06f
        val left = cx - cw / 2f; val right = cx + cw / 2f; val bottom = top + ch
        val cap = ch * 0.075f
        val bodyTop = top + cap; val bodyBot = bottom - cap
        // Leader with sprocket holes and the cut tongue.
        val ly = bodyTop + ch * 0.06f; val lh = (bodyBot - bodyTop) - ch * 0.12f
        val lx1 = minOf(w - w * 0.03f, right + cw * 0.7f)
        p.color = 0xFF4A2A12.toInt()
        val leader = android.graphics.Path().apply {
            moveTo(right, ly); lineTo(lx1 - cw * 0.12f, ly); quadTo(lx1, ly + lh * 0.1f, lx1, ly + lh * 0.35f)
            lineTo(lx1, ly + lh); lineTo(right, ly + lh); close()
        }
        cv.drawPath(leader, p)
        p.color = 0xFF1C0F06.toInt()
        val hole = lh * 0.06f
        for (edge in listOf(ly + hole * 0.6f, ly + lh - hole * 1.6f)) {
            var x = right + cw * 0.08f
            while (x < lx1 - cw * 0.2f) { cv.drawRect(x, edge, x + hole * 1.1f, edge + hole, p); x += hole * 2f }
        }
        // Spool knob.
        p.shader = LinearGradient(cx - cw * 0.14f, 0f, cx + cw * 0.14f, 0f, intArrayOf(0xFF3A3A3A.toInt(), 0xFF9A9A9A.toInt(), 0xFF2E2E2E.toInt()), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
        r.set(cx - cw * 0.14f, top - cap * 1.5f, cx + cw * 0.14f, top + cap * 0.2f); cv.drawRoundRect(r, cap * 0.25f, cap * 0.25f, p)
        // Body, shaded like a cylinder.
        p.shader = LinearGradient(left, 0f, right, 0f, intArrayOf(shade(st.body, 0.6f), shade(st.body, 1.06f), st.body, shade(st.body, 0.66f)),
            floatArrayOf(0f, 0.3f, 0.6f, 1f), Shader.TileMode.CLAMP)
        cv.drawRect(left, bodyTop, right, bodyBot, p)
        // Band, and the thin accent stripe under it.
        fun stripe(col: Int, y0: Float, y1: Float) {
            p.shader = LinearGradient(left, 0f, right, 0f, intArrayOf(shade(col, 0.6f), shade(col, 1.06f), col, shade(col, 0.66f)), floatArrayOf(0f, 0.3f, 0.6f, 1f), Shader.TileMode.CLAMP)
            cv.drawRect(left, y0, right, y1, p)
        }
        val bandTop = bodyTop + (bodyBot - bodyTop) * 0.52f; val bandH = (bodyBot - bodyTop) * 0.16f
        stripe(st.band, bandTop, bandTop + bandH)
        if (st.accent != 0) stripe(st.accent, bandTop + bandH, bandTop + bandH * 1.3f)
        // DX code: the silver and black checker by the bottom cap.
        p.shader = null
        val dxTop = bodyBot - (bodyBot - bodyTop) * 0.13f; val dxH = (bodyBot - bodyTop) * 0.1f
        val sq = (right - left) / 8f
        for (col in 0 until 8) for (row in 0 until 2) {
            val silver = (col * 3 + row * 5 + iso.length) % 3 != 0 || row == 0 && col % 2 == 0
            p.color = if (silver) 0xFFC9C9C9.toInt() else 0xFF202020.toInt()
            cv.drawRect(left + col * sq, dxTop + row * dxH / 2f, left + (col + 1) * sq, dxTop + (row + 1) * dxH / 2f, p)
        }
        // Ridged metal end caps.
        for ((y0, y1) in listOf(top to bodyTop, bodyBot to bottom)) {
            p.shader = LinearGradient(left, 0f, right, 0f, intArrayOf(0xFF4A4A4A.toInt(), 0xFFD0D0D0.toInt(), 0xFF8A8A8A.toInt(), 0xFF3E3E3E.toInt()), floatArrayOf(0f, 0.35f, 0.6f, 1f), Shader.TileMode.CLAMP)
            r.set(left - cw * 0.04f, y0, right + cw * 0.04f, y1); cv.drawRoundRect(r, cap * 0.35f, cap * 0.35f, p)
            p.shader = null; p.color = 0x55000000
            cv.drawRect(left - cw * 0.04f, (y0 + y1) / 2f - cap * 0.06f, right + cw * 0.04f, (y0 + y1) / 2f + cap * 0.06f, p)
        }
        // Felt light trap down the lip.
        p.color = 0xFF111111.toInt(); cv.drawRect(right - cw * 0.05f, bodyTop, right + cw * 0.02f, bodyBot, p)
        // The speed, printed on the body above the band.
        if (iso.isNotEmpty()) {
            p.color = if (lum(st.body) > 0.55f) 0xFF161616.toInt() else 0xFFF6F2EA.toInt()
            p.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD); p.textAlign = Paint.Align.CENTER
            p.textSize = minOf(cw * (if (iso.length > 3) 0.34f else 0.42f), ch * 0.19f)
            cv.drawText(iso, cx - cw * 0.03f, bodyTop + (bandTop - bodyTop) * 0.62f + p.textSize * 0.35f, p)
        }
        // The type's colour edge, as on every tile.
        p.color = typeColour; cv.drawRect(0f, 0f, w, maxOf(3f, h * 0.05f), p)
        cv.restore()
    }

    override fun setAlpha(alpha: Int) { p.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { p.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.OPAQUE
}
