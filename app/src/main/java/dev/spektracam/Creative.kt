package dev.spektracam

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 1.5.45 (Tom: OM System-style computational modes, in their own menu): Creative modes. Each one takes several RAW
 * frames and merges them into one RAW that is developed with the look like any photo (DNG + JPEG).
 *
 * - Live ND: a burst at the normal exposure, averaged with one whole-frame alignment and no ghost removal, so moving
 *   water and clouds blur as behind an ND filter (and noise drops).
 * - Multiple exposure: one frame per press, laid on top of each other without alignment (Add / Lighten / Darken).
 * - HDR bracket: frames from under to over, aligned (night aligner), merged in linear light with headroom.
 */
object Creative {
    val MODES = listOf("off" to "Off", "nd" to "Live ND", "multi" to "Multi exposure", "hdr" to "HDR bracket", "lc" to "Live composite", "fs" to "Focus stack", "gnd" to "Graduated ND", "bloom" to "Bloom filter", "mist" to "Mist filter", "ir" to "Infrared filter")
    val IDS = MODES.map { it.first }
    /** 1.5.74 (Tom: filters stack): one mode at a time from these (Live ND is a burst, so it stays a mode)… */
    val MODE_IDS = listOf("off", "nd", "multi", "hdr", "lc", "fs")
    /** …plus any of these filters on top, each on or off by itself. */
    val FILTER_IDS = listOf("gnd", "bloom", "mist", "ir")
    /** Live ND strength in stops: ND2 … ND32 (frames = 2^stops). */
    val ND_STOPS = listOf(1, 2, 3, 4, 5, 6)
    val MULTI_FRAMES = listOf(2, 3, 4, 5)
    val BLENDS = listOf("add" to "Add", "lighten" to "Lighten", "darken" to "Darken")
    val BLEND_IDS = BLENDS.map { it.first }
    /** 1.5.47 (Tom: the first frame came out fainter): weight of the first frames against the last, −100 … +100. */
    val BALANCES = listOf(-100 to "First ++", -50 to "First +", 0 to "Equal", 50 to "Last +", 100 to "Last ++")
    /** Weight of frame [i] (0-based) of [n] in an Add multiple exposure for [balance] (−100 first, +100 last). */
    fun multiWeight(i: Int, n: Int, balance: Int): Float {
        if (n <= 1 || balance == 0) return 1f
        val t = 2f * i.coerceIn(0, n - 1) / (n - 1) - 1f
        return max(0.1f, 1f + balance / 100f * t)
    }
    /** 1.5.47: quick tiles, one per mode (tap: that mode on / off). */
    val TILES = listOf("c_nd" to "nd", "c_multi" to "multi", "c_hdr" to "hdr", "c_lc" to "lc", "c_fs" to "fs", "c_gnd" to "gnd", "c_bloom" to "bloom", "c_mist" to "mist", "c_ir" to "ir")
    fun tileMode(tile: String) = TILES.firstOrNull { it.first == tile }?.second
    val HDR_FRAMES = listOf(3, 5)
    /** HDR: outer frames this many stops under and over. */
    val HDR_SPREADS = listOf(1, 2, 3)
    /** A frame of a Live ND burst is never longer than one frame of the 30 fps stream, so the frames follow back to back. */
    const val ND_FRAME_NS = 33_333_333L
    /** Longest single HDR frame (longer ones raise the ISO instead). */
    const val HDR_MAX_NS = 500_000_000L

    /** 1.5.46 Live composite: time per frame (ns) and how the frames build up. */
    val LC_SHUTTERS = listOf(500_000_000L, 1_000_000_000L, 2_000_000_000L, 4_000_000_000L, 8_000_000_000L)
    val LC_BLENDS = listOf("lighten" to "Lighten", "add" to "Add (bulb)")
    val LC_BLEND_IDS = LC_BLENDS.map { it.first }
    /** A live composite stops by itself after this long (heat, battery). */
    const val LC_MAX_MS = 30 * 60_000L
    /** 1.5.46 Focus stack: frames, and the focus step in dioptres (narrow · normal · wide). */
    val FS_STEPS = listOf(5, 8, 12, 20)

    fun shutterLabel(ns: Long) = if (ns < 1_000_000_000L) "1/${Math.round(1e9 / ns)} s" else "${ns / 1_000_000_000L} s"

    /** ISO for a composite frame of [shutterNs] holding the metered light ([product] = exposure ns × ISO). */
    fun lcIso(product: Double, shutterNs: Long, isoMin: Int, isoMax: Int): Int = (product / shutterNs).roundToInt().coerceIn(isoMin, isoMax)

    /**
     * 1.5.64 (Tom: the range must be set by hand, from the lens's closest focus up to a point or infinity):
     * lens positions of a focus stack, [steps] of them evenly spaced in dioptres from [nearU] to [farU], both given as
     * places on the ruler (0 = the closest the lens focuses, 1 = infinity). Never follows where AF happens to be.
     */
    fun fsFocus(nearU: Float, farU: Float, steps: Int, closest: Float): FloatArray {
        if (closest <= 0f) return FloatArray(0)
        val a = closest * (1f - nearU.coerceIn(0f, 1f)); val b = closest * (1f - farU.coerceIn(0f, 1f))
        if (steps < 2 || a - b < 1e-3f) return floatArrayOf(a)
        return FloatArray(steps) { k -> a + (b - a) * k / (steps - 1) }
    }

    /** Focus distance for people: "∞", "35 cm", "1.4 m". */
    fun fsDistance(d: Float): String = when {
        d <= 0.01f -> "∞"
        100f / d < 100f -> "${Math.round(100f / d)} cm"
        else -> String.format(java.util.Locale.US, "%.1f m", 1f / d)
    }

