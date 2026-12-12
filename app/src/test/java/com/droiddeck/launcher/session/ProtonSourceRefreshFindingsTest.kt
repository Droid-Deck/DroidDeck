package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.artifact.GitHubArtifacts
import com.droiddeck.launcher.artifact.RepositorySources
import java.io.File
import java.io.IOException
import java.net.URI
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ProtonSourceRefreshFindingsTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test fun sourceQualifiedCleanupKeepsReusableArchiveAndClearsSupersededResumeState() {
        val downloads = temporary.newFolder("downloads")
        val source = RepositorySources.source("droid-deck/droiddeck-proton").copy(repositoryId = 42)
        fun archive(identity: Char) = File(downloads, "${identity.toString().repeat(64)}-${source.id}.tar")
        val keep = archive('1').apply { writeText("reusable") }
        val stale = archive('2').apply { writeText("partial") }
        File(stale.path + ".resume.properties").writeText("etag")
        val validatorOnly = File(archive('3').path + ".resume.properties").apply { writeText("etag") }
        val otherSource = File(downloads, "${"4".repeat(64)}-${"b".repeat(64)}.tar").apply { writeText("other") }
        val sibling = archive('5').apply { writeText("reusable sibling") }
        val release = GitHubArtifacts.Release(
            10, "v2", "v2", "", "", false, listOf(
                GitHubArtifacts.Asset(11, "DroidDeck-Proton-v2-aarch64.tar.xz", "", 1, "1".repeat(64)),
                GitHubArtifacts.Asset(12, "DroidDeck-Proton-v2-x86_64.tar.xz", "", 1, "5".repeat(64)),
            ),
        )
        val reusable = ProtonExtras.reusableArchives(downloads, source, listOf(release))
        assertTrue(keep in reusable)
        assertTrue(sibling in reusable)

        ProtonExtras.expireSourceArchives(downloads, source.id, reusable)

        assertTrue(keep.isFile)
        assertFalse(stale.exists())
        assertFalse(File(stale.path + ".resume.properties").exists())
        assertFalse(validatorOnly.exists())
        assertTrue(otherSource.isFile)
        assertTrue(sibling.isFile)
    }

    @Test fun invalidManifestSidecarBlocksFilenameFallbackAndManifestRefresh() {
        val source = RepositorySources.source("example/custom-proton").copy(repositoryId = 42)
        val archive = GitHubArtifacts.Asset(
            1, "GE-Proton-v1-aarch64.tar.xz", "https://example/archive", 100, "a".repeat(64),
        )
        val release = GitHubArtifacts.Release(
            2, "v1", "v1", "", "", false, listOf(archive), setOf("droiddeck-proton.json"),
        )
        val base = ProtonExtras.tools.first { it.id == "ge" }
        val tool = base.copy(repo = source.repository, sourceId = source.id)

        assertNull(ProtonExtras.pickAsset(tool, source, listOf(release)))
        assertTrue(ProtonExtras.pickAsset(tool, source, listOf(release.copy(rejectedAssetNames = emptySet()))) != null)
        assertTrue(runCatching {
            ProtonExtras.pickManifest(context, tool.copy(baseId = "manifest"), source, listOf(release))
        }.isFailure)
    }

    @Test fun inconclusiveTagProbeKeepsBuildButConfirmedAbsenceRemovesIt() {
        var asked: URI? = null
        assertFalse(ProtonExtras.releaseGone(42, "v1") { uri ->
            asked = uri
            throw IOException("timeout")
        })
        assertTrue(asked.toString().contains("/repositories/42/releases/tags/v1"))
        assertTrue(ProtonExtras.releaseGone(42, "v1") { throw GitHubArtifacts.HttpException(404) })
        assertTrue(ProtonExtras.releaseGone(42, "v1") { throw GitHubArtifacts.HttpException(410) })
        assertFalse(ProtonExtras.releaseGone(42, "v1") { throw GitHubArtifacts.HttpException(500) })
    }
}
