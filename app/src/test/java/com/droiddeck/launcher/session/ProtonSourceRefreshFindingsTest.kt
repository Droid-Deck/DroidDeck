package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.artifact.GitHubArtifacts
import com.droiddeck.launcher.artifact.RepositorySources
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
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

    @Test fun builtInLookupStopsAtTheFirstUsablePageWithoutPublishingAPartialCatalogOrPruningSiblings() {
        val tool = ProtonExtras.tools.single { it.id == ProtonExtras.OWN }
        val source = ProtonExtras.sources(context).single { it.repository == tool.repo }
        val builtIns = ProtonExtras.sourceBuiltIns()
        val sibling = File(context.filesDir, "proton-downloads/${"b".repeat(64)}-${source.id}.tar")
        sibling.parentFile!!.mkdirs()
        sibling.writeText("reusable sibling")
        fun release(id: Int, tag: String, arch: String): JSONObject {
            val name = "DroidDeck-Proton-$tag-$arch.tar.xz"
            val asset = JSONObject().put("name", name).put("size", 42).put("id", id)
                .put("digest", "sha256:${"a".repeat(64)}")
                .put("browser_download_url", GitHubArtifacts.releaseAssetUrl(tool.repo, tag, name))
            return JSONObject().put("id", id).put("tag_name", tag).put("assets", JSONArray().put(asset))
        }
        val probes = mutableListOf<Int>()
        val first = JSONArray().apply { repeat(30) { put(release(it + 1, "v$it", "x86_64")) } }
        val second = JSONArray().put(release(31, "later", "aarch64"))
        var pageTwoAvailable = true
        val production = GitHubArtifacts.openConnection
        try {
            GitHubArtifacts.clearRateLimits()
            GitHubArtifacts.openConnection = { url ->
                val bytes = when (url.path) {
                    "/repos/${source.repository}" -> JSONObject().put("id", 42).put("full_name", source.repository).toString()
                    "/repositories/42/releases" -> {
                        val page = url.query.substringAfter("&page=").toInt()
                        probes.add(page)
                        if (page != 1 && !pageTwoAvailable) throw IOException("later page unavailable")
                        if (page == 1) first.toString() else second.toString()
                    }
                    else -> error("Unexpected request: $url")
                }.toByteArray()
                object : HttpURLConnection(url) {
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun getResponseCode() = 200
                    override fun getInputStream() = ByteArrayInputStream(bytes)
                }
            }
            val full = GitHubArtifacts.refreshReleases(context, ProtonExtras.SOURCE_SCOPE, builtIns, source)
            assertEquals(31, full.size)
            probes.clear()
            assertEquals("later", ProtonExtras.findLatestAsset(context, tool)?.tag)
            assertEquals(listOf(1, 2), probes)

            first.put(0, release(32, "first", "aarch64"))
            pageTwoAvailable = false
            probes.clear()
            val asset = requireNotNull(ProtonExtras.findLatestAsset(context, tool))
            assertEquals("first", asset.tag)
            assertEquals(42L, asset.repositoryId)
            assertEquals("a".repeat(64), asset.sha256)
            assertEquals(listOf(1), probes)
            assertEquals(full, GitHubArtifacts.cachedReleases(context, ProtonExtras.SOURCE_SCOPE, builtIns, source))
            assertTrue(sibling.isFile)
        } finally {
            GitHubArtifacts.openConnection = production
            GitHubArtifacts.clearRateLimits()
        }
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
