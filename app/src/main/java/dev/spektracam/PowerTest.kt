package dev.spektracam

import kotlinx.coroutines.delay

/** 1.5.199: what each part of the live picture costs: switched off one at a time while the battery's current is read. */
object PowerTest {
    const val SETTLE_MS = 5_000L
    const val READ_MS = 7_000L
    private const val EVERY_MS = 500L

    /** One state of the camera; [on] brings it about. */
    class Step(val name: String, val on: () -> Unit)

    /** Mean mA of each step, in order; null where the phone told nothing. */
    suspend fun run(steps: List<Step>, read: () -> Double?, wait: suspend (Long) -> Unit = { delay(it) }, each: (Pair<String, Double?>) -> Unit = {}): List<Pair<String, Double?>> = steps.map { s ->
        s.on()
        wait(SETTLE_MS)
        val got = ArrayList<Double>()
        repeat((READ_MS / EVERY_MS).toInt()) { read()?.let { got += it }; wait(EVERY_MS) }
        (s.name to (if (got.isEmpty()) null else got.average())).also(each)
    }

    fun text(r: List<Pair<String, Double?>>): String {
        val base = r.firstOrNull()?.second
        return r.joinToString("\n") { (n, v) ->
            "$n: " + (if (v == null) "not told" else "${Math.round(v)} mA" + if (base != null && n != r[0].first) " (${if (v <= base) "" else "+"}${Math.round(v - base)})" else "")
        }
    }
}
