package com.droiddeck.launcher.gpu

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class TurnipReleasesWebFallbackTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val a829 = GpuInfo("Adreno 829", 829, GpuInfo.familyOf(true, 829), "", false)
    private val a750 = GpuInfo("Adreno 750", 750, GpuInfo.familyOf(true, 750), "", false)
    private val sha = "ac66eb32bcb1ebed5269b5970d9780235468f3192271c5b00e118f34886f2ea2"
    private val tag = "DD-Turnip-v1.6.0"
    private val download = "https://github.com/Droid-Deck/Drivers-CI/releases/download/$tag/$tag.zip"

    private val originalFetch = TurnipReleases.fetch
    private val originalTag = TurnipReleases.latestTag
    private val originalSize = TurnipReleases.assetSize
    private val fetched = ArrayList<Pair<String, String>>()
    private val tagAsked = ArrayList<String>()

    private val bannerRelease = JSONArray().put(JSONObject().put("tag_name", "r6").put("assets", JSONArray().apply {
        for (name in listOf("Turnip-r6.zip", "Turnip-r6-Linux.zip")) put(JSONObject().put("name", name)
            .put("browser_download_url", "https://example/$name").put("size", 1L).put("digest", "sha256:" + "0".repeat(64)))
    })).toString()

    @Before fun setUp() {
        context.getSharedPreferences("turnip_releases", Context.MODE_PRIVATE).edit().clear().commit()
        TurnipReleases.latestTag = { repo -> tagAsked.add(repo); tag }
        TurnipReleases.assetSize = { 5_917_006L }
    }

    @After fun tearDown() {
        TurnipReleases.fetch = originalFetch
        TurnipReleases.latestTag = originalTag
        TurnipReleases.assetSize = originalSize
    }

    private fun answer(checksum: String?, api: (String) -> String) {
        TurnipReleases.fetch = { _, source, url ->
            fetched.add(source to url)
            when {
                url.endsWith(".sha256") -> checksum ?: throw IOException("offline")
                "Banners-Turnip" in url -> bannerRelease
                "api.github.com" in url -> api(url)
                else -> throw IOException("unexpected $url")
            }
        }
    }

    private val rateLimited: (String) -> String = { throw TurnipReleases.RateLimited("rate limited") }

    @Test fun aRateLimitedDriverListStillOffersTheLatestDdTurnipFromItsReleasePage() {
        answer("$sha  $tag.zip") { url -> if ("Drivers-CI" in url) rateLimited(url) else "[]" }
        val check = TurnipReleases.refresh(context)
        val dd = check.assets.single { it.source == "DroidDeck" }
        assertEquals(download, dd.url)
        assertEquals(sha, dd.sha256)
        assertEquals(5_917_006L, dd.size)
        assertTrue(dd.bundle)
        assertFalse("DroidDeck" in check.failed)
        assertTrue("DroidDeck" to tag in check.latest)
        assertEquals(DriverPairs.ddTurnip(tag), DriverPairs.recommendedKey(a829, DriverPairs.from(check)))
        assertEquals(DriverPairs.ddTurnip(tag), DriverPairs.recommendedKey(a750, DriverPairs.from(check)))
    }

    @Test fun theChecksumIsReadFromGithubDirectlyNeverThroughAMirror() {
        answer("$sha  $tag.zip") { url -> if ("Drivers-CI" in url) rateLimited(url) else "[]" }
        TurnipReleases.refresh(context)
        val checksum = fetched.single { it.second.endsWith(".sha256") }
        assertEquals("$download.sha256" to "$download.sha256", checksum)
        assertEquals(listOf("Droid-Deck/Drivers-CI"), tagAsked)
    }

    @Test fun aChecksumFileForAnotherAssetIsRefused() {
        answer("$sha  DD-Turnip-v1.5.0.zip") { url -> if ("Drivers-CI" in url) rateLimited(url) else "[]" }
        val check = TurnipReleases.refresh(context)
        assertTrue(check.assets.none { it.source == "DroidDeck" })
        assertTrue("DroidDeck" in check.failed)
    }

    @Test fun aMalformedChecksumIsRefused() {
        answer("not-a-digest  $tag.zip") { url -> if ("Drivers-CI" in url) rateLimited(url) else "[]" }
        val check = TurnipReleases.refresh(context)
        assertTrue(check.assets.none { it.source == "DroidDeck" })
        assertTrue("DroidDeck" in check.failed)
    }

    @Test fun aLatestTagThatIsNotADdTurnipReleaseIsRefused() {
        TurnipReleases.latestTag = { "linux-nightly" }
        answer("$sha  linux-nightly.zip") { url -> if ("Drivers-CI" in url) rateLimited(url) else "[]" }
        val check = TurnipReleases.refresh(context)
        assertTrue(check.assets.none { it.source == "DroidDeck" })
        assertTrue("DroidDeck" in check.failed)
        assertTrue(fetched.none { it.second.endsWith(".sha256") })
    }

    @Test fun aFailedReleasePageKeepsTheDriversOfTheLastCheck() {
        val previous = JSONObject().put("assets", JSONArray().put(JSONObject().put("source", "DroidDeck").put("tag", "DD-Turnip-v1.5.0")
            .put("name", "DD-Turnip-v1.5.0.zip").put("url", "https://example/old.zip").put("size", 1L).put("linux", false)
            .put("label", "label").put("sha256", "1".repeat(64)).put("pair", DriverPairs.ddTurnip("DD-Turnip-v1.5.0")).put("bundle", true)))
            .put("latest", JSONArray().put(JSONObject().put("source", "DroidDeck").put("tag", "DD-Turnip-v1.5.0")))
        context.getSharedPreferences("turnip_releases", Context.MODE_PRIVATE).edit().putString("latest", previous.toString()).commit()
        TurnipReleases.latestTag = { null }
        answer(null) { url -> if ("Drivers-CI" in url) rateLimited(url) else "[]" }
        val check = TurnipReleases.refresh(context)
        assertTrue("DroidDeck" in check.failed)
        assertEquals(DriverPairs.ddTurnip("DD-Turnip-v1.5.0"), DriverPairs.recommendedKey(a829, DriverPairs.from(check)))
    }

    @Test fun anErrorOtherThanTheRateLimitDoesNotTryTheReleasePage() {
        answer("$sha  $tag.zip") { url -> if ("Drivers-CI" in url) throw IOException("HTTP 500") else "[]" }
        val check = TurnipReleases.refresh(context)
        assertTrue("DroidDeck" in check.failed)
        assertTrue(tagAsked.isEmpty())
        assertTrue(fetched.none { it.second.endsWith(".sha256") })
    }

    @Test fun sourcesWithoutAChecksumFileStayFailedWhenRateLimited() {
        answer("$sha  $tag.zip") { url -> if ("WinNative" in url) rateLimited(url) else "[]" }
        val check = TurnipReleases.refresh(context)
        assertTrue("WinNative" in check.failed)
        assertTrue(tagAsked.isEmpty())
        assertTrue(check.assets.none { it.source == "WinNative" })
    }

    @Test fun aListingThatAnswersNeverReadsTheReleasePage() {
        answer("$sha  $tag.zip") { "[]" }
        val check = TurnipReleases.refresh(context)
        assertTrue(check.failed.isEmpty())
        assertTrue(tagAsked.isEmpty())
        assertNull(check.assets.firstOrNull { it.source == "DroidDeck" })
    }
}
