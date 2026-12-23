package dev.spektracam

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 1.5.164 (Tom: "add night mode, hdr and the other computational modes to the normal camera as well" and "if the phone can
 * serve other cameras that they work as well"): the merges on finished pictures instead of RAW frames.
 *
 * Two uses. With the Standard camera look every frame of the press is the phone's own JPEG, so the merged photo keeps the
 * phone's colours and tones by itself (the RAW frames, where the lens gives them, still make the DNG). And lenses without
 * RAW (many front cameras, ultra-wides reached by zoom) can take part at all, with any look.
 *
 * All frames are ARGB pixels in sensor orientation. Nothing here is Android code, so the tests feed it made-up frames.
 */
interface RgbMerge {
    val w: Int
    val h: Int
    val frames: Int
    /** [product] = exposure time × ISO of the frame (0 = unknown). False: the frame doesn't fit and was left out. */
    suspend fun add(px: IntArray, fw: Int, fh: Int, product: Double): Boolean
    fun effectiveFrames(): Float
    suspend fun merged(): IntArray

    companion object {
        /** Linear light of an 8-bit code, in 1/65535. */
        val LIN16 = IntArray(256) { (Lut.srgbDecode(it / 255f) * 65535f).roundToInt() }
        private val ENC8 = ByteArray(65536) { (Lut.srgbEncode(it / 65535f) * 255f).roundToInt().coerceIn(0, 255).toByte() }
        /** 8-bit code of linear light in 1/65535. */
        fun enc8(v: Int): Int = ENC8[v.coerceIn(0, 65535)].toInt() and 0xFF
        fun luma(p: Int): Float = (0.299f * (p shr 16 and 0xFF) + 0.587f * (p shr 8 and 0xFF) + 0.114f * (p and 0xFF)) / 255f

        /**
         * How much a picture must be shrunk (1, 2, 4…) so that a merge of it fits this app's memory: a merge holds about
         * 16 bytes per pixel, and may use half of what the phone allows.
         */
        fun sampleFor(pixels: Long, maxMemory: Long): Int {
            var s = 1
            while (pixels / (s.toLong() * s) * 16L > maxMemory / 2 && s < 8) s *= 2
            return s
        }
    }
}

/**
 * Live ND, multiple exposure and live composite. "add" averages the frames as light (weighted by [weight]), "lighten" /
 * "darken" keep the brighter / darker picture point. [align]: each frame is first shifted onto the first one as a whole
 * (Live ND, hand-held or a tripod nudge); moving things blur.
 */
class RgbLightStack(ref: IntArray, override val w: Int, override val h: Int, val blend: String = "add", private val align: Boolean = false,
    private val weight: (Int) -> Float = { 1f }) : RgbMerge {
    // Add: linear light, 16 bits. Else: the picture itself.
    private val r = if (blend == "add") CharArray(w * h) { RgbMerge.LIN16[ref[it] shr 16 and 0xFF].toChar() } else CharArray(0)
    private val g = if (blend == "add") CharArray(w * h) { RgbMerge.LIN16[ref[it] shr 8 and 0xFF].toChar() } else CharArray(0)
    private val b = if (blend == "add") CharArray(w * h) { RgbMerge.LIN16[ref[it] and 0xFF].toChar() } else CharArray(0)
    private val keep = if (blend == "add") IntArray(0) else ref.copyOf()
    private val refPyr = if (align) NightAlign.pyramid(RgbStack.cells(ref, w, h)) else null
    private var total = weight(0)
    override var frames = 1; private set

    override suspend fun add(px: IntArray, fw: Int, fh: Int, product: Double): Boolean {
        if (fw != w || fh != h) return false
        val s = refPyr?.let { NightAlign.global(it, NightAlign.pyramid(RgbStack.cells(px, w, h))) }
        val dx = 2 * (s?.get(0) ?: 0); val dy = 2 * (s?.get(1) ?: 0)
        val wt = weight(frames)
        total += wt
        val k = wt / total
        val x0 = max(0, -dx); val x1 = min(w, w - dx)
        Developer.parallelRows(h) { a, z ->
            for (y in a until z) {
                val sy = y + dy
                if (sy < 0 || sy >= h) continue
                for (x in x0 until x1) {
                    val i = y * w + x
                    val p = px[sy * w + x + dx]
                    if (blend == "add") {
                        r[i] = mix(r[i], RgbMerge.LIN16[p shr 16 and 0xFF], k)
                        g[i] = mix(g[i], RgbMerge.LIN16[p shr 8 and 0xFF], k)
                        b[i] = mix(b[i], RgbMerge.LIN16[p and 0xFF], k)
                    } else {
                        val d = sum(p) - sum(keep[i])
                        if (if (blend == "darken") d < 0 else d > 0) keep[i] = p
                    }
                }
            }
        }
        frames++
        return true
    }

    private fun mix(old: Char, v: Int, k: Float): Char = (old.code + (v - old.code) * k).roundToInt().coerceIn(0, 65535).toChar()
    private fun sum(p: Int) = 2 * (p shr 16 and 0xFF) + 5 * (p shr 8 and 0xFF) + (p and 0xFF)

    private fun at(i: Int): Int = if (blend != "add") keep[i] or (0xFF shl 24) else
        (0xFF shl 24) or (RgbMerge.enc8(r[i].code) shl 16) or (RgbMerge.enc8(g[i].code) shl 8) or RgbMerge.enc8(b[i].code)

    override fun effectiveFrames() = if (blend == "add") frames.toFloat() else 1f
    override suspend fun merged() = IntArray(w * h) { at(it) }

    /** Every [step]th point of the merge so far (the picture that builds up over the preview). */
    fun preview(step: Int): Triple<IntArray, Int, Int> {
        val pw = w / step; val ph = h / step
        return Triple(IntArray(pw * ph) { at((it / pw) * step * w + (it % pw) * step) }, pw, ph)
    }
}

/** Night: the aligned merge of [RgbStack]; a very dark picture is lifted a little, which the merge's low noise allows. */
class RgbNight(ref: IntArray, override val w: Int, override val h: Int, private val lift: Boolean) : RgbMerge {
    private val st = RgbStack(ref, w, h)
    override val frames get() = st.frames
    override suspend fun add(px: IntArray, fw: Int, fh: Int, product: Double) = st.add(px, fw, fh) != null
    override fun effectiveFrames() = st.effectiveFrames()
    override suspend fun merged(): IntArray = if (lift) st.merged(curve(st.meanLuma(), st.effectiveFrames())) else st.merged()

    companion object {
        /** Most a night photo is lifted, in stops, and the picture brightness (mean code, 0..1) from which it isn't. */
        const val MAX_LIFT = 0.8f
        const val BRIGHT = 0.36f
        const val DARK = 0.12f

        fun liftStops(mean: Float, effective: Float): Float {
            val dark = ((BRIGHT - mean) / (BRIGHT - DARK)).coerceIn(0f, 1f)
            // Never more than the merge took out of the noise (√n → half a stop per doubling).
            val clean = 0.5f * (ln(max(1f, effective)) / ln(2f))
            return min(MAX_LIFT * dark, clean)
        }

        /** Code (0..1) → code: linear light × 2^stops, the highlights rolling off so that white stays white. */
        fun curve(mean: Float, effective: Float): (Float) -> Float {
            val g = 2f.pow(liftStops(mean, effective))
            if (g < 1.01f) return { it }
            return { v -> val l = Lut.srgbDecode(v); Lut.srgbEncode((g * l / (1f + (g - 1f) * l)).coerceIn(0f, 1f)) }
        }
    }
}

/** Focus stack: as [FocusStack] (each frame aligned to the one before, scale included), the sharpest frames win per 2×2 points. */
class RgbFocusStack(ref: IntArray, override val w: Int, override val h: Int) : RgbMerge {
    private val cw = w / 2
    private val ch = h / 2
    private val r = CharArray(w * h) { ((ref[it] shr 16 and 0xFF) * 257).toChar() }
    private val g = CharArray(w * h) { ((ref[it] shr 8 and 0xFF) * 257).toChar() }
    private val b = CharArray(w * h) { ((ref[it] and 0xFF) * 257).toChar() }
    private var prev = NightAlign.pyramid(RgbStack.cells(ref, w, h))
    private var sc = 1f
    private var ox = 0f
    private var oy = 0f
    private val wsum = FocusStack.sharpness(prev[0].v, IntArray(cw * ch) { it }, cw, ch).also { e -> for (i in e.indices) e[i] = weightOf(e[i]) }
    override var frames = 1; private set

    private fun weightOf(e: Float): Float { val v = e + 1e-3f; return v * v * v }

    override suspend fun add(px: IntArray, fw: Int, fh: Int, product: Double): Boolean {
        if (fw != w || fh != h) return false
        val pyr = NightAlign.pyramid(RgbStack.cells(px, w, h))
        val fit = FocusStack.fitScale(NightAlign.plan(prev, pyr), cw, ch)
        val a = fit[0]
        sc *= (1f + a); ox = (1f + a) * ox - a * cw / 2f + fit[1]; oy = (1f + a) * oy - a * ch / 2f + fit[2]
        prev = pyr
        val src = IntArray(cw * ch) { c ->
            val x = (sc * (c % cw) + ox).roundToInt(); val y = (sc * (c / cw) + oy).roundToInt()
            if (x < 0 || y < 0 || x >= cw || y >= ch) -1 else y * cw + x
        }
        val e = FocusStack.sharpness(pyr[0].v, src, cw, ch)
        Developer.parallelRows(ch) { y0, y1 ->
            for (cy in y0 until y1) for (cx in 0 until cw) {
                val c = cy * cw + cx
                val s = src[c]; if (s < 0) continue
                val wt = weightOf(e[c])
                wsum[c] += wt
                val k = wt / wsum[c]
                val sx = 2 * (s % cw); val sy = 2 * (s / cw)
                for (j in 0..1) for (i in 0..1) {
                    val d = (2 * cy + j) * w + 2 * cx + i
                    val p = px[(sy + j) * w + sx + i]
                    r[d] = mix(r[d], (p shr 16 and 0xFF) * 257, k); g[d] = mix(g[d], (p shr 8 and 0xFF) * 257, k); b[d] = mix(b[d], (p and 0xFF) * 257, k)
                }
            }
        }
        frames++
        return true
    }

    private fun mix(old: Char, v: Int, k: Float): Char = (old.code + (v - old.code) * k).roundToInt().coerceIn(0, 65535).toChar()
    override fun effectiveFrames() = 1f
    override suspend fun merged() = IntArray(w * h) { i ->
        (0xFF shl 24) or ((r[i].code + 128) / 257 shl 16) or ((g[i].code + 128) / 257 shl 8) or (b[i].code + 128) / 257
    }
}

/**
 * HDR bracket on finished pictures. The first frame is the photo; the darker ones fill in what is white in it, the lighter
 * ones clean its shadows. Each frame is brought to the first one's brightness by comparing the two pictures where both show
 * something (the phone's tone curve isn't known, so the exposure times alone don't say it). The extra range is then folded
 * back by a gain that follows large areas and edges, not single points: middle tones stay the phone's, highlights keep
 * their local contrast, shadows open a little.
 */
class RgbHdr(ref: IntArray, override val w: Int, override val h: Int, private val refProduct: Double) : RgbMerge {
    private val cw = w / 2
    private val ch = h / 2
    /** Linear light ÷ [TOP], square-root coded in 16 bits. */
    private val r = CharArray(w * h) { code(RgbMerge.LIN16[ref[it] shr 16 and 0xFF] / 65535f) }
    private val g = CharArray(w * h) { code(RgbMerge.LIN16[ref[it] shr 8 and 0xFF] / 65535f) }
    private val b = CharArray(w * h) { code(RgbMerge.LIN16[ref[it] and 0xFF] / 65535f) }
    private val refCells = RgbStack.cells(ref, w, h)
    /** Linear light up to which the merge so far isn't clipped. */
    private var limit = CLIP
    override var frames = 1; private set
    /** For the log: the brightness step found for each frame. */
    val gains = ArrayList<Float>()
    private var spread = 0f
    private var added = false

    private fun code(v: Float): Char = (kotlin.math.sqrt((v / TOP).coerceIn(0f, 1f)) * 65535f).roundToInt().toChar()
    private fun out8(c: Char) = RgbMerge.enc8((lin(c) * 65535f).roundToInt())
    private fun lin(c: Char): Float { val s = c.code / 65535f; return s * s * TOP }

    override suspend fun add(px: IntArray, fw: Int, fh: Int, product: Double): Boolean {
        if (fw != w || fh != h) return false
        val cells = RgbStack.cells(px, w, h)
        // Brightness first (as if the frames already lined up: a small shift hardly moves the medians), then the shift.
        val stops = if (product > 0 && refProduct > 0) (ln(product / refProduct) / ln(2.0)).toFloat() else 0f
        val rough = curve(cells, refCells, null, stops)
        val lo = 0.04f; val hi = 0.88f
        fun clip(v: Float) = v.coerceIn(lo, hi)
        val a = NightAlign.Grid(cw, ch, FloatArray(cw * ch) { clip(refCells.v[it]) })
        val c = NightAlign.Grid(cw, ch, FloatArray(cw * ch) { val v = cells.v[it]; clip(enc(dec(v) * gainAt(rough, v))) })
        val plan = NightAlign.plan(NightAlign.pyramid(a), NightAlign.pyramid(c))
        steady(plan, a, lo, hi)
        val gain = curve(cells, refCells, plan, stops)
        val step = gainAt(gain, 0.5f)
        val darker = step > 1.15f; val lighter = step < 0.87f
        gains += step
        if (!darker && !lighter) { frames++; return true } // the camera didn't change the exposure: nothing to add
        added = true
        // Where the two pictures disagree something moved: the first frame stays.
        val moved = FloatArray(cw * ch) { i ->
            val cx = i % cw; val cy = i / cw; val t = plan.tile(cx, cy)
            val sx = cx + plan.sx[t]; val sy = cy + plan.sy[t]
            if (sx < 0 || sy < 0 || sx >= cw || sy >= ch) 1f else {
                val v = cells.v[sy * cw + sx]
                val m = if (lighter && v > 0.93f) hi else enc(dec(v) * gainAt(gain, v))
                abs(clip(m) - clip(refCells.v[i]))
            }
        }
        val still = FocusStack.boxBlur(moved, cw, ch, 4)
        val lim = limit
        Developer.parallelRows(ch) { y0, y1 ->
            for (cy in y0 until y1) for (cx in 0 until cw) {
                val i = cy * cw + cx
                val conf = 1f - smooth(0.06f, 0.14f, still[i])
                if (conf <= 0f) continue
                val t = plan.tile(cx, cy)
                val sx = cx + plan.sx[t]; val sy = cy + plan.sy[t]
                if (sx < 0 || sy < 0 || sx >= cw || sy >= ch) continue
                for (jj in 0..1) for (ii in 0..1) {
                    val d = (2 * cy + jj) * w + 2 * cx + ii
                    val er = lin(r[d]); val eg = lin(g[d]); val eb = lin(b[d])
                    val peak = max(er, max(eg, eb))
                    val p = px[(2 * sy + jj) * w + 2 * sx + ii]
                    val k = conf * if (darker) smooth(0.72f * lim, 0.97f * lim, peak) else {
                        val top = max(p shr 16 and 0xFF, max(p shr 8 and 0xFF, p and 0xFF)) / 255f
                        0.85f * (1f - smooth(0.03f, 0.12f, peak)) * (1f - smooth(0.85f, 0.95f, top))
                    }
                    if (k <= 0f) continue
                    val m = gainAt(gain, RgbMerge.luma(p)) / 65535f
                    r[d] = code(er + (RgbMerge.LIN16[p shr 16 and 0xFF] * m - er) * k)
                    g[d] = code(eg + (RgbMerge.LIN16[p shr 8 and 0xFF] * m - eg) * k)
                    b[d] = code(eb + (RgbMerge.LIN16[p and 0xFF] * m - eb) * k)
                }
            }
        }
        if (darker) limit = max(limit, min(TOP, CLIP * gain[BINS - 1]))
        spread = max(spread, abs(ln(step) / ln(2f)))
        frames++
        return true
    }

    /**
     * A tile where the first frame is white, black or plain has nothing to line up with and its shift is a guess: it takes
     * the shift of the tiles around it that have something to go by, else the whole frame's.
     */
    private fun steady(plan: NightAlign.Plan, a: NightAlign.Grid, lo: Float, hi: Float) {
        val tx = plan.tilesX; val ty = plan.tilesY; val n = NightAlign.TILE
        val sure = BooleanArray(tx * ty) { t ->
            val x0 = (t % tx) * n; val y0 = (t / tx) * n; val x1 = min(cw, x0 + n); val y1 = min(ch, y0 + n)
            var c = 0; var flat = 0; var s = 0f; var ss = 0f
            for (y in y0 until y1) for (x in x0 until x1) { val v = a[x, y]; c++; if (v >= hi || v <= lo) flat++; s += v; ss += v * v }
            c > 0 && flat < c / 2 && ss / c - (s / c) * (s / c) > 0.0004f
        }
        val sx = plan.sx.copyOf(); val sy = plan.sy.copyOf()
        for (t in 0 until tx * ty) if (!sure[t]) {
            var c = 0; var mx = 0; var my = 0
            for (j in max(0, t / tx - 2)..min(ty - 1, t / tx + 2)) for (i in max(0, t % tx - 2)..min(tx - 1, t % tx + 2))
                if (sure[j * tx + i]) { c++; mx += sx[j * tx + i]; my += sy[j * tx + i] }
            plan.sx[t] = if (c >= 3) (mx / c.toFloat()).roundToInt() else plan.globalX
            plan.sy[t] = if (c >= 3) (my / c.toFloat()).roundToInt() else plan.globalY
        }
    }

    override fun effectiveFrames() = 1f

    /** The extra range folded back into the picture ([tone] on the brightness of areas, kept to edges). */
    override suspend fun merged(): IntArray {
        // No frame brought anything: the phone's picture as it is.
        if (!added) return IntArray(w * h) { i -> (0xFF shl 24) or (out8(r[i]) shl 16) or (out8(g[i]) shl 8) or out8(b[i]) }
        val bw = max(1, w / Q); val bh = max(1, h / Q)
        // Light per block of Q×Q points, in stops against the photo's white.
        val base = FloatArray(bw * bh) { i ->
            val x0 = (i % bw) * Q; val y0 = (i / bw) * Q
            var s = 0f
            for (y in y0 until min(h, y0 + Q)) for (x in x0 until min(w, x0 + Q)) { val d = y * w + x; s += log2(lum(lin(r[d]), lin(g[d]), lin(b[d]))) }
            s / (min(h - y0, Q) * min(w - x0, Q))
        }
        // Fast guided filter: base = a·light + b, so the gain keeps to the edges of bright windows and roof lines.
        val rad = max(2, min(bw, bh) / 24)
        val m = FocusStack.boxBlur(base, bw, bh, rad)
        val mm = FocusStack.boxBlur(FloatArray(base.size) { base[it] * base[it] }, bw, bh, rad)
        val a = FloatArray(base.size) { val v = max(0f, mm[it] - m[it] * m[it]); v / (v + EPS) }
        val bb = FocusStack.boxBlur(FloatArray(base.size) { m[it] * (1f - a[it]) }, bw, bh, rad)
        val aa = FocusStack.boxBlur(a, bw, bh, rad)
        val sorted = m.copyOf().also { it.sort() }
        val high = max(sorted[((sorted.size - 1) * 0.998f).toInt()], 0f)
        val bright = base.copyOf().also { it.sort() }[((base.size - 1) * 0.997f).toInt()]
        val top = max(high, min(bright, log2(TOP)))
        val lift = min(0.8f, 0.4f * spread)
        val out = IntArray(w * h)
        Developer.parallelRows(h) { y0, y1 ->
            for (y in y0 until y1) {
                val fy = ((y + 0.5f) / Q - 0.5f).coerceIn(0f, bh - 1f); val iy = min(fy.toInt(), max(0, bh - 2)); val ty = fy - iy; val jy = min(iy + 1, bh - 1)
                for (x in 0 until w) {
                    val fx = ((x + 0.5f) / Q - 0.5f).coerceIn(0f, bw - 1f); val ix = min(fx.toInt(), max(0, bw - 2)); val tx = fx - ix; val jx = min(ix + 1, bw - 1)
                    fun bi(v: FloatArray) = (v[iy * bw + ix] * (1 - tx) + v[iy * bw + jx] * tx) * (1 - ty) + (v[jy * bw + ix] * (1 - tx) + v[jy * bw + jx] * tx) * ty
                    val d = y * w + x
                    val er = lin(r[d]); val eg = lin(g[d]); val eb = lin(b[d])
                    val l = log2(lum(er, eg, eb))
                    val v = bi(aa) * l + bi(bb)
                    val k = 2f.pow(tone(v, top, lift) - v)
                    val peak = max(er, max(eg, eb)) * k
                    // What still sticks out is rolled off with its colour kept.
                    val kk = if (peak > KNEE) k * (KNEE + (1f - KNEE) * (1f - exp(-(peak - KNEE) / (1f - KNEE)))) / peak else k
                    out[d] = (0xFF shl 24) or (RgbMerge.enc8((er * kk * 65535f).roundToInt()) shl 16) or
                        (RgbMerge.enc8((eg * kk * 65535f).roundToInt()) shl 8) or RgbMerge.enc8((eb * kk * 65535f).roundToInt())
                }
            }
        }
        return out
    }

    companion object {
        /** Most light kept over the first frame's white (×). */
        const val TOP = 32f
        /** Linear light from which a finished picture counts as clipped (code ≈ 245). */
        const val CLIP = 0.91f
        private const val BINS = 64
        private const val Q = 4
        /** Smoothing of the gain: brightness steps well under about 0.6 stop belong to an area's own texture. */
        private const val EPS = 0.35f
        private const val KNEE = 0.88f
        /** Highlights are folded from here up (stops under white); shadows open below [SHADOW]. */
        private const val SHOULDER = -1.3f
        private const val SHADOW = -2.8f

        private fun lum(r: Float, g: Float, b: Float) = 0.2126f * r + 0.7152f * g + 0.0722f * b
        private fun log2(v: Float) = ln(max(v, 1f / 4096f)) / 0.6931472f
        private fun dec(v: Float) = Lut.srgbDecode(v.coerceIn(0f, 1f))
        private fun enc(v: Float) = Lut.srgbEncode(v.coerceIn(0f, 1f))
        fun smooth(a: Float, b: Float, x: Float): Float { val t = ((x - a) / (b - a)).coerceIn(0f, 1f); return t * t * (3f - 2f * t) }

        /** Area brightness (stops) → where it goes: [top] lands just under white, the shadows rise by up to [lift]. Always rising. */
        fun tone(v: Float, top: Float, lift: Float): Float {
            val end = -0.15f
            var o = v
            if (top > end && v > SHOULDER) {
                // From slope 1 at the shoulder to what is needed to end at white: a hyperbola through both.
                val x = v - SHOULDER; val x1 = top - SHOULDER; val y1 = end - SHOULDER
                val c = 1f / y1 - 1f / x1
                o = SHOULDER + x / (1f + c * x)
            }
            return o + lift * (1f - smooth(SHADOW - 2.2f, SHADOW + 1.2f, v))
        }

        private fun gainAt(g: FloatArray, v: Float): Float {
            val f = (v * BINS - 0.5f).coerceIn(0f, BINS - 1f); val i = min(f.toInt(), BINS - 2)
            return g[i] + (g[i + 1] - g[i]) * (f - i)
        }

        /**
         * Factor on a frame's linear light, by its brightness, that makes it look like the first frame: medians over the
         * places both show, carried on past the ends (where only one of them shows something). [stops]: the exposure step
         * the camera reported, used when the pictures share too little.
         */
        private fun curve(f: NightAlign.Grid, ref: NightAlign.Grid, plan: NightAlign.Plan?, stops: Float): FloatArray {
            val lv = 128
            val hist = Array(BINS) { IntArray(lv) }
            val cw = ref.w
            for (cy in 0 until ref.h step 2) for (cx in 0 until cw step 2) {
                var sx = cx; var sy = cy
                if (plan != null) { val t = plan.tile(cx, cy); sx += plan.sx[t]; sy += plan.sy[t] }
                if (sx < 0 || sy < 0 || sx >= cw || sy >= ref.h) continue
                val a = ref[cx, cy]; val v = f[sx, sy]
                if (v < 0.02f || v > 0.96f) continue
                hist[(v * BINS).toInt().coerceIn(0, BINS - 1)][(a * lv).toInt().coerceIn(0, lv - 1)]++
            }
            val need = max(12, cw * ref.h / 4 / 4000)
            val g = FloatArray(BINS) { Float.NaN }
            for (i in 0 until BINS) {
                val n = hist[i].sum(); if (n < need) continue
                var acc = 0; var k = 0
                while (acc + hist[i][k] < n / 2 + 1) { acc += hist[i][k]; k++ }
                val med = (k + (n / 2 + 1 - acc).toFloat() / hist[i][k]) / lv
                // A median at the end of the first frame's scale says nothing about how bright it really is there.
                if (med < 0.05f || med > 0.90f) continue
                g[i] = dec(med) / dec((i + 0.5f) / BINS)
            }
            val known = g.indices.filter { !g[it].isNaN() }
            if (known.size < 4) return FloatArray(BINS) { 2f.pow(-stops) }
            // One evenly lit thing that moved can own a whole step of brightness: the middle value of the steps around it counts.
            val raw = g.copyOf()
            for ((k, i) in known.withIndex()) {
                val near = known.subList(max(0, k - 5), min(known.size, k + 6)).map { raw[it] }.sorted()
                g[i] = near[near.size / 2]
            }
            // Neighbours smoothed, gaps bridged, ends carried on.
            val out = FloatArray(BINS) { i ->
                val lo = known.lastOrNull { it <= i }; val hi = known.firstOrNull { it >= i }
                when { lo == null -> g[hi!!]; hi == null -> g[lo]; lo == hi -> g[lo]; else -> g[lo] + (g[hi] - g[lo]) * (i - lo) / (hi - lo) }
            }
            return FocusStack.boxBlur(out, BINS, 1, 2)
        }
    }
}