    fun ndLabel(stops: Int) = "ND${1 shl stops}"
    fun label(id: String) = MODES.firstOrNull { it.first == id }?.second ?: "Off"
    /** 1.5.72: simulated filters on the photo (no RAW, no burst); 1.5.74: they stack with each other and with a mode. */
    fun isFilter(id: String) = id in FILTER_IDS

    /** Badge on the preview / value in a box or quick tile. */
    fun short(mode: String, ndStops: Int, multiFrames: Int, multiDone: Int, hdrFrames: Int, hdrSpread: Int, lcShutter: Long = 1_000_000_000L, fsSteps: Int = 8): String = when (mode) {
        "nd" -> ndLabel(ndStops)
        "lc" -> "LC ${shutterLabel(lcShutter)}"
        "fs" -> "FS ×$fsSteps"
        "gnd" -> "GND"
        "bloom" -> "BLOOM"
        "mist" -> "MIST"
        "ir" -> "IR"
        "multi" -> if (multiDone > 0) "ME ${multiDone + 1}/$multiFrames" else "ME ×$multiFrames"
        "hdr" -> "HDR ±$hdrSpread"
        else -> "Off"
    }

    /** Tom: say when a mode needs a tripod or a still phone. */
    fun steadyNote(mode: String): String = when (mode) {
        "nd" -> "Tripod or a resting phone: anything that should stay sharp must not move while the frames are taken. Moving water, clouds and people blur."
        "multi" -> "Handheld is fine. Each press adds a frame; the frames so far show as a ghost over the preview to line up the next one."
        "hdr" -> "Hold very still, or better use a tripod. The frames are aligned, and anything that moved is taken from one frame only."
        "lc" -> "Tripod needed: the frames are not aligned. The first frame is the base; after it only new light is added (stars, traffic, fireworks). Press the shutter again to stop."
        "fs" -> "Tripod or a resting phone, and a subject that doesn't move. Drag the two ends of the ruler to the nearest and farthest distances that must be sharp (left end = the closest the lens can focus, right end = infinity); the lens steps through that range and the sharp parts of every frame are kept."
        "gnd" -> "Handheld is fine: one photo. Drag the line on the preview to move it, the round handle to turn it. The side above the line is darkened, like a graduated ND filter."
        "bloom" -> "Handheld is fine: one photo. Like a black diffusion filter on the lens: bright lights and highlights get a soft glow, the rest stays crisp."
        "mist" -> "Handheld is fine: one photo. Like a fog filter on the lens: light spreads over the whole picture, shadows lift, contrast softens and lights get a wide glow."
        "ir" -> "Handheld is fine: one photo. A phone can't see infrared, so it is worked out from the colours: leaves and grass light up, blue skies go dark. Best outdoors by daylight."
        else -> "Normal shooting. A creative mode takes several frames and merges them into one photo, with the look and a DNG."
    }

    /** Per-frame (exposure, ISO) of a Live ND burst: the same light as metered, with the lowest ISO and longest frame that allow it. */
    fun ndFrames(stops: Int, exp: Long, iso: Int, isoMin: Int, expMax: Long): List<Pair<Long, Int>> {
        val n = 1 shl stops
        if (exp >= ND_FRAME_NS || iso <= isoMin) return List(n) { exp to iso }
        val product = exp.toDouble() * iso
        // Lower the ISO (down to its minimum) and lengthen the frame by as much, up to one stream frame.
        val e = min(min(ND_FRAME_NS, expMax).toDouble(), product / isoMin).coerceAtLeast(exp.toDouble()).toLong()
        val i = (product / e).roundToInt().coerceAtLeast(isoMin)
        return List(n) { e to i }
    }

    /** EV of each HDR frame, the reference (0) first. */
    fun hdrEvs(frames: Int, spread: Int): FloatArray = if (frames >= 5)
        floatArrayOf(0f, -spread / 2f, spread / 2f, -spread.toFloat(), spread.toFloat())
    else floatArrayOf(0f, -spread.toFloat(), spread.toFloat())

    /** Per-frame (exposure, ISO) of an HDR bracket around the metered (exp, iso). */
    fun hdrFrames(frames: Int, spread: Int, exp: Long, iso: Int, isoMin: Int, isoMax: Int, expMin: Long, expMax: Long): List<Pair<Long, Int>> {
        val top = min(expMax, HDR_MAX_NS)
        return hdrEvs(frames, spread).map { ev ->
            val want = exp.toDouble() * iso * 2.0.pow(ev.toDouble())
            val e = (want / iso).coerceIn(expMin.toDouble(), top.toDouble())
            val i = (want / e).roundToInt().coerceIn(isoMin, isoMax)
            e.toLong() to i
        }
    }

    /** Readout under the Live ND settings. */
    fun ndReadout(stops: Int, frameNs: Long): String {
        val n = 1 shl stops
        val each = max(frameNs, ND_FRAME_NS) / 1e9
        return "$n frames · about ${"%.2f".format(java.util.Locale.US, n * each)} s of motion · noise −${"%.1f".format(java.util.Locale.US, stops / 2f)} stops"
    }
}

/** A merge of RAW frames (night, Live ND, multiple exposure, HDR): frames go in, one RAW comes out. */
interface RawStack {
    val frames: Int
    /** [product] = exposure time × ISO of [f] (HDR needs it; the others ignore it). False if the frame doesn't fit. */
    suspend fun add(f: RawFrame, product: Double): Boolean
    fun merged(): RawFrame
    /** Samples for the DNG at the sensor's own black level. */
    fun dngSamples(): ShortArray
    /** White level to write into the DNG when it differs from the camera's (HDR headroom); null = the camera's. */
    val dngWhite: Float?
    fun effectiveFrames(): Float
}

