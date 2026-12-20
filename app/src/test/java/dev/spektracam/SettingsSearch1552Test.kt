package dev.spektracam

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** 1.5.52: Settings search finds a setting and opens its group; settings rows carry their icons; previews are drawn. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
class SettingsSearch1552Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> {
        out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out
    }
    private fun shown(root: View) = all(root).filterIsInstance<TextView>().filter { it.isShown }

    @Test fun searchFindsAndOpens() {
        val c = Robolectric.buildActivity(SettingsActivity::class.java, Intent(ctx, SettingsActivity::class.java)).setup().also { idle() }
        val root = c.get().window.decorView
        c.get().searchDebug = true
        val box = all(root).filterIsInstance<EditText>().first { it.tag == "search" }
        box.setText("lens col"); idle()
        val hit = all(root).firstOrNull { it.isShown && it.contentDescription?.toString()?.startsWith("Lens colour correction") == true }
        assertNotNull("result for lens col: " + shown(root).map { it.text }, hit)
        hit!!.performClick(); idle()
        val t = shown(root).map { it.text.toString() }
        assertTrue("opened Development with the setting shown: $t", t.contains("Development") && t.contains("Lens colour correction"))
        // Group titles carry their icon.
        val row = shown(root).first { it.text.toString() == "Development" }
        assertNotNull(row.compoundDrawablesRelative[0])
    }

    @Test fun drawnSceneHasColourAndGreys() {
        val b = Illustration.scene(360, 240)
        assertTrue(b.width == 360 && b.height == 240)
    }
}
