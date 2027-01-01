package dev.spektracam

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.5.194 (Tom: closed after five photos in a row, while they were queued for development). */
class BurstMemory15194Test {
    private val mb = 1024L * 1024
    private val raw = 4096L * 3072 * 2

    @Test fun shotsInMemoryFitBesideADevelopment() {
        assertTrue(DevelopJobs.maxUnsaved(512 * mb, raw, developing = false, crystal = false) >= 8)
        for (heap in listOf(384, 512, 768)) for (crystal in listOf(false, true)) {
            val n = DevelopJobs.maxUnsaved(heap * mb, raw, true, crystal)
            assertTrue("one photo can always be taken", n in 1..DevelopJobs.MAX_UNSAVED)
            assertTrue(n <= DevelopJobs.maxUnsaved(heap * mb, raw, false, crystal))
        }
        assertTrue(DevelopJobs.maxUnsaved(512 * mb, raw, true, true) < DevelopJobs.maxUnsaved(512 * mb, raw, true, false))
    }

    @Test fun aSavedPhotosSamplesAreFreedOnceRead() = runBlocking {
        fun frame() = RawFrame(64, 48, ShortArray(64 * 48) { (200 + it % 300).toShort() }, intArrayOf(0, 1, 1, 2), FloatArray(4) { 64f }, 1023f,
            floatArrayOf(2f, 1f, 1f, 1.7f), floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), null)
        val lut = BaseLuts.generate("neutral", false); val look = Recipe().toLook(0f)
        val keep = frame(); val drop = frame()
        val a = RawDeveloper.develop(keep, lut, look, 1); val b = RawDeveloper.develop(drop, lut, look, 1, dropSamples = true)
        assertArrayEquals(a.pixels, b.pixels)
        assertEquals(64 * 48, keep.data.size); assertEquals(0, drop.data.size)
    }
}