/** Night mode's aligned, ghost-free merge as a RawStack. */
class NightRawStack(ref: RawFrame) : RawStack {
    private val st = BayerStack(ref)
    override val frames get() = st.frames
    override suspend fun add(f: RawFrame, product: Double) = st.add(f) != null
    override fun merged() = st.merged()
    override fun dngSamples() = st.dngSamples()
    override val dngWhite: Float? = null
    override fun effectiveFrames() = st.effectiveFrames()
}

/** Shared sums for the creative stacks: black-subtracted samples and a weight per 2×2 quad. */
abstract class SumStack(val ref: RawFrame) : RawStack {
    val w = ref.w
    val h = ref.h
    protected val cw = w / 2
    protected val ch = h / 2
    protected val range = ref.white - ref.black.average().toFloat()
    protected val sum = FloatArray(w * h) { i -> (ref.data[i].toInt() and 0xFFFF) - ref.black[pos(i)] }
    protected val wsum = FloatArray(cw * ch) { 1f }
    override var frames = 1; protected set
    /** Linear headroom over the reference's white (HDR), 1 = none. */
    protected open val headroom: Float get() = 1f

    protected fun pos(i: Int) = ((i / w) and 1) * 2 + ((i % w) and 1)
    fun fits(f: RawFrame) = f.w == w && f.h == h && f.cfaColor.contentEquals(ref.cfaColor)
    override fun effectiveFrames(): Float = if (wsum.isEmpty()) 1f else wsum.sum() / wsum.size

    protected open fun mean(i: Int): Float {
        val cx = (i % w) / 2; val cy = (i / w) / 2
        return if (cx < cw && cy < ch) sum[i] / wsum[cy * cw + cx] else sum[i]
    }

    protected open fun noiseAveraging(): Float = max(1f, effectiveFrames())

    override fun merged(): RawFrame {
        val hr = headroom
        val white = ref.white + (hr - 1f) * range
        val k = BayerStack.scaleFor(white)
        val top = white * k
        val data = ShortArray(w * h) { i -> ((mean(i) + ref.black[pos(i)]) * k).roundToInt().coerceIn(0, top.toInt()).toShort() }
        val eff = noiseAveraging()
        return RawFrame(w, h, data, ref.cfaColor, FloatArray(4) { ref.black[it] * k }, top, ref.gains, ref.ccm, ref.shading).also {
            // Normalised noise (variance = S·x + O): headroom shrinks the normalised signal by hr.
            it.noiseS = ref.noiseS / eff / hr
            it.noiseO = ref.noiseO / eff / (hr * hr)
            it.diag = ref.diag + diagLine()
        }
    }

    protected abstract fun diagLine(): String

    override fun dngSamples(): ShortArray = ShortArray(w * h) { i ->
        (mean(i) + ref.black[pos(i)]).roundToInt().coerceIn(0, 65535).toShort()
    }

    /** Scale that puts the first preview's bright end at 0.9; kept so later previews show the build-up. */
    private var previewScale = 0f

    /**
     * 1.5.46: a quick colour preview of the merge so far (blocks of [block]×[block] quads, camera WB gains, sRGB curve),
     * sensor orientation, ARGB. [gain] multiplies the brightness (Add: the number of frames).
     */
    fun preview(block: Int, gain: Float = 1f): Triple<IntArray, Int, Int> {
        val pw = cw / block; val ph = ch / block
        val rgb = FloatArray(pw * ph * 3)
        val pr = (0..3).first { ref.cfaColor[it] == 0 }; val pb = (0..3).first { ref.cfaColor[it] == 2 }
        val pg = (0..3).filter { ref.cfaColor[it] == 1 }
        for (by in 0 until ph) for (bx in 0 until pw) {
            var r = 0f; var g = 0f; var b = 0f
            for (qy in 0 until block) for (qx in 0 until block) {
                val x = 2 * (bx * block + qx); val y = 2 * (by * block + qy)
                fun at(p: Int) = mean((y + (p shr 1)) * w + x + (p and 1))
                r += at(pr); b += at(pb); g += 0.5f * (at(pg[0]) + at(pg.getOrElse(1) { pg[0] }))
            }
            val n = block * block * range
            val o = (by * pw + bx) * 3
            rgb[o] = r / n * ref.gains[pr]; rgb[o + 1] = g / n * ref.gains[pg[0]]; rgb[o + 2] = b / n * ref.gains[pb]
        }
        if (previewScale <= 0f) {
            val lum = FloatArray(pw * ph) { max(rgb[it * 3], max(rgb[it * 3 + 1], rgb[it * 3 + 2])) }.sorted()
            val p99 = lum.getOrElse((lum.size * 0.99).toInt()) { 1f }
            previewScale = if (p99 > 1e-4f) 0.9f / p99 else 1f
        }
        val k = previewScale * gain
        val px = IntArray(pw * ph) { i ->
            fun enc(v: Float) = (Lut.srgbEncode((v * k).coerceIn(0f, 1f)) * 255f).roundToInt()
            (0xFF shl 24) or (enc(rgb[i * 3]) shl 16) or (enc(rgb[i * 3 + 1]) shl 8) or enc(rgb[i * 3 + 2])
        }
        return Triple(px, pw, ph)
    }
    override val dngWhite: Float? get() = if (headroom > 1f) ref.white + (headroom - 1f) * range else null
}

/** Live ND: every frame shifted by one whole-frame alignment and averaged in, moving things included. */
class MotionStack(ref: RawFrame) : SumStack(ref) {
    private val refPyr = NightAlign.pyramid(BayerStack.cells(ref))
    var shifts = ArrayList<String>()

