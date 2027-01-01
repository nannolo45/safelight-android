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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File

/** 1.5.101: the Develop page's Photos side opens, shows its controls, and is translated. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DevelopPhotos15101Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private val tsv = File("src/main/assets/i18n/it.tsv").readLines().filter { '\t' in it }.map { it.substringBefore('\t') }.toSet()

    @After fun off() { Tr.useForTest(null) }

    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> {
        out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out
    }

    private fun draw(root: View, png: String) {
        val w = 1080; val h = 2400
        repeat(2) {
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, w, h)
            Tr.walk(root)
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        File("build/develop").apply { mkdirs() }.resolve(png).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        idle()
    }

    private fun texts(root: View) = all(root).filterIsInstance<TextView>().map { it.text.toString() }

    @Test fun opensWithControls() {
        val a = Robolectric.buildActivity(DevelopPhotosActivity::class.java).setup().get()
        idle()
        val root = a.findViewById<View>(android.R.id.content)
        draw(root, "photos-en.png")
        val t = texts(root)
        for (s in listOf("Lab", "To develop", "Developed", "Videos")) assertTrue("$s in $t", s in t)
        assertTrue(t.any { it.startsWith("Look") && it.endsWith("▾") })
        assertTrue(t.any { it.startsWith("White balance") && "As shot" in it })
        assertTrue(t.toString(), "Develop" in t || t.any { it.startsWith("Develop") && "photo" in it })
    }

    @Test fun newTextIsTranslated() {
        for (s in listOf("Videos", "As shot", "Search looks", "Select all", "Develop {0} photos", "Develop 1 photo", "Develop RAW photos",
            "RAW photos · tick to develop several", "RAW photos and videos with any look", "No RAW photos yet", "Developing {0} of {1}"))
            assertTrue("it.tsv lacks '$s'", s in tsv)
        Tr.useForTest(File("src/main/assets/i18n/it.tsv").readText())
        org.junit.Assert.assertEquals("Video", Tr.t("Videos"))
        org.junit.Assert.assertEquals("Sviluppa 3 foto", Tr.t("Develop {0} photos").replace("{0}", "3"))
        org.junit.Assert.assertEquals("Come scattata", Tr.t("As shot"))
    }
}
