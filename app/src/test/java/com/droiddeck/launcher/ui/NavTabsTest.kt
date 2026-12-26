package com.droiddeck.launcher.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1200dp-h752dp-land", application = android.app.Application::class)
class NavTabsTest : NavTabsFixture() {

    @Test fun aFreshInstallShowsTheDefaultBarMoreAndHiddenTabs() {
        assertEquals(listOf("steam", "desktop", "games", "downloads", "setup", "updates", NavTabs.MORE), navigationKeys(state()))
        assertEquals(listOf("frozen", "stores", "recomps", "soundtracks", "components", "files", "storage", "sync", "decky", "boot-movies", "npu"), NavTabs.more(state()))
        assertEquals(TabPlace.HIDDEN, NavTabs.place(state(), "android-apps"))
        assertEquals(TabPlace.HIDDEN, NavTabs.place(state(), "agent"))
        assertFalse(com.droiddeck.launcher.agent.AgentTab.shown)
        assertTrue(NavTabs.isDefault())
    }

    @Test fun appsFollowsTheHomeAppOnEachChangeAndOtherwiseKeepsTheUsersChoice() {
        NavTabs.syncHomeApps(ctx, false)
        assertEquals(TabPlace.HIDDEN, NavTabs.place(state(), "android-apps"))
        NavTabs.syncHomeApps(ctx, true)
        assertEquals(TabPlace.BAR, NavTabs.place(state(), "android-apps"))
        NavTabs.setHidden(ctx, "android-apps", true)
        NavTabs.syncHomeApps(ctx, true)
        assertEquals(TabPlace.HIDDEN, NavTabs.place(state(), "android-apps"))
        NavTabs.syncHomeApps(ctx, false)
        NavTabs.syncHomeApps(ctx, true)
        assertEquals(TabPlace.BAR, NavTabs.place(state(), "android-apps"))
        NavTabs.syncHomeApps(ctx, false)
        assertEquals(TabPlace.HIDDEN, NavTabs.place(state(), "android-apps"))
    }

    @Test fun showingMusicOnceKeepsItShownAfterReload() {
        place("soundtracks", TabPlace.BAR)
        NavTabs.load(ctx)
        assertEquals(listOf("steam", "desktop", "games", "downloads", "setup", "updates", "soundtracks", NavTabs.MORE), navigationKeys(state()))
    }

    @Test fun shelvedTabsLeaveTheBarAndAddMoreAtTheEnd() {
        place("desktop", TabPlace.MORE)
        val s = state()
        assertEquals(listOf("desktop", "frozen", "stores", "recomps", "soundtracks", "components", "files", "storage", "sync", "decky", "boot-movies", "npu"), NavTabs.more(s))
        assertEquals(NavTabs.MORE, navigationKeys(s).last())
        assertFalse("desktop" in navigationKeys(s))
    }

    @Test fun moreStaysOnTheBarWhenNoTabIsShelvedSoTabsCanStillBeEdited() {
        NavTabs.more(state()).forEach { place(it, TabPlace.HIDDEN) }
        assertTrue(NavTabs.more(state()).isEmpty())
        assertEquals(NavTabs.MORE, navigationKeys(state()).last())
        NavTabs.reset(ctx)
        NavTabs.more(state()).forEach { place(it, TabPlace.BAR) }
        assertTrue(NavTabs.more(state()).isEmpty())
        assertEquals(NavTabs.MORE, navigationKeys(state()).last())
        assertEquals(1, navigationKeys(state()).count { it == NavTabs.MORE })
    }

    @Test fun appsAndTheDevHarnessCanBeShownWithoutHomeScreenOrDeveloperTools() {
        place("android-apps", TabPlace.MORE)
        assertTrue("android-apps" in NavTabs.more(state()))
        place("agent", TabPlace.BAR)
        assertTrue(com.droiddeck.launcher.agent.AgentTab.shown)
    }

    @Test fun resettingPutsBackTheDefaultLayout() {
        place("stores", TabPlace.BAR)
        place("updates", TabPlace.HIDDEN)
        moveTab("downloads", -1)
        assertFalse(NavTabs.isDefault())
        NavTabs.reset(ctx)
        NavTabs.load(ctx)
        assertTrue(NavTabs.isDefault())
        assertEquals(listOf("steam", "desktop", "games", "downloads", "setup", "updates", NavTabs.MORE), navigationKeys(state()))
    }

