package com.arcticlauncher.android.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateLogicTest {
    private val sha = "a".repeat(64)

    @Test fun installStatusRequiresTheActiveSession() {
        assertTrue(UpdateLogic.matchesInstallSession(42, 42))
        assertFalse(UpdateLogic.matchesInstallSession(42, 43))
        assertFalse(UpdateLogic.matchesInstallSession(42, -1))
        assertFalse(UpdateLogic.matchesInstallSession(-1, -1))
        assertFalse(UpdateLogic.matchesInstallSession(null, 42))
    }

    @Test fun versionCodeCompare() {
        assertTrue(UpdateLogic.isNewer(618, 617L))
        assertFalse(UpdateLogic.isNewer(617, 617L))
        assertFalse(UpdateLogic.isNewer(1, 617L))
    }

    @Test fun versionNameCompare() {
        assertTrue(UpdateLogic.compareVersionNames("0.10.0", "0.9.9") > 0)
        assertEquals(0, UpdateLogic.compareVersionNames("1.2", "1.2.0"))
        assertTrue(UpdateLogic.compareVersionNames("1.0.0-beta", "1.0.0") < 0)
        assertTrue(UpdateLogic.compareVersionNames("v0.6.17", "0.6.18") < 0)
    }

    @Test fun manifestValid() {
        val m = UpdateLogic.parseManifest("""{"versionCode":618,"versionName":"0.6.18","url":"https://x.test/a.apk","sha256":"${sha.uppercase()}","notes":"Fixes"}""")
        assertNotNull(m)
        assertEquals(618, m!!.versionCode)
        assertEquals("0.6.18", m.versionName)
        assertEquals(sha, m.sha256)
        assertEquals("Fixes", m.notes)
    }

    @Test fun manifestNotesOptional() {
        assertEquals("", UpdateLogic.parseManifest("""{"versionCode":2,"versionName":"2","url":"https://x/a","sha256":"$sha"}""")!!.notes)
    }

    @Test fun manifestMissingOrBadFields() {
        assertNull(UpdateLogic.parseManifest("""{"versionName":"1","url":"https://x/a","sha256":"$sha"}"""))
        assertNull(UpdateLogic.parseManifest("""{"versionCode":2,"url":"https://x/a","sha256":"$sha"}"""))
        assertNull(UpdateLogic.parseManifest("""{"versionCode":2,"versionName":"2","sha256":"$sha"}"""))
        assertNull(UpdateLogic.parseManifest("""{"versionCode":2,"versionName":"2","url":"https://x/a"}"""))
        assertNull(UpdateLogic.parseManifest("""{"versionCode":2,"versionName":"2","url":"https://x/a","sha256":"abc"}"""))
        assertNull(UpdateLogic.parseManifest("""{"versionCode":0,"versionName":"2","url":"https://x/a","sha256":"$sha"}"""))
    }

    @Test fun manifestRejectsHttp() {
        assertNull(UpdateLogic.parseManifest("""{"versionCode":2,"versionName":"2","url":"http://x/a","sha256":"$sha"}"""))
    }

    @Test fun manifestGarbage() {
        assertNull(UpdateLogic.parseManifest(""))
        assertNull(UpdateLogic.parseManifest("<html>404</html>"))
        assertNull(UpdateLogic.parseManifest("[1,2,3]"))
        assertNull(UpdateLogic.parseManifest("null"))
    }

    private fun release(tag: String, draft: Boolean = false, pre: Boolean = false, asset: String = "latest.json") =
        """{"tag_name":"$tag","draft":$draft,"prerelease":$pre,"assets":[{"name":"$asset","browser_download_url":"https://dl.test/$tag/$asset"}]}"""

    @Test fun pickNewestByTagPrefix() {
        val json = "[" + listOf(
            release("v0.9.0"), // desktop release, wrong prefix
            release("android-v0.6.17"),
            release("android-v0.6.18"),
            release("android-v0.6.9"),
        ).joinToString(",") + "]"
        val r = UpdateLogic.pickRelease(json)
        assertEquals("android-v0.6.18", r?.tag)
        assertEquals("https://dl.test/android-v0.6.18/latest.json", r?.manifestUrl)
    }

    @Test fun pickSkipsDraftPrereleaseAndMissingAsset() {
        val json = "[" + listOf(
            release("android-v9.0.0", draft = true),
            release("android-v8.0.0", pre = true),
            release("android-v7.0.0", asset = "other.json"),
            release("android-v0.6.1"),
        ).joinToString(",") + "]"
        assertEquals("android-v0.6.1", UpdateLogic.pickRelease(json)?.tag)
    }

    @Test fun pickNoneOrGarbage() {
        assertNull(UpdateLogic.pickRelease("[]"))
        assertNull(UpdateLogic.pickRelease("[" + release("v1.0.0") + "]"))
        assertNull(UpdateLogic.pickRelease("[" + release("android-vfoo") + "]"))
        assertNull(UpdateLogic.pickRelease("""{"message":"Not Found"}"""))
        assertNull(UpdateLogic.pickRelease("garbage"))
    }

    @Test fun pickRejectsHttpAsset() {
        val json = """[{"tag_name":"android-v1.0.0","assets":[{"name":"latest.json","browser_download_url":"http://x/latest.json"}]}]"""
        assertNull(UpdateLogic.pickRelease(json))
    }
}
