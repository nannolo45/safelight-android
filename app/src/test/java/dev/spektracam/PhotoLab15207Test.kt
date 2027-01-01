package dev.spektracam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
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

/** 1.5.207: the lab: settings per waiting photo, several at once, and developing them (renders to build/lab). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoLab15207Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var root: File
    private val w = DngReader15101Test.W; private val h = DngReader15101Test.H

    @Before fun clean() { root = ShotStore.root(ctx); root.deleteRecursively(); DevelopJobs.hold = true; DevelopJobs.takeOrders = null }
    @After fun off() { root.deleteRecursively(); DevelopJobs.hold = false; DevelopJobs.takeOrders = null }

    private fun samples(n: Int) = ShortArray(w * h) { i -> val x = i % w; val y = i / w; (90 + (x * 9 + n * 60) % 420 + (if (y > h / 2) 180 else 0)).toShort() }

    private fun save(n: Int, recipe: Recipe = Recipe(base = "portra160"), title: String = "Portra 160", dng: Boolean = true): File {
        val s = samples(n)
        val raw = RawFrame(w, h, s, intArrayOf(2, 1, 1, 0), FloatArray(4) { 64f }, 1023f, floatArrayOf(1.6f, 1f, 1f, 2f), floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), null)
        val shot = CameraController.Shot(ByteArray(0), raw, null, 90, false, 8_000_000L, 200).also { it.stamp = "20270101_12000$n"; it.warm = 0.1f; it.diffuse = listOf(Diffuse("mist", 0.3f, 1)) }
        return ShotStore.write(root, ShotStore.Job(shot, recipe, title, recipe.toLook(1 / 3f), 1, false, true, false, false, 95, "k", 4 / 3f,
            ShotStore.Conditions(1.8f, 90, true, "Auto", "4:3", false, "off")), if (dng) { o -> o.write(DngReader15101Test().makeDng(s)) } else null)
    }

    // ---------- the settings ----------

    @Test fun settingsComeBack() {
        val d = save(1)
        assertNull(LabPlan.of(d))
        val p = LabPlan(Recipe(base = "gold200", paper = 3, push = 1), "My look", PhotoRedevelop.Wb(PhotoRedevelop.Wb.KELVIN, 4300), -2)
        LabPlan.set(d, p); assertEquals(p, LabPlan.of(d))
        LabPlan.set(d, null); assertNull(LabPlan.of(d))
        File(d, "lab").writeText("rubbish"); assertNull("a damaged file counts as as shot", LabPlan.of(d))
    }

    @Test fun theShotTakesTheSettingsAndKeepsItsOwnConditions() {
        val d = save(1)
        val j = LabPlan(Recipe(base = "gold200"), "Gold", ev = 2).applyTo(ctx, d, ShotStore.read(d))
        assertEquals("gold200", j.recipe.base); assertEquals("Gold", j.title); assertEquals(3, j.evThirds); assertEquals(1f, j.look.ev, 1e-4f)
        assertEquals("as shot keeps the white balance", 0.1f, j.shot.warm!!, 0f)
        assertEquals("a filter put on by hand stays", listOf("mist"), j.shot.diffuse.map { it.kind })
        val k = LabPlan(Recipe(base = "gold200", mist = 0, bloom = 40), "Gold").applyTo(ctx, d, ShotStore.read(d))
        assertEquals("the look's own filters win", listOf("bloom"), k.shot.diffuse.map { it.kind })
        assertNull(LabPlan(Recipe(), "x", PhotoRedevelop.Wb(PhotoRedevelop.Wb.AUTO)).applyTo(ctx, d, ShotStore.read(d)).shot.warm)
    }

    @Test fun kelvinRebalancesTheRaw() {
        val d = save(1)
        fun gains(k: Int) = LabPlan(Recipe(), "x", PhotoRedevelop.Wb(PhotoRedevelop.Wb.KELVIN, k)).applyTo(ctx, d, ShotStore.read(d)).shot.raw!!
        val warm = gains(3000); val cold = gains(7500)
        // Blue sits at position 0 here, red at 3: lamplight needs more blue, shade more red.
        assertTrue(warm.gains[0] / warm.gains[3] > cold.gains[0] / cold.gains[3])
        assertArrayEquals("the samples are the photo's", samples(1), warm.take().data)
        val bare = save(2, dng = false)
        assertEquals("without a DNG it stays as shot", 0.1f, LabPlan(Recipe(), "x", PhotoRedevelop.Wb(PhotoRedevelop.Wb.KELVIN, 3000)).applyTo(ctx, bare, ShotStore.read(bare)).shot.warm!!, 0f)
    }

    // ---------- the page ----------

    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> { out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out }
    private fun idle(ms: Long = 400) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100)); Thread.sleep(20) }
    }

    private fun draw(v: View, name: String) {
        repeat(2) { v.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY)); v.layout(0, 0, 1080, 2400); Tr.walk(v) }
        val b = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888); v.draw(Canvas(b))
        File("build/lab").apply { mkdirs() }.resolve("$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun settingABatchAndSendingItOff() {
        val dirs = (1..6).map { save(it) }
        val a = Robolectric.buildActivity(DevelopPhotosActivity::class.java).setup().get(); idle()
        val v = a.findViewById<View>(android.R.id.content)
        fun texts() = all(v).filterIsInstance<TextView>().filter { it.isShown }.map { it.text.toString() }
        fun tap(what: String) = all(v).filterIsInstance<TextView>().last { it.text.toString().startsWith(what) }.performClick()
        fun tick(i: Int) = all(v).filter { it.contentDescription == "Tick" || it.contentDescription == "Untick" }[i].performClick()
        fun pickTile(tag: String) = all(v).filterIsInstance<LabPickers.Tile>().first { it.tag == tag }.performClick()
        assertTrue(texts().toString(), "Develop all 6 photos" in texts())
        draw(v, "page")
        // Three photos at once.
        tick(0); tick(1); tick(2)
        assertTrue(texts().toString(), "Develop 3 photos" in texts())
        // The pickers stay open to try one after another.
        tap("Look\n"); tap("All"); pickTile("Portra 400"); pickTile("Gold 200"); idle(1500); draw(v, "film")
        assertTrue(all(v).filterIsInstance<LabPickers.Tile>().filter { it.isSelected }.map { it.tag } == listOf<Any>("Gold 200"))
        tap("Done"); tap("Paper\n"); pickTile("edge"); idle(4000); draw(v, "paper"); tap("Done")
        tap("White balance\n"); pickTile("Cloudy"); idle(); draw(v, "light"); pickTile("As shot"); tap("Done"); idle()
        for (d in dirs.take(3)) LabPlan.of(d)!!.let { assertEquals("gold200", it.recipe.base); assertEquals("edge", paperFor("gold200", it.recipe.paper)) }
        for (d in dirs.drop(3)) assertNull(LabPlan.of(d))
        // Another one alone, then everything.
        tap("Clear"); tick(4); tap("Look\n"); pickTile("Tri-X 400 B&W"); a.onBackPressedDispatcher.onBackPressed(); idle()
        assertTrue(LabPlan.of(dirs[4])!!.recipe.base in BW_STOCKS)
        assertTrue("no paper for B&W", texts().none { it.startsWith("Paper") })
        // Holding a photo ticks all from the last ticked one up to it.
        all(v).first { it.contentDescription == dirs[1].name }.performLongClick(); assertTrue(texts().toString(), "Develop 4 photos" in texts())
        tap("Clear"); idle(6000); draw(v, "set")
        var taken = 0; DevelopJobs.takeOrders = { taken++ }
        tap("Develop all 6 photos")
        assertEquals(1, taken); assertTrue(dirs.all { ShotStore.ordered(it) })
        // Being developed: they leave the page one by one.
        dirs.forEach { DevelopJobs.claim(it) }; dirs[0].deleteRecursively(); idle()
        assertTrue(texts().toString(), texts().any { it.startsWith("Developing 2 of 6") }); draw(v, "developing")
        tap("Stop after"); assertTrue(dirs.drop(1).none { ShotStore.ordered(it) })
        dirs.forEach { it.deleteRecursively(); DevelopJobs.release(it) }; idle()
        assertTrue(texts().toString(), texts().any { it.startsWith("All developed") })
        a.finish()
    }

    @Test fun backToAsShot() {
        val d = save(1)
        LabPlan.set(d, LabPlan(Recipe(base = "gold200"), "Gold"))
        val a = Robolectric.buildActivity(DevelopPhotosActivity::class.java).setup().get(); idle()
        val v = a.findViewById<View>(android.R.id.content)
        all(v).filterIsInstance<TextView>().last { it.text.toString().startsWith("Look\n") }.performClick()
        all(v).filterIsInstance<LabPickers.Tile>().first { it.tag == "As shot" }.performClick()
        assertNull("no settings of its own any more", LabPlan.of(d)); a.finish()
    }
}