    @Test fun anOldLayoutKeepsWhatItsSwitchesShowed() {
        ctx.getSharedPreferences("session", Context.MODE_PRIVATE).edit().clear()
            .putBoolean("gameStoresEnabled", false).putBoolean("soundtracksEnabled", false).commit()
        NavTabs.load(ctx)
        val s = state()
        assertEquals(listOf("steam", "games", "desktop", "components", "setup", "updates", NavTabs.MORE), navigationKeys(s))
        assertEquals(listOf("frozen", "recomps", "files", "storage", "sync", "decky", "boot-movies", "npu"), NavTabs.more(s))
        listOf("stores", "downloads", "soundtracks", "android-apps", "agent").forEach { assertEquals(it, TabPlace.HIDDEN, NavTabs.place(s, it)) }
        val prefs = ctx.getSharedPreferences("session", Context.MODE_PRIVATE)
        assertFalse(prefs.contains("gameStoresEnabled"))
        assertFalse(prefs.contains("soundtracksEnabled"))
    }

    @Test fun frozenStaysUnderMoreWhenFreezingIsOff() {
        assertEquals(TabPlace.MORE, NavTabs.place(state(), "frozen"))
        assertTrue("frozen" in NavTabs.more(state(snapshots = false)))
    }

    @Test fun aLayoutSavedBeforeFrozenMovedPutsItUnderMore() {
        ctx.getSharedPreferences("session", Context.MODE_PRIVATE).edit().clear()
            .putInt("navTabLayout", 2).putString("navTabOrder", NavTabs.ALL.joinToString(","))
            .putString("navTabShelved", "stores").commit()
        NavTabs.load(ctx)
        assertEquals(listOf("frozen", "stores"), NavTabs.more(state()))
        assertEquals(TabPlace.BAR, NavTabs.place(state(), "recomps"))
        place("frozen", TabPlace.BAR)
        NavTabs.load(ctx)
        assertEquals(TabPlace.BAR, NavTabs.place(state(), "frozen"))
    }

    @Test fun hiddenTabsAreNowhereAndSetupCannotBeHidden() {
        place("updates", TabPlace.HIDDEN)
        place("setup", TabPlace.HIDDEN)
        val s = state()
        assertFalse("updates" in navigationKeys(s))
        assertFalse("updates" in NavTabs.more(s))
        assertTrue("setup" in navigationKeys(s))
    }

    @Test fun storesAndMusicHideLikeAnyOtherTab() {
        place("stores", TabPlace.HIDDEN)
        place("soundtracks", TabPlace.HIDDEN)
        assertEquals(TabPlace.HIDDEN, NavTabs.place(state(), "stores"))
        assertEquals(TabPlace.MORE, NavTabs.place(state(), "components"))
        assertEquals(TabPlace.BAR, NavTabs.place(state(), "downloads"))
        assertEquals(listOf("frozen", "recomps", "components", "files", "storage", "sync", "decky", "boot-movies", "npu"), NavTabs.more(state()))
    }

    @Test fun movingSwapsWithTheNextVisibleTabAndPersists() {
        moveTab("games", -1)
        assertEquals(listOf("steam", "games", "desktop", "downloads"), navigationKeys(state()).take(4))
        NavTabs.load(ctx)
        assertEquals(listOf("steam", "games", "desktop", "downloads"), navigationKeys(state()).take(4))
    }

    @Test fun tabsMissingFromASavedOrderSlotInAfterTheirDefaultNeighbour() {
        assertEquals(listOf("updates", "stores", "recomps", "soundtracks", "components", "files", "storage", "sync", "decky", "boot-movies", "npu", "companions", "nexus", "android-apps", "agent", "steam", "desktop", "games", "frozen", "downloads", "setup"),
            NavTabs.arrange(listOf("updates", "steam")))
        assertEquals(listOf("games", "frozen", "downloads", "steam", "setup", "stores", "recomps", "soundtracks", "desktop", "components", "files", "storage", "sync", "decky", "boot-movies", "npu", "companions", "nexus", "android-apps", "agent", "updates"),
            NavTabs.arrange(listOf("games", "steam", "setup", "stores", "desktop", "components", "android-apps", "updates", "bogus")))
    }

    @Test fun nexusIsListedOnlyWithAnOAuthClient() {
        assertFalse(NEXUS_TAB in NavTabs.listed(state()))
        assertFalse(NEXUS_TAB in NavTabs.listed(dualScreen()))
        com.droiddeck.launcher.nexus.NexusOAuth.client = "test-client"
        assertTrue(NEXUS_TAB in NavTabs.listed(state()))
        assertTrue(NEXUS_TAB in NavTabs.listed(dualScreen()))
    }

