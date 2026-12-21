package dev.spektracam

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class Updater15133Test {
    @Test fun comparesVersionsNumerically() {
        assertTrue(Updater.isNewer("1.5.133", "1.5.132"))
        assertTrue(Updater.isNewer("android-1.5.140", "1.5.99"))
        assertTrue(Updater.isNewer("1.6", "1.5.200"))
        assertFalse(Updater.isNewer("1.5.132", "1.5.132"))
        assertFalse(Updater.isNewer("1.5.9", "1.5.10"))
        assertFalse(Updater.isNewer("android-", "1.5.1"))
    }

    @Test fun picksNewestAndroidReleaseWithApk() {
        val json = """[
          {"tag_name":"android-1.5.133","draft":false,"body":"a","published_at":"x","assets":[{"name":"Safelight-1.5.133.apk","url":"https://api/1","browser_download_url":"https://b/1","size":10}]},
          {"tag_name":"android-1.5.140","draft":true,"assets":[{"name":"Safelight-1.5.140.apk","url":"u","size":1}]},
          {"tag_name":"ios-2.0.0","draft":false,"assets":[{"name":"Safelight.ipa","url":"u","size":1}]},
          {"tag_name":"android-1.5.135","draft":false,"body":"notes","assets":[{"name":"Safelight-1.5.135-source.zip","url":"z","size":1},{"name":"Safelight-1.5.135.apk","url":"https://api/2","size":20}]},
          {"tag_name":"android-1.5.136","draft":false,"assets":[]}
        ]"""
        val r = Updater.newestFrom(json)!!
        assertEquals("1.5.135", r.version)
        assertEquals("https://api/2", r.assetApiUrl)
        assertEquals(20L, r.size)
        assertEquals("notes", r.notes)
        assertEquals(r.version, Updater.Release.fromJson(r.toJson()).version)
        assertNull(Updater.newestFrom("[]"))
    }

    @Test fun readsBranchManifest() {
        val m = """{"version":"1.5.134","versionCode":220,"notes":"n","size":99,"sha256":"AB","parts":["Safelight-1.5.134.apk.000","Safelight-1.5.134.apk.001"]}"""
        val r = Updater.fromManifest(m, "o/r")!!
        assertEquals("1.5.134", r.version)
        assertEquals(listOf("https://api.github.com/repos/o/r/contents/Safelight-1.5.134.apk.000?ref=apk", "https://api.github.com/repos/o/r/contents/Safelight-1.5.134.apk.001?ref=apk"), r.parts)
        assertEquals(r.parts, Updater.Release.fromJson(r.toJson()).parts)
        assertNull(Updater.fromManifest("""{"version":"1","parts":[]}""", "o/r"))
    }

    @Test fun whatsNewTakesBulletsWithoutHeading() {
        val notes = "Safelight 1.5.143\n\n- First thing.\n- Second thing.\n\nSome trailing text"
        assertEquals(listOf("First thing.", "Second thing."), Updater.whatsNew(notes))
        assertEquals(listOf("Plain line"), Updater.whatsNew("Safelight 2.0\nPlain line"))
        assertEquals(1, Updater.whatsNew("- a\n- b\n- c", max = 1).size)
    }
}