    override suspend fun add(f: RawFrame, product: Double): Boolean {
        if (!fits(f)) return false
        val g = NightAlign.global(refPyr, NightAlign.pyramid(BayerStack.cells(f)))
        val sx = g[0]; val sy = g[1]
        shifts += "${sx * 2},${sy * 2}"
        val fb = f.black
        Developer.parallelRows(ch) { y0, y1 ->
            for (cy in y0 until y1) {
                val scy = cy + sy
                if (scy < 0 || scy >= ch) continue
                for (cx in 0 until cw) {
                    val scx = cx + sx
                    if (scx < 0 || scx >= cw) continue
                    for (j in 0..1) for (i in 0..1) {
                        sum[(2 * cy + j) * w + 2 * cx + i] += (f.data[(2 * scy + j) * w + 2 * scx + i].toInt() and 0xFFFF) - fb[j * 2 + i]
                    }
                    wsum[cy * cw + cx] += 1f
                }
            }
        }
        frames++
        return true
    }

    override fun diagLine() = "live ND: $frames frames averaged (shifts px ${shifts.take(12).joinToString(" ")})\n"
}

/** Multiple exposure: frames laid on top of each other as taken (no alignment). */
class MultiStack(ref: RawFrame, val blend: String, private val weight: (Int) -> Float = { 1f }) : SumStack(ref) {
    init {
        // 1.5.47: Add weighs each frame (balance first ↔ last); the reference is frame 0.
        if (blend == "add") { val w0 = weight(0); if (w0 != 1f) { for (i in sum.indices) sum[i] *= w0; java.util.Arrays.fill(wsum, w0) } }
    }
    /** Lighten / Darken: brightness of the quad kept so far. */
    private val keep: FloatArray? = if (blend == "add") null else FloatArray(cw * ch) { c -> quadLum(sum, c) }

    private fun quadLum(a: FloatArray, c: Int): Float {
        val cx = c % cw; val cy = c / cw
        val r0 = 2 * cy * w + 2 * cx
        return a[r0] + a[r0 + 1] + a[r0 + w] + a[r0 + w + 1]
    }

    override suspend fun add(f: RawFrame, product: Double): Boolean {
        if (!fits(f)) return false
        val fb = f.black
        val kp = keep
        val fw = weight(frames)
        Developer.parallelRows(ch) { y0, y1 ->
            val v = FloatArray(4)
            for (cy in y0 until y1) for (cx in 0 until cw) {
                var lum = 0f
                for (j in 0..1) for (i in 0..1) {
                    val s = (f.data[(2 * cy + j) * w + 2 * cx + i].toInt() and 0xFFFF) - fb[j * 2 + i]
                    v[j * 2 + i] = s; lum += s
                }
                val c = cy * cw + cx
                if (kp == null) {
                    for (j in 0..1) for (i in 0..1) sum[(2 * cy + j) * w + 2 * cx + i] += fw * v[j * 2 + i]
                    wsum[c] += fw
                } else if ((blend == "lighten" && lum > kp[c]) || (blend == "darken" && lum < kp[c])) {
                    for (j in 0..1) for (i in 0..1) sum[(2 * cy + j) * w + 2 * cx + i] = v[j * 2 + i]
                    kp[c] = lum
                }
            }
        }
        frames++
        return true
    }

    // Add: the average (each frame −log2(n) EV, as on film with compensation); Lighten/Darken keep one frame per quad.
    override fun noiseAveraging(): Float = if (blend == "add") max(1f, effectiveFrames()) else 1f
    override fun diagLine() = "multiple exposure: $frames frames, $blend\n"
}

/**
 * HDR bracket: the first frame (0 EV) is the reference. Every frame is brought to the reference's exposure
 * (÷ its exposure ratio), aligned with the night aligner on brightness clipped at what both frames can show, and
 * added where it isn't clipped, weighted by its exposure (longer = cleaner). The result keeps the highlights the
 * darker frames saw: its white sits [headroom] × above the reference's.
 */
class HdrStack(ref: RawFrame, private val refProduct: Double) : SumStack(ref) {
    private var gMin = 1f
    private val used = ArrayList<String>()

    init {
        // The reference counts fully where it isn't clipped, and next to nothing where it is.
        for (c in 0 until cw * ch) {
            val e = expWeight(quadMax(ref, c, ref.black, range))
            val wt = max(1e-3f, e)
            val cx = c % cw; val cy = c / cw
            for (j in 0..1) for (i in 0..1) sum[(2 * cy + j) * w + 2 * cx + i] *= wt
            wsum[c] = wt
        }
    }

    private fun quadMax(f: RawFrame, c: Int, black: FloatArray, rng: Float): Float {
        val cx = c % cw; val cy = c / cw
        var m = 0f
        for (j in 0..1) for (i in 0..1) m = max(m, (f.data[(2 * cy + j) * w + 2 * cx + i].toInt() and 0xFFFF) - black[j * 2 + i])
        return m / rng
    }

    override val headroom: Float get() = 1f / gMin

