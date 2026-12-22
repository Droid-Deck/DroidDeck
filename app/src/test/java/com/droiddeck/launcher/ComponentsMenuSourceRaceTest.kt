package com.droiddeck.launcher

import android.app.Activity
import android.os.Handler
import android.os.Looper
import com.droiddeck.launcher.session.ComponentsManager
import com.droiddeck.launcher.session.FexCatalog
import com.droiddeck.launcher.session.SessionPrefs
import com.github.luben.zstd.ZstdOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.File
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class ComponentsMenuSourceRaceTest {
    private val productionReader = componentsCatalogReader

    @Before
    fun setUp() {
        componentsCatalogReader = productionReader
    }

    @After
    fun tearDown() {
        componentsCatalogReader = productionReader
        waitForWorker("components-fex-picker")
    }

    @Test
    fun fexPickerKeepsTheAcceptedRefreshWhenAnOlderCacheReadFinishesLast() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menu = ComponentsMenu(activity, Handler(Looper.getMainLooper()))
        val cachedRead = CountDownLatch(1)
        val releaseCache = CountDownLatch(1)
        val fresh = item("fex", "DD-FEXCore-new.wcp").copy(release = ComponentsManager.DD_NIGHTLY)
        val stale = item("fex", "DD-FEXCore-old.wcp").copy(release = ComponentsManager.DD_NIGHTLY)
        componentsCatalogReader = { _, force, _ ->
            if (force) {
                check(cachedRead.await(5, TimeUnit.SECONDS))
                ComponentsManager.Catalog(listOf(fresh), 2)
            } else {
                cachedRead.countDown()
                check(releaseCache.await(5, TimeUnit.SECONDS))
                ComponentsManager.Catalog(listOf(stale), 1)
            }
        }
        try {
            menu.sourcesChanged("fex")
            assertTrue(cachedRead.await(5, TimeUnit.SECONDS))
            waitForWorker("components-catalog")
            waitForWorker("components-fex-picker")
            assertEquals(listOf(fresh.localFile), menu.fexBuilds.windowsRows.map { it.id })
        } finally {
            releaseCache.countDown()
            waitForWorker("components")
            waitForWorker("components-fex-picker")
        }
        assertEquals(listOf(fresh.localFile), menu.fexBuilds.windowsRows.map { it.id })
    }

    private fun writeFexPackage(activity: Activity, name: String) {
        val archive = File(activity.filesDir, "components/packages/$name")
        archive.parentFile!!.mkdirs()
        TarArchiveOutputStream(ZstdOutputStream(archive.outputStream())).use { tar ->
            val body = """{"type":"FEXCore-Linux","versionName":"imported"}""".toByteArray()
            tar.putArchiveEntry(TarArchiveEntry("profile.json").apply { size = body.size.toLong() })
            tar.write(body)
            tar.closeArchiveEntry()
        }
    }

    @Test
    fun aNewImportSurvivesTheCatalogWinningItsRaceWithACacheRead() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menu = ComponentsMenu(activity, Handler(Looper.getMainLooper()))
        val fresh = item("fex", "DD-FEXCore-fresh.wcp").copy(release = ComponentsManager.DD_NIGHTLY)
        val stale = item("fex", "DD-FEXCore-stale.wcp").copy(release = ComponentsManager.DD_NIGHTLY)
        val cacheRead = CountDownLatch(1)
        val releaseCache = CountDownLatch(1)
        componentsCatalogReader = { _, force, _ ->
            if (force) ComponentsManager.Catalog(listOf(fresh), 2) else {
                cacheRead.countDown()
                check(releaseCache.await(5, TimeUnit.SECONDS))
                ComponentsManager.Catalog(listOf(stale), 1)
            }
        }
        menu.refreshComponentCatalog(components = setOf("fex"))
        joinWorker("components-catalog")
        writeFexPackage(activity, "manual.wcp")
        menu.refreshComponents()
        try {
            assertTrue(cacheRead.await(5, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            releaseCache.countDown()
            waitForWorker("components")
            waitForWorker("components-fex-picker")
        }
        assertEquals(setOf("manual.wcp", fresh.localFile), menu.fexBuilds.windowsRows.map { it.id }.toSet())
    }

    @Test
    fun hidingFexImmediatelyInvalidatesRemoteClicksButKeepsLocalChoices() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menu = ComponentsMenu(activity, Handler(Looper.getMainLooper()))
        val remote = item("fex", "DD-FEXCore-remote.wcp").copy(release = ComponentsManager.DD_NIGHTLY)
        val original = ComponentsManager.sources(activity, "fex")
        val saved = SessionPrefs.fexChoice(activity)
        writeFexPackage(activity, "manual.wcp")
        componentsCatalogReader = { _, _, _ -> ComponentsManager.Catalog(listOf(remote), 1) }
        menu.refreshComponentCatalog(components = setOf("fex"))
        waitForWorker("components-catalog")
        waitForWorker("components-fex-picker")
        assertEquals(setOf("manual.wcp", remote.file), menu.fexBuilds.windowsRows.map { it.id }.toSet())
        val release = CountDownLatch(1)
        try {
            ComponentsManager.saveSources(activity, "fex", original.map { it.copy(hidden = true) })
            menu.chooseFexWindows(remote.file)
            assertEquals(saved, SessionPrefs.fexChoice(activity))
            componentsCatalogReader = { _, _, _ ->
                check(release.await(5, TimeUnit.SECONDS))
                ComponentsManager.Catalog(emptyList(), 2)
            }
            menu.sourcesChanged("fex")
            assertEquals(listOf("manual.wcp"), menu.fexBuilds.windowsRows.map { it.id })
            menu.chooseFexWindows(remote.file)
            assertEquals(saved, SessionPrefs.fexChoice(activity))
        } finally {
            release.countDown()
            waitForWorker("components-catalog")
            waitForWorker("components")
            waitForWorker("components-fex-picker")
            ComponentsManager.saveSources(activity, "fex", original)
        }
    }

    @Test
    fun hidingFexRetainsOnlyTheInstalledLinuxBuildAndRejectsStaleSelections() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menu = ComponentsMenu(activity, Handler(Looper.getMainLooper()))
        val original = ComponentsManager.sources(activity, "fex")
        val saved = SessionPrefs.fexChoice(activity)
        val root = com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(activity)
        val marker = File(root, "usr/local/share/fex-emu/.droiddeck-tag")
        marker.parentFile!!.mkdirs()
        marker.writeText("fex-2612-r1")
        File(root, "usr/local/bin/FEX").apply { parentFile!!.mkdirs(); writeText("FEX"); check(setExecutable(true)) }
        val url = "https://github.com/Droid-Deck/DroidDeck-Components/releases/download/fex-2612-r2/fex.tzst"
        File(activity.filesDir, "fex-catalog.json").writeText(
            """{"release":"fex-2612-r2","url":"$url","sha256":"${"a".repeat(64)}"}""")
        componentsCatalogReader = { _, _, _ -> ComponentsManager.Catalog(emptyList(), 1) }
        try {
            menu.refreshComponentCatalog(components = setOf("fex"))
            waitForWorker("components-catalog")
            waitForWorker("components-fex-picker")
            assertTrue(menu.fexBuilds.linuxRows.any { it.id == "fex-2612-r2" })
            menu.chooseFexLinux("fex-2612-r2")
            finishFexRefresh()
            assertTrue("DD_FEX_TAG=fex-2612-r2" in FexCatalog.sessionEnvironment(activity))
            menu.chooseFexLinux("fex-2612-r1")
            finishFexRefresh()
            assertEquals("fex-2612-r1", menu.fexBuilds.linuxSelected)
            assertEquals(listOf("DD_FEX_OFFLINE=1"), FexCatalog.sessionEnvironment(activity))
            val installedChoice = SessionPrefs.fexChoice(activity)
            ComponentsManager.saveSources(activity, "fex", original.map { it.copy(hidden = true) })
            menu.chooseFexLinux("fex-2612-r2")
            assertEquals(installedChoice, SessionPrefs.fexChoice(activity))
            menu.sourcesChanged("fex")
            assertEquals(listOf("fex-2612-r1"), menu.fexBuilds.linuxRows.map { it.id })
            finishFexRefresh()
            menu.chooseFexLinux("fex-2612-r1")
            finishFexRefresh()
            assertEquals("fex-2612-r1", SessionPrefs.fexChoice(activity).linux)
            assertEquals(listOf("DD_FEX_OFFLINE=1"), FexCatalog.sessionEnvironment(activity))
        } finally {
            SessionPrefs.setFexChoice(activity, saved)
            ComponentsManager.saveSources(activity, "fex", original)
        }
    }

    @Test
    fun windowsRefreshWithoutProtonIncludesCustomReleasesButDoesNotPromoteThemToPairs() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menu = ComponentsMenu(activity, Handler(Looper.getMainLooper()))
        assertTrue(ComponentsManager.protons(activity).isEmpty())
        assertTrue(ComponentsManager.officialSourceVisible(activity, "fex"))
        val custom = item("fex", "example.wcp").copy(
            release = "FexCore-Linux", repository = "custom/fex", localFile = "example-source.wcp")
        val sidecar = custom.copy(release = "creator-v3", file = "sidecar.wcp", localFile = "sidecar-source.wcp")
        val bionic = custom.copy(file = "tool-bionic.wcp", localFile = "bionic-source.wcp")
        var checks = 0
        var snapshots = 0
        componentsCatalogReader = { _, force, wanted ->
            if (force) {
                check(wanted == setOf("fex"))
                checks++
            } else snapshots++
            ComponentsManager.Catalog(listOf(custom, sidecar, bionic), 2)
        }
        menu.refreshFexBuilds()
        menu.refreshFexBuilds()
        finishFexRefresh()
        assertEquals(1, checks)
        assertEquals(1, snapshots)
        assertEquals(setOf(custom.localFile, sidecar.localFile), menu.fexBuilds.windowsRows.map { it.id }.toSet())
        assertTrue(menu.fexBuilds.pairs.isEmpty())
    }

    @Test
    fun windowsRefreshChecksCustomSourcesWithoutContactingTheHiddenOfficialCatalog() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menu = ComponentsMenu(activity, Handler(Looper.getMainLooper()))
        val original = ComponentsManager.sources(activity, "fex")
        val previousRefresh = FexCatalog.refreshedAt
        try {
            ComponentsManager.saveSources(activity, "fex", original.map { it.copy(hidden = true) } +
                com.droiddeck.launcher.artifact.RepositorySources.source("custom/fex"))
            val custom = item("fex", "DD-FEXCore-custom.wcp").copy(
                release = ComponentsManager.DD_NIGHTLY, repository = "custom/fex")
            componentsCatalogReader = { _, force, wanted ->
                if (force) check(wanted == setOf("fex"))
                ComponentsManager.Catalog(listOf(custom), 2)
            }
            menu.refreshFexBuilds()
            finishFexRefresh()
            assertEquals(listOf(custom.localFile), menu.fexBuilds.windowsRows.map { it.id })
            assertEquals(previousRefresh, FexCatalog.refreshedAt)
        } finally {
            ComponentsManager.saveSources(activity, "fex", original)
        }
    }

    @Test
    fun failedFexRefreshStillShowsFeedbackAndRunsTheUpdater() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menu = ComponentsMenu(activity, Handler(Looper.getMainLooper()))
        var snapshots = 0
        componentsCatalogReader = { _, force, _ ->
            if (force) throw java.io.IOException("unavailable")
            snapshots++
            ComponentsManager.Catalog(emptyList(), 0)
        }
        menu.refreshFexBuilds()
        finishFexRefresh()
        assertEquals(activity.getString(R.string.comp_nightlies_unreachable), ShadowToast.getTextOfLatestToast())
        assertEquals(1, snapshots)
        assertFalse(menu.compAutoChecking)
    }

    @Test
    fun supersededFexRefreshCannotStartTheUpdaterOrReportAnOldFailure() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menu = ComponentsMenu(activity, Handler(Looper.getMainLooper()))
        val oldStarted = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        var snapshots = 0
        componentsCatalogReader = { _, force, wanted ->
            if (force && wanted == setOf("fex")) {
                oldStarted.countDown()
                check(releaseOld.await(5, TimeUnit.SECONDS))
                throw java.io.IOException("superseded")
            }
            if (!force) snapshots++
            ComponentsManager.Catalog(emptyList(), 2)
        }
        try {
            menu.refreshFexBuilds()
            assertTrue(oldStarted.await(5, TimeUnit.SECONDS))
            menu.refreshComponentCatalog()
        } finally {
            releaseOld.countDown()
            finishFexRefresh()
        }
        assertEquals(0, snapshots)
        assertNull(ShadowToast.getTextOfLatestToast())
        assertFalse(menu.compAutoChecking)
    }

    private fun finishFexRefresh() {
        waitForWorker("components-catalog")
        waitForWorker("component-updates")
        waitForWorker("components")
        waitForWorker("components-fex-picker")
    }

    @Test
    fun preSaveSnapshotCannotRestoreHiddenAvailableRows() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menu = ComponentsMenu(activity, Handler(Looper.getMainLooper()))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val staleDone = CountDownLatch(1)
        val refreshedDone = CountDownLatch(1)
        val stale = ComponentsManager.CatalogItem(
            "stale.wcp", "dxvk", "Dxvk-Linux",
            "https://github.com/droid-deck/droiddeck-components/releases/download/Dxvk-Linux/stale.wcp",
            1, "sha256:${"a".repeat(64)}",
        )
        componentsCatalogReader = { _, force, components ->
            if (!force) {
                assertEquals(ComponentsManager.COMPONENTS.toSet(), components)
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                staleDone.countDown()
                ComponentsManager.Catalog(listOf(stale), 1)
            } else {
                assertEquals(setOf("dxvk"), components)
                refreshedDone.countDown()
                ComponentsManager.Catalog(emptyList(), 2)
            }
        }

        menu.refreshComponents()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        menu.sourcesChanged("dxvk")
        assertTrue(refreshedDone.await(5, TimeUnit.SECONDS))
        waitForWorker("components-catalog")
        release.countDown()
        assertTrue(staleDone.await(5, TimeUnit.SECONDS))
        waitForWorker("components")
        assertTrue(menu.compCatalog.isEmpty())
    }

    @Test
    fun manualRefreshShowsRateLimitPopupWhenCachedCatalogIsReturned() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menu = ComponentsMenu(activity, Handler(Looper.getMainLooper()))
        componentsCatalogReader = { _, _, components ->
            assertEquals(ComponentsManager.COMPONENTS.toSet(), components)
            ComponentsManager.Catalog(emptyList(), 123, listOf("source"), rateLimited = true)
        }
        menu.refreshComponentCatalog()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (menu.compChecking && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(!menu.compChecking)
        assertEquals(activity.getString(R.string.sources_github_rate_limited), ShadowToast.getTextOfLatestToast())
        assertEquals(123L, menu.compCatalogAt)
    }

    @Test
    fun sharedRefreshShowsIdenticalFailureOnlyOnceWithoutHidingDistinctErrors() {
        val shown = ArrayList<String>()
        val feedback = SharedRefreshFeedback(shown::add)

        feedback.complete("rate limited")
        feedback.complete("rate limited")

        assertEquals(listOf("rate limited"), shown)

        val distinct = ArrayList<String>()
        val distinctFeedback = SharedRefreshFeedback(distinct::add)
        distinctFeedback.complete("component failure")
        distinctFeedback.complete("proton failure")
        assertEquals(listOf("component failure", "proton failure"), distinct)

        val partial = ArrayList<String>()
        val partialFeedback = SharedRefreshFeedback(partial::add)
        partialFeedback.complete(null)
        partialFeedback.complete("proton failure")
        assertEquals(listOf("proton failure"), partial)
    }

    @Test
    fun sourceSaveRefreshesOnlyThatComponentAndKeepsOtherCachedRows() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menu = ComponentsMenu(activity, Handler(Looper.getMainLooper()))
        val fex = item("fex", "fex.wcp")
        val oldDxvk = item("dxvk", "old-dxvk.wcp")
        val newDxvk = item("dxvk", "new-dxvk.wcp")
        menu.compCatalog = listOf(fex, oldDxvk)
        val refreshed = CountDownLatch(1)
        componentsCatalogReader = { _, force, components ->
            assertTrue(force)
            assertEquals(setOf("dxvk"), components)
            refreshed.countDown()
            ComponentsManager.Catalog(listOf(newDxvk), 456)
        }

        menu.sourcesChanged("dxvk")
        assertTrue(refreshed.await(5, TimeUnit.SECONDS))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (menu.compChecking && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }

        assertEquals(listOf(fex, newDxvk).map { it.id }.toSet(), menu.compCatalog.map { it.id }.toSet())
        assertEquals(456L, menu.compCatalogAt)
    }

    @Test
    fun scopedRefreshSupersedesOnlyItsPartOfAnOverlappingCheckAll() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menu = ComponentsMenu(activity, Handler(Looper.getMainLooper()))
        val allEntered = CountDownLatch(1)
        val releaseAll = CountDownLatch(1)
        val scopedDone = CountDownLatch(1)
        val staleDxvk = item("dxvk", "stale-dxvk.wcp")
        val freshDxvk = item("dxvk", "fresh-dxvk.wcp")
        val fex = item("fex", "fex.wcp")
        componentsCatalogReader = { _, _, components ->
            if (components.size > 1) {
                allEntered.countDown()
                check(releaseAll.await(5, TimeUnit.SECONDS))
                ComponentsManager.Catalog(
                    listOf(staleDxvk, fex), 1, listOf("dxvk:stale-repository"),
                    rateLimited = true, rateLimitedComponents = setOf("dxvk"),
                )
            } else {
                assertEquals(setOf("dxvk"), components)
                scopedDone.countDown()
                ComponentsManager.Catalog(listOf(freshDxvk), 2)
            }
        }

        menu.refreshComponentCatalog()
        assertTrue(allEntered.await(5, TimeUnit.SECONDS))
        menu.sourcesChanged("dxvk")
        assertTrue(scopedDone.await(5, TimeUnit.SECONDS))
        val scopedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (menu.compCatalog.none { it.id == freshDxvk.id } && System.nanoTime() < scopedDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(menu.compChecking)
        releaseAll.countDown()
        val allDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (menu.compChecking && System.nanoTime() < allDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }

        assertFalse(menu.compChecking)
        assertEquals(setOf(freshDxvk.id, fex.id), menu.compCatalog.map { it.id }.toSet())
        assertNull(ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun delayedCacheReadCannotReplaceACompletedForcedRefresh() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menu = ComponentsMenu(activity, Handler(Looper.getMainLooper()))
        val forcedEntered = CountDownLatch(1)
        val releaseForced = CountDownLatch(1)
        val cacheEntered = CountDownLatch(1)
        val releaseCache = CountDownLatch(1)
        val cacheDone = CountDownLatch(1)
        val stale = item("dxvk", "stale-cache.wcp")
        val fresh = item("dxvk", "fresh-forced.wcp")
        componentsCatalogReader = { _, force, _ ->
            if (force) {
                forcedEntered.countDown()
                check(releaseForced.await(5, TimeUnit.SECONDS))
                ComponentsManager.Catalog(listOf(fresh), 20)
            } else {
                cacheEntered.countDown()
                check(releaseCache.await(5, TimeUnit.SECONDS))
                cacheDone.countDown()
                ComponentsManager.Catalog(listOf(stale), 10)
            }
        }

        menu.refreshComponentCatalog(components = setOf("dxvk"))
        assertTrue(forcedEntered.await(5, TimeUnit.SECONDS))
        menu.refreshComponents()
        assertTrue(cacheEntered.await(5, TimeUnit.SECONDS))
        releaseForced.countDown()
        val forcedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (menu.compCatalog.none { it.id == fresh.id } && System.nanoTime() < forcedDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        releaseCache.countDown()
        assertTrue(cacheDone.await(5, TimeUnit.SECONDS))
        waitForWorker("components")

        assertEquals(listOf(fresh.id), menu.compCatalog.map { it.id })
        assertEquals(20L, menu.compCatalogAt)
    }

    @Test
    fun preRequestCacheReadCannotRestoreRowsAfterANewerForcedFailure() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menu = ComponentsMenu(activity, Handler(Looper.getMainLooper()))
        val cacheEntered = CountDownLatch(1)
        val releaseCache = CountDownLatch(1)
        val cacheDone = CountDownLatch(1)
        val forcedDone = CountDownLatch(1)
        val stale = item("dxvk", "stale-before-failure.wcp")
        componentsCatalogReader = { _, force, _ ->
            if (force) {
                forcedDone.countDown()
                throw java.io.IOException("forced refresh failed")
            }
            cacheEntered.countDown()
            check(releaseCache.await(5, TimeUnit.SECONDS))
            cacheDone.countDown()
            ComponentsManager.Catalog(listOf(stale), 10)
        }

        menu.refreshComponents()
        assertTrue(cacheEntered.await(5, TimeUnit.SECONDS))
        menu.sourcesChanged("dxvk")
        assertTrue(forcedDone.await(5, TimeUnit.SECONDS))
        val forcedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (menu.compChecking && System.nanoTime() < forcedDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertFalse(menu.compChecking)
        assertEquals(activity.getString(R.string.comp_nightlies_unreachable), ShadowToast.getTextOfLatestToast())
        releaseCache.countDown()
        assertTrue(cacheDone.await(5, TimeUnit.SECONDS))
        waitForWorker("components")

        assertTrue(menu.compCatalog.isEmpty())
        assertEquals(10L, menu.compCatalogAt)
        assertEquals(activity.getString(R.string.comp_nightlies_unreachable), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun cacheReadDuringForcedRefreshCanLandFirstButForcedSuccessWins() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menu = ComponentsMenu(activity, Handler(Looper.getMainLooper()))
        val forcedEntered = CountDownLatch(1)
        val releaseForced = CountDownLatch(1)
        val stale = item("dxvk", "temporary-cache.wcp")
        val fresh = item("dxvk", "forced-winner.wcp")
        componentsCatalogReader = { _, force, _ ->
            if (force) {
                forcedEntered.countDown()
                check(releaseForced.await(5, TimeUnit.SECONDS))
                ComponentsManager.Catalog(listOf(fresh), 20)
            } else ComponentsManager.Catalog(listOf(stale), 10)
        }

        menu.refreshComponentCatalog(components = setOf("dxvk"))
        assertTrue(forcedEntered.await(5, TimeUnit.SECONDS))
        menu.refreshComponents()
        val cacheDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (menu.compCatalog.none { it.id == stale.id } && System.nanoTime() < cacheDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertEquals(listOf(stale.id), menu.compCatalog.map { it.id })
        assertTrue(menu.compChecking)
        releaseForced.countDown()
        val forcedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (menu.compChecking && System.nanoTime() < forcedDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }

        assertEquals(listOf(fresh.id), menu.compCatalog.map { it.id })
        assertEquals(20L, menu.compCatalogAt)
    }

    @Test
    fun drawerCacheReadLeavesForcedScopeAloneAndUpdatesOtherComponents() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menu = ComponentsMenu(activity, Handler(Looper.getMainLooper()))
        val forcedEntered = CountDownLatch(1)
        val releaseForced = CountDownLatch(1)
        val fresh = item("dxvk", "fresh-forced.wcp")
        val fex = item("fex", "cached-fex.wcp")
        componentsCatalogReader = { _, force, components ->
            if (force) {
                forcedEntered.countDown()
                releaseForced.await()
                ComponentsManager.Catalog(listOf(fresh), 20)
            } else {
                val cached = listOf(item("dxvk", "stale-drawer-cache.wcp"), fex)
                ComponentsManager.Catalog(cached.filter { it.comp in components }, 10)
            }
        }

        menu.refreshComponentCatalog(components = setOf("dxvk"))
        try {
            assertTrue(forcedEntered.await(5, TimeUnit.SECONDS))
            menu.refreshComponentCatalog(force = false)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (menu.compCatalog.none { it.id == fex.id } && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertEquals(listOf(fex.id), menu.compCatalog.map { it.id })
            assertTrue(menu.compChecking)
        } finally {
            releaseForced.countDown()
            waitForWorker("components-catalog")
        }

        assertFalse(menu.compChecking)
        assertEquals(setOf(fresh.id, fex.id), menu.compCatalog.map { it.id }.toSet())
        assertEquals(20L, menu.compCatalogAt)
    }

    @Test
    fun reopeningDrawerDoesNotSuppressTheForcedRefreshError() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menu = ComponentsMenu(activity, Handler(Looper.getMainLooper()))
        val forcedEntered = CountDownLatch(1)
        val releaseForced = CountDownLatch(1)
        val feedback = ArrayList<String?>()
        componentsCatalogReader = { _, force, _ ->
            if (force) {
                forcedEntered.countDown()
                releaseForced.await()
                throw java.io.IOException("forced refresh failed")
            }
            ComponentsManager.Catalog(listOf(item("dxvk", "drawer-cache.wcp")), 10)
        }

        menu.refreshComponentCatalog(onComplete = feedback::add)
        try {
            assertTrue(forcedEntered.await(5, TimeUnit.SECONDS))
            menu.refreshComponentCatalog(force = false)
        } finally {
            releaseForced.countDown()
            waitForWorker("components-catalog")
        }

        assertFalse(menu.compChecking)
        assertEquals(listOf(activity.getString(R.string.comp_nightlies_unreachable)), feedback)
        assertTrue(menu.compCatalog.isEmpty())
    }

    @Test
    fun laterCheckAllSupersedesAnEarlierScopedRefresh() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menu = ComponentsMenu(activity, Handler(Looper.getMainLooper()))
        val scopedEntered = CountDownLatch(1)
        val releaseScoped = CountDownLatch(1)
        val scoped = item("dxvk", "old-scoped.wcp")
        val allDxvk = item("dxvk", "new-check-all.wcp")
        val fex = item("fex", "check-all-fex.wcp")
        componentsCatalogReader = { _, _, components ->
            if (components.size == 1) {
                scopedEntered.countDown()
                check(releaseScoped.await(5, TimeUnit.SECONDS))
                ComponentsManager.Catalog(listOf(scoped), 10)
            } else ComponentsManager.Catalog(listOf(allDxvk, fex), 20)
        }

        menu.refreshComponentCatalog(components = setOf("dxvk"))
        assertTrue(scopedEntered.await(5, TimeUnit.SECONDS))
        menu.refreshComponentCatalog()
        val allDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (menu.compCatalog.none { it.id == allDxvk.id } && System.nanoTime() < allDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        try {
            assertFalse(menu.compChecking)
        } finally {
            releaseScoped.countDown()
            waitForWorker("components-catalog")
            waitForWorker("components-fex-picker")
        }

        assertEquals(setOf(allDxvk.id, fex.id), menu.compCatalog.map { it.id }.toSet())
        assertEquals(20L, menu.compCatalogAt)
    }

    private fun item(comp: String, file: String) = ComponentsManager.CatalogItem(
        file, comp, "${comp.replaceFirstChar { it.uppercase() }}-Linux",
        "https://github.com/droid-deck/droiddeck-components/releases/download/test/$file",
        1, "sha256:${comp.first().code.toString(16).repeat(64).take(64)}",
    )

    private fun waitForWorker(name: String) {
        joinWorker(name)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun joinWorker(name: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (Thread.getAllStackTraces().keys.any { it.name == name && it.isAlive } && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertFalse(Thread.getAllStackTraces().keys.any { it.name == name && it.isAlive })
    }
}
