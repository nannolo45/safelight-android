package dev.spektracam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 1.5.120 (Tom): looks inside views in a standard chained order (colour → B&W, Auto → sun → moon) or a dragged one. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewOrder15120Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun look(id: String, base: String, wb: Int) = LookEntry(id, id, LookLibrary.filmDefault(base).copy(wb = wb))
    private val bwT = look("bwT", "doublex", 4)
    private val colT = look("colT", "portra400", 4)
    private val bwA = look("bwA", "doublex", 0)
    private val colD = look("colD", "portra400", 1)
    private val colA = look("colA", "portra400", 0)
    private val colA2 = look("colA2", "gold200", 0)
    private val mixed = listOf(bwT, colT, bwA, colD, colA, colA2)

    private fun ids(l: List<LookEntry>) = l.map { it.id }

    @Test fun standardChain() {
        // Default: colour first, then B&W; inside each Auto, sun, moon; the view's own order kept inside a group.
        assertEquals(listOf("colA", "colA2", "colD", "colT", "bwA", "bwT"), ids(StripViews.standard(mixed)))
        // Light link first: Auto (colour, B&W), sun, moon.
        val lightFirst = StripViews.Chain(chromaFirst = false)
        assertEquals(listOf("colA", "colA2", "bwA", "colD", "colT", "bwT"), ids(StripViews.standard(mixed, lightFirst)))
        // Groups reordered: B&W before colour, moon before Auto before sun.
        val c = StripViews.Chain(true, listOf(LookTypes.CHROMA_BW, LookTypes.CHROMA_COLOUR), listOf(LookTypes.TUNGSTEN, LookTypes.ANY, LookTypes.DAY))
        assertEquals(listOf("bwT", "bwA", "colT", "colA", "colA2", "colD"), ids(StripViews.standard(mixed, c)))
        // Round trip, and junk falls back to the default.
        assertEquals(c, StripViews.Chain.parse(c.serialize()))
        assertEquals(lightFirst, StripViews.Chain.parse(lightFirst.serialize()))
        assertEquals(StripViews.Chain(), StripViews.Chain.parse("x|bw|t"))
    }

    @Test fun customOrder() {
        val o = StripViews.Ordering(custom = mapOf("v" to listOf("bwT", "colA2", "gone")))
        // Dragged looks first, looks it doesn't know after them in the standard order; other views stay standard.
        assertEquals(listOf("bwT", "colA2", "colA", "colD", "colT", "bwA"), ids(StripViews.ordered(mixed, "v", o)))
        assertEquals(ids(StripViews.standard(mixed)), ids(StripViews.ordered(mixed, "w", o)))
        val back = StripViews.Ordering.parseCustom(o.serializeCustom())
        assertEquals(o.custom, back)
        // Moving a subset (one Film types set) keeps the others in place.
        assertEquals(listOf("a", "y", "b", "x", "c"), StripViews.reorderSubset(listOf("a", "x", "b", "y", "c"), listOf("y", "x")))
    }

    @Test fun storeAndViews() {
        val store = Store(ctx)
        val lib = store.loadLibrary()
        val o0 = store.viewOrdering
        assertTrue(o0.custom.isEmpty())
        // Every film-types set comes out colour before B&W, Auto before sun before moon.
        for (set in LookTypes.TYPES) {
            val ranks = StripViews.looks(lib, emptyList(), LookTypes.VIEW_TYPES, set, LookTypes.ANY, LookTypes.ANY, o0).map { o0.chain.rank(LookTypes.kind(it)) }
            assertEquals(set, ranks.sorted(), ranks)
        }
        val base = StripViews.viewLooks(lib, emptyList(), LookTypes.VIEW_BASE, o0)
        val rev = base.map { it.id }.reversed()
        store.viewOrdering = o0.copy(custom = mapOf(LookTypes.VIEW_BASE to rev), chain = StripViews.Chain(false))
        val o1 = store.viewOrdering
        assertEquals(StripViews.Chain(false), o1.chain)
        assertEquals(rev, StripViews.looks(lib, emptyList(), LookTypes.VIEW_BASE, LookTypes.COLOUR, LookTypes.ANY, LookTypes.ANY, o1).map { it.id })

        // The chain as it looks in Settings (build/filmstrip/order-chain.png).
        store.viewOrdering = StripViews.Ordering()
        val act = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        act.setTheme(R.style.Safelight)
        val v = ViewOrder.chainEditor(act, store) {}
        val w = 1080 - 96
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        v.layout(0, 0, w, v.measuredHeight)
        val bmp = Bitmap.createBitmap(1080, v.measuredHeight + 96, Bitmap.Config.ARGB_8888)
        val cv = Canvas(bmp); cv.drawColor(0xFF1A1614.toInt()); cv.translate(48f, 48f); v.draw(cv)
        File("build/filmstrip").apply { mkdirs() }.resolve("order-chain.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
