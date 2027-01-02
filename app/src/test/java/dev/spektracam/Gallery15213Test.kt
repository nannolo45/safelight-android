package dev.spektracam

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.net.Uri
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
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

/** 1.5.213: the gallery: files to shots, the grid, the viewer, the files page and the bin (renders to build/gallery). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Gallery15213Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val store = ArrayList<GalleryFile>()
    private val trashed = ArrayList<GalleryFile>()
    private var id = 100L

    private fun file(name: String, path: String = "Pictures/Safelight/", mime: String = "image/jpeg", ms: Long = 0, size: Long = 4_100_000, own: Boolean = true, at: Long = 0): GalleryFile {
        val kind = GalleryShots.kindOf(name, path, mime)
        val coll = if (mime.startsWith("video")) "video" else "images"
        return GalleryFile(Uri.parse("content://media/external/$coll/media/${id++}"), name, path, mime, kind, at, size, 3000, 4000, ms, own, mime != "application/octet-stream")
    }
    private fun dng(n: String) = file(n, "Documents/Safelight/", "image/x-adobe-dng", size = 24_000_000)
    private fun side(n: String, path: String = "Documents/Safelight/") = file(n, path, "application/octet-stream", size = 4000)

    private val base by lazy { Illustration.scene(900, 1200) }
    /** A drawn scene, told apart by its name's colours. */
    private fun picture(f: GalleryFile): Bitmap = Bitmap.createBitmap(900, 1200, Bitmap.Config.ARGB_8888).also { b ->
        val m = ColorMatrix()
        if ("trix" in f.name || "doublex" in f.name) m.setSaturation(0f) else m.setRotate(f.name.hashCode().mod(3), (f.name.hashCode().mod(7) - 3) * 14f)
        Canvas(b).drawBitmap(base, 0f, 0f, Paint().apply { colorFilter = ColorMatrixColorFilter(m) })
    }

    @Before fun setUp() {
        store.clear(); trashed.clear()
        GalleryShots.sourceForTest = { t -> if (t) trashed.toList() else store.toList() }
        GalleryShots.picturesForTest = { picture(it) }
        GalleryBin.forTest = { f -> if (store.remove(f)) { trashed += f } else if (trashed.remove(f)) store += f; true }
        ShotStore.root(ctx).deleteRecursively()
    }
    @After fun tearDown() { GalleryShots.sourceForTest = null; GalleryShots.picturesForTest = null; GalleryBin.forTest = null; GalleryShots.session = emptyList(); Tr.useForTest(null); ShotStore.root(ctx).deleteRecursively() }

    // ---------- files to shots ----------

    @Test fun oneShotPerPress() {
        val l = listOf(file("SPK_20270102_142600_cinestill800t.jpg"), file("SPK_20270102_142600_phone.jpg"), dng("SPK_20270102_142600.dng"), side("SPK_20270102_142600.dng.xmp"), file("SPK_20270102_142600_trix400.jpg"),
            file("SPK_20270102_142700_gold200.jpg"),
            // A RAW video: the film clip starts a second after its negative; the developed copies come much later.
            file("SFN_20270102_150000.mp4", "Movies/Safelight/", "video/mp4", 42_000), file("SFL_20270102_150001.mp4", "Movies/Safelight/", "video/mp4", 42_000),
            side("SFL_20270102_150001.wav"), file("SFL_20270102_180000_Portra400.mp4", "Movies/Safelight/", "video/mp4", 42_000),
            file("IMG_1.jpg", "DCIM/Camera/", own = false, at = 5), file("IMG_1.dng", "DCIM/Camera/", "image/x-adobe-dng", own = false, at = 5), file("IMG_1.jpg", "DCIM/Other/", own = false, at = 4))
        val s = GalleryShots.group(l, links = mapOf("SFL_20270102_180000_Portra400.mp4" to "SFN_20270102_150000.mp4"), covers = { if (it == "S:20270102_142600") "SPK_20270102_142600_trix400.jpg" else null })
        assertEquals(listOf("S:20270102_150000", "S:20270102_142700", "S:20270102_142600", "F:DCIM/Camera/img_1", "F:DCIM/Other/img_1"), s.map { it.key })
        val v = s[0]; assertEquals(2, v.looks); assertTrue(v.hasRaw); assertEquals(4, v.files.size); assertEquals(3, v.versions.size)
        val p = s[2]; assertEquals("the chosen cover comes first", "SPK_20270102_142600_trix400.jpg", p.versions[0].name)
        assertEquals("the small files aren't shown", 4, p.versions.size); assertEquals(2, p.looks); assertTrue(p.hasRaw)
        assertEquals(listOf("SPK_20270102_142600.dng.xmp"), GalleryShots.sidesOf(p, p.files.first { it.kind == GalleryFile.Kind.RAW }).map { it.name })
        assertTrue(GalleryShots.sidesOf(p, p.versions[0]).isEmpty())
        assertEquals(listOf("SFL_20270102_150001.wav"), GalleryShots.sidesOf(v, v.files.first { it.name == "SFL_20270102_150001.mp4" }).map { it.name })
        assertTrue(s[3].hasRaw && !s[3].own)
        assertFalse("another app's RAW isn't in the lab", GalleryBin.developable(s[3])); assertTrue(GalleryBin.developable(p)); assertFalse(GalleryBin.developable(s[1]))
    }

    @Test fun framesOfAMergedPhotoBelongToIt() {
        val l = listOf(file("SPK_20270102_010000_gold200.jpg")) + (0..3).map { file("0$it.dng", "Documents/Safelight/Night/SPK_20270102_010000/", "application/octet-stream") } + file(".nomedia", "Documents/Safelight/Night/", "application/octet-stream")
        val s = GalleryShots.group(l).first(); assertEquals(5, s.files.size); assertEquals(1, s.versions.size); assertFalse(s.hasRaw)
    }

    @Test fun names() {
        assertEquals("Kodak look · +1", GalleryShots.titleIn("Kodak look · +1 · base Portra 400 · x")); assertNull(GalleryShots.titleIn("a photo"))
        val clip = file("SFL_20270102_150001_Gold.mp4", "Movies/Safelight/", "video/mp4")
        val n = GalleryShots.frameName(clip, 72_400); assertEquals("SFL_20270102_150001_frame_72400.jpg", n)
        assertEquals("Picture at 1:12", GalleryShots.label(file(n)))
        assertEquals("1:02:03", GalleryShots.clock(3_723_000))
        assertEquals(BASES.first { it.id == "gold200" }.name, GalleryShots.label(file("SPK_20270102_142700_gold200.jpg")))
    }

    @Test fun aDevelopedClipRemembersItsNegative() {
        NegativeLook.developed(ctx, "SFN_20270102_150000.mp4"); assertTrue(NegativeLook.links(ctx).isEmpty())
        File(NegativeLook.dir(ctx), "SFN_20270102_150000.mp4.done").appendText("SFL_20270102_180000_Gold.mp4\n")
        assertEquals(mapOf("SFL_20270102_180000_Gold.mp4" to "SFN_20270102_150000.mp4"), NegativeLook.links(ctx))
        File(NegativeLook.dir(ctx), "SFN_20270102_150000.mp4.done").delete()
    }

    // ---------- the screens ----------

    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> { out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out }
    private fun idle(ms: Long = 500) { val end = System.currentTimeMillis() + ms; while (System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10)); Thread.sleep(10) } }
    private fun draw(v: View, name: String, w: Int = 1080, h: Int = 2400) {
        repeat(3) { v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)); v.layout(0, 0, w, h); Tr.walk(v); idle(150) }
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); v.draw(Canvas(b))
        File("build/gallery").apply { mkdirs() }.resolve("$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    private fun texts(v: View) = all(v).filterIsInstance<TextView>().filter { it.isShown }.map { it.text.toString() }
    private fun tap(v: View, what: String) = all(v).filterIsInstance<TextView>().filter { it.isShown }.last { it.text.toString().startsWith(what) }.let { t -> generateSequence(t as View) { it.parent as? View }.first { it.hasOnClickListeners() }.performClick() }
    private fun desc(v: View, what: String) = all(v).first { it.isShown && it.contentDescription?.toString()?.startsWith(what) == true }
    private fun tiles(v: View) = all(v).filterIsInstance<GalleryTile>().filter { it.isShown }

    private fun fill() {
        val d = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
        val today = d.format(java.util.Date()); val old = "20261120"
        store += listOf(file("SPK_${today}_000600_vision500t.jpg"), file("SPK_${today}_000600_trix400.jpg"), file("SPK_${today}_000600_velvia50.jpg"), file("SPK_${today}_000600_phone.jpg", size = 5_500_000), dng("SPK_${today}_000600.dng"), side("SPK_${today}_000600.dng.xmp"),
            file("SPK_${today}_000500_gold200.jpg"), dng("SPK_${today}_000500.dng"),
            file("SFN_${today}_000400.mp4", "Movies/Safelight/", "video/mp4", 42_000, 90_000_000), file("SFL_${today}_000401.mp4", "Movies/Safelight/", "video/mp4", 42_000, 31_000_000),
            file("SPK_${today}_000300_portra400.jpg"))
        for (i in 0..7) { store += file("SPK_${old}_12000${i}_${listOf("portra160", "ektar100", "doublex")[i % 3]}.jpg"); if (i % 2 == 0) store += dng("SPK_${old}_12000$i.dng") }
        store += file("IMG_77.jpg", "DCIM/Camera/", own = false, at = GalleryShots.stampTime("20261119_100000")!!)
    }

    @Test fun theGrid() {
        fill()
        val c = Robolectric.buildActivity(GalleryActivity::class.java).setup(); val a = c.get(); idle()
        val v = a.findViewById<View>(android.R.id.content); draw(v, "grid")
        assertTrue(texts(v).toString(), "Today" in texts(v) && "4 shots" in texts(v)); assertTrue(texts(v).any { it.contains("20") && it.contains("November") })
        assertTrue(tiles(v)[0].contentDescription.toString(), tiles(v)[0].contentDescription.toString().endsWith("RAW, 3 looks"))
        tap(v, "Videos"); idle(); draw(v, "videos"); assertEquals(1, tiles(v).size); tap(v, "RAW kept"); idle(); draw(v, "raw"); assertEquals(7, tiles(v).size)
        tap(v, "Other apps"); idle(); draw(v, "other"); assertTrue(texts(v).toString(), "Allow" in texts(v)); assertTrue(tiles(v).isEmpty())
        shadowOf(a.application).grantPermissions(*GalleryShots.permissions()); c.pause().resume(); idle(); draw(v, "other-allowed"); assertEquals(1, tiles(v).size)
        tap(v, "All"); idle(); desc(v, "Search").performClick(); all(v).filterIsInstance<android.widget.EditText>().first().setText("velvia"); idle(); draw(v, "search"); assertEquals(1, tiles(v).size)
        a.onBackPressedDispatcher.onBackPressed(); idle(); draw(v, "grid")
        // Choosing, binning, undoing.
        tiles(v)[1].performLongClick(); tiles(v)[2].performClick(); draw(v, "choosing"); assertTrue(texts(v).toString(), "2 chosen" in texts(v))
        val before = store.size; tap(v, "Delete"); idle(); draw(v, "binned"); assertEquals(before - 4, store.size); assertTrue("Moved to the bin" in texts(v)); assertTrue("2 shots" in texts(v))
        tap(v, "Undo"); idle(); assertEquals(before, store.size); assertTrue(trashed.isEmpty())
        // A tap opens the shot.
        draw(v, "grid"); tiles(v)[1].performClick(); val i = shadowOf(a).nextStartedActivity; assertEquals(GalleryViewActivity::class.java.name, i.component!!.className); assertTrue(i.getStringExtra(GalleryViewActivity.EXTRA_SHOT)!!.endsWith("000500"))
        a.finish()
    }

    @Test fun theBin() {
        fill(); val e = System.currentTimeMillis() + 12 * 86_400_000L + 5000
        for (f in store.take(8)) trashed += GalleryFile(f.uri, f.name, f.path, f.mime, f.kind, f.takenAt, f.size, expires = e)
        store.subList(0, 8).clear()
        val a = Robolectric.buildActivity(GalleryActivity::class.java, Intent(ctx, GalleryActivity::class.java).putExtra(GalleryActivity.EXTRA_BIN, true)).setup().get(); idle()
        val v = a.findViewById<View>(android.R.id.content); draw(v, "bin"); assertEquals(2, tiles(v).size)
        assertTrue(tiles(v)[0].contentDescription.toString(), "12 days left" in tiles(v)[0].contentDescription.toString())
        tiles(v)[0].performClick(); draw(v, "bin-chosen"); tap(v, "Put back"); idle(); draw(v, "bin"); assertEquals(1, tiles(v).size); assertEquals(2, trashed.size)
        a.finish()
    }

    private fun view(i: Intent): Pair<GalleryViewActivity, View> { val a = Robolectric.buildActivity(GalleryViewActivity::class.java, i).setup().get(); idle(900); return a to a.findViewById(android.R.id.content) }

    @Test fun theViewer() {
        fill()
        // As from the shoot screen: only the newest photo's address.
        val (a, v) = view(Intent(ctx, GalleryViewActivity::class.java).setData(store[0].uri)); draw(v, "viewer")
        assertTrue(texts(v).toString(), texts(v).any { it.startsWith("Today, ") }); assertTrue("Develop new look" in texts(v)); assertTrue("Compare" in texts(v))
        val p = all(v).filterIsInstance<GalleryPhotoView>().first()
        fun name() = texts(v).first { it.contains(" · JPEG") || it.contains(" · MP4") || it.startsWith("RAW") || it.contains(" | ") }
        val first = name(); p.onSwipe(GalleryPhotoView.Way.UP); idle(); assertNotEquals(first, name()); p.onSwipe(GalleryPhotoView.Way.DOWN); idle(); assertEquals(first, name())
        p.onSwipe(GalleryPhotoView.Way.PREVIOUS); idle(); assertEquals("the newest has nothing before it", first, name())
        tap(v, "Compare"); idle(); draw(v, "compare"); assertNotNull(p.other); assertTrue(texts(v).any { it.contains("  |  ") }); a.onBackPressedDispatcher.onBackPressed(); idle(); assertNull(p.other)
        // Zoom: the touched point stays, and back again.
        val r0 = p.place(900, 1200); p.zoomTo(4f, 300f, 900f); val r = p.place(900, 1200)
        assertEquals((300f - r0.left) / r0.width(), (300f - r.left) / r.width(), 0.01f); assertTrue(p.zoomed); p.zoomTo(1f, 0f, 0f); assertEquals(r0, p.place(900, 1200))
        // A real finger: a swipe to the left.
        fun touch(what: Int, x: Float, t: Long) = MotionEvent.obtain(1000, 1000 + t, what, x, 900f, 0).let { p.dispatchTouchEvent(it); it.recycle() }
        touch(MotionEvent.ACTION_DOWN, 900f, 0); for (k in 1..8) touch(MotionEvent.ACTION_MOVE, 900f - k * 90, k * 40L); touch(MotionEvent.ACTION_UP, 180f, 360); idle()
        assertTrue(name(), name().startsWith(BASES.first { it.id == "gold200" }.name))
        p.performClick(); idle(); assertFalse("a tap hides the bars", "Share" in texts(v)); p.performClick(); idle()
        // The RAW video.
        p.onSwipe(GalleryPhotoView.Way.NEXT); idle(900); draw(v, "video"); assertTrue(texts(v).toString(), "Save this frame" in texts(v) && "0:00 / 0:42" in texts(v)); assertFalse("Compare" in texts(v))
        a.finish()
    }

    @Test fun theFilesPageAndDeleting() {
        fill(); val s = GalleryShots.load(ctx); GalleryShots.session = s
        val (a, v) = view(Intent(ctx, GalleryViewActivity::class.java).setData(s[0].versions[0].uri).putExtra(GalleryViewActivity.EXTRA_SHOT, s[0].key)); draw(v, "viewer2")
        tap(v, "Files"); idle(); draw(v, "files"); assertTrue(texts(v).toString(), "Files of this shot" in texts(v) && "6 files, 42 MB" in texts(v))
        val sheet = all(v).filterIsInstance<GalleryFilesSheet>().first()
        fun tick(k: String) = all(sheet).first { it is ViewGroup && it.hasOnClickListeners() && it.contentDescription?.startsWith(k) == true }.performClick()
        tick("RAW"); tick("Phone"); draw(v, "files-ticked"); assertTrue(texts(v).toString(), "Move to the bin: 3 files, 30 MB" in texts(v)); assertTrue(texts(v).any { it.startsWith("Without the RAW") })
        tap(v, "Move to the bin"); idle(); draw(v, "files-gone"); assertEquals(3, trashed.size); assertFalse("Develop new look" in texts(v))
        tap(v, "Undo"); idle(900); assertTrue(trashed.isEmpty()); assertTrue("Develop new look" in texts(v))
        // One look, then the whole shot.
        tap(v, "Delete"); idle(); assertEquals(2, ThemedPopup.last!!.titles().size); ThemedPopup.last!!.choose(ThemedPopup.last!!.titles()[0]); idle(); assertEquals(1, trashed.size)
        tap(v, "Delete"); idle(); ThemedPopup.last!!.choose(ThemedPopup.last!!.titles()[1]); idle(900); assertEquals(6, trashed.size)
        draw(v, "after"); assertTrue(texts(v).any { it.startsWith(BASES.first { b -> b.id == "gold200" }.name) })
        a.finish()
    }

    @Test fun aFileOfAnotherAppAlone() {
        val (a, v) = view(Intent(Intent.ACTION_VIEW).setClass(ctx, GalleryViewActivity::class.java).setDataAndType(Uri.parse("content://some.app/files/7"), "image/jpeg")); draw(v, "alone")
        assertTrue("Share" in texts(v)); assertFalse("nothing to bin", "Delete" in texts(v)); assertFalse("Files" in texts(v)); a.finish()
    }

    @Test fun onlyAndroidsOwnBinIsUsedForWaitingPhotos() {
        val s = Shot("S:20270102_100000", 0, listOf(file("SPK_20270102_100000_gold200.jpg")), File("x")); assertTrue(GalleryBin.developable(s))
    }

    @Test fun inTheOtherLanguages() {
        fill(); val s = GalleryShots.load(ctx); GalleryShots.session = s
        for (code in listOf("de", "ru", "it")) {
            ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE).edit().putString(Tr.PREF, code).apply()
            val g = Robolectric.buildActivity(GalleryActivity::class.java).setup().get(); idle(); g.findViewById<View>(android.R.id.content).let { draw(it, "$code-grid"); if (code == "ru") assertTrue(texts(it).toString(), "4 снимка" in texts(it)) }; g.finish()
            val (a, v) = view(Intent(ctx, GalleryViewActivity::class.java).setData(s[2].versions[0].uri).putExtra(GalleryViewActivity.EXTRA_SHOT, s[2].key)); draw(v, "$code-video")
            val cut = all(v).filterIsInstance<TextView>().filter { t -> t.isShown && t.layout?.let { l -> (0 until l.lineCount).any { l.getEllipsisCount(it) > 0 } } == true }.map { it.text.toString() }
            assertTrue("$code: $cut", cut.isEmpty()); tap(v, mapOf("de" to "Dateien", "ru" to "Файлы", "it" to "File").getValue(code)); idle(); draw(v, "$code-files"); a.finish()
        }
    }
}
