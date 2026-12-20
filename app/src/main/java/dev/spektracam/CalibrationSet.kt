package dev.spektracam

import android.graphics.Bitmap
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * 1.5.20: the photos the preview calibration learns from, kept so it can be re-trained (Tom, 10 Dec).
 *
 * Each RAW photo leaves one pair: what the live preview showed when the shutter was pressed (the camera's preview
 * stream, before any look) and the RAW development of the same scene, both averaged onto a [GW]×[GH] grid in the
 * sensor's orientation. Until 1.5.19 the calibration was fitted against the phone's still JPEG, which the phone
 * processes differently from its preview stream, and blended 40 % per photo, so the last photo always weighed most.
 * Now it is fitted on every enabled pair at once ([fitAll]).
 *
 * Files per pair in [dir]: NAME.pair (grid), NAME.jpg (thumbnail), NAME.txt (key=value; …).
 */
class CalibrationSet(val dir: File) {

    /**
     * [wbr]: blue gain ÷ red gain of the photo's white balance (lamps ≈ 2+, daylight ≈ 1), NaN if unknown.
     * [auto]: switched off by the app (an outlier), not by hand.
     */
    class Entry(val name: String, val taken: Long, val iso: Int, val ev: Float, val match: Float, val enabled: Boolean,
                val err: Float = Float.NaN, val wbr: Float = Float.NaN, val auto: Boolean = false, val ori: Int = -1) {
        fun copy(enabled: Boolean = this.enabled, err: Float = this.err, auto: Boolean = this.auto) =
            Entry(name, taken, iso, ev, match, enabled, err, wbr, auto, ori)
    }

    init { dir.mkdirs() }

