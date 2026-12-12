package com.droiddeck.launcher.artifact

import android.content.Context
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
class GitHubArtifactsRejectedAssetsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val productionConnection = GitHubArtifacts.openConnection
    private val key = "proton-rejected-test"
    private val builtIn = "droid-deck/droiddeck-proton"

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

    @Test fun digestlessManifestPresenceSurvivesRefreshAndCacheWithoutBecomingSelectable() {
        val repository = "example/custom-proton"
        val source = RepositorySources.save(
            context, key, listOf(builtIn), RepositorySources.list(context, key, listOf(builtIn)) +
                RepositorySources.source(repository),
        ).last()
        val archiveName = "GE-Proton-v1-aarch64.tar.xz"
        val release = JSONObject().put("id", 10).put("tag_name", "v1").put("assets", JSONArray()
            .put(JSONObject().put("id", 11).put("name", archiveName).put("size", 100)
                .put("digest", "sha256:${"a".repeat(64)}")
                .put("browser_download_url", "https://github.com/$repository/releases/download/v1/$archiveName"))
            .put(JSONObject().put("id", 12).put("name", "droiddeck-proton.json").put("size", 100)
                .put("browser_download_url", "https://github.com/$repository/releases/download/v1/droiddeck-proton.json")))
        GitHubArtifacts.openConnection = { url ->
            Response(url, if (url.path.contains("/releases")) JSONArray().put(release).toString()
                else JSONObject().put("id", 42).put("full_name", repository).toString())
        }

        val refreshed = GitHubArtifacts.refreshReleases(context, key, listOf(builtIn), source).single()
        assertEquals(listOf(archiveName), refreshed.assets.map { it.name })
        assertEquals(setOf("droiddeck-proton.json"), refreshed.rejectedAssetNames)
        val cached = GitHubArtifacts.cachedReleases(context, key, listOf(builtIn), source).single()
        assertEquals(setOf("droiddeck-proton.json"), cached.rejectedAssetNames)
        assertTrue(cached.assets.none { it.name == "droiddeck-proton.json" })
    }
}