    override suspend fun add(f: RawFrame, product: Double): Boolean {
        if (!fits(f) || product <= 0.0) return false
        val g = (product / refProduct).toFloat()
        val clip = CLIP_LO * min(1f, 1f / g)
        val plan = NightAlign.plan(NightAlign.pyramid(cells(ref, 1f, clip)), NightAlign.pyramid(cells(f, g, clip)))
        val fb = f.black
        val fr = f.white - fb.average().toFloat()
        val scale = range / fr / g
        Developer.parallelRows(ch) { y0, y1 ->
            for (cy in y0 until y1) for (cx in 0 until cw) {
                val c = cy * cw + cx
                val wt = plan.weight[c]
                if (wt <= 0f) continue
                val t = plan.tile(cx, cy)
                val scx = cx + plan.sx[t]; val scy = cy + plan.sy[t]
                if (scx < 0 || scy < 0 || scx >= cw || scy >= ch) continue
                val e = expWeight(quadMax(f, scy * cw + scx, fb, fr))
                if (e <= 0f) continue
                val ww = wt * e * g
                for (j in 0..1) for (i in 0..1) {
                    val s = (f.data[(2 * scy + j) * w + 2 * scx + i].toInt() and 0xFFFF) - fb[j * 2 + i]
                    sum[(2 * cy + j) * w + 2 * cx + i] += ww * s * scale
                }
                wsum[c] += ww
            }
        }
        gMin = min(gMin, g)
        used += "%+.1f EV %.0f%%".format(java.util.Locale.US, kotlin.math.ln(g.toDouble()) / kotlin.math.ln(2.0), plan.meanWeight * 100)
        frames++
        return true
    }

    // The merge's noise depends on where each frame counted; the reference's model, scaled for the headroom, is the safe side.
    override fun noiseAveraging(): Float = 1f
    override fun diagLine() = "HDR: $frames frames (${used.joinToString()}), headroom ×${"%.1f".format(java.util.Locale.US, headroom)}\n"

    companion object {
        /** Quad brightness (of white) from which a frame starts to count less, and where it stops counting. */
        const val CLIP_LO = 0.85f
        const val CLIP_HI = 0.95f

        fun expWeight(q: Float): Float = when {
            q <= CLIP_LO -> 1f
            q >= CLIP_HI -> 0f
            else -> (CLIP_HI - q) / (CLIP_HI - CLIP_LO)
        }

        /** Square-root brightness per quad at the reference's exposure (÷ [g]), clipped at [clip]. */
        fun cells(f: RawFrame, g: Float, clip: Float): NightAlign.Grid {
            val cw = f.w / 2; val ch = f.h / 2
            val rng = f.white - f.black.average().toFloat()
            val out = FloatArray(cw * ch)
            for (cy in 0 until ch) {
                val r0 = 2 * cy * f.w; val r1 = r0 + f.w
                for (cx in 0 until cw) {
                    val x = 2 * cx
                    val s = (f.data[r0 + x].toInt() and 0xFFFF) - f.black[0] + (f.data[r0 + x + 1].toInt() and 0xFFFF) - f.black[1] +
                        (f.data[r1 + x].toInt() and 0xFFFF) - f.black[2] + (f.data[r1 + x + 1].toInt() and 0xFFFF) - f.black[3]
                    out[cy * cw + cx] = sqrt(min(clip, max(0f, s * 0.25f / rng) / g))
                }
            }
            return NightAlign.Grid(cw, ch, out)
        }
    }
}

/**
 * 1.5.46 Focus stack: frames from near to far focus. Each is aligned to the frame before it (shift per tile from the
 * night aligner, fitted to one scale + shift, since refocusing slightly changes the image size), the scales are chained
 * back to the first frame, and every quad is taken mostly from the frames where it is sharpest (local contrast, smoothed).
 */
class FocusStack(ref: RawFrame) : SumStack(ref) {
    private var prevPyr = NightAlign.pyramid(BayerStack.cells(ref))
    /** Ref cell (x, y) → current frame cell (s·x + ox, s·y + oy). */
    private var sc = 1f
    private var ox = 0f
    private var oy = 0f
    private val fitLog = ArrayList<String>()

    init {
        val e = sharpness(prevPyr[0].v, IntArray(cw * ch) { it }, cw, ch)
        for (c in 0 until cw * ch) {
            val wt = weightOf(e[c])
            val cx = c % cw; val cy = c / cw
            for (j in 0..1) for (i in 0..1) sum[(2 * cy + j) * w + 2 * cx + i] *= wt
            wsum[c] = wt
        }
    }

    private fun weightOf(e: Float): Float { val v = e + 1e-3f; return v * v * v }

    override suspend fun add(f: RawFrame, product: Double): Boolean {
        if (!fits(f)) return false
        val cells = BayerStack.cells(f)
        val pyr = NightAlign.pyramid(cells)
        val plan = NightAlign.plan(prevPyr, pyr)
        val fit = fitScale(plan, cw, ch)
        // Chain: prev = (sc, ox, oy) of ref; cur = (1 + a)·prev − a·c + t.
        val a = fit[0]; val ccx = cw / 2f; val ccy = ch / 2f
        sc *= (1f + a); ox = (1f + a) * ox - a * ccx + fit[1]; oy = (1f + a) * oy - a * ccy + fit[2]
        fitLog += "%.4f(%.1f,%.1f)".format(java.util.Locale.US, sc, ox, oy)
        prevPyr = pyr
        val src = IntArray(cw * ch) { c ->
            val x = (sc * (c % cw) + ox).roundToInt(); val y = (sc * (c / cw) + oy).roundToInt()
            if (x < 0 || y < 0 || x >= cw || y >= ch) -1 else y * cw + x
        }
        val e = sharpness(cells.v, src, cw, ch)
        val fb = f.black
        Developer.parallelRows(ch) { y0, y1 ->
            for (cy in y0 until y1) for (cx in 0 until cw) {
                val c = cy * cw + cx
                val sq = src[c]; if (sq < 0) continue
                val wt = weightOf(e[c])
                val scx = sq % cw; val scy = sq / cw
                for (j in 0..1) for (i in 0..1)
                    sum[(2 * cy + j) * w + 2 * cx + i] += wt * ((f.data[(2 * scy + j) * w + 2 * scx + i].toInt() and 0xFFFF) - fb[j * 2 + i])
                wsum[c] += wt
            }
        }
        frames++
        return true
    }