    @Test fun companionsSitInMoreOnDualScreenDevicesOnly() {
        assertFalse("companions" in NavTabs.listed(state()))
        assertEquals(listOf("frozen", "stores", "recomps", "soundtracks", "components", "files", "storage", "sync", "decky", "boot-movies", "npu", "companions"),
            NavTabs.more(dualScreen()))
        ctx.getSharedPreferences("session", Context.MODE_PRIVATE).edit()
            .putInt("navTabLayout", 3)
            .putString("navTabOrder", "steam,games,desktop,downloads,setup,updates,frozen,stores,recomps,soundtracks,components,storage,sync,decky,boot-movies,android-apps,agent")
            .putString("navTabShelved", "frozen,stores").commit()
        NavTabs.load(ctx)
        assertEquals(TabPlace.MORE, NavTabs.place(dualScreen(), "companions"))
    }

    @Test fun storageAndSyncJoinMoreForUsersWithASavedLayout() {
        ctx.getSharedPreferences("session", Context.MODE_PRIVATE).edit()
            .putInt("navTabLayout", 2)
            .putString("navTabOrder", "steam,games,soundtracks,stores,desktop,agent,components,android-apps,setup,updates")
            .putString("navTabShelved", "soundtracks").commit()
        NavTabs.load(ctx)
        assertEquals(listOf("frozen", "soundtracks", "recomps", "files", "storage", "sync", "decky", "boot-movies", "npu"), NavTabs.more(state()))
        place("sync", TabPlace.BAR)
        NavTabs.load(ctx)
        assertTrue("sync" in navigationKeys(state()))
    }

    @Test fun moreCarriesTheDownloadCountAndBadgesOfShelvedTabs() {
        place("downloads", TabPlace.MORE)
        place("setup", TabPlace.MORE)
        val s = state(downloads = 3, setupReady = false)
        assertEquals(3, railCount(s, NavTabs.MORE))
        assertTrue(railBadge(s, NavTabs.MORE))
        place("downloads", TabPlace.BAR)
        assertEquals(0, railCount(s, NavTabs.MORE))
        assertEquals(3, railCount(s, "downloads"))
        assertEquals(0, railCount(s, "stores"))
    }
}

abstract class NavTabsFixture {
    protected val ctx: Context = ApplicationProvider.getApplicationContext()

    @Before fun reset() {
        com.droiddeck.launcher.nexus.NexusOAuth.client = ""
        clear()
    }

    @After fun restore() {
        clear()
        com.droiddeck.launcher.nexus.NexusOAuth.client = com.droiddeck.launcher.BuildConfig.NEXUS_OAUTH_CLIENT
    }

    private fun clear() {
        ctx.getSharedPreferences("session", Context.MODE_PRIVATE).edit().clear().commit()
        NavTabs.load(ctx)
    }

    internal fun place(key: String, where: TabPlace, s: FrontEndState = state()) {
        NavTabs.setHidden(ctx, key, where == TabPlace.HIDDEN)
        if (where == TabPlace.HIDDEN) return
        val keys = NavTabs.listed(s)
        val more = keys.filter { if (it == key) where == TabPlace.MORE else it in NavTabs.shelved }
        NavTabs.rearrange(ctx, s, keys - more.toSet(), more)
    }

    protected fun moveTab(key: String, step: Int, s: FrontEndState = state()) {
        val keys = NavTabs.listed(s)
        val rows = moveTabRow(tabRows(keys.filter { it !in NavTabs.shelved }, keys.filter { it in NavTabs.shelved }), key, step) ?: return
        val split = rows.indexOf(rows.first { it !in keys })
        NavTabs.rearrange(ctx, s, rows.subList(0, split), rows.subList(split + 1, rows.size))
    }

    protected fun dualScreen() = FrontEndState(
        installed = "r9", ready = true, available = null, busy = false, stage = "", percent = -1,
        desktopInstalled = true, offlineAccount = null, frameGenLabel = "", romsDir = null, logsEnabled = false,
        steamGames = emptyList(), emulators = emptyList(), running = null, dualScreenDevice = true,
    )

    protected fun state(downloads: Int = 0, setupReady: Boolean = true, snapshots: Boolean = true, navigate: String? = null) = FrontEndState(
        installed = "r9", ready = setupReady, available = null, busy = false, stage = "", percent = -1,
        desktopInstalled = true, offlineAccount = null, frameGenLabel = "", romsDir = null, logsEnabled = false,
        steamGames = emptyList(), emulators = emptyList(), running = null,
        storeDownloadsActive = downloads, sessionSnapshots = snapshots, navigate = navigate,
    )
}
