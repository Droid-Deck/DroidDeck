package com.droiddeck.launcher

import android.app.Activity
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.compose.ui.geometry.Rect
import com.droiddeck.launcher.frontend.AutoComponents
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.NativeGuest
import com.droiddeck.launcher.session.ExperimentalProtons
import com.droiddeck.launcher.session.Onboarding
import com.droiddeck.launcher.session.ProtonExtras
import com.droiddeck.launcher.session.SessionSnapshots
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.session.SessionPhase
import com.droiddeck.launcher.session.LoadingState
import com.droiddeck.launcher.ui.LaunchOrigin
import com.droiddeck.launcher.ui.Motion
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ProtonMenuAutoTest {
    private val online = AutoComponents.online
    private val constrained = AutoComponents.unfavourable
    private val firstRunHeldBack = AutoComponents.firstRunHeldBack
    private lateinit var activity: Activity
    private lateinit var menu: ProtonMenu
    private lateinit var root: File
    private val attempts = mutableListOf<String>()
    private var idle = true

    @Before fun setup() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        root = LinuxRuntime.rootDir(activity)
        for (path in listOf("usr/bin/gamescope", "usr/local/bin/droiddeck-session", "opt/android-host/proot", "opt/android-host/loader")) {
            File(root, path).apply { parentFile!!.mkdirs(); writeText("") }
        }
        AutoComponents.online = { true }
        AutoComponents.unfavourable = { false }
        AutoComponents.firstRunHeldBack = { false }
        SessionState.running = false
        SessionState.phase = SessionPhase.IDLE
        SessionState.stopRequested = false
        ProtonMenu.tidyLeft = emptySet()
        LaunchOrigin.take()
        LaunchOrigin.flooding = null
        val latest = JSONObject()
        for (tool in ProtonExtras.tools) latest.put(tool.id, JSONObject()
            .put("tag", "${tool.prefix}-11-12").put("at", System.currentTimeMillis()))
        File(activity.filesDir, "proton-latest.json").writeText(latest.toString())
        menu = ProtonMenu(activity, Handler(Looper.getMainLooper())) { idle }
        menu.protonBusyId = null
        menu.protonProblem = null
        menu.protonStage = null
        menu.protonPercent = -1
        menu.experimentalRefresh = { emptyList() }
        menu.experimentalReleases = emptyList()
        menu.installer = { tool, _, progress ->
            progress("Installing ${tool.name}", 50)
            install("${tool.prefix}-11-12")
            null
        }
    }

    @After fun reset() {
        menu.protonBusyId = null
        menu.protonProblem = null
        menu.protonStage = null
        menu.protonPercent = -1
        AutoComponents.online = online
        AutoComponents.unfavourable = constrained
        AutoComponents.firstRunHeldBack = firstRunHeldBack
        SessionState.running = false
        SessionState.savingSnapshot = false
        SessionState.phase = SessionPhase.IDLE
        SessionState.stopRequested = false
        SessionSnapshots.hostDir(activity).deleteRecursively()
        ProtonMenu.tidyLeft = emptySet()
        LaunchOrigin.take()
        LaunchOrigin.flooding = null
    }

    private fun install(name: String): File = File(root, "root/.local/share/Steam/compatibilitytools.d/$name").apply {
        mkdirs()
        File(this, "toolmanifest.vdf").writeText("\"manifest\" { \"commandline\" \"/proton %verb%\" }")
        File(this, "compatibilitytool.vdf").writeText("\"from_oslist\" \"windows\"")
        File(this, "proton").apply { writeText(""); setExecutable(true) }
        val installs = File(activity.filesDir, "proton-extras.json")
        val recorded = if (installs.isFile) JSONObject(installs.readText()) else JSONObject()
        installs.writeText(recorded.put(name, name).toString())
    }

    private fun prerelease(tag: String) = ExperimentalProtons.Release(tag, "$tag.tar.xz", "https://github.com/o/r/releases/download/$tag/$tag.tar.xz", null, 1L)

    private fun recreatedMenu(refreshes: AtomicInteger, tag: String) = ProtonMenu(activity, Handler(Looper.getMainLooper())) { idle }.apply {
        installer = menu.installer
        latestCheck = { false }
        experimentalRefresh = {
            refreshes.incrementAndGet()
            listOf(prerelease(tag))
        }
    }

    @Test
    fun aRefreshTheUserAskedForSkipsTheHourlyWait() {
        idle = false
        val asked = java.util.concurrent.LinkedBlockingQueue<Boolean>()
        menu.latestCheck = { force -> asked.add(force); false }
        menu.experimentalRefresh = { listOf(prerelease("found")) }
        menu.checkUpdates(force = true)
        waitUntil { menu.experimentalReleases.map { it.tag } == listOf("found") }
        assertEquals(listOf(true), asked.toList())
    }

    @Test
    fun aRefreshPressedDuringACheckRunsAfterIt() {
        idle = false
        val asked = java.util.concurrent.LinkedBlockingQueue<Boolean>()
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        menu.latestCheck = { force -> asked.add(force); false }
        menu.experimentalRefresh = {
            started.countDown()
            gate.await(5, TimeUnit.SECONDS)
            listOf(prerelease("check-${asked.size}"))
        }
        menu.checkUpdates()
        assertTrue(started.await(5, TimeUnit.SECONDS))
        menu.checkUpdates(force = true)
        menu.checkUpdates(force = true)
        gate.countDown()
        waitUntil { menu.experimentalReleases.map { it.tag } == listOf("check-2") }
        assertEquals(listOf(false, true), asked.toList())
    }

    @Test
    fun aRefreshPressedInARecreatedMenuIsFinishedByThatMenu() {
        idle = false
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val asked = java.util.concurrent.LinkedBlockingQueue<String>()
        menu.latestCheck = { force -> asked.add("old $force"); false }
        menu.experimentalRefresh = {
            started.countDown()
            gate.await(5, TimeUnit.SECONDS)
            emptyList()
        }
        menu.checkUpdates()
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val recreated = ProtonMenu(Robolectric.buildActivity(Activity::class.java).setup().get(), Handler(Looper.getMainLooper())) { false }
        recreated.latestCheck = { force -> asked.add("new $force"); false }
        recreated.experimentalRefresh = { listOf(prerelease("found")) }
        recreated.checkUpdates(force = true)
        gate.countDown()
        waitUntil { recreated.experimentalReleases.map { it.tag } == listOf("found") }
        assertEquals(listOf("old false", "new true"), asked.toList())
    }

    @Test
    fun aRecreatedMenuJoinsTheRunningRefresh() {
        idle = false
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val refreshes = AtomicInteger()
        menu.latestCheck = { false }
        menu.experimentalRefresh = {
            started.countDown()
            gate.await(5, TimeUnit.SECONDS)
            listOf(prerelease("first"))
        }
        menu.checkUpdates()
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val recreated = recreatedMenu(refreshes, "second")
        recreated.checkUpdates()
        gate.countDown()
        waitUntil { recreated.experimentalReleases.map { it.tag } == listOf("first") }
        assertEquals(0, refreshes.get())
        recreated.checkUpdates()
        waitUntil { recreated.experimentalReleases.map { it.tag } == listOf("second") }
        assertEquals(1, refreshes.get())
    }

    @Test
    fun theOpenScreenInstallsAnUpdateFoundByAClosedOne() {
        val tool = ProtonExtras.tools.first { it.id == ProtonExtras.OWN }
        install("${tool.prefix}-11-12")
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val closed = ProtonMenu(controller.get(), Handler(Looper.getMainLooper())) { idle }
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        closed.latestCheck = {
            started.countDown()
            gate.await(5, TimeUnit.SECONDS)
            val latest = File(activity.filesDir, "proton-latest.json")
            latest.writeText(JSONObject(latest.readText()).put(tool.id, JSONObject().put("tag", "${tool.prefix}-11-13").put("at", System.currentTimeMillis())).toString())
            true
        }
        closed.experimentalRefresh = { emptyList() }
        val installs = java.util.concurrent.LinkedBlockingQueue<String>()
        closed.installer = { _, _, _ -> installs.add("closed"); null }
        menu.installer = { it, _, _ -> installs.add("open ${it.id}"); install("${it.prefix}-11-13"); null }
        closed.checkUpdates(force = true)
        assertTrue(started.await(5, TimeUnit.SECONDS))
        controller.pause().stop().destroy()
        menu.checkUpdates()
        gate.countDown()
        waitUntil { installs.isNotEmpty() }
        assertEquals("open ${tool.id}", installs.first())
    }

    @Test
    fun aClosedScreenDoesNotTakeOverARunningRefresh() {
        idle = false
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val asked = java.util.concurrent.LinkedBlockingQueue<String>()
        menu.latestCheck = { force -> asked.add("open $force"); false }
        menu.experimentalRefresh = {
            started.countDown()
            gate.await(5, TimeUnit.SECONDS)
            listOf(prerelease(if (asked.size == 1) "found" else "again"))
        }
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val closed = ProtonMenu(controller.get(), Handler(Looper.getMainLooper())) { idle }
        closed.latestCheck = { force -> asked.add("closed $force"); false }
        closed.experimentalRefresh = { emptyList() }
        menu.checkUpdates()
        assertTrue(started.await(5, TimeUnit.SECONDS))
        controller.pause().stop().destroy()
        closed.checkUpdates(force = true)
        gate.countDown()
        waitUntil { menu.experimentalReleases.map { it.tag } == listOf("found") }
        menu.checkUpdates()
        waitUntil { menu.experimentalReleases.map { it.tag } == listOf("again") }
        assertEquals(listOf("open false", "open false"), asked.toList())
    }

    @Test
    fun theOpenScreenHearsOfABuildRemovedByAClosedOne() {
        idle = false
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val told = java.util.concurrent.LinkedBlockingQueue<String>()
        val retired = File(root, "root/.local/share/Steam/compatibilitytools.d/Experimental-retired").apply {
            mkdirs()
            File(this, ".droiddeck-experimental.json").writeText("{}")
        }
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val closed = ProtonMenu(controller.get(), Handler(Looper.getMainLooper()), onRemoved = { told.add("closed") }) { idle }
        closed.refreshProtons()
        closed.latestCheck = { false }
        closed.experimentalRefresh = {
            started.countDown()
            gate.await(5, TimeUnit.SECONDS)
            retired.deleteRecursively()
            emptyList()
        }
        val open = ProtonMenu(activity, Handler(Looper.getMainLooper()), onRemoved = { told.add("open") }) { idle }
        closed.checkUpdates()
        assertTrue(started.await(5, TimeUnit.SECONDS))
        controller.pause().stop().destroy()
        open.checkUpdates()
        gate.countDown()
        waitUntil { told.isNotEmpty() }
        assertEquals(listOf("open"), told.toList())
    }

    @Test
    fun aFinishedRefreshIsPublishedBeforeTheNextOneStarts() {
        idle = false
        val finished = CountDownLatch(1)
        val refreshes = AtomicInteger()
        menu.experimentalReleases = emptyList()
        menu.latestCheck = { false }
        menu.experimentalRefresh = {
            finished.countDown()
            listOf(prerelease("older"))
        }
        menu.checkUpdates()
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        val recreated = recreatedMenu(refreshes, "newer")
        repeat(20) {
            recreated.checkUpdates()
            Thread.sleep(10)
        }
        assertEquals(0, refreshes.get())
        assertTrue(recreated.experimentalReleases.isEmpty())
        waitUntil { recreated.experimentalReleases.map { it.tag } == listOf("older") }
        recreated.checkUpdates()
        waitUntil { recreated.experimentalReleases.map { it.tag } == listOf("newer") }
        assertEquals(1, refreshes.get())
    }

    private fun waitUntil(done: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(10)
        }
        fail("Proton work did not finish")
    }

    @Test fun aCachedCheckUpdatesOnlyInstalledFamiliesAndReplacesOlderDroidDeckProton() {
        val older = install("DroidDeck-Proton-11-11.1")
        val request = File(root, "root/.local/share/droiddeck-compat/request.json").apply {
            parentFile!!.mkdirs()
            writeText("{\"seq\":1,\"dir\":\"DroidDeck-Proton-11-11.1\",\"valve\":false}")
        }
        assertFalse(ProtonExtras.checkLatest(activity))
        menu.checkUpdates()
        waitUntil { menu.protonRows.singleOrNull { it.id == "droiddeck" }?.installed == "DroidDeck-Proton-11-12" && menu.protonBusyId == null && !older.exists() }
        assertEquals(listOf("DroidDeck-Proton-11-12"), ProtonExtras.installedAll(activity, ProtonExtras.tools.first { it.id == "droiddeck" }))
        assertEquals("DroidDeck-Proton-11-12", JSONObject(request.readText()).getString("dir"))
        assertTrue(ProtonExtras.installedAll(activity, ProtonExtras.tools.first { it.id == "ge" }).isEmpty())
        assertTrue(ProtonExtras.installedAll(activity, ProtonExtras.tools.first { it.id == "cachyos" }).isEmpty())
    }

    @Test fun downloadsWaitForTheSessionNetworkPowerAndOtherInstallWork() {
        install("DroidDeck-Proton-11-11.1")
        menu.installer = { tool, _, _ -> attempts.add(tool.id); "failed" }
        SessionState.running = true
        menu.ensureAutoUpdates()
        SessionState.running = false
        SessionState.phase = SessionPhase.STOPPING
        menu.ensureAutoUpdates()
        SessionState.phase = SessionPhase.IDLE
        AutoComponents.online = { false }
        menu.ensureAutoUpdates()
        AutoComponents.online = { true }
        AutoComponents.firstRunHeldBack = { true }
        menu.ensureAutoUpdates()
        AutoComponents.firstRunHeldBack = { false }
        idle = false
        menu.ensureAutoUpdates()
        assertNull(menu.protonBusyId)
        assertTrue(attempts.isEmpty())
        idle = true
        menu.ensureAutoUpdates()
        waitUntil { menu.protonBusyId == null }
        assertEquals(listOf("droiddeck"), attempts)
    }

    @Test fun aWarmDeviceStillUpdates() {
        install("DroidDeck-Proton-11-11.1")
        AutoComponents.unfavourable = { true }
        menu.ensureAutoUpdates()
        waitUntil { menu.protonBusyId == null && ProtonExtras.installedAll(activity, ProtonExtras.tools.first { it.id == "droiddeck" }) == listOf("DroidDeck-Proton-11-12") }
    }

    @Test fun anUpdateHeldBackRetriesByItselfOnceTheHoldClears() {
        install("DroidDeck-Proton-11-11.1")
        menu.installer = { tool, _, _ -> attempts.add(tool.id); install("${tool.prefix}-11-12"); null }
        SessionState.running = true
        menu.ensureAutoUpdates()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ProtonMenu.AUTO_UPDATE_RETRY_MS))
        assertTrue(attempts.isEmpty())
        SessionState.running = false
        AutoComponents.firstRunHeldBack = { true }
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ProtonMenu.AUTO_UPDATE_RETRY_MS))
        assertTrue(attempts.isEmpty())
        AutoComponents.firstRunHeldBack = { false }
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ProtonMenu.AUTO_UPDATE_RETRY_MS))
        waitUntil { menu.protonBusyId == null && attempts.isNotEmpty() }
        assertEquals(listOf("droiddeck"), attempts)
    }

    @Test fun nothingToUpdateStopsTheRetries() {
        install("DroidDeck-Proton-11-12")
        val checks = AtomicInteger()
        AutoComponents.firstRunHeldBack = { checks.incrementAndGet(); false }
        SessionState.running = true
        menu.ensureAutoUpdates()
        SessionState.running = false
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(3 * ProtonMenu.AUTO_UPDATE_RETRY_MS))
        assertEquals(0, checks.get())
        assertNull(menu.protonBusyId)
    }

    @Test fun aRealFailureDuringALaunchYieldStaysAFailure() {
        install("DroidDeck-Proton-11-11.1")
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        menu.installer = { tool, _, _ ->
            attempts.add(tool.id)
            entered.countDown()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            "checksum mismatch"
        }
        menu.ensureAutoUpdates()
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        menu.yieldToLaunch()
        release.countDown()
        waitUntil { menu.protonBusyId == null }
        assertEquals("checksum mismatch", menu.protonProblem)
        assertEquals("DroidDeck-Proton-11-12", activity.getSharedPreferences("proton-auto-updates", android.content.Context.MODE_PRIVATE).getString("droiddeck.tag", null))
    }

    @Test fun aRecreatedLauncherCanStillCancelTheAutomaticUpdate() {
        install("DroidDeck-Proton-11-11.1")
        val entered = java.util.concurrent.CountDownLatch(1)
        menu.installer = { tool, cancelled, _ ->
            attempts.add(tool.id)
            if (attempts.size > 1) {
                install("${tool.prefix}-11-12")
                null
            } else {
                entered.countDown()
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                while (!cancelled.asBoolean && System.nanoTime() < deadline) Thread.sleep(10)
                if (cancelled.asBoolean) activity.getString(R.string.pextra_interrupted) else "not cancelled"
            }
        }
        menu.ensureAutoUpdates()
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        ProtonMenu(activity, Handler(Looper.getMainLooper())).yieldToLaunch()
        waitUntil { menu.protonBusyId == null && attempts.size == 2 }
        assertNull(menu.protonProblem)
        assertEquals(listOf("DroidDeck-Proton-11-12"), ProtonExtras.installedAll(activity, ProtonExtras.tools.first { it.id == "droiddeck" }))
    }

    private fun savedSession(id: String) = File(SessionSnapshots.hostDir(activity), id).apply {
        mkdirs()
        File(this, "set").writeText("saved")
        File(this, "meta.json").writeText(JSONObject().put("build", BuildConfig.SOURCE_COMMIT).put("savedAt", 1L).toString())
    }

    @Test fun anInstalledBuildIsNeverPlacedAgain() {
        install("DroidDeck-Proton-11-11.1")
        val tool = ProtonExtras.tools.first { it.id == "droiddeck" }
        assertTrue(ProtonExtras.installedAlready(activity, tool, "DroidDeck-Proton-11-11.1"))
        assertFalse(ProtonExtras.installedAlready(activity, tool, "DroidDeck-Proton-11-12"))
        install("DroidDeck-Proton 11-7.5")
        assertTrue(ProtonExtras.installedAlready(activity, tool, "DroidDeck-Proton-11-7.5"))
        install("DroidDeck-Proton-nightly")
        assertTrue(ProtonExtras.installedAlready(activity, tool, "DroidDeck-Proton-nightly"))
        assertFalse(ProtonExtras.installedAlready(activity, tool, "DroidDeck-Proton-beta"))
        val broken = install("DroidDeck-Proton-11-9")
        assertTrue(File(broken, "proton").delete())
        assertFalse(ProtonExtras.installedAlready(activity, tool, "DroidDeck-Proton-11-9"))
        assertEquals("DroidDeck-Proton-11-12", ProtonExtras.update(activity, tool))
        ProtonExtras.settleLatest(activity, tool, "DroidDeck-Proton-11-11.1")
        assertNull(ProtonExtras.update(activity, tool))
    }

    @Test fun aSavedSessionKeepsItsProtonBuildUntilItIsGone() {
        val older = install("DroidDeck-Proton-11-11.1")
        menu.installer = { tool, _, _ -> attempts.add(tool.id); install("${tool.prefix}-11-12"); null }
        val slot = savedSession("fA")
        assertTrue(SessionSnapshots.any(activity))
        // the update installs beside the saved session's build, and the tidy waits
        menu.ensureAutoUpdates()
        waitUntil { menu.protonBusyId == null && attempts.isNotEmpty() }
        assertEquals(listOf("droiddeck"), attempts)
        assertTrue(older.isDirectory)
        menu.ensureAutoUpdates()
        assertNull(menu.protonBusyId)
        assertTrue(older.isDirectory)
        // the window between the session's end and its slot being in place counts as saved as well
        slot.deleteRecursively()
        SessionState.savingSnapshot = true
        menu.ensureAutoUpdates()
        assertNull(menu.protonBusyId)
        assertTrue(older.isDirectory)
        SessionState.savingSnapshot = false
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ProtonMenu.AUTO_UPDATE_RETRY_MS))
        waitUntil { menu.protonBusyId == null && !older.exists() }
        assertEquals(listOf("DroidDeck-Proton-11-12"), ProtonExtras.installedAll(activity, ProtonExtras.tools.first { it.id == "droiddeck" }))
        assertEquals(listOf("droiddeck"), attempts)
    }

    @Test fun aTidyThatCannotFinishDoesNotHoldBackUpdatesOrRepeat() {
        val older = install("DroidDeck-Proton-11-11.2")
        File(older, "user_settings.py").writeText("mine")
        // carrying the settings over fails: the older build is kept
        java.nio.file.Files.createSymbolicLink(File(install("DroidDeck-Proton-11-12"), "user_settings.py").toPath(),
            File(root, "missing/dir/user_settings.py").toPath())
        install("GE-Proton11-11")
        menu.installer = { tool, _, _ -> attempts.add(tool.id); "failed" }
        menu.ensureAutoUpdates()
        waitUntil { menu.protonBusyId == null && attempts.isNotEmpty() }
        assertTrue(older.isDirectory)
        assertEquals(setOf("DroidDeck-Proton-11-11.2"), ProtonMenu.tidyLeft)
        assertEquals(listOf("ge"), attempts)
        attempts.clear()
        // the same builds are not tidied again on the next call
        menu.ensureAutoUpdates()
        assertNotEquals(ProtonExtras.OWN, menu.protonBusyId)
        waitUntil { menu.protonBusyId == null }
        assertTrue(older.isDirectory)
    }

    @Test fun aBionicInstallClearsTheSetupProtonFailureOnlyWhenItSucceeds() {
        NativeGuest.hook(root).apply { parentFile!!.mkdirs(); writeText("") }
        File(root, "usr/lib/ld-linux-aarch64.so.1").writeText("")
        Onboarding.fail(Onboarding.Step.PROTON, "download failed")
        menu.installer = { _, _, _ -> "failed" }
        menu.installProton(ProtonExtras.BIONIC)
        waitUntil { menu.protonBusyId == null }
        assertEquals("download failed", Onboarding.failed.value[Onboarding.Step.PROTON])
        menu.installer = { tool, _, _ -> install("${tool.prefix}-14.1-r223"); null }
        menu.installProton(ProtonExtras.BIONIC)
        waitUntil { menu.protonBusyId == null }
        assertFalse(Onboarding.Step.PROTON in Onboarding.failed.value)
        assertTrue(Onboarding.facts.value.proton)
    }

    @Test fun aFinishedInstallStartsTheComponentCheckAndAFailedOneDoesNot() {
        var checks = 0
        val watched = ProtonMenu(activity, Handler(Looper.getMainLooper()), onInstalled = { checks++ }) { idle }
        watched.installer = { tool, _, _ -> install("${tool.prefix}-11-12"); null }
        watched.installProton("droiddeck")
        waitUntil { watched.protonBusyId == null && checks == 1 }
        assertEquals(1, checks)
        watched.installer = { _, _, _ -> "failed" }
        watched.installProton("ge")
        waitUntil { watched.protonBusyId == null }
        assertEquals(1, checks)
    }

    @Test fun aFailedUpdateDoesNotLoopOrBlockOtherInstalledFamilies() {
        val ge = install("GE-Proton11-11")
        install("DroidDeck-Proton-11-11.1")
        menu.installer = { tool, _, _ ->
            attempts.add(tool.id)
            if (tool.id == "ge") throw IllegalStateException("download failed")
            install("${tool.prefix}-11-12")
            null
        }
        menu.ensureAutoUpdates()
        waitUntil { menu.protonBusyId == null }
        menu.ensureAutoUpdates()
        waitUntil { menu.protonBusyId == null }
        assertEquals(listOf("ge", "droiddeck"), attempts)
        assertTrue(ge.isDirectory)
        assertEquals(listOf("DroidDeck-Proton-11-12"), ProtonExtras.installedAll(activity, ProtonExtras.tools.first { it.id == "droiddeck" }))
        assertNull(menu.protonStage)
        assertEquals(-1, menu.protonPercent)
    }

    @Test fun anUninstalledRuntimeOrCurrentProtonDoesNotStartADownload() {
        install("DroidDeck-Proton-11-12")
        menu.installer = { tool, _, _ -> attempts.add(tool.id); null }
        menu.ensureAutoUpdates()
        assertTrue(attempts.isEmpty())
        install("GE-Proton11-11")
        File(root, "usr/bin/gamescope").delete()
        menu.ensureAutoUpdates()
        assertTrue(attempts.isEmpty())
        assertNull(menu.protonBusyId)
    }

    @Test fun aFailedReleaseIsNotRetriedAfterRecreatingTheLauncher() {
        install("DroidDeck-Proton-11-11.1")
        menu.installer = { tool, _, _ -> attempts.add(tool.id); "failed" }
        menu.ensureAutoUpdates()
        waitUntil { menu.protonBusyId == null }
        val recreated = Robolectric.buildActivity(Activity::class.java).setup().get()
        val next = ProtonMenu(recreated, Handler(Looper.getMainLooper()))
        next.installer = { tool, _, _ -> attempts.add(tool.id); "failed" }
        next.ensureAutoUpdates()
        assertNull(next.protonBusyId)
        assertEquals(listOf("droiddeck"), attempts)
    }

    @Test fun automaticUpdatesWaitForEveryNonEndedSessionPhaseEvenWhenRunningIsFalse() {
        install("DroidDeck-Proton-11-11.1")
        for (phase in SessionPhase.entries.filter { it != SessionPhase.IDLE && it != SessionPhase.FAILED }) {
            SessionState.phase = phase
            menu.ensureAutoUpdates()
            assertNull("Must wait during $phase", menu.protonBusyId)
        }
        SessionState.phase = SessionPhase.FAILED
        menu.ensureAutoUpdates()
        waitUntil { menu.protonBusyId == null }
        assertEquals("DroidDeck-Proton-11-12", ProtonExtras.installed(activity, ProtonExtras.tools.first { it.id == "droiddeck" }))
    }

    @Test fun droidDeckProtonIsInstalledWhenMissingUnlessTheUserRemovedIt() {
        menu.installer = { tool, _, _ -> attempts.add(tool.id); install("${tool.prefix}-11-12"); null }
        ProtonExtras.setDeclined(activity, true)
        menu.ensureAutoUpdates()
        assertNull(menu.protonBusyId)
        assertTrue(attempts.isEmpty())
        ProtonExtras.setDeclined(activity, false)
        menu.ensureAutoUpdates()
        waitUntil { menu.protonBusyId == null }
        assertEquals(listOf("droiddeck"), attempts)
        assertEquals("DroidDeck-Proton-11-12", ProtonExtras.installed(activity, ProtonExtras.tools.first { it.id == "droiddeck" }))
        assertTrue(ProtonExtras.installedAll(activity, ProtonExtras.tools.first { it.id == "ge" }).isEmpty())
        menu.removeProton("droiddeck")
        waitUntil { menu.protonBusyId == null }
        assertTrue(ProtonExtras.declined(activity))
        menu.installer = { _, _, _ -> "failed" }
        menu.installProton("droiddeck")
        waitUntil { menu.protonBusyId == null }
        assertTrue(ProtonExtras.declined(activity))
        menu.installer = { tool, _, _ -> install("${tool.prefix}-11-12"); null }
        menu.installProton("droiddeck")
        waitUntil { menu.protonBusyId == null }
        assertFalse(ProtonExtras.declined(activity))
    }

    @Test fun aFailedAutomaticInstallKeepsTheLaunchRequestAndAManualOneTakesIt() {
        install("DroidDeck-Proton-11-12")
        val requests = File(root, "root/.dd-proton-extra").apply { writeText("ge\nanticheat\n") }
        val antiCheat = ProtonExtras.tools.first { it.id == ProtonExtras.ANTICHEAT }
        ProtonExtras.setDeclined(activity, false, ProtonExtras.ANTICHEAT)
        menu.installer = { tool, _, _ -> attempts.add(tool.id); "failed" }
        menu.ensureAutoUpdates()
        waitUntil { menu.protonBusyId == null }
        assertEquals(listOf(ProtonExtras.ANTICHEAT), attempts)
        assertTrue(ProtonExtras.queued(activity, antiCheat))
        assertEquals("ge\nanticheat\n", requests.readText())
        menu.installProton(ProtonExtras.ANTICHEAT)
        waitUntil { menu.protonBusyId == null }
        assertFalse(ProtonExtras.queued(activity, antiCheat))
        assertEquals("ge\n", requests.readText())
        requests.delete()
    }

    @Test fun aPendingAnimatedLaunchPreventsAnAutomaticInstall() {
        install("DroidDeck-Proton-11-11.1")
        val launcher = Robolectric.buildActivity(FrontEndActivity::class.java).get()
        val protons = ReflectionHelpers.getField<ProtonMenu>(launcher, "protons")
        protons.installer = { tool, _, _ -> attempts.add(tool.id); "failed" }
        Motion.refresh(launcher)
        LaunchOrigin.mark(Rect(0f, 0f, 100f, 100f), "game")
        launcher.startActivity(Intent(launcher, SessionActivity::class.java))
        assertNotNull(ReflectionHelpers.callInstanceMethod<Any?>(launcher, "getFlood"))
        assertNull(shadowOf(launcher).nextStartedActivity)
        protons.ensureAutoUpdates()
        assertNull(protons.protonBusyId)
        assertTrue(attempts.isEmpty())
    }

    @Test fun anAnimatedLaunchRechecksTheProtonInstallGuardBeforeStarting() {
        val launcher = Robolectric.buildActivity(FrontEndActivity::class.java).get()
        Motion.refresh(launcher)
        LaunchOrigin.mark(Rect(0f, 0f, 100f, 100f), "game")
        launcher.startActivity(Intent(launcher, SessionActivity::class.java))
        val pending = requireNotNull(ReflectionHelpers.callInstanceMethod<Any?>(launcher, "getFlood"))
        ReflectionHelpers.getField<ProtonMenu>(launcher, "protons").protonBusyId = "droiddeck"
        FrontEndActivity::class.java.getDeclaredMethod("launchFlooded", pending.javaClass)
            .apply { isAccessible = true }.invoke(launcher, pending)
        assertNull(shadowOf(launcher).nextStartedActivity)
        assertNull(ReflectionHelpers.callInstanceMethod<Any?>(launcher, "getFlood"))
        assertNull(LaunchOrigin.flooding)
    }

    @Test fun aCancellationDuringTeardownCannotPublishIdleEarly() {
        val session = watchCancellation(SessionPhase.STOPPING)
        assertEquals(SessionPhase.STOPPING, SessionState.phase)
        assertTrue(SessionState.stopRequested)
        assertFalse(session.isFinishing)
    }

    @Test fun cancellationBeforeSessionStartupStillFinishesTheActivity() {
        val session = watchCancellation(SessionPhase.PREPARING)
        assertEquals(SessionPhase.IDLE, SessionState.phase)
        assertFalse(SessionState.stopRequested)
        assertTrue(session.isFinishing)
    }

    private fun watchCancellation(phase: SessionPhase): SessionActivity {
        val session = Robolectric.buildActivity(SessionActivity::class.java).get()
        ReflectionHelpers.setField(session, "loading", LoadingState(session).apply { visible = false })
        SessionState.phase = phase
        SessionState.stopRequested = true
        try {
            ReflectionHelpers.callInstanceMethod<Void>(session, "watchSession")
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            ReflectionHelpers.setField(session, "watching", false)
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
        }
        return session
    }
}