    override fun noiseAveraging(): Float = 1f
    override fun diagLine() = "focus stack: $frames frames, scale/shift ${fitLog.joinToString(" ")}\n"

    companion object {
        /** Local contrast per cell of [lum] (cells of the frame) seen through [src] (ref cell → frame cell, −1 = none). */
        fun sharpness(lum: FloatArray, src: IntArray, cw: Int, ch: Int): FloatArray {
            val lap = FloatArray(cw * ch)
            for (cy in 1 until ch - 1) for (cx in 1 until cw - 1) {
                val c = cy * cw + cx
                val s0 = src[c]; if (s0 < 0) continue
                val l = src[c - 1]; val r = src[c + 1]; val u = src[c - cw]; val d = src[c + cw]
                if (l < 0 || r < 0 || u < 0 || d < 0) continue
                lap[c] = kotlin.math.abs(4f * lum[s0] - lum[l] - lum[r] - lum[u] - lum[d])
            }
            return boxBlur(lap, cw, ch, 3)
        }

        /** Least-squares scale a and shift (tx, ty) (cells) from the tile shifts: shift = a·(p − centre) + t, one outlier pass. */
        fun fitScale(plan: NightAlign.Plan, cw: Int, ch: Int): FloatArray {
            val n = plan.tilesX * plan.tilesY
            val ux = FloatArray(n) { (it % plan.tilesX) * NightAlign.TILE + NightAlign.TILE / 2f - cw / 2f }
            val uy = FloatArray(n) { (it / plan.tilesX) * NightAlign.TILE + NightAlign.TILE / 2f - ch / 2f }
            val keep = BooleanArray(n) { true }
            var res = floatArrayOf(0f, plan.globalX.toFloat(), plan.globalY.toFloat())
            repeat(2) { pass ->
                var m = 0; var mx = 0.0; var my = 0.0; var mux = 0.0; var muy = 0.0
                for (t in 0 until n) if (keep[t]) { m++; mx += plan.sx[t]; my += plan.sy[t]; mux += ux[t]; muy += uy[t] }
                if (m < 4) return res
                mx /= m; my /= m; mux /= m; muy /= m
                var num = 0.0; var den = 0.0
                for (t in 0 until n) if (keep[t]) {
                    val dx = ux[t] - mux; val dy = uy[t] - muy
                    num += dx * (plan.sx[t] - mx) + dy * (plan.sy[t] - my); den += dx * dx + dy * dy
                }
                val a = if (den > 0) (num / den).toFloat().coerceIn(-0.05f, 0.05f) else 0f
                val tx = (mx - a * mux).toFloat(); val ty = (my - a * muy).toFloat()
                res = floatArrayOf(a, tx, ty)
                if (pass == 0) for (t in 0 until n) {
                    val rx = plan.sx[t] - (a * ux[t] + tx); val ry = plan.sy[t] - (a * uy[t] + ty)
                    if (rx * rx + ry * ry > 4f) keep[t] = false
                }
            }
            return res
        }

        /** Box blur of radius [r] (separable running sums). */
        fun boxBlur(v: FloatArray, w: Int, h: Int, r: Int): FloatArray {
            val tmp = FloatArray(w * h); val out = FloatArray(w * h)
            for (y in 0 until h) {
                var acc = 0f; val row = y * w
                for (x in -r..r) acc += v[row + x.coerceIn(0, w - 1)]
                for (x in 0 until w) {
                    tmp[row + x] = acc / (2 * r + 1)
                    acc += v[row + (x + r + 1).coerceAtMost(w - 1)] - v[row + (x - r).coerceAtLeast(0)]
                }
            }
            for (x in 0 until w) {
                var acc = 0f
                for (y in -r..r) acc += tmp[y.coerceIn(0, h - 1) * w + x]
                for (y in 0 until h) {
                    out[y * w + x] = acc / (2 * r + 1)
                    acc += tmp[(y + r + 1).coerceAtMost(h - 1) * w + x] - tmp[(y - r).coerceAtLeast(0) * w + x]
                }
            }
            return out
        }
    }
}

/**
 * 1.5.48 Graduated ND (Tom): one side of a line darkened by [stops], fading over [soft] % of the frame height.
 * Placed in the preview's portrait frame: u right, v down (0..1); [angle] in degrees, 0 = level line with the dark side
 * on top; [cu]/[cv] = the line's centre. Applied to linear light before the look, in the preview and the photo alike.
 */
data class Gnd(val stops: Float, val angle: Float, val cu: Float, val cv: Float, val soft: Float) {
    val nx = kotlin.math.sin(Math.toRadians(angle.toDouble())).toFloat()
    val ny = -kotlin.math.cos(Math.toRadians(angle.toDouble())).toFloat()
    /** Half the width of the fade, in frame heights. */
    val half = max(0.004f, soft / 100f * 0.5f)

    /** Signed distance (frame heights) from the line, positive on the dark side; [aspect] = width / height. */
    fun dist(u: Float, v: Float, aspect: Float) = (u - cu) * aspect * nx + (v - cv) * ny

    fun factor(u: Float, v: Float, aspect: Float): Float {
        val t = ((dist(u, v, aspect) + half) / (2 * half)).coerceIn(0f, 1f)
        return 2f.pow(-stops * t * t * (3f - 2f * t))
    }

    /** Factor per pixel of an image in sensor orientation ([w]×[h]); [rotation] turns it to the preview's portrait frame. */
    fun mapper(w: Int, h: Int, rotation: Int): (Int, Int) -> Float {
        val rot = ((rotation % 360) + 360) % 360
        val ow = if (rot == 90 || rot == 270) h else w
        val oh = if (rot == 90 || rot == 270) w else h
        val iu = 1f / max(1, ow - 1); val iv = 1f / max(1, oh - 1)
        val aspect = ow.toFloat() / oh
        return { x, y ->
            val ox: Int; val oy: Int
            when (rot) {
                90 -> { ox = h - 1 - y; oy = x }
                180 -> { ox = w - 1 - x; oy = h - 1 - y }
                270 -> { ox = y; oy = w - 1 - x }
                else -> { ox = x; oy = y }
            }
            factor(ox * iu, oy * iv, aspect)
        }
    }

