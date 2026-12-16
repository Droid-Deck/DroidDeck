package com.droiddeck.launcher.gpu

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import com.droiddeck.launcher.BuildConfig
import com.droiddeck.launcher.session.SessionPhase
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionSnapshots
import com.droiddeck.launcher.session.SessionState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class DriverBundleTest {
    private lateinit var context: Context

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "graphics_driver").deleteRecursively()
        File(context.filesDir, LinuxVulkanDriverManager.DIR_NAME).deleteRecursively()
        context.getSharedPreferences("driver_bundles", Context.MODE_PRIVATE).edit().clear().commit()
        SessionPrefs.setAndroidDriver(context, "")
        SessionPrefs.setLinuxDriver(context, "")
    }

    private fun library(libc: String) = ByteArray(64).also {
        byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1).copyInto(it)
        it[18] = 0xB7.toByte()
    } + libc.toByteArray() + ByteArray(1)

    private val manifest = JSONObject()
        .put("package", "DD-Turnip").put("version", "0.1.0").put("tag", "DD-Turnip-v0.1.0")
        .put("drivers", JSONObject()
            .put("android", JSONObject().put("path", "android"))
            .put("linux", JSONObject().put("path", "linux")))

    private fun zip(entries: Map<String, ByteArray>): Uri {
        val file = File.createTempFile("bundle", ".zip", context.cacheDir)
        ZipOutputStream(file.outputStream()).use { z ->
            for ((name, data) in entries) { z.putNextEntry(ZipEntry(name)); z.write(data); z.closeEntry() }
        }
        return Uri.fromFile(file)
    }

    private fun bundle(linuxLibc: String = "libc.so.6", extra: Map<String, ByteArray> = emptyMap()) = zip(mapOf(
        "android/meta.json" to JSONObject().put("name", "DD-Turnip v0.1.0").put("libraryName", "libvulkan_freedreno.so").toString().toByteArray(),
        "android/libvulkan_freedreno.so" to library("libc.so"),
        "linux/meta.json" to JSONObject().put("name", "DD-Turnip v0.1.0").put("driverVersion", "DD-Turnip-v0.1.0").toString().toByteArray(),
        "linux/libvulkan_freedreno.so" to library(linuxLibc),
        "manifest.json" to manifest.toString().toByteArray(),
    ) + extra)

    private fun remoteAsset(sourceId: String, sha: String, assetId: Long, pairKind: String = DriverPairs.NAD_MALI_G710) = TurnipReleases.Asset(
        "Non-Adreno", "panvk-g610", "PanVK-Mali-G610-Pair.zip", "https://example/$sourceId", 9_000_000,
        false, "PanVK", sha, pairKind, bundle = true, sourceId = sourceId,
        repository = "owner/$sourceId", assetId = assetId, pairKind = pairKind,
    )

    @Test fun manifestNeedsBothHalvesInSeparateSafeDirectories() {
        val m = DriverBundle.parseManifest(manifest)!!
        assertEquals("android", m.androidPath)
        assertEquals("linux", m.linuxPath)
        assertNull(DriverBundle.parseManifest(JSONObject().put("drivers", JSONObject().put("android", JSONObject().put("path", "a")))))
        val same = JSONObject(manifest.toString()).apply { getJSONObject("drivers").getJSONObject("linux").put("path", "android/") }
        assertNull(DriverBundle.parseManifest(same))
        val escape = JSONObject(manifest.toString()).apply { getJSONObject("drivers").getJSONObject("linux").put("path", "../x") }
        assertNull(DriverBundle.parseManifest(escape))
    }

    @Test fun singleDriverZipsAreNotBundles() {
        val legacy = zip(mapOf("meta.json" to "{}".toByteArray(), "libvulkan_freedreno.so" to library("libc.so")))
        assertFalse(DriverBundle.isBundle(context, legacy))
        assertTrue(DriverBundle.isBundle(context, bundle()))
    }

    @Test fun installsBothHalvesAndPicksAndDeletesThemTogether() {
        val b = DriverBundle.install(context, bundle())
        assertEquals("DD-Turnip-v0.1.0", b.id)
        assertEquals("DD-Turnip 0.1.0", b.label)
        assertTrue(TurnipDriver(context).isInstalled(b.androidId))
        assertTrue(LinuxVulkanDriverManager(context).isInstalled(b.linuxId))
        assertEquals(b.id, DriverBundle.containing(context, b.linuxId, linux = true)?.id)
        assertEquals(b.id, DriverBundle.containing(context, b.androidId, linux = false)?.id)

        assertNull(DriverBundle.active(context))
        DriverBundle.select(context, b)
        assertEquals(b.androidId, SessionPrefs.androidDriver(context))
        assertEquals(b.linuxId, SessionPrefs.linuxDriver(context))
        assertNotNull(DriverBundle.active(context))

        DriverBundle.remove(context, b)
        assertFalse(TurnipDriver(context).isInstalled(b.androidId))
        assertFalse(LinuxVulkanDriverManager(context).isInstalled(b.linuxId))
        assertEquals("", SessionPrefs.androidDriver(context))
        assertEquals("", SessionPrefs.linuxDriver(context))
        assertTrue(DriverBundle.all(context).isEmpty())
    }

    @Test fun retiredBundleCannotReplaceTheCurrentSelection() {
        val previous = DriverBundle.install(context, bundle(), remoteAsset("source-a", "a".repeat(64), 1))
        val replacement = DriverBundle.install(context, bundle(), remoteAsset("source-a", "b".repeat(64), 2))
        DriverBundle.select(context, replacement)
        DriverBundle.finishRemoteReplacement(context, replacement)
        DriverBundle.retireReplacements(context, activeDisplay = null)

        assertNull(DriverBundle.get(context, previous.id))
        assertFalse(DriverBundle.select(context, previous))
        assertEquals(replacement.id, DriverBundle.active(context)?.id)
    }

    @Test fun autoProtectsThePreviousPairBeforePublishingItsReplacement() {
        val previous = DriverBundle.install(context, bundle(), remoteAsset("source-a", "a".repeat(64), 1))
        val nextAsset = remoteAsset("source-a", "b".repeat(64), 2)
        val next = DriverBundle.install(context, bundle(), nextAsset)
        val pair = DriverPairs.from(TurnipReleases.Check(listOf(nextAsset), emptyList(), emptyList(), 0L)).single()
        assertTrue(DriverBundle.select(context, previous))
        DriverBundle.finishRemoteReplacement(context, next, deferSelection = true)
        val session = context.getSharedPreferences("session", Context.MODE_PRIVATE)
        val trials = context.getSharedPreferences("gpu_auto_trial", Context.MODE_PRIVATE)
        val lock = requireNotNull(DriverBundle::class.java.getDeclaredField("replacementLock").apply { isAccessible = true }.get(null))
        val locked = mutableSetOf<String>()
        var rollbackAtSelection: String? = null
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key != null && Thread.holdsLock(lock)) locked.add(key)
            if (key == "linuxDriver") rollbackAtSelection = AutoDriverTrial.current(context)?.previousLinux
        }
        session.registerOnSharedPreferenceChangeListener(listener)
        trials.registerOnSharedPreferenceChangeListener(listener)
        try {
            val activation = requireNotNull(DriverBundle.activatePair(context,
                DriverBundle.InstalledPair(next), useSystemDisplay = true, auto = pair))
            assertTrue("release" in locked && "linuxDriver" in locked)
            assertEquals(previous.linuxId, rollbackAtSelection)
            assertTrue(previous.linuxId in activation.keep)
            assertEquals(TurnipDriver.AUTO, SessionPrefs.androidDriver(context))
            assertEquals(next.linuxId, SessionPrefs.linuxDriver(context))
            DriverBundle.retireReplacements(context, activeDisplay = null)
            assertNotNull(DriverBundle.get(context, previous.id))
            AutoDriverTrial.rollBack(context, requireNotNull(AutoDriverTrial.current(context)))
            assertEquals(previous.id, DriverBundle.active(context)?.id)
        } finally {
            session.unregisterOnSharedPreferenceChangeListener(listener)
            trials.unregisterOnSharedPreferenceChangeListener(listener)
            AutoDriverTrial.reset(context)
        }
    }

    @Test fun aDelayedPairActivationCannotSelectDriversRetiredByAStandaloneDownload() {
        val source = remoteAsset("source-a", "a".repeat(64), 1)
        val first = DriverBundle.install(context, bundle(), source)
        val pending = DriverBundle.InstalledPair(first)
        val newer = DriverBundle.install(context, bundle(), source)
        DriverBundle.finishRemoteReplacement(context, newer, first.id, deferSelection = true)
        DriverBundle.retireReplacements(context, activeDisplay = null)
        assertNull(DriverBundle.get(context, first.id))

        assertFalse(DriverBundle.selectInstalledPair(context, pending, useSystemDisplay = false))
        assertEquals("", SessionPrefs.androidDriver(context))
        assertEquals("", SessionPrefs.linuxDriver(context))
        val mixed = DriverBundle.InstalledPair(first.androidId, newer.linuxId, newer.id)
        assertFalse(DriverBundle.selectInstalledPair(context, mixed, useSystemDisplay = true))
        assertEquals("", SessionPrefs.androidDriver(context))
        assertEquals("", SessionPrefs.linuxDriver(context))

        assertTrue(DriverBundle.selectInstalledPair(context, DriverBundle.InstalledPair(newer), useSystemDisplay = true))
        assertEquals(TurnipDriver.AUTO, SessionPrefs.androidDriver(context))
        assertEquals(newer.linuxId, SessionPrefs.linuxDriver(context))
    }

    @Test fun aSeparateDriverPairRequiresBothHalvesBeforeChangingEitherSelection() {
        val installed = DriverBundle.install(context, bundle())
        val halves = DriverBundle.InstalledPair(installed.androidId, installed.linuxId)
        assertTrue(DriverBundle.selectInstalledPair(context, halves, useSystemDisplay = false))
        assertEquals(installed.androidId, SessionPrefs.androidDriver(context))
        assertEquals(installed.linuxId, SessionPrefs.linuxDriver(context))

        val incomplete = DriverBundle.InstalledPair(installed.androidId, "gone")
        assertFalse(DriverBundle.selectInstalledPair(context, incomplete, useSystemDisplay = false))
        assertEquals(installed.androidId, SessionPrefs.androidDriver(context))
        assertEquals(installed.linuxId, SessionPrefs.linuxDriver(context))
    }

    @Test fun aDisplayPickedAwayFromABundleTakesItsRuntimeHalfWithIt() {
        val b = DriverBundle.install(context, bundle())
        DriverBundle.select(context, b)
        DriverBundle.selectDisplay(context, TurnipDriver.AUTO)
        assertEquals(TurnipDriver.AUTO, SessionPrefs.androidDriver(context))
        assertEquals("", SessionPrefs.linuxDriver(context))
        assertNull(DriverBundle.active(context))

        DriverBundle.select(context, b)
        DriverBundle.selectDisplay(context, "turnip25.1.0")
        assertEquals("turnip25.1.0", SessionPrefs.androidDriver(context))
        assertEquals("", SessionPrefs.linuxDriver(context))
    }

    @Test fun aDisplayPickOutsideABundleKeepsTheChosenRuntime() {
        SessionPrefs.setLinuxDriver(context, "my-linux-driver")
        SessionPrefs.setAndroidDriver(context, "turnip25.1.0")
        DriverBundle.selectDisplay(context, TurnipDriver.AUTO)
        assertEquals(TurnipDriver.AUTO, SessionPrefs.androidDriver(context))
        assertEquals("my-linux-driver", SessionPrefs.linuxDriver(context))

        val b = DriverBundle.install(context, bundle())
        DriverBundle.select(context, b)
        DriverBundle.selectDisplay(context, b.androidId)
        assertEquals(b.linuxId, SessionPrefs.linuxDriver(context))
    }

    @Test fun aRefusedHalfLeavesNothingInstalled() {
        try {
            DriverBundle.install(context, bundle(linuxLibc = "libc.so"))
            fail("a bionic library in linux/ must be refused")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("glibc"))
        }
        assertTrue(TurnipDriver(context).enumerateImported().isEmpty())
        assertTrue(LinuxVulkanDriverManager(context).enumerateInstalledDrivers().isEmpty())
    }

    @Test fun entriesOutsideTheBundleAreRefused() {
        try {
            DriverBundle.install(context, bundle(extra = mapOf("../escape.so" to ByteArray(4))))
            fail("a zip-slip entry must be refused")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("outside"))
        }
        assertFalse(File(context.cacheDir.parentFile, "escape.so").exists())
    }

    @Test fun twoInstallsOfOneReleaseGetTheirOwnIds() {
        val first = DriverBundle.install(context, bundle())
        val second = DriverBundle.install(context, bundle())
        assertEquals("DD-Turnip-v0.1.0-2", second.id)
        assertEquals(2, DriverBundle.all(context).size)
        assertFalse(first.androidId == second.androidId)
    }

    @Test fun failedNonAdrenoReplacementKeepsTheInstalledPairAndSelection() {
        manifest.put("tag", "PanVK-G610-v1")
        val first = DriverBundle.install(context, bundle())
        DriverBundle.select(context, first)
        try {
            DriverBundle.install(context, bundle(linuxLibc = "libc.so"))
            fail("Accepted a bionic Linux driver")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals(first.id, DriverBundle.active(context)?.id)
        assertTrue(TurnipDriver(context).isInstalled(first.androidId))
        assertTrue(LinuxVulkanDriverManager(context).isInstalled(first.linuxId))
        assertEquals(1, DriverBundle.all(context).size)
    }

    @Test fun localNonAdrenoReplacementKeepsOtherTagsRemoteBundlesAndTheLiveDisplay() {
        for (tag in listOf("PanVK-G610-v1", "RADV-Xclipse-v1")) {
            manifest.put("tag", tag)
            val legacy = DriverBundle.install(context, bundle())
            val registry = context.getSharedPreferences("driver_bundles", Context.MODE_PRIVATE)
            registry.edit().putString(legacy.id, JSONObject(registry.getString(legacy.id, null)!!).apply { remove("tag") }.toString()).commit()
            val remote = DriverBundle.install(context, bundle(), remoteAsset("source-a", "a".repeat(64), 1))
            manifest.put("tag", "$tag-other")
            val other = DriverBundle.install(context, bundle())
            manifest.put("tag", tag)
            val replacement = DriverBundle.install(context, bundle())

            DriverBundle.select(context, legacy)
            DriverBundle.finishLocalReplacement(context, replacement)
            DriverBundle.retireReplacements(context, activeDisplay = null)
            assertNotNull(DriverBundle.get(context, legacy.id))
            DriverBundle.select(context, replacement)
            DriverBundle.retireReplacements(context, activeDisplay = legacy.androidId)
            assertTrue(TurnipDriver(context).isInstalled(legacy.androidId))
            assertTrue(LinuxVulkanDriverManager(context).isInstalled(legacy.linuxId))

            DriverBundle.retireReplacements(context, activeDisplay = null)
            assertNull(DriverBundle.get(context, legacy.id))
            assertFalse(TurnipDriver(context).isInstalled(legacy.androidId))
            assertFalse(LinuxVulkanDriverManager(context).isInstalled(legacy.linuxId))
            assertEquals(replacement.id, DriverBundle.active(context)?.id)
            assertNotNull(DriverBundle.get(context, remote.id))
            assertNotNull(DriverBundle.get(context, other.id))
        }
    }

    @Test fun sameTagBundlesFromTwoSourcesKeepDistinctProvenanceAndMappings() {
        manifest.put("tag", "PanVK-G610-v1")
        val sourceA = remoteAsset("source-a", "a".repeat(64), 1)
        val sourceB = remoteAsset("source-b", "b".repeat(64), 2)
        val first = DriverBundle.install(context, bundle(), sourceA)
        TurnipReleases.recordDownload(context, sourceA, first.id)
        val second = DriverBundle.install(context, bundle(), sourceB)
        TurnipReleases.recordDownload(context, sourceB, second.id)

        assertFalse(first.id == second.id)
        assertEquals(sourceA.sourceId, DriverBundle.get(context, first.id)?.sourceId)
        assertEquals(sourceA.sha256, DriverBundle.get(context, first.id)?.sha256)
        assertEquals(sourceB.sourceId, DriverBundle.get(context, second.id)?.sourceId)
        assertEquals(sourceB.sha256, DriverBundle.get(context, second.id)?.sha256)
        assertEquals(first.id, TurnipReleases.installedId(context, sourceA) { DriverBundle.get(context, it) != null })
        assertEquals(second.id, TurnipReleases.installedId(context, sourceB) { DriverBundle.get(context, it) != null })
    }

    @Test fun rebuiltBundleFromOneSourceDoesNotLeaveTheOldAssetClaimingNewBytes() {
        manifest.put("tag", "PanVK-G610-v1")
        val oldAsset = remoteAsset("source-a", "a".repeat(64), 1)
        val newAsset = remoteAsset("source-a", "b".repeat(64), 2)
        val first = DriverBundle.install(context, bundle(), oldAsset)
        TurnipReleases.recordDownload(context, oldAsset, first.id)
        val second = DriverBundle.install(context, bundle(), newAsset)
        TurnipReleases.recordDownload(context, newAsset, second.id)

        assertFalse(first.id == second.id)
        assertNotNull(DriverBundle.get(context, first.id))
        DriverBundle.finishRemoteReplacement(context, second)
        DriverBundle.retireReplacements(context, activeDisplay = null)
        assertNull(DriverBundle.get(context, first.id))
        assertNull(TurnipReleases.installedId(context, oldAsset) { DriverBundle.get(context, it) != null })
        assertEquals(second.id, TurnipReleases.installedId(context, newAsset) { DriverBundle.get(context, it) != null })
    }

    @Test fun staleSourceDuringRebuildKeepsThePreviousSelectedBundle() {
        manifest.put("tag", "PanVK-G610-v1")
        val oldAsset = remoteAsset("source-a", "a".repeat(64), 1)
        val newAsset = remoteAsset("source-a", "b".repeat(64), 2)
        val first = DriverBundle.install(context, bundle(), oldAsset)
        TurnipReleases.recordDownload(context, oldAsset, first.id)
        DriverBundle.select(context, first)

        val uncommitted = DriverBundle.install(context, bundle(), newAsset)
        assertEquals(first.id, DriverBundle.active(context)?.id)

        DriverBundle.remove(context, uncommitted)
        assertEquals(first.id, DriverBundle.active(context)?.id)
        assertNotNull(DriverBundle.get(context, first.id))
        assertEquals(first.id, TurnipReleases.installedId(context, oldAsset) { DriverBundle.get(context, it) != null })
    }

    @Test fun committedBuiltInUpdateRetiresTheSelectedLegacyBundle() {
        manifest.put("tag", "PanVK-G610-v1")
        val legacy = DriverBundle.install(context, bundle())
        DriverBundle.select(context, legacy)
        val asset = remoteAsset("builtin-source", "b".repeat(64), 2)
        val replacement = DriverBundle.install(context, bundle(), asset)

        DriverBundle.finishRemoteReplacement(context, replacement, legacy.id)
        DriverBundle.retireReplacements(context, activeDisplay = null)

        assertNull(DriverBundle.get(context, legacy.id))
        assertEquals(replacement.id, DriverBundle.active(context)?.id)
    }
    @Test fun deferredManualActivationRetiresTheRemotePredecessorAfterTheDisplayReleasesIt() {
        val oldAsset = remoteAsset("source-a", "a".repeat(64), 1)
        val previous = DriverBundle.install(context, bundle(), oldAsset)
        val replacement = DriverBundle.install(context, bundle(), remoteAsset("source-a", "b".repeat(64), 2))
        SessionPrefs.setAndroidDriver(context, TurnipDriver.AUTO)
        SessionPrefs.setLinuxDriver(context, previous.linuxId)

        DriverBundle.finishRemoteReplacement(context, replacement, deferSelection = true)
        DriverBundle.retireReplacements(context, activeDisplay = null)
        assertEquals(replacement.id, DriverBundle.get(context, previous.id)?.supersededBy)
        assertEquals(previous.linuxId, SessionPrefs.linuxDriver(context))

        SessionPrefs.setLinuxDriver(context, replacement.linuxId)
        DriverBundle.retireReplacements(context, activeDisplay = previous.androidId)
        assertNotNull(DriverBundle.get(context, previous.id))
        DriverBundle.retireReplacements(context, activeDisplay = null)
        assertNull(DriverBundle.get(context, previous.id))
        assertEquals(replacement.linuxId, SessionPrefs.linuxDriver(context))
        assertEquals(TurnipDriver.AUTO, SessionPrefs.androidDriver(context))
    }

    @Test fun anUnselectedRemotePredecessorSurvivesUntilFrozenAndRunningSessionsReleaseIt() {
        val previous = DriverBundle.install(context, bundle(), remoteAsset("source-a", "a".repeat(64), 1))
        val unrelated = DriverBundle.install(context, bundle(), remoteAsset("source-b", "b".repeat(64), 2))
        val replacement = DriverBundle.install(context, bundle(), remoteAsset("source-a", "c".repeat(64), 3))
        DriverBundle.select(context, unrelated)
        val slot = File(SessionSnapshots.hostDir(context), "frozen").apply { mkdirs() }
        File(slot, "meta.json").writeText(JSONObject().put("build", BuildConfig.SOURCE_COMMIT).put("savedAt", 1).toString())
        File(slot, "set").writeText("saved")
        assertTrue(SessionSnapshots.any(context))
        try {
            DriverBundle.finishRemoteReplacement(context, replacement)
            DriverBundle.retireReplacements(context, activeDisplay = null)
            SessionPrefs.setGpuAutoInstalled(context, setOf(previous.linuxId))
            AutoDriverTrial.prune(context, emptySet())
            assertEquals(setOf(previous.linuxId), SessionPrefs.gpuAutoInstalled(context))
            assertTrue(LinuxVulkanDriverManager(context).isInstalled(previous.linuxId))
            assertTrue(slot.deleteRecursively())
            SessionState.running = true
            DriverBundle.retireReplacements(context, activeDisplay = null)
            assertTrue(LinuxVulkanDriverManager(context).isInstalled(previous.linuxId))
        } finally {
            SessionState.running = false
            slot.deleteRecursively()
        }
        DriverBundle.retireReplacements(context, activeDisplay = null)
        assertNull(DriverBundle.get(context, previous.id))
        assertTrue(SessionPrefs.gpuAutoInstalled(context).isEmpty())
        assertEquals(unrelated.id, DriverBundle.active(context)?.id)
        assertNotNull(DriverBundle.get(context, replacement.id))
    }

    @Test fun onlyTheLocalTrialPredecessorStaysInstalledWhenBothLocalBundlesAreSuperseded() {
        manifest.put("tag", "PanVK-G610-v1")
        val previous = DriverBundle.install(context, bundle())
        val unused = DriverBundle.install(context, bundle())
        val replacement = DriverBundle.install(context, bundle())
        DriverBundle.select(context, replacement)
        AutoDriverTrial.begin(context, "trial", "trial", replacement.androidId, replacement.linuxId,
            previous.androidId, previous.linuxId)
        try {
            DriverBundle.finishLocalReplacement(context, replacement)
            DriverBundle.retireReplacements(context, activeDisplay = null)
            assertNotNull(DriverBundle.get(context, previous.id))
            assertNull(DriverBundle.get(context, unused.id))
        } finally {
            AutoDriverTrial.clear(context)
        }
        DriverBundle.retireReplacements(context, activeDisplay = null)
        assertNull(DriverBundle.get(context, previous.id))
        assertEquals(replacement.id, DriverBundle.active(context)?.id)
    }

    @Test fun aLaterAutoTrialCanPruneThePredecessorOfARolledBackReplacement() {
        val oldAsset = remoteAsset("source-a", "a".repeat(64), 1)
        val previous = DriverBundle.install(context, bundle(), oldAsset)
        TurnipReleases.recordDownload(context, oldAsset, previous.id)
        val rejected = DriverBundle.install(context, bundle(), remoteAsset("source-a", "b".repeat(64), 2))
        DriverBundle.finishRemoteReplacement(context, rejected, deferSelection = true)
        DriverBundle.select(context, rejected)
        AutoDriverTrial.begin(context, "trial-b", "Replacement", rejected.androidId, rejected.linuxId,
            previous.androidId, previous.linuxId)
        SessionPrefs.setGpuAutoInstalled(context, setOf(previous.linuxId, rejected.linuxId))
        AutoDriverTrial.rollBack(context, requireNotNull(AutoDriverTrial.current(context)))
        assertNull(DriverBundle.get(context, rejected.id))
        assertEquals(previous.id, DriverBundle.active(context)?.id)

        val next = DriverBundle.install(context, bundle(), remoteAsset("source-a", "c".repeat(64), 3, DriverPairs.NAD_MALI_KBASE))
        DriverBundle.finishRemoteReplacement(context, next, deferSelection = true)
        DriverBundle.select(context, next)
        SessionPrefs.setGpuAutoInstalled(context, setOf(previous.linuxId, next.linuxId))
        AutoDriverTrial.begin(context, "trial-c", "Kbase", next.androidId, next.linuxId, previous.androidId, previous.linuxId)
        AutoDriverTrial.prune(context, setOf(previous.androidId, previous.linuxId, next.androidId, next.linuxId))
        assertNotNull(DriverBundle.get(context, previous.id))
        try {
            SessionState.running = true
            SessionState.runtimeDriver = next.linuxId
            AutoDriverTrial.sessionStarting(context, next.androidId, next.linuxId)
            AutoDriverTrial.sessionReady()
            assertNotNull(DriverBundle.get(context, previous.id))
            assertTrue(AutoDriverTrial.observe(0, running = true, shown = true))
            assertFalse(AutoDriverTrial.observe(AutoDriverTrial.GAME_PROVEN_MS, running = true, shown = true))
            assertFalse(TurnipDriver(context).isInstalled(previous.androidId))
            assertFalse(LinuxVulkanDriverManager(context).isInstalled(previous.linuxId))
            assertFalse(TurnipReleases.isDownloaded(context, previous.id))
            assertEquals(setOf(next.linuxId), SessionPrefs.gpuAutoInstalled(context))
            assertEquals(next.id, DriverBundle.active(context)?.id)
        } finally {
            SessionState.running = false
            SessionState.runtimeDriver = null
            AutoDriverTrial.clear(context)
        }
    }

    @Test fun successiveRemoteUpdatesKeepThePendingLegacyPredecessorUntilIdle() {
        manifest.put("tag", "PanVK-G610-v1")
        val legacy = DriverBundle.install(context, bundle())
        val first = DriverBundle.install(context, bundle(), remoteAsset("source-a", "a".repeat(64), 1))
        DriverBundle.select(context, legacy)
        DriverBundle.finishRemoteReplacement(context, first, legacy.id, deferSelection = true)
        val next = DriverBundle.install(context, bundle(), remoteAsset("source-a", "b".repeat(64), 2))
        DriverBundle.finishRemoteReplacement(context, next, first.id, deferSelection = true)
        assertEquals(next.id, DriverBundle.get(context, legacy.id)?.supersededBy)
        DriverBundle.select(context, next)
        try {
            SessionState.phase = SessionPhase.PREPARING
            DriverBundle.retireReplacements(context, activeDisplay = null)
            assertNotNull(DriverBundle.get(context, first.id))
            assertNotNull(DriverBundle.get(context, legacy.id))
        } finally {
            SessionState.phase = SessionPhase.IDLE
        }
        DriverBundle.retireReplacements(context, activeDisplay = null)
        assertNull(DriverBundle.get(context, first.id))
        assertNull(DriverBundle.get(context, legacy.id))
        assertEquals(next.id, DriverBundle.active(context)?.id)
    }
}
