package dev.spektracam

import android.content.Context
import android.content.SharedPreferences

/**
 * 1.5.5: adjustments on top of every film look (Tom, 9 Dec: "a global slider (or sliders) in the looks tab"), set in
 * Settings › Looks › All looks. Applied where a recipe becomes a [Look] ([Recipe.toLook]), so the preview, photos,
 * RAW and the Lab all get them; No look (the neutral base) is left alone as the reference. 1.5.10 (Tom): every default
 * is zero (saturation was −10 %); Vibrance and Sharpening added.
 */
object GlobalLook {
    class Slider(val key: String, val name: String, val min: Int, val max: Int, val default: Int, val unit: String)
    val SLIDERS = listOf(
        Slider("gSat", "Saturation", -50, 50, 0, "%"),
        Slider("gVib", "Vibrance", -50, 50, 0, "%"),
        Slider("gCon", "Contrast", -5, 5, 0, ""),
        Slider("gWarm", "Filter warmth", -10, 10, 0, ""),
        Slider("gExp", "Brightness", -3, 3, 0, "⅓ st"),
        // 1.5.88 (Tom: "0 to 100 of the film's own grain, no more +100 %"): was gGrain, −100…+100 relative.
        Slider("gGrainPct", "Grain", 0, 100, 100, "%"),
        Slider("gHal", "Halation", -100, 100, 0, "%"),
        Slider("gSharp", "Sharpening", -100, 100, 0, "%"),
    )

    @Volatile private var prefs: SharedPreferences? = null
    fun init(c: Context) {
        if (prefs != null) return
        val p = c.applicationContext.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
        // 1.5.10: the old −10 % saturation default, if it was ever stored, goes back to the new zero default.
        if (!p.getBoolean("global0", false)) p.edit().apply { if (p.getInt("gSat", 0) == -10) remove("gSat") }.putBoolean("global0", true).apply()
        // 1.5.88: the old relative grain (−100…+100) becomes 0…100 % of the look's own; more than the look's own is gone.
        if (p.contains("gGrain")) p.edit().putInt("gGrainPct", (100 + p.getInt("gGrain", 0)).coerceIn(0, 100)).remove("gGrain").apply()
        prefs = p
    }

    /** Values for tests (null = from prefs / defaults). */
    @Volatile var override: Map<String, Int>? = null

    fun value(s: Slider): Int = (override?.get(s.key) ?: prefs?.getInt(s.key, s.default) ?: s.default).coerceIn(s.min, s.max)
    fun value(key: String): Int = value(SLIDERS.first { it.key == key })
    fun set(key: String, v: Int) { prefs?.edit()?.putInt(key, v)?.apply() }
    fun reset() { prefs?.edit()?.apply { SLIDERS.forEach { remove(it.key) } }?.apply() }

    /**
     * 1.5.83: bleach bypass from the Q menu tile (Tom): −1 = the look's own, else 0…100 % for every film look until
     * changed back (0 = off even where the look has some).
     */
    @Volatile var bleachOverride: Int? = null
    fun bleach(): Int = (bleachOverride ?: prefs?.getInt("gBleach", -1) ?: -1).coerceIn(-1, 100)
    fun setBleach(v: Int) { prefs?.edit()?.putInt("gBleach", v.coerceIn(-1, 100))?.apply() }

    /** Changes whenever a value does (for render caches). */
    fun key(): String = SLIDERS.joinToString(",") { value(it).toString() } + ",bb" + bleach()

    fun apply(l: Look, film: Boolean): Look {
        if (!film) return l
        val sat = value("gSat"); val con = value("gCon"); val warm = value("gWarm"); val exp = value("gExp")
        val grain = value("gGrainPct"); val hal = value("gHal"); val vib = value("gVib"); val sharp = value("gSharp")
        val bb = bleach()
        if (sat == 0 && con == 0 && warm == 0 && exp == 0 && grain == 100 && hal == 0 && vib == 0 && sharp == 0 && bb < 0) return l
        return l.copy(
            bleach = if (bb < 0) l.bleach else bb / 100f,
            saturation = (1f + l.saturation) * (1f + sat / 100f) - 1f,
            contrast = l.contrast + con / 5f,
            warm = (l.warm + warm / 10f).coerceIn(-1f, 1f),
            ev = l.ev + exp / 3f,
            grain = (l.grain * grain / 100f).coerceIn(0f, 1f),
            halation = (l.halation * (1f + hal / 100f)).coerceIn(0f, 1f),
            vibrance = (l.vibrance + vib / 50f).coerceIn(-1f, 1f),
            sharpen = (l.sharpen * (1f + sharp / 100f)).coerceAtLeast(0f),
        )
    }
}
