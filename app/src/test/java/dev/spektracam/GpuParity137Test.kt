package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File
import java.util.Random

/**
 * 1.3.7: writes build/gpuparity/cases.json, the CPU photo pipeline's output (Developer.processPixels) for one test
 * image through every look, with the uniforms the preview shader would get for the same look (mirrors
 * FilmRenderer.drawLook). An outside script (headless WebGL2) renders the real preview shader with those uniforms
 * and compares. Grain, halation and sharpening are off (random or approximate by design).
 */
class GpuParity137Test {
    private val w = 64
    private val h = 48

    private fun image(): IntArray {
        val rnd = Random(7)
        return IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            val (r, g, b) = when {
                y < 12 -> { val v = (x * 4 + y / 3).coerceAtMost(255); Triple(v, v, v) }
                y < 24 -> { // hue sweep, light
                    val hh = x / 64f * 6f; val s = hh.toInt(); val t = hh - s; val v = 60 + (y - 12) * 15
                    val c = floatArrayOf(1f, t, 0f, 1f - t)
                    val rgb = when (s) { 0 -> Triple(1f, t, 0f); 1 -> Triple(1f - t, 1f, 0f); 2 -> Triple(0f, 1f, t)
                        3 -> Triple(0f, 1f - t, 1f); 4 -> Triple(t, 0f, 1f); else -> Triple(1f, 0f, 1f - t) }
                    c.size
                    Triple((rgb.first * v).toInt(), (rgb.second * v).toInt(), (rgb.third * v).toInt())
                }
                y < 30 -> { val v = x / 2; Triple(v, (v * 0.8f).toInt(), (v * 0.6f).toInt()) } // dark warm ramp
                else -> Triple(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256))
            }
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    private val fast: CamDecode = run {
        val x = floatArrayOf(0f, .03226f, .06452f, .09677f, .12903f, .16129f, .19355f, .22581f, .25806f, .29032f, .32258f, .35484f, 1f)
        val y = floatArrayOf(0f, .0802f, .1711f, .2600f, .3363f, .3891f, .4340f, .4761f, .5181f, .5513f, .5836f, .6139f, 1f)
        CamDecode.fromCurve(Array(3) { x }, Array(3) { y })!!
    }

    private val tomCal = Calibration(
        FloatArray(Calibration.NODES) { 0.85f + 0.4f * it / (Calibration.NODES - 1) },
        floatArrayOf(1.25f, -0.2f, -0.05f, -0.1f, 1.18f, -0.08f, 0.02f, -0.25f, 1.23f), 12,
    )

    private fun lut(base: String): Lut {
        val b = baseById(base)
        return if (b.film) File("src/main/assets/" + Luts.assetPath(b.id, false)).inputStream().use { Lut.parseBin(it) }
        else BaseLuts.generate(b.id, false)
    }

    private fun arr(f: FloatArray) = f.joinToString(",", "[", "]") { "%.6g".format(it) }