    companion object {
        val STOPS = listOf(1f, 2f, 3f, 4f)
        val SOFTS = listOf(0 to "Hard", 20 to "Medium", 50 to "Soft", 100 to "Very soft")
    }
}

/**
 * 1.5.72 (Tom: simulated diffusion filters, like a Black Pro-Mist / Glimmerglass bloom and a fog filter).
 * A diffusion filter in front of the lens scatters part of the light that reaches it. It works on scene-linear light,
 * after the white balance and before halation, the highlight compression and the film LUT, so blown lights glow the
 * way they would through the filter. The same rule runs in the preview shader (FilmRenderer) and the photo
 * (LookProcessor, JPEG and RAW).
 *
 * Two blurred copies of a "source" image are made at about [MAP_SHORT] cells on the short side: a near one ([sigmaA]) and a far one ([sigmaB]),
 * as fractions of the picture's short side. Then per pixel: lin × (1 − [loss]) + [ka] × near + [kb] × far.
 * - Bloom: the source is mostly the highlights (a black diffusion filter barely lifts the shadows), the brightest
 *   counting extra; a tight glow plus a long faint tail.
 * - Mist: the source is all the light, lights counting a bit extra; a wide veil that lifts shadows and softens
 *   contrast, with a glow round the lights.
 */
data class Diffuse(val kind: String, val strength: Float, val size: Int) {
    val mist get() = kind == "mist"
    private val k get() = strength.coerceIn(0f, 1f)
    val sigmaA: Float get() = if (mist) MIST_SIGMA[size.coerceIn(0, 2)] / 3f else BLOOM_SIGMA[size.coerceIn(0, 2)]
    val sigmaB: Float get() = if (mist) MIST_SIGMA[size.coerceIn(0, 2)] else BLOOM_SIGMA[size.coerceIn(0, 2)] * BLOOM_TAIL
    val loss: Float get() = k * if (mist) MIST_LOSS else BLOOM_LOSS
    val ka: Float get() = k * if (mist) MIST_KA else BLOOM_KA
    val kb: Float get() = k * if (mist) MIST_KB else BLOOM_KB
    val on get() = k > 0.001f

    /** Weight of a pixel of luminance [y] in the source image (same as the shader's diffW). */
    fun weight(y: Float): Float = sourceWeight(mist, y)

    /** Box radius (cells of the map) for a blur of [sigma] × [shortSide]; 3 box passes ≈ a Gaussian. */
    fun radius(sigma: Float, shortSide: Int) = max(1, (sigma * shortSide / factorFor(shortSide)).roundToInt())

    /** Short status: "Strength 40 % · Medium". */
    fun summary() = "${Math.round(k * 100)} % · " + (if (mist) MIST_SIZES else BLOOM_SIZES)[size.coerceIn(0, 2)]

    companion object {
        /** The maps are about this many cells on the picture's short side, preview and photo alike (same smoothness). */
        const val MAP_SHORT = 256
        fun factorFor(shortSide: Int) = max(2, (shortSide / MAP_SHORT.toFloat()).roundToInt())
        /** Map values are stored as sqrt(v / ENC) in 8 bits on the GPU. */
        const val ENC = 16f
        val BLOOM_SIZES = listOf("Small", "Medium", "Large")
        val MIST_SIZES = listOf("Near", "Medium", "Wide")
        val STRENGTHS = listOf(10, 25, 50, 75, 100)
        val BLOOM_SIGMA = floatArrayOf(0.010f, 0.018f, 0.030f)
        const val BLOOM_TAIL = 4f
        val MIST_SIGMA = floatArrayOf(0.05f, 0.08f, 0.12f)
        const val BLOOM_LOSS = 0.08f
        const val BLOOM_KA = 0.3f
        const val BLOOM_KB = 0.2f
        const val MIST_LOSS = 0.5f
        const val MIST_KA = 0.1f
        const val MIST_KB = 0.5f
        // Bloom source: highlights from BLOOM_T0 to BLOOM_T1 (mid-grey = 0.18), a little of the rest; very bright counts extra.
        const val BLOOM_FLOOR = 0.05f
        const val BLOOM_T0 = 0.4f
        const val BLOOM_T1 = 1.2f
        const val HOT_T0 = 0.9f
        const val HOT_T1 = 1.8f
        const val BLOOM_HOT = 1f
        const val MIST_HOT = 1f

        private fun ss(a: Float, b: Float, x: Float): Float { val t = ((x - a) / (b - a)).coerceIn(0f, 1f); return t * t * (3f - 2f * t) }

        fun sourceWeight(mist: Boolean, y: Float): Float =
            if (mist) 1f + MIST_HOT * ss(HOT_T0, HOT_T1, y)
            else (BLOOM_FLOOR + (1f - BLOOM_FLOOR) * ss(BLOOM_T0, BLOOM_T1, y)) * (1f + BLOOM_HOT * ss(HOT_T0, HOT_T1, y))

        /**
         * The two blurred maps from a linear image given as cells: [fetch] (cx, cy, out) puts the scene-linear RGB
         * (after white balance and exposure) of cell (cx, cy) of a [gw]×[gh] grid whose cells are [step] pixels apart,
         * on a picture [w]×[h]. Cells are averaged into [factorFor] blocks, then each copy gets 3 box passes.
         */
        fun map(d: Diffuse, gw: Int, gh: Int, step: Int, w: Int, h: Int, fetch: (Int, Int, FloatArray) -> Unit): DiffMap {
            val f = factorFor(min(w, h))
            val mw = (w + f - 1) / f
            val mh = (h + f - 1) / f
            val src = FloatArray(mw * mh * 3)
            val cnt = IntArray(mw * mh)
            val c = FloatArray(3)
            for (cy in 0 until gh) {
                val my = min(cy * step / f, mh - 1)
                for (cx in 0 until gw) {
                    fetch(cx, cy, c)
                    val y = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2]
                    val wgt = d.weight(y)
                    val k = my * mw + min(cx * step / f, mw - 1)
                    src[k * 3] += c[0] * wgt; src[k * 3 + 1] += c[1] * wgt; src[k * 3 + 2] += c[2] * wgt
                    cnt[k]++
                }
            }
            for (i in cnt.indices) if (cnt[i] > 0) { val n = 1f / cnt[i]; src[i * 3] *= n; src[i * 3 + 1] *= n; src[i * 3 + 2] *= n }
            val short = min(w, h)
            val a = if (d.ka > 0f) blur3(src.copyOf(), mw, mh, d.radius(d.sigmaA, short)) else null
            val b = if (d.kb > 0f) blur3(src, mw, mh, d.radius(d.sigmaB, short)) else null
            return DiffMap(a, b, mw, mh, f, d.loss, d.ka, d.kb)
        }

