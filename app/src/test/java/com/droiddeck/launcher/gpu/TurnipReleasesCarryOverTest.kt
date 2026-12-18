package com.droiddeck.launcher.gpu

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.droiddeck.launcher.artifact.GitHubArtifacts
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class TurnipReleasesCarryOverTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val a644 = GpuInfo("Adreno 644", 644, GpuInfo.familyOf(true, 644), "", false)

    private fun asset(source: String, tag: String, name: String, pair: String, linux: Boolean = false, bundle: Boolean = false) =
        JSONObject().put("source", source).put("tag", tag).put("name", name).put("url", "https://example/$name").put("size", 1L)
            .put("linux", linux).put("label", "label").put("sha256", "0".repeat(64)).put("pair", pair).put("bundle", bundle)

    private val dd = asset("DroidDeck", "v0.4.0", "DD-Turnip-v0.4.0.zip", DriverPairs.ddTurnip("v0.4.0"), bundle = true)
    private fun banner(tag: String) = listOf(asset("Banners-Turnip", tag, "Turnip-$tag.zip", DriverPairs.BANNER),
        asset("Banners-Turnip", tag, "Turnip-$tag-Linux.zip", DriverPairs.BANNER, linux = true))

    private fun previous() = JSONObject().put("assets", JSONArray().put(dd).apply { banner("r5").forEach(::put) })
        .put("latest", JSONArray().put(JSONObject().put("source", "DroidDeck").put("tag", "v0.4.0"))
            .put(JSONObject().put("source", "Banners-Turnip").put("tag", "r5")))

    private val bannerRepo = "the412banner/banners-turnip"
    private val ddRepo = "droid-deck/drivers-ci"

    private fun refresh(
        previousCheck: JSONObject? = previous(),
        ddResponds: Boolean = true,
        malformedBanner: Boolean = false,
    ): TurnipReleases.Check {
        TurnipReleases.saveSources(context, TurnipReleases.sources(context).map {
            it.copy(hidden = it.repository != bannerRepo && it.repository != ddRepo)
        })
        context.getSharedPreferences("turnip_releases", Context.MODE_PRIVATE).edit()
            .putString("latest", previousCheck?.toString()).commit()
        val valid = JSONObject().put("id", 4).put("tag_name", "r6").put("assets", JSONArray().apply {
            listOf("Turnip-r6.zip", "Turnip-r6-Linux.zip").forEachIndexed { index, name ->
                put(JSONObject().put("id", 5 + index).put("name", name)
                    .put("browser_download_url", "https://github.com/$bannerRepo/releases/download/r6/$name")
                    .put("size", 1).put("digest", "sha256:" + "a".repeat(64)))
            }
        })
        val original = GitHubArtifacts.openConnection
        try {
            GitHubArtifacts.clearRateLimits()
            GitHubArtifacts.openConnection = { url ->
                val body = when (url.path) {
                    "/repos/$bannerRepo" -> JSONObject().put("id", 1).put("full_name", bannerRepo).toString()
                    "/repos/$ddRepo" -> JSONObject().put("id", 2).put("full_name", ddRepo).toString()
                    "/repositories/1/releases" -> JSONArray().put(valid).apply { if (malformedBanner) put(JSONObject()) }.toString()
                    "/repositories/2/releases" -> if (ddResponds) "[]" else null
                    else -> null
                }
                object : HttpURLConnection(url) {
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun getResponseCode() = if (body == null) 404 else 200
                    override fun getInputStream() = ByteArrayInputStream(body.orEmpty().toByteArray())
                }
            }
            return TurnipReleases.refresh(context)
        } finally {
            GitHubArtifacts.openConnection = original
            GitHubArtifacts.clearRateLimits()
        }
    }

    @Test fun aPartialRefreshDoesNotPublishAnIncompleteSource() {
        val check = refresh(malformedBanner = true)
        assertEquals(listOf(bannerRepo), check.failed)
        assertEquals(listOf("r5", "r5"), check.assets.map { it.tag })
        assertEquals(listOf("Banners-Turnip" to "r5"), check.latest)
        assertEquals(DriverPairs.DD_TURNIP, DriverPairs.recommendedKey(a644, DriverPairs.from(check)))
    }

    @Test fun aFailedSourceKeepsItsPreviousDriversAlongsideTheFreshOnes() {
        val check = refresh(ddResponds = false)
        assertEquals(listOf(ddRepo), check.failed)
        assertEquals(listOf("r6", "r6", "v0.4.0"), check.assets.map { it.tag })
        assertEquals(listOf("Banners-Turnip" to "r6", "DroidDeck" to "v0.4.0"), check.latest)
        assertEquals(DriverPairs.ddTurnip("v0.4.0"), DriverPairs.recommendedKey(a644, DriverPairs.from(check)))
    }

    @Test fun anEmptySuccessfulReplyDoesNotReviveOldVersionsOrChangeAuto() {
        val check = refresh()
        assertEquals(emptyList<String>(), check.failed)
        assertEquals(listOf("r6", "r6"), check.assets.map { it.tag })
        assertEquals(DriverPairs.DD_TURNIP, DriverPairs.recommendedKey(a644, DriverPairs.from(check)))
    }

    @Test fun aFailedSourceWithoutAPreviousCheckContributesNothing() {
        val check = refresh(previousCheck = null, ddResponds = false)
        assertEquals(listOf(ddRepo), check.failed)
        assertEquals(listOf("r6", "r6"), check.assets.map { it.tag })
        assertEquals(listOf("Banners-Turnip" to "r6"), check.latest)
    }
}
