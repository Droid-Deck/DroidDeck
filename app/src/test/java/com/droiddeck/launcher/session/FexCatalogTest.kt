package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FexCatalogTest {
    private val sha = "0fc1ca2ba13817ad70d1ea157119a75c9c02446b57d166e6d676cce0807c19c4"
    private val url = "https://github.com/Droid-Deck/DroidDeck-Components/releases/download/fex-2610-r5/fex.tzst"

    private fun json(release: String = "fex-2610-r5", url: String = this.url, sha256: String = sha) =
        """{"schemaVersion": 1, "category": "fex", "release": "$release", "url": "$url", "sha256": "$sha256", "size": 4083539}"""

    @Test fun hidingTheOfficialSourcePreventsForcedRefreshAndRetainsCachedLinuxBuilds() {
        val context = RuntimeEnvironment.getApplication()
        val original = ComponentsManager.sources(context, "fex")
        val previousRefresh = FexCatalog.refreshedAt
        File(context.filesDir, "fex-catalog.json").writeText(json())
        try {
            ComponentsManager.saveSources(context, "fex", original.map { it.copy(hidden = true) })
            assertEquals(FexCatalog.Build("fex-2610-r5", url, sha), FexCatalog.refresh(context, force = true))
            assertEquals(previousRefresh, FexCatalog.refreshedAt)
            assertEquals("fex-2610-r5", FexCatalog.cachedBuilds(context).single().tag)
        } finally {
            ComponentsManager.saveSources(context, "fex", original)
            FexCatalog.refreshedAt = previousRefresh
        }
    }

    @Test fun readsTheBuildComponentsNames() {
        assertEquals(FexCatalog.Build("fex-2610-r5", url, sha), FexCatalog.parse(json()))
    }

    @Test fun readsTheSingleReleaseByItsVersion() {
        val single = "https://github.com/Droid-Deck/DroidDeck-Components/releases/download/fex/fex.tzst"
        assertEquals(FexCatalog.Build("fex-2610-r6", single, sha), FexCatalog.parse(json(release = "fex", url = single).replace("}", ", \"version\": \"2610-r6\"}")))
        assertNull(FexCatalog.parse(json(release = "fex", url = single).replace("}", ", \"version\": \"latest\"}")))
        assertNull(FexCatalog.parse(json(release = "fex", url = single)))
    }

    @Test fun refusesAnArchiveOutsideItsOwnRelease() {
        assertNull(FexCatalog.parse(json(url = "https://example.com/fex.tzst")))
        assertNull(FexCatalog.parse(json(url = url.replace("fex-2610-r5/", "fex-2610-r4/"))))
        assertNull(FexCatalog.parse(json(release = "latest", url = url.replace("fex-2610-r5", "latest"))))
    }

    @Test fun refusesAMissingOrMalformedDigest() {
        assertNull(FexCatalog.parse(json(sha256 = "abc")))
        assertNull(FexCatalog.parse("""{"release": "fex-2610-r5", "url": "$url"}"""))
        assertNull(FexCatalog.parse("not json"))
    }

    @Test fun theSessionGetsTheBuildAndEverySource() {
        val env = FexCatalog.environment(FexCatalog.Build("fex-2610-r5", url, sha), listOf(url, "https://ghfast.top/$url"))
        assertEquals(listOf("DD_FEX_TAG=fex-2610-r5", "DD_FEX_SHA256=$sha", "DD_FEX_URLS=$url https://ghfast.top/$url"), env)
    }

    private val releases = "https://github.com/Droid-Deck/DroidDeck-Components/releases/download/"
    private val wsha = "1".repeat(64)

    private fun entry(version: String, series: String, windows: Boolean = true) = """{"version": "$version", "release": "fex-$version", "fex": "FEX-2612.1",
        "source": "${"6".repeat(40)}", "series": "$series", "linux": {"url": "${releases}fex-$version/fex.tzst", "sha256": "$sha", "size": 1}""" +
        (if (windows) ""","windows": {"file": "DD-FEXCore-$series.wcp", "url": "${releases}fex-$version/DD-FEXCore-$series.wcp", "sha256": "$wsha", "size": 2}""" else "") + "}"

    private fun listed(vararg entries: String) = """{"release": "fex", "version": "2612-r24", "url": "${releases}fex/fex.tzst", "sha256": "$sha",
        "series": "2612.1-ccccccccc", "builds": [${entries.joinToString(",")}]}"""

    private val catalog = listed(entry("2612-r24", "2612.1-ccccccccc"), entry("2612-r23", "2612.1-bbbbbbbbb", windows = false), entry("2612-r22", "2612.1-aaaaaaaaa"))

    @Test fun theOldSinglePointerIsTheOnlyBuild() {
        val single = "${releases}fex/fex.tzst"
        val builds = FexCatalog.parseBuilds(json(release = "fex", url = single).replace("}", ", \"version\": \"2612-r22\"}"))
        assertEquals(listOf(FexCatalog.Build("fex-2612-r22", single, sha)), builds)
    }

    @Test fun theBuildsListIsReadNewestFirstWithTheMatchingWindowsBuild() {
        val builds = FexCatalog.parseBuilds(catalog)
        assertEquals(listOf("fex-2612-r24", "fex-2612-r23", "fex-2612-r22"), builds.map { it.tag })
        assertEquals("${releases}fex-2612-r24/fex.tzst", builds[0].url)
        assertEquals(FexCatalog.Windows("DD-FEXCore-2612.1-ccccccccc.wcp", "${releases}fex-2612-r24/DD-FEXCore-2612.1-ccccccccc.wcp", wsha, 2), builds[0].windows)
        assertNull(builds[1].windows)
        assertEquals("2612.1-aaaaaaaaa", builds[2].series)
        assertEquals(FexCatalog.Build("fex-2612-r24", "${releases}fex/fex.tzst", sha, "2612.1-ccccccccc"), FexCatalog.parse(catalog))
    }

    @Test fun aListedBuildOutsideItsOwnReleaseOrOfAnotherSeriesIsDropped() {
        val moved = entry("2612-r23", "2612.1-bbbbbbbbb").replace("fex-2612-r23/fex.tzst", "fex-2612-r22/fex.tzst")
        val foreign = entry("2612-r22", "2612.1-aaaaaaaaa").replace("DD-FEXCore-2612.1-aaaaaaaaa.wcp\", \"url", "DD-FEXCore-2612.1-ddddddddd.wcp\", \"url")
        val builds = FexCatalog.parseBuilds(listed(entry("2612-r24", "2612.1-ccccccccc"), moved, foreign))
        assertEquals(listOf("fex-2612-r24", "fex-2612-r22"), builds.map { it.tag })
        assertNull(builds[1].windows)
    }

    @Test fun autoTakesTheNewestLinuxBuildAndFallsBackPastABadOne() {
        val builds = FexCatalog.parseBuilds(catalog)
        val auto = FexCatalog.Choice()
        assertEquals("fex-2612-r24", FexCatalog.linux(builds, auto, "", "", emptySet())!!.build.tag)
        assertEquals("fex-2612-r23", FexCatalog.linux(builds, auto, "", "", emptySet())!!.previous!!.tag)
        val trial = FexCatalog.linux(builds, auto, "fex-2612-r24", "fex-2612-r22", emptySet())!!
        assertEquals("fex-2612-r22", trial.previous!!.tag)
        val back = FexCatalog.linux(builds, auto, "fex-2612-r23", "", setOf("fex-2612-r24"))!!
        assertEquals("fex-2612-r23", back.build.tag)
        assertEquals("fex-2612-r22", back.previous!!.tag)
        assertNull(FexCatalog.autoLinux(builds, setOf("fex-2612-r24")))
        assertEquals("fex-2612-r23", FexCatalog.linux(builds, auto, "", "", setOf("fex-2612-r24"))!!.build.tag)
    }

    @Test fun aPairOrMixChoiceIsUsedAsIsAndAMissingOneFallsBackToAuto() {
        val builds = FexCatalog.parseBuilds(catalog)
        val pair = FexCatalog.linux(builds, FexCatalog.Choice(FexCatalog.PAIR, pair = "fex-2612-r22"), "fex-2612-r24", "", setOf("fex-2612-r22"))!!
        assertEquals("fex-2612-r22", pair.build.tag)
        assertNull(pair.previous)
        assertEquals("fex-2612-r23", FexCatalog.linux(builds, FexCatalog.Choice(FexCatalog.MIX, linux = "fex-2612-r23"), "", "", emptySet())!!.build.tag)
        assertEquals("fex-2612-r24", FexCatalog.linux(builds, FexCatalog.Choice(FexCatalog.PAIR, pair = "fex-2610-r1"), "", "", emptySet())!!.build.tag)
        assertNull(FexCatalog.linux(emptyList(), FexCatalog.Choice(), "", "", emptySet()))
    }

    @Test fun theWindowsBuildFollowsTheSameChoice() {
        val builds = FexCatalog.parseBuilds(catalog)
        assertEquals("DD-FEXCore-2612.1-ccccccccc.wcp", FexCatalog.windows(builds, FexCatalog.Choice(), emptySet()))
        assertNull(FexCatalog.windows(builds, FexCatalog.Choice(), setOf("DD-FEXCore-2612.1-ccccccccc.wcp")))
        assertEquals("DD-FEXCore-2612.1-aaaaaaaaa.wcp", FexCatalog.windows(builds, FexCatalog.Choice(FexCatalog.PAIR, pair = "fex-2612-r22"), emptySet()))
        assertEquals("DD-FEXCore-2612.1-ccccccccc.wcp", FexCatalog.windows(builds, FexCatalog.Choice(FexCatalog.PAIR, pair = "fex-2612-r23"), emptySet()))
        assertEquals("DD-FEXCore-2611+9-nightly.wcp", FexCatalog.windows(builds, FexCatalog.Choice(FexCatalog.MIX, windows = "DD-FEXCore-2611+9-nightly.wcp"), emptySet()))
        assertNull(FexCatalog.windows(FexCatalog.parseBuilds(json()), FexCatalog.Choice(), emptySet()))
    }

    @Test fun theWindowsBuildsJoinTheComponentsCatalogWithTheirDigest() {
        val items = FexCatalog.windowsItems(FexCatalog.parseBuilds(catalog))
        assertEquals(listOf("DD-FEXCore-2612.1-ccccccccc.wcp", "DD-FEXCore-2612.1-aaaaaaaaa.wcp"), items.map { it.file })
        assertEquals("fex-2612-r24", items[0].release)
        assertEquals("fex", items[0].comp)
        assertEquals("sha256:$wsha", items[0].digest)
        assertTrue(ComponentsManager.allowedDownload(items[0].url))
        assertEquals("fex-2612-r22", FexCatalog.seriesOf(FexCatalog.parseBuilds(catalog), "DD-FEXCore-2612.1-aaaaaaaaa.wcp")!!.tag)
    }

    @Test fun theSessionGetsThePreviousBuildToFallBackTo() {
        val builds = FexCatalog.parseBuilds(catalog)
        val env = FexCatalog.environment(FexCatalog.Pick(builds[0], builds[2])) { listOf(it.url) }
        assertEquals(listOf(
            "DD_FEX_TAG=fex-2612-r24", "DD_FEX_SHA256=$sha", "DD_FEX_URLS=${releases}fex-2612-r24/fex.tzst",
            "DD_FEX_PREVIOUS_TAG=fex-2612-r22", "DD_FEX_PREVIOUS_SHA256=$sha", "DD_FEX_PREVIOUS_URLS=${releases}fex-2612-r22/fex.tzst",
        ), env)
        assertEquals(3, FexCatalog.environment(FexCatalog.Pick(builds[0], null)) { listOf(it.url) }.size)
    }
}
