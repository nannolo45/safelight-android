package dev.spektracam

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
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

/** 1.5.184 (Tom): the Look tiles choice is the first thing in Settings › Looks & Lab › Library. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w392dp-h872dp-xxhdpi", sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LookTilesTop15184Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> {
        out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out
    }

    @Test fun lookTilesComeBeforeTheSearchBox() {
        ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE).edit().clear().putBoolean("introSeen", true).commit()
        val a = Robolectric.buildActivity(SettingsActivity::class.java, Intent(ctx, SettingsActivity::class.java)
            .putExtra(SettingsActivity.EXTRA_SECTION, "looks").putExtra(SettingsActivity.EXTRA_GROUP, "library")).setup().get()
        repeat(20) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(50) }
        val root = a.window.decorView
        val views = all(root)
        val tiles = views.indexOfFirst { (it as? TextView)?.text?.toString().equals("Look tiles", true) }
        val canister = views.indexOfFirst { it.contentDescription == "Film canister" }
        val search = views.indexOfFirst { it is EditText && it.hint == "Search looks or film stocks" }
        assertTrue("$tiles $canister $search", tiles in 0 until canister && canister < search)
        assertEquals(1, views.count { it.contentDescription == "Film canister" })
        views[canister].performClick()
        assertEquals("canister", Store(ctx).lookTiles)
        val bmp = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        File("build/looktiles").apply { mkdirs() }.resolve("library.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
