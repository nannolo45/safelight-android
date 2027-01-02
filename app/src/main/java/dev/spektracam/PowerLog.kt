package dev.spektracam

import android.content.Context
import android.os.BatteryManager
import kotlin.math.abs

/**
 * 1.5.198 (Tom: "the battery still drains like crazy"): what the phone draws while Safelight does what, read from the
 * battery once a second. Camera info shows the averages, so the next saving goes where the power goes.
 */
class PowerLog(private val c: Context) {
    private val bm = c.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    private val sums = HashMap<String, DoubleArray>()
    private var last: String? = null
    private var n = 0
    private val version = try { c.packageManager.getPackageInfo(c.packageName, 0).versionName } catch (e: Exception) { "?" }
    private fun key(doing: String) = "$version|$doing"

    /** [doing] now; null isn't counted. The first second of something new still shows the old draw, so it is left out. */
    fun sample(doing: String?) {
        val same = doing == last; last = doing
        if (doing == null || !same) return
        val ma = now() ?: return
        val a = sums.getOrPut(doing) { DoubleArray(2) }
        a[0] += ma; a[1] += 1.0
        if (++n % 15 == 0) save()
    }

    val charging get() = bm?.isCharging == true
    /** The draw right now in mA; null while charging or if the phone doesn't tell. */
    fun now(): Double? = bm?.takeIf { !it.isCharging }?.let { milliamps(it.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)) }
    /** The photo test and the video one (1.5.208, Tom) each keep their last result. */
    fun test(video: Boolean): String = c.getSharedPreferences("spektracam", Context.MODE_PRIVATE).getString(testKey(video), "") ?: ""
    fun saveTest(video: Boolean, text: String) = c.getSharedPreferences("spektracam", Context.MODE_PRIVATE).edit().putString(testKey(video), "$version, ${if (video) "video" else "photo"}: $text").apply()

    /** Also when the screen is left, so short uses count too. */
    fun save() {
        if (sums.isEmpty()) return
        val p = c.getSharedPreferences("power", Context.MODE_PRIVATE)
        val e = p.edit()
        for ((k, a) in sums) {
            val was = parse(p.getString(key(k), null))
            e.putString(key(k), "${was[0] + a[0]};${was[1] + a[1]}")
        }
        e.apply(); sums.clear()
    }

    companion object {
        fun testKey(video: Boolean) = if (video) "powerTestVideo" else "powerTest"
        /** What the phone is doing, as Camera info lists it (1.5.199, Tom: "the log is missing video"). */
        fun doing(video: Boolean, recording: Boolean, rawVideo: Boolean, developing: Boolean, fps: Int): String = when {
            video && recording -> if (rawVideo) "recording RAW video" else "recording video"
            video -> "live picture, video mode"
            else -> "live picture, $fps fps"
        } + if (developing) " + developing" else ""

        private fun parse(s: String?): DoubleArray = s?.split(";")?.mapNotNull { it.toDoubleOrNull() }?.takeIf { it.size == 2 }?.toDoubleArray() ?: DoubleArray(2)

        /** Android asks for microamps, minus while discharging; some phones give milliamps or the other sign. Null = not told. */
        fun milliamps(raw: Long): Double? = when {
            raw == Long.MIN_VALUE || raw == 0L || raw == Int.MIN_VALUE.toLong() -> null
            abs(raw) >= 20_000 -> abs(raw) / 1000.0
            else -> abs(raw).toDouble()
        }

        fun report(c: Context): String {
            val all = c.getSharedPreferences("power", Context.MODE_PRIVATE).all
            if (all.isEmpty()) return "— (use the camera for a minute first)"
            return all.entries.sortedBy { it.key }.joinToString("\n") { (k, v) ->
                val a = parse(v as? String)
                "${k.replace("|", " ")}: ${Math.round(a[0] / a[1].coerceAtLeast(1.0))} mA over ${Math.round(a[1])} s"
            }
        }
    }
}
