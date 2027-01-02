package dev.spektracam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.5.209 (Tom's test: 15 of 24 frames a second in 4K): the film is drawn smaller until every frame fits. */
class VideoLoad15209Test {
    /** A phone that needs [fixed] + [film] x scale² ms a frame; the camera's frames that come meanwhile are lost. */
    private fun run(l: VideoLoad, seconds: Int, fps: Int, film: Double, fixed: Double, exposureMs: Double = 10.0): Int {
        val every = 1e9 / fps; var frame = 0L; var free = 0.0; var lastLost = 0
        while (frame < seconds * fps) {
            val ts = (1e9 + frame * every).toLong()
            l.frame(ts, (exposureMs * 1e6).toLong())
            if (frame > (seconds - 1) * fps && lastLost == 0) lastLost = -l.lost
            free = ts + (fixed + film * l.scale * l.scale) * 1e6
            var next = frame + 1
            while (1e9 + next * every < free - 1) next++
            frame = next
        }
        return l.lost + lastLost
    }
    @Test fun aHeavyFilmIsDrawnSmallerUntilNoFrameIsLost() {
        val l = VideoLoad(24)
        assertEquals("none in the last second", 0, run(l, 15, 24, film = 55.0, fixed = 8.0))
        assertTrue("${l.scale}", l.scale in 0.6f..0.75f)
        assertTrue("lost ${l.lost}", l.lost < 40)
        // The next clip starts there and loses nothing.
        val m = VideoLoad(24, l.keep(), l.top); run(m, 5, 24, 55.0, 8.0); assertEquals(0, m.lost); assertEquals(l.scale, m.scale)
    }
    @Test fun aPhoneThatKeepsUpDrawsFullSize() {
        val l = VideoLoad(30); run(l, 5, 30, 20.0, 8.0)
        assertEquals(1f, l.scale); assertEquals(0, l.lost)
    }
    @Test fun smallerDoesNotStayWhenItDoesNotHelp() {
        val l = VideoLoad(24); run(l, 10, 24, film = 0.0, fixed = 60.0)
        assertEquals(1f, l.scale)
    }
    @Test fun longExposuresInTheDarkAreNoLoss() {
        val l = VideoLoad(30)
        for (i in 1..100L) assertFalse(l.frame(i * 66_666_667L, 66_000_000L))
        assertEquals(1f, l.scale); assertEquals(0, l.lost)
    }
    @Test fun rawVideoGoesUpToTheBinnedSensor() {
        assertFalse(VideoPlan.rawFits(VideoMode(3840, 2160, 24), 4096, 3072))
        assertTrue(VideoPlan.rawFits(VideoMode(1920, 1080, 24), 4096, 3072))
        assertFalse(VideoPlan.rawFits(VideoMode(1920, 1080, 60), 4096, 3072))
    }
    /** 1.5.210: a slow start must not leave the rest of the clip, and every later one, drawn small. */
    @Test fun aSlowStartIsMadeUpFor() {
        val l = VideoLoad(24); var ts = 1_000_000_000L
        repeat(30) { ts += 125_000_000L; l.frame(ts, 10_000_000L) }
        assertTrue("${l.scale}", l.scale < 1f)
        repeat(24 * 40) { ts += 41_666_667L; l.frame(ts, 10_000_000L) }
        assertEquals(1f, l.scale)
    }
    @Test fun aSizeThatFailedIsNotTriedAgain() {
        val l = VideoLoad(24); run(l, 30, 24, film = 55.0, fixed = 8.0)
        val before = l.lost; val s = l.scale
        val m = VideoLoad(24, l.keep(), l.top); run(m, 20, 24, 55.0, 8.0)
        assertEquals(0, m.lost); assertEquals(s, m.scale); assertTrue("lost $before", before < 50)
    }
}
