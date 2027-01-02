package dev.spektracam

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** A photo developed from the file a computer gets is the photo the phone develops, pixel for pixel. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ComputerDevelopTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val w = DngReader15101Test.W; private val h = DngReader15101Test.H
    private val root get() = ShotStore.root(ctx)
    @After fun clean() { root.deleteRecursively(); GlobalLook.override = null; FilmHues.mode = FilmHues.FILM }

    private fun save(recipe: Recipe, crystal: Boolean, p3: Boolean, dng: Boolean): File {
        val s = ShortArray(w * h) { i -> val x = i % w; val y = i / w; (90 + (x * 9) % 420 + (if (y > h / 2) 180 else 0)).toShort() }
        val raw = RawFrame(w, h, s, intArrayOf(2, 1, 1, 0), FloatArray(4) { 64f }, 1023f, floatArrayOf(1.6f, 1f, 1f, 2f), floatArrayOf(1.5f, -0.4f, -0.1f, -0.2f, 1.4f, -0.2f, 0f, -0.5f, 1.5f),
            RawFrame.Shading(2, 2, FloatArray(16) { 1f + it * 0.01f })).also { it.noiseS = 1.3e-4f; it.noiseO = 2e-6f }
        val shot = CameraController.Shot(ByteArray(0), raw, null, 90, true, 8_000_000L, 800, 1.3f, 0.3f).also {
            it.stamp = "20270102_120000"; it.warm = 0.1f; it.meterBias = 1.1f; it.diffuse = listOf(Diffuse("mist", 0.3f, 1)); it.gnd = Gnd(1.5f, 10f, 0.5f, 0.4f, 30f) }
        return ShotStore.write(root, ShotStore.Job(shot, recipe, "Mine", recipe.toLook(1 / 3f), 1, false, true, false, p3, 95, "k", 1.5f,
            ShotStore.Conditions(1.8f, 90, true, "Auto", "3:2", crystal, "off")), if (dng) { o -> o.write(DngReader15101Test().makeDng(s)) } else null)
    }

    private fun same(recipe: Recipe, crystal: Boolean = false, p3: Boolean = false, dng: Boolean = true) = runBlocking<Unit> {
        val d = save(recipe, crystal, p3, dng); val job = ShotStore.read(d)
        val text = ComputerExport.of(ctx, d, job, "1.5.211", 77, true).encode()
        // The phone, as MainActivity.developAndSave.
        val lk = job.look; val iso = 800f
        val dk = lk.copy(grain = lk.grain * Look.isoGrain(iso, lk.filmIso))
        val lut = Luts.get(ctx, recipe.base, p3, recipe.paper)
        job.shot.raw!!.take()
        val r = ShotPicture.raw(job.shot.raw!!, job.shot, recipe, lk, dk, lut, 77, ShotPicture.sceneEv(job.shot, 1.8f), p3, true, 90, 1f, true, crystal, false, report = false)
        if (!r.lumaSharpened) Sharpen.apply(r.pixels, r.width, r.height, lk.sharpen * Sharpen.isoScale(iso), lk.sharpenRadius)
        val phone = ComputerDevelop.crop(ComputerDevelop.Picture(r.pixels, r.width, r.height), 1.5f)
        // The computer, where the phone's settings of the moment are unknown.
        GlobalLook.override = null; FilmHues.mode = FilmHues.FILM
        val c = ComputerJob.decode(text, d)
        val pc = ComputerDevelop.develop(c, LutFiles.load(recipe.base, p3, recipe.paper, c.finish) { ctx.assets.open(it) }, null, 0, 0)
        assertEquals(phone.w to phone.h, pc.w to pc.h)
        assertArrayEquals(phone.pixels, pc.pixels)
        assertTrue("a picture, not one colour", pc.pixels.toSet().size > 50)
        d.deleteRecursively()
    }

    @Test fun colourFilm() { same(Recipe(base = "portra400", grain = 30, halation = 20)) }
    @Test fun withTheAdjustmentsOfTheMoment() { GlobalLook.override = mapOf("gSat" to 20, "gGrainPct" to 50); FilmHues.mode = FilmHues.FAITHFUL; same(Recipe(base = "gold200", grain = 30, push = 1)) }
    @Test fun crystalsP3OtherPaper() { same(Recipe(base = "portra160", grain = 30, paper = 3), crystal = true, p3 = true) }
    @Test fun blackAndWhiteWithoutDng() { same(Recipe(base = "trix400", grain = 40), dng = false) }
    @Test fun noLook() { same(Recipe()) }
    @Test fun theStandardCameraStaysOnThePhone() {
        val d = save(Recipe(base = PHONE_BASE.id), false, false, true)
        assertFalse(ComputerExport.possible(ShotStore.read(d)))
    }
}
