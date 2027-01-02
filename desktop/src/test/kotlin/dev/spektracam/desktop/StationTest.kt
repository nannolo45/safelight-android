package dev.spektracam.desktop

import dev.spektracam.*
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import javax.imageio.ImageIO
import kotlin.test.*

class StationTest {
    private val root: File = Files.createTempDirectory("nas").toFile()
    private val inbox = File(root, WorkFolder.INBOX); private val done = File(root, WorkFolder.DONE)
    private val v = "1.5.211"
    private val w = 256; private val h = 192
    private fun station(name: String, now: () -> Long = { 0L }) = Station(root, name, { StationTest::class.java.getResourceAsStream("/$it")!! }, now).also { assertTrue(it.ready()) }
    @AfterTest fun clean() { root.deleteRecursively() }

    private fun job(stamp: String, recipe: Recipe = Recipe(base = "portra400"), app: String = v, keep: Boolean = true, p3: Boolean = false, border: String = "off", crystal: Boolean = false): ComputerJob {
        val raw = RawFrame(w, h, ShortArray(0), intArrayOf(2, 1, 1, 0), FloatArray(4) { 64f }, 1023f, floatArrayOf(1.6f, 1f, 1f, 2f), floatArrayOf(1.5f, -0.4f, -0.1f, -0.2f, 1.4f, -0.2f, 0f, -0.5f, 1.5f),
            RawFrame.Shading(2, 2, FloatArray(16) { 1f + it * 0.01f })).also { it.noiseS = 1.3e-4f; it.noiseO = 2e-6f }
        return ComputerJob(app, stamp, 1_798_900_000_000L, recipe, "My look\nwith = and \\", recipe.toLook(1 / 3f).copy(contrast = 0.123f), 1, 90, false, 8_000_000L, 200, 1f, 0f, 1f, 0.07f, null,
            Gnd(1.5f, 10f, 0.5f, 0.4f, 30f), listOf(Diffuse("mist", 0.3f, 1)), 1.8f, 90, true, "Auto", crystal, border, 5, 1.5f, p3, 95, "scan", 42, keep, ComputerJob.Switches(grainAuto = false), "raw.bin", 0, raw)
    }

    private fun put(stamp: String, j: ComputerJob = job(stamp), rawBytes: Int = w * h * 2): File = File(inbox, stamp).also { d ->
        d.mkdirs()
        val b = ByteBuffer.allocate(w * h * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until w * h) b.putShort((90 + (i % w) * 3 + (if (i / w > h / 2) 100 else 0)).toShort())
        File(d, "raw.bin").writeBytes(b.array().copyOf(rawBytes)); File(d, ComputerJob.FILE).writeText(j.encode())
    }

    @Test fun settingsSurviveTheTrip() {
        val a = job("s"); val b = ComputerJob.decode(a.encode(), root)
        assertEquals(a.encode(), b.encode()); assertEquals(a.look, b.look); assertEquals(a.title, b.title); assertEquals(a.recipe, b.recipe)
        assertEquals(a.gnd, b.gnd); assertEquals(a.diffuse, b.diffuse); assertContentEquals(a.raw.shading!!.gains, b.raw.shading!!.gains); assertFalse(b.switches.grainAuto)
        val t = a.encode()
        assertFails("cut off") { ComputerJob.decode(t.substring(0, t.length - 10), root) }
        assertFails("a RAW outside the folder") { ComputerJob.decode(t.replace("raw.file=raw.bin", "raw.file=../x"), root) }
        ComputerJob.decode(t.replace("end=1", "fromTheFuture=3\nend=1"), root)
        assertFalse(ComputerJob.tooNew(job("s", app = "9.9.9").encode()), "a newer phone app alone is fine")
        assertTrue(ComputerJob.tooNew(t.replace("safelight=1", "safelight=2")))
    }

