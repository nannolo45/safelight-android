package dev.spektracam

/** 1.5.199: what each part of the live picture costs: switched off one at a time while the battery's current is read. */
object PowerTest {
    const val SETTLE_MS = 5_000L
    const val READ_MS = 7_000L
    private const val EVERY_MS = 500L

    /** One state of the camera; [on] brings it about, [settle] is how long that takes to show in the current. */
    class Step(val name: String, val settle: Long = SETTLE_MS, val on: () -> Unit)
    /** A step that opens the camera anew, or the first one: the opening itself draws power. */
    const val OPEN_MS = 10_000L
    fun length(steps: List<Step>): Long = steps.sumOf { it.settle + READ_MS }

    /** Mean mA of each step, in order; null where the phone told nothing. [state]: what really ran at the end of a step, not what was asked for. */
    suspend fun run(steps: List<Step>, read: () -> Double?, frames: () -> Int, state: () -> String = { "" }, wait: suspend (Long) -> Unit, each: (Pair<String, Double?>) -> Unit = {}): List<Pair<String, Double?>> = steps.map { s ->
        s.on()
        wait(s.settle)
        val got = ArrayList<Double>(); val f0 = frames()
        repeat((READ_MS / EVERY_MS).toInt()) { read()?.let { got += it }; wait(EVERY_MS) }
        // The frames really shown: a camera may not give what was asked for.
        ("${s.name} [${Math.round((frames() - f0) * 1000f / READ_MS)} shown a second${state().let { if (it.isEmpty()) "" else ", $it" }}]" to (if (got.isEmpty()) null else got.average())).also(each)
    }

    fun text(r: List<Pair<String, Double?>>): String {
        val base = r.firstOrNull()?.second
        return r.withIndex().joinToString("\n") { (i, e) ->
            val (n, v) = e
            "$n: " + (if (v == null) "not told" else "${Math.round(v)} mA" + if (base != null && i > 0) " (${if (v <= base) "" else "+"}${Math.round(v - base)})" else "")
        }
    }
}
