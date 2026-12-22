package dev.spektracam

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlin.random.Random

/** 1.5.146: a photo saved at the shutter comes back exactly as it was taken, and a half-saved one never shows up. */
class ShotStore15146Test {
    @get:Rule val tmp = TemporaryFolder()

    private val w = 64; private val h = 48
    private val samples = ShortArray(w * h) { Random(it).nextInt(64, 65535).toShort() }
    private val jpeg = ByteArray(500) { it.toByte() }

    private fun job(stamp: String = "20261221_235501", raw: Boolean = true, jpg: ByteArray = jpeg): ShotStore.Job {
        val f = if (!raw) null else RawFrame(w, h, samples.copyOf(), intArrayOf(0, 1, 1, 2), FloatArray(4) { 64f + it }, 1023f,
            floatArrayOf(2f, 1f, 1f, 1.7f), FloatArray(9) { it / 9f }, RawFrame.Shading(2, 3, FloatArray(24) { 1f + it / 50f })).also {
            it.noiseS = 1e-4f; it.noiseO = 2e-6f; it.wbRebalanced = true; it.diag = "x".repeat(70_000) }
        val s = CameraController.Shot(jpg, f, null, 90, true, 8_000_000L, 640, 1.5f, 0.33f, null, 1234567890123L)
        s.stamp = stamp; s.warm = 0.2f; s.meterBias = 1.1f; s.flashLit = true; s.ownStillNr = true
        s.gnd = Gnd(2f, 30f, 0.4f, 0.5f, 20f); s.diffuse = listOf(Diffuse("mist", 0.3f, 1))
        val r = Recipe.decode(Recipe().copy(contrast = 3).encode())!!
        return ShotStore.Job(s, r, "Città", r.toLook(1 / 3f).copy(grain = 0.77f, mix = List(12) { it / 12f }), 1, true, true, false, true, 92, "caln7_back", 1.5f,
            ShotStore.Conditions(1.8f, 270, false, "5200 K", "3:2", true, "off"))
    }

    private fun dng(head: Int, tail: Int = 0) = { o: OutputStream ->
        o.write(ByteArray(head) { 7 })
        val b = java.nio.ByteBuffer.allocate(samples.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN); b.asShortBuffer().put(samples)
        o.write(b.array()); o.write(ByteArray(tail))
    }

    private fun check(dir: File) {
        val a = job(); val b = ShotStore.read(dir)
        val s = a.shot; val t = b.shot
        assertArrayEquals(s.jpeg, t.jpeg)
        assertEquals(listOf(s.stamp, s.takenAt, s.rotation, s.mirror, s.exposureNs, s.iso, s.exposureRatio, s.compEv, s.warm, s.meterBias, s.flashLit, s.ownStillNr, s.gnd, s.diffuse),
            listOf(t.stamp, t.takenAt, t.rotation, t.mirror, t.exposureNs, t.iso, t.exposureRatio, t.compEv, t.warm, t.meterBias, t.flashLit, t.ownStillNr, t.gnd, t.diffuse))
        assertEquals(a.recipe, b.recipe); assertEquals(a.look, b.look); assertEquals(a.title, b.title)
        assertEquals(listOf(a.saveOrig, a.keepDng, a.saveSample, a.p3, a.quality, a.calKey, a.frameRatio), listOf(b.saveOrig, b.keepDng, b.saveSample, b.p3, b.quality, b.calKey, b.frameRatio))
        assertEquals("5200 K", b.cond.wbName); assertEquals(270, b.cond.sensorOrientation); assertFalse(b.cond.autoWb); assertTrue(b.cond.crystal)
        val r = s.raw!!; val q = t.raw!!
        assertEquals("samples stay on disk until taken", 0, q.data.size)
        assertArrayEquals(samples, q.take().data)
        assertArrayEquals(r.gains, q.gains, 0f); assertArrayEquals(r.black, q.black, 0f); assertArrayEquals(r.ccm, q.ccm, 0f)
        assertArrayEquals(r.shading!!.gains, q.shading!!.gains, 0f)
        assertEquals(r.noiseO, q.noiseO, 0f); assertEquals(r.diag, q.diag); assertTrue(q.wbRebalanced)
    }

    @Test fun comesBackFromTheDng() {
        val d = ShotStore.write(tmp.root, job(), dng(1234))
        check(d); check(d)   // taking the samples leaves the file for a second try
        assertFalse(File(d, "raw.bin").exists())
    }

    @Test fun bareSamplesWhenTheDngIsNotLaidOutAsExpected() {
        val d = ShotStore.write(tmp.root, job(), dng(100, tail = 10))
        assertTrue(File(d, "raw.bin").exists()); check(d)
    }

    @Test fun bareSamplesWhenTheDngFailsOrIsMissing() {
        check(ShotStore.write(tmp.root, job(), { throw IOException("no") }))
        val d = ShotStore.write(tmp.root, job(), null)
        assertEquals(d.name, ShotStore.read(d).shot.stamp); assertEquals("20261221_235501_c2", d.name)
    }

    @Test fun rawAloneAndJpegAlone() {
        val a = ShotStore.read(ShotStore.write(tmp.root, job("a", jpg = ByteArray(0)), dng(8)))
        assertEquals(0, a.shot.jpeg.size); assertNotNull(a.shot.raw)
        val b = ShotStore.read(ShotStore.write(tmp.root, job("b", raw = false), null))
        assertNull(b.shot.raw); assertArrayEquals(jpeg, b.shot.jpeg)
    }

