package com.droiddeck.launcher

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkInfo
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.gpu.DriverBundle
import com.droiddeck.launcher.gpu.DriverPairs
import com.droiddeck.launcher.gpu.GpuInfo
import com.droiddeck.launcher.gpu.GpuInfo.Family
import com.droiddeck.launcher.gpu.LinuxVulkanDriverManager
import com.droiddeck.launcher.gpu.TpUbwcHint
import com.droiddeck.launcher.gpu.TurnipDriver
import com.droiddeck.launcher.gpu.TurnipReleases
import com.droiddeck.launcher.gpu.VulkanInfo
import com.droiddeck.launcher.gpu.SystemVulkanDriver
import com.droiddeck.launcher.session.QuestExperimental
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.wayland.CompositorHost
import org.json.JSONArray
import org.json.JSONObject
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, shadows = [DriverMenusAutoTest.XclipseDriver::class, DriverMenusAutoTest.FailingDownloader::class])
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

    @Implements(Downloader::class)
    class FailingDownloader {
        companion object {
            var beforeFailure: () -> Unit = {}
            @JvmStatic @Implementation fun downloadFile(
                url: String, destination: File, resume: Boolean, expectedSha256: String?, progress: java.util.function.Consumer<Float>?,
            ): Boolean {
                beforeFailure()
                throw java.io.IOException("no download in tests")
            }
        }
    }

    @Before fun reset() {
        XclipseDriver.enabled = false
        FailingDownloader.beforeFailure = {}
        ReflectionHelpers.setStaticField(DriverMenus::class.java, "lastAutoCheck", 0L)
        ReflectionHelpers.setStaticField(DriverMenus::class.java, "autoNote", null)
        ReflectionHelpers.setStaticField(TpUbwcHint::class.java, "resolved", false)
        ReflectionHelpers.setStaticField(TpUbwcHint::class.java, "cached", null)
        ReflectionHelpers.setStaticField(TpUbwcHint::class.java, "activeMode", null)
        RuntimeEnvironment.getApplication().getSharedPreferences("session", Context.MODE_PRIVATE)
            .edit().clear().commit()
        ShadowBuild.setModel("Quest 3")
        ShadowBuild.setDevice("eureka")
    }

    @Test fun unsupportedXclipseFallsBackThroughAutoAndFlagsDisplayRestart() {
        XclipseDriver.enabled = true
        ShadowBuild.setModel("Generic phone")
        ShadowBuild.setDevice("generic")
        ReflectionHelpers.setStaticField(VulkanInfo::class.java, "cached", mapOf("device" to "Xclipse 540"))
        val originalFetch = TurnipReleases.fetch
        TurnipReleases.fetch = { _, _, _ -> "[]" }
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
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
            TurnipReleases.fetch = originalFetch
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

    private fun library(libc: String) = ByteArray(64).also {
        byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1).copyInto(it)
        it[18] = 0xB7.toByte()
    } + libc.toByteArray() + ByteArray(1)

    private fun bundleZip(context: Context): Uri {
        val manifest = JSONObject()
            .put("package", "PanVK Mali JM").put("version", "1.0").put("tag", "panvk-mali-jm")
            .put("drivers", JSONObject()
                .put("android", JSONObject().put("path", "android"))
                .put("linux", JSONObject().put("path", "linux")))
        val file = File.createTempFile("bundle", ".zip", context.cacheDir)
        ZipOutputStream(file.outputStream()).use { z ->
            fun put(name: String, data: ByteArray) { z.putNextEntry(ZipEntry(name)); z.write(data); z.closeEntry() }
            put("manifest.json", manifest.toString().toByteArray())
            put("android/meta.json", JSONObject().put("name", "PanVK Mali JM").put("libraryName", "libvulkan_freedreno.so").toString().toByteArray())
            put("android/libvulkan_freedreno.so", library("libc.so"))
            put("linux/meta.json", JSONObject().put("name", "PanVK Mali JM").toString().toByteArray())
            put("linux/libvulkan_freedreno.so", library("libc.so.6"))
        }
        return Uri.fromFile(file)
    }

    private fun setCachedMaliJmPair(context: Context, assetName: String = "PanVK-JM-Pair.zip", extraPair: String? = null, bundled: Boolean = true) {
        val asset = JSONObject()
            .put("source", TurnipReleases.NON_ADRENO_LABEL).put("tag", "panvk-mali-jm")
            .put("name", assetName).put("url", "https://example/$assetName")
            .put("size", 1L).put("linux", false).put("label", "Android + Linux · PanVK Mali JM")
            .put("sha256", "0".repeat(64)).put("pair", DriverPairs.NAD_MALI_JM)
            .put("bundle", bundled).put("id", 1L).put("updated_at", "2026-01-01T00:00:00Z")
        val stored = JSONObject().put("assets", JSONArray().put(asset).also { assets ->
                extraPair?.let { assets.put(JSONObject(asset.toString()).put("pair", it).put("name", "extra.zip").put("tag", "extra").put("id", 2L)) }
            })
            .put("latest", JSONArray()).put("failed", JSONArray())
            .put("checkedAt", System.currentTimeMillis())
        context.getSharedPreferences("turnip_releases", Context.MODE_PRIVATE)
            .edit().putString("latest", stored.toString()).commit()
    }

    private fun prepareActiveMaliJmPair(assetName: String = "PanVK-JM-Pair.zip"): Pair<Activity, DriverMenus> {
        ShadowBuild.setModel("Generic phone")
        ShadowBuild.setDevice("generic")
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val bundle = DriverBundle.install(activity, bundleZip(activity))
        setCachedMaliJmPair(activity, assetName)
        TurnipReleases.recordDownload(activity, TurnipReleases.cached(activity)!!.assets.first(), bundle.id)
        SessionPrefs.setGpuDriverMode(activity, SessionPrefs.GPU_DRIVERS_AUTO)
        SessionPrefs.setAndroidDriver(activity, TurnipDriver.AUTO)
        SessionPrefs.setLinuxDriver(activity, bundle.linuxId)
        val menus = DriverMenus(activity, Handler(Looper.getMainLooper()))
        ReflectionHelpers.setField(menus, "gpu", GpuInfo("Mali-G78", 78, Family.MALI_JM, "", false))
        menus.refreshDrivers()
        return activity to menus
    }

    private fun autoWith(installed: Boolean, saver: Boolean, metered: Boolean): Pair<Activity, DriverMenus> {
        val (activity, menus) = prepareActiveMaliJmPair()
        if (installed) setCachedMaliJmPair(activity, "PanVK-Mali-JM-Pair.zip")
        else {
            SessionPrefs.setLinuxDriver(activity, "")
            setCachedMaliJmPair(activity, "PanVK-New-Pair.zip")
        }
        shadowOf(activity.getSystemService(PowerManager::class.java)).setIsPowerSaveMode(saver)
        shadowOf(activity.getSystemService(ConnectivityManager::class.java)).setActiveNetworkInfo(ShadowNetworkInfo.newInstance(
            NetworkInfo.DetailedState.CONNECTED,
            if (metered) ConnectivityManager.TYPE_MOBILE else ConnectivityManager.TYPE_WIFI, 0, true, NetworkInfo.State.CONNECTED,
        ))
        shadowOf(activity.getSystemService(ConnectivityManager::class.java)).setDefaultNetworkActive(true)
        menus.ensureAuto(force = false)
        settle(menus)
        return activity to menus
    }

    private fun settle(menus: DriverMenus) {
        for (i in 0..60) {
            shadowOf(Looper.getMainLooper()).idle()
            if (!menus.releaseChecking && menus.pairBusy == null) return
            Thread.sleep(50)
        }
        throw AssertionError("driver work still pending: checking=${menus.releaseChecking} busy=${menus.pairBusy}")
    }

    @Test fun aMissingFirstPairIsNotHeldBackByBatterySaver() {
        val (_, menus) = autoWith(installed = false, saver = true, metered = false)
        assertEquals("${DriverPairs.NAD_MALI_JM} failed: no download in tests", DriverMenus.autoNote)
        assertTrue(menus.autoStatus.isNotEmpty())
    }

    @Test fun aMissingFirstPairWaitsOnAMeteredNetworkAndSaysWhy() {
        val (activity, menus) = autoWith(installed = false, saver = false, metered = true)
        val pair = DriverPairs.from(TurnipReleases.cached(activity)).single { it.key == DriverPairs.NAD_MALI_JM }
        assertEquals(activity.getString(R.string.drivers_auto_waits_for_network, pair.name, pair.version), menus.autoStatus)
        assertEquals("${DriverPairs.NAD_MALI_JM} waits: battery saver false, thermal status 0, metered true", DriverMenus.autoNote)
    }

    @Test fun anUpdateStillWaitsForBatterySaver() {
        val (activity, menus) = autoWith(installed = true, saver = true, metered = false)
        val linux = SessionPrefs.linuxDriver(activity)
        assertTrue(DriverMenus.autoNote!!, DriverMenus.autoNote!!.contains("waits: battery saver true"))
        assertTrue(LinuxVulkanDriverManager(activity).isInstalled(linux))
        assertNull(menus.pairBusy)
    }

    @Test fun aFailedFirstPairIsTriedAgainAfterAMinuteAndAnUpdateAfterAnHour() {
        for ((installed, wait) in listOf(false to DriverMenus.FIRST_PAIR_CHECK_INTERVAL_MS, true to DriverMenus.RELEASE_CHECK_INTERVAL_MS)) {
            val (_, menus) = autoWith(installed, saver = true, metered = false)
            fun checkedAfter(ms: Long): Boolean {
                val before = System.currentTimeMillis() - ms
                ReflectionHelpers.setStaticField(DriverMenus::class.java, "lastAutoCheck", before)
                menus.ensureAuto(force = false)
                settle(menus)
                return ReflectionHelpers.getStaticField<Long>(DriverMenus::class.java, "lastAutoCheck") != before
            }
            assertFalse(checkedAfter(wait - 5_000))
            assertTrue(checkedAfter(wait + 1_000))
        }
    }

    private fun reopened(activity: Activity) = DriverMenus(activity, Handler(Looper.getMainLooper())).also {
        ReflectionHelpers.setField(it, "gpu", GpuInfo("Mali-G78", 78, Family.MALI_JM, "", false))
        it.refreshDrivers()
        it.ensureAuto(force = false)
    }

    @Test fun reopeningTheScreenDoesNotSkipTheFirstPairGap() {
        val (activity, _) = autoWith(installed = false, saver = true, metered = false)
        val menus = reopened(activity)
        assertFalse(menus.releaseChecking)
        assertNull(menus.pairBusy)
    }

    @Test fun reopeningTheScreenStillShowsTheStatusOfAnInstalledPair() {
        val (activity, _) = autoWith(installed = true, saver = true, metered = false)
        val menus = reopened(activity)
        settle(menus)
        assertTrue(menus.autoStatus.isNotEmpty())
    }

    @Test fun oneInstalledHalfDoesNotHoldBackTheFirstPair() {
        val (activity, menus) = autoWith(installed = true, saver = true, metered = false)
        val linux = SessionPrefs.linuxDriver(activity)
        ReflectionHelpers.setField(menus, "gpu", GpuInfo("Adreno 740", 740, Family.A7XX, "", false))
        setCachedMaliJmPair(activity, extraPair = "${DriverPairs.DD_TURNIP}:DD-Turnip-v9")
        ReflectionHelpers.setStaticField(DriverMenus::class.java, "lastAutoCheck", 0L)
        menus.ensureAuto(force = false)
        settle(menus)
        assertTrue(DriverMenus.autoNote!!, DriverMenus.autoNote!!.endsWith("failed: no download in tests"))
        assertEquals(linux, SessionPrefs.linuxDriver(activity))
    }

    @Test fun driversPickedByHandAreNeitherCheckedNorReplaced() {
        for (mode in listOf(SessionPrefs.GPU_DRIVERS_MIX, SessionPrefs.GPU_DRIVERS_MANUAL)) {
            val (activity, menus) = prepareActiveMaliJmPair()
            SessionPrefs.setGpuDriverMode(activity, mode)
            SessionPrefs.setAndroidDriver(activity, "chosen-display")
            val linux = SessionPrefs.linuxDriver(activity)
            menus.ensureAuto(force = false)
            assertFalse(menus.releaseChecking)
            assertNull(menus.pairBusy)
            assertEquals("chosen-display", SessionPrefs.androidDriver(activity))
            assertEquals(linux, SessionPrefs.linuxDriver(activity))
        }
    }

    @Test fun anIncompletePairIsNoted() {
        for ((force, state) in listOf(false to "failed sources: none", true to "check failed: offline")) {
            val (activity, menus) = prepareActiveMaliJmPair()
            setCachedMaliJmPair(activity, bundled = false)
            ReflectionHelpers.setStaticField(VulkanInfo::class.java, "cached", null)
            val original = TurnipReleases.fetch
            TurnipReleases.fetch = { _, _, _ -> throw java.io.IOException("offline") }
            try {
                menus.ensureAuto(force = force)
                settle(menus)
                assertEquals("${DriverPairs.NAD_MALI_JM} incomplete in the list; $state", DriverMenus.autoNote)
            } finally { TurnipReleases.fetch = original }
        }
    }

    @Test fun aMissingPairIsNotedWithTheSourcesThatFailed() {
        for ((repo, failed) in listOf("nonadreno" to TurnipReleases.NON_ADRENO_LABEL, "Drivers-CI" to "DroidDeck", null to "none")) {
            val (activity, menus) = prepareActiveMaliJmPair()
            activity.getSharedPreferences("turnip_releases", Context.MODE_PRIVATE).edit().clear().commit()
            ReflectionHelpers.setStaticField(VulkanInfo::class.java, "cached", null)
            val original = TurnipReleases.fetch
            TurnipReleases.fetch = { _, _, url -> if (repo != null && repo in url) throw java.io.IOException("offline") else "[]" }
            try {
                menus.ensureAuto(force = true)
                settle(menus)
                assertEquals("${DriverPairs.NAD_MALI_JM} not in the list; failed sources: $failed", DriverMenus.autoNote)
            } finally { TurnipReleases.fetch = original }
        }
    }

    @Test fun aPairHeldByASessionIsTriedAsSoonAsTheSessionEnds() {
        val (activity, menus) = prepareActiveMaliJmPair()
        setCachedMaliJmPair(activity, "PanVK-New-Pair.zip")
        try {
            menus.ensureAuto(force = false)
            SessionState.running = true
            settle(menus)
            assertEquals("${DriverPairs.NAD_MALI_JM} waits for the session to end", DriverMenus.autoNote)
            SessionState.running = false
            menus.ensureAuto(force = false)
            assertTrue(menus.releaseChecking)
            settle(menus)
        } finally { SessionState.running = false }
    }

    @Test fun leavingAutoClearsTheNote() {
        val (_, menus) = autoWith(installed = false, saver = true, metered = false)
        menus.setMode(auto = false)
        assertNull(DriverMenus.autoNote)
    }

    @Test fun aDownloadThatFailsAfterLeavingAutoIsNotNoted() {
        val left = java.util.concurrent.CountDownLatch(1)
        FailingDownloader.beforeFailure = { left.await(5, java.util.concurrent.TimeUnit.SECONDS) }
        val (activity, menus) = prepareActiveMaliJmPair()
        SessionPrefs.setLinuxDriver(activity, "")
        setCachedMaliJmPair(activity, "PanVK-New-Pair.zip")
        val original = TurnipReleases.fetch
        TurnipReleases.fetch = { _, _, _ -> throw java.io.IOException("offline") }
        try {
            menus.ensureAuto(force = true)
            for (i in 0..60) {
                shadowOf(Looper.getMainLooper()).idle()
                if (menus.pairBusy != null) break
                Thread.sleep(50)
            }
            assertEquals("${DriverPairs.NAD_MALI_JM} installing", DriverMenus.autoNote)
            menus.setMode(auto = false)
            left.countDown()
            settle(menus)
            assertNull(DriverMenus.autoNote)
        } finally { TurnipReleases.fetch = original }
    }

    @Test fun deletingTheInstalledPairClearsTheNote() {
        val (activity, menus) = prepareActiveMaliJmPair()
        menus.ensureAuto(force = false)
        settle(menus)
        assertEquals("${DriverPairs.NAD_MALI_JM} installed", DriverMenus.autoNote)
        menus.deleteDriver(SessionPrefs.linuxDriver(activity), linux = true)
        assertNull(DriverMenus.autoNote)
    }

    @Test fun activeRecommendedPairWithNullRefreshFailureShowsCheckFailureStatus() {
        val (activity, menus) = prepareActiveMaliJmPair()
        val original = TurnipReleases.fetch
        TurnipReleases.fetch = { _, _, _ -> throw java.io.IOException(null as String?) }
        try {
            menus.ensureAuto(force = true)
            for (i in 0..40) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(50)
                shadowOf(Looper.getMainLooper()).idle()
                if (!menus.releaseChecking) break
            }
            assertEquals(activity.getString(R.string.drivers_up_to_date_check_failed, TurnipReleases.NON_ADRENO_LABEL), menus.autoStatus)
        } finally { TurnipReleases.fetch = original }
    }

    @Test fun activeRecommendedPairWithSuccessfulRefreshShowsCurrentStatus() {
        val (activity, menus) = prepareActiveMaliJmPair()
        menus.ensureAuto(force = false)
        for (i in 0..40) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(50)
            shadowOf(Looper.getMainLooper()).idle()
            if (!menus.releaseChecking) break
        }
        assertEquals(activity.getString(R.string.upd_current_status), menus.autoStatus)
    }

    @Test fun activeRecommendedPairWithSuccessfulForcedRefreshShowsCurrentStatus() {
        val (activity, menus) = prepareActiveMaliJmPair("PanVK-Mali-JM-Pair.zip")
        val asset = TurnipReleases.cached(activity)!!.assets.single()
        val releases = JSONArray().put(JSONObject()
            .put("tag_name", asset.tag)
            .put("assets", JSONArray().put(JSONObject()
                .put("name", asset.name).put("browser_download_url", asset.url)
                .put("digest", "sha256:" + asset.sha256).put("size", 1L)
                .put("id", 1L).put("updated_at", "2026-01-01T00:00:00Z"))))
        val original = TurnipReleases.fetch
        val requests = java.util.concurrent.atomic.AtomicInteger()
        TurnipReleases.fetch = { _, _, url ->
            if (url.contains("droiddeck-nonadreno-drivers/releases")) {
                requests.incrementAndGet()
                releases.toString()
            } else "[]"
        }
        try {
            menus.ensureAuto(force = true)
            for (i in 0..40) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(50)
                shadowOf(Looper.getMainLooper()).idle()
                if (!menus.releaseChecking) break
            }
            assertFalse(menus.releaseChecking)
            assertTrue(requests.get() > 0)
            assertTrue(TurnipReleases.cached(activity)!!.failed.isEmpty())
            assertEquals(activity.getString(R.string.upd_current_status), menus.autoStatus)
        } finally { TurnipReleases.fetch = original }
    }


    private fun menusRecordingRouteChanges(activity: Activity, seen: MutableList<String>) =
        DriverMenus(activity, Handler(Looper.getMainLooper())).also {
            it.onRouteChanged = { seen += SessionPrefs.linuxDriver(activity) + "|" + SessionPrefs.androidDriver(activity) }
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