    @Test fun developsAndHandsBack() = runBlocking {
        val s = station("pc"); put("20270101_120000"); put("20270101_120001", job("20270101_120001", p3 = true, keep = false, border = "edge", crystal = true))
        assertEquals(listOf(Station.State.NEXT, Station.State.WAITING), s.waiting().map { it.state })
        val told = ArrayList<Float>(); s.onProgress = { synchronized(told) { told += it.done } }
        while (s.developNext()) Unit
        assertTrue(told.max() >= 0.9f)
        val d = File(done, "20270101_120000")
        assertNull(WorkFolder.errorIn(File(d, WorkFolder.RESULT).readText()), File(d, WorkFolder.RESULT).readText())
        val img = ImageIO.read(File(d, WorkFolder.PHOTO)); assertEquals(170 to 256, img.width to img.height, "upright, cut to 3:2")
        assertEquals(listOf("SPK_20270101_120000_portra400.jpg"), File(root, WorkFolder.PHOTOS).list()!!.toList(), "kept only where the phone asked for it")
        val p3 = File(done, "20270101_120001/photo.jpg"); assertTrue(ImageIO.read(p3).width > 170)
        assertEquals(1, Exif.orientation(p3))
        assertTrue(inbox.list()!!.isEmpty()); assertEquals(0, s.waiting().size)
    }

    @Test fun half_newer_and_damaged() = runBlocking {
        val s = station("pc")
        put("a" + WorkFolder.TMP); put("b").let { d -> File(d, ComputerJob.FILE).apply { writeText(readText().replace("end=1", "look.fromTheFuture=3\nend=1")) } }; put("c", rawBytes = 1000)
        assertEquals(mapOf("a" to Station.State.COPYING, "b" to Station.State.UPDATE, "c" to Station.State.NEXT), s.waiting().associate { it.stamp to it.state })
        while (s.developNext()) Unit
        assertEquals(listOf("c"), done.list()!!.toList())
        assertNotNull(WorkFolder.errorIn(File(done, "c/result.txt").readText())); assertFalse(File(done, "c/photo.jpg").exists())
        assertEquals(2, inbox.list()!!.size, "the others stay")
    }

    @Test fun twoComputersNeverTakeTheSamePhoto() {
        val n = 12; repeat(n) { put("p%02d".format(it), job("p", Recipe(base = "none"))) }
        val got = java.util.concurrent.ConcurrentLinkedQueue<String>(); val pool = Executors.newFixedThreadPool(2)
        val stations = listOf("one", "two").map { c -> station(c).also { s -> s.onFinished = { got += it.stamp } } }
        pool.invokeAll(stations.map { s -> Callable { runBlocking { while (s.developNext()) Unit } } }).forEach { it.get() }; pool.shutdown()
        assertEquals(n, got.size); assertEquals(n, got.toSet().size); assertEquals(n, done.list()!!.size)
    }

    @Test fun aSwitchedOffComputerGivesItsPhotosBack() = runBlocking {
        var t = 0L; val off = station("off"); off.alive(); val s = station("pc") { t }
        put("x").renameTo(File(root, "work/off/x"))
        s.rescue(); t += Station.GONE_MS - 1; s.rescue(); assertFalse(File(inbox, "x").exists(), "not yet")
        off.alive(); s.rescue(); t += Station.GONE_MS - 1; s.rescue(); assertFalse(File(inbox, "x").exists(), "it showed up again")
        t += 2; s.rescue(); assertTrue(File(inbox, "x").exists())
        assertTrue(s.developNext()); assertTrue(File(done, "x/photo.jpg").exists())
    }

    @Test fun pausedPhotosContinueLater() = runBlocking {
        val s = station("pc"); put("x"); s.stop = true
        assertFailsWith<Station.Stopped> { s.developNext() }
        assertEquals(1, s.waiting().size); s.stop = false
        assertTrue(s.developNext()); assertTrue(File(done, "x/photo.jpg").exists())
    }
}
