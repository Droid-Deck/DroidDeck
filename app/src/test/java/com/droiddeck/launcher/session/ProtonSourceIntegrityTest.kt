package com.droiddeck.launcher.session

import com.droiddeck.launcher.artifact.GitHubArtifacts
import com.droiddeck.launcher.artifact.RepositorySources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProtonSourceIntegrityTest {
    private val repository = "droid-deck/droiddeck-proton"
    private val tool = ProtonExtras.tools.first { it.id == ProtonExtras.OWN }
    private val sha = "a".repeat(64)

    private fun asset(id: Long, name: String, digest: String = "") = GitHubArtifacts.Asset(
        id, name, "https://github.com/$repository/releases/download/v1/$name", 100, digest,
    )

    private fun release(vararg assets: GitHubArtifacts.Asset) = GitHubArtifacts.Release(
        1, "v1", "v1", "", "2026-01-01T00:00:00Z", false, assets.toList(),
    )

    @Test fun verifiedSha256ArchiveWinsOverAlphabeticallyEarlierDigestlessFallback() {
        val source = RepositorySources.source(repository).copy(repositoryId = 42)
        val digestless = asset(1, "DroidDeck-Proton-a-aarch64.tar.xz")
        val sidecar = asset(2, "DroidDeck-Proton-a-aarch64.sha512sum")
        val verified = asset(3, "DroidDeck-Proton-z-aarch64.tar.xz", sha)

        val picked = ProtonExtras.pickAsset(tool.copy(sourceId = source.id), source,
            listOf(release(digestless, sidecar, verified)))!!

        assertEquals(verified.name, picked.name)
        assertEquals(sha, picked.sha256)
        assertNull(picked.sha512)
    }

    @Test fun builtInDigestlessArchiveUsesItsExactSameReleaseSha512Sidecar() {
        val source = RepositorySources.source(repository).copy(repositoryId = 42)
        val archive = asset(1, "DroidDeck-Proton-v1-aarch64.tar.xz")
        val wrong = asset(2, "DroidDeck-Proton-other-aarch64.sha512sum")
        val checksum = asset(3, "DroidDeck-Proton-v1-aarch64.sha512sum")

        val picked = ProtonExtras.pickAsset(tool.copy(sourceId = source.id), source,
            listOf(release(archive, wrong, checksum)))!!

        assertEquals(archive.name, picked.name)
        assertEquals(checksum.url, picked.sha512)
        assertNull(picked.sha256)
    }

    @Test fun customSourceNeverUsesDigestlessArchiveFallback() {
        val repository = "example/custom-proton"
        val source = RepositorySources.source(repository).copy(repositoryId = 42)
        fun customAsset(id: Long, name: String) = GitHubArtifacts.Asset(
            id, name, "https://github.com/$repository/releases/download/v1/$name", 100, "",
        )
        val archive = customAsset(1, "DroidDeck-Proton-v1-aarch64.tar.xz")
        val checksum = customAsset(2, "DroidDeck-Proton-v1-aarch64.sha512sum")

        assertNull(ProtonExtras.pickAsset(tool.copy(sourceId = source.id, repo = repository), source,
            listOf(GitHubArtifacts.Release(1, "v1", "v1", "", "", false, listOf(archive, checksum)))))
    }
}