        /** Three horizontal + vertical box passes of radius [r] over an RGB map (edges clamped, as the shader's texture reads). */
        fun blur3(m: FloatArray, w: Int, h: Int, r: Int): FloatArray {
            val tmp = FloatArray(m.size)
            repeat(3) { boxH(m, tmp, w, h, r); boxV(tmp, m, w, h, r) }
            return m
        }

        private fun boxH(src: FloatArray, dst: FloatArray, w: Int, h: Int, r: Int) {
            val norm = 1f / (2 * r + 1)
            for (y in 0 until h) for (ch in 0..2) {
                val o = y * w
                var acc = 0f
                for (k in -r..r) acc += src[(o + k.coerceIn(0, w - 1)) * 3 + ch]
                for (x in 0 until w) {
                    dst[(o + x) * 3 + ch] = acc * norm
                    acc += src[(o + (x + r + 1).coerceAtMost(w - 1)) * 3 + ch] - src[(o + (x - r).coerceAtLeast(0)) * 3 + ch]
                }
            }
        }

        private fun boxV(src: FloatArray, dst: FloatArray, w: Int, h: Int, r: Int) {
            val norm = 1f / (2 * r + 1)
            for (x in 0 until w) for (ch in 0..2) {
                var acc = 0f
                for (k in -r..r) acc += src[(k.coerceIn(0, h - 1) * w + x) * 3 + ch]
                for (y in 0 until h) {
                    dst[(y * w + x) * 3 + ch] = acc * norm
                    acc += src[((y + r + 1).coerceAtMost(h - 1) * w + x) * 3 + ch] - src[((y - r).coerceAtLeast(0) * w + x) * 3 + ch]
                }
            }
        }
    }
}

/** 1.5.72: the blurred diffusion maps ([Diffuse.map]) and how they mix into a pixel. */
class DiffMap(val a: FloatArray?, val b: FloatArray?, val mw: Int, val mh: Int, val factor: Int, val loss: Float, val ka: Float, val kb: Float) {
    /** Adds the filter to scene-linear [c] (RGB) of pixel (x, y) of the picture the map was made from. */
    fun apply(x: Int, y: Int, c: FloatArray) = apply(listOf(this), x, y, c)

    companion object {
        /**
         * 1.5.74: several filters (bloom and mist) on the same light: each spreads its share of the ORIGINAL light,
         * lin × (1 − Σ loss) + Σ (ka × near + kb × far), as the shader does.
         */
        fun apply(maps: List<DiffMap>, x: Int, y: Int, c: FloatArray) {
            var keep = 1f
            for (m in maps) keep -= m.loss
            val r = c[0] * keep; val g = c[1] * keep; val b = c[2] * keep
            c[0] = r; c[1] = g; c[2] = b
            for (m in maps) m.addTo(x, y, c)
        }
    }

    private fun addTo(x: Int, y: Int, c: FloatArray) {
        val fx = ((x + 0.5f) / factor - 0.5f).coerceIn(0f, (mw - 1).toFloat())
        val fy = ((y + 0.5f) / factor - 0.5f).coerceIn(0f, (mh - 1).toFloat())
        val x0 = min(fx.toInt(), mw - 2).coerceAtLeast(0)
        val y0 = min(fy.toInt(), mh - 2).coerceAtLeast(0)
        val tx = fx - x0; val ty = fy - y0
        val x1 = if (mw > 1) 1 else 0
        val y1 = if (mh > 1) mw else 0
        val i = y0 * mw + x0
        for (ch in 0..2) {
            var v = c[ch]
            if (a != null) v += ka * bil(a, i, x1, y1, tx, ty, ch)
            if (b != null) v += kb * bil(b, i, x1, y1, tx, ty, ch)
            c[ch] = v
        }
    }

    private fun bil(m: FloatArray, i: Int, x1: Int, y1: Int, tx: Float, ty: Float, ch: Int): Float {
        val top = m[i * 3 + ch] + (m[(i + x1) * 3 + ch] - m[i * 3 + ch]) * tx
        val bot = m[(i + y1) * 3 + ch] + (m[(i + y1 + x1) * 3 + ch] - m[(i + y1) * 3 + ch]) * tx
        return top + (bot - top) * ty
    }
}
