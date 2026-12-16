package com.droiddeck.launcher

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.droiddeck.launcher.artifact.RepositorySources
import com.droiddeck.launcher.session.QuestExperimental
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.gpu.TpUbwcHint
import com.droiddeck.launcher.gpu.TurnipDriver
import com.droiddeck.launcher.gpu.TurnipReleases
import com.droiddeck.launcher.gpu.VulkanInfo
import com.droiddeck.launcher.gpu.SystemVulkanDriver
import com.droiddeck.launcher.ui.DriverRow
import com.droiddeck.launcher.wayland.CompositorHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLooper
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, shadows = [DriverMenusAutoTest.XclipseDriver::class])
class DriverMenusAutoTest {
    @Implements(SystemVulkanDriver::class)
    class XclipseDriver {
        companion object {
            var enabled = false
            @JvmStatic @Implementation fun isPowerVr() = enabled
            @JvmStatic @Implementation fun isXclipse() = enabled
            @JvmStatic @Implementation fun gpuName() = if (enabled) "Xclipse" else "PowerVR"
        }
    }

    @Before fun reset() {
        XclipseDriver.enabled = false
        ReflectionHelpers.setStaticField(TpUbwcHint::class.java, "resolved", false)
        ReflectionHelpers.setStaticField(TpUbwcHint::class.java, "cached", null)
        ReflectionHelpers.setStaticField(TpUbwcHint::class.java, "activeMode", null)
        RuntimeEnvironment.getApplication().getSharedPreferences("session", Context.MODE_PRIVATE)
            .edit().clear().commit()
        File(RuntimeEnvironment.getApplication().filesDir, "repository-sources").deleteRecursively()
        ShadowBuild.setModel("Quest 3")
        ShadowBuild.setDevice("eureka")
    }

    @Test fun unsupportedXclipseFallsBackThroughAutoAndFlagsDisplayRestart() {
        XclipseDriver.enabled = true
        ShadowBuild.setModel("Generic phone")
        ShadowBuild.setDevice("generic")
        ReflectionHelpers.setStaticField(VulkanInfo::class.java, "cached", mapOf("device" to "Xclipse 540"))
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        TurnipReleases.saveSources(activity, TurnipReleases.sources(activity).map { it.copy(hidden = true) })
        SessionPrefs.setGpuDriverMode(activity, SessionPrefs.GPU_DRIVERS_AUTO)
        SessionPrefs.setAndroidDriver(activity, "old-display")
        SessionPrefs.setLinuxDriver(activity, "old-linux")
        SessionPrefs.setGpuAutoInstalled(activity, setOf("old-display", "old-linux"))
        ReflectionHelpers.setStaticField(CompositorHost::class.java, "started", true)
        CompositorHost.displayChoice = "old-display"
        try {
            val menus = DriverMenus(activity, Handler(Looper.getMainLooper()))
            menus.ensureAuto(force = true)
            val deadline = System.currentTimeMillis() + 10000
            while (menus.releaseChecking && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
                ShadowLooper.idleMainLooper()
            }
            assertFalse(menus.releaseChecking)
            assertEquals(activity.getString(R.string.drivers_powervr_builtin), menus.autoStatus)
            assertEquals(TurnipDriver.AUTO, SessionPrefs.androidDriver(activity))
            assertEquals("", SessionPrefs.linuxDriver(activity))
            assertTrue(menus.restartPending)
        } finally {
            ReflectionHelpers.setStaticField(VulkanInfo::class.java, "cached", null)
            ReflectionHelpers.setStaticField(CompositorHost::class.java, "started", false)
            CompositorHost.displayChoice = null
            XclipseDriver.enabled = false
        }
    }

