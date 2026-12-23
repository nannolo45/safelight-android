package dev.spektracam

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** 1.5.134: the walk over the shoot screen, on a stand-in screen with a top bar, a picture and a shutter row. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShootTour15134Test {
    private fun idle(ms: Long = 400) = shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ms))

    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> {
        out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out
    }
    private fun shown(root: View) = all(root).filter { it.isShown }.filterIsInstance<TextView>().map { it.text.toString() }

    private fun draw(root: View, png: String) {
        val w = 1080; val h = 2400
        // Lay out at the picture's size, let the card place itself for it, then lay out again.
        repeat(3) {
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, w, h)
            if (it < 2) idle(50)
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        File("build/tour").apply { mkdirs() }.resolve(png).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun click(root: View, t: String) {
        all(root).filterIsInstance<TextView>().first { it.text.toString() == t && it.isShown }.performClick(); idle()
    }

    @Test fun walksTheStepsAndPassesOverMissingControls() {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val screen = FrameLayout(a).apply { setBackgroundColor(0xFF111111.toInt()) }
        val picture = View(a).apply { setBackgroundColor(0xFF6E7F8C.toInt()) }
        screen.addView(picture, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(a, 560f), Gravity.TOP).apply { topMargin = Ui.dp(a, 70f) })
        val bar = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(Ui.dp(a, 16f), 0, Ui.dp(a, 16f), 0) }
        bar.addView(TextView(a).apply { text = "Portra 400"; textSize = 16f; setTextColor(0xFFFFFFFF.toInt()) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        for (n in listOf("1×", "⟲", "⚙")) bar.addView(TextView(a).apply { text = n; textSize = 18f; setTextColor(0xFFFFFFFF.toInt()); setPadding(Ui.dp(a, 12f), 0, Ui.dp(a, 12f), 0) })
        screen.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(a, 56f), Gravity.TOP))
        val shutter = View(a).apply { background = Ui.rounded(0xFFFFFFFF.toInt(), Ui.dp(a, 36f).toFloat()) }
        screen.addView(shutter, FrameLayout.LayoutParams(Ui.dp(a, 72f), Ui.dp(a, 72f), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = Ui.dp(a, 40f) })
        val hidden = View(a).apply { visibility = View.GONE }
        screen.addView(hidden)
        a.setContentView(screen)
        idle()

        var ended = false
        var opened = 0; var left = 0
        val steps = listOf(
            ShootTour.Step("Your camera", "A short walk around the shoot screen, with your own controls. Tap Next, or leave at any step."),
            ShootTour.Step("At the top", "1×: tap for the next lens, hold to pick one.\nFlip: front or back camera.\nThe gear: Settings.", target = { bar },
                next = "Open the looks", onNext = { opened++ }, onLeave = { left++ }),
            ShootTour.Step("Not on this screen", "never shown", target = { hidden }),
            ShootTour.Step("Swipes on the view", "Swipe on the picture to open a menu.", target = { picture }, gestures = listOf(
                ShootTour.Gesture('u', 1, "Swipe up: Quick menu"), ShootTour.Gesture('r', 2, "Two fingers sideways: Flip camera"))),
            ShootTour.Step("The shutter", "Takes the photo. The volume keys take one too.", target = { shutter }),
            ShootTour.Step("That's it", "Setup and this walk are in Settings › App whenever you want them again.", next = "Start shooting"),
        )
        // Still pictures: no animation, so each finger is drawn where its gesture starts.
        android.animation.ValueAnimator::class.java.getMethod("setDurationScale", Float::class.javaPrimitiveType).invoke(null, 0f)
        val tour = ShootTour(a, steps) { ended = true }
        tour.start(screen)
        val root = a.window.decorView
        draw(root, "0-intro.png")
        assertTrue(shown(root).toString(), "Your camera" in shown(root) && "SHOW ME AROUND  ·  1 / 6" in shown(root))
        click(root, "Next"); draw(root, "1-top.png")
        assertEquals(1, tour.step)
        click(root, "Open the looks")
        assertEquals("the step's own button ran", 1, opened)
        assertEquals("left the step", 1, left)
        assertEquals("the hidden control is passed over", 3, tour.step)
        draw(root, "2-swipes.png")
        assertTrue(shown(root).toString(), shown(root).any { it.startsWith("Swipe up: Quick menu") })
        click(root, "Back"); assertEquals("back passes over it too", 1, tour.step)
        click(root, "Open the looks"); click(root, "Next")
        draw(root, "3-shutter.png")
        assertEquals(4, tour.step)
        click(root, "Next"); draw(root, "4-end.png")
        assertTrue("Start shooting" in shown(root))
        click(root, "Start shooting")
        assertTrue(ended)
        assertFalse(all(root).any { it is ShootTour })
    }

    /** 1.5.168 (Tom: "a bit too wall of text", "more visual clues"): a short list with pictures under the body. */
    @Test fun listStepShowsPicturesAndNames() {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val screen = FrameLayout(a).apply { setBackgroundColor(0xFF111111.toInt()) }
        a.setContentView(screen); idle()
        val store = Store(a); store.seedBundledPacks(); val lib = store.loadLibrary()
        val looks = listOf("film:portra400", "film:kodachrome64").map { lib.byId(it)!! }
        val rows = looks.map { ShootTour.Row(Canister.drawable(it), it.name, "A few words.") } +
            ShootTour.Row(androidx.core.content.ContextCompat.getDrawable(a, R.drawable.ic_cr_nd), "Live ND", "Long exposures in daylight.", iconPad = 5f)
        android.animation.ValueAnimator::class.java.getMethod("setDurationScale", Float::class.javaPrimitiveType).invoke(null, 0f)
        ShootTour(a, listOf(ShootTour.Step("Starting favourites", "One of each kind:", rows = rows), ShootTour.Step("Plain", "No list."))) {}.start(screen)
        val root = a.window.decorView
        draw(root, "5-list.png")
        assertTrue(shown(root).toString(), shown(root).containsAll(looks.map { it.name } + listOf("A few words.", "Live ND")))
        assertEquals(3, all(root).filterIsInstance<android.widget.ImageView>().count { it.isShown && it.drawable != null })
        click(root, "Next")
        assertFalse("the list goes with its step", shown(root).contains("Live ND"))
    }

    @Test fun skipEndsAtOnce() {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val screen = FrameLayout(a); a.setContentView(screen); idle()
        var ended = false; var left = 0
        val target = View(a); screen.addView(target, FrameLayout.LayoutParams(200, 200))
        val tour = ShootTour(a, listOf(ShootTour.Step("One", "x", target = { target }, onLeave = { left++ }), ShootTour.Step("Two", "y"))) { ended = true }
        tour.start(screen); idle()
        click(a.window.decorView, "End tour")
        assertTrue(ended); assertEquals("what the step opened is closed", 1, left)
    }

    /** 1.5.135: parts, each skippable on its own. */
    @Test fun skipThisPartJumpsToTheNextPart() {
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        val screen = FrameLayout(a); a.setContentView(screen); idle()
        var left = 0
        val steps = listOf(
            ShootTour.Step("Hello", "x"),
            ShootTour.Step("A1", "x", part = "Alpha", onLeave = { left++ }), ShootTour.Step("A2", "x", part = "Alpha"),
            ShootTour.Step("B1", "x", part = "Beta"), ShootTour.Step("B2", "x", part = "Beta"),
            ShootTour.Step("C1", "x", part = "Gamma"),
        )
        var ended = false
        val tour = ShootTour(a, steps) { ended = true }
        tour.start(screen); idle()
        val root = a.window.decorView
        click(root, "Next")
        assertTrue(shown(root).toString(), "ALPHA  ·  1 / 2" in shown(root))
        click(root, "Skip this part")
        assertEquals("B1", steps[tour.step].title); assertEquals(1, left)
        click(root, "Next"); assertTrue("BETA  ·  2 / 2" in shown(root))
        click(root, "Skip this part"); assertEquals("C1", steps[tour.step].title)
        click(root, "Done"); assertTrue(ended)
    }
}
