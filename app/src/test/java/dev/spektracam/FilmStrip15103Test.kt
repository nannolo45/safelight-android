package dev.spektracam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 1.5.103 (Tom picked mockup C): looks sorted by film type for the film strip, canister tiles. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FilmStrip15103Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun packs(): List<LookEntry> = ctx.assets.list("packs")!!.sorted().flatMap { f ->
        Recipe.parseShareCodes(ctx.assets.open("packs/$f").bufferedReader().readText()).looks
    }.mapIndexed { i, (n, r) -> LookEntry("l$i", n, r) }

    private fun all() = packs() + LookLibrary.FILM_LOOKS
    private fun kind(name: String) = LookTypes.kind(all().first { it.name == name })

    @Test fun typesLightAndSource() {
        with(kind("CineStill 800T")) { assertEquals(LookTypes.CINE, type); assertTrue(tungsten); assertEquals("f", source); assertEquals(800, iso) }
        with(kind("Vision3 200T daylight")) { assertEquals(LookTypes.CINE, type); assertFalse(tungsten) }
        with(kind("Vision3 500T")) { assertEquals(LookTypes.CINE, type); assertTrue(tungsten); assertEquals(LookTypes.BASE, source) }
        with(kind("Bare 500T")) { assertTrue(tungsten) }
        with(kind("Kodak Tri-X 400")) { assertEquals(LookTypes.BW, type); assertEquals(400, iso) }
        assertEquals(1600, kind("Kodak Tri-X 400 push 1600").iso)
        assertEquals(1600, kind("Portra 800 push 1").iso)
        assertEquals(LookTypes.SLIDE, kind("Fuji Velvia 50").type)
        assertEquals(LookTypes.COLOUR, kind("Portra 400").type)
        assertEquals(LookTypes.STYLED, kind("L · Standard").source)
        assertEquals(LookTypes.STYLED, kind("Golden Haze").source)
        assertEquals(LookTypes.BW, kind("L · Mono Natural").type)
        assertNull(LookTypes.kind(LookEntry("x", "No look", Recipe.NONE)).type)
        // 1.5.107: colour / B&W filter.
        assertTrue(LookTypes.chromaOk(kind("Kodak Tri-X 400"), LookTypes.CHROMA_BW)); assertFalse(LookTypes.chromaOk(kind("Kodak Tri-X 400"), LookTypes.CHROMA_COLOUR))
        assertTrue(LookTypes.chromaOk(kind("CineStill 800T"), LookTypes.CHROMA_COLOUR)); assertTrue(LookTypes.chromaOk(kind("L · Mono Natural"), LookTypes.CHROMA_BW))
        // 1.5.105: the sun only where Daylight is saved; Auto (the bare stocks) has neither.
        // 1.5.119 (Tom): only D / T stocks are balanced; still films use Auto (no sun).
        assertFalse(kind("Kodak Pro Image 100").daylight); assertTrue(kind("CineStill 50D").daylight)
        assertFalse(kind("Portra 400").daylight); assertFalse(kind("L · Standard").daylight); assertFalse(kind("L · Standard").tungsten)
        assertFalse(kind("CineStill 800T").daylight)
        assertFalse(LookTypes.matches(kind("Kodak Pro Image 100"), LookTypes.COLOUR, LookTypes.DAY))
        assertTrue(LookTypes.matches(kind("CineStill 50D"), LookTypes.CINE, LookTypes.DAY))
        assertFalse(LookTypes.matches(kind("Golden Haze"), LookTypes.STYLED, LookTypes.DAY))
    }

    @Test fun everyLookInExactlyOneTypeSetAndStylesApart() {
        val ls = all()
        for (e in ls) {
            val k = LookTypes.kind(e)
            val homes = listOf(LookTypes.COLOUR, LookTypes.CINE, LookTypes.SLIDE, LookTypes.STYLED, LookTypes.ODD).count { LookTypes.matches(k, it, LookTypes.ANY) }
            assertEquals(e.name, 1, homes)
            assertTrue(e.name, k.iso > 0)
        }
        assertEquals(LookLibrary.FILM_LOOKS.size, LookTypes.set(ls, LookTypes.BASE, LookTypes.ANY).size)
        val night = LookTypes.RAIL.flatMap { LookTypes.set(ls, it, LookTypes.TUNGSTEN) }
        assertTrue(night.isNotEmpty() && night.all { LookTypes.kind(it).tungsten })
        // 1.5.132 (Tom): Colour = every look with colour, B&W = every look without, and the rail cells are subtypes
        // of both: Double-X sits in Cine and in B&W, Vision3 in Cine and in Colour; All holds every look.
        val dx = LookTypes.kind(ls.first { it.recipe.base == "doublex" && it.builtIn })
        assertTrue(LookTypes.matches(dx, LookTypes.CINE, LookTypes.ANY) && LookTypes.chromaOk(dx, LookTypes.CHROMA_BW) && !LookTypes.chromaOk(dx, LookTypes.CHROMA_COLOUR))
        val v3 = LookTypes.kind(ls.first { it.recipe.base == "vision250d" && it.builtIn })
        assertTrue(LookTypes.matches(v3, LookTypes.CINE, LookTypes.ANY) && LookTypes.chromaOk(v3, LookTypes.CHROMA_COLOUR))
        assertEquals(LookTypes.SLIDE, LookTypes.kind(ls.first { it.recipe.base == "trix" && it.builtIn }).sub)
        assertEquals(ls.count { LookTypes.kind(it).type != null }, LookTypes.set(ls, LookTypes.ANY, LookTypes.ANY).size)
        assertEquals(ls.count { LookTypes.kind(it).let { k -> k.type != null && !k.bw } }, ls.count { LookTypes.chromaOk(LookTypes.kind(it), LookTypes.CHROMA_COLOUR) })
        // Slow to fast inside a set.
        val isos = LookTypes.set(ls, LookTypes.COLOUR, LookTypes.ANY).map { LookTypes.kind(it).iso }
        assertEquals(isos.sorted(), isos)
    }

    @Test fun swipes() {
        assertEquals(1 to 0, StripPanel.swipeOf(-80f, 10f, 40f))
        assertEquals(-1 to 0, StripPanel.swipeOf(80f, -10f, 40f))
        assertEquals(0 to 1, StripPanel.swipeOf(5f, -60f, 40f))
        assertEquals(0 to -1, StripPanel.swipeOf(5f, 60f, 40f))
        assertNull(StripPanel.swipeOf(10f, 10f, 40f))
    }

    @Test fun layoutDefaultsToStripAndTilesToPhoto() {
        val store = Store(ctx)
        assertEquals("strip", store.looksLayout)
        assertEquals("photo", store.lookTiles)
        store.lookTiles = "canister"; assertEquals("canister", store.lookTiles)
        assertTrue(Controls.isAction("nexttype") && Controls.isAction("prevtype"))
        // 1.5.106 (Tom): views, and photo and video each remember their own.
        assertEquals(LookTypes.VIEW_TYPES, store.stripView)
        store.stripView = LookTypes.VIEW_FAV; store.stripSet = LookTypes.SLIDE
        store.videoOn = true
        assertEquals(LookTypes.VIEW_TYPES, store.stripView); assertEquals(LookTypes.ANY, store.stripSet)
        store.stripView = LookTypes.VIEW_RECENT
        store.videoOn = false
        assertEquals(LookTypes.VIEW_FAV, store.stripView); assertEquals(LookTypes.SLIDE, store.stripSet)
    }

    @Test fun swipeViewsAndSmartViews() {
        val store = Store(ctx)
        val lib = store.loadLibrary()
        val f = lib.addFolder("Street nights"); store.saveLibrary(lib)
        val ids = store.viewItems(lib).map { it.id }
        assertEquals(LookTypes.VIEWS + (LookTypes.VIEW_FOLDER + f.id), ids.filter { it in LookTypes.VIEWS || it == LookTypes.VIEW_FOLDER + f.id })
        // Reorder and switch off for photo; video keeps its own list.
        store.setViewItems(listOf(StripViews.Item(LookTypes.VIEW_RECENT, true), StripViews.Item(LookTypes.VIEW_BASE, false)), video = false)
        val photo = store.viewItems(lib, video = false)
        assertEquals(LookTypes.VIEW_RECENT, photo.first().id); assertFalse(photo[1].on)
        assertTrue(store.viewItems(lib, video = true).all { it.on }); assertEquals(LookTypes.VIEW_TYPES, store.viewItems(lib, video = true).first().id)
        // A smart view joins the end, on; deleting it drops it.
        val sv = SmartView("s1", "Night colour", StripViews.SRC_ALL, LookTypes.ANY, LookTypes.TUNGSTEN, LookTypes.CHROMA_COLOUR)
        store.smartViews = listOf(sv)
        assertEquals(StripViews.Item(StripViews.SMART + "s1", true), store.viewItems(lib, video = false).last())
        val night = StripViews.smartLooks(lib, sv)
        assertTrue(night.isNotEmpty() && night.all { LookTypes.kind(it).tungsten && LookTypes.kind(it).type != LookTypes.BW })
        assertEquals("Night colour", StripViews.parseSmart(StripViews.serializeSmart(listOf(sv))).single().name)
        // 1.5.109: a smart view keeps its colour; entries saved before 1.5.109 (6 fields) get the default.
        val red = sv.copy(colour = StripViews.SMART_COLOURS[2])
        assertEquals(StripViews.SMART_COLOURS[2], StripViews.parseSmart(StripViews.serializeSmart(listOf(red))).single().colour)
        assertEquals(StripViews.SMART_COLOURS[2], StripViews.colour(StripViews.SMART + "s1", listOf(red)))
        assertEquals(StripViews.SMART_COLOURS[0], StripViews.colour(StripViews.SMART + "s1", StripViews.parseSmart("s1|Old|all|any|any|any")))
        // 1.5.132 (Tom): several values per filter: cine + slide, B&W only; an old "B" type means the B&W filter.
        val many = SmartView("s2", "", StripViews.SRC_ALL, LookTypes.CINE + "+" + LookTypes.SLIDE, LookTypes.ANY, LookTypes.CHROMA_BW)
        val got = StripViews.smartLooks(lib, many).map { it.recipe.base }.toSet()
        assertTrue(got.toString(), "doublex" in got && "trix" in got && got.all { it in BW_STOCKS })
        assertEquals(StripViews.smartLooks(lib, SmartView("s3", "", StripViews.SRC_ALL, LookTypes.BW, LookTypes.ANY, LookTypes.ANY)).map { it.id },
            StripViews.smartLooks(lib, SmartView("s3", "", StripViews.SRC_ALL, LookTypes.ANY, LookTypes.ANY, LookTypes.CHROMA_BW)).map { it.id })
        assertEquals(setOf(LookTypes.CINE, LookTypes.SLIDE), StripViews.multi(StripViews.parseSmart(StripViews.serializeSmart(listOf(many))).single().type))
        store.smartViews = emptyList()
        assertTrue(store.viewItems(lib, video = false).none { it.id.startsWith(StripViews.SMART) })
        // A deleted folder's view drops out.
        lib.deleteFolder(f.id)
        assertTrue(store.viewItems(lib).none { it.id == LookTypes.VIEW_FOLDER + f.id })
        assertEquals("Night", StripViews.autoName(lib, StripViews.SRC_ALL, LookTypes.ANY, LookTypes.TUNGSTEN, LookTypes.ANY))
    }

    /** 1.5.110 (Tom): holding a row's handle and dragging keeps moving it, past more than one place. */
    @Test fun reorderDragsPastSeveralRows() {
        val c = ApplicationProvider.getApplicationContext<Context>()
        val moves = ArrayList<Pair<Int, Int>>(); var dropped = 0
        val list = ReorderList(c, 0, { a, b -> moves += a to b }) { dropped++ }
        val rows = (0 until 5).map { n ->
            val handle = android.view.View(c)
            val row = android.widget.FrameLayout(c).apply { tag = n; addView(handle, android.widget.FrameLayout.LayoutParams(100, 100)) }
            list.addRow(row, handle); row
        }
        val root = android.widget.FrameLayout(c).apply { addView(list) }
        fun lay() { root.measure(android.view.View.MeasureSpec.makeMeasureSpec(400, android.view.View.MeasureSpec.EXACTLY), android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY)); root.layout(0, 0, 400, 1000) }
        lay()
        fun ev(a: Int, y: Float) = android.view.MotionEvent.obtain(0, 0, a, 50f, y, 0).also { root.dispatchTouchEvent(it); it.recycle(); lay() }
        ev(android.view.MotionEvent.ACTION_DOWN, 50f)
        var y = 50f
        repeat(40) { y += 10f; ev(android.view.MotionEvent.ACTION_MOVE, y) }
        assertEquals(0, dropped)
        ev(android.view.MotionEvent.ACTION_UP, y)
        assertEquals(listOf(0 to 1, 1 to 2, 2 to 3, 3 to 4), moves)
        assertEquals(4, list.indexOfChild(rows[0])); assertEquals(1, dropped)
        assertEquals(listOf(1, 2, 3, 4, 0), (0 until 5).map { list.getChildAt(it).tag })
    }

    /** Every look's canister on one sheet, grouped by type, to look at (build/filmstrip/canisters.png). */
    @Test fun canisterSheet() {
        val ls = all()
        val groups = LookTypes.RAIL.filter { it != LookTypes.BASE }.map { it to LookTypes.set(ls, it, LookTypes.ANY) } + (LookTypes.BASE to LookTypes.set(ls, LookTypes.BASE, LookTypes.ANY))
        val cols = 10; val cw = 150; val chh = 108; val lh = 40; val head = 44
        val rows = groups.sumOf { (it.second.size + cols - 1) / cols }
        val bmp = Bitmap.createBitmap(cols * cw + 20, rows * (chh + lh) + groups.size * head + 20, Bitmap.Config.ARGB_8888)
        val cv = Canvas(bmp); cv.drawColor(0xFF0F0807.toInt())
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF2E2DC.toInt(); textSize = 15f }
        val hp = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 24f; isFakeBoldText = true }
        var y = 10
        for ((set, list) in groups) {
            hp.color = LookTypes.colour(set); cv.drawText(LookTypes.longName(set) + "  (${list.size})", 12f, y + 30f, hp); y += head
            list.forEachIndexed { i, e ->
                val x = 10 + (i % cols) * cw; val yy = y + (i / cols) * (chh + lh)
                Canister.drawable(e).apply { setBounds(x + 4, yy, x + cw - 4, yy + chh); draw(cv) }
                val name = if (tp.measureText(e.name) > cw - 8) e.name.take(17) + "…" else e.name
                cv.drawText(name, x + 6f, yy + chh + 20f, tp)
            }
            y += ((list.size + cols - 1) / cols) * (chh + lh)
        }
        File("build/filmstrip").apply { mkdirs() }.resolve("canisters.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
