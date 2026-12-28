package dev.spektracam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 1.5.182 (Tom): the infrared and odd films are a film type of their own, for the rail and for smart views. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OddFilms15182Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private fun library(): Pair<Store, LookLibrary> { val s = Store(ctx); s.seedBundledPacks(); return s to s.loadLibrary() }

    @Test fun smartViewOfOddFilmsOnly() {
        val (_, lib) = library()
        val odd = StripViews.allLooks(lib).filter { it.recipe.response > 0 }.map { it.id }.toSet()
        assertEquals(10, odd.size)
        fun ids(type: String) = StripViews.smartLooks(lib, SmartView("1", "Weird", StripViews.SRC_ALL, type, LookTypes.ANY, LookTypes.ANY)).map { it.id }.toSet()
        assertEquals(odd, ids(LookTypes.ODD))
        assertTrue(ids(LookTypes.STYLED).isNotEmpty() && ids(LookTypes.STYLED).none { it in odd })
        assertEquals(ids(LookTypes.STYLED) + odd, ids(LookTypes.STYLED + "+" + LookTypes.ODD))
    }

    @Test fun packFolderIsASwipeViewOfItsOwn() {
        val (store, lib) = library()
        val views = StripViews.effective(emptyList(), lib, store.smartViews)
        val v = views.single { StripViews.name(it.id, lib, store.smartViews) == "Infrared and odd films" }
        assertTrue(v.on)
        assertEquals(10, StripViews.source(lib, v.id).size)
    }

    /** Six cells: no word may be cut, in any language (build/filmstrip/odd-*.png). */
    @Test fun railFitsInEveryLanguage() {
        val (store, lib) = library()
        val a = Robolectric.buildActivity(MainActivity::class.java).get()
        a.setTheme(R.style.Safelight)
        MainActivity::class.java.getDeclaredField("lib").apply { isAccessible = true }.set(a, lib)
        store.stripView = LookTypes.VIEW_TYPES; store.stripSet = LookTypes.ODD; store.lookTiles = "canister"
        lib.activate(lib.looks.first { it.name == "Aerochrome" }.id)
        try {
            for (l in listOf("en", "it", "de", "ru")) {
                Tr.useForTest(if (l == "en") null else File("src/main/assets/i18n/$l.tsv").readText(), l)
                val menu = MainActivity::class.java.getDeclaredMethod("looksMenu").apply { isAccessible = true }.invoke(a) as View
                val w = 984
                menu.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                menu.layout(0, 0, w, menu.measuredHeight)
                val bmp = Bitmap.createBitmap(w, menu.measuredHeight, Bitmap.Config.ARGB_8888)
                Canvas(bmp).also { it.drawColor(0xFF0D0C0A.toInt()); menu.draw(it) }
                File("build/filmstrip").apply { mkdirs() }.resolve("odd-$l.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                val texts = ArrayList<TextView>()
                fun walk(v: View) { if (v is TextView) texts += v; if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i)) }
                walk(menu)
                for (k in LookTypes.TYPES) {
                    val t = texts.last { it.text.toString() == Tr.t(LookTypes.railName(k), "rail") }
                    assertTrue("$l ${t.text}: ${t.width} px", t.width >= t.paint.measureText(t.text.toString()) - 1f)
                    if (l != "ru") assertTrue("$l ${t.text}: shrunk to ${t.textSize}", t.textSize >= 12f * 3f - 0.1f)
                }
            }
        } finally { Tr.useForTest(null) }
    }
}
