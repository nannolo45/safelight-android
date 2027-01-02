package dev.spektracam

import java.io.File
import java.lang.reflect.Modifier

/**
 * Developing on a computer (Tom, 2 Jan 2027): one photo's settings in the text file `job.txt` that travels with its RAW
 * over the NAS. It holds everything development reads besides the picture files, as it was on the phone: the finished
 * [Look] (global adjustments and film hues are already in it), the shot, and the camera's numbers for the RAW.
 * No Android in here: the phone writes it, the computer reads it.
 *
 * One `name=value` per line. Names a version doesn't know are skipped (but see [tooNew]), missing ones keep their default;
 * a change that older computer apps would develop wrongly needs a higher [FORMAT].
 */
class ComputerJob(
    /** The Safelight version that wrote it. */
    val app: String,
    val stamp: String, val takenAt: Long,
    val recipe: Recipe, val title: String, val look: Look, val evThirds: Int,
    val rotation: Int, val mirror: Boolean, val exposureNs: Long?, val iso: Int?,
    val exposureRatio: Float, val compEv: Float, val meterBias: Float, val warm: Float?, val decode: CamDecode?,
    val gnd: Gnd?, val diffuse: List<Diffuse>,
    val fNumber: Float, val sensorOrientation: Int, val autoWb: Boolean, val wbName: String,
    val crystal: Boolean, val border: String, val frameNo: Int, val frameRatio: Float,
    val p3: Boolean, val quality: Int, val finish: String, val seed: Int, val keep: Boolean,
    val switches: Switches,
    /** The RAW samples' file beside this one and where they start in it; the frame holds everything but the samples. */
    val rawName: String, val rawAt: Long, val raw: RawFrame,
) {
    /** The engine's own switches (Settings › Photo › Development), which development reads as globals. */
    data class Switches(
        val grainAuto: Boolean = true, val rebuildHighlights: Boolean = true, val protectHighlights: Boolean = true,
        val dimScenes: Boolean = true, val compressHighlights: Boolean = true, val wbStrength: Float = 0.6f,
    ) {
        fun set() {
            Look.grainAuto = grainAuto; HighlightRebuild.enabled = rebuildHighlights; AutoExposure.protectHighlights = protectHighlights
            AutoExposure.keepDimScenesDim = dimScenes; AutoExposure.compressHighlights = compressHighlights; AutoWb.strength = wbStrength
        }
        companion object {
            fun now() = Switches(Look.grainAuto, HighlightRebuild.enabled, AutoExposure.protectHighlights, AutoExposure.keepDimScenesDim,
                AutoExposure.compressHighlights, AutoWb.strength)
        }
    }

    /** How bright the scene was, as [ShotPicture.sceneEv]. */
    val sceneEv: Float get() = exposureNs?.let { e -> iso?.let { i ->
        AutoExposure.sceneEv((e / exposureRatio.toDouble().coerceAtLeast(1e-6)).toLong(), i, fNumber) + compEv } } ?: Float.NaN

    fun encode(): String {
        val o = StringBuilder()
        fun put(k: String, v: Any?) { if (v != null) o.append(k).append('=').append(v.toString().replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "")).append('\n') }
        fun put(k: String, v: FloatArray) = put(k, v.joinToString(" "))
        put("safelight", FORMAT); put("app", app); put("stamp", stamp); put("takenAt", takenAt)
        put("recipe", recipe.encode()); put("title", title); put("ev", evThirds)
        for (f in LOOK_FIELDS) put("look.${f.name}", f.get(look).let { if (it is List<*>) it.joinToString(" ") else it })
        put("rotation", rotation); put("mirror", mirror); put("exposureNs", exposureNs); put("iso", iso)
        put("exposureRatio", exposureRatio); put("compEv", compEv); put("meterBias", meterBias); put("warm", warm); put("decode", decode?.serialize())
        gnd?.let { put("gnd", floatArrayOf(it.stops, it.angle, it.cu, it.cv, it.soft)) }
        put("diffuse", diffuse.joinToString(" ") { "${it.kind}:${it.strength}:${it.size}" })
        put("fNumber", fNumber); put("sensorOrientation", sensorOrientation); put("autoWb", autoWb); put("wbName", wbName)
        put("crystal", crystal); put("border", border); put("frameNo", frameNo); put("frameRatio", frameRatio)
        put("p3", p3); put("quality", quality); put("finish", finish); put("seed", seed); put("keep", keep)
        put("sw.grainAuto", switches.grainAuto); put("sw.rebuildHighlights", switches.rebuildHighlights); put("sw.protectHighlights", switches.protectHighlights)
        put("sw.dimScenes", switches.dimScenes); put("sw.compressHighlights", switches.compressHighlights); put("sw.wbStrength", switches.wbStrength)
        put("raw.file", rawName); put("raw.at", rawAt); put("raw.w", raw.w); put("raw.h", raw.h); put("raw.cfa", raw.cfaColor.joinToString(" "))
        put("raw.black", raw.black); put("raw.white", raw.white); put("raw.gains", raw.gains); put("raw.ccm", raw.ccm)
        raw.shading?.let { put("raw.shadingRows", it.rows); put("raw.shadingCols", it.cols); put("raw.shading", it.gains) }
        put("raw.noiseS", raw.noiseS); put("raw.noiseO", raw.noiseO); put("raw.wbRebalanced", raw.wbRebalanced)
        put("end", 1)
        return o.toString()
    }

    companion object {
        const val FORMAT = 1
        const val FILE = "job.txt"

        private val LOOK_FIELDS: List<java.lang.reflect.Field> =
            Look::class.java.declaredFields.filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }.onEach { it.isAccessible = true }

        private fun map(text: String): Map<String, String> = text.lineSequence().mapNotNull { l ->
            val i = l.indexOf('='); if (i <= 0) null else l.substring(0, i) to unescape(l.substring(i + 1))
        }.toMap()

        private fun unescape(s: String): String {
            if ('\\' !in s) return s
            val o = StringBuilder(); var i = 0
            while (i < s.length) { val c = s[i++]; if (c == '\\' && i < s.length) { val d = s[i++]; o.append(if (d == 'n') '\n' else d) } else o.append(c) }
            return o.toString()
        }

        /**
         * Does [text] hold settings this version can't develop (a newer format, or a part of a look it doesn't know)? Such a
         * photo waits for an update. A newer app alone is no reason: the phone is updated far more often than computers.
         */
        fun tooNew(text: String): Boolean {
            val m = map(text); val known = LOOK_FIELDS.map { "look.${it.name}" }.toSet()
            return (m["safelight"]?.toIntOrNull() ?: 0) > FORMAT || m.keys.any { it.startsWith("look.") && it !in known }
        }

        /** The look's name and the time of the shot, for the list of waiting photos (cheap, never throws). */
        fun titleOf(text: String): Pair<String, Long> = map(text).let { (it["title"] ?: "") to (it["takenAt"]?.toLongOrNull() ?: 0L) }

        /** Reads a settings file; throws if it is damaged or cut off. [dir] holds the RAW. */
        fun decode(text: String, dir: File): ComputerJob {
            val m = map(text)
            fun s(k: String) = m[k] ?: error("the settings file lacks $k")
            fun fl(k: String) = s(k).split(' ').filter { it.isNotEmpty() }.map { it.toFloat() }.toFloatArray()
            check(s("safelight").toInt() <= FORMAT) { "written by a newer Safelight" }
            check("end" in m) { "the settings file is cut off" }
            val recipe = Recipe.decode(s("recipe")) ?: error("unreadable look")
            val ev = s("ev").toInt()
            val look = recipe.toLook(ev / 3f).copy()
            for (f in LOOK_FIELDS) m["look.${f.name}"]?.let { v ->
                when (f.type) {
                    Float::class.javaPrimitiveType -> f.setFloat(look, v.toFloat())
                    Int::class.javaPrimitiveType -> f.setInt(look, v.toInt())
                    Boolean::class.javaPrimitiveType -> f.setBoolean(look, v.toBoolean())
                    List::class.java -> f.set(look, v.split(' ').filter { it.isNotEmpty() }.map { it.toFloat() })
                    else -> error("look.${f.name}: unknown kind")
                }
            }
            val name = s("raw.file")
            check('/' !in name && '\\' !in name && name != "..") { "bad RAW name" }
            val shading = m["raw.shading"]?.let { RawFrame.Shading(s("raw.shadingRows").toInt(), s("raw.shadingCols").toInt(), fl("raw.shading")) }
            val raw = RawFrame(s("raw.w").toInt(), s("raw.h").toInt(), ShortArray(0), s("raw.cfa").split(' ').map { it.toInt() }.toIntArray(), fl("raw.black"), s("raw.white").toFloat(),
                fl("raw.gains"), fl("raw.ccm"), shading).also {
                it.onDisk(File(dir, name), s("raw.at").toLong())
                it.noiseS = s("raw.noiseS").toFloat(); it.noiseO = s("raw.noiseO").toFloat(); it.wbRebalanced = m["raw.wbRebalanced"].toBoolean()
            }
            val d = Switches()
            return ComputerJob(
                s("app"), s("stamp"), s("takenAt").toLong(), recipe, s("title"), look, ev,
                s("rotation").toInt(), s("mirror").toBoolean(), m["exposureNs"]?.toLong(), m["iso"]?.toInt(),
                s("exposureRatio").toFloat(), s("compEv").toFloat(), s("meterBias").toFloat(), m["warm"]?.toFloat(), m["decode"]?.let { CamDecode.parse(it) },
                m["gnd"]?.let { val g = fl("gnd"); Gnd(g[0], g[1], g[2], g[3], g[4]) },
                (m["diffuse"] ?: "").split(' ').filter { it.isNotEmpty() }.map { x -> x.split(':').let { Diffuse(it[0], it[1].toFloat(), it[2].toInt()) } },
                s("fNumber").toFloat(), s("sensorOrientation").toInt(), s("autoWb").toBoolean(), s("wbName"),
                s("crystal").toBoolean(), s("border"), s("frameNo").toInt(), s("frameRatio").toFloat(),
                s("p3").toBoolean(), s("quality").toInt(), s("finish"), s("seed").toInt(), s("keep").toBoolean(),
                Switches(m["sw.grainAuto"]?.toBoolean() ?: d.grainAuto, m["sw.rebuildHighlights"]?.toBoolean() ?: d.rebuildHighlights, m["sw.protectHighlights"]?.toBoolean() ?: d.protectHighlights,
                    m["sw.dimScenes"]?.toBoolean() ?: d.dimScenes, m["sw.compressHighlights"]?.toBoolean() ?: d.compressHighlights, m["sw.wbStrength"]?.toFloat() ?: d.wbStrength),
                name, s("raw.at").toLong(), raw)
        }
    }
}
