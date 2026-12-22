package dev.spektracam

import android.graphics.Bitmap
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

    @Before fun open() {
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

    private fun call(name: String) = MainActivity::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(a)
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

    @Test fun tenShotsInARowAreAllSavedAndDevelopedWithoutPhoneJpegs() {
        val shots = List(10) { shot(it) }
        for (s in shots) a.onShot(s)
        assertEquals(10, pending())
        waitDone()
        for (s in shots) assertEquals("the images don't stay in memory", 0, s.raw!!.data.size)
        assertEquals("every folder is cleared", emptyList<File>(), root.listFiles()!!.toList())
        assertNotNull(lastUri())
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
}
