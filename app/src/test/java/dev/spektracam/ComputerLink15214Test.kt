package dev.spektracam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.exifinterface.media.ExifInterface
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** 1.5.214: photos on their way to a computer and back. With SMB_TEST=host:port (share NAS, an empty folder) also over a real network share. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComputerLink15214Test {
    private lateinit var a: MainActivity
    private lateinit var gallery: ResumeShots15146Test.Gallery
    private val nas = java.nio.file.Files.createTempDirectory("nas").toFile()

    /** The shared folder as a folder of this computer. [broken] = the network goes away after so many calls. */
    class DirNas(val root: File, var broken: Int = Int.MAX_VALUE) : Nas {
        private fun f(p: String): File { if (--broken < 0) throw java.io.IOException("network gone"); return File(root, p) }
        override fun folders(path: String) = f(path).listFiles { x -> x.isDirectory }?.map { it.name } ?: emptyList()
        override fun isFolder(path: String) = f(path).isDirectory
        override fun makeFolders(path: String) { f(path).mkdirs() }
        override fun write(path: String, from: InputStream) { f(path).outputStream().use { from.copyTo(it) } }
        override fun read(path: String, to: OutputStream) { f(path).inputStream().use { it.copyTo(to) } }
        override fun move(from: String, to: String) = !File(root, to).exists() && f(from).renameTo(File(root, to))
        override fun delete(path: String) { f(path).deleteRecursively() }
    }

    @Before fun open() {
        gallery = Robolectric.buildContentProvider(ResumeShots15146Test.Gallery::class.java).create("media").get()
        android.opengl.EGL14.EGL_NO_SURFACE = android.opengl.EGLSurface::class.java.getDeclaredConstructor(Long::class.javaPrimitiveType).apply { isAccessible = true }.newInstance(0L)
        val c = Robolectric.buildActivity(MainActivity::class.java)
        try { c.create() } catch (e: NoClassDefFoundError) {}
        a = c.get()
        ComputerLink.setOn(a, true); ComputerLink.setAddress(a, "nas"); ComputerLink.setFolder(a, "NAS")
    }
    @After fun clean() { nas.deleteRecursively(); ComputerLink.root(a).deleteRecursively(); ShotStore.root(a).deleteRecursively(); DevelopJobs.hold = false; DevelopJobs.takeOrders = null; Tr.useForTest(null) }

    private fun call(name: String) = MainActivity::class.java.declaredMethods.first { it.name == name }.apply { isAccessible = true }.invoke(a)
    private fun pending() = MainActivity::class.java.getDeclaredField("pending").apply { isAccessible = true }.getInt(a)
    private fun developWaiting() {
        call("resumeShots"); val end = System.currentTimeMillis() + 40_000
        do { shadowOf(Looper.getMainLooper()).idle(); if (pending() == 0) return; Thread.sleep(20) } while (System.currentTimeMillis() < end)
        error("still ${pending()} waiting")
    }

    private fun save(n: Int): File {
        val raw = RawFrame(64, 48, ShortArray(64 * 48) { (200 + it % 300).toShort() }, intArrayOf(0, 1, 1, 2), FloatArray(4) { 64f }, 1023f, floatArrayOf(2f, 1f, 1f, 1.7f), floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), null)
        val shot = CameraController.Shot(ByteArray(0), raw, null, 90, false, 8_000_000L, 200).also { it.stamp = "20270102_12000$n" }
        val r = Recipe(base = "portra400")
        return ShotStore.write(ShotStore.root(a), ShotStore.Job(shot, r, "Look", r.toLook(0f), 0, false, true, false, false, 95, "caln7_back", 4 / 3f,
            ShotStore.Conditions(1.8f, 90, true, "Auto", "4:3", false, "off")), null)
    }

    /** What Safelight for computers does with everything in the inbox. */
    private fun computer(error: String? = null) {
        for (d in File(nas, "inbox").listFiles()!!.filter { !it.name.endsWith(".tmp") }) {
            val out = File(nas, "done/${d.name}").also { it.mkdirs() }
            val j = ComputerJob.decode(File(d, "job.txt").readText(), d)
            if (error == null) {
                val p = kotlinx.coroutines.runBlocking { ComputerDevelop.develop(j, LutFiles.load(j.recipe.base, j.p3, j.recipe.paper, j.finish) { a.assets.open(it) }, null, 0, 0) }
                File(out, "photo.jpg").outputStream().use { Bitmap.createBitmap(p.pixels, p.w, p.h, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 95, it) }
            }
            File(out, "result.txt").writeText(WorkFolder.result(error, "pc")); d.deleteRecursively()
        }
    }
    private fun width(f: File) = BitmapFactory.Options().also { it.inJustDecodeBounds = true; BitmapFactory.decodeFile(f.path, it) }.outWidth

    @Test fun thereAndBack() {
        save(1); save(2); developWaiting()
        assertEquals("handed over", 2, ComputerLink.waiting(a).size); assertEquals(0, ShotStore.list(ShotStore.root(a)).size)
        assertEquals("the quick pictures are in the gallery", 2, gallery.photos().size)
        val n = DirNas(nas)
        ComputerLink.round(a, n, send = false); assertFalse("not charging", File(nas, "inbox").exists())
        ComputerLink.round(a, n)
        val sent = File(nas, "inbox/20270102_120001")
        assertTrue(File(sent, "raw.bin").length() == 64 * 48 * 2L); assertTrue(width(File(sent, "quick.jpg")) > 0)
        val ids = gallery.rows.keys.toSet()
        computer(); ComputerLink.round(a, n)
        assertEquals("nothing left behind", 0, ComputerLink.waiting(a).size); assertEquals(0, File(nas, "done").list()!!.size); assertEquals(0, ShotStore.list(ShotStore.root(a)).size)
        assertEquals("same gallery entries", ids, gallery.rows.keys.toSet())
        for (p in gallery.photos()) {
            assertEquals("full size, upright", 48, width(p.file))
            val e = ExifInterface(p.file); assertEquals("200", e.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)); assertTrue(e.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION)!!.contains("Portra"))
        }
    }

    @Test fun networkGoneAtEveryStep() {
        save(3); developWaiting()
        // Every visit gets a little further before the network goes away; nothing is lost or doubled.
        for (k in 1..40) { try { ComputerLink.round(a, DirNas(nas, k)) } catch (e: Exception) {}; if (File(nas, "inbox").list()?.any { !it.endsWith(".tmp") } == true) break }
        computer()
        for (k in 1..40) { try { ComputerLink.round(a, DirNas(nas, k)) } catch (e: Exception) {}; if (ComputerLink.waiting(a).isEmpty()) break }
        ComputerLink.round(a, DirNas(nas))
        assertEquals(0, ComputerLink.waiting(a).size); assertEquals(1, gallery.photos().size); assertEquals(48, width(gallery.photos()[0].file))
        assertEquals(0, File(nas, "inbox").list()!!.size)
    }

    @Test fun failedOrTakenBackPhotosAreDevelopedHere() {
        save(4); developWaiting(); val n = DirNas(nas); ComputerLink.round(a, n); computer("too little memory"); ComputerLink.round(a, n)
        assertEquals("too little memory", ComputerLink.lastFailure); assertEquals(0, ComputerLink.waiting(a).size)
        developWaiting(); assertEquals(48, width(gallery.photos()[0].file)); assertEquals(0, ShotStore.list(ShotStore.root(a)).size)
        save(5); developWaiting(); ComputerLink.round(a, n); DevelopJobs.takeOrders = null
        ComputerLink.takeBack(a); DevelopJobs.hold = true; developWaiting()  // also under Develop later
        assertEquals(0, ShotStore.list(ShotStore.root(a)).size); assertEquals(0, ComputerLink.waiting(a).size)
        ComputerLink.round(a, n); assertEquals("its copy on the NAS goes", 0, File(nas, "inbox").list()!!.size)
    }

    @Test fun emptiedFolderIsFilledAgain() {
        save(6); developWaiting(); val n = DirNas(nas); ComputerLink.round(a, n); File(nas, "inbox").deleteRecursively()
        repeat(4) { ComputerLink.round(a, n) }
        assertTrue(File(nas, "inbox/20270102_120006/job.txt").exists())
    }

    @Test fun addresses() {
        assertEquals(NasPlace("10.0.0.2", 445, "photos", "Safelight"), NasPlace.of("10.0.0.2", "photos/Safelight"))
        assertEquals(NasPlace("nas", 445, "photos", "a/b"), NasPlace.of("\\\\nas\\photos\\a", "b"))
        assertEquals(NasPlace("nas", 1445, "photos", ""), NasPlace.of("smb://nas:1445/photos/", ""))
        assertNull(NasPlace.of("nas", "")); assertNull(NasPlace.of("", "photos"))
    }

    @Test fun overARealShare() {
        val at = System.getenv("SMB_TEST") ?: return
        save(7); developWaiting()
        SmbNas(NasPlace.of(at, "NAS/Safe light")!!, "tom", "secret").use { n ->
            n.makeFolders("inbox"); ComputerLink.round(a, n)
            assertEquals(listOf("20270102_120007"), n.folders("inbox"))
            val end = System.currentTimeMillis() + 40_000
            while (ComputerLink.waiting(a).isNotEmpty() && System.currentTimeMillis() < end) { Thread.sleep(500); ComputerLink.round(a, n) }
            assertEquals(0, ComputerLink.waiting(a).size); assertEquals(48, width(gallery.photos()[0].file)); assertEquals(emptyList<String>(), n.folders("done"))
            assertFalse(n.move("nowhere", "inbox/x")); n.delete("nowhere")
        }
        try { SmbNas(NasPlace.of(at, "NAS")!!, "tom", "wrong").close(); fail("wrong password accepted") } catch (e: Exception) { println("wrong password: ${SmbNas.why(e)}") }
        try { SmbNas(NasPlace.of(at, "Nope")!!, "tom", "secret").close(); fail("no such share") } catch (e: Exception) { println("wrong share: ${SmbNas.why(e)}") }
        try { SmbNas(NasPlace.of("127.0.0.1:1", "NAS")!!, "tom", "secret").close(); fail("no such host") } catch (e: Exception) { println("no host: ${SmbNas.why(e)}") }
    }

    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> { out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out }

    @Test fun settingsPage() {
        save(8); developWaiting()
        a.getSharedPreferences("spektracam", Context.MODE_PRIVATE).edit().putInt("introSeen", IntroActivity.VERSION).commit()
        for (lang in listOf("en", "de")) {
            a.getSharedPreferences("spektracam", Context.MODE_PRIVATE).edit().putString(Tr.PREF, lang).commit()
            val s = Robolectric.buildActivity(SettingsActivity::class.java, android.content.Intent(a, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, "capture").putExtra(SettingsActivity.EXTRA_GROUP, "computer")).setup()
            val root = s.get().window.decorView; val bmp = Bitmap.createBitmap(1176, 2616, Bitmap.Config.ARGB_8888)
            repeat(2) { shadowOf(Looper.getMainLooper()).idle(); root.measure(View.MeasureSpec.makeMeasureSpec(1176, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2616, View.MeasureSpec.EXACTLY)); root.layout(0, 0, 1176, 2616); Tr.walk(root) }
            root.draw(android.graphics.Canvas(bmp)); File("build/computer").mkdirs(); File("build/computer/$lang.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val texts = all(root).filterIsInstance<TextView>().filter { it.isShown }.map { it.text.toString() }
            assertTrue("$lang $texts", (if (lang == "en") "1 photo waits for a computer" else "1 Foto wartet auf einen Computer") in texts)
            s.pause().stop().destroy()
        }
    }
}
