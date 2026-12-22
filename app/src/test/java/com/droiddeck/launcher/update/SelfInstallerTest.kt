package com.droiddeck.launcher.update

import com.droiddeck.launcher.BuildConfig
import com.droiddeck.launcher.artifact.RepositorySources
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SelfInstallerTest {
    @Test
    fun updatePathUsesDigestInsteadOfRemoteFilename() {
        val context = RuntimeEnvironment.getApplication()
        val digest = "a".repeat(64)
        val apk = AppUpdates.Apk(
            "../../outside.apk", "https://github.com/o/r/releases/download/t/outside.apk", 1,
            digest, context.packageName, 1, BuildConfig.RELEASE_SIGNER,
        )
        val target = SelfInstaller.updateFile(context, apk)
        assertEquals("$digest.apk", target.name)
        assertEquals("updates", target.parentFile!!.name)
        assertEquals(context.cacheDir.canonicalFile, target.parentFile!!.parentFile!!.canonicalFile)
    }

    @Test
    fun signerRotationMustBeSameSignerOrForwardLineage() {
        val old = SelfInstaller.VerifiedIdentity(setOf("old"), emptySet())
        val rotated = SelfInstaller.VerifiedIdentity(setOf("new"), setOf("old", "new"))
        val attackerWithCommonAncestor = SelfInstaller.VerifiedIdentity(setOf("attacker"), setOf("ancestor", "attacker"))
        val installedWithAncestor = SelfInstaller.VerifiedIdentity(setOf("old"), setOf("ancestor", "old"))
        assertTrue(SelfInstaller.compatibleUpdate(old, old))
        assertTrue(SelfInstaller.compatibleUpdate(old, rotated))
        assertFalse(SelfInstaller.compatibleUpdate(rotated, old))
        assertFalse(SelfInstaller.compatibleUpdate(installedWithAncestor, attackerWithCommonAncestor))
    }

    @Test
    fun sdkTargetedRotationChecksTheDeviceAndPublisherIndependently() {
        val original = SelfInstaller.VerifiedIdentity(setOf("original"), emptySet())
        val rotated = SelfInstaller.VerifiedIdentity(setOf("rotated"), setOf("original", "rotated"))
        for (sdk in listOf(26, 28, 32, 33, 34)) {
            val checks = mutableListOf<Pair<Int, Int?>>()
            val identities = SelfInstaller.verifiedIdentities(sdk) { min, max ->
                checks.add(min to max)
                if (max == null || max >= 33) rotated else original
            }
            assertEquals(listOf(sdk to sdk, maxOf(28, sdk) to null), checks)
            assertEquals(if (sdk < 33) original else rotated, identities.device)
            assertEquals(rotated, identities.producer)
            assertFalse(SelfInstaller.compatibleUpdate(identities.producer, original))
        }
    }

    @Test
    fun cachedValidApkIsReusedAndOldFilesArePruned() {
        val context = RuntimeEnvironment.getApplication()
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val payload = "verified-apk-bytes".toByteArray()
        val stale = File(dir, "droiddeck-1.0.apk").apply { writeText("old") }
        val apk = AppUpdates.Apk(
            name = stale.name,
            url = "http://127.0.0.1:1/should-not-be-fetched.apk",
            size = payload.size.toLong(),
            sha256 = RepositorySources.sha256(payload),
            packageName = context.packageName,
            versionCode = 1,
            signerSha256 = "unused",
        )
        val cached = SelfInstaller.updateFile(context, apk).apply { writeBytes(payload) }
        val resumeMarker = File(cached.path + ".resume.properties").apply { writeText("etag=abc\n") }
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
