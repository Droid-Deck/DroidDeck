package com.droiddeck.launcher.session

import com.droiddeck.launcher.artifact.GitHubArtifacts
import com.droiddeck.launcher.artifact.RepositorySources
import com.droiddeck.launcher.core.Hashes
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ProtonSha512VerificationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val productionConnection = GitHubArtifacts.openConnection
    private val repository = "droid-deck/droiddeck-proton"
    private val tool = ProtonExtras.tools.first { it.id == ProtonExtras.OWN }

    private class Response(url: URL, private val bytes: ByteArray) : HttpURLConnection(url) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = 200
        override fun getInputStream() = ByteArrayInputStream(bytes)
        override fun getContentLengthLong() = bytes.size.toLong()
    }

    @After fun restoreTransport() {
        GitHubArtifacts.openConnection = productionConnection
    }

    private fun asset(content: ByteArray, id: Long = 11): ProtonExtras.Asset {
        val name = "DroidDeck-Proton-v1-aarch64.tar.xz"
        val sidecarName = "DroidDeck-Proton-v1-aarch64.sha512sum"
        val checksumFile = Files.createTempFile("sha512", ".bin").toFile().apply { writeBytes(content) }
        val checksum = try { "${Hashes.sha512(checksumFile)}  $name\n" } finally { checksumFile.delete() }
        val source = RepositorySources.source(repository)
        return ProtonExtras.Asset(
            "v1", name, "https://github.com/$repository/releases/download/v1/$name",
            "https://github.com/$repository/releases/download/v1/$sidecarName", content.size.toLong(),
            sourceId = source.id, repository = repository, repositoryId = 123, releaseId = 10,
            assetId = id, checksumAsset = GitHubArtifacts.Asset(
                12, sidecarName, "https://github.com/$repository/releases/download/v1/$sidecarName",
                checksum.toByteArray().size.toLong(), "",
            ),
        ).also {
            GitHubArtifacts.openConnection = { url -> Response(url, checksum.toByteArray()) }
        }
    }

    @Test fun verifiedSha512ArchiveMaterializesStableSha256ForReceiptIdentity() {
        val content = "verified archive".toByteArray()
        val archive = Files.createTempFile("proton", ".tar").toFile().apply { writeBytes(content) }

        val (verified, problem) = ProtonExtras.verifyArchive(app, tool, asset(content), archive, null)

        assertNull(problem)
        assertEquals(Hashes.sha256(archive), verified?.sha256)
    }

    @Test fun sidecarMustNameTheExactArchive() {
        val content = "verified archive".toByteArray()
        val archive = Files.createTempFile("proton", ".tar").toFile().apply { writeBytes(content) }
        val asset = asset(content)
        val wrong = "${Hashes.sha512(archive)}  other.tar.xz\n".toByteArray()
        GitHubArtifacts.openConnection = { url -> Response(url, wrong) }

        val (verified, problem) = ProtonExtras.verifyArchive(app, tool,
            asset.copy(checksumAsset = asset.checksumAsset!!.copy(size = wrong.size.toLong())), archive, null)

        assertNull(verified)
        assertTrue(problem!!.isNotEmpty())
    }

    @Test fun throttledChecksumLookupKeepsTheArchiveUnverifiedAndReportsTheRateLimit() {
        val archive = Files.createTempFile("proton", ".tar").toFile().apply { writeText("pending") }
        val listed = asset(archive.readBytes())
        GitHubArtifacts.openConnection = { throw GitHubArtifacts.RateLimitException(Long.MAX_VALUE) }
        val (verified, problem) = ProtonExtras.verifyArchive(app, tool, listed, archive, null)
        assertNull(verified)
        assertEquals(app.getString(com.droiddeck.launcher.R.string.sources_github_rate_limited), problem)
    }

    @Test fun advertisedDigestOnChecksumFileMustAlsoMatch() {
        val content = "verified archive".toByteArray()
        val archive = Files.createTempFile("proton", ".tar").toFile().apply { writeBytes(content) }
        val listed = asset(content)
        val changed = listed.copy(checksumAsset = listed.checksumAsset!!.copy(sha256 = "0".repeat(64)))
        val (verified, problem) = ProtonExtras.verifyArchive(app, tool, changed, archive, null)
        assertNull(verified)
        assertTrue(problem!!.isNotEmpty())
    }

    @Test fun digestlessArchivePathsRemainDistinctBeforeVerification() {
        val directory = Files.createTempDirectory("proton-downloads").toFile()
        val first = asset("one".toByteArray(), id = 11)
        val second = first.copy(assetId = 12)

        assertNotEquals(ProtonExtras.archiveFile(directory, first), ProtonExtras.archiveFile(directory, second))
    }
}
