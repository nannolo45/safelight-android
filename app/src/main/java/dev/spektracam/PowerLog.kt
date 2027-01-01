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
        val b = bm ?: return
        if (b.isCharging) return
        val ma = milliamps(b.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)) ?: return
        val a = sums.getOrPut(doing) { DoubleArray(2) }
        a[0] += ma; a[1] += 1.0
        if (++n % 15 == 0) save()
    }

    private fun save() {
        val p = c.getSharedPreferences("power", Context.MODE_PRIVATE)
        val e = p.edit()
        for ((k, a) in sums) {
            val was = parse(p.getString(key(k), null))
            e.putString(key(k), "${was[0] + a[0]};${was[1] + a[1]}")
        }
        e.apply(); sums.clear()
    }

    companion object {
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
