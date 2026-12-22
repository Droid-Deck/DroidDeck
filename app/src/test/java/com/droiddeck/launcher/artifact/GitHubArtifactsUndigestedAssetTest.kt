package com.droiddeck.launcher.artifact

import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GitHubArtifactsUndigestedAssetTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val key = "proton"
    private val builtIn = "droid-deck/droiddeck-proton"
    private val productionConnection = GitHubArtifacts.openConnection

    private class Response(url: URL, private val body: String) : HttpURLConnection(url) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = 200
        override fun getInputStream() = ByteArrayInputStream(body.toByteArray())
        override fun getContentLengthLong() = -1L
    }

    @After fun restoreTransport() {
        GitHubArtifacts.openConnection = productionConnection
    }

    private fun release() = JSONObject()
        .put("id", 5)
        .put("tag_name", "v1")
        .put("assets", JSONArray().put(JSONObject()
            .put("id", 9)
            .put("name", "DroidDeck-Proton-v1-aarch64.tar.xz")
            .put("size", 12)
            .put("browser_download_url",
                "https://github.com/$builtIn/releases/download/v1/DroidDeck-Proton-v1-aarch64.tar.xz")))

    private fun serve(source: RepositorySources.Source) {
        GitHubArtifacts.openConnection = { url ->
            Response(url, if (url.path.endsWith("/releases")) JSONArray().put(release()).toString()
                else JSONObject().put("id", 123).put("full_name", source.repository).toString())
        }
    }

    @Test fun builtInSourceCanCacheDigestlessAssetsOnlyWhenExplicitlyRequested() {
        val source = RepositorySources.list(app, key, listOf(builtIn)).single()
        serve(source)

        assertTrue(GitHubArtifacts.refreshReleases(app, key, listOf(builtIn), source).single().assets.isEmpty())
        val releases = GitHubArtifacts.refreshReleases(
            app, key, listOf(builtIn), source, includeUndigested = true,
        )

        assertEquals("", releases.single().assets.single().sha256)
        assertEquals("", GitHubArtifacts.cachedReleases(
            app, key, listOf(builtIn), source, includeUndigested = true,
        ).single().assets.single().sha256)
    }

    @Test fun customSourceCannotRequestDigestlessReleaseAssets() {
        val custom = RepositorySources.save(
            app, key, listOf(builtIn), RepositorySources.list(app, key, listOf(builtIn)) +
                RepositorySources.source("example/custom-proton"),
        ).last()
        serve(custom)

        assertTrue(runCatching {
            GitHubArtifacts.refreshReleases(
                app, key, listOf(builtIn), custom, includeUndigested = true,
            )
        }.isFailure)
    }

    @Test fun malformedDigestIsNotTreatedAsMissingBuiltInMetadata() {
        val source = RepositorySources.list(app, key, listOf(builtIn)).single()
        val malformed = release().also {
            it.getJSONArray("assets").getJSONObject(0).put("digest", "sha256:invalid")
        }
        serve(source)
        GitHubArtifacts.openConnection = { url ->
            Response(url, body = if (url.path.endsWith("/releases")) JSONArray().put(malformed).toString()
                else JSONObject().put("id", 123).put("full_name", source.repository).toString())
        }

        assertTrue(GitHubArtifacts.refreshReleases(
            app, key, listOf(builtIn), source, includeUndigested = true,
        ).single().assets.isEmpty())
    }
}
