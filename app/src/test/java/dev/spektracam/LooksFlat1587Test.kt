package dev.spektracam

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 1.5.87 (Tom): 1.5.90: no subfolders unless asked for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LooksFlat1587Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    @Test fun foldersOffByDefault() {
        val s = Store(ctx)
        ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE).edit().remove("looksSubfolders").apply()
        assertFalse(s.looksSubfolders)
        s.looksSubfolders = true; assertTrue(Store(ctx).looksSubfolders)
        s.looksSubfolders = false
    }
}
