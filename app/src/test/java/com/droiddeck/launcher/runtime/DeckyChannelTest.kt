package com.droiddeck.launcher.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class DeckyChannelTest {
    private fun release(tag: String, prerelease: Boolean) =
        DeckyManager.Release(tag, prerelease, "PluginLoader-arm64", "https://example.invalid/$tag", null, null, 1, 183)

    @Test fun stableSkipsPrereleasesAndPrereleaseTakesTheNewestTag() {
        val pre = release("v3.4.0-pre1", true)
        val stable = release("v3.3.0", false)
        val channels = DeckyManager.ReleaseChannels(listOf(stable), listOf(pre), listOf(pre, stable))

        assertEquals("v3.3.0", DeckyManager.latest(channels, DeckyManager.BRANCH_STABLE)?.tag)
        assertEquals("v3.4.0-pre1", DeckyManager.latest(channels, DeckyManager.BRANCH_PRERELEASE)?.tag)
    }

    @Test fun prereleaseFollowsAStableThatShippedAfterTheLastPrerelease() {
        val stable = release("v3.3.0", false)
        val pre = release("v3.3.0-pre1", true)
        val channels = DeckyManager.ReleaseChannels(listOf(stable), listOf(pre), listOf(stable, pre))

        assertEquals("v3.3.0", DeckyManager.latest(channels, DeckyManager.BRANCH_PRERELEASE)?.tag)
    }

    @Test fun stableHasNothingWhenOnlyPrereleasesExist() {
        val pre = release("v3.4.0-pre1", true)
        assertNull(DeckyManager.latest(DeckyManager.ReleaseChannels(emptyList(), listOf(pre), listOf(pre)), DeckyManager.BRANCH_STABLE))
    }

    @Test fun releasesNeedingANewerSteamClientAreExcluded() {
        assertEquals(false, DeckyManager.supportsSteamClient("v4.0.0"))
        assertEquals(false, DeckyManager.supportsSteamClient("v4.0.0-pre2"))
        assertEquals(true, DeckyManager.supportsSteamClient("v3.3.1"))
        assertEquals(true, DeckyManager.supportsSteamClient("v3.4.0-pre1"))
        assertEquals(true, DeckyManager.supportsSteamClient("vnext"))
    }

    @Test fun onlyNewerVersionsCountAsUpgrades() {
        assertEquals(false, DeckyManager.isUpgrade("v4.0.0", "v3.2.3"))
        assertEquals(false, DeckyManager.isUpgrade("v3.2.3", "v3.2.3"))
        assertEquals(true, DeckyManager.isUpgrade("v3.2.2", "v3.2.3"))
        assertEquals(true, DeckyManager.isUpgrade("v3.2.3", "v3.10.0"))
        assertEquals(true, DeckyManager.isUpgrade("installed", "v3.2.3"))
        assertEquals(false, DeckyManager.isUpgrade("v3.4.0-pre2", "v3.4.0-pre1"))
        assertEquals(false, DeckyManager.isUpgrade("v3.4.0", "v3.4.0-pre1"))
        assertEquals(true, DeckyManager.isUpgrade("v3.4.0-pre1", "v3.4.0-pre2"))
        assertEquals(true, DeckyManager.isUpgrade("v3.4.0-pre1", "v3.4.0"))
    }

    @Test fun unsupportedInstalledReleaseOffersCompatibleInstall() {
        assertEquals(true, DeckyManager.shouldInstall("v4.0.0", "v3.3.1"))
        assertEquals(true, DeckyManager.shouldInstall("v4.0.0-pre2", "v3.3.1"))
        assertEquals(false, DeckyManager.shouldInstall("v3.3.1", "v3.3.1"))
        assertEquals(false, DeckyManager.shouldInstall("v3.3.1", "v3.2.0"))
        assertEquals(true, DeckyManager.shouldInstall("v3.2.2", "v3.2.3"))
        assertEquals(true, DeckyManager.shouldInstall(null, "v3.3.1"))
        assertEquals(true, DeckyManager.shouldInstall("installed", "v3.3.1"))
    }

    private fun json(tag: String, prerelease: Boolean) =
        """{"tag_name":"$tag","prerelease":$prerelease,"draft":false,"assets":[{"name":"PluginLoader-arm64","browser_download_url":"https://example.invalid/$tag","digest":"sha256:${"a".repeat(64)}","size":10}]}"""

    @Test fun parsedReleasesDropThoseNeedingANewerSteamClient() {
        val body = listOf(json("v4.0.0", false), json("v4.0.0-pre2", true), json("v3.3.1", false), json("v3.4.0-pre1", true)).joinToString(",", "[", "]")
        val channels = DeckyManager.parseReleases(body, false)

        assertEquals(listOf("v3.3.1"), channels.stable.map { it.tag })
        assertEquals(listOf("v3.4.0-pre1"), channels.prerelease.map { it.tag })
        assertEquals(listOf("v3.3.1", "v3.4.0-pre1"), channels.all.map { it.tag })
        assertEquals("v3.3.1", DeckyManager.latest(channels, DeckyManager.BRANCH_STABLE)?.tag)
    }
}
