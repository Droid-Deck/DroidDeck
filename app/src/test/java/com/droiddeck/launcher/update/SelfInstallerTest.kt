package com.droiddeck.launcher.update

import androidx.test.core.app.ApplicationProvider
import com.droiddeck.launcher.core.Hashes
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SelfInstallerTest {
    @Test
    fun cachedValidApkIsReusedAndOldFilesArePruned() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val payload = "verified-apk-bytes".toByteArray()
        val cached = File(dir, "droiddeck-1.0.apk").apply { writeBytes(payload) }
        val resumeMarker = File(dir, "droiddeck-1.0.apk.resume.properties").apply { writeText("etag=abc\n") }
        val stale = File(dir, "droiddeck-0.9.apk").apply { writeText("old") }
        val apk = AppUpdates.Apk(
            name = cached.name,
            url = "http://127.0.0.1:1/should-not-be-fetched.apk",
            size = payload.size.toLong(),
            sha256 = Hashes.sha256(cached),
            packageName = context.packageName,
            versionCode = 1,
            signerSha256 = "unused",
        )
        val reported = ArrayList<Int>()
        var validated = false

        val result = SelfInstaller.download(context, apk, reported::add) { _, file, _ ->
            validated = (file == cached)
        }

        assertEquals(cached, result)
        assertTrue(validated)
        assertEquals(listOf(100), reported)
        assertFalse(stale.exists())
        assertTrue(resumeMarker.exists())
    }
}
