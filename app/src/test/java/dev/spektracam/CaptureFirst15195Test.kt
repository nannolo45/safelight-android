package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** 1.5.195 (Tom: "priority should be with capturing things, as development can be resumed later"). */
class CaptureFirst15195Test {
    @After fun reset() { DevelopJobs.stoppable = false; DevelopJobs.stop = false; DevelopJobs.pressed(0L); DevelopJobs.pressed(0L) }

    @Test fun aSeriesStopsTheRunningDevelopmentButASinglePhotoDoesNot() {
        DevelopJobs.stoppable = true; DevelopJobs.stop = false
        DevelopJobs.pressed(100_000L)
        assertFalse(DevelopJobs.stop)
        DevelopJobs.pressed(100_000L + DevelopJobs.SERIES_MS + 1)
        assertFalse("slow shooting lets it finish", DevelopJobs.stop)
        DevelopJobs.pressed(100_000L + DevelopJobs.SERIES_MS + 400)
        assertTrue(DevelopJobs.stop)
        assertTrue("it waits for a pause", DevelopJobs.waitMs(100_000L + DevelopJobs.SERIES_MS + 500) > 0)
    }

    @Test fun manyShotsFitOnceDevelopmentHasStopped() {
        val n = DevelopJobs.maxUnsaved(512L shl 20, 4096L * 3072 * 2, developing = false, crystal = true)
        assertTrue("$n", n >= 8)
    }

    /** Stopped at any point a development ends with [MakeRoom], and started again it gives the same photo. */
    @Test fun aStoppedDevelopmentCanStartAgain() = runBlocking {
        fun frame() = RawFrame(600, 400, ShortArray(600 * 400) { (200 + it * 7 % 300).toShort() }, intArrayOf(0, 1, 1, 2), FloatArray(4) { 64f }, 1023f,
            floatArrayOf(2f, 1f, 1f, 1.7f), floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), null).also { it.noiseS = 2e-4f; it.noiseO = 2e-6f }
        val lut = BaseLuts.generate("neutral", false); val look = Recipe(grain = 3).toLook(0f)
        for (crystal in listOf(false, true)) {
            val calls = AtomicInteger()
            val whole = RawDeveloper.develop(frame(), lut, look, 1, crystal = crystal, check = { calls.incrementAndGet() })
            assertTrue(calls.get() > 20)
            for (at in listOf(1, calls.get() / 2, calls.get() - 1)) {
                val k = AtomicInteger()
                var stopped = false
                try { RawDeveloper.develop(frame(), lut, look, 1, crystal = crystal, check = { if (k.incrementAndGet() >= at) throw MakeRoom() }) }
                catch (m: MakeRoom) { stopped = true }
                assertTrue("check $at", stopped)
            }
            assertTrue(whole.pixels.contentEquals(RawDeveloper.develop(frame(), lut, look, 1, crystal = crystal).pixels))
        }
    }

    @Test fun aStoppedStartIsNotCountedAsATry() {
        val d = java.nio.file.Files.createTempDirectory("shot").toFile()
        try {
            ShotStore.addTry(d); ShotStore.addTry(d); ShotStore.undoTry(d); assertEquals(1, ShotStore.tries(d))
            ShotStore.undoTry(d); ShotStore.undoTry(d); assertEquals(0, ShotStore.tries(d))
        } finally { d.deleteRecursively() }
    }
}
