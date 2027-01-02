package dev.spektracam

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 1.5.161 (Tom): steps an update adds to the walk are offered once by a notification, then walked through alone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WhatsNew15161Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = ctx.getSharedPreferences("spektracam", Context.MODE_PRIVATE)
    private val nm get() = ctx.getSystemService(NotificationManager::class.java)

    @Before fun clean() {
        prefs.edit().clear().commit()
        shadowOf(ctx as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun setUpDone() = prefs.edit().putInt("introSeen", IntroActivity.VERSION).commit()

    @Test fun earlierInstallGetsNewStepsOnce() {
        setUpDone()
        assertTrue("code ${WhatsNew.code(ctx)}", WhatsNew.code(ctx) >= 244)
        assertEquals(listOf("favourites", "standard", "settings:appearance", "phoneModes", "infrared", "developStrip", "look:Redscale 3900K", "grainZoom", "films15189", "labScans", "matchBrightness", "settings:battery", "twoFingers", "photoLab", "quickVideo", "gallery", "settings:computer"), WhatsNew.unseen(ctx))
        WhatsNew.maybeNotify(ctx)
        assertEquals(1, shadowOf(nm).allNotifications.size)
        val n = shadowOf(nm).allNotifications[0]
        assertEquals("New in Safelight", n.extras.getString("android.title"))
        assertEquals("17 new things to show you. Tap for a short tour.", n.extras.getString("android.text"))
        val tap = shadowOf(n.contentIntent).savedIntent
        assertTrue(tap.getBooleanExtra(WhatsNew.EXTRA, false))
        // Once per version.
        nm.cancelAll(); WhatsNew.maybeNotify(ctx)
        assertEquals(0, shadowOf(nm).allNotifications.size)
        // Shown steps are no longer new.
        WhatsNew.markSeen(ctx, "favourites")
        assertEquals(listOf("standard", "settings:appearance", "phoneModes", "infrared", "developStrip", "look:Redscale 3900K", "grainZoom", "films15189", "labScans", "matchBrightness", "settings:battery", "twoFingers", "photoLab", "quickVideo", "gallery", "settings:computer"), WhatsNew.unseen(ctx))
        WhatsNew.markSeen(ctx, "standard")
        WhatsNew.markSeen(ctx, "settings:appearance")
        WhatsNew.markSeen(ctx, "phoneModes")
        WhatsNew.markSeen(ctx, "infrared")
        WhatsNew.markSeen(ctx, "developStrip")
        WhatsNew.markSeen(ctx, "look:Redscale 3900K")
        WhatsNew.markSeen(ctx, "grainZoom")
        WhatsNew.markSeen(ctx, "films15189")
        WhatsNew.markSeen(ctx, "labScans")
        WhatsNew.markSeen(ctx, "matchBrightness")
        WhatsNew.markSeen(ctx, "settings:battery")
        WhatsNew.markSeen(ctx, "twoFingers")
        WhatsNew.markSeen(ctx, "photoLab")
        WhatsNew.markSeen(ctx, "quickVideo")
        WhatsNew.markSeen(ctx, "gallery")
        WhatsNew.markSeen(ctx, "settings:computer")
        assertTrue(WhatsNew.unseen(ctx).isEmpty())
    }

    @Test fun newInstallHasNothingNew() {
        assertTrue(IntroActivity.needed(ctx))
        WhatsNew.baseline(ctx) // the camera screen fixes it before setup
        WhatsNew.maybeNotify(ctx)
        setUpDone()
        assertTrue(WhatsNew.unseen(ctx).isEmpty())
        WhatsNew.maybeNotify(ctx)
        assertEquals(0, shadowOf(nm).allNotifications.size)
        assertFalse(WhatsNew.isNew(ctx, "favourites"))
    }

    @Test fun firstWalkStepsAreNeverNew() {
        setUpDone()
        assertFalse(WhatsNew.isNew(ctx, ""))
        assertFalse(WhatsNew.isNew(ctx, "settings:screen"))
        assertEquals(listOf("favourites", "standard", "settings:appearance", "phoneModes", "infrared", "developStrip", "look:Redscale 3900K", "grainZoom", "films15189", "labScans", "matchBrightness", "settings:battery", "twoFingers", "photoLab", "quickVideo", "gallery", "settings:computer"), WhatsNew.unseen(ctx))
    }

    @Test fun italianNotification() {
        setUpDone()
        Tr.useForTest(java.io.File("src/main/assets/i18n/it.tsv").readText())
        try {
            WhatsNew.maybeNotify(ctx)
            assertEquals("17 novità da mostrarti. Tocca per un breve giro.", shadowOf(nm).allNotifications[0].extras.getString("android.text"))
        } finally { Tr.useForTest(null) }
    }
}
