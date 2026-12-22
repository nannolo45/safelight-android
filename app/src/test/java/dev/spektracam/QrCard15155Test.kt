package dev.spektracam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 1.5.155: links found inside any code, and the card with what can be done (pictures in build/qr/). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QrCard15155Test {
    private val ctx: Context get() = android.view.ContextThemeWrapper(ApplicationProvider.getApplicationContext(), R.style.Safelight)
    @After fun off() { Tr.useForTest(null) }

    private val json = """{"code":"made-up-1234","urls":["https://a1b2c3d4e5f6a7b8.long-subdomain-name.tunnel.example"]}"""

    @Test fun linksInsideText() {
        assertEquals(listOf("https://a1b2c3d4e5f6a7b8.long-subdomain-name.tunnel.example"), QrCodes.linksIn(json))
        assertEquals(listOf("https://example.com/a/b"), QrCodes.linksIn("""{"u":"https:\/\/example.com\/a\/b"}"""))
        assertEquals(listOf("https://example.com/a_(b)", "https://www.example.org"), QrCodes.linksIn("See (https://example.com/a_(b)), or www.example.org."))
        assertEquals(listOf("https://example.com"), QrCodes.linksIn("https://example.com https://example.com"))
        for (s in listOf("just words", "javascript:alert(1)", "https://", "me@www.example.com", "intent://x")) assertEquals(s, emptyList<String>(), QrCodes.linksIn(s))
    }

    @Test fun theActionsFitTheCode() {
        fun acts(s: String) = QrCodes.parse(s).acts.map { it.label to it.value }
        assertEquals(listOf("Copy link" to "https://example.com/x", "Open link" to "https://example.com/x"), acts("https://example.com/x"))
        assertEquals(listOf("Copy all", "Copy link", "Open link"), acts(json).map { it.first })
        assertEquals("a1b2c3d4e5f6a7b8.long-subdomain-name.tunnel.example", QrCodes.parse(json).title)
        assertEquals("evil.example", QrCodes.parse("Pay: https://bank.com@evil.example/login").title)
        assertEquals(listOf("Copy" to "just words"), acts("just words"))
        assertEquals(listOf("Copy" to "+3902123", "Call" to "tel:+3902123"), acts("tel:+3902123"))
        assertEquals(listOf("Copy password", "Connect"), acts("WIFI:T:WPA;S:Cafe;P:secret12;;").map { it.first })
        assertTrue(QrCodes.parse("WIFI:T:WPA;S:Cafe;P:secret12;;").acts[0].secret)
        assertEquals("old WEP can't be added", listOf("Copy password"), acts("WIFI:T:WEP;S:Cafe;P:abc;;").map { it.first })
        QrCodes.parse("https://example.com/a\nhttps://example.org/b").let { assertEquals(2, it.links.size); assertEquals(listOf("Copy all"), it.acts.map { a -> a.label }) }
    }

    private fun views(v: View): List<View> = listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()
    private fun lay(v: View, w: Int) { v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)); v.layout(0, 0, w, v.measuredHeight) }

    @Test fun buttonsReportTheirAction() {
        val done = ArrayList<QrCodes.Act>(); var closed = false
        val card = QrCard(ctx, QrCodes.parse(json), { done += it; true }, { closed = true })
        val t = views(card).filterIsInstance<TextView>()
        t.first { it.text == "Copy link" }.performClick(); t.first { it.text == "Open link" }.performClick()
        assertEquals(listOf(false, true), done.map { it.open }); assertTrue(done.all { it.value.startsWith("https://a1b2") })
        assertTrue(t.any { it.text.startsWith("Copied") })
        views(card).first { it.contentDescription == "Close" }.performClick(); assertTrue(closed)
    }

    @Test fun pictures() {
        val codes = listOf(json, "https://www.example.com/menu", "WIFI:T:WPA;S:Cafe Example;P:made-up-pass;;", "tel:+390000000",
            "https://example.com/a\nhttps://shop.example.org/b", "Just a few words of text")
        for (it in listOf(false, true)) {
            Tr.useForTest(if (it) File("src/main/assets/i18n/it.tsv").readText() else null)
            val cards = codes.map { c -> QrCard(ctx, QrCodes.parse(c), { true }, {}) } +
                QrCard(ctx, QrCodes.parse(json), { true }, {}).also { c -> views(c).first { v -> v is android.widget.LinearLayout && v !== c && v.hasOnClickListeners() }.performClick(); assertTrue(c.unfolded) }
            val w = 1080 - 72
            cards.forEach { c -> lay(c, w) }
            for (c in cards) for (v in views(c).filterIsInstance<TextView>().filter { v -> v.isClickable && v.layout != null }) assertEquals("${v.text} is cut", 0, v.layout.getEllipsisCount(0))
            val bmp = Bitmap.createBitmap(1080, cards.sumOf { c -> c.height + 48 } + 48, Bitmap.Config.ARGB_8888)
            val cv = Canvas(bmp); cv.drawColor(0xFF6A5A48.toInt()); cv.translate(36f, 48f)
            for (c in cards) { c.draw(cv); cv.translate(0f, c.height + 48f) }
            File("build/qr").apply { mkdirs() }.resolve(if (it) "cards-it.png" else "cards.png").outputStream().use { o -> bmp.compress(Bitmap.CompressFormat.PNG, 100, o) }
        }
    }
}
