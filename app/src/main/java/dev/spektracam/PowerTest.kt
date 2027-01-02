package dev.spektracam

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.yield

/** 1.5.199: what each part of the live picture costs: switched off one at a time while the battery's current is read. */
object PowerTest {
    const val SETTLE_MS = 5_000L
    const val READ_MS = 7_000L
    private const val EVERY_MS = 500L

    /** One state of the camera; [on] brings it about, [settle] is how long that takes to show in the current. */
    class Step(val name: String, val settle: Long = SETTLE_MS, val work: Work? = null, val on: () -> Unit)
    /**
     * 1.5.212 (Tom: "are development cycles taken into account?"): something with an end, such as developing a photo. What counts is
     * what it takes from the battery on top of what the phone draws anyway. [guess]: about how long it takes, for the
     * progress bar; [unit]: what it is counted in; [run] does it and returns how many of those it did.
     */
    class Work(val guess: Long, val unit: String, val run: suspend () -> Double)
    /** A step's reading ([second] in mA, null = not told), or what a [Work] took ([cost], complete as text). */
    data class Line(val first: String, val second: Double?, val cost: Boolean = false)
    /** What the phone draws before a [Work] is read for this long, and after it until the current has come down. */
    private const val BASE_MS = 4_000L
    /** A step that opens the camera anew, or the first one: the opening itself draws power. */
    const val OPEN_MS = 10_000L
    fun length(steps: List<Step>): Long = steps.sumOf { it.settle + if (it.work == null) READ_MS else 2 * BASE_MS + it.work.guess }

    /** Mean mA of each step, in order; null where the phone told nothing. [state]: what really ran at the end of a step, not what was asked for. */
    suspend fun run(steps: List<Step>, read: () -> Double?, frames: () -> Int, state: () -> String = { "" }, wait: suspend (Long) -> Unit, now: () -> Long = { System.nanoTime() / 1_000_000 }, each: (Line) -> Unit = {}): List<Line> = steps.map { s ->
        s.on()
        wait(s.settle)
        s.work?.let { w -> return@map cost(s.name, w, read, wait, now).also(each) }
        val got = ArrayList<Double>(); val f0 = frames()
        repeat((READ_MS / EVERY_MS).toInt()) { read()?.let { got += it }; wait(EVERY_MS) }
        // The frames really shown: a camera may not give what was asked for.
        ("${s.name} [${Math.round((frames() - f0) * 1000f / READ_MS)} shown a second${state().let { if (it.isEmpty()) "" else ", $it" }}]" to (if (got.isEmpty()) null else got.average())).let { Line(it.first, it.second) }.also(each)
    }

    private suspend fun cost(name: String, w: Work, read: () -> Double?, wait: suspend (Long) -> Unit, now: () -> Long): Line = coroutineScope {
        val before = ArrayList<Double>()
        repeat((BASE_MS / EVERY_MS).toInt()) { read()?.let { before += it }; wait(EVERY_MS) }
        val from = now(); var to = from
        val job = async { try { Result.success(w.run()) } catch (e: CancellationException) { if (e is TimeoutCancellationException) Result.failure(e) else throw e } catch (e: Throwable) { Result.failure(e) } finally { to = now() } }
        var mas = 0.0; var at = from
        suspend fun tick() { yield(); wait(EVERY_MS); val t = now(); read()?.let { mas += (it - before.average()) * (t - at) / 1000.0 }; at = t }
        while (!job.isCompleted) tick()
        val end = now(); while (now() - end < BASE_MS) tick()
        val n = job.await().getOrElse { return@coroutineScope Line("$name: failed (${it.message})", null, true) }
        val secs = (to - from) / 1000.0
        if (before.isEmpty() || n <= 0.0) return@coroutineScope Line("$name: not told", null, true)
        Line("$name: ${"%.2f".format(java.util.Locale.US, mas / 3600.0 / n)} mAh per ${w.unit} on top of ${Math.round(before.average())} mA, ${Math.round(secs / n)} s each", null, true)
    }

    fun text(r: List<Line>): String {
        val base = r.firstOrNull()?.second
        return r.withIndex().joinToString("\n") { (i, e) ->
            val (n, v) = e
            if (e.cost) n else
            "$n: " + (if (v == null) "not told" else "${Math.round(v)} mA" + if (base != null && i > 0) " (${if (v <= base) "" else "+"}${Math.round(v - base)})" else "")
        }
    }
}