    fun list(): List<Entry> = dir.listFiles { f -> f.name.endsWith(".txt") }.orEmpty().mapNotNull { f ->
        try {
            val kv = f.readText().split(";").mapNotNull { p -> p.split("=", limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
            Entry(f.name.removeSuffix(".txt"), kv["taken"]?.toLong() ?: f.lastModified(), kv["iso"]?.toInt() ?: 0,
                kv["ev"]?.toFloat() ?: Float.NaN, kv["match"]?.toFloat() ?: 0f, kv["on"] != "0", kv["err"]?.toFloat() ?: Float.NaN,
                kv["wbr"]?.toFloat() ?: Float.NaN, kv["auto"] == "1", kv["ori"]?.toInt() ?: -1)
        } catch (e: Exception) { null }
    }.sortedByDescending { it.taken }

    fun thumbOf(name: String) = File(dir, "$name.jpg")

    /** 1.5.24: every file of the set into [z] under [prefix] (for "Save training data"). */
    fun export(z: java.util.zip.ZipOutputStream, prefix: String) {
        for (f in dir.listFiles().orEmpty()) { z.putNextEntry(java.util.zip.ZipEntry(prefix + f.name)); f.inputStream().use { it.copyTo(z) }; z.closeEntry() }
    }

    /** By hand: also clears the app's own "switched off" mark. */
    fun setEnabled(name: String, on: Boolean) {
        val e = list().firstOrNull { it.name == name } ?: return
        writeMeta(e.copy(enabled = on, auto = false))
    }

    fun remove(name: String) { for (ext in listOf(".pair", ".jpg", ".txt")) File(dir, name + ext).delete() }

    fun clear() { dir.listFiles()?.forEach { it.delete() } }

    fun add(name: String, preview: FloatArray, raw: FloatArray, thumb: Bitmap?, taken: Long, iso: Int, ev: Float, match: Float, wbr: Float = Float.NaN, ori: Int = -1) {
        DataOutputStream(File(dir, "$name.pair").outputStream().buffered()).use { o ->
            o.writeInt(1); o.writeInt(GW); o.writeInt(GH)
            for (v in preview) o.writeFloat(v)
            for (v in raw) o.writeFloat(v)
        }
        if (thumb != null) File(dir, "$name.jpg").outputStream().use { thumb.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        writeMeta(Entry(name, taken, iso, ev, match, true, wbr = wbr, ori = ori))
        // Keep the newest [MAX_PAIRS].
        list().drop(MAX_PAIRS).forEach { remove(it.name) }
    }

    private fun writeMeta(e: Entry) {
        File(dir, "${e.name}.txt").writeText("taken=${e.taken};iso=${e.iso};ev=${e.ev};match=${e.match};on=${if (e.enabled) 1 else 0}" +
            (if (e.err.isNaN()) "" else ";err=${e.err}") + (if (e.wbr.isNaN()) "" else ";wbr=${e.wbr}") + (if (e.auto) ";auto=1" else "") + (if (e.ori >= 0) ";ori=${e.ori}" else ""))
    }

    private fun load(name: String): Pair<FloatArray, FloatArray>? = try {
        DataInputStream(File(dir, "$name.pair").inputStream().buffered()).use { i ->
            require(i.readInt() == 1)
            val n = i.readInt() * i.readInt() * 3
            val p = FloatArray(n) { i.readFloat() }
            val r = FloatArray(n) { i.readFloat() }
            p to r
        }
    } catch (e: Exception) { null }

    /**
     * 1.5.23 (Tom: fixed goal, show which variety is covered, and does it notice wrong data?). Training is done
     * (TRAINED ✓) when all four goals are met, none of which moves:
     *  - photos: at least [MIN_TRAINED] switched on;
     *  - tones: at least [TONES_NEEDED] of the [TONE_BANDS] brightness bands seen in enough places;
     *  - colours: at least [COLOURS_NEEDED] of the six colour families (red, yellow, green, cyan, blue, magenta);
     *  - steady: leaving out the newest [HOLD_OUT] photos moves the preview by under [SETTLED] screen levels.
     * Light (lamps / daylight) is shown, not required.
     * Wrong data: a preview grab that doesn't match its photo is never kept (MIN_MATCH); a photo whose own error is
     * far above the others' ([isOutlier]) is switched off by the app and marked, so it waits for better ones.
     */
    class Status(
        val photos: Int, val change: Float, val toneMask: Int, val colourMask: Int,
        val lamp: Boolean, val day: Boolean, val lightKnown: Int, val autoOff: Int,
    ) {
        val tones get() = Integer.bitCount(toneMask)
        val colours get() = Integer.bitCount(colourMask)
        val photosOk get() = photos >= MIN_TRAINED
        val tonesOk get() = tones >= TONES_NEEDED
        val coloursOk get() = colours >= COLOURS_NEEDED
        val steadyOk get() = !change.isNaN() && change < SETTLED
        val trained get() = photosOk && tonesOk && coloursOk && steadyOk
        val missingColours get() = COLOUR_NAMES.filterIndexed { i, _ -> colourMask and (1 shl i) == 0 }

        fun serialize() = "4;$photos;$change;$toneMask;$colourMask;${if (lamp) 1 else 0};${if (day) 1 else 0};$lightKnown;$autoOff"

        /** Plain lines (log). */
        fun lines(): List<String> = listOf(if (trained) "TRAINED" else "learning", "photos $photos/$MIN_TRAINED", "tones $tones/$TONES_NEEDED",
            "colours $colours/$COLOURS_NEEDED", "steady $change/$SETTLED", "lamp $lamp day $day ($lightKnown known)", "auto-off $autoOff")

        companion object {
            fun parse(s: String?): Status? = try {
                val p = s!!.split(";")
                if (p[0] != "4") null
                else Status(p[1].toInt(), p[2].toFloat(), p[3].toInt(), p[4].toInt(), p[5] == "1", p[6] == "1", p[7].toInt(), p[8].toInt())
            } catch (e: Exception) { null }
        }
    }

    /**
     * Refit and measure: marks each photo's own error, switches off photos the app finds unusual (and back on when
     * they fit again, unless switched by hand), then works out the goals. Returns the calibration and the status.
     */
    fun train(): Pair<Calibration, Status> {
        var entries = list()
        // Up to two passes: an outlier switched off changes the fit the others are measured against.
        repeat(2) {
            val on = entries.filter { it.enabled }
            val cal = fit(on)
            val errs = HashMap<String, Float>()
            for (e in entries) load(e.name)?.let { (p, r) -> errs[e.name] = pairError(cal, p, r) }
            val typical = on.mapNotNull { errs[it.name] }.sorted().let { if (it.isEmpty()) Float.NaN else it[it.size / 2] }
            // 1.5.24: the preview's orientation to the sensor is fixed for a camera: a pair matched in another one
            // was a lucky fit of the wrong way round (garbage for the colours), so it counts as unusual.
            val usual = entries.filter { it.ori >= 0 }.groupingBy { it.ori }.eachCount().maxByOrNull { it.value }?.key ?: -1
            var changed = false
            entries = entries.map { e ->
                val err = errs[e.name] ?: e.err
                val wrongWay = usual >= 0 && e.ori >= 0 && e.ori != usual
                val out = wrongWay || (isOutlier(err, typical) && on.size > 3)
                val next = when {
                    e.enabled && out -> e.copy(enabled = false, err = err, auto = true).also { changed = true }
                    !e.enabled && e.auto && !out -> e.copy(enabled = true, err = err, auto = false).also { changed = true }
                    else -> e.copy(err = err)
                }
                writeMeta(next); next
            }
            if (!changed) return@repeat
        }
        val on = entries.filter { it.enabled }
        val cal = fit(on)
        val ch = if (on.size >= MIN_TRAINED) difference(cal, fit(on.sortedByDescending { it.taken }.drop(HOLD_OUT))) else Float.NaN
        val (toneMask, colourMask) = coverage(on)
        val known = on.filter { !it.wbr.isNaN() }
        val st = Status(on.size, ch, toneMask, colourMask, known.any { it.wbr > LAMP_WBR }, known.any { it.wbr <= LAMP_WBR }, known.size,
            entries.count { it.auto && !it.enabled })
        return cal to st
    }

    /** Bit masks: tone bands seen in at least [BAND_MIN] grid cells, colour families seen in at least [HUE_MIN]. */
    private fun coverage(on: List<Entry>): Pair<Int, Int> {
        val bands = IntArray(TONE_BANDS); val hues = IntArray(6)
        for (e in on) {
            val (p, _) = load(e.name) ?: continue
            for (i in 0 until p.size / 3) {
                val r = p[i * 3]; val g = p[i * 3 + 1]; val b = p[i * 3 + 2]
                val y = LUM[0] * r + LUM[1] * g + LUM[2] * b
                bands[(Lut.srgbEncode(y.coerceIn(0f, 1f)) * TONE_BANDS).toInt().coerceIn(0, TONE_BANDS - 1)]++
                val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
                if (y < 0.01f || mx <= 0f || (mx - mn) / mx < 0.35f) continue
                // Hue in sixths: 0 red, 1 yellow, 2 green, 3 cyan, 4 blue, 5 magenta.
                val d = mx - mn
                val h = when (mx) { r -> ((g - b) / d + 6f) % 6f; g -> (b - r) / d + 2f; else -> (r - g) / d + 4f }
                hues[Math.round(h) % 6]++
            }
        }
        var mask = 0
        for (k in 0 until 6) if (hues[k] >= HUE_MIN) mask = mask or (1 shl k)
        var tm = 0
        for (k in 0 until TONE_BANDS) if (bands[k] >= BAND_MIN) tm = tm or (1 shl k)
        return tm to mask
    }

    /** The calibration from every enabled pair together; identity when none can be fitted. */
    fun fitAll(): Calibration = fit(list().filter { it.enabled })

    private fun fit(entries: List<Entry>): Calibration {
        val pairs = entries.mapNotNull { load(it.name) }
        if (pairs.isEmpty()) return Calibration.identity()
        val n = pairs.sumOf { it.first.size / 3 }
        val prev = FloatArray(n * 3); val raw = FloatArray(n * 3)
        var o = 0
        for ((p, r) in pairs) { p.copyInto(prev, o); r.copyInto(raw, o); o += p.size }
        val fit = Calibration.fit(raw, prev, n) ?: return Calibration.identity()
        return Calibration(fit.curve, fit.matrix, pairs.size)
    }

    companion object {
        const val GW = 64
        const val GH = 48
        const val MAX_PAIRS = 40
        /** A preview grab that matches the RAW worse than this (log-brightness correlation) is another moment or framing. */
        const val MIN_MATCH = 0.85f
        const val MIN_TRAINED = 6
        const val HOLD_OUT = 3
        /** Screen levels (of 255): about the smallest step you can see side by side. */
        const val SETTLED = 4f
        const val TONE_BANDS = 8
        const val TONES_NEEDED = 7
        const val COLOURS_NEEDED = 5
        /** Grid cells (of 64×48 per photo) that make a tone band or colour family count as seen. */
        const val BAND_MIN = 150
        const val HUE_MIN = 60
        /** Blue ÷ red white-balance gain above this = lamp light. */
        const val LAMP_WBR = 1.5f
        val COLOUR_NAMES = listOf("red", "yellow", "green", "cyan", "blue", "magenta")
        /** A photo whose own error is over 2.5× the typical one and over 8 levels doesn't fit the others. */
        fun isOutlier(err: Float, typical: Float) = !err.isNaN() && !typical.isNaN() && err > 8f && err > 2.5f * typical
        private val LUM = floatArrayOf(0.2126f, 0.7152f, 0.0722f)

        /** Screen level (0–255) of a linear value. */
        private fun level(v: Float) = Lut.srgbEncode(v.coerceIn(0f, 1f)) * 255f

        /**
         * How differently two calibrations show the same picture, in screen levels (of 255): greys from near black to
         * white and six strong colours at three brightnesses, after matching both at middle grey (the preview's
         * exposure takes out any overall level). The largest channel difference.
         */
        fun difference(a: Calibration, b: Calibration): Float {
            // 1.5.24: everyday colours (half-strength) and greys from deep shadow to near white; the 90th percentile
            // of the per-colour change. 1.5.22 took the single worst of full-strength colours, which the matrix
            // extrapolates to (Tom's back camera read 63 levels).
            val tests = ArrayList<FloatArray>()
            for (k in 3..14) { val v = Lut.srgbDecode(k / 16f); tests += floatArrayOf(v, v, v) }
            for (lvl in floatArrayOf(0.06f, 0.18f, 0.4f)) for (c in listOf(floatArrayOf(1f, .55f, .5f), floatArrayOf(.55f, 1f, .55f), floatArrayOf(.5f, .6f, 1f),
                    floatArrayOf(1f, .9f, .55f), floatArrayOf(.55f, .95f, 1f), floatArrayOf(1f, .55f, .95f), floatArrayOf(1f, .75f, .6f)))
                tests += FloatArray(3) { c[it] * lvl }
            val oa = FloatArray(3); val ob = FloatArray(3)
            fun lumOut(cal: Calibration, v: Float, o: FloatArray): Float {
                val e = Lut.srgbEncode(v); cal.apply(v, v, v, e, e, e, o)
                return maxOf(1e-5f, LUM[0] * o[0] + LUM[1] * o[1] + LUM[2] * o[2])
            }
            val k = lumOut(a, 0.18f, oa) / lumOut(b, 0.18f, ob)
            val d = FloatArray(tests.size)
            for ((n, t) in tests.withIndex()) {
                val e = FloatArray(3) { Lut.srgbEncode(t[it]) }
                a.apply(t[0], t[1], t[2], e[0], e[1], e[2], oa); b.apply(t[0], t[1], t[2], e[0], e[1], e[2], ob)
                d[n] = (0..2).maxOf { i -> kotlin.math.abs(level(oa[i]) - level(ob[i] * k)) }
            }
            d.sort()
            return d[(d.size * 0.9f).toInt().coerceAtMost(d.size - 1)]
        }

        /** Median screen-level error of one photo's preview under [cal] against its RAW (exposure matched). */
        fun pairError(cal: Calibration, prev: FloatArray, raw: FloatArray): Float {
            val n = prev.size / 3
            val out = FloatArray(prev.size); val t = FloatArray(3)
            for (i in 0 until n) {
                val o = i * 3
                cal.apply(prev[o], prev[o + 1], prev[o + 2], Lut.srgbEncode(prev[o]), Lut.srgbEncode(prev[o + 1]), Lut.srgbEncode(prev[o + 2]), t)
                out[o] = t[0]; out[o + 1] = t[1]; out[o + 2] = t[2]
            }
            val r = raw.copyOf(); matchLevel(r, out)
            val errs = FloatArray(n) { i -> (0..2).maxOf { c -> kotlin.math.abs(level(out[i * 3 + c]) - level(r[i * 3 + c])) } }
            errs.sort()
            return errs[n / 2]
        }

        fun dirFor(filesDir: File, key: String) = File(File(filesDir, "calibration"), key)

        /** Area-average a [w]×[h]×3 linear image onto the grid. */
        fun toGrid(src: FloatArray, w: Int, h: Int): FloatArray {
            val out = FloatArray(GW * GH * 3); val cnt = IntArray(GW * GH)
            for (y in 0 until h) {
                val gy = (y * GH / h).coerceIn(0, GH - 1)
                for (x in 0 until w) {
                    val g = gy * GW + (x * GW / w).coerceIn(0, GW - 1)
                    val s = (y * w + x) * 3
                    out[g * 3] += src[s]; out[g * 3 + 1] += src[s + 1]; out[g * 3 + 2] += src[s + 2]; cnt[g]++
                }
            }
            for (g in 0 until GW * GH) if (cnt[g] > 0) for (c in 0..2) out[g * 3 + c] /= cnt[g]
            return out
        }

        /**
         * The preview grab ([codes]: upright camera codes, ARGB, [w]×[h]) in the sensor's orientation on the grid,
         * linear. The grab's orientation relative to the sensor is found by trying all eight (rotations × mirror) and
         * keeping the one whose brightness pattern matches [rawGrid] best. Returns the grid and that match (−1…1).
         */
        fun previewGrid(codes: IntArray, w: Int, h: Int, rawGrid: FloatArray): Triple<FloatArray, Float, Int> {
            val dec = Developer.DEC
            val lin = FloatArray(w * h * 3)
            for (i in 0 until w * h) {
                val p = codes[i]
                lin[i * 3] = dec[(p shr 16) and 0xFF]; lin[i * 3 + 1] = dec[(p shr 8) and 0xFF]; lin[i * 3 + 2] = dec[p and 0xFF]
            }
            var best: FloatArray? = null; var bestC = -2f; var bestO = 0
            for (o in 0 until 8) {
                val (img, ow, oh) = orient(lin, w, h, o)
                val g = toGrid(img, ow, oh)
                val c = match(g, rawGrid)
                if (c > bestC) { bestC = c; best = g; bestO = o }
            }
            return Triple(best!!, bestC, bestO)
        }

        /** Orientation [o]: bit 2 = mirror first, then o % 4 quarter turns clockwise. */
        private fun orient(src: FloatArray, w: Int, h: Int, o: Int): Triple<FloatArray, Int, Int> {
            val mirror = o >= 4; val turns = o % 4
            val ow = if (turns % 2 == 0) w else h; val oh = if (turns % 2 == 0) h else w
            val out = FloatArray(w * h * 3)
            for (y in 0 until oh) for (x in 0 until ow) {
                // Destination (x, y) ← source (sx, sy).
                var sx: Int; var sy: Int
                when (turns) {
                    0 -> { sx = x; sy = y }
                    1 -> { sx = y; sy = h - 1 - x }
                    2 -> { sx = w - 1 - x; sy = h - 1 - y }
                    else -> { sx = w - 1 - y; sy = x }
                }
                if (mirror) sx = w - 1 - sx
                val d = (y * ow + x) * 3; val s = (sy * w + sx) * 3
                out[d] = src[s]; out[d + 1] = src[s + 1]; out[d + 2] = src[s + 2]
            }
            return Triple(out, ow, oh)
        }

        /** Correlation of log brightness, −1…1. */
        fun match(a: FloatArray, b: FloatArray): Float {
            val n = a.size / 3
            val la = DoubleArray(n); val lb = DoubleArray(n)
            var ma = 0.0; var mb = 0.0
            for (i in 0 until n) {
                la[i] = ln(maxOf(1e-4f, LUM[0] * a[i * 3] + LUM[1] * a[i * 3 + 1] + LUM[2] * a[i * 3 + 2]).toDouble())
                lb[i] = ln(maxOf(1e-4f, LUM[0] * b[i * 3] + LUM[1] * b[i * 3 + 1] + LUM[2] * b[i * 3 + 2]).toDouble())
                ma += la[i]; mb += lb[i]
            }
            ma /= n; mb /= n
            var sab = 0.0; var saa = 0.0; var sbb = 0.0
            for (i in 0 until n) { val x = la[i] - ma; val y = lb[i] - mb; sab += x * y; saa += x * x; sbb += y * y }
            if (saa <= 0.0 || sbb <= 0.0) return 0f
            return (sab / sqrt(saa * sbb)).toFloat()
        }

        /** Scales [raw] so its mid-tones sit at the preview's brightness (the calibration learns shape, not exposure). */
        fun matchLevel(raw: FloatArray, preview: FloatArray) {
            val r = ArrayList<Float>()
            for (i in 0 until raw.size / 3) {
                val pl = LUM[0] * preview[i * 3] + LUM[1] * preview[i * 3 + 1] + LUM[2] * preview[i * 3 + 2]
                val rl = LUM[0] * raw[i * 3] + LUM[1] * raw[i * 3 + 1] + LUM[2] * raw[i * 3 + 2]
                if (pl in 0.03f..0.7f && rl > 1e-5f) r += pl / rl
            }
            if (r.size < 20) return
            r.sort()
            val k = r[r.size / 2]
            for (i in raw.indices) raw[i] *= k
        }
    }
}