    /** Same values as FilmRenderer.drawLook (preview gain → uWb). */
    private fun uniforms(lk: Look, gain: Float, n: Int, cal: Calibration, film: Boolean, lut: Lut? = null, comp: Float = 0f): String {
        // 1.5.3: the look's exposure match to No look rides on uWb, as in FilmRenderer (sceneEv unknown here: mid-grey).
        val wb = lk.wbGains().let { w -> val k = LookMatch.gain(lut, lk, LookMatch.level(Float.NaN)); FloatArray(3) { w[it] * k } }
        val dv = lut?.develop(lk.push, lk.filtWarm, lk.filtTint)
        val bb = lut?.bleach(lk.bleach)
        val ts = Look.toneDir(lk.toneShadowHue); val th = Look.toneDir(lk.toneHighHue)
        val zero = FloatArray(12)
        val m = linkedMapOf(
            "uWb" to arr(floatArrayOf(wb[0] * gain, wb[1] * gain, wb[2] * gain)),
            "uGain" to arr(floatArrayOf(lk.lutGain())),
            "uComp" to arr(floatArrayOf(comp)),
            "uN" to arr(floatArrayOf(n.toFloat())),
            "uHl" to "[${if (film) 1 else 0}]",
            "uStrength" to arr(floatArrayOf(lk.strength)),
            "uContrast" to arr(floatArrayOf(lk.contrast * Look.CONTRAST_MAX)),
            "uSat" to arr(floatArrayOf(1f + Look.effSaturation(lk.saturation, film))),
            "uVib" to arr(floatArrayOf(lk.vibrance)),
            "uCurve" to arr(floatArrayOf(lk.shadows * Look.CURVE_AMT, lk.highlights * Look.CURVE_AMT)),
            "uProtect" to arr(lut?.protect(lk.protect) ?: floatArrayOf(0f, 0f)),
            "uMixOn" to "[${if (lk.mixOn) 1 else 0}]",
            "uMix" to arr(if (lk.mix.size == 12) lk.mix.toFloatArray() else zero),
            "uMixHue" to arr(if (lk.mixHue.size == 12) lk.mixHue.toFloatArray() else zero),
            "uFade" to arr(floatArrayOf(lk.fade * Look.FADE_MAX)),
            "uToneOn" to "[${if (lk.toneOn) 1 else 0}]",
            "uToneS" to arr(floatArrayOf(ts[0], ts[1], lk.toneShadow)),
            "uToneH" to arr(floatArrayOf(th[0], th[1], lk.toneHigh)),
            "uToneBal" to arr(floatArrayOf(lk.toneBalance)),
            "uVig" to arr(floatArrayOf(lk.vignette)),
            "uCalCurve" to arr(cal.curve),
            "uCal" to arr(cal.matrix),
            "uDevOn" to "[${if (dv != null) 1 else 0}]",
            "uPushLog" to arr(floatArrayOf(if (lut?.print != null) 1f else Look.pushLog(lk.push))),
            "uFog" to arr(if (dv != null) floatArrayOf(dv[0], dv[1], dv[2]) else FloatArray(3)),
            "uDev" to arr(if (dv != null) floatArrayOf(dv[3], dv[4], dv[5], dv[6]) else floatArrayOf(1f, 0f, 0f, 0f)),
            "uResp" to arr(if (lk.responseOn) floatArrayOf(lk.responseAmt, FilmResponse.KINDS[lk.response].leaf) else FloatArray(2)),
            "uRespM" to arr(FilmResponse.KINDS[lk.response].m.let { m -> floatArrayOf(m[0], m[1], m[2], m[4], m[5], m[6], m[8], m[9], m[10]) }),
            "uRespSwing" to arr(floatArrayOf(FilmResponse.swing(lk.response))),
            "uRespIr" to arr(FilmResponse.KINDS[lk.response].m.let { m -> floatArrayOf(m[3], m[7], m[11]) }),
            "uBbOn" to "[${if (bb != null) 1 else 0}]",
            "uBbFloor" to arr(if (bb != null) floatArrayOf(bb[0], bb[1], bb[2]) else FloatArray(3)),
            "uBbW" to arr(if (bb != null) floatArrayOf(bb[3], bb[4], bb[5]) else floatArrayOf(1f, 1f, 1f)),
            "uBb" to arr(if (bb != null) floatArrayOf(bb[6], bb[7]) else FloatArray(2)),
        )
        return m.entries.joinToString(",", "{", "}") { "\"${it.key}\":${it.value}" }
    }