    @Test fun halfSavedPhotosAreNotListed() {
        ShotStore.write(tmp.root, job("2"), null); ShotStore.write(tmp.root, job("1"), null)
        File(tmp.root, "3.tmp").mkdir()
        assertEquals(listOf("1", "2"), ShotStore.list(tmp.root).map { it.name })
        assertEquals(listOf("3.tmp"), ShotStore.unfinished(tmp.root).map { it.name })
        val bad = job("4").also { it.shot.stamp = null }
        try { ShotStore.write(tmp.root, bad, null); fail() } catch (e: IllegalStateException) {}
        assertEquals(2, ShotStore.list(tmp.root).size)
    }

    @Test fun triesAndSideFiles() {
        val d = ShotStore.write(tmp.root, job(), null)
        assertEquals(0, ShotStore.tries(d)); ShotStore.addTry(d); ShotStore.addTry(d); assertEquals(2, ShotStore.tries(d))
        assertFalse(ShotStore.sideDone(d)); ShotStore.markSideDone(d); assertTrue(ShotStore.sideDone(d))
    }

    @Test fun galleryEntryIsKeptAndTriedOnce() {
        val d = ShotStore.write(tmp.root, job(), null)
        assertNull(ShotStore.entry(d)); assertTrue(ShotStore.startEntry(d)); assertFalse(ShotStore.startEntry(d))
        ShotStore.setEntry(d, "content://x/1"); assertEquals("content://x/1", ShotStore.entry(d)!!.uri)
        ShotStore.clearEntry(d); assertNull(ShotStore.entry(d))
        assertFalse(ShotStore.developed(d)); ShotStore.markDeveloped(d); assertTrue(ShotStore.developed(d))
    }

    /** The quick picture (half size) has the finished photo's brightness and colour. */
    @Test fun quickPictureLooksLikeTheFinishedPhoto() = kotlinx.coroutines.runBlocking {
        val W = 2048; val H = 1536
        val lut = javaClass.classLoader!!.getResourceAsStream("portra400.cube").use { Lut.parseCube(it) }
        val rnd = Random(4)
        val f = RawFrame(W, H, ShortArray(W * H) { i -> val x = i % W; val y = i / W
            (64 + 60 + 500 * x / W * (if ((x and 1) != (y and 1)) 1.0 else 0.6) + rnd.nextInt(12)).toInt().toShort() }, intArrayOf(0, 1, 1, 2),
            FloatArray(4) { 64f }, 1023f, floatArrayOf(1.7f, 1f, 1f, 1.6f), floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), null).also { it.noiseS = 1e-4f; it.noiseO = 1e-6f }
        suspend fun dev(r: RawFrame) = RawDeveloper.develop(r, lut, Look(), 1, null, 0, 0, autoExposure = true, iso = 200f)
        dev(DngReader.binned(f, 2))
        val t0 = System.nanoTime(); val q = dev(DngReader.binned(f, 2)); val t1 = System.nanoTime(); val a = dev(f); val t2 = System.nanoTime()
        println("quick ${(t1 - t0) / 1_000_000} ms, full ${(t2 - t1) / 1_000_000} ms")
        fun mean(r: RawDeveloper.Result, x0: Float, sh: Int): Double { var s = 0.0; var n = 0
            for (y in 0 until r.height step 3) for (x in (r.width * x0).toInt() until (r.width * (x0 + 0.2f)).toInt()) { s += (r.pixels[y * r.width + x] shr sh) and 255; n++ }
            return s / n }
        for (x in listOf(0.05f, 0.4f, 0.75f)) for (sh in listOf(16, 8, 0)) assertEquals("at $x, $sh", mean(a, x, sh), mean(q, x, sh), 3.0)
    }

    @Test fun unreadableLookIsMadeFromTheRecipe() {
        val d = ShotStore.write(tmp.root, job(), null)
        val f = File(d, "meta.bin"); val b = f.readBytes()
        val at = String(b, Charsets.ISO_8859_1).indexOf("dev.spektracam.Look")
        b[at] = 'x'.code.toByte(); f.writeBytes(b)
        assertEquals(ShotStore.read(d).recipe.toLook(1 / 3f), ShotStore.read(d).look)
    }

    @Test fun developmentWaitsOnlyDuringASeries() {
        DevelopJobs.pressed(100_000); assertEquals(0L, DevelopJobs.waitMs(100_010))   // one photo: at once
        DevelopJobs.pressed(101_000)
        assertEquals(DevelopJobs.CALM_MS, DevelopJobs.waitMs(101_000)); assertEquals(0L, DevelopJobs.waitMs(103_000))
        DevelopJobs.pressed(110_000); assertEquals(0L, DevelopJobs.waitMs(110_000))
    }

    @Test fun developsTheSameFromStorage() = kotlinx.coroutines.runBlocking {
        suspend fun dev(r: RawFrame) = RawDeveloper.develop(r, javaClass.classLoader!!.getResourceAsStream("portra400.cube").use { Lut.parseCube(it) }, Look(grain = 0f), 1, null, 0, 0)
        val a = dev(job().shot.raw!!); val b = dev(ShotStore.read(ShotStore.write(tmp.root, job(), dng(64))).shot.raw!!.take())
        assertArrayEquals(a.pixels, b.pixels)
    }
}
