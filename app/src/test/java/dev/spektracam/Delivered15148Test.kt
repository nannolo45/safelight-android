package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Test

/** 1.5.148: closing the camera waits for shots on their way, in order, and not for ever. */
class Delivered15148Test {
    private var now = 0L; private var busy = false
    private val timers = ArrayList<Pair<Long, Runnable>>()
    private val log = ArrayList<String>()
    private val d = CameraController.Delivered({ !busy }, { now }) { ms, r -> timers += (now + ms) to r }
    private fun run(until: Long) { while (true) { val t = timers.minByOrNull { it.first }?.takeIf { it.first <= until } ?: break; timers.remove(t); now = t.first; t.second.run() }; now = until }

    @Test fun nothingOnItsWay() { d.whenDone(8000) { log += "close" }; assertEquals(listOf("close"), log) }

    @Test fun waitsThenRunsInOrder() {
        busy = true
        d.whenDone(8000) { log += "close" }; d.whenDone(8000) { log += "open" }
        run(500); assertEquals(emptyList<String>(), log)
        busy = false
        d.whenDone(8000) { log += "close again" }   // never overtakes what already waits
        run(600); assertEquals(listOf("close", "open", "close again"), log); assertEquals(0, timers.size)
    }

    @Test fun givesUpInTheEnd() { busy = true; d.whenDone(8000) { log += "close" }; run(7900); assertEquals(0, log.size); run(8100); assertEquals(1, log.size) }
}
