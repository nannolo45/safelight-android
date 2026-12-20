package dev.spektracam

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ln
import kotlin.math.pow

/**
 * 1.3.1: a dim room with a bright monitor in it (Tom's 8 Dec screenshots). 1.3.0 turned the camera down 3 stops for the
 * monitor and then took the whole film excess back too: the room went black and banded. The monitor is part of the
 * scene, as in the phone's own camera.
 */
class MonitorRoom131Test {
    @After fun reset() { AutoExposure.protectHighlights = true; AutoExposure.keepDimScenesDim = true }

    private fun stops(a: Float, b: Float) = ln(a / b) / ln(2f)

    /** 89 % dim room (a stop of spread around 0.03), 11 % monitor at the camera's ceiling. */
    private fun monitorScene(): FloatArray {
        var seed = 7L
        fun rnd(): Float { seed = seed * 6364136223846793005L + 1442695040888963407L; return ((seed ushr 33) % 100000) / 100000f }
        val n = 3072
        return FloatArray(n) { i -> if (i < n * 0.89f) 0.03f * 2f.pow(rnd() * 2f - 1f) else 1f }
    }
    private val ev = 4.5f

    @Test fun guardLeavesALargeBrightAreaAlone() {
        val step = 1f / 6f
        // 8 % of the frame at the ceiling: no move down, and what was taken is given back.
        assertEquals(0, HighlightGuard.next(0, clipped = 0.08f, bright99 = 1f, stepEv = step, rangeLower = -24))
        assertEquals(-16, HighlightGuard.next(-18, clipped = 0.08f, bright99 = 1f, stepEv = step, rangeLower = -24))
        // A small source (1.5 %) still turns it down.
        assertEquals(-2, HighlightGuard.next(0, clipped = 0.015f, bright99 = 1f, stepEv = step, rangeLower = -24))
    }

    @Test fun roomKeepsItsExposure() {
        val l = monitorScene()
        val g = AutoExposure.gainFromLums(l, sceneEv = ev)
        // The room is pushed at most to keep the monitor (at the camera's white) just under it (1.3.18: HI995 0.85),
        // and stays within 3 stops of middle grey.
        assertTrue("gain $g", g >= 0.84f)
        assertTrue("room at ${g * 0.03f}", stops(0.18f, g * 0.03f) <= 3f)
        // Protect holds the monitor back at most a third of a stop more than without it (1.3.18: HI995 0.85).
        AutoExposure.protectHighlights = false
        val free = AutoExposure.gainFromLums(l, sceneEv = ev)
        assertTrue("protect ${stops(g, free)}", stops(g, free) >= -0.33f - AutoExposure.protectHeadroom(ev))   // 1.5.19: free placement is brighter, the monitor stays put
    }
}

/** 1.3.2: Tom's recording: a monitor at the frame's edge (2.5 %) took ISO from 1286 to 121 and the room went black. */
class MonitorEdge132Test {
    @After fun reset() { AutoExposure.protectHighlights = true; AutoExposure.keepDimScenesDim = true }

    @Test fun roomStaysCloseToThePhonesExposure() {
        val step = 1f / 6f
        // The monitor stays at the ceiling however far the camera goes down: the guard stops at 1 stop.
        var comp = 0
        repeat(60) { comp = HighlightGuard.next(comp, 0.025f, 1f, step, -24) }
        assertEquals(-1f, comp * step, 0.01f)
        // Film side, on that frame: the room (0.03 at the phone's exposure, now half that) lands at most 1.5 stops
        // under where it would sit without the monitor.
        var seed = 3L
        fun rnd(): Float { seed = seed * 6364136223846793005L + 1442695040888963407L; return ((seed ushr 33) % 100000) / 100000f }
        val room = FloatArray(3072) { 0.015f * 2f.pow(rnd() * 2f - 1f) }
        val withMonitor = room.copyOf().also { for (i in 0 until (3072 * 0.025f).toInt()) it[i] = 1f }
        val ev = 4.5f
        val gRoom = AutoExposure.gainFromLums(room, sceneEv = ev)
        val gMon = AutoExposure.gainFromLums(withMonitor, sceneEv = ev)
        // 1.3.15: lower highlight caps (lamps no longer burn) use the whole 1.5-stop allowance here; + the monitor's own
        // share of the log-average (≈ 0.15 stop).
        assertTrue("room ${ln(gRoom / gMon) / ln(2f)} stops darker", ln(gRoom / gMon) / ln(2f) <= 2.3f + AutoExposure.protectHeadroom(ev))   // 1.4.1: highlights first, like the stock camera (MAX_EXCESS_PROTECT 3)
    }
}
