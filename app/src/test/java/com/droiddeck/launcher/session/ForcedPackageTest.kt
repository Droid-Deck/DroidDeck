package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.gpu.AppVulkan
import com.droiddeck.launcher.gpu.GpuInfo
import com.droiddeck.launcher.core.Hashes
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.github.luben.zstd.ZstdOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ForcedPackageTest {
    private val dxvk2 = "dxvk-gplasync-3.2.1-a6xx-1-linux.wcp"
    private val gplasync = "dxvk-gplasync-arm64ec-3.2.1-a6xx-1-linux.wcp"
    private lateinit var context: Context

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "components").deleteRecursively()
        LinuxRuntime.rootDir(context).deleteRecursively()
    }

    @Test fun unpackedCacheNameCannotEscapeStoreDirectory() {
        assertEquals("dxvk-gplasync-3.2.1-a6xx-1-linux", ComponentsManager.unpackedCacheKey(dxvk2))
        for (filename in listOf("..wcp", "...wcp")) {
            try {
                ComponentsManager.unpackedCacheKey(filename)
                fail("Expected cache traversal name to be rejected: $filename")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test fun adreno6xxForcesDxvk6xxGplasyncAndArmAndNothingElseDoes() {
        val rule = ComponentsManager.FORCED_PACKAGES.single { GpuInfo.Family.A6XX in it.families }
        assertEquals("dxvk", rule.comp)
        assertEquals(dxvk2, rule.file)
        assertEquals("Dxvk-gplasync-Linux", rule.release)
        assertTrue(rule.models.isEmpty())
        assertTrue(rule.matches(gpu(650, GpuInfo.Family.A6XX)))
        assertTrue(rule.matches(gpu(610, GpuInfo.Family.A6XX)))
        assertTrue(rule.matches(gpu(690, GpuInfo.Family.A6XX)))
        assertFalse(rule.matches(gpu(740, GpuInfo.Family.A7XX)))
        assertFalse(rule.matches(gpu(830, GpuInfo.Family.A8XX)))
        assertTrue(ComponentsManager.FORCED_PACKAGES.none { GpuInfo.Family.A7XX in it.families })
    }

    @Test fun onlyAdreno6xxPinsDxvk6xxAutoToGplasyncArm64ec() {
        val rule = ComponentsManager.autoDxvk(gpu(644, GpuInfo.Family.A6XX))!!
        assertEquals(gplasync, rule.file)
        assertEquals("Dxvk-gplasync-Linux", rule.release)
        assertNull(rule.autoRule())
        assertNull(ComponentsManager.autoDxvk(gpu(740, GpuInfo.Family.A7XX)))
        assertNull(ComponentsManager.autoDxvk(gpu(830, GpuInfo.Family.A8XX)))
    }

    @Test fun adreno6xxDefaultTracksTheNewestPlainAndArm64ecNightliesIndependently() {
        val items = listOf(
            item("DD-dxvk-3.2.1+9-nightly.wcp", ComponentsManager.DD_NIGHTLY),
            item("DD-dxvk-3.2.1+11-nightly.wcp", ComponentsManager.DD_NIGHTLY),
            item("DD-dxvk-arm64ec-3.2.1+9-nightly.wcp", ComponentsManager.DD_NIGHTLY),
            item("DD-dxvk-arm64ec-3.2.1+11-nightly.wcp", ComponentsManager.DD_NIGHTLY),
        )

        val (plain, arm64ec) = ComponentsManager.adreno6xxNightlies(items)

        assertEquals("DD-dxvk-3.2.1+11-nightly.wcp", plain?.file)
        assertEquals("DD-dxvk-arm64ec-3.2.1+11-nightly.wcp", arm64ec?.file)
        assertEquals(ComponentsManager.DD_NIGHTLY, plain?.release)
        assertEquals(ComponentsManager.DD_NIGHTLY, arm64ec?.release)
        assertEquals(null to items[3], ComponentsManager.adreno6xxNightlies(items.filter { it.file.startsWith("DD-dxvk-arm64ec-") }))
        assertEquals(items[1] to null, ComponentsManager.adreno6xxNightlies(items.filter { it.file.startsWith("DD-dxvk-") && !it.file.startsWith("DD-dxvk-arm64ec-") }))
    }

    @Test fun rejectedNightliesFromTheCurrentUpdaterStateAreVisibleBeforeSave() {
        val plain = "DD-dxvk-3.2.1+11-nightly.wcp"
        val arm64ec = "DD-dxvk-arm64ec-3.2.1+11-nightly.wcp"
        val state = JSONObject().put("lines", JSONObject()
            .put("dxvk", JSONObject().put("bad", JSONArray().put(plain)))
            .put("dxvk-arm64ec", JSONObject().put("bad", JSONArray().put(arm64ec))))

        assertEquals(setOf(plain, arm64ec), ComponentUpdater.rejectedDxvkNightlies(state))
    }

    @Test fun forcedNightlyKeepsAnExistingManualQueuedSelection() {
        proton("proton-exp")
        val latest = item("DD-dxvk-3.2.1+11-nightly.wcp", ComponentsManager.DD_NIGHTLY)
        writeCatalogItems(listOf(latest))
        writeState("proton-exp", dxvk2, "experimental-11")
        val stateFile = File(context.filesDir, "components/state.json")
        val state = JSONObject(stateFile.readText())
        state.getJSONObject("queued").put("proton-exp", JSONObject().put("dxvk",
            JSONObject().put("kind", "package").put("file", "dxvk-3.1-linux.wcp").put("label", "3.1")))
        stateFile.writeText(state.toString())
        val applied = mutableListOf<String>()

        install(
            gpu(650, GpuInfo.Family.A6XX),
            lookup = { file, release -> if (file == latest.file) latest else item(file, release) },
            fetch = {},
            apply = { id, file -> applied += "$id $file"; "" },
        )

        assertTrue(applied.isEmpty())
        assertEquals("dxvk-3.1-linux.wcp",
            JSONObject(stateFile.readText()).getJSONObject("queued").getJSONObject("proton-exp").getJSONObject("dxvk").getString("file"))
    }

    @Test fun carriedAutoSelectionKeepsItsOwnershipMarker() {
        val state = JSONObject().put("active", JSONObject().put("old-proton",
            JSONObject().put("dxvk", JSONObject().put("file", "DD-dxvk-3.2.1+9-nightly.wcp")
                .put("label", "nightly").put("auto", true))))
        val carried = ComponentsManager.carried(state, "old-proton") { true }
        assertTrue(carried.getValue("dxvk").optBoolean("auto"))
    }

    @Test fun protonHandoffPersistsNightlyTrialRecoveryBeforeTheBaseCanApplyIt() {
        proton("old-proton")
        proton("new-proton")
        val target = "DD-dxvk-3.2.1+11-nightly.wcp"
        writeState("old-proton", target, "experimental-11")
        val stateFile = File(context.filesDir, "components/state.json")
        val state = JSONObject(stateFile.readText())
        state.getJSONObject("active").getJSONObject("old-proton").getJSONObject("dxvk")
            .put("auto", true).put("trialGeneration", 42L)
        stateFile.writeText(state.toString())
        writeComponentPackage(target)

        ComponentsManager.carryOver(context, "old-proton", "new-proton")

        val after = JSONObject(stateFile.readText())
        val queued = after.getJSONObject("queued").getJSONObject("new-proton").getJSONObject("dxvk")
        val marker = after.getJSONObject("pendingGuardedTrials").getJSONObject("new-proton").getJSONObject("dxvk")
        assertEquals("package", queued.getString("kind"))
        assertEquals(target, queued.getString("file"))
        assertTrue(queued.optBoolean("trial"))
        assertEquals(target, marker.getString("targetFile"))
        assertEquals("experimental-11", marker.getString("expectedProtonVersion"))
        assertEquals("", marker.getString("trialExpectedFile"))
        assertEquals(-1L, marker.getLong("trialExpectedSelectionAt"))
    }

    @Test fun guardedQueuedTrialCarriesItsRealTargetAcrossProtonReplacement() {
        val target = "DD-dxvk-3.2.1+11-nightly.wcp"
        val state = JSONObject()
            .put("active", JSONObject().put("old-proton", JSONObject().put("dxvk",
                JSONObject().put("file", "baseline.wcp").put("label", "baseline"))))
            .put("queued", JSONObject().put("old-proton", JSONObject().put("dxvk",
                JSONObject().put("kind", "guardedTrial").put("file", ".droiddeck-guarded")
                    .put("targetFile", target).put("label", "nightly").put("auto", true)
                    .put("trialExpectedVersion", "old-version").put("trialExpectedFile", "baseline.wcp")
                    .put("trialExpectedSelectionAt", 42L))))
        val carried = ComponentsManager.carried(state, "old-proton") { true }.getValue("dxvk")

        assertEquals(target, carried.getString("file"))
        assertEquals("package", carried.getString("kind"))
        assertTrue(carried.optBoolean("auto"))
        assertTrue(carried.optBoolean("trial"))
    }

    @Test fun pendingGuardedTrialKeepsItsTargetPackageInUseAfterQueueLoss() {
        val target = "DD-dxvk-3.2.1+11-nightly.wcp"
        val state = JSONObject().put("pendingGuardedTrials", JSONObject().put("proton-exp",
            JSONObject().put("dxvk", JSONObject().put("targetFile", target))))

        assertTrue(target in ComponentsManager.packagesInUse(state, emptyList()))
    }

    @Test fun aStoredUserSelectedPlainNightlyIsNotReplaced() {
        proton("proton-exp")
        val selected = "DD-dxvk-3.2.1+9-nightly.wcp"
        val latest = item("DD-dxvk-3.2.1+11-nightly.wcp", ComponentsManager.DD_NIGHTLY)
        writeCatalogItems(listOf(latest))
        File(context.filesDir, "components/packages/$selected").apply { parentFile!!.mkdirs(); writeText("selected") }
        writeState("proton-exp", selected, "experimental-11")
        val applied = mutableListOf<String>()
        install(
            gpu(650, GpuInfo.Family.A6XX),
            lookup = { file, release -> item(file, release) },
            fetch = {},
            apply = { id, file -> applied += "$id $file"; "" },
        )
        assertTrue(applied.isEmpty())
    }

    @Test fun arm64ecNightlyCanBeInstalledWithoutPlainNightly() {
        proton("dd-proton")
        proton("valve")
        val arm64ec = item("DD-dxvk-arm64ec-3.2.1+11-nightly.wcp", ComponentsManager.DD_NIGHTLY)
        writeCatalogItems(listOf(arm64ec))
        val fetched = mutableListOf<String>()
        val plain = mutableListOf<String>()
        val auto = mutableListOf<String>()

        installAuto(
            gpu(644, GpuInfo.Family.A6XX),
            fetch = { fetched += it.file },
            apply = { id, file -> plain += "$id $file"; "" },
            applyAuto = { id, file -> auto += "$id $file"; "" },
        )

        assertEquals(listOf("valve $dxvk2"), plain)
        assertEquals(listOf("dd-proton ${arm64ec.file}"), auto)
        assertEquals(listOf(dxvk2, arm64ec.file), fetched)
    }

    @Test fun aNonFollowingProtonUsesThePlainNightlyWhenAvailable() {
        proton("valve")
        val plainNightly = item("DD-dxvk-3.2.1+11-nightly.wcp", ComponentsManager.DD_NIGHTLY)
        writeCatalogItems(listOf(plainNightly))
        val applied = mutableListOf<String>()

        installAuto(
            gpu(644, GpuInfo.Family.A6XX),
            fetch = { assertEquals(plainNightly.file, it.file) },
            apply = ::refuseApply,
            applyAuto = { id, file -> applied += "$id $file"; "" },
        )

        assertEquals(listOf("valve ${plainNightly.file}"), applied)
    }

    @Test fun dxvkAutoGivesDroidDeckProtonGplasyncAndOtherProtonsKeepDxvk2() {
        proton("dd-proton")
        proton("valve")
        val fetched = mutableListOf<String>()
        val plain = mutableListOf<String>()
        val auto = mutableListOf<String>()
        installAuto(
            gpu(644, GpuInfo.Family.A6XX),
            fetch = { fetched += it.file },
            apply = { id, file -> plain += "$id $file"; "" },
            applyAuto = { id, file -> auto += "$id $file"; "" },
        )
        assertEquals(listOf("valve $dxvk2"), plain)
        assertEquals(listOf("dd-proton $gplasync"), auto)
        assertEquals(listOf(dxvk2, gplasync), fetched)
    }

    @Test fun dxvkAutoReplacesLegacyAndPlainPackagesButKeepsAUserChoice() {
        proton("dd-proton")
        proton("dd-legacy")
        proton("dd-picked")
        proton("valve")
        writeState("dd-proton", dxvk2, "experimental-11")
        writeState("dd-legacy", "dxvk-2.7.1-linux.wcp", "experimental-11")
        writeState("dd-picked", "dxvk-3.1-linux.wcp", "experimental-11")
        writeState("valve", dxvk2, "experimental-11")
        val plain = mutableListOf<String>()
        val auto = mutableListOf<String>()
        installAuto(
            gpu(644, GpuInfo.Family.A6XX),
            apply = { id, file -> plain += "$id $file"; "" },
            applyAuto = { id, file -> auto += "$id $file"; "" },
        )
        assertTrue(plain.isEmpty())
        assertEquals(setOf("dd-proton $gplasync", "dd-legacy $gplasync"), auto.toSet())
    }

    @Test fun dxvkAutoLeavesGplasyncInPlace() {
        proton("dd-proton")
        writeState("dd-proton", gplasync, "experimental-11")
        assertNull(installAuto(gpu(644, GpuInfo.Family.A6XX)))
    }

    @Test fun dxvkManualKeepsDxvk2ForEveryProton() {
        proton("dd-proton")
        proton("valve")
        val plain = mutableListOf<String>()
        installAuto(
            gpu(644, GpuInfo.Family.A6XX),
            apply = { id, file -> plain += "$id $file"; "" },
            dxvkAuto = false,
        )
        assertEquals(listOf("dd-proton $dxvk2", "valve $dxvk2"), plain)
    }

    @Test fun dxvkAutoLeavesAdreno7xxAnd8xxAlone() {
        proton("dd-proton")
        assertNull(installAuto(gpu(740, GpuInfo.Family.A7XX)))
        assertNull(installAuto(gpu(830, GpuInfo.Family.A8XX)))
    }

    @Test fun aModelListOnlyMatchesThoseChips() {
        val rule = ComponentsManager.ForcedPackage(
            setOf(GpuInfo.Family.A7XX_LOW), "dxvk", dxvk2, "Dxvk-Linux", setOf(710),
        )
        assertTrue(rule.matches(gpu(710, GpuInfo.Family.A7XX_LOW)))
        assertFalse(rule.matches(gpu(720, GpuInfo.Family.A7XX_LOW)))
        assertFalse(rule.matches(gpu(710, GpuInfo.Family.A6XX)))
        assertFalse(ComponentsManager.ForcedPackage(emptySet(), "dxvk", dxvk2, "Dxvk-gplasync-Linux").matches(gpu(650, GpuInfo.Family.A6XX)))
    }

    @Test fun aShippedComponentIsReplacedUntilTheUserChoosesOne() {
        assertTrue(ComponentsManager.forcedPackageWanted(null, false))
        assertTrue(ComponentsManager.forcedPackageWanted(null, true))
        assertTrue(ComponentsManager.forcedPackageWanted("", false))
        assertFalse(ComponentsManager.forcedPackageWanted(dxvk2, true))
        assertTrue(ComponentsManager.forcedPackageWanted(dxvk2, false))
        assertFalse(ComponentsManager.forcedPackageWanted("dxvk-3.1-linux.wcp", true))
        assertTrue(ComponentsManager.forcedPackageWanted("dxvk-3.1-linux.wcp", false))
        assertTrue(ComponentsManager.forcedPackageWanted("dxvk-gplasync-2.7.1-1-linux.wcp", false))
    }

    @Test fun catalogMatchPicksTheReleaseAndIgnoresAnother() {
        val wanted = item(dxvk2, "Dxvk-gplasync-Linux")
        val otherRelease = item(dxvk2, "Dxvk-Linux")
        val otherFile = item("dxvk-3.1-linux.wcp", "Dxvk-Linux")
        assertEquals(wanted, ComponentsManager.catalogMatch(listOf(otherFile, otherRelease, wanted), dxvk2, "Dxvk-gplasync-Linux"))
        assertNull(ComponentsManager.catalogMatch(listOf(otherFile, otherRelease), dxvk2, "Dxvk-gplasync-Linux"))
        assertNull(ComponentsManager.catalogMatch(emptyList(), dxvk2, "Dxvk-gplasync-Linux"))
    }

    @Test fun thisMachineIsNotForced() {
        assertNull(ComponentsManager.ensureForcedPackages(context))
    }

    @Test fun anotherGpuIsLeftAlone() {
        proton("proton-exp")
        assertNull(install(gpu(740, GpuInfo.Family.A7XX)))
    }

    @Test fun noInstalledProtonNeedsNothing() {
        assertNull(install(gpu(650, GpuInfo.Family.A6XX)))
    }

    @Test fun aChosenPackageIsNotReplaced() {
        proton("proton-exp")
        writeState("proton-exp", "dxvk-3.1-linux.wcp", "experimental-11")
        assertNull(install(gpu(650, GpuInfo.Family.A6XX)))
    }

    @Test fun gameComponentProfilesReadOnlyKnownComponents() {
        val state = File(context.filesDir, "components/state.json")
        state.parentFile!!.mkdirs()
        state.writeText(JSONObject()
            .put("active", JSONObject())
            .put("queued", JSONObject())
            .put("profiles", JSONObject().put("42", JSONObject()
                .put("fex", "fex.wcp")
                .put("dxvk", "dxvk.wcp")
                .put("unknown", "ignored.wcp")))
            .toString())

        assertEquals(mapOf("fex" to "fex.wcp", "dxvk" to "dxvk.wcp"), ComponentsManager.gameComponents(context, "42"))
        assertTrue(ComponentsManager.gameComponents(context, "43").isEmpty())
    }

    @Test fun removingLastGameOverrideKeepsBundledComponentRestoreRow() {
        val protonName = "proton-exp"
        proton(protonName)
        writeGameProfile("42", "dxvk", "custom-dxvk.wcp")

        ComponentsManager.clearGameComponents(context, "42")

        assertFalse(ComponentsManager.gameComponents(context, "42").containsKey("dxvk"))
        assertDefaultDxvkRestoreRow(protonName)
    }

    @Test fun usingDefaultForLastGameOverrideKeepsBundledComponentRestoreRow() {
        val protonName = "proton-exp"
        proton(protonName)
        writeGameProfile("42", "dxvk", "custom-dxvk.wcp")

        ComponentsManager.setGameComponent(context, "42", "dxvk", null)

        assertFalse(ComponentsManager.gameComponents(context, "42").containsKey("dxvk"))
        assertDefaultDxvkRestoreRow(protonName)
    }

    @Test fun systemPowerVrRejectsNewGameDxvkSelectionsWithoutChangingSavedProfiles() {
        writeGameProfile("42", "dxvk", "custom-dxvk.wcp")
        val state = File(context.filesDir, "components/state.json")
        val saved = state.readText()

        assertThrows(IllegalStateException::class.java) {
            ComponentsManager.setGameComponent(context, "42", "dxvk", "replacement.wcp") {
                ComponentsManager.runtimeManaged(it, true)
            }
        }

        assertEquals(saved, state.readText())
        assertEquals("custom-dxvk.wcp", ComponentsManager.gameComponents(context, "42")["dxvk"])
        assertFalse(launchState().exists())
    }

    @Test fun systemPowerVrAllowsClearingASavedGameDxvkSelection() {
        proton("proton-exp")
        writeGameProfile("42", "dxvk", "custom-dxvk.wcp")

        ComponentsManager.setGameComponent(context, "42", "dxvk", null) {
            ComponentsManager.runtimeManaged(it, true)
        }

        assertTrue(ComponentsManager.gameComponents(context, "42").isEmpty())
        assertDefaultDxvkRestoreRow("proton-exp")
    }

    @Test fun aNewProtonIsCapturedWhenTheLastOverrideIsReset() {
        proton("existing")
        writeGameProfile("42", "dxvk", "custom-dxvk.wcp")
        ComponentsManager.snapshotAll(context)
        proton("new-proton")

        ComponentsManager.clearGameComponents(context, "42")

        assertDefaultDxvkRestoreRow("existing")
        assertDefaultDxvkRestoreRow("new-proton")
    }

    @Test fun anUpdatedBuildIsCapturedEvenAfterTheLastProfileWasRemoved() {
        proton("proton-exp")
        writeGameProfile("42", "dxvk", "custom-dxvk.wcp")
        ComponentsManager.clearGameComponents(context, "42")
        proton("proton-exp", "experimental-12")

        ComponentsManager.setGameComponent(context, "43", "dxvk", null)

        assertDefaultDxvkRestoreRow("proton-exp", "experimental-12")
        assertTrue(original("proton-exp", "experimental-11").isFile)
        assertTrue(original("proton-exp", "experimental-12").isFile)
    }

    @Test fun aKnownEmptyComponentHasAnExplicitOriginalBundle() {
        proton("proton-exp", dxvk = false)
        writeGameProfile("42", "dxvk", "custom-dxvk.wcp")

        ComponentsManager.clearGameComponents(context, "42")

        assertTrue(original("proton-exp").isFile)
        val rows = launchState().readLines().map { it.split('\t') }
        assertEquals(14, rows.size)
        assertTrue(rows.all { it[3] == "dxvk" && it[5] == "-" && it[6] == "-" })
    }

    @Test fun missingOriginalsCannotBeRecapturedFromPreviouslyProfiledFiles() {
        proton("proton-exp")
        writeGameProfile("42", "dxvk", "custom-dxvk.wcp")
        val saved = File(context.filesDir, "components/state.json").readText()
        val prior = "42\tproton-exp\texperimental-11\tdxvk\tfiles/lib/wine/dxvk/aarch64-windows/d3d11.dll\t-\t-\n"
        launchState().apply { parentFile!!.mkdirs(); writeText(prior) }

        assertThrows(IllegalStateException::class.java) {
            ComponentsManager.setGameComponent(context, "42", "dxvk", null)
        }

        assertEquals(saved, File(context.filesDir, "components/state.json").readText())
        assertEquals(prior, launchState().readText())
        assertFalse(original("proton-exp").isFile)
    }

    @Test fun aBrokenOriginalDoesNotPublishDeletionRowsOrRemoveThePreviousStore() {
        proton("proton-exp")
        writeGameProfile("42", "dxvk", "custom-dxvk.wcp")
        val state = File(context.filesDir, "components/state.json")
        val saved = state.readText()
        val prior = "*\tother\tbuild\tdxvk\tfiles/old.dll\told-hash\t/old.dll\n"
        launchState().apply { parentFile!!.mkdirs(); writeText(prior) }
        val oldSource = File(launchState().parentFile, "store/old/files/old.dll")
        oldSource.apply { parentFile!!.mkdirs(); writeText("old component") }
        original("proton-exp").apply { parentFile!!.mkdirs(); writeText("not a bundle") }

        assertThrows(java.io.IOException::class.java) {
            ComponentsManager.clearGameComponents(context, "42")
        }

        assertEquals(saved, state.readText())
        assertEquals(prior, launchState().readText())
        assertEquals("old component", oldSource.readText())
    }

    @Test fun anArchiveWithoutAProfileIsNotAKnownEmptyOriginal() {
        proton("proton-exp")
        writeGameProfile("42", "dxvk", "custom-dxvk.wcp")
        val bundle = original("proton-exp")
        bundle.parentFile!!.mkdirs()
        TarArchiveOutputStream(ZstdOutputStream(bundle.outputStream())).use { }

        assertThrows(IllegalArgumentException::class.java) {
            ComponentsManager.clearGameComponents(context, "42")
        }

        assertFalse(launchState().exists())
        assertEquals("custom-dxvk.wcp", ComponentsManager.gameComponents(context, "42")["dxvk"])
    }

    @Test fun aFailedStateCommitIsRecoveredBeforeSelectionsCanBeRead() {
        proton("proton-exp")
        writeGameProfile("42", "dxvk", "custom-dxvk.wcp")
        val state = File(context.filesDir, "components/state.json")
        val saved = state.readText()
        val blocked = File(context.filesDir, "components/state.json.tmp")
        blocked.mkdir()
        val blocker = File(blocked, "blocker").apply { writeText("keep directory nonempty") }
        val oldSource = File(launchState().parentFile, "store/old/files/old.dll").apply {
            parentFile!!.mkdirs()
            writeText("old component")
        }

        assertThrows(java.io.IOException::class.java) {
            ComponentsManager.clearGameComponents(context, "42")
        }

        assertEquals(saved, state.readText())
        assertTrue(pendingState().isFile)
        assertTrue(launchState().isFile)
        assertEquals(Hashes.sha256(launchState()), JSONObject(pendingState().readText()).getString("launchSha256"))
        assertEquals("old component", oldSource.readText())
        assertThrows(java.io.IOException::class.java) {
            ComponentsManager.gameComponents(context, "42")
        }
        assertTrue(pendingState().isFile)

        assertTrue(blocker.delete())
        assertTrue(blocked.delete())
        assertTrue(ComponentsManager.gameComponents(context, "42").isEmpty())
        assertFalse(pendingState().exists())
        assertDefaultDxvkRestoreRow("proton-exp")
        assertTrue(ComponentsManager.gameComponents(context, "42").isEmpty())
        ComponentsManager.snapshotAll(context)
        assertFalse(oldSource.exists())
        assertDefaultDxvkRestoreRow("proton-exp")
    }

    @Test fun aFailedLaunchPublicationRetainsTheOldSelectionsAndStore() {
        proton("proton-exp")
        writeGameProfile("42", "dxvk", "custom-dxvk.wcp")
        val state = File(context.filesDir, "components/state.json")
        val saved = state.readText()
        launchState().mkdirs()
        val blocker = File(launchState(), "blocker").apply { writeText("block rename") }
        val oldSource = File(launchState().parentFile, "store/old/files/old.dll").apply {
            parentFile!!.mkdirs()
            writeText("old component")
        }

        assertThrows(IllegalStateException::class.java) {
            ComponentsManager.clearGameComponents(context, "42")
        }

        assertEquals(saved, state.readText())
        assertTrue(pendingState().isFile)
        assertEquals("custom-dxvk.wcp", ComponentsManager.gameComponents(context, "42")["dxvk"])
        assertFalse(pendingState().exists())
        assertEquals("old component", oldSource.readText())
        assertTrue(blocker.delete())
        assertTrue(launchState().delete())

        ComponentsManager.clearGameComponents(context, "42")

        assertTrue(ComponentsManager.gameComponents(context, "42").isEmpty())
        assertFalse(oldSource.exists())
        assertDefaultDxvkRestoreRow("proton-exp")
    }

    @Test fun interruptionBeforePublicationDiscardsOnlyThePendingSelections() {
        writeGameProfile("42", "dxvk", "old-dxvk.wcp")
        val state = File(context.filesDir, "components/state.json")
        val saved = state.readText()
        val next = JSONObject(saved).apply {
            getJSONObject("profiles").getJSONObject("42").put("dxvk", "new-dxvk.wcp")
        }
        val staged = File(launchState().parentFile, "desired.tsv.tmp").apply {
            parentFile!!.mkdirs()
            writeText("new launch table")
        }
        launchState().writeText("old launch table")
        writePendingState(next, staged)

        assertEquals("old-dxvk.wcp", ComponentsManager.gameComponents(context, "42")["dxvk"])
        assertEquals(saved, state.readText())
        assertEquals("old launch table", launchState().readText())
        assertFalse(pendingState().exists())
        assertFalse(staged.exists())
    }

    @Test fun identicalLaunchTablesDoNotCommitUnpublishedSettings() {
        writeGameProfile("42", "dxvk", "old-dxvk.wcp")
        val state = File(context.filesDir, "components/state.json")
        val saved = state.readText()
        val next = JSONObject(saved).put("queued", JSONObject().put("proton-exp", JSONObject()))
        val staged = File(launchState().parentFile, "desired.tsv.tmp").apply {
            parentFile!!.mkdirs()
            writeText("unchanged launch table")
        }
        launchState().writeText(staged.readText())
        writePendingState(next, staged)

        assertEquals("old-dxvk.wcp", ComponentsManager.gameComponents(context, "42")["dxvk"])
        assertEquals(saved, state.readText())
        assertFalse(pendingState().exists())
        assertFalse(staged.exists())
    }

    @Test fun interruptionAfterPublicationRecoversAllSelectionsAndIsIdempotent() {
        writeGameProfile("42", "dxvk", "old-dxvk.wcp")
        val next = JSONObject()
            .put("active", JSONObject().put("proton-exp", JSONObject().put("dxvk", JSONObject().put("file", dxvk2))))
            .put("queued", JSONObject().put("proton-exp", JSONObject().put("fex", JSONObject().put("file", "fex.wcp"))))
            .put("profiles", JSONObject()
                .put("42", JSONObject().put("dxvk", "new-dxvk.wcp"))
                .put("43", JSONObject().put("fex", "fex.wcp")))
            .put("profiledComponents", JSONArray(listOf("dxvk", "fex")))
        launchState().apply { parentFile!!.mkdirs(); writeText("published launch table") }
        writePendingState(next, launchState())

        assertEquals("new-dxvk.wcp", ComponentsManager.gameComponents(context, "42")["dxvk"])
        assertEquals("fex.wcp", ComponentsManager.gameComponents(context, "43")["fex"])
        assertEquals(next.toString(2), File(context.filesDir, "components/state.json").readText())
        assertFalse(pendingState().exists())
        assertEquals("published launch table", launchState().readText())
        assertEquals("new-dxvk.wcp", ComponentsManager.gameComponents(context, "42")["dxvk"])
    }

    @Test fun aPendingTransactionAfterTheStateCommitCanBeRecoveredAgain() {
        writeGameProfile("42", "dxvk", "new-dxvk.wcp")
        val state = File(context.filesDir, "components/state.json")
        val next = JSONObject(state.readText())
        launchState().apply { parentFile!!.mkdirs(); writeText("published launch table") }
        writePendingState(next, launchState())

        assertEquals("new-dxvk.wcp", ComponentsManager.gameComponents(context, "42")["dxvk"])
        assertEquals(next.toString(2), state.readText())
        assertFalse(pendingState().exists())
    }

    @Test fun anUnreadableRecoveryRecordDoesNotSilentlyReturnStaleSelections() {
        writeGameProfile("42", "dxvk", "old-dxvk.wcp")
        pendingState().writeText("incomplete recovery record")

        assertThrows(org.json.JSONException::class.java) {
            ComponentsManager.gameComponents(context, "42")
        }

        assertTrue(pendingState().isFile)
    }

    @Test fun theSamePackageOnThisProtonBuildIsNotFetchedAgain() {
        proton("proton-exp")
        writeState("proton-exp", dxvk2, "experimental-11")
        assertNull(install(gpu(650, GpuInfo.Family.A6XX)))
    }

    @Test fun aMissingListingLeavesTheShippedCopy() {
        proton("proton-exp")
        val result = install(gpu(650, GpuInfo.Family.A6XX), lookup = { _, _ -> null })
        assertEquals("$dxvk2 is not in the package listing; DXVK stays on the Proton's copy", result)
    }

    @Test fun manualModeKeepsTheFixedAdreno6xxDxvkDefault() {
        proton("stock")
        SessionPrefs.setComponentMode(context, "dxvk", ComponentUpdates.MANUAL)
        val applied = mutableListOf<String>()
        try {
            install(
                gpu(650, GpuInfo.Family.A6XX),
                lookup = { file, release -> item(file, release) },
                fetch = {},
                apply = { id, file -> applied += "$id $file"; "" },
            )
            assertEquals(listOf("stock ${ComponentsManager.forcedDxvk(gpu(650, GpuInfo.Family.A6XX))!!.file}"), applied)
        } finally {
            SessionPrefs.setComponentMode(context, "dxvk", ComponentUpdates.AUTO)
        }
    }

    @Test fun manualLegacySelectionsAreNotMigratedByFilenameAlone() {
        proton("proton-exp")
        for (file in listOf("dxvk-2.7.1-linux.wcp", dxvk2)) {
            writeState("proton-exp", file, "experimental-11")
            assertNull(install(gpu(650, GpuInfo.Family.A6XX)))
        }
    }

    @Test fun bridgeFallbackIsStillInstalledWhenDxvkPreferenceIsManual() {
        proton("valve")
        SessionPrefs.setComponentMode(context, "dxvk", ComponentUpdates.MANUAL)
        val ordinary = mutableListOf<String>()
        val automatic = mutableListOf<String>()
        val bridge = mutableListOf<String>()
        try {
            ComponentsManager.ensureForcedPackages(
                context, gpu(740, GpuInfo.Family.A7XX),
                lookup = { file, release -> item(file, release) },
                fetch = {},
                apply = { id, file -> ordinary += "$id $file"; "" },
                vulkan = AppVulkan(1, 2, true, 256, "test"),
                bridgeSession = true,
                applyAuto = { id, file -> automatic += "$id $file"; "" },
                applyBridge = { id, file -> bridge += "$id $file"; "" },
                keepProtonDxvk = false,
            )
            assertTrue(ordinary.isEmpty())
            assertTrue(automatic.isEmpty())
            assertEquals(listOf("valve ${ComponentsManager.DXVK_FOR_VULKAN_1_1}"), bridge)
        } finally {
            SessionPrefs.setComponentMode(context, "dxvk", ComponentUpdates.AUTO)
        }
    }

    @Test fun queuedBridgeFallbackIsDroppedAfterBridgeIsDisabled() {
        proton("valve")
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit().putBoolean("vkBridge", false).commit()
        writeState("valve", dxvk2, "experimental-11")
        val bridgeFile = ComponentsManager.DXVK_FOR_VULKAN_1_1
        writeComponentPackage(bridgeFile)
        val stateFile = File(context.filesDir, "components/state.json")
        val state = JSONObject(stateFile.readText())
        state.getJSONObject("queued").put("valve", JSONObject().put("dxvk",
            JSONObject().put("kind", "package")
                .put("file", bridgeFile)
                .put("auto", true).put("bridge", true)))
        stateFile.writeText(state.toString())

        assertTrue(ComponentsManager.applyQueued(context) { false }.isEmpty())

        val after = JSONObject(stateFile.readText())
        assertFalse(after.optJSONObject("queued")?.optJSONObject("valve")?.has("dxvk") == true)
        assertEquals(dxvk2, after.getJSONObject("active").getJSONObject("valve").getJSONObject("dxvk").getString("file"))
    }

    @Test fun immediateNightlyRollbackDoesNotCreateANewTrial() {
        proton("rollback")
        val rejected = "DD-dxvk-3.2.1+11-nightly.wcp"
        writeState("rollback", rejected, "experimental-11")
        val stateFile = File(context.filesDir, "components/state.json")
        val state = JSONObject(stateFile.readText())
        state.getJSONObject("active").getJSONObject("rollback").getJSONObject("dxvk")
            .put("auto", true).put("trialPrevious", "older.wcp").put("trialGeneration", 100L)
            .put("selectionGeneration", 123L)
        stateFile.writeText(state.toString())
        val rollbackTarget = "DD-dxvk-3.2.0+10-nightly.wcp"
        writeComponentPackage(rollbackTarget)

        assertTrue(ComponentsManager.rollbackAutoSelection(
            context, "rollback", "dxvk", rejected, rollbackTarget,
            expectedGeneration = 100L, expectedVersion = "experimental-11",
            expectedSelectionGeneration = 123L,
        ))

        val active = JSONObject(stateFile.readText()).getJSONObject("active").getJSONObject("rollback").getJSONObject("dxvk")
        assertEquals(rollbackTarget, active.getString("file"))
        assertFalse(active.has("trialPrevious"))
        assertFalse(active.has("trialGeneration"))
    }

    @Test fun completingAnExistingTrialOnlyAdvancesItsGeneration() {
        proton("proton-exp")
        val target = "DD-dxvk-3.2.1+11-nightly.wcp"
        writeState("proton-exp", target, "experimental-11")
        val stateFile = File(context.filesDir, "components/state.json")
        val active = JSONObject(stateFile.readText())
        active.getJSONObject("active").getJSONObject("proton-exp").getJSONObject("dxvk")
            .put("auto", true).put("trialGeneration", 200L)
        stateFile.writeText(active.toString())

        val updatesFile = File(context.filesDir, "components/updates.json")
        updatesFile.writeText(JSONObject().put("lines", JSONObject().put("dxvk",
            JSONObject().put("generation", 100L).put("current", target).put("previous", "baseline.wcp")
                .put("since", "2026-12-01 12:00:00").put("failed", JSONObject().put("proton-exp", 3))
                .put("note", "existing note"))).toString())

        ComponentUpdater.recordForcedDxvkTrial(
            context, ComponentsManager.protons(context).single(), "rejected.wcp", target, 200L,
        )

        val line = JSONObject(updatesFile.readText()).getJSONObject("lines").getJSONObject("dxvk")
        assertEquals(200L, line.getLong("generation"))
        assertEquals("baseline.wcp", line.getString("previous"))
        assertEquals("2026-12-01 12:00:00", line.getString("since"))
        assertEquals(3, line.getJSONObject("failed").getInt("proton-exp"))
        assertEquals("existing note", line.getString("note"))
    }

    @Test fun aRejectedNightlyCannotCompleteItsGeneration() {
        proton("rejected")
        val target = "DD-dxvk-3.2.1+11-nightly.wcp"
        writeState("rejected", target, "experimental-11")
        val stateFile = File(context.filesDir, "components/state.json")
        val active = JSONObject(stateFile.readText())
        active.getJSONObject("active").getJSONObject("rejected").getJSONObject("dxvk")
            .put("auto", true).put("trialGeneration", 200L)
        stateFile.writeText(active.toString())
        val updatesFile = File(context.filesDir, "components/updates.json")
        updatesFile.writeText(JSONObject().put("lines", JSONObject().put("dxvk",
            JSONObject().put("generation", 100L).put("current", "baseline.wcp")
                .put("previous", "older.wcp").put("bad", JSONArray().put(target)))).toString())

        ComponentUpdater.recordForcedDxvkTrial(
            context, ComponentsManager.protons(context).single(), "older.wcp", target, 200L,
        )

        val line = JSONObject(updatesFile.readText()).getJSONObject("lines").getJSONObject("dxvk")
        assertEquals(100L, line.getLong("generation"))
        assertEquals("baseline.wcp", line.getString("current"))
        assertEquals("older.wcp", line.getString("previous"))
    }

    @Test fun forcedNightlyRollbackDoesNotTakeOverManualSelectionsOrQueues() {
        proton("manual")
        proton("queued")
        val nightly = "DD-dxvk-3.2.1+11-nightly.wcp"
        writeState("manual", nightly, "experimental-11")
        val stateFile = File(context.filesDir, "components/state.json")
        val state = JSONObject(stateFile.readText())
        state.getJSONObject("active").put("queued", JSONObject().put("dxvk",
            JSONObject().put("file", nightly).put("protonVersion", "experimental-11").put("auto", true)))
        state.getJSONObject("queued").put("queued", JSONObject().put("dxvk",
            JSONObject().put("kind", "package").put("file", "manual-choice.wcp").put("expectedProtonVersion", "experimental-11")))
        stateFile.writeText(state.toString())

        assertFalse(ComponentsManager.rollbackAutoSelection(context, "manual", "dxvk", nightly, "older.wcp"))
        assertFalse(ComponentsManager.rollbackAutoSelection(context, "queued", "dxvk", nightly, "older.wcp"))

        val after = JSONObject(stateFile.readText())
        assertEquals(nightly, after.getJSONObject("active").getJSONObject("manual").getJSONObject("dxvk").getString("file"))
        assertEquals(nightly, after.getJSONObject("active").getJSONObject("queued").getJSONObject("dxvk").getString("file"))
        assertEquals("manual-choice.wcp", after.getJSONObject("queued").getJSONObject("queued").getJSONObject("dxvk").getString("file"))
    }

    @Test fun aReferencedNightlyArchiveIsNotDeletedWhenItsDigestDoesNotMatch() {
        proton("new-proton")
        val nightly = item("DD-dxvk-3.2.1+11-nightly.wcp", ComponentsManager.DD_NIGHTLY)
        val archive = File(context.filesDir, "components/packages/${nightly.file}")
        archive.apply { parentFile!!.mkdirs(); writeText("locally imported bytes") }
        writeGameProfile("42", "dxvk", nightly.file)
        writeCatalogItems(listOf(nightly))

        val result = ComponentsManager.ensureForcedPackages(
            context, gpu(650, GpuInfo.Family.A6XX),
            lookup = { file, release -> if (file == nightly.file && release == nightly.release) nightly else null },
            fetch = { fail("Must not replace a referenced archive") },
            apply = ::refuseApply, dxvkAuto = true, follows = { it.id.startsWith("dd-") },
        )

        assertTrue(result!!.startsWith("${nightly.file} is referenced by an existing selection; refusing to replace it"))
        assertTrue(result.contains("fallback unavailable:"))
        assertEquals("locally imported bytes", archive.readText())
    }


    @Test fun aShippedCopyAndAProtonUpdateAreBothSwapped() {
        proton("kept")
        proton("proton-exp", "experimental-12")
        proton("other", "experimental-12")
        writeState("kept", "dxvk-3.1-linux.wcp", "experimental-11")
        writeState("proton-exp", dxvk2, "experimental-11")
        writeState("other", "dxvk-3.1-linux.wcp", "experimental-11")
        val fetched = mutableListOf<String>()
        val applied = mutableListOf<String>()
        val result = install(
            gpu(650, GpuInfo.Family.A6XX),
            lookup = { file, release -> item(file, release) },
            fetch = { fetched += it.file },
            apply = { id, file -> applied += "$id $file"; "DXVK 3.2.1-a6xx is now in $id. It applies the next time a game starts." },
        )
        assertEquals(listOf(dxvk2), fetched)
        assertEquals(listOf("other $dxvk2", "proton-exp $dxvk2"), applied)
        assertEquals(
            "DXVK 3.2.1-a6xx is now in other. It applies the next time a game starts.; " +
                "DXVK 3.2.1-a6xx is now in proton-exp. It applies the next time a game starts.",
            result,
        )
    }

    @Test fun everyProtonStillOnItsShippedCopyIsSwapped() {
        proton("one")
        proton("two")
        val applied = mutableListOf<String>()
        val result = install(
            gpu(650, GpuInfo.Family.A6XX),
            lookup = { file, release -> item(file, release) },
            fetch = {},
            apply = { id, _ -> applied += id; "DXVK 3.2.1-a6xx is now in $id. It applies the next time a game starts." },
        )
        assertEquals(listOf("one", "two"), applied)
        assertEquals(
            "DXVK 3.2.1-a6xx is now in one. It applies the next time a game starts.; " +
                "DXVK 3.2.1-a6xx is now in two. It applies the next time a game starts.",
            result,
        )
    }

    @Test fun aBrokenStoredPackageIsFetchedAgain() {
        proton("proton-exp")
        File(context.filesDir, "components/packages/$dxvk2").apply { parentFile!!.mkdirs(); writeText("not a package") }
        val fetched = mutableListOf<String>()
        install(
            gpu(650, GpuInfo.Family.A6XX),
            lookup = { file, release -> item(file, release) },
            fetch = { fetched += it.file; writeComponentPackage(it.file) },
            apply = { _, _ -> "swapped" },
        )
        assertEquals(listOf(dxvk2), fetched)
        assertTrue(ComponentsManager.packages(context).any { it.file == dxvk2 && it.comp == "dxvk" })
    }

    @Test fun aFailedFetchIsLeftForTheSessionToLog() {
        proton("proton-exp")
        val applied = mutableListOf<String>()
        val result = install(
            gpu(650, GpuInfo.Family.A6XX),
            lookup = { file, release -> item(file, release) },
            fetch = { throw IllegalStateException("Download failed") },
            apply = { id, _ -> applied += id; "" },
        )
        assertEquals("$dxvk2 could not be downloaded: Download failed", result)
        assertTrue(applied.isEmpty())
    }

    @Test fun aFailedDownloadStillLetsTheNextRuleRun() {
        proton("dd-proton")
        proton("valve")
        val auto = mutableListOf<String>()
        val result = installAuto(
            gpu(644, GpuInfo.Family.A6XX),
            fetch = { if (it.file == dxvk2) throw IllegalStateException("offline") },
            applyAuto = { id, file -> auto += "$id $file"; "" },
        )
        assertEquals(listOf("dd-proton $gplasync"), auto)
        assertEquals("$dxvk2 could not be downloaded: offline", result)
    }

    @Test fun aQueuedUserChoiceIsKeptAndAQueuedAutomaticOneIsReplaced() {
        proton("auto")
        proton("fresh")
        proton("picked")
        proton("restored")
        fun queued(file: String, auto: Boolean = false) = JSONObject().put("dxvk",
            JSONObject().put("kind", "package").put("file", file).apply { if (auto) put("auto", true) })
        File(context.filesDir, "components/state.json").apply {
            parentFile!!.mkdirs()
            writeText(JSONObject().put("active", JSONObject()).put("queued", JSONObject()
                .put("auto", queued(ComponentsManager.DXVK_FOR_VULKAN_1_1, auto = true))
                .put("picked", queued("dxvk-3.1-linux.wcp"))
                .put("restored", JSONObject().put("dxvk", JSONObject().put("kind", "original").put("protonVersion", "experimental-11"))),
            ).toString())
        }
        val applied = mutableListOf<String>()
        install(
            gpu(650, GpuInfo.Family.A6XX),
            lookup = { file, release -> item(file, release) },
            fetch = {},
            apply = { id, _ -> applied += id; "" },
        )
        assertEquals(setOf("auto", "fresh"), applied.toSet())
        assertFalse(ComponentsManager.manualQueued(null))
        assertFalse(ComponentsManager.manualQueued(JSONObject().put("auto", true)))
        assertTrue(ComponentsManager.manualQueued(JSONObject().put("kind", "original")))
    }

    @Test fun theCachedListingIsUsedBeforeRefreshing() {
        writeCatalog()
        assertEquals(cachedUrl, ComponentsManager.catalogItem(context, dxvk2, "Dxvk-gplasync-Linux")?.url)
    }

    @Test fun aCacheMissReadsTheRefreshedListingOnce() {
        var refreshes = 0
        val refreshed = item(dxvk2, "Dxvk-gplasync-Linux")
        val found = ComponentsManager.resolveCatalogItem(dxvk2, "Dxvk-gplasync-Linux", { emptyList() }, { refreshes += 1; listOf(refreshed) })
        assertEquals(refreshed, found)
        assertEquals(1, refreshes)
        assertNull(ComponentsManager.resolveCatalogItem("missing.wcp", "Dxvk-gplasync-Linux", { emptyList() }, { refreshes += 1; emptyList() }))
        assertEquals(2, refreshes)
        val cached = item(dxvk2, "Dxvk-gplasync-Linux")
        assertEquals(cached, ComponentsManager.resolveCatalogItem(dxvk2, "Dxvk-gplasync-Linux", { listOf(cached) }, { error("refresh") }))
    }

    @Test fun anUnreachableListingStillFindsEveryForcedPackage() {
        val rules = ComponentsManager.FORCED_PACKAGES.flatMap { listOfNotNull(it, it.autoRule()) } + listOf(
            ComponentsManager.bridgeDxvk(AppVulkan(1, 1, shaderInt64 = false, maxPushConstants = 128, source = "driver"))!!,
            ComponentsManager.bridgeDxvk(AppVulkan(1, 3, shaderInt64 = false, maxPushConstants = 256, source = "driver"))!!,
        )
        for (rule in rules) {
            val found = ComponentsManager.resolveCatalogItem(rule.file, rule.release, { emptyList() }, { emptyList() })
            assertNotNull(rule.file, found)
            assertEquals(rule.comp, found!!.comp)
            assertTrue(found.url, ComponentsManager.allowedDownload(found.url))
            assertTrue(found.url.endsWith("/releases/download/${rule.release}/${rule.file}"))
            assertTrue(Hashes.isGithubSha256(found.digest))
            assertTrue(found.size > 0)
        }
    }

    @Test fun theListingStillWinsOverThePinnedCopy() {
        val listed = item(ComponentsManager.DXVK_FOR_VULKAN_1_3_NO_INT64, "Dxvk-Linux")
        assertEquals(listed, ComponentsManager.resolveCatalogItem(listed.file, "Dxvk-Linux", { emptyList() }, { listOf(listed) }))
        assertNull(ComponentsManager.resolveCatalogItem(listed.file, "Dxvk-gplasync-Linux", { emptyList() }, { emptyList() }))
        assertNull(ComponentsManager.resolveCatalogItem("dxvk-3.1-linux.wcp", "Dxvk-Linux", { emptyList() }, { emptyList() }))
    }

    private fun gpu(model: Int, family: GpuInfo.Family) = GpuInfo("Adreno $model", model, family, "", false)

    private fun install(
        gpu: GpuInfo,
        lookup: (String, String) -> ComponentsManager.CatalogItem? = ::refuseLookup,
        fetch: (ComponentsManager.CatalogItem) -> Unit = ::refuseFetch,
        apply: (String, String) -> String = ::refuseApply,
    ) = ComponentsManager.ensureForcedPackages(context, gpu, lookup, fetch, apply)

    private fun installAuto(
        gpu: GpuInfo,
        fetch: (ComponentsManager.CatalogItem) -> Unit = {},
        apply: (String, String) -> String = ::refuseApply,
        applyAuto: (String, String) -> String = ::refuseApply,
        dxvkAuto: Boolean = true,
    ) = ComponentsManager.ensureForcedPackages(
        context, gpu, { file, release -> item(file, release) }, fetch, apply,
        applyAuto = applyAuto, dxvkAuto = dxvkAuto, follows = { it.id.startsWith("dd-") },
    )

    private fun refuseLookup(file: String, release: String): ComponentsManager.CatalogItem? = error("catalog $file $release")

    private fun refuseFetch(item: ComponentsManager.CatalogItem) { error("fetch ${item.file}") }

    private fun refuseApply(protonId: String, file: String): String = error("apply $protonId $file")

    private fun writeComponentPackage(file: String) {
        val archive = File(context.filesDir, "components/packages/$file")
        archive.parentFile!!.mkdirs()
        val profile = JSONObject().put("type", "DXVK-Linux").put("versionName", file).toString().toByteArray()
        TarArchiveOutputStream(ZstdOutputStream(archive.outputStream())).use { tar ->
            val filesDir = org.apache.commons.compress.archivers.tar.TarArchiveEntry("files/")
            tar.putArchiveEntry(filesDir)
            tar.closeArchiveEntry()
            val dxvkBytes = "test dxvk payload".toByteArray()
            val dxvkEntry = org.apache.commons.compress.archivers.tar.TarArchiveEntry("files/lib/wine/dxvk/aarch64-windows/d3d11.dll")
            dxvkEntry.size = dxvkBytes.size.toLong()
            tar.putArchiveEntry(dxvkEntry)
            tar.write(dxvkBytes)
            tar.closeArchiveEntry()
            val entry = org.apache.commons.compress.archivers.tar.TarArchiveEntry("profile.json")
            entry.size = profile.size.toLong()
            tar.putArchiveEntry(entry)
            tar.write(profile)
            tar.closeArchiveEntry()
        }
    }

    private fun writeCatalogItems(items: List<ComponentsManager.CatalogItem>) {
        val cache = File(context.filesDir, "components/catalog.json")
        cache.parentFile!!.mkdirs()
        cache.writeText(JSONObject().put("fetchedAt", System.currentTimeMillis())
            .put("items", JSONArray().apply {
                items.forEach { item ->
                    put(JSONObject().put("file", item.file).put("comp", item.comp).put("release", item.release)
                        .put("url", item.url).put("size", item.size).put("digest", item.digest))
                }
            }).toString())
    }

    private fun writeGameProfile(scope: String, comp: String, file: String) {
        val state = File(context.filesDir, "components/state.json")
        state.parentFile!!.mkdirs()
        state.writeText(
            JSONObject()
                .put("active", JSONObject())
                .put("queued", JSONObject())
                .put("profiles", JSONObject().put(scope, JSONObject().put(comp, file)))
                .toString(),
        )
    }

    private fun launchState() = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-components/desired.tsv")

    private fun pendingState() = File(context.filesDir, "components/state.pending.json")

    private fun writePendingState(state: JSONObject, launch: File) {
        pendingState().writeText(JSONObject()
            .put("state", state)
            .put("launchSha256", Hashes.sha256(launch))
            .toString())
    }

    private fun original(protonName: String, version: String = "experimental-11") =
        File(context.filesDir, "components/originals/$protonName/$version/dxvk.wcp")

    private fun assertDefaultDxvkRestoreRow(protonName: String, version: String = "experimental-11") {
        val row = launchState().readLines().map { it.split('\t') }.single {
            it.size == 7 && it[0] == "*" && it[1] == protonName && it[2] == version &&
                it[3] == "dxvk" && it[4].endsWith("/aarch64-windows/d3d11.dll")
        }
        assertNotEquals("-", row[6])
        val source = File(LinuxRuntime.rootDir(context), row[6].removePrefix("/"))
        assertEquals("bundled DXVK $version", source.readText())
        assertEquals(Hashes.sha256(source), row[5])
        assertTrue(original(protonName, version).isFile)
        val state = JSONObject(File(context.filesDir, "components/state.json").readText())
        assertEquals(listOf("dxvk"), state.getJSONArray("profiledComponents").let { values ->
            (0 until values.length()).map(values::getString)
        })
    }

    private fun proton(name: String, version: String = "experimental-11", dxvk: Boolean = true) {
        val dir = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/steamapps/common/$name")
        File(dir, "files/lib/wine").mkdirs()
        File(dir, "proton").writeText("#!/bin/sh\n")
        File(dir, "version").writeText("1 $version\n")
        if (dxvk) File(dir, "files/lib/wine/dxvk/aarch64-windows/d3d11.dll").apply {
            parentFile!!.mkdirs()
            writeText("bundled DXVK $version")
        }
    }

    private fun writeState(protonId: String, file: String, protonVersion: String) {
        val state = File(context.filesDir, "components/state.json")
        state.parentFile!!.mkdirs()
        val active = if (state.isFile) JSONObject(state.readText()).getJSONObject("active") else JSONObject()
        active.put(protonId, JSONObject().put("dxvk", JSONObject().put("file", file).put("protonVersion", protonVersion)))
        state.writeText(JSONObject().put("active", active).put("queued", JSONObject()).toString())
    }

    private val cachedUrl = "https://github.com/Droid-Deck/DroidDeck-Components/releases/download/Dxvk-gplasync-Linux/$dxvk2?cached=1"

    @Test fun aCachedListingFromAnotherRepositoryIsNotUsedAndIsReplacedOnceOnline() {
        val listing = ComponentsManager.releaseListing
        FexCatalog.refreshedAt = System.currentTimeMillis()
        val cache = File(context.filesDir, "components/catalog.json")
        try {
            writeCatalog("https://github.com/The412Banner/Nightlies/releases/download/Dxvk-gplasync-Linux/$dxvk2")
            ComponentsManager.releaseListing = { null }
            assertTrue(ComponentsManager.catalog(context, false).items.isEmpty())
            assertTrue(cache.readText().contains("The412Banner"))
            ComponentsManager.releaseListing = { url ->
                if (!url.endsWith("/Dxvk-gplasync-Linux")) null
                else JSONObject().put("assets", JSONArray().put(JSONObject().put("name", dxvk2).put("size", 4)
                    .put("digest", "sha256:" + "ab".repeat(32))
                    .put("browser_download_url", "https://github.com/Droid-Deck/DroidDeck-Components/releases/download/Dxvk-gplasync-Linux/$dxvk2"))).toString()
            }
            assertEquals(listOf(dxvk2), ComponentsManager.catalog(context, false).items.map { it.file })
            assertFalse(cache.readText().contains("The412Banner"))
        } finally {
            ComponentsManager.releaseListing = listing
            FexCatalog.refreshedAt = 0L
        }
    }

    private fun writeCatalog(url: String = cachedUrl) {
        val cache = File(context.filesDir, "components/catalog.json")
        cache.parentFile!!.mkdirs()
        cache.writeText(JSONObject()
            .put("fetchedAt", 1)
            .put("items", JSONArray().put(JSONObject()
                .put("file", dxvk2).put("comp", "dxvk").put("release", "Dxvk-gplasync-Linux")
                .put("url", url).put("size", 4).put("digest", "sha256:" + "ab".repeat(32))))
            .toString())
    }

    private fun item(file: String, release: String) = ComponentsManager.CatalogItem(
        file, "dxvk", release, "https://github.com/Droid-Deck/DroidDeck-Components/releases/download/$release/$file", 4, "sha256:" + "ab".repeat(32),
    )
}
