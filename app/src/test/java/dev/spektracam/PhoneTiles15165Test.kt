package dev.spektracam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** 1.5.165 (Tom): quick menu tiles that only film looks use are never on, and can't be changed, with Standard camera. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneTiles15165Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var a: MainActivity
    private lateinit var store: Store

    @Before fun open() {
        // There is no GL here: onCreate stops where it sets it up; views, camera and renderer exist by then.
        android.opengl.EGL14.EGL_NO_SURFACE = android.opengl.EGLSurface::class.java.getDeclaredConstructor(Long::class.javaPrimitiveType).apply { isAccessible = true }.newInstance(0L)
        val c = Robolectric.buildActivity(MainActivity::class.java)
        try { c.create() } catch (e: NoClassDefFoundError) {}
        a = c.get(); store = Store(ctx)
    }

    private fun call(name: String, vararg v: Any): Any? = MainActivity::class.java.declaredMethods.first { it.name == name && it.parameterCount == v.size }.apply { isAccessible = true }.invoke(a, *v)
    private val lib get() = MainActivity::class.java.getDeclaredField("lib").apply { isAccessible = true }.get(a) as LookLibrary
    @Suppress("UNCHECKED_CAST") private fun state(id: String) = call("tileState", id) as Pair<String, Boolean>
    private fun tap(id: String) { call("tileTap", id); shadowOf(Looper.getMainLooper()).idle() }
    private fun prefs() = ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE).all.filterKeys { it != "lastUsed" }.toString()

    private fun everythingOn() {
        val p = ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
        p.edit().putString("filmFinish", Luts.FINISH_PRINT).putBoolean("grainAuto", false).putString("colorSpace", "p3").putBoolean("videoGrain", true).putString("videoNr", "high").apply()
        Luts.finish = Luts.FINISH_PRINT; Look.grainAuto = false
        GlobalLook.set("gGrainPct", 100); GlobalLook.setBleach(50)
        store.minShutter = Store.MIN_SHUTTERS.last().second
        store.developLater = true
        for (f in Creative.FILTER_IDS) store.setFilter(f, true)
    }

    @Test fun filmTilesRestAndComeBack() {
        everythingOn()
        lib.activate("film:portra400")
        val film = QuickMenu.FILM_ONLY.associateWith { state(it) }
        for ((id, s) in film) if (id != "colour") assertTrue("$id on with film: $s", s.second)
        lib.activate(LookLibrary.PHONE_ENTRY.id)
        val before = prefs()
        for (id in QuickMenu.FILM_ONLY) { assertEquals(id, "—" to false, state(id)); tap(id); assertEquals(id, "—" to false, state(id)) }
        assertEquals(before, prefs())
        // 1.5.167 (Tom): the filters and Min shutter work with Standard camera too.
        for (id in listOf("minss", "c_gnd", "c_bloom", "c_mist", "c_ir", "creative")) assertTrue(id, state(id).second)
        assertEquals(4, (call("creativeActive") as List<*>).size); assertEquals(2, (call("diffuseWanted") as List<*>).size); assertTrue(call("gndWanted") as Boolean)
        lib.activate("film:portra400")
        assertEquals(film, QuickMenu.FILM_ONLY.associateWith { state(it) })
        assertEquals(4, (call("creativeActive") as List<*>).size)
    }

    @Test fun theOthersStillWork() {
        lib.activate(LookLibrary.PHONE_ENTRY.id)
        store.drive = "night"; assertTrue(state("drive").second)
        store.creative = "hdr"; assertTrue(state("c_hdr").second); assertTrue(state("creative").second); store.creative = "off"
        val g = store.grid; tap("grid"); assertFalse(g == store.grid)
        for (t in QuickMenu.TILES) if (t.id !in QuickMenu.FILM_ONLY) assertTrue(t.id, QuickMenu.available(t.id, true) && state(t.id).first != "")
        assertTrue(QuickMenu.TILES.all { QuickMenu.available(it.id, false) })
        assertTrue(QuickMenu.FILM_ONLY.all { QuickMenu.isTile(it) })
    }

    /** 1.5.181: the Infrared filter's panel in the Creative menu, and its effect on the look on screen. */
    @Test fun infraredPanel() {
        lib.activate("film:portra400")
        store.setFilter("ir", true); store.irKind = FilmResponse.AERO; store.irStrength = 80
        assertEquals("IR" to true, state("c_ir"))
        assertEquals(FilmResponse.AERO, (call("look") as Look).response)
        val v = call("creativeMenu") as ViewGroup
        v.measure(View.MeasureSpec.makeMeasureSpec(984, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)); v.layout(0, 0, 984, v.measuredHeight)
        val b = Bitmap.createBitmap(984, v.measuredHeight, Bitmap.Config.ARGB_8888); Canvas(b).also { it.drawColor(0xFF0D0C0A.toInt()); v.draw(it) }
        File("build/phonetiles").apply { mkdirs() }.resolve("infrared.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        tap("c_ir"); assertEquals(0, (call("look") as Look).response)
    }

    @Test fun drawn() {
        everythingOn()
        store.setQMenu(1, false, listOf("eye", "meter", "focus", "drive", "histogram", "colour", "frame", "flash", "bleach", "c_mist", "grain", "finish"))
        for ((name, look) in listOf("film" to "film:portra400", "phone" to LookLibrary.PHONE_ENTRY.id)) {
            lib.activate(look)
            val v = call("quickMenu", 1) as ViewGroup
            v.measure(View.MeasureSpec.makeMeasureSpec(984, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)); v.layout(0, 0, 984, v.measuredHeight)
            val b = Bitmap.createBitmap(984, v.measuredHeight, Bitmap.Config.ARGB_8888); Canvas(b).also { it.drawColor(0xFF0D0C0A.toInt()); v.draw(it) }
            File("build/phonetiles").apply { mkdirs() }.resolve("$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val tiles = (0 until v.childCount).flatMap { r -> (v.getChildAt(r) as ViewGroup).let { row -> (0 until row.childCount).map { row.getChildAt(it) as ViewGroup } } }
            val dash = tiles.filter { t -> t.alpha < 1f }
            assertEquals(name, if (name == "film") 0 else 4, dash.size)
            for (t in dash) assertEquals("—", (t.getChildAt(1) as TextView).text.toString())
        }
    }
}
