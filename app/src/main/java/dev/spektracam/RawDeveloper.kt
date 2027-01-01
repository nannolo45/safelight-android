package dev.spektracam

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * A RAW_SENSOR frame plus everything needed to develop it, extracted from Camera2 metadata.
 * Per-CFA-position arrays are indexed by (y & 1) * 2 + (x & 1).
 */
class RawFrame(
    val w: Int,
    val h: Int,
    data: ShortArray,              // unsigned 16-bit samples, row-contiguous
    val cfaColor: IntArray,        // per position: 0 = R, 1 = G, 2 = B
    val black: FloatArray,         // per position
    val white: Float,
    val gains: FloatArray,         // per position: the camera's AWB gains (COLOR_CORRECTION_GAINS)
    val ccm: FloatArray,           // 3×3 row-major, white-balanced camera RGB → linear sRGB
    val shading: Shading?,         // lens shading correction map
) {
    /** Unsigned 16-bit samples, row-contiguous. Empty while [spill]ed to disk (1.5.19). */
    var data: ShortArray = data
        private set
    private var spilled: java.io.File? = null
    private var held = false
    /** 1.5.146: where the samples start in [spilled], and whether that file belongs to a saved photo (then it stays). */
    private var spilledAt = 0L
    private var keepFile = false

    /** 1.5.146: frees the samples (they are saved elsewhere; this frame isn't developed). */
    @Synchronized fun drop() { data = ShortArray(0) }

    /** 1.5.146: the samples are in a saved photo's [file] at [at] ([ShotStore]); [take] reads them. */
    @Synchronized fun onDisk(file: java.io.File, at: Long) { spilled = file; spilledAt = at; keepFile = true; data = ShortArray(0) }

    /**
     * 1.5.19: a shot waiting in the develop queue parks its samples in [file] so many shots can wait without filling
     * memory. Does nothing once development has taken the frame ([take]).
     */
    @Synchronized fun spill(file: java.io.File) {
        if (held || spilled != null || data.isEmpty()) return
        try {
            val bb = java.nio.ByteBuffer.allocate(data.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            bb.asShortBuffer().put(data)
            file.writeBytes(bb.array())
            spilled = file
            data = ShortArray(0)
        } catch (e: Exception) { file.delete() }
    }

    /** Brings spilled samples back (before development); the frame stays in memory from here on. */
    @Synchronized fun take(): RawFrame {
        held = true
        val f = spilled ?: return this
        val out = ShortArray(w * h)
        // Read in pieces: a second full-size copy in memory isn't needed.
        val b = ByteArray(1 shl 20)
        val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        java.io.RandomAccessFile(f, "r").use { r ->
            r.seek(spilledAt)
            var at = 0
            while (at < out.size) {
                val n = minOf(b.size / 2, out.size - at)
                r.readFully(b, 0, n * 2)
                bb.clear(); bb.asShortBuffer().get(out, at, n)
                at += n
            }
        }
        data = out
        spilled = null
        if (!keepFile) f.delete()
        return this
    }

    /** 1.5.206: the samples [o] has, in memory or still on disk ([onDisk]). */
    @Synchronized fun samplesFrom(o: RawFrame) { val f = o.spilled; if (f != null) onDisk(f, o.spilledAt) else data = o.data }

    /** Human-readable capture metadata, for Camera info. */
    var flare = 0f
    /** Warmth AutoWb added at development (for Camera info). */
    var wbShift = 0f
    /** 1.5.57: white balance moved to the frame's measured neutral, away from the preview's (no calibration pair). */
    @Volatile var wbRebalanced = false
    /** Sensor noise model, variance = s·x + o in normalised RAW units (0..1 of white − black). */
    var noiseS = 0f
    var noiseO = 0f
    var diag: String = ""
    /** 1.5.115: quads whose clipped highlights [HighlightRebuild] rebuilt in the last development. */
    @Volatile var rebuiltQuads = 0

    /** Lens shading gain grid: [pos][row][col] flattened as pos * rows * cols + row * cols + col. */
    class Shading(val rows: Int, val cols: Int, val gains: FloatArray) {
        fun at(pos: Int, x: Float, y: Float): Float {
            val gx = (x * (cols - 1)).coerceIn(0f, (cols - 1).toFloat())
            val gy = (y * (rows - 1)).coerceIn(0f, (rows - 1).toFloat())
            val x0 = min(gx.toInt(), cols - 2).coerceAtLeast(0)
            val y0 = min(gy.toInt(), rows - 2).coerceAtLeast(0)
            val tx = gx - x0
            val ty = gy - y0
            val b = pos * rows * cols + y0 * cols + x0
            val x1 = if (cols > 1) 1 else 0
            val y1 = if (rows > 1) cols else 0
            val top = gains[b] + (gains[b + x1] - gains[b]) * tx
            val bot = gains[b + y1] + (gains[b + y1 + x1] - gains[b + y1]) * tx
            return top + (bot - top) * ty
        }
    }

    companion object {
        /** Camera2 CFA arrangement → colour per position. 0 RGGB, 1 GRBG, 2 GBRG, 3 BGGR. */
        fun cfaColors(arrangement: Int): IntArray = when (arrangement) {
            0 -> intArrayOf(0, 1, 1, 2)
            1 -> intArrayOf(1, 0, 2, 1)
            2 -> intArrayOf(1, 2, 0, 1)
            3 -> intArrayOf(2, 1, 1, 0)
            else -> error("Unsupported CFA arrangement $arrangement")
        }

        /** Camera2 CFA arrangement → index into RggbChannelVector / lens-shading channels (R, Geven, Godd, B) per position. */
        fun rggbIndex(arrangement: Int): IntArray = when (arrangement) {
            0 -> intArrayOf(0, 1, 2, 3)
            1 -> intArrayOf(1, 0, 3, 2)
            2 -> intArrayOf(2, 3, 0, 1)
            3 -> intArrayOf(3, 2, 1, 0)
            else -> error("Unsupported CFA arrangement $arrangement")
        }
    }
}

object RawDeveloper {
    /**
     * Settings › Capture › Processing › "Lens colour correction" = "Brightness only": the camera's shading map is
     * used for brightness (its green channel) but not for colour. For checking whether colour casts that change
     * across the frame come from the map.
     */
    @Volatile var shadingLumaOnly = false

    /** [block]: exposure-matched linear sRGB per 8×8 block (mw × mh × 3), for preview calibration. */
    class Result(
        val pixels: IntArray, val width: Int, val height: Int,
        val norm: Float, val block: FloatArray, val mw: Int, val mh: Int,
        /** 1.5.18: the sharpening already ran on the denoised brightness. */
        val lumaSharpened: Boolean = false,
    )

    /**
     * Where sensor pixel (x, y) lands in the upright output, for a clockwise [rotation] followed by an
     * optional horizontal mirror. Same result as Matrix.postRotate(rotation) then postScale(-1, 1).
     */
    class Orient(val w: Int, val h: Int, rotation: Int, private val mirror: Boolean) {
        private val rot = ((rotation % 360) + 360) % 360
        val outW = if (rot == 90 || rot == 270) h else w
        val outH = if (rot == 90 || rot == 270) w else h
        fun index(x: Int, y: Int): Int {
            var ox: Int; val oy: Int
            when (rot) {
                90 -> { ox = h - 1 - y; oy = x }
                180 -> { ox = w - 1 - x; oy = h - 1 - y }
                270 -> { ox = y; oy = w - 1 - x }
                else -> { ox = x; oy = y }
            }
            if (mirror) ox = outW - 1 - ox
            return oy * outW + ox
        }
    }

    /**
     * Develop a RAW frame to sRGB pixels (sensor orientation) through the film look.
     * Exposure is normalised so mid-tones match the phone's own JPEG ([jpegLum], linear luminance grid
     * in sensor orientation); [normOverride] skips that (tests).
     */
    suspend fun develop(
        frame: RawFrame, lut: Lut, look: Look, seed: Int,
        jpegLum: FloatArray? = null, jpegW: Int = 0, jpegH: Int = 0,
        normOverride: Float? = null,
        /** Expose with [AutoExposure] (same metering as the preview) instead of matching the phone's JPEG. */
        autoExposure: Boolean = false,
        exposureRatio: Float = 1f,
        p3: Boolean = false,
        rotation: Int = 0,
        mirror: Boolean = false,
        /** Scene brightness (EV at ISO 100): dim scenes are kept dimmer. NaN = unknown. */
        sceneEv: Float = Float.NaN,
        /** The camera's AWB was on Auto: refine its white balance (AutoWb), as the preview does. */
        autoWb: Boolean = false,
        /** 1.4.1: the preview's settled white balance correction (what was on screen) instead of a new estimate. */
        warmOverride: Float? = null,
        /** 1.5.18: unsharp amount applied to the denoised brightness (0 = none; the caller then sharpens the output). */
        sharpen: Float = 0f,
        /** 1.5.58: [LumaDenoise.keepForIso] of the shot. */
        nrKeep: Float = LumaDenoise.KEEP,
        /** 1.5.86: the shot's (effective) ISO: stronger colour denoise at coarse scales and the preview's dark-colour fade. 0 = off. */
        iso: Float = 0f,
        /** 1.5.48: graduated ND and the turn from sensor to the preview's portrait frame (the sensor orientation). */
        gnd: Gnd? = null, gndRotation: Int = 0,
        /** 1.5.72: bloom / mist filters, as on screen. */
        diffuse: List<Diffuse> = emptyList(),
        /** 1.5.80: develop through the physical emulsion ([Emulsion]: crystals per layer, irradiation, dye clouds) instead of the fast grain. */
        crystal: Boolean = false,
        /** A black-and-white stock: one layer of clouds for all three channels. */
        crystalBw: Boolean = false,
        /** 1.5.81: the look's stock, for its kind of crystals ([Emulsion.typeFor]). */
        crystalStock: String = "",
        /** 1.5.79: progress of the film step, 0 … 1 (called from worker threads; since 1.5.186 also without crystals). */
        progress: ((Float) -> Unit)? = null,
        /** 1.5.186: told as each step begins (the shoot screen's develop strip). */
        step: ((DevelopStep) -> Unit)? = null,
        /** 1.5.194: the samples are safe on disk: free them as soon as they have been read. */
        dropSamples: Boolean = false,
        /** 1.5.195: called often from the working threads; throws to give the development up ([MakeRoom]). */
        check: (() -> Unit)? = null,
    ): Result {
        val w = frame.w
        val h = frame.h
        val cfa = normalise(frame)
        if (dropSamples) frame.drop()
        // 1.5.86: lone hot photosites (Tom: red blobs at high ISO) would be spread by the demosaic into coloured spots.
        val hot = suppressHotPixels(cfa, w, h)
        if (hot > 0) android.util.Log.i("RawDeveloper", "hot photosites trimmed: $hot")

        check?.invoke()
        step?.invoke(DevelopStep.LIGHT)
        // Low-res linear image (8×8 blocks) for exposure matching and halation.
        val f = 8
        val mw = (w + f - 1) / f
        val mh = (h + f - 1) / f
        // Signed block means: the noise reducer needs them unbiased (1.1.7). Clipping each block at zero first lifted
        // deep shadows and tinted them, because the reducer takes almost all of their colour from this image.
        val signed = blockLinear(cfa, frame, mw, mh, f, clip = false)
        // The phone's ISP (which also drives the preview) subtracts lens flare / veiling glare from
        // its blacks; measure that offset against the phone JPEG and remove it from the RAW too.
        val flare = estimateFlare(FloatArray(signed.size) { max(0f, signed[it]) }, mw, mh, jpegLum, jpegW, jpegH)
        if (flare > 0f) for (i in signed.indices) signed[i] -= flare
        // Metering, halation and calibration work on the clipped copy.
        val block = FloatArray(signed.size) { max(0f, signed[it]) }
        // matchNorm puts the RAW on the phone JPEG's scale (used for preview calibration);
        // norm is the film exposure actually rendered.
        // 1.5.0: highlight compression, metered like the JPEG (AutoExposure.compress).
        val rawComp = FloatArray(1)
        val matchNorm = matchExposure(block, mw, mh, jpegLum, jpegW, jpegH)
        var evRaw = sceneEv
        val norm = normOverride
            ?: if (autoExposure) {
                // 1.3.16: as the preview: past the sensor's limit the scene is darker than its exposure says. The push is
                // measured on the phone-JPEG scale (matchNorm), the preview's.
                val g0 = AutoExposure.gainFromRgb(block, mw * mh, exposureRatio, sceneEv, Float.POSITIVE_INFINITY, rawComp)
                val push = g0 / exposureRatio / matchNorm
                if (push > 1f) evRaw = AutoExposure.effectiveEv(sceneEv, push)
                if (push > 1f) AutoExposure.gainFromRgb(block, mw * mh, exposureRatio, evRaw, Float.POSITIVE_INFINITY, rawComp) else g0
            } else matchNorm

        // 1.2.0: the camera's auto white balance leaves warm light warm; take part of that cast out (AutoWb).
        val wbShift = if (autoWb && warmOverride != null) warmOverride else AutoWb.warmShift(block, mw * mh, autoWb)
        @Suppress("NAME_SHADOWING") val look = AutoWb.apply(look, wbShift)
        frame.wbShift = wbShift
        val wb = look.wbGains()
        val halo = if (look.halation > 0.001f) {
            val m = FloatArray(mw * mh)
            for (i in m.indices) {
                val hs = look.halSrc
                val lum = (hs[0] * block[i * 3] * wb[0] + hs[1] * block[i * 3 + 1] * wb[1] + hs[2] * block[i * 3 + 2] * wb[2]) * norm
                m[i] = max(min(lum, Look.HAL_CLIP) - Look.HAL_THRESHOLD, 0f)
            }
            Developer.blurHalo(m, mw, mh, f, min(w, h), look.halSpread)
        } else null

        val match = LookMatch.gain(lut, look, LookMatch.level(evRaw))
        // 1.5.72: bloom / mist from the block means (RAW keeps its highlight headroom, so lights glow as they were).
        val dmap = diffuse.filter { it.on }.map { d -> Diffuse.map(d, mw, mh, f, w, h) { cx, cy, out ->
            val i = (cy * mw + cx) * 3
            for (k in 0..2) out[k] = block[i + k] * wb[k] * norm * match
        } }
        val proc = LookProcessor(lut, look, seed, w, h, halo, p3).also { it.clipNeutral = false; it.comp = if (normOverride == null && autoExposure) rawComp[0] else 0f
            it.match = match; it.gnd = gnd?.mapper(w, h, gndRotation); it.diff = dmap }
        val nr = NoiseReducer(frame, signed, mw, mh, f, look.nr, flare)
        val m = frame.ccm
        // 1.1.9: brightness noise is removed by the wavelet denoiser (edge-preserving), driven by the same noise model.
        // 1.5.54: sharpening is a gain on the denoiser's surviving detail (Sharpen.detailBoost), not an unsharp mask after it.
        val boost = if (sharpen > 0f) Sharpen.detailBoost(sharpen, look.sharpenRadius) else null
        step?.invoke(DevelopStep.NOISE)
        val yDen: FloatArray? = if (nr.active) {
            val scratch = ThreadLocal.withInitial { FloatArray(3) }
            LumaDenoise.run(w, h, look.nr, { x, y ->
                val c = scratch.get()!!
                demosaic(cfa, frame.cfaColor, w, h, x, y, c)
                0.2126f * (m[0] * c[0] + m[1] * c[1] + m[2] * c[2]) + 0.7152f * (m[3] * c[0] + m[4] * c[1] + m[5] * c[2]) +
                    0.0722f * (m[6] * c[0] + m[7] * c[1] + m[8] * c[2]) - flare
            }, { x, y, lum -> nr.lumaSigma(x, y, lum) }, boost, nrKeep, check)
        } else null
        // 1.2.8: colour noise by wavelets too (half resolution), replacing the 8×8-block colour pull.
        val chroma: ChromaDenoise.Planes? = if (nr.active) {
            val camScratch = ThreadLocal.withInitial { FloatArray(3) }
            ChromaDenoise.run(w, h, look.nr, { x, y, c ->
                val cam = camScratch.get()!!
                demosaic(cfa, frame.cfaColor, w, h, x, y, cam)
                c[0] = m[0] * cam[0] + m[1] * cam[1] + m[2] * cam[2] - flare
                c[1] = m[3] * cam[0] + m[4] * cam[1] + m[5] * cam[2] - flare
                c[2] = m[6] * cam[0] + m[7] * cam[1] + m[8] * cam[2] - flare
            }, { x, y, lum -> nr.lumaSigma(x, y, lum) }, ChromaDenoise.boostForIso(chromaCalibration(frame, nr.lumaUnit), iso), check)
        } else null
        check?.invoke()
        val out = IntArray(w * h)
        val darkT = Look.darkChromaT(iso.toInt())
        val orient = Orient(w, h, rotation, mirror)
        val grain = if (crystal) proc.emulsion(min(w, h), crystalBw, Emulsion.typeFor(crystalStock), StockPhysics.of(crystalStock)?.blurUm) else null
        step?.invoke(if (grain != null) DevelopStep.CRYSTALS else DevelopStep.FILM)
        val rowsDone = java.util.concurrent.atomic.AtomicInteger()
        /** Scene light of one pixel (demosaic, colour, noise reduction, exposure) into [px]. */
        fun pixel(x: Int, y: Int, cam: FloatArray, px: FloatArray, cd: FloatArray) {
                    demosaic(cfa, frame.cfaColor, w, h, x, y, cam)
                    px[0] = m[0] * cam[0] + m[1] * cam[1] + m[2] * cam[2] - flare
                    px[1] = m[3] * cam[0] + m[4] * cam[1] + m[5] * cam[2] - flare
                    px[2] = m[6] * cam[0] + m[7] * cam[1] + m[8] * cam[2] - flare
                    if (chroma != null && yDen != null) {
                        // Denoised brightness + denoised colour differences; green follows from Y = .2126 R + .7152 G + .0722 B.
                        chroma.at(x, y, cd)
                        val yv = yDen[y * w + x]
                        px[0] = yv + cd[0]; px[2] = yv + cd[1]
                        px[1] = yv - (0.2126f * cd[0] + 0.0722f * cd[1]) / 0.7152f
                    } else nr.apply(x, y, px, yDen?.get(y * w + x) ?: Float.NaN)
                    if (darkT > 0f) {
                        // 1.5.86: as the preview and the JPEG path (Look.darkChroma): colour fades out in the darks that
                        // hold only noise, measured on the phone-JPEG scale (matchNorm) the threshold was set on.
                        val yl = 0.2126f * px[0] + 0.7152f * px[1] + 0.0722f * px[2]
                        val k = Look.darkChroma(yl * matchNorm, darkT)
                        if (k < 1f) for (q in 0..2) px[q] = yl + (px[q] - yl) * k
                    }
                    px[0] = max(0f, px[0]) * norm
                    px[1] = max(0f, px[1]) * norm
                    px[2] = max(0f, px[2]) * norm
        }
        // 1.5.116: film edge effects (EdgeEffects): density grid of the picture first.
        if (proc.edgeP != null) {
            val cam = ThreadLocal.withInitial { FloatArray(3) }; val px = ThreadLocal.withInitial { FloatArray(3) }; val cd = ThreadLocal.withInitial { FloatArray(2) }
            proc.edge = EdgeEffects.build(w, h) { x, y, out ->
                val p = px.get()!!
                pixel(x, y, cam.get()!!, p, cd.get()!!)
                proc.light(p[0], p[1], p[2], p[0], p[1], p[2], x, y, out)
                proc.edgeDensityOfLight(out)
            }
        }
        if (grain == null) Developer.parallelRows(h) { y0, y1 ->
            val cam = FloatArray(3)
            val fv = FloatArray(3)
            val px = FloatArray(3)
            val cd = FloatArray(2)
            for (y in y0 until y1) {
                if (y and 15 == 0) check?.invoke()
                for (x in 0 until w) {
                    pixel(x, y, cam, px, cd)
                    out[orient.index(x, y)] = proc.shade(px[0], px[1], px[2], px[0], px[1], px[2], x, y, fv)
                }
                val n = rowsDone.incrementAndGet()
                if (n and 63 == 0) progress?.invoke(n / h.toFloat())
            }
        } else {
            // 1.5.80: strips of rows. Scene light of the strip and a margin (irradiation and dye clouds reach across it),
            // spread per layer by depth, through the negative to density, then the crystals, then the print.
            val done = java.util.concurrent.atomic.AtomicInteger()
            val cm = grain.cloudMargin; val sm = grain.scatterMargin
            Developer.parallelRows(h) { y0, y1 ->
                val cam = FloatArray(3)
                val fv = FloatArray(3)
                val px = FloatArray(3)
                val cd = FloatArray(2)
                val strip = CRYSTAL_STRIP
                val lightBuf = FloatArray((strip + 2 * (cm + sm)) * w * 3)
                val orig = FloatArray(strip * w * 3)
                val dev = FloatArray(strip * w * 3)
                var a = y0
                while (a < y1) {
                    check?.invoke()
                    val b = min(y1, a + strip)
                    val ly0 = max(0, a - cm - sm); val ly1 = min(h, b + cm + sm)
                    for (y in ly0 until ly1) for (x in 0 until w) {
                        pixel(x, y, cam, px, cd)
                        if (y >= a && y < b) { val l = ((y - a) * w + x) * 3; orig[l] = px[0]; orig[l + 1] = px[1]; orig[l + 2] = px[2] }
                        proc.light(px[0], px[1], px[2], px[0], px[1], px[2], x, y, fv)
                        val o = ((y - ly0) * w + x) * 3
                        lightBuf[o] = fv[0]; lightBuf[o + 1] = fv[1]; lightBuf[o + 2] = fv[2]
                    }
                    grain.scatter(lightBuf, w, ly1 - ly0)
                    for (i in 0 until (ly1 - ly0) * w) {
                        fv[0] = lightBuf[i * 3]; fv[1] = lightBuf[i * 3 + 1]; fv[2] = lightBuf[i * 3 + 2]
                        proc.densityOfLight(fv, i % w, ly0 + i / w)
                        lightBuf[i * 3] = fv[0]; lightBuf[i * 3 + 1] = fv[1]; lightBuf[i * 3 + 2] = fv[2]
                    }
                    grain.render(lightBuf, w, ly0, ly1, a, b, dev)
                    for (y in a until b) for (x in 0 until w) {
                        val o = ((y - ly0) * w + x) * 3
                        val l = ((y - a) * w + x) * 3
                        out[orient.index(x, y)] = proc.fromEmulsion(grain, lightBuf[o], lightBuf[o + 1], lightBuf[o + 2], dev[l], dev[l + 1], dev[l + 2],
                            orig[l], orig[l + 1], orig[l + 2], x, y, fv)
                    }
                    progress?.invoke(done.addAndGet(b - a) / h.toFloat())
                    a = b
                }
            }
        }
        for (i in block.indices) block[i] *= matchNorm
        frame.flare = flare
        return Result(out, orient.outW, orient.outH, norm, block, mw, mh, lumaSharpened = yDen != null && sharpen > 0f)
    }

    /**
     * Noise reduction steered by the sensor's own noise model. Each pixel is split into luminance
     * and colour difference; both are pulled toward the smooth 8×8-block image in proportion to how
     * noisy that brightness level is (Wiener-style weight signal² / (signal² + noise²)). Colour is
     * smoothed 4× harder than luminance, as in camera ISPs. Clean, low-ISO pixels pass untouched;
     * deep high-ISO shadows take the block average — unbiased, so blacks stay black instead of
     * turning into rectified blue-purple speckle once negatives are clipped.
     */
    /**
     * Colour noise per wavelet scale for this frame (1.2.8): a patch of simulated sensor noise (each CFA site with the noise
     * of a mid-grey level, through this frame's white-balance gains) demosaicked and put through the colour matrix exactly
     * as the photo is. Measured in units of [lumaUnit] (the brightness noise std of that same noise), so it pairs with
     * [NoiseReducer.lumaSigma].
     */
    private fun chromaCalibration(frame: RawFrame, lumaUnit: Float): Array<FloatArray> {
        val n = 256
        val rnd = java.util.Random(12345)
        val cg = FloatArray(3); for (pos in 0..3) cg[frame.cfaColor[pos]] = frame.gains[pos]
        val sim = FloatArray(n * n)
        for (y in 0 until n) for (x in 0 until n) sim[y * n + x] = rnd.nextGaussian().toFloat() * cg[frame.cfaColor[(y and 1) * 2 + (x and 1)]]
        val m = frame.ccm; val cam = FloatArray(3)
        return ChromaDenoise.calibrate({ x, y, c ->
            demosaic(sim, frame.cfaColor, n, n, x, y, cam)
            c[0] = (m[0] * cam[0] + m[1] * cam[1] + m[2] * cam[2]) / lumaUnit
            c[1] = (m[3] * cam[0] + m[4] * cam[1] + m[5] * cam[2]) / lumaUnit
            c[2] = (m[6] * cam[0] + m[7] * cam[1] + m[8] * cam[2]) / lumaUnit
        }, n)
    }

    /** 1.5.79: rows per strip of a crystal-grain development. */
    const val CRYSTAL_STRIP = 64

    class NoiseReducer(private val frame: RawFrame, private val block: FloatArray, private val mw: Int, private val mh: Int, private val f: Int, private val strength: Float = 1f,
                       /** The flare offset of this development (frame.flare is only stored after it). */ private val flare: Float = frame.flare) {
        private val greenPos = (0..3).firstOrNull { frame.cfaColor[it] == 1 } ?: 1
        private val s = frame.noiseS
        private val o = frame.noiseO
        private val amp: Float   // luminance noise variance per unit RAW variance, through WB gains and CCM
        init {
            val m = frame.ccm
            val cg = FloatArray(3)
            for (pos in 0..3) cg[frame.cfaColor[pos]] = frame.gains[pos]
            var a = 0f
            for (c in 0..2) {
                val l = 0.2126f * m[c] + 0.7152f * m[3 + c] + 0.0722f * m[6 + c]
                a += l * l * cg[c] * cg[c]
            }
            amp = a
        }
        val active get() = (s > 0f || o > 0f) && strength > 0f
        /** Brightness noise std of unit-variance noise at every CFA site (through gains and the colour matrix). */
        val lumaUnit get() = kotlin.math.sqrt(amp)

        companion object {
            /** 1.0.9: the 0.7.6 weights left high-ISO RAWs visibly noisier than the phone's own JPEG. */
            const val LUMA_BOOST = 2.5f
            const val CHROMA_BOOST = 20f   // × LUMA_BOOST → colour noise smoothed 50× harder than luma
        }

        /** Noise std of the developed brightness at ([x], [y]) for brightness [lum] (flare removed), at standard strength. */
        fun lumaSigma(x: Int, y: Int, lum: Float): Float {
            val sh = frame.shading?.at(greenPos, x / (frame.w - 1f), y / (frame.h - 1f)) ?: 1f
            val level = max(lum + flare, 0f) / sh
            return kotlin.math.sqrt(max((s * level + o) * sh * sh * amp, 0f))
        }

        /** [yd]: the wavelet-denoised brightness of this pixel (NaN = the old block pull, used by tests without it). */
        fun apply(x: Int, y: Int, px: FloatArray, yd: Float = Float.NaN) {
            if (!active) return
            // bilinear sample of the block image (block centres at f·i + (f−1)/2)
            val gx = ((x - (f - 1) * 0.5f) / f).coerceIn(0f, (mw - 1).toFloat())
            val gy = ((y - (f - 1) * 0.5f) / f).coerceIn(0f, (mh - 1).toFloat())
            val x0 = min(gx.toInt(), max(mw - 2, 0)); val y0 = min(gy.toInt(), max(mh - 2, 0))
            val tx = gx - x0; val ty = gy - y0
            val x1 = if (mw > 1) 1 else 0; val y1 = if (mh > 1) mw else 0
            val b = y0 * mw + x0
            var ll = 0f; var lr = 0f; var lg = 0f; var lb = 0f
            for (c in 0..2) {
                val top = block[b * 3 + c] + (block[(b + x1) * 3 + c] - block[b * 3 + c]) * tx
                val bot = block[(b + y1) * 3 + c] + (block[(b + y1 + x1) * 3 + c] - block[(b + y1) * 3 + c]) * tx
                val v = top + (bot - top) * ty
                when (c) { 0 -> lr = v; 1 -> lg = v; else -> lb = v }
            }
            ll = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb
            val sh = frame.shading?.at(greenPos, x / (frame.w - 1f), y / (frame.h - 1f)) ?: 1f
            val level = max(ll + flare, 0f) / sh                 // back to sensor units
            val varY = (s * level + o) * sh * sh * amp * strength * LUMA_BOOST
            val sig = ll * ll   // signed block means: deep shadows near zero still get almost all of the smoothing
            val kl = sig / (sig + varY + 1e-12f)
            val kc = sig / (sig + CHROMA_BOOST * varY + 1e-12f)
            val yv = 0.2126f * px[0] + 0.7152f * px[1] + 0.0722f * px[2]
            val y2 = if (!yd.isNaN()) yd else ll + (yv - ll) * kl
            px[0] = y2 + (lr - ll) + ((px[0] - yv) - (lr - ll)) * kc
            px[1] = y2 + (lg - ll) + ((px[1] - yv) - (lg - ll)) * kc
            px[2] = y2 + (lb - ll) + ((px[2] - yv) - (lb - ll)) * kc
        }
    }

    /**
     * Black/white levels, lens shading and white-balance gains; clips highlights to neutral.
     * 1.1.7: the clip level is taken at each spot of the frame. Before, it was the same for every channel except for
     * that channel's own lens-shading gain, so blown highlights took on the colour of the shading map — a tint that
     * changed across the frame (stronger towards the corners, where the map's colour channels differ most).
     */
    suspend fun normalise(frame: RawFrame): FloatArray {
        val w = frame.w
        val h = frame.h
        val out = FloatArray(w * h)
        // 1.5.115: with [HighlightRebuild] clipped photosites are marked per quad and rebuilt afterwards instead of capped.
        val rebuild = HighlightRebuild.enabled && w >= 4 && h >= 4
        val clip = if (rebuild) ByteArray((w / 2) * (h / 2)) else null
        val qw = w / 2
        val range = FloatArray(4) { frame.white - frame.black[it] }
        val sh = frame.shading
        val lumaOnly = shadingLumaOnly
        // Green positions (for "brightness only": the green map for every channel).
        val greenPos = (0..3).firstOrNull { frame.cfaColor[it] == 1 } ?: 1
        Developer.parallelRows(h) { y0, y1 ->
            val s4 = FloatArray(4)
            for (y in y0 until y1) {
                val ny = if (h > 1) y / (h - 1f) else 0f
                var lastCell = -1
                var cap = 0f
                for (x in 0 until w) {
                    val nx = if (w > 1) x / (w - 1f) else 0f
                    // Shading gains change slowly: refresh them every 8 pixels.
                    val cell = x shr 3
                    if (cell != lastCell) {
                        lastCell = cell
                        cap = Float.MAX_VALUE
                        for (p in 0..3) {
                            s4[p] = if (sh == null) 1f else sh.at(if (lumaOnly) greenPos else p, nx, ny)
                            cap = min(cap, s4[p] * frame.gains[p])
                        }
                    }
                    val pos = (y and 1) * 2 + (x and 1)
                    val i = y * w + x
                    val raw = (frame.data[i].toInt() and 0xFFFF) - frame.black[pos]
                    // Not clipped at 0: dark-frame noise must average out, or blacks turn milky.
                    val v = (raw / range[pos]).coerceAtMost(1f)
                    if (clip != null) {
                        out[i] = v * s4[pos] * frame.gains[pos]
                        if (v >= HighlightRebuild.CLIP_T && (x shr 1) < qw && (y shr 1) < h / 2) {
                            val q = (y shr 1) * qw + (x shr 1)
                            clip[q] = (clip[q].toInt() or (1 shl pos)).toByte()
                        }
                    }
                    // A clipped photosite must not turn coloured: cap every channel where the first one clips here.
                    else out[i] = min(v * s4[pos] * frame.gains[pos], cap)
                }
            }
        }
        if (clip != null) {
            val lumaOnly2 = lumaOnly
            var lowClip = Float.MAX_VALUE
            for (p in 0..3) lowClip = min(lowClip, frame.gains[p])
            val n = HighlightRebuild.run(out, w, h, frame.cfaColor, clip, { pos, x, y ->
                val s = sh?.at(if (lumaOnly2) greenPos else pos, if (w > 1) x / (w - 1f) else 0f, if (h > 1) y / (h - 1f) else 0f) ?: 1f
                s * frame.gains[pos]
            }, lowClip)
            if (n > 0) runCatching { android.util.Log.i("RawDeveloper", "highlights rebuilt in $n quads") }
            frame.rebuiltQuads = n
        }
        return out
    }

    /**
     * 1.5.86: a photosite brighter than [HOT_RATIO] × the brightest of its 8 same-colour neighbours (2 sites away) plus
     * [HOT_ABS], and as much brighter than the 4 touching sites of the other colours, is a hot (or stuck) pixel or a lone
     * noise spike, not light: the lens spreads even a point of light over the touching sites. The
     * Malvar demosaic spreads such a site, with its negative lobes, into a red, blue or green spot a few pixels wide,
     * and the colour denoiser keeps it because it is far above the noise (it looks like a colour edge). It is trimmed to
     * that brightest neighbour. In place; returns how many sites were trimmed.
     */
    suspend fun suppressHotPixels(cfa: FloatArray, w: Int, h: Int): Int {
        if (w < 5 || h < 5) return 0
        val fixes = java.util.concurrent.ConcurrentLinkedQueue<LongArray>()
        Developer.parallelRows(h - 4) { r0, r1 ->
            var idx = IntArray(64); var vals = FloatArray(64); var n = 0
            for (y in r0 + 2 until r1 + 2) {
                val row = y * w
                for (x in 2 until w - 2) {
                    val c = cfa[row + x]
                    if (c <= HOT_ABS) continue
                    val up = row - 2 * w; val dn = row + 2 * w
                    var m = cfa[up + x - 2]
                    m = max(m, cfa[up + x]); m = max(m, cfa[up + x + 2])
                    m = max(m, cfa[row + x - 2]); m = max(m, cfa[row + x + 2])
                    m = max(m, cfa[dn + x - 2]); m = max(m, cfa[dn + x]); m = max(m, cfa[dn + x + 2])
                    if (c <= HOT_RATIO * max(m, 0f) + HOT_ABS) continue
                    // Real light (a glint) also falls on the touching sites of the other colours; a hot site stands alone.
                    var a = cfa[row + x - 1]
                    a = max(a, cfa[row + x + 1]); a = max(a, cfa[row - w + x]); a = max(a, cfa[row + w + x])
                    if (c > HOT_RATIO * max(a, 0f) + HOT_ABS) {
                        if (n == idx.size) { idx = idx.copyOf(n * 2); vals = vals.copyOf(n * 2) }
                        idx[n] = row + x; vals[n] = max(m, 0f); n++
                    }
                }
            }
            if (n > 0) fixes.add(LongArray(n) { (idx[it].toLong() shl 32) or (java.lang.Float.floatToRawIntBits(vals[it]).toLong() and 0xFFFFFFFFL) })
        }
        var count = 0
        for (a in fixes) for (e in a) { cfa[(e ushr 32).toInt()] = java.lang.Float.intBitsToFloat(e.toInt()); count++ }
        return count
    }
    /** See [suppressHotPixels]. */
    const val HOT_RATIO = 2f
    const val HOT_ABS = 0.01f

    private fun refl(v: Int, n: Int): Int = when {
        v < 0 -> -v
        v >= n -> 2 * (n - 1) - v
        else -> v
    }

    /** Malvar–He–Cutler (2004) linear demosaic at one pixel. */
    fun demosaic(cfa: FloatArray, colors: IntArray, w: Int, h: Int, x: Int, y: Int, out: FloatArray) {
        val interior = x >= 2 && y >= 2 && x < w - 2 && y < h - 2
        val xm1: Int; val xp1: Int; val xm2: Int; val xp2: Int
        val ym1: Int; val yp1: Int; val ym2: Int; val yp2: Int
        if (interior) {
            xm1 = x - 1; xp1 = x + 1; xm2 = x - 2; xp2 = x + 2
            ym1 = y - 1; yp1 = y + 1; ym2 = y - 2; yp2 = y + 2
        } else {
            xm1 = refl(x - 1, w); xp1 = refl(x + 1, w); xm2 = refl(x - 2, w); xp2 = refl(x + 2, w)
            ym1 = refl(y - 1, h); yp1 = refl(y + 1, h); ym2 = refl(y - 2, h); yp2 = refl(y + 2, h)
        }
        val r0 = y * w; val rm1 = ym1 * w; val rp1 = yp1 * w; val rm2 = ym2 * w; val rp2 = yp2 * w
        val c = cfa[r0 + x]
        val n1 = cfa[rm1 + x]; val s1 = cfa[rp1 + x]; val w1 = cfa[r0 + xm1]; val e1 = cfa[r0 + xp1]
        val n2 = cfa[rm2 + x]; val s2 = cfa[rp2 + x]; val w2 = cfa[r0 + xm2]; val e2 = cfa[r0 + xp2]
        val diag = cfa[rm1 + xm1] + cfa[rm1 + xp1] + cfa[rp1 + xm1] + cfa[rp1 + xp1]
        val color = colors[(y and 1) * 2 + (x and 1)]
        if (color == 1) {
            val horiz = (5f * c + 4f * (w1 + e1) - (w2 + e2) - diag + 0.5f * (n2 + s2)) / 8f
            val vert = (5f * c + 4f * (n1 + s1) - (n2 + s2) - diag + 0.5f * (w2 + e2)) / 8f
            val horizColor = colors[(y and 1) * 2 + ((x + 1) and 1)]
            out[1] = c
            if (horizColor == 0) { out[0] = horiz; out[2] = vert }
            else { out[2] = horiz; out[0] = vert }
        } else {
            val g = (4f * c + 2f * (n1 + s1 + w1 + e1) - (n2 + s2 + w2 + e2)) / 8f
            val other = (6f * c + 2f * diag - 1.5f * (n2 + s2 + w2 + e2)) / 8f
            out[1] = g
            if (color == 0) { out[0] = c; out[2] = other } else { out[2] = c; out[0] = other }
        }
    }

    /** Average each f×f block per colour, then apply the CCM → linear sRGB (3 floats per block). */
    suspend fun blockLinear(cfa: FloatArray, frame: RawFrame, mw: Int, mh: Int, f: Int, clip: Boolean = true): FloatArray {
        val w = frame.w
        val h = frame.h
        val out = FloatArray(mw * mh * 3)
        val m = frame.ccm
        Developer.parallelRows(mh) { b0, b1 ->
            val sum = FloatArray(3)
            val cnt = IntArray(3)
            for (by in b0 until b1) {
                for (bx in 0 until mw) {
                    sum.fill(0f); cnt.fill(0)
                    for (y in by * f until min(h, by * f + f)) for (x in bx * f until min(w, bx * f + f)) {
                        val col = frame.cfaColor[(y and 1) * 2 + (x and 1)]
                        sum[col] += cfa[y * w + x]; cnt[col]++
                    }
                    val r = if (cnt[0] > 0) sum[0] / cnt[0] else 0f
                    val g = if (cnt[1] > 0) sum[1] / cnt[1] else 0f
                    val b = if (cnt[2] > 0) sum[2] / cnt[2] else 0f
                    val o = (by * mw + bx) * 3
                    val lo = if (clip) 0f else -Float.MAX_VALUE
                    out[o] = max(lo, m[0] * r + m[1] * g + m[2] * b)
                    out[o + 1] = max(lo, m[3] * r + m[4] * g + m[5] * b)
                    out[o + 2] = max(lo, m[6] * r + m[7] * g + m[8] * b)
                }
            }
        }
        return out
    }

    /**
     * Gain that makes the RAW mid-tones as bright as the phone's own JPEG (so the film is "exposed"
     * the way the preview looked). Median of per-block ratios over mid-tone blocks; falls back to
     * putting the log-average at middle grey.
     */
    /**
     * Black offset (RAW linear units) the phone applies on top of the sensor black level: fit
     * jpeg ≈ g·(raw − flare), with g from mid-tones and flare from the darkest JPEG blocks.
     * Capped at 2.5% of the phone's linear white so a bad match can't crush real shadows.
     */
    fun estimateFlare(block: FloatArray, mw: Int, mh: Int, jpegLum: FloatArray?, jw: Int, jh: Int): Float {
        if (jpegLum == null || jw <= 0 || jh <= 0 || (jw >= jh) != (mw >= mh)) return 0f
        val n = mw * mh
        val rl = FloatArray(n)
        val jl = FloatArray(n)
        for (by in 0 until mh) for (bx in 0 until mw) {
            val i = by * mw + bx
            val o = i * 3
            rl[i] = 0.2126f * block[o] + 0.7152f * block[o + 1] + 0.0722f * block[o + 2]
            val jx = ((bx + 0.5f) / mw * jw).toInt().coerceIn(0, jw - 1)
            val jy = ((by + 0.5f) / mh * jh).toInt().coerceIn(0, jh - 1)
            jl[i] = jpegLum[jy * jw + jx]
        }
        // 1.3.12: a real veiling glare is a small share of the scene's light. In a near-dark room the phone JPEG's toe
        // crushes everything under ~1–2 % to black, and the estimate below then read that toe as "flare" worth up to
        // half of the RAW's mid-tones: subtracting it took far more from the weak (blue) channel than from red, so the
        // photo turned yellow, and the exposure then pushed what was left (more noise). Capped at 10 % of the median
        // and 0.5 % of the bright end.
        val sortedRl = rl.copyOf().also { it.sort() }
        val physCap = min(0.1f * sortedRl[n / 2], 0.005f * sortedRl[(n * 0.99f).toInt().coerceAtMost(n - 1)])
        var flare = 0f
        repeat(4) {
            val ratios = ArrayList<Float>()
            for (i in 0 until n) if (jl[i] in 0.05f..0.6f && rl[i] - flare > 1e-5f) ratios += jl[i] / (rl[i] - flare)
            if (ratios.size < 20) return flare
            ratios.sort()
            val g = ratios[ratios.size / 2]
            val d = ArrayList<Float>()
            for (i in 0 until n) if (jl[i] < 0.015f) d += rl[i] - jl[i] / g
            if (d.size < 20) return flare
            d.sort()
            flare = d[d.size / 2].coerceIn(0f, min(0.025f / g, physCap))
        }
        return flare
    }

    fun matchExposure(block: FloatArray, mw: Int, mh: Int, jpegLum: FloatArray?, jw: Int, jh: Int): Float {
        val ratios = ArrayList<Float>()
        if (jpegLum != null && jw > 0 && jh > 0 && (jw >= jh) == (mw >= mh)) {
            for (by in 0 until mh) for (bx in 0 until mw) {
                val o = (by * mw + bx) * 3
                val rl = 0.2126f * block[o] + 0.7152f * block[o + 1] + 0.0722f * block[o + 2]
                val jx = ((bx + 0.5f) / mw * jw).toInt().coerceIn(0, jw - 1)
                val jy = ((by + 0.5f) / mh * jh).toInt().coerceIn(0, jh - 1)
                val jl = jpegLum[jy * jw + jx]
                if (jl in 0.03f..0.7f && rl > 1e-5f) ratios += jl / rl
            }
        }
        if (ratios.size >= 20) {
            ratios.sort()
            return ratios[ratios.size / 2].coerceIn(0.25f, 32f)
        }
        var acc = 0.0
        var n = 0
        for (i in 0 until mw * mh) {
            val o = i * 3
            val rl = 0.2126f * block[o] + 0.7152f * block[o + 1] + 0.0722f * block[o + 2]
            if (rl > 1e-5f) { acc += ln(rl.toDouble()); n++ }
        }
        if (n == 0) return 1f
        val geo = exp(acc / n).toFloat()
        return (0.18f / geo).coerceIn(0.25f, 32f)
    }
}

/**
 * 1.5.13: the light's neutral, measured on the RAW frame itself, for the DNG's AsShotNeutral. Our white balance gains
 * (1.5.12) didn't describe the raw white: Tom's lamp-lit bathroom DNG measured white tiles at R/G 0.78, B/G 0.29 while
 * 1/gains said 0.88 / 0.31 and 1.5.12's "warmth taken out" 1.01 / 0.27 (cyan in darktable). Near-neutral surfaces are
 * found iteratively around the gains' neutral (lens shading applied, as raw editors do with the DNG's gain map) and
 * averaged; anything far from the gains' neutral falls back to it.
 */
object RawNeutral {
    const val WIDE = 16
    const val NARROW = 4
    /** Furthest (ln, per channel) the measured neutral may sit from the gains' before it's not trusted. 1.5.57: 0.4 → 0.6. */
    const val MAX_MOVE = 0.6f

    fun estimate(f: RawFrame, start: FloatArray): FloatArray {
        val step = 8
        val rows = f.h / 2 / step; val cols = f.w / 2 / step
        if (rows < 4 || cols < 4) return start
        val n = rows * cols
        val R = FloatArray(n); val G = FloatArray(n); val B = FloatArray(n)
        val range = f.white - f.black.average().toFloat()
        var k = 0
        for (by in 0 until rows) for (bx in 0 until cols) {
            val y = by * step * 2; val x = bx * step * 2
            val s = FloatArray(3); val c = IntArray(3)
            for (p in 0..3) {
                val py = y + p / 2; val px = x + p % 2
                val col = f.cfaColor[p]
                var v = ((f.data[py * f.w + px].toInt() and 0xFFFF) - f.black[p]) / range
                f.shading?.let { sh -> v *= sh.at(p, px.toFloat() / f.w, py.toFloat() / f.h) }
                s[col] += v; c[col]++
            }
            R[k] = s[0] / maxOf(1, c[0]); G[k] = s[1] / maxOf(1, c[1]); B[k] = s[2] / maxOf(1, c[2]); k++
        }
        var nr = start[0] / start[1]; var nb = start[2] / start[1]
        // 1.5.57: up to 16 wide passes (until it stops moving), then 4 narrow ones. With 2 + 4 the estimate stopped
        // short of the light when the loop's gains were far off (Tom's concert DNG: 0.86/0.33 from a 0.7/0.4 start;
        // now 1.05/0.28 from any start, the walls' own 1.05–1.09 / 0.26–0.30).
        var wideLeft = WIDE
        var it = 0
        while (it < WIDE + NARROW) {
            val wide = wideLeft > 0
            // The first two passes look further (0.5): with the gains far off, nothing may sit within 0.25 yet.
            val t = if (!wide) 0.12f else if (it < 2) 0.5f else 0.25f
            var sw = 0.0; var sr = 0.0; var sb = 0.0
            for (i in 0 until n) {
                val g = G[i]; val r = R[i]; val b = B[i]
                if (g < 0.02f || r <= 0f || b <= 0f || maxOf(r, g, b) > 0.9f) continue
                val lr = kotlin.math.ln(r / g / nr); val lb = kotlin.math.ln(b / g / nb)
                if (kotlin.math.abs(lr) >= t || kotlin.math.abs(lb) >= t) continue
                sw += g; sr += g * kotlin.math.ln(r / g); sb += g * kotlin.math.ln(b / g)
            }
            if (sw <= 0.0) return start
            val nnr = kotlin.math.exp(sr / sw).toFloat(); val nnb = kotlin.math.exp(sb / sw).toFloat()
            val still = kotlin.math.abs(kotlin.math.ln(nnr / nr)) < 1e-3f && kotlin.math.abs(kotlin.math.ln(nnb / nb)) < 1e-3f
            nr = nnr; nb = nnb
            if (wide) { wideLeft--; if (still) { wideLeft = 0; it = WIDE } else it++ } else it++
        }
        val sr = start[0] / start[1]; val sb = start[2] / start[1]
        if (kotlin.math.abs(kotlin.math.ln(nr / sr)) > MAX_MOVE || kotlin.math.abs(kotlin.math.ln(nb / sb)) > MAX_MOVE) return start
        return floatArrayOf(nr, 1f, nb)
    }
}
