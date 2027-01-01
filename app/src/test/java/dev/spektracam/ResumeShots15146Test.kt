package dev.spektracam

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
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

/** 1.5.146: the shoot screen saves a delivered shot first, develops it from storage, and takes up photos left from before. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ResumeShots15146Test {
    private lateinit var a: MainActivity
    private lateinit var root: File
    private lateinit var gallery: Gallery

    /** The phone's media store, as far as saving photos needs it. */
    class Gallery : ContentProvider() {
        class Row(val v: ContentValues, val file: File)
        val rows = java.util.Collections.synchronizedMap(LinkedHashMap<Long, Row>())
        var inserts = 0
        /** Entry that refuses to be written. */
        var locked = -1L
        fun photos() = rows.values.filter { it.v.getAsString("_display_name").endsWith(".jpg") && it.v.getAsInteger("is_pending") == 0 }

        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        @Synchronized override fun insert(uri: Uri, values: ContentValues?): Uri {
            val id = (++inserts).toLong()
            rows[id] = Row(ContentValues(values), File.createTempFile("media", null))
            return ContentUris.withAppendedId(uri, id)
        }
        override fun update(uri: Uri, values: ContentValues?, sel: String?, args: Array<String>?): Int { rows[ContentUris.parseId(uri)]?.v?.putAll(values) ?: return 0; return 1 }
        override fun delete(uri: Uri, sel: String?, args: Array<String>?) = if (rows.remove(ContentUris.parseId(uri)) != null) 1 else 0
        override fun query(uri: Uri, cols: Array<String>?, sel: String?, args: Array<String>?, order: String?): Cursor {
            val c = MatrixCursor(cols)
            val id = uri.lastPathSegment?.toLongOrNull()
            rows.filter { if (id != null) it.key == id else it.value.v.getAsString("_display_name") == args?.get(0) && it.value.v.getAsInteger("is_pending") == 0 }
                .forEach { (k, row) -> c.addRow(cols!!.map { if (it == "_id") k else row.v.get(it) ?: 0 }) }
            return c
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val id = ContentUris.parseId(uri)
            if (id == locked && mode == "wt") throw java.io.FileNotFoundException("locked")
            return ParcelFileDescriptor.open((rows[id] ?: throw java.io.FileNotFoundException("$id")).file, ParcelFileDescriptor.parseMode(mode))
        }
    }

    private fun width(f: File) = android.graphics.BitmapFactory.Options().also { it.inJustDecodeBounds = true; android.graphics.BitmapFactory.decodeFile(f.path, it) }.outWidth

    private fun call(name: String, vararg args: Any?): Any? = MainActivity::class.java.declaredMethods.first { it.name == name }.apply { isAccessible = true }.invoke(a, *args)

    /** Makes the quick gallery picture of a saved photo and stops there, as if the app had been closed. */
    private fun quickOnly(d: File) = kotlinx.coroutines.runBlocking {
        kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { k -> call("showInGallery", d, 0L, k) }
    }

    @Before fun open() {
        gallery = Robolectric.buildContentProvider(Gallery::class.java).create("media").get()
        // There is no GL here; the renderer only needs its "no surface" value to exist.
        android.opengl.EGL14.EGL_NO_SURFACE = android.opengl.EGLSurface::class.java.getDeclaredConstructor(Long::class.javaPrimitiveType).apply { isAccessible = true }.newInstance(0L)
        // onCreate stops where it configures OpenGL (missing here); the views, camera and renderer exist by then.
        val c = Robolectric.buildActivity(MainActivity::class.java)
        try { c.create() } catch (e: NoClassDefFoundError) {}
        a = c.get()
        root = ShotStore.root(a)
    }

    private fun raw() = RawFrame(64, 48, ShortArray(64 * 48) { (200 + it % 300).toShort() }, intArrayOf(0, 1, 1, 2), FloatArray(4) { 64f }, 1023f,
        floatArrayOf(2f, 1f, 1f, 1.7f), floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), null)

    private fun shot(n: Int, jpeg: ByteArray = ByteArray(0)) =
        CameraController.Shot(jpeg, raw(), null, 90, false, 8_000_000L, 200).also { it.stamp = "20261221_23550$n" }

    private fun pending() = MainActivity::class.java.getDeclaredField("pending").apply { isAccessible = true }.getInt(a)
    private fun lastUri() = MainActivity::class.java.getDeclaredField("lastUri").apply { isAccessible = true }.get(a)

    private fun waitDone() {
        val end = System.currentTimeMillis() + 40_000
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (pending() == 0) return
            Thread.sleep(20)
        }
        error("still ${pending()} photos waiting")
    }

    private fun save(n: Int): File {
        val r = Recipe()
        return ShotStore.write(root, ShotStore.Job(shot(n), r, "Look", r.toLook(0f), 0, false, true, false, false, 95, "caln7_back", 4 / 3f,
            ShotStore.Conditions(1.8f, 90, true, "Auto", "4:3", false, "off")), null)
    }

    private fun field(o: Any, n: String) = o.javaClass.getDeclaredField(n).apply { isAccessible = true }
    private fun lastPress() = field(DevelopJobs, "lastPress").getLong(DevelopJobs)

    /** 1.5.197 (Tom: a photo pressed earlier came late): a press fires now or never. */
    @Test fun aPressIsTakenAtOnceOrNotAtAll() {
        val cam = field(a, "camera").get(a)!!
        val unsafe = Class.forName("sun.misc.Unsafe"); val u = unsafe.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        fun blank(c: Class<*>) = unsafe.getMethod("allocateInstance", Class::class.java).invoke(u, c)
        field(a, "camInfo").set(a, blank(CameraController.Info::class.java))
        val main = shadowOf(Looper.getMainLooper())
        fun tick(ms: Long) { main.idleFor(java.time.Duration.ofMillis(ms)) }
        fun fired(what: String, yes: Boolean, press: () -> Unit) {
            tick(50); val before = lastPress()
            // There is no GL here: fire() ends where it asks the live picture for a copy, after the press counted.
            try { press() } catch (e: java.lang.reflect.InvocationTargetException) { if (e.cause?.stackTrace?.firstOrNull()?.className?.startsWith("android.opengl") != true) throw e }
            assertEquals(what, yes, lastPress() != before)
            val after = lastPress(); tick(3000)
            assertEquals("$what: nothing comes later", after, lastPress())
        }
        fired("camera closed", false) { call("shutterPressed") }
        field(cam, "session").set(cam, blank(Class.forName("android.hardware.camera2.impl.CameraCaptureSessionImpl")))
        field(cam, "jpegReader").set(cam, android.media.ImageReader.newInstance(8, 8, android.graphics.ImageFormat.JPEG, 2))
        field(a, "phoneSwitching").setBoolean(a, true)
        fired("camera reopening", false) { call("shutterPressed") }
        field(a, "phoneSwitching").setBoolean(a, false)
        field(a, "capturing").setBoolean(a, true)
        field(cam, "settingUp").setBoolean(cam, true)
        fired("the last photo is being prepared", false) { call("shutterPressed"); field(cam, "settingUp").setBoolean(cam, false); a.onExposureDone() }
        field(a, "capturing").setBoolean(a, true)
        field(cam, "sensorFreeAt").setLong(cam, android.os.SystemClock.uptimeMillis() + 30)
        fired("a short exposure is running", true) { call("shutterPressed") }
        field(cam, "session").set(cam, null)
    }

    @Test fun tenShotsInARowAreAllSavedAndDevelopedWithoutPhoneJpegs() {
        val shots = List(10) { shot(it) }
        for (s in shots) a.onShot(s)
        assertEquals(10, pending())
        waitDone()
        for (s in shots) assertEquals("the images don't stay in memory", 0, s.raw!!.data.size)
        assertEquals("every folder is cleared", emptyList<File>(), root.listFiles()!!.toList())
        assertNotNull(lastUri()); assertEquals(10, gallery.photos().size)
    }

    /** 1.5.147: the quick picture and the finished photo share one gallery entry. */
    @Test fun aWaitingPhotoIsInTheGalleryThenReplacedInPlace() {
        val d = save(5)
        quickOnly(d)
        assertEquals(1, gallery.photos().size)
        val row = gallery.photos()[0]
        assertTrue(row.v.getAsString("_display_name").startsWith("SPK_20261221_235505_"))
        val quick = width(row.file); assertTrue("quick picture is a picture", quick > 0)
        call("resumeShots"); waitDone()
        assertEquals("still one entry, the same", listOf(row), gallery.photos())
        assertEquals("now the full photo", quick * 2, width(row.file))
        assertEquals(0, root.listFiles()!!.size)
    }

    private fun field(n: String) = MainActivity::class.java.getDeclaredField(n).apply { isAccessible = true }
    private fun idleUntil(what: () -> Boolean) {
        val end = System.currentTimeMillis() + 20_000
        while (!what() && System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        assertTrue(what())
    }

    /** 1.5.148: the viewfinder picture can be opened before the camera has delivered anything; the photo then takes its place. */
    @Test fun theViewfinderPictureComesFirstThenThePhoto() {
        // No GL here: the press as the shutter makes it, with the copy of the viewfinder handed over directly.
        val press = 1000L
        call("viewfinderToGallery", press)   // the screen has no size: no picture, but the press is noted
        val c = MainActivity::class.java.declaredClasses.first { it.simpleName == "Press" }.declaredConstructors.first { it.parameterCount == 4 }.apply { isAccessible = true }
        val p = c.newInstance("20261221_235509", Recipe(), "Look", Recipe().toLook(0f))
        @Suppress("UNCHECKED_CAST") (field("presses").get(a) as MutableMap<Long, Any>)[press] = p
        call("publishViewfinder", p, press, android.graphics.Bitmap.createBitmap(300, 400, android.graphics.Bitmap.Config.ARGB_8888), 90, 4 / 3f)
        idleUntil { lastUri() != null }
        val row = gallery.photos().single(); val first = lastUri()
        assertEquals("turned upright", 400, width(row.file))
        assertEquals(0, pending())
        val s = shot(3); s.press = press
        a.onShot(s)
        assertEquals("the photo has the press's name", "20261221_235509", s.stamp)
        waitDone()
        assertEquals(listOf(row), gallery.photos()); assertEquals(first, lastUri())
        assertEquals("now the photo itself", 48, width(row.file))
        assertEquals(0, root.listFiles()!!.size)
    }

    @Test fun aPhotoPutInTheBinIsNotDeveloped() {
        val d = save(6); quickOnly(d)
        val row = gallery.photos()[0]; val before = row.file.readBytes()
        row.v.put("is_trashed", 1)
        call("resumeShots"); waitDone()
        assertEquals(1, gallery.photos().size); assertTrue(before.contentEquals(row.file.readBytes()))
        assertEquals(0, root.listFiles()!!.size)
    }

    @Test fun aLostEntryWithoutADngIsSavedAnew() {
        val d = save(7); quickOnly(d)
        gallery.rows.clear()
        call("resumeShots"); waitDone()
        assertEquals(1, gallery.photos().size); assertEquals(0, root.listFiles()!!.size)
    }

    @Test fun anEntryThatCannotBeWrittenIsReplacedByANewOne() {
        val d = save(8); quickOnly(d)
        val old = gallery.rows.keys.last(); gallery.locked = old
        call("resumeShots"); waitDone()
        assertEquals(1, gallery.photos().size); assertTrue(old !in gallery.rows.keys); assertEquals(0, root.listFiles()!!.size)
    }

    @Test fun photosLeftFromBeforeAreDeveloped() {
        save(1); save(2)
        call("resumeShots"); call("resumeShots")
        assertEquals("each is taken up once", 2, pending())
        waitDone()
        assertEquals(0, root.listFiles()!!.size); assertNotNull(lastUri())
    }

    @Test fun samplesWithNothingToHandOverAreNeverDeleted() {
        val d = save(4); File(d, "raw.bin").writeBytes(ByteArray(10))
        repeat(ShotStore.MAX_TRIES + 2) { call("resumeShots"); waitDone() }
        assertTrue(d.exists())
    }

    @Test fun aPhotoThatCannotBeDevelopedStaysThenIsHandedOver() {
        val d = save(3)
        File(d, "raw.bin").writeBytes(ByteArray(10))   // damaged samples
        File(d, "raw.dng").writeBytes(ByteArray(50))
        repeat(ShotStore.MAX_TRIES) { call("resumeShots"); waitDone(); assertTrue("kept after try ${it + 1}", d.exists()) }
        call("resumeShots"); waitDone()
        assertTrue(!d.exists())
    }

    // ---------- 1.5.186: Develop later ----------

    /** 1.5.195: a development stopped by new shots goes on afterwards, without using up a try. */
    @Test fun aStoppedDevelopmentCarriesOn() {
        for (n in 1..3) save(n)
        call("resumeShots")
        val end = System.currentTimeMillis() + 10_000
        while (!DevelopJobs.stoppable && System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(1) }
        DevelopJobs.stop = true
        waitDone()
        assertEquals(0, root.listFiles()!!.size); assertEquals(3, gallery.photos().size)
        assertTrue(!DevelopJobs.stop && !DevelopJobs.stoppable)
    }

    @Test fun theReminderComesOnlyForPhotosStillWaiting() {
        // Screens that other tests left open (in the same process) count as Safelight being in front.
        field(Updater, "resumed").setInt(Updater, 0)
        val nm = shadowOf(a.getSystemService(android.app.NotificationManager::class.java))
        DevelopReminder.remind(a); assertEquals(0, nm.size())
        save(1); DevelopReminder.remind(a); assertEquals(1, nm.size())
        DevelopReminder.cancel(a); assertEquals(0, nm.size())
    }

    private fun strip() = field("strip").get(a) as DevelopStrip

    @Test fun developLaterKeepsThePhotosUntilDevelopNow() {
        Store(a).developLater = true
        try {
            call("applyDevelopLater")
            for (n in 1..3) a.onShot(shot(n))
            waitDone()
            assertEquals("saved, not developed", 3, ShotStore.list(root).size)
            assertTrue(ShotStore.list(root).none { ShotStore.tries(it) > 0 || ShotStore.developed(it) })
            assertEquals("each has its quick picture", 3, gallery.photos().size)
            assertEquals(3, strip().state.waiting); assertEquals("start", strip().state.action); assertTrue(!strip().state.busy)
            // Coming back to the shoot screen, or a restart, leaves them alone.
            call("applyDevelopLater"); waitDone(); assertEquals(3, ShotStore.list(root).size)

            call("developWaiting")
            assertEquals(3, pending()); assertEquals("pause", strip().state.action); assertEquals(2, strip().state.waiting)
            waitDone()
            assertEquals(0, root.listFiles()!!.size); assertEquals(3, gallery.photos().size)
            assertTrue("later photos wait again", DevelopJobs.hold && !DevelopJobs.running); assertTrue(!strip().state.shown)
        } finally { DevelopJobs.hold = false; DevelopJobs.running = false }
    }

    /** 1.5.207: the lab sends off some of the waiting photos, each with its own settings; the others go on waiting. */
    @Test fun theLabDevelopsOnlyWhatItSendsOff() {
        Store(a).developLater = true
        try {
            call("applyDevelopLater")
            val dirs = (1..3).map { save(it) }
            LabPlan.set(dirs[0], LabPlan(Recipe(base = "portra400"), "Portra 400", ev = 2)); LabPlan.set(dirs[2], LabPlan(Recipe(base = "ektar100"), "Ektar 100"))
            ShotStore.order(dirs[0], true); ShotStore.order(dirs[1], true)
            DevelopJobs.takeOrders!!.invoke()
            assertEquals(2, pending()); waitDone()
            assertEquals(listOf(dirs[2]), ShotStore.list(root))
            assertEquals("the look kept for the next time", "Ektar 100", LabPlan.of(dirs[2])!!.title)
            val names = gallery.photos().map { it.v.getAsString("_display_name") }.toSet()
            assertEquals(setOf("SPK_20261221_235501_portra400.jpg", "SPK_20261221_235502_neutral.jpg"), names)
            assertTrue("later photos still wait", DevelopJobs.hold)
        } finally { DevelopJobs.hold = false; DevelopJobs.running = false }
    }

    @Test fun anotherFilmRenamesTheGalleryEntry() {
        val d = save(5); quickOnly(d)
        LabPlan.set(d, LabPlan(Recipe(base = "gold200"), "Gold 200"))
        call("resumeShots"); waitDone()
        assertEquals(listOf("SPK_20261221_235505_gold200.jpg"), gallery.photos().map { it.v.getAsString("_display_name") })
    }

    @Test fun pauseLeavesTheRestWaiting() {
        Store(a).developLater = true
        try {
            for (n in 1..4) save(n)
            call("applyDevelopLater"); assertEquals(0, pending())
            call("developWaiting"); call("pauseDeveloping"); waitDone()
            assertTrue("at most the one in hand is finished", ShotStore.list(root).size >= 3)
            // Switched off: everything waiting is developed.
            Store(a).developLater = false
            call("applyDevelopLater"); waitDone()
            assertEquals(0, root.listFiles()!!.size); assertEquals(4, gallery.photos().size)
        } finally { DevelopJobs.hold = false; DevelopJobs.running = false }
    }

    // ---------- 1.5.149: the Standard camera look ----------

    private fun phoneJob(n: Int, jpeg: ByteArray, ratio: Float): File {
        val r = LookLibrary.PHONE_ENTRY.recipe
        return ShotStore.write(root, ShotStore.Job(shot(n, jpeg), r, "Standard camera", r.toLook(0f), 0, false, true, false, false, 95, "caln7_back", ratio,
            ShotStore.Conditions(1.8f, 90, true, "Auto", "4:3", false, FilmBorder.OFF)), null)
    }
    private fun phoneJpeg(): ByteArray {
        val b = android.graphics.Bitmap.createBitmap(IntArray(320 * 240) { (0xFF shl 24) or (it * 37 and 0xFFFFFF) }, 320, 240, android.graphics.Bitmap.Config.ARGB_8888)
        return java.io.ByteArrayOutputStream().also { b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 100, it) }.toByteArray()
    }
    /** The picture data of a JPEG: from its last start-of-scan marker on, after all headers. */
    private fun scan(b: ByteArray): List<Byte> { val i = (b.size - 2 downTo 0).first { b[it] == 0xFF.toByte() && b[it + 1] == 0xDA.toByte() }; return b.drop(i) }
    private fun exif(f: File) = androidx.exifinterface.media.ExifInterface(f)

    @Test fun theStandardCameraLookSavesThePhonesOwnJpeg() {
        val jpeg = phoneJpeg()
        val d = phoneJob(1, jpeg, 4 / 3f)
        quickOnly(d)
        val row = gallery.photos().single()
        assertTrue(row.v.getAsString("_display_name").endsWith("_camera.jpg"))
        call("resumeShots"); waitDone()
        assertEquals(listOf(row), gallery.photos())
        val out = row.file.readBytes()
        assertEquals("not compressed again", scan(jpeg), scan(out)); assertEquals(320, width(row.file))
        assertEquals("turned by its tag", 6, exif(row.file).getAttributeInt("Orientation", 0))
        assertTrue("spektrafilm" !in exif(row.file).getAttribute("ImageDescription")!!)
        assertEquals(0, root.listFiles()!!.size)
    }

    @Test fun theStandardCameraLookIsCutToTheFrame() {
        phoneJob(2, phoneJpeg(), 1f)
        call("resumeShots"); waitDone()
        val f = gallery.photos().single().file
        assertEquals(240, width(f)); assertEquals(1, exif(f).getAttributeInt("Orientation", 0))
    }

    @Test fun theStandardCameraLookWithoutAPhoneJpegIsDevelopedFromTheRaw() {
        phoneJob(3, ByteArray(0), 4 / 3f)
        call("resumeShots"); waitDone()
        assertEquals("the RAW, upright", 48, width(gallery.photos().single().file)); assertEquals(0, root.listFiles()!!.size)
    }
}
