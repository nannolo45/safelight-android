package dev.spektracam
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h800dp-xxhdpi", sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
/** 1.5.166 (Tom: fields filled solid red): Settings text fields keep their own surface; the accent only marks the cursor. */
class Fields166Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private fun all(v: View, out: MutableList<View> = ArrayList()): List<View> { out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out }
    @Test fun fieldsKeepTheirSurface() {
        for ((th, mode) in listOf("m6" to "dark", "fm2" to "light")) {
        ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE).edit().clear().putInt("introSeen", IntroActivity.VERSION).putString("theme", th).putString("themeMode", mode).commit()
        for (sec in listOf("home", "more")) {
            val i = Intent(ctx, SettingsActivity::class.java); if (sec != "home") i.putExtra(SettingsActivity.EXTRA_SECTION, sec).putExtra(SettingsActivity.EXTRA_GROUP, "updates")
            val c = Robolectric.buildActivity(SettingsActivity::class.java, i).setup()
            shadowOf(Looper.getMainLooper()).idle()
            val root = c.get().window.decorView
            repeat(2) { root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY)); root.layout(0,0,1080,2400); shadowOf(Looper.getMainLooper()).idle() }
            for (e in all(root).filterIsInstance<android.widget.EditText>()) org.junit.Assert.assertNull("$th $sec", e.backgroundTintList)
            all(root).filterIsInstance<android.widget.EditText>().lastOrNull()?.let { e -> all(root).filterIsInstance<android.widget.ScrollView>().firstOrNull()?.scrollTo(0, maxOf(0, e.top - 600)) }
            val bmp = android.graphics.Bitmap.createBitmap(1080, 2400, android.graphics.Bitmap.Config.ARGB_8888)
            root.draw(android.graphics.Canvas(bmp))
            java.io.File("build/fld").mkdirs(); java.io.FileOutputStream("build/fld/$th-$sec.png").use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            c.pause().stop().destroy()
        }}
    }
}