    @Test fun pickingTheAutoDisplayHandsBothHalvesToAuto() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        SessionPrefs.setGpuDriverMode(activity, SessionPrefs.GPU_DRIVERS_MIX)
        SessionPrefs.setAndroidDriver(activity, "chosen-display")
        SessionPrefs.setLinuxDriver(activity, "chosen-linux")
        val menus = DriverMenus(activity, Handler(Looper.getMainLooper()))
        menus.selectDriver(TurnipDriver.AUTO, linux = false)
        assertEquals(SessionPrefs.GPU_DRIVERS_AUTO, SessionPrefs.gpuDriverMode(activity))
        assertEquals(QuestExperimental.DRIVER, SessionPrefs.androidDriver(activity))
        assertEquals("", SessionPrefs.linuxDriver(activity))
    }

    @Test fun pickingTheAutoDisplayWithNoPairForTheGpuStillPutsTheDisplayOnAuto() {
        ShadowBuild.setModel("Generic phone")
        ShadowBuild.setDevice("generic")
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        SessionPrefs.setGpuDriverMode(activity, SessionPrefs.GPU_DRIVERS_MIX)
        SessionPrefs.setAndroidDriver(activity, "chosen-display")
        SessionPrefs.setLinuxDriver(activity, "chosen-linux")
        DriverMenus(activity, Handler(Looper.getMainLooper())).selectDriver(TurnipDriver.AUTO, linux = false)
        assertEquals(SessionPrefs.GPU_DRIVERS_AUTO, SessionPrefs.gpuDriverMode(activity))
        assertEquals(TurnipDriver.AUTO, SessionPrefs.androidDriver(activity))
        assertEquals("chosen-linux", SessionPrefs.linuxDriver(activity))
    }

    @Test fun selectingAutoUsesTheQuestPairWithoutStartingADownload() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        SessionPrefs.setGpuDriverMode(activity, SessionPrefs.GPU_DRIVERS_MANUAL)
        SessionPrefs.setAndroidDriver(activity, "chosen-display")
        SessionPrefs.setLinuxDriver(activity, "chosen-linux")
        val menus = DriverMenus(activity, Handler(Looper.getMainLooper()))
        menus.setMode(true)
        assertEquals(QuestExperimental.DRIVER, SessionPrefs.androidDriver(activity))
        assertEquals("", SessionPrefs.linuxDriver(activity))
        assertEquals(activity.getString(R.string.drivers_using_quest), menus.autoStatus)
        assertFalse(menus.releaseChecking)
        assertNull(menus.pairBusy)
        menus.ensureAuto(force = true)
        assertFalse(menus.releaseChecking)
    }

    @Test fun openingManualDriverSettingsRetainsTheSelectedPair() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        SessionPrefs.setGpuDriverMode(activity, SessionPrefs.GPU_DRIVERS_MANUAL)
        SessionPrefs.setAndroidDriver(activity, "chosen-display")
        SessionPrefs.setLinuxDriver(activity, "chosen-linux")
        DriverMenus(activity, Handler(Looper.getMainLooper())).ensureAuto(force = true)
        assertEquals("chosen-display", SessionPrefs.androidDriver(activity))
        assertEquals("chosen-linux", SessionPrefs.linuxDriver(activity))
    }

    @Test fun savingDriverSourcesChecksRemoteMetadataWithoutChangingTheSelection() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        SessionPrefs.setGpuDriverMode(activity, SessionPrefs.GPU_DRIVERS_MANUAL)
        SessionPrefs.setAndroidDriver(activity, "chosen-display")
        SessionPrefs.setLinuxDriver(activity, "chosen-linux")
        val menus = DriverMenus(activity, Handler(Looper.getMainLooper()))
        val checked = CountDownLatch(1)
        menus.releaseRefresher = {
            checked.countDown()
            TurnipReleases.Check(emptyList(), emptyList(), emptyList(), 123L)
        }

        menus.sourcesChanged()
        assertTrue(checked.await(5, TimeUnit.SECONDS))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (menus.releaseChecking && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }

        assertEquals("chosen-display", SessionPrefs.androidDriver(activity))
        assertEquals("chosen-linux", SessionPrefs.linuxDriver(activity))
        assertFalse(menus.releaseChecking)
        assertNull(menus.pairBusy)
    }

    @Test fun switchingToManualDuringAutoCheckStillRefreshesChangedSources() {
        editSourcesDuringAutoCheck(switchToManual = true)
    }

    @Test fun editingSourcesDuringAutoCheckClearsAutoProgressAndKeepsSelections() {
        editSourcesDuringAutoCheck(switchToManual = false)
    }

    private fun editSourcesDuringAutoCheck(switchToManual: Boolean) {
        XclipseDriver.enabled = true
        ShadowBuild.setModel("Generic phone")
        ShadowBuild.setDevice("generic")
        ReflectionHelpers.setStaticField(VulkanInfo::class.java, "cached", mapOf("device" to "Xclipse 540"))
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        SessionPrefs.setGpuDriverMode(activity, SessionPrefs.GPU_DRIVERS_AUTO)
        val menus = DriverMenus(activity, Handler(Looper.getMainLooper()))
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        var checks = 0
        menus.releaseRefresher = {
            if (++checks == 1) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            TurnipReleases.Check(emptyList(), emptyList(), emptyList(), 123L)
        }
        try {
            menus.ensureAuto(force = true)
            assertTrue(started.await(5, TimeUnit.SECONDS))
            if (switchToManual) menus.setMode(auto = false)
            SessionPrefs.setAndroidDriver(activity, "chosen-display")
            SessionPrefs.setLinuxDriver(activity, "chosen-linux")
            menus.sourcesChanged()
            release.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (menus.releaseChecking && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertFalse(menus.releaseChecking)
            assertEquals(2, checks)
            assertEquals("", menus.autoStatus)
            assertEquals("chosen-display", SessionPrefs.androidDriver(activity))
            assertEquals("chosen-linux", SessionPrefs.linuxDriver(activity))
        } finally {
            release.countDown()
            ReflectionHelpers.setStaticField(VulkanInfo::class.java, "cached", null)
            XclipseDriver.enabled = false
        }
    }

    @Test fun sameFilenameFromTwoSourcesResolvesBySourceQualifiedIdentity() {
        val first = TurnipReleases.Asset(
            "first", "v1", "driver.zip", "https://github.com/first/repo/releases/download/v1/driver.zip", 1, false, "first",
            "a".repeat(64), sourceId = "source-a", assetId = 11,
        )
        val second = TurnipReleases.Asset(
            "second", "v1", "driver.zip", "https://github.com/second/repo/releases/download/v1/driver.zip", 1, false, "second",
            "b".repeat(64), sourceId = "source-b", assetId = 22,
        )
        assertEquals(second, releaseAssetById(listOf(first, second), second.id))
    }

    @Test fun sourceChangeAfterAdoptionRollsBackOnlyTheFreshDriverWithoutReplacingItsPriorRecord() {
        val app: Context = RuntimeEnvironment.getApplication()
        val builtIns = TurnipReleases.sourceBuiltIns()
        val source = RepositorySources.visible(app, TurnipReleases.SOURCE_SCOPE, builtIns).first()
        val generation = RepositorySources.generation(app, TurnipReleases.SOURCE_SCOPE, builtIns)
        val installed = mutableSetOf("existing-driver", "fresh-driver")
        var recorded = "existing-driver"
        RepositorySources.save(app, TurnipReleases.SOURCE_SCOPE, builtIns,
            RepositorySources.list(app, TurnipReleases.SOURCE_SCOPE, builtIns).map {
                if (it.id == source.id) it.copy(hidden = true) else it
            })

        assertTrue(runCatching {
            finishRemoteDriverInstall(
                app, source.id, generation,
                rollback = { installed.remove("fresh-driver") },
                record = { recorded = "fresh-driver" },
            )
        }.isFailure)
        assertEquals(setOf("existing-driver"), installed)
        assertEquals("existing-driver", recorded)
    }

    @Test fun recordingRemoteDriverDownloadExcludesConcurrentSourceChanges() {
        val app: Context = RuntimeEnvironment.getApplication()
        val builtIns = TurnipReleases.sourceBuiltIns()
        val source = RepositorySources.visible(app, TurnipReleases.SOURCE_SCOPE, builtIns).first()
        val generation = RepositorySources.generation(app, TurnipReleases.SOURCE_SCOPE, builtIns)
        val enteredRecord = CountDownLatch(1)
        val releaseRecord = CountDownLatch(1)
        val edited = RepositorySources.list(app, TurnipReleases.SOURCE_SCOPE, builtIns).map {
            if (it.id == source.id) it.copy(hidden = true) else it
        }
        val errors = ConcurrentLinkedQueue<Throwable>()
        var recorded = false

        val installer = thread {
            runCatching {
                finishRemoteDriverInstall(app, source.id, generation, rollback = { error("unexpected rollback") }) {
                    check(Thread.holdsLock(RepositorySources.lock))
                    enteredRecord.countDown()
                    check(releaseRecord.await(10, TimeUnit.SECONDS))
                    recorded = true
                }
            }.onFailure { errors.add(it) }
        }
        val policy = thread(start = false) {
            runCatching { RepositorySources.save(app, TurnipReleases.SOURCE_SCOPE, builtIns, edited) }
                .onFailure { errors.add(it) }
        }
        try {
            assertTrue(enteredRecord.await(5, TimeUnit.SECONDS))
            policy.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            fun waitingOnPolicyLock() = policy.state == Thread.State.BLOCKED && policy.stackTrace.any {
                it.className == RepositorySources::class.java.name && it.methodName == "save"
            }
            while (policy.isAlive && !waitingOnPolicyLock() && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue("source save never blocked on the policy lock", waitingOnPolicyLock())
        } finally {
            releaseRecord.countDown()
        }
        installer.join(2_000)
        policy.join(2_000)

        assertFalse(installer.isAlive)
        assertFalse(policy.isAlive)
        assertTrue(errors.toString(), errors.isEmpty())
        assertTrue(recorded)
        assertTrue(RepositorySources.visible(app, TurnipReleases.SOURCE_SCOPE, builtIns).none { it.id == source.id })
    }

    @Test fun driverMenusCanBeConstructedBeforeActivityContextIsAttached() {
        val menus = DriverMenus(Activity(), Handler(Looper.getMainLooper()))
        assertEquals(SessionPrefs.TP_UBWC_AUTO, menus.tpUbwcMode)
    }

    @Test fun refreshingDriversLoadsTheSavedUbwcModeAfterContextAttachment() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        SessionPrefs.setTpUbwcMode(activity, SessionPrefs.TP_UBWC_ON)
        val menus = DriverMenus(activity, Handler(Looper.getMainLooper()))
        menus.refreshDrivers()
        assertEquals(SessionPrefs.TP_UBWC_ON, menus.tpUbwcMode)
        assertFalse(menus.tpUbwcRestartRequired())
    }

    @Test fun changingUbwcBeforeTheFirstSessionDoesNotRequireRestart() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val menus = DriverMenus(activity, Handler(Looper.getMainLooper()))
        menus.refreshDrivers()
        SessionPrefs.setTpUbwcMode(activity, SessionPrefs.TP_UBWC_ON)
        menus.refreshDrivers()
        assertFalse(menus.tpUbwcRestartRequired())
    }

    @Test fun recreatingTheMenuKeepsTheActiveHintRestartWarning() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        TpUbwcHint.forThisDevice(activity)
        SessionPrefs.setTpUbwcMode(activity, SessionPrefs.TP_UBWC_ON)
        val menus = DriverMenus(activity, Handler(Looper.getMainLooper()))
        menus.refreshDrivers()
        assertTrue(menus.tpUbwcRestartRequired())
    }

    private fun menusRecordingRouteChanges(activity: Activity, seen: MutableList<String>) =
        DriverMenus(activity, Handler(Looper.getMainLooper())).also {
            it.onRouteChanged = { seen += SessionPrefs.linuxDriver(activity) + "|" + SessionPrefs.androidDriver(activity) }
        }

    @Test fun aRetiredBundleRowCannotChangeTheModeOrSelectItsOrphanedHalf() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        SessionPrefs.setGpuDriverMode(activity, SessionPrefs.GPU_DRIVERS_AUTO)
        SessionPrefs.setAndroidDriver(activity, "current-display")
        SessionPrefs.setLinuxDriver(activity, "current-linux")
        val menu = DriverMenus(activity, Handler(Looper.getMainLooper()))
        for (linux in listOf(true, false)) {
            val stale = DriverRow("retired", "Retired", "", true, DriverRow.BUNDLE)
            if (linux) menu.linuxRows = listOf(stale) else menu.androidRows = listOf(stale)
            menu.selectDriver(stale.id, linux)
            assertEquals(SessionPrefs.GPU_DRIVERS_AUTO, SessionPrefs.gpuDriverMode(activity))
            assertEquals("current-display", SessionPrefs.androidDriver(activity))
            assertEquals("current-linux", SessionPrefs.linuxDriver(activity))
        }
    }

    @Test fun selectingALinuxDriverReportsTheRouteAfterItIsSaved() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        SessionPrefs.setGpuDriverMode(activity, SessionPrefs.GPU_DRIVERS_MIX)
        val seen = mutableListOf<String>()
        menusRecordingRouteChanges(activity, seen).selectDriver("chosen-linux", linux = true)
        assertEquals("chosen-linux", seen.last().substringBefore("|"))
    }

    @Test fun selectingTheSystemRuntimeReportsTheRouteAfterItIsSaved() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        SessionPrefs.setGpuDriverMode(activity, SessionPrefs.GPU_DRIVERS_MIX)
        SessionPrefs.setLinuxDriver(activity, "chosen-linux")
        val seen = mutableListOf<String>()
        menusRecordingRouteChanges(activity, seen).selectDriver("", linux = true)
        assertEquals("", seen.last().substringBefore("|"))
    }

    @Test fun selectingADisplayDriverReportsTheRouteAfterItIsSaved() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        SessionPrefs.setGpuDriverMode(activity, SessionPrefs.GPU_DRIVERS_MIX)
        val seen = mutableListOf<String>()
        menusRecordingRouteChanges(activity, seen).selectDriver("chosen-display", linux = false)
        assertEquals("chosen-display", seen.last().substringAfter("|"))
    }

    @Test fun pickingTheAutoDisplayReportsTheRouteAfterAutoOwnsIt() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        SessionPrefs.setGpuDriverMode(activity, SessionPrefs.GPU_DRIVERS_MIX)
        SessionPrefs.setLinuxDriver(activity, "chosen-linux")
        val seen = mutableListOf<String>()
        menusRecordingRouteChanges(activity, seen).selectDriver(TurnipDriver.AUTO, linux = false)
        assertEquals("|${QuestExperimental.DRIVER}", seen.last())
    }

    @Test fun turningAutoOnReportsTheRouteAutoChose() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        SessionPrefs.setGpuDriverMode(activity, SessionPrefs.GPU_DRIVERS_MANUAL)
        SessionPrefs.setLinuxDriver(activity, "chosen-linux")
        val seen = mutableListOf<String>()
        menusRecordingRouteChanges(activity, seen).setMode(true)
        assertEquals("|${QuestExperimental.DRIVER}", seen.last())
    }
}