    @Test fun dump() = runBlocking {
        val src = image()
        val looks = ArrayList<Triple<String, String, Look>>()
        looks += Triple("No look", "neutral", Recipe(base = "neutral").toLook(0f))
        for (b in FILM_BASES) looks += Triple("stock ${b.id}", b.id, Recipe(base = b.id).toLook(0f))
        for (f in File("src/test/resources/packs").listFiles()!!.sortedBy { it.name }) {
            for ((name, r) in Recipe.parseShareCodes(f.readText()).looks) looks += Triple("${f.nameWithoutExtension}/$name", r.base, r.toLook(0f))
        }
        // Combinations on one stock, every control at once and at extremes.
        val p = Recipe(base = "portra400").toLook(0f)
        looks += Triple("combo strength 50", "portra400", p.copy(strength = 0.5f))
        looks += Triple("combo push +2 warm print", "portra400", p.copy(push = 2f, filtWarm = 1f))
        looks += Triple("combo pull -1 magenta print", "portra400", p.copy(push = -1f, filtTint = 1f))
        looks += Triple("combo doublex push +2", "doublex", Recipe(base = "doublex", grain = 20).toLook(0f).copy(push = 2f))
        looks += Triple("combo slide push +1 cool", "velvia100", Recipe(base = "velvia100").toLook(0f).copy(push = 1f, filtWarm = -0.7f))
        looks += Triple("combo bleach 100", "portra400", p.copy(bleach = 1f))
        looks += Triple("combo bleach 50 push +1", "portra400", p.copy(bleach = 0.5f, push = 1f))
        looks += Triple("combo slide bleach 100", "velvia100", Recipe(base = "velvia100").toLook(0f).copy(bleach = 1f))
        for (i in 1 until FilmResponse.KINDS.size) looks += Triple("combo response $i", if (i == 1) "ektachrome100" else "portra400", (if (i == 1) Recipe(base = "ektachrome100").toLook(0f) else p).copy(response = i, responseAmt = if (i % 2 == 0) 0.7f else 1f))
        looks += Triple("combo protect 1", "portra400", p.copy(protect = 1))
        looks += Triple("combo protect 2 ev+1", "portra400", p.copy(protect = 2, ev = 1f))
        looks += Triple("combo contrast +1", "portra400", p.copy(contrast = 1f))
        looks += Triple("combo contrast -1", "portra400", p.copy(contrast = -1f))
        looks += Triple("combo curve", "portra400", p.copy(shadows = 1f, highlights = -1f))
        looks += Triple("combo fade", "portra400", p.copy(fade = 1f))
        looks += Triple("combo sat -1", "portra400", p.copy(saturation = -1f))
        looks += Triple("combo sat +1", "portra400", p.copy(saturation = 1f))
        looks += Triple("combo vib +1", "portra400", p.copy(vibrance = 1f))
        looks += Triple("combo vib -1", "portra400", p.copy(vibrance = -1f))
        looks += Triple("combo warm tint", "portra400", p.copy(warm = 1f, tint = -1f))
        looks += Triple("combo tone", "portra400", p.copy(toneShadowHue = 7, toneShadow = 1f, toneHighHue = 1, toneHigh = 1f, toneBalance = 0.5f))
        looks += Triple("combo mix", "portra400", p.copy(mix = List(12) { if (it % 2 == 0) 1f else -1f }, mixHue = List(12) { if (it % 3 == 0) 1f else -0.5f }))
        looks += Triple("combo vignette", "portra400", p.copy(vignette = 1f))
        looks += Triple("combo all", "portra400", p.copy(strength = 0.8f, protect = 1, contrast = 0.5f, shadows = 0.5f, highlights = -0.5f, fade = 0.5f, saturation = 0.3f,
            toneShadow = 0.5f, toneHigh = 0.5f, mix = List(12) { 0.5f }, mixHue = List(12) { 0.3f }, vignette = 0.5f))

        val out = File("build/gpuparity").apply { mkdirs() }
        val sb = StringBuilder()
        sb.append("{\"w\":$w,\"h\":$h,\"src\":").append(src.joinToString(",", "[", "]") { (it and 0xFFFFFF).toString() })
        sb.append(",\"dec\":{\"fast\":[")
        sb.append((0..2).joinToString(",") { arr(fast.enc[it]) }).append("]}")
        val lutsUsed = LinkedHashMap<String, Lut>()
        sb.append(",\"cases\":[")
        var first = true
        for ((name, base, lk0) in looks) {
            val lk = lk0.copy(grain = 0f, halation = 0f, sharpen = 0f)
            val baseId = baseById(base).id
            val lut = lutsUsed.getOrPut(baseId) { lut(baseId) }
            val variants = if (name.startsWith("combo") || name.startsWith("stock") || name == "No look")
                listOf(Triple(1f, "fast", false), Triple(4f, "fast", false), Triple(0.5f, "fast", false), Triple(1f, "srgb", false), Triple(2f, "fast", true))
            else listOf(Triple(1f, "fast", false), Triple(3f, "fast", true))
            for ((gain, dec, calOn) in variants) {
                val cal = if (calOn) tomCal else Calibration.identity()
                val px = src.copyOf()
                // 1.5.0: highlight compression on the bright (×4) variant.
                val comp = if (gain == 4f || gain == 3f) 1.2f else 0f
                Developer.processPixels(px, w, h, lut, lk, 1, cal = cal, gainOverride = gain, warmOverride = 0f,
                    decode = if (dec == "fast") fast else CamDecode.SRGB, compIo = floatArrayOf(comp))
                if (!first) sb.append(','); first = false
                sb.append("{\"name\":\"").append(name.replace("\"", "'")).append(" g$gain $dec${if (calOn) " cal" else ""}${if (comp > 0f) " comp$comp" else ""}\",\"lut\":\"$baseId\",\"dec\":\"$dec\",\"u\":")
                sb.append(uniforms(lk, gain, lut.size, cal, lut.film, lut, comp))
                sb.append(",\"cpu\":").append(px.joinToString(",", "[", "]") { (it and 0xFFFFFF).toString() }).append('}')
            }
        }
        sb.append("],\"luts\":{")
        sb.append(lutsUsed.entries.joinToString(",") { "\"${it.key}\":{\"n\":${it.value.size},\"d\":${arr(it.value.data)}" + (it.value.print?.let { p -> ",\"p\":${arr(p.data)}" } ?: "") + "}" })
        sb.append("}}")
        File(out, "cases.json").writeText(sb.toString())
        println("gpuparity: ${looks.size} looks, ${lutsUsed.size} LUTs")
    }
}
