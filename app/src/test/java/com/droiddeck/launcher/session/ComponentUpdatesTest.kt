package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.droiddeck.launcher.core.Hashes
import com.github.luben.zstd.ZstdOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class ComponentUpdatesTest {
    private fun item(file: String, comp: String, release: String = ComponentsManager.DD_NIGHTLY) =
        ComponentsManager.CatalogItem(file, comp, release, "https://github.com/Droid-Deck/DroidDeck-Components/releases/download/x/$file",
            1, "sha256:" + "0".repeat(64), repository = ComponentsManager.catalogRepository(release))

    private val catalog = listOf(
        item("DD-dxvk-3.1.1+188-nightly.wcp", "dxvk"),
        item("DD-dxvk-3.1.1+190-nightly.wcp", "dxvk"),
        item("DD-dxvk-arm64ec-3.1.1+188-nightly.wcp", "dxvk"),
        item("DD-dxvk-gplasync-3.1.1+190-nightly.wcp", "dxvk"),
        item("dxvk-3.1.1-linux.wcp", "dxvk", "Dxvk-Linux"),
        item("DD-vkd3d-proton-3.1+30-nightly.wcp", "vkd3d"),
        item("DD-vkd3d-proton-arm64ec-3.1+30-nightly.wcp", "vkd3d"),
        item("DD-FEXCore-2611+3-nightly.wcp", "fex"),
    )

    @Test fun eachLineFollowsOnlyItsOwnPublishedFlavour() {
        assertEquals("DD-dxvk-3.1.1+190-nightly.wcp", ComponentUpdates.pick(catalog, ComponentUpdates.line("dxvk", false), emptySet())?.file)
        assertEquals("DD-dxvk-arm64ec-3.1.1+188-nightly.wcp", ComponentUpdates.pick(catalog, ComponentUpdates.line("dxvk", true), emptySet())?.file)
        assertEquals("DD-vkd3d-proton-arm64ec-3.1+30-nightly.wcp", ComponentUpdates.pick(catalog, ComponentUpdates.line("vkd3d", true), emptySet())?.file)
        assertEquals("DD-vkd3d-proton-3.1+30-nightly.wcp", ComponentUpdates.pick(catalog, ComponentUpdates.line("vkd3d", false), emptySet())?.file)
        assertEquals("DD-FEXCore-2611+3-nightly.wcp", ComponentUpdates.pick(catalog, ComponentUpdates.line("fex", true), emptySet())?.file)
        assertEquals("fex", ComponentUpdates.line("fex", false).key)
    }

    @Test fun aBadBuildIsSkippedAndNothingElseIsPickedInItsPlace() {
        val plain = ComponentUpdates.line("dxvk", false)
        assertNull(ComponentUpdates.pick(catalog, plain, setOf("DD-dxvk-3.1.1+190-nightly.wcp")))
        assertEquals("DD-dxvk-3.1.1+190-nightly.wcp", ComponentUpdates.pick(catalog, plain, setOf("DD-dxvk-3.1.1+188-nightly.wcp"))?.file)
        assertEquals("DD-dxvk-3.1.1+190-nightly.wcp", ComponentUpdates.pick(catalog, plain, setOf("DD-vkd3d-proton-3.1+40-nightly.wcp"))?.file)
        assertNull(ComponentUpdates.pick(catalog, ComponentUpdates.line("fex", false), setOf("DD-FEXCore-2611+3-nightly.wcp")))
        assertNull(ComponentUpdates.pick(catalog.filter { it.release != ComponentsManager.DD_NIGHTLY }, plain, emptySet()))
    }

    private fun pe(machine: Int, pe32plus: Boolean, hybrid: Boolean?): ByteArray {
        val b = ByteBuffer.allocate(0x800).order(ByteOrder.LITTLE_ENDIAN)
        b.put(0, 'M'.code.toByte()).put(1, 'Z'.code.toByte()).putInt(0x3c, 0x80)
        b.putInt(0x80, 0x4550).putShort(0x84, machine.toShort()).putShort(0x86, 1)
        val optional = 0x98
        val optionalSize = if (pe32plus) 240 else 224
        b.putShort(0x94, optionalSize.toShort())
        b.putShort(optional, if (pe32plus) 0x20b.toShort() else 0x10b.toShort())
        val section = optional + optionalSize
        b.putInt(section + 8, 0x1000).putInt(section + 12, 0x1000).putInt(section + 20, 0x400)
        if (hybrid != null && pe32plus) {
            b.putInt(optional + 112 + 10 * 8, 0x1100)
            b.putInt(0x500, 0x140)
            if (hybrid) b.putLong(0x500 + 0xC8, 0x180001000L)
        }
        return b.array()
    }

    @Test fun arm64ecAndArm64xImagesAreToldApartFromPlainX64ByTheirHybridMetadata() {
        assertEquals(true, ComponentUpdates.arm64ec(pe(0xaa64, true, true)))
        assertEquals(true, ComponentUpdates.arm64ec(pe(0x8664, true, true)))
        assertEquals(false, ComponentUpdates.arm64ec(pe(0x8664, true, false)))
        assertEquals(false, ComponentUpdates.arm64ec(pe(0x8664, true, null)))
        assertEquals(false, ComponentUpdates.arm64ec(pe(0x14c, false, null)))
        assertNull(ComponentUpdates.arm64ec(ByteArray(16)))
    }

    @Test fun onlyAHybridArm64ImageCountsAsArm64x() {
        assertTrue(ComponentUpdates.arm64x(pe(0xaa64, true, true)))
        assertFalse(ComponentUpdates.arm64x(pe(0x8664, true, true)))
        assertFalse(ComponentUpdates.arm64x(pe(0xaa64, true, false)))
        assertFalse(ComponentUpdates.arm64x(ByteArray(16)))
    }

    @Test fun arm64xChecksOnlyManagedHeadersAndHandlesDistantMetadataWithoutReadingWholeDlls() {
        val image = pe(0xaa64, true, true)
        val distant = 4 * 1024 * 1024
        val bytes = image.copyOf(distant + 208)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(0x98 + 240 + 20, distant - 0x100)
        image.copyInto(bytes, distant, 0x500, 0x500 + 208)
        var read = 0
        val managed = object : java.io.ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                read += len
                return super.read(b, off, len)
            }
        }
        val unrelated = object : java.io.InputStream() {
            override fun read(): Int = error("unmanaged file should not be probed")
        }
        assertTrue(ComponentUpdates.allArm64x(sequenceOf("debug.pdb" to unrelated, "D3D11.DLL" to managed), setOf("d3d11.dll")))
        assertTrue(read in 1..512)
        assertFalse(ComponentUpdates.arm64x(bytes.copyOf(512)))
    }

    @Test fun anArm64ecLineNeedsArm64xUnlessTheProtonsOwnBuildIsKnownNotToBe() {
        val ec = ComponentUpdates.line("dxvk", true)
        assertTrue(ComponentUpdates.needsArm64x(ec, listOf(true)))
        assertTrue(ComponentUpdates.needsArm64x(ec, listOf(null)))
        assertFalse(ComponentUpdates.needsArm64x(ec, listOf(false)))
        assertTrue(ComponentUpdates.needsArm64x(ec, listOf(false, true)))
        assertFalse(ComponentUpdates.needsArm64x(ec, listOf(false, false)))
        assertFalse(ComponentUpdates.needsArm64x(ComponentUpdates.line("dxvk", false), listOf(null)))
        assertFalse(ComponentUpdates.needsArm64x(ComponentUpdates.line("fex", false), listOf(null)))
    }

    private val log = """
        [2026-11-05 20:00:00] Game process added : AppID 49520 "/root/.local/share/Steam/linuxarm64/steam-launch-wrapper -- /root/.local/share/Steam/steamrtarm64/reaper SteamLaunch AppId=49520 -- '/root/.local/share/Steam/compatibilitytools.d/DroidDeck-Proton 11-12.1'/droiddeck-proton-wrap waitforexitandrun 'Borderlands2.exe'"
        [2026-11-05 20:00:05] Game process updated : AppID 49520 "x"
        [2026-11-05 20:10:00] Game process removed: AppID 49520 "x"
        [2026-11-05 20:11:00] Game process added : AppID 413150 "/root/.local/share/Steam/steamapps/common/Proton - Experimental/proton waitforexitandrun 'Stardew Valley.exe'"
        [2026-11-05 20:11:12] Game process removed: AppID 413150 "x"
        [2026-11-05 20:12:00] Game process added : AppID 22380 "/usr/bin/true no tool here"
        [2026-11-05 20:12:02] Game process removed: AppID 22380 "x"
    """.trimIndent().lines().asSequence()

    @Test fun launchesComeFromSteamsOwnProcessLinesWithTheirProtonAndDuration() {
        val runs = ComponentUpdates.launches(log, "")
        assertEquals(listOf(
            ComponentUpdates.Launch("49520", "DroidDeck-Proton 11-12.1", "2026-11-05 20:00:00", 600),
            ComponentUpdates.Launch("413150", "Proton - Experimental", "2026-11-05 20:11:00", 12),
        ), runs)
        assertEquals(listOf("413150"), ComponentUpdates.launches(log, "2026-11-05 20:10:30").map { it.app })
    }

    private fun run(app: String, start: String, seconds: Long) = ComponentUpdates.Launch(app, "DroidDeck-Proton 11-12.1", start, seconds)

    private val trial = ComponentUpdates.Trial("new.wcp", ComponentUpdates.ORIGINAL, "2026-11-05 12:00:00", emptyMap(), emptyMap())

    @Test fun aTrialAlreadyStartedAtTheFallbackBoundaryStillCounts() {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val state = JSONObject()
      val console = File(ComponentsManager.steamLogs(context), "console_log.txt")
      console.parentFile.mkdirs()
      val previous = run("100", "2026-11-05 13:00:00", 4)
      val fallback = previous.copy(app = "200")
      fun added(launch: ComponentUpdates.Launch) =
        "[${launch.start}] Game process added : AppID ${launch.app} \"/compatibilitytools.d/${launch.tool}/proton\"\n"
      console.writeText(added(previous))
      ComponentUpdater.recordFallbacks(context, state, setOf(previous.tool to "fex"))
      console.appendText(added(fallback))
      ComponentUpdater.recordFallbacks(context, state, emptySet())
      val history = state.getJSONObject("trialFallbacks")
      assertFalse(ComponentUpdater.usedFallback(context, history, "fex", previous))
      assertTrue(ComponentUpdater.usedFallback(context, history, "fex", fallback))
      assertFalse(ComponentUpdater.usedFallback(context, history, "fex", previous.copy(app = "300")))
    }

    @Test fun aSameSecondRetryUsesTheFallbackButTheFirstLaunchStillCounts() {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val console = File(ComponentsManager.steamLogs(context), "console_log.txt")
      console.parentFile!!.mkdirs()
      val tool = "DroidDeck-Proton 11-12.1"
      val date = "[2026-11-05 13:00:00]"
      val added = "$date Game process added : AppID 100 \"/compatibilitytools.d/$tool/proton\""
      val removed = "$date Game process removed: AppID 100 \"x\", ProcID 999\r\n"
      for (pid in listOf(true, false)) {
        val state = JSONObject()
        fun start(number: Int) = added + (if (pid) ", ProcID $number, IP 0.0.0.0:0" else "") + "\r\n"
        console.writeText(start(123) + removed)
        ComponentUpdater.recordFallbacks(context, state, setOf(tool to "fex"))
        console.appendText(start(456) + removed)
        ComponentUpdater.recordFallbacks(context, state, emptySet())
        console.appendText(start(789) + removed)
        val history = state.getJSONObject("trialFallbacks")
        val actual = ComponentUpdates.launches(console.readLines().asSequence(), "")
        assertEquals(listOf(false, true, false), actual.map { ComponentUpdater.usedFallback(context, history, "fex", it) })
      }
    }

    @Test fun aFallbackBootCannotClearTrialFailuresEvenAfterRepair() {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val state = JSONObject()
      val console = File(ComponentsManager.steamLogs(context), "console_log.txt")
      console.parentFile.mkdirs()
      val before = run("100", "2026-11-05 13:00:00", 4)
      val fallback = run("100", "2026-11-05 13:03:00", 600)
      val after = run("100", "2026-11-05 13:20:00", 4)
      console.writeText("[2026-11-05 13:01:00] before fallback")
      ComponentUpdater.recordFallbacks(context, state, setOf(before.tool to "fex"))
      val active = state.getJSONObject("trialFallbacks")
      assertTrue(ComponentUpdater.usedFallback(context, active, "fex", fallback))
      assertFalse(ComponentUpdater.usedFallback(context, active, "dxvk", fallback))
      assertFalse(ComponentUpdater.usedFallback(context, active, "fex", fallback.copy(tool = "other")))
      console.writeText("[2026-11-05 13:14:00] after fallback")
      ComponentUpdater.recordFallbacks(context, state, emptySet())
      val history = state.getJSONObject("trialFallbacks")
      val eligible = listOf(before, fallback, after).filterNot { ComponentUpdater.usedFallback(context, history, "fex", it) }
      assertEquals(listOf(before, after), eligible)
      assertTrue(ComponentUpdates.judge(trial.copy(booted = mapOf("100" to trial.previous)), eligible).rollBack)
    }

    @Test fun aGameThatBootedOnThePreviousBuildAndTwiceFailsOnTheNewOneRollsTheLineBack() {
        val verdict = ComponentUpdates.judge(trial, listOf(
            run("100", "2026-11-05 10:00:00", 900),
            run("100", "2026-11-05 13:00:00", 4),
            run("100", "2026-11-05 13:05:00", 6),
        ))
        assertTrue(verdict.rollBack)
        assertEquals(2, verdict.failed["100"])
    }

    @Test fun restoringALegacyBuildUnderAQualifiedNameKeepsItsRollbackHistory() {
        val legacy = "DD-dxvk-2.0-nightly.wcp"
        val restored = item(legacy, "dxvk").copy(repository = "droid-deck/droiddeck-components", localFile = "restored.wcp")
        val line = JSONObject().put("current", legacy)
            .put("booted", JSONObject().put("100", legacy).put("200", "another.wcp"))
        ComponentUpdater.restoreCurrent(line, legacy, restored.localFile, restored)
        assertEquals(restored.localFile, line.getString("current"))
        assertEquals(restored.repository, line.getString("currentRepository"))
        val history = line.getJSONObject("booted")
        val booted = history.keys().asSequence().associateWith { history.getString(it) }
        assertEquals(mapOf("100" to restored.localFile, "200" to "another.wcp"), booted)
        val failed = listOf(run("100", "2026-11-05 13:00:00", 4), run("100", "2026-11-05 13:05:00", 6))
        assertTrue(ComponentUpdates.judge(trial.copy(previous = restored.localFile, booted = booted), failed).rollBack)
    }

    @Test fun oneFailedBootOrAGameThatNeverBootedBeforeDoesNotRollBack() {
        assertFalse(ComponentUpdates.judge(trial, listOf(run("100", "2026-11-05 10:00:00", 900), run("100", "2026-11-05 13:00:00", 4))).rollBack)
        assertFalse(ComponentUpdates.judge(trial, listOf(run("200", "2026-11-05 13:00:00", 4), run("200", "2026-11-05 13:05:00", 4))).rollBack)
    }

    @Test fun aGameThatBootsOnTheNewBuildStopsCountingShortRunsAsFailures() {
        val verdict = ComponentUpdates.judge(trial, listOf(
            run("100", "2026-11-05 10:00:00", 900),
            run("100", "2026-11-05 13:00:00", 4),
            run("100", "2026-11-05 13:10:00", 1200),
            run("100", "2026-11-05 14:00:00", 4),
        ))
        assertFalse(verdict.rollBack)
        assertEquals("new.wcp", verdict.booted["100"])
        assertNull(verdict.failed["100"])
    }

    @Test fun bootsOnTheOriginalBeforeTheFirstUpdateLetTheFirstBuildRollBack() {
        val original = ComponentUpdates.Trial(ComponentUpdates.ORIGINAL, ComponentUpdates.ORIGINAL, "", emptyMap(), emptyMap())
        val before = ComponentUpdates.judge(original, listOf(run("100", "2026-11-05 10:00:00", 900), run("200", "2026-11-05 10:30:00", 3)))
        assertFalse(before.rollBack)
        assertEquals(mapOf("100" to ComponentUpdates.ORIGINAL), before.booted)
        val after = ComponentUpdates.judge(trial.copy(booted = before.booted), listOf(run("100", "2026-11-05 13:00:00", 4), run("100", "2026-11-05 13:05:00", 6)))
        assertTrue(after.rollBack)
    }

    @Test fun aProtonUpdatedInPlaceIsReadFromItsOwnFilesAgain() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = Files.createTempDirectory(context.cacheDir.toPath(), "proton").toFile()
        File(dir, "files/lib/wine/dxvk/aarch64-windows").apply { mkdirs() }.resolve("d3d11.dll").writeBytes(pe(0xaa64, true, true))
        val proton = ComponentsManager.Proton("Test-Proton", "Test Proton", dir, "/p", "Test-Proton-2", false)
        val state = File(context.filesDir, "components/state.json").apply { parentFile?.mkdirs() }
        fun active(version: String) = state.writeText(JSONObject().put("active", JSONObject().put("Test-Proton", JSONObject()
            .put("dxvk", JSONObject().put("file", "DD-dxvk-arm64ec-3.1.1+188-nightly.wcp").put("protonVersion", version)))).toString())

        active("Test-Proton-1")
        assertEquals(true, ComponentsManager.arm64ec(context, proton, "dxvk"))
        active("Test-Proton-2")
        assertNull(ComponentsManager.arm64ec(context, proton, "dxvk"))
    }

    @Test fun anIncompatibleRedownloadIsRejectedAndAFailedOneIsNot() {
        val ls = JSONObject()
        val old = "DD-dxvk-3.1.1+188-nightly.wcp"
        assertNull(ComponentUpdater.redownload(ls, old) { throw java.io.IOException("offline") })
        assertNull(ls.optJSONArray("bad"))

        assertEquals(false, ComponentUpdater.redownload(ls, old) { false })
        assertEquals(old, ls.getJSONArray("bad").getString(0))
        val next = ComponentUpdates.pick(catalog, ComponentUpdates.line("dxvk", false), setOf(old))
        assertEquals("DD-dxvk-3.1.1+190-nightly.wcp", next?.file)
    }

    @Test fun aFailedSaveKeepsTheLastGoodStateAndTheNextSaveReplacesItWhole() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = File(context.filesDir, "components").apply { mkdirs() }
        val state = File(dir, "updates.json")
        val saved = JSONObject().put("checkedAt", System.currentTimeMillis()).put("lines", JSONObject().put("fex", JSONObject()
            .put("current", "DD-FEXCore-2611+3-nightly.wcp").put("bad", JSONArray().put("DD-FEXCore-2611+2-nightly.wcp")))).toString()
        state.writeText(saved)
        state.setWritable(false)
        dir.setWritable(false)
        try {
            org.junit.Assume.assumeFalse(state.canWrite() || dir.canWrite())
            ComponentUpdater.ensure(context, false)
        } finally {
            dir.setWritable(true)
            state.setWritable(true)
        }
        assertEquals(saved, state.readText())

        ComponentUpdater.ensure(context, false)
        val fex = JSONObject(state.readText()).getJSONObject("lines").getJSONObject("fex")
        assertEquals("DD-FEXCore-2611+3-nightly.wcp", fex.getString("current"))
        assertEquals("DD-FEXCore-2611+2-nightly.wcp", fex.getJSONArray("bad").getString(0))
        assertFalse(state.readText() == saved)
        assertTrue(dir.list()!!.none { it.startsWith("updates.json.") })
    }

    @Test fun aLineWithAnUnfinishedRollbackTakesNoNewerBuildUntilItIsApplied() {
        assertTrue(ComponentUpdater.rollingBack(JSONObject().put("restore", JSONObject().put("proton", "DD-dxvk-2.5.wcp"))))
        assertTrue(ComponentUpdater.rollingBack(JSONObject().put("pendingNote", "rolled back")))
        assertFalse(ComponentUpdater.rollingBack(JSONObject().put("restore", JSONObject()).put("current", "DD-dxvk-2.4.wcp")))
    }

    @Test fun aRemovedProtonNoLongerHoldsItsLineInARollback() {
        val line = JSONObject().put("restore", JSONObject().put("gone", "DD-dxvk-2.5.wcp"))
        val state = JSONObject().put("lines", JSONObject().put("dxvk", line))
        ComponentUpdater.dropRemoved(state, emptyList())
        assertFalse(ComponentUpdater.rollingBack(line))
    }

    @Test fun aTwoDigitNightlyBuildIsNewerThanASingleDigitOne() {
        val items = listOf(item("DD-FEXCore-2611+9-nightly.wcp", "fex"), item("DD-FEXCore-2611+10-nightly.wcp", "fex"))
        assertEquals("DD-FEXCore-2611+10-nightly.wcp", ComponentUpdates.pick(items, ComponentUpdates.line("fex", false), emptySet())?.file)
        assertNull(ComponentUpdates.pick(items, ComponentUpdates.line("fex", false), setOf("DD-FEXCore-2611+10-nightly.wcp")))
    }

    @Test fun readsDuringSavesNeverLoseTheState() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val state = File(context.filesDir, "components/updates.json").apply { parentFile?.mkdirs() }
        state.writeText(JSONObject().put("checkedAt", System.currentTimeMillis()).put("lines", JSONObject().put("fex", JSONObject()
            .put("current", "DD-FEXCore-2611+3-nightly.wcp").put("bad", JSONArray().put("DD-FEXCore-2611+2-nightly.wcp")))).toString())
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val reader = Thread {
            while (!done.get()) {
                ComponentUpdater.settle(context)
                ComponentUpdater.status(context, "fex")
            }
        }.apply { start() }
        try {
            repeat(400) { ComponentUpdater.ensure(context, false) }
        } finally {
            done.set(true)
            reader.join()
        }
        val fex = JSONObject(state.readText()).getJSONObject("lines").getJSONObject("fex")
        assertEquals("DD-FEXCore-2611+2-nightly.wcp", fex.getJSONArray("bad").getString(0))
    }

    private fun fexCatalog(context: Context) {
        val releases = "https://github.com/Droid-Deck/DroidDeck-Components/releases/download/"
        val sha = "0".repeat(64)
        fun entry(v: String) = JSONObject().put("version", v).put("release", "fex-$v").put("series", "2612.1-$v")
            .put("linux", JSONObject().put("url", "${releases}fex-$v/fex.tzst").put("sha256", sha).put("size", 1))
        File(context.filesDir, "fex-catalog.json").writeText(JSONObject().put("release", "fex").put("version", "2612-r24")
            .put("url", "${releases}fex/fex.tzst").put("sha256", sha)
            .put("builds", JSONArray().put(entry("2612-r24")).put(entry("2612-r23"))).toString())
    }

    private fun fexHistory(context: Context, vararg lines: String) =
        File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context), "usr/local/share/fex-emu").apply { mkdirs() }
            .resolve(".droiddeck-history").writeText(lines.joinToString("") { "$it\n" })

    private fun fexTrial(context: Context, closes: Int, installed: String = "fex-2612-r24") {
        fexHistory(context, "2026-12-01 08:00:00 fex-2612-r23", "2026-12-01 10:00:00 $installed")
        val dir = File(context.filesDir, "components").apply { mkdirs() }
        File(dir, "updates.json").writeText(JSONObject().put("fexLinux", JSONObject().put("current", "fex-2612-r24")
            .put("previous", "fex-2612-r23").put("since", "2026-12-01 10:00:00")
            .put("booted", JSONObject().put("440", "fex-2612-r23"))).toString())
        val logs = File(SessionPrefs.steamRoot(context, "x86_64"), "logs").apply { mkdirs() }
        val tool = "/root/.local/share/Steam/compatibilitytools.d/Proton 10.0/proton waitforexitandrun"
        File(logs, "console_log.txt").writeText((1..closes).joinToString("") { i ->
            "[2026-12-01 10:0$i:00] Game process added : AppID 440 \"$tool\"\n[2026-12-01 10:0$i:05] Game process removed: AppID 440 \"$tool\"\n"
        })
    }

    @Test fun linuxFexAutoFirstPickFallsBackToTheNextBuildWithoutANote() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        fexCatalog(context)
        ComponentUpdater.ensure(context, false)
        val ls = JSONObject(File(context.filesDir, "components/updates.json").readText()).getJSONObject("fexLinux")
        assertEquals("fex-2612-r24", ls.getString("current"))
        assertEquals("fex-2612-r23", ls.getString("previous"))
        assertFalse(ls.has("note"))
        assertEquals("fex-2612-r24", ComponentUpdater.fexLinux(context)!!.build.tag)
    }

    @Test fun linuxFexTrialNeverFallsBackToABuildMissingFromTheCatalog() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        fexCatalog(context)
        fexHistory(context, "2026-12-01 08:00:00 fex-2610-r5")
        ComponentUpdater.ensure(context, false)
        val ls = JSONObject(File(context.filesDir, "components/updates.json").readText()).getJSONObject("fexLinux")
        assertEquals("fex-2612-r24", ls.getString("current"))
        assertEquals("fex-2612-r23", ls.getString("previous"))
        assertEquals("fex-2612-r23", ComponentUpdater.fexLinux(context)!!.previous!!.tag)
    }

    @Test fun linuxFexFirstTrialKeepsTheBootsOfTheInstalledBuild() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        fexCatalog(context)
        fexHistory(context, "2026-12-01 08:00:00 fex-2612-r23")
        val logs = File(SessionPrefs.steamRoot(context, "x86_64"), "logs").apply { mkdirs() }
        val tool = "/root/.local/share/Steam/compatibilitytools.d/Proton 10.0/proton waitforexitandrun"
        File(logs, "console_log.txt").writeText("[2026-12-01 09:00:00] Game process added : AppID 440 \"$tool\"\n[2026-12-01 09:05:00] Game process removed: AppID 440 \"$tool\"\n")
        ComponentUpdater.ensure(context, false)
        var ls = JSONObject(File(context.filesDir, "components/updates.json").readText()).getJSONObject("fexLinux")
        assertEquals("fex-2612-r24", ls.getString("current"))
        assertEquals("fex-2612-r23", ls.getString("previous"))
        assertEquals("fex-2612-r23", ls.getJSONObject("booted").optString("440"))
        fexHistory(context, "2026-12-01 08:00:00 fex-2612-r23", "2026-12-01 09:30:00 fex-2612-r24")
        File(logs, "console_log.txt").appendText((1..2).joinToString("") { i ->
            "[2026-12-01 10:0$i:00] Game process added : AppID 440 \"$tool\"\n[2026-12-01 10:0$i:05] Game process removed: AppID 440 \"$tool\"\n"
        })
        ComponentUpdater.ensure(context, false)
        ls = JSONObject(File(context.filesDir, "components/updates.json").readText()).getJSONObject("fexLinux")
        assertEquals("fex-2612-r23", ls.getString("current"))
        assertEquals(listOf("fex-2612-r24"), (0 until ls.getJSONArray("bad").length()).map { ls.getJSONArray("bad").getString(it) })
    }

    @Test fun linuxFexLaunchesBeforeTheInstalledBuildArrivedAreNotCounted() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        fexCatalog(context)
        fexHistory(context, "2026-12-01 09:30:00 fex-2612-r23")
        val logs = File(SessionPrefs.steamRoot(context, "x86_64"), "logs").apply { mkdirs() }
        val tool = "/root/.local/share/Steam/compatibilitytools.d/Proton 10.0/proton waitforexitandrun"
        File(logs, "console_log.txt").writeText("[2026-12-01 09:00:00] Game process added : AppID 440 \"$tool\"\n[2026-12-01 09:05:00] Game process removed: AppID 440 \"$tool\"\n")
        ComponentUpdater.ensure(context, false)
        val ls = JSONObject(File(context.filesDir, "components/updates.json").readText()).getJSONObject("fexLinux")
        assertEquals("fex-2612-r23", ls.getString("previous"))
        assertFalse(ls.optJSONObject("booted")?.has("440") ?: false)
    }

    @Test fun linuxFexClosesOnTheKeptPreviousBuildDoNotJudgeTheTrial() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        fexCatalog(context)
        fexTrial(context, closes = 2, installed = "fex-2612-r23")
        ComponentUpdater.ensure(context, false)
        val ls = JSONObject(File(context.filesDir, "components/updates.json").readText()).getJSONObject("fexLinux")
        assertEquals("fex-2612-r24", ls.getString("current"))
        assertFalse(ls.has("bad"))
        assertEquals("fex-2612-r23", ls.getJSONObject("booted").optString("440"))
        assertEquals(0, ls.getJSONObject("failed").optInt("440"))
    }

    @Test fun linuxFexRunsOnAnUnknownBuildAreNotJudged() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        fexCatalog(context)
        fexTrial(context, closes = 2, installed = "fex-2611-r9")
        ComponentUpdater.ensure(context, false)
        val ls = JSONObject(File(context.filesDir, "components/updates.json").readText()).getJSONObject("fexLinux")
        assertEquals("fex-2612-r24", ls.getString("current"))
        assertFalse(ls.has("bad"))
        assertFalse(ls.has("failed"))
        assertEquals("fex-2612-r23", ls.getJSONObject("booted").optString("440"))
    }

    @Test fun linuxFexAutoGoesBackWhenAGameClosesTwice() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        fexCatalog(context)
        fexTrial(context, closes = 2)
        ComponentUpdater.ensure(context, false)
        val ls = JSONObject(File(context.filesDir, "components/updates.json").readText()).getJSONObject("fexLinux")
        assertEquals("fex-2612-r23", ls.getString("current"))
        assertEquals("fex-2612-r24", ls.getJSONArray("bad").getString(0))
        assertEquals("fex-2612-r23", ComponentUpdater.fexLinux(context)!!.build.tag)
        assertTrue(ComponentUpdater.fexLinuxStatus(context)!!.note.isNotEmpty())
    }

    @Test fun linuxFexStaysAfterOneCloseAndAChosenBuildIsNeverRolledBack() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        fexCatalog(context)
        fexTrial(context, closes = 1)
        ComponentUpdater.ensure(context, false)
        assertEquals("fex-2612-r24", ComponentUpdater.fexLinux(context)!!.build.tag)
        SessionPrefs.setFexChoice(context, FexCatalog.Choice(FexCatalog.PAIR, pair = "fex-2612-r24"))
        try {
            fexTrial(context, closes = 2)
            ComponentUpdater.ensure(context, false)
            assertEquals("fex-2612-r24", ComponentUpdater.fexLinux(context)!!.build.tag)
            assertFalse(JSONObject(File(context.filesDir, "components/updates.json").readText()).getJSONObject("fexLinux").has("bad"))
        } finally {
            SessionPrefs.setFexChoice(context, FexCatalog.Choice())
        }
    }

    @Test fun closesOnAChosenBuildDoNotCountAgainstTheAutoTrial() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        fexCatalog(context)
        SessionPrefs.setFexChoice(context, FexCatalog.Choice(FexCatalog.PAIR, pair = "fex-2612-r23"))
        try {
            fexTrial(context, closes = 1)
            ComponentUpdater.ensure(context, false)
            SessionPrefs.setFexChoice(context, FexCatalog.Choice())
            val tool = "/root/.local/share/Steam/compatibilitytools.d/Proton 10.0/proton waitforexitandrun"
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            val now = System.currentTimeMillis() + 2000
            File(SessionPrefs.steamRoot(context, "x86_64"), "logs/console_log.txt").appendText(
                "[${fmt.format(java.util.Date(now))}] Game process added : AppID 440 \"$tool\"\n[${fmt.format(java.util.Date(now + 5000))}] Game process removed: AppID 440 \"$tool\"\n")
            ComponentUpdater.ensure(context, false)
            val ls = JSONObject(File(context.filesDir, "components/updates.json").readText()).getJSONObject("fexLinux")
            assertEquals("fex-2612-r24", ls.getString("current"))
            assertFalse(ls.has("bad"))
            assertEquals(1, ls.getJSONObject("failed").optInt("440"))
        } finally {
            SessionPrefs.setFexChoice(context, FexCatalog.Choice())
        }
    }

    private val fexDll = "files/lib/wine/aarch64-windows/libarm64ecfex.dll"

    private fun fexTool(context: Context, dir: String) =
        File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d/$dir")

    private fun fexProton(context: Context, dir: String, dll: String) {
        val tool = fexTool(context, dir)
        File(tool, "files/lib/wine/aarch64-windows").mkdirs()
        File(tool, "proton").writeText("")
        File(tool, "version").writeText("1 $dir\n")
        File(tool, fexDll).writeText(dll)
        File(tool, "files/lib/wine/aarch64-windows/libwow64fex.dll").writeText(dll)
    }

    private fun fexPackage(context: Context, name: String, dll: String) = wcp(context, name, mapOf(
        "profile.json" to JSONObject().put("type", "FEXCore-Linux").put("versionName", name.removeSuffix(".wcp")).toString().toByteArray(),
        fexDll to dll.toByteArray(),
        "files/lib/wine/aarch64-windows/libwow64fex.dll" to dll.toByteArray(),
    ))

    @Test fun aHiddenFexPairUsesOnlyItsVerifiedStoredWindowsPackage() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tag = "fex-2612-r24"
        val series = "2612.1-2612-r24"
        val file = "DD-FEXCore-$series.wcp"
        val tool = "DroidDeck-Proton-11-12.8"
        fexProton(context, tool, "bundled")
        fexPackage(context, file, "official")
        val packageFile = File(context.filesDir, "components/packages/$file")
        val catalog = File(context.filesDir, "fex-catalog.json")
        fexCatalog(context)
        val json = JSONObject(catalog.readText())
        val url = "https://github.com/Droid-Deck/DroidDeck-Components/releases/download/$tag/$file"
        json.getJSONArray("builds").getJSONObject(0).put("windows", JSONObject()
            .put("file", file).put("url", url).put("size", packageFile.length()).put("sha256", Hashes.sha256(packageFile)))
        catalog.writeText(json.toString())
        val builds = FexCatalog.cachedBuilds(context)
        val choice = FexCatalog.Choice(FexCatalog.PAIR, pair = tag)
        val original = ComponentsManager.sources(context, "fex")
        val alternate = File(packageFile.parentFile, "download-in-progress")
        assertTrue(packageFile.renameTo(alternate))
        val official = requireNotNull(ComponentsManager.fexWindowsItem(context, builds.first()))
        val fork = official.copy(repository = "fork/components", localFile = "fork.wcp")
        assertNull(ComponentUpdater.requestedWindows(listOf(fork), builds, choice, emptySet()))
        assertEquals(official, ComponentUpdater.requestedWindows(listOf(fork, official), builds, choice, emptySet()))
        val stored = File(packageFile.parentFile, official.localFile)
        try {
            ComponentsManager.saveSources(context, "fex", original.map { it.copy(hidden = true) })
            SessionPrefs.setFexChoice(context, choice)
            val root = com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context)
            val marker = File(root, "usr/local/share/fex-emu/.droiddeck-tag")
            marker.parentFile!!.mkdirs()
            marker.writeText("fex-2612-r23")
            File(root, "usr/local/bin/FEX").apply { parentFile!!.mkdirs(); writeText("FEX"); check(setExecutable(true)) }
            fexHistory(context, "2026-12-01 08:00:00 fex-2612-r23")
            ComponentUpdater.ensure(context, false)
            assertEquals("fex-2612-r23", ComponentUpdater.fexLinux(context)?.build?.tag)
            assertEquals("bundled", File(fexTool(context, tool), fexDll).readText())
            assertTrue(alternate.renameTo(stored))
            ComponentUpdater.ensure(context, false)
            assertEquals("bundled", File(fexTool(context, tool), fexDll).readText())
            assertEquals(listOf("DD_FEX_OFFLINE=1"), FexCatalog.sessionEnvironment(context))
            marker.writeText(tag)
            ComponentUpdater.ensure(context, false)
            assertEquals(tag, ComponentUpdater.fexLinux(context)?.build?.tag)
            assertEquals("official", File(fexTool(context, tool), fexDll).readText())
            assertEquals(official.localFile, ComponentUpdater.status(context, "fex").single { it.line == "fex" }.current)
            ComponentsManager.saveSources(context, "fex", original)
            json.getJSONArray("builds").getJSONObject(0).remove("windows")
            catalog.writeText(json.toString())
            assertEquals("fex-2612-r23", ComponentUpdater.fexLinux(context)?.build?.tag)
        } finally {
            SessionPrefs.setFexChoice(context, FexCatalog.Choice())
            ComponentsManager.saveSources(context, "fex", original)
        }
    }

    @Test fun autoFexHonoursRepositoryRejectionsEvenWhenTheDigestChanges() {
        val file = "DD-FEXCore-2612.1-r24.wcp"
        val tag = "fex-2612-r24"
        val republished = item(file, "fex", tag).copy(localFile = "new-digest.wcp")
        val windows = FexCatalog.Windows(file, republished.url, republished.digest.substringAfter(':'), republished.size)
        val builds = listOf(FexCatalog.Build(tag, "linux", "0".repeat(64), windows = windows))
        fun preferred(choice: FexCatalog.Choice, cutoff: String, repository: String = republished.repository) =
            ComponentUpdater.requestedWindows(listOf(republished), builds, choice, setOf("old-digest.wcp"), mapOf(repository to cutoff))

        assertNull(preferred(FexCatalog.Choice(), file))
        assertNull(preferred(FexCatalog.Choice(), "DD-FEXCore-2612.1-r25.wcp"))
        assertEquals(republished, preferred(FexCatalog.Choice(), "DD-FEXCore-2612.1-r23.wcp"))
        assertEquals(republished, preferred(FexCatalog.Choice(), file, "other/repo"))
        assertNull(preferred(FexCatalog.Choice(FexCatalog.MIX), file))
        assertNull(preferred(FexCatalog.Choice(FexCatalog.MIX, linux = tag), file))
        assertNull(ComponentUpdater.requestedWindows(listOf(republished), builds, FexCatalog.Choice(FexCatalog.MIX), setOf(republished.localFile)))
        assertEquals(republished, preferred(FexCatalog.Choice(FexCatalog.PAIR, pair = tag), file))
        assertEquals(republished, preferred(FexCatalog.Choice(FexCatalog.MIX, windows = republished.localFile), file))
    }

    @Test fun aMixChoiceOnlyPinsItsExplicitFexSides() {
        val linux = FexCatalog.Choice(FexCatalog.MIX, linux = "fex-2612-r24")
        assertTrue(ComponentUpdater.fexLinuxChosen(linux))
        assertFalse(ComponentUpdater.fexWindowsChosen(linux))

        val windows = FexCatalog.Choice(FexCatalog.MIX, windows = "windows.wcp")
        assertFalse(ComponentUpdater.fexLinuxChosen(windows))
        assertTrue(ComponentUpdater.fexWindowsChosen(windows))

        val pair = FexCatalog.Choice(FexCatalog.PAIR, pair = "fex-2612-r24")
        assertTrue(ComponentUpdater.fexLinuxChosen(pair))
        assertTrue(ComponentUpdater.fexWindowsChosen(pair))
    }

    @Test fun anExactMixSelectionCanDownloadFromAnOtherwiseNonNightlyCatalog() {
        val item = item("custom.wcp", "fex", "FexCore-Linux").copy(repository = "example/fex", localFile = "source-custom.wcp")
        val choice = FexCatalog.Choice(FexCatalog.MIX, windows = item.localFile)
        for (candidate in listOf(item, item.copy(release = "creator-v3"))) {
            val catalog = listOf(candidate)
            assertTrue(ComponentUpdater.hasUpdateOffers(catalog, choice))
            assertEquals(candidate, ComponentUpdater.requestedWindows(catalog, emptyList(), choice, emptySet()))
            assertFalse(ComponentUpdater.hasUpdateOffers(catalog, FexCatalog.Choice()))
            assertFalse(ComponentUpdater.hasUpdateOffers(catalog, choice.copy(windows = "another-source.wcp")))
        }
        assertFalse(ComponentUpdater.hasUpdateOffers(listOf(item.copy(file = "custom-bionic.wcp")), choice))
    }

    @Test fun aChosenWindowsFexIsPinnedWithoutTheNetwork() {
        val stored = setOf("mine.wcp")
        assertEquals("mine.wcp", ComponentUpdater.pinned("mine.wcp") { it in stored })
        assertNull(ComponentUpdater.pinned("DD-FEXCore-2612.1-r24.wcp") { it in stored })
        assertNull(ComponentUpdater.pinned(null) { it in stored })
    }

    @Test fun theDeviceWindowsFexGoesIntoEveryProtonOverItsOwnPickAndKeepsStoredFiles() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val first = "DroidDeck-Proton-11-12.8"
        val second = "DroidDeck-Proton-11-12.7"
        fexProton(context, first, "shipped-first")
        fexProton(context, second, "shipped-second")
        fexPackage(context, "DD-FEXCore-2611+50-nightly.wcp", "user")
        fexPackage(context, "DD-FEXCore-2611+52-nightly.wcp", "device")
        val protons = ComponentsManager.protons(context)
        assertEquals(2, protons.size)
        ComponentsManager.swap(context, protons.first { it.dir.name == first }.id, "DD-FEXCore-2611+50-nightly.wcp")
        assertEquals("user", File(fexTool(context, first), fexDll).readText())
        SessionPrefs.setComponentMode(context, "fex", ComponentUpdates.MANUAL)
        SessionPrefs.setFexChoice(context, FexCatalog.Choice(FexCatalog.MIX, windows = "DD-FEXCore-2611+52-nightly.wcp"))
        try {
            ComponentUpdater.ensure(context, false)
            assertEquals("device", File(fexTool(context, first), fexDll).readText())
            assertEquals("device", File(fexTool(context, second), fexDll).readText())
            val chosen = ComponentsManager.activeChoices(context)
            for (p in protons) assertEquals("DD-FEXCore-2611+52-nightly.wcp", chosen[p.id]?.get("fex")?.file)
            assertTrue(ComponentsManager.isStored(context, "DD-FEXCore-2611+50-nightly.wcp"))
            assertTrue(ComponentsManager.isStored(context, "DD-FEXCore-2611+52-nightly.wcp"))

        } finally {
            SessionPrefs.setFexChoice(context, FexCatalog.Choice())
        }
    }

    @Test fun onlyX86ProtonRunsOnTheArmClientJudgeLinuxFex() {
        val x64 = ComponentUpdates.Launch("1", "Proton - Experimental", "2026-12-01 10:02:00", 5)
        val x86 = ComponentUpdates.Launch("2", "Proton 10.0", "2026-12-01 10:01:00", 5)
        val arm = ComponentUpdates.Launch("3", "Proton 11.0 (ARM64)", "2026-12-01 10:00:00", 5)
        val droid = ComponentUpdates.Launch("4", "DroidDeck-Proton-11-14.5-x86_64", "2026-12-01 10:03:00", 5)
        val droidArm = ComponentUpdates.Launch("5", "DroidDeck-Proton-11-14.5", "2026-12-01 10:04:00", 5)
        val steam = java.nio.file.Files.createTempDirectory("fexruns").toFile()
        try {
            File(steam, "compatibilitytools.d/${droid.tool}/files/lib/wine/x86_64-unix").mkdirs()
            File(steam, "compatibilitytools.d/${droidArm.tool}/files/lib/wine/x86_64-unix").mkdirs()
            File(steam, "compatibilitytools.d/${droidArm.tool}/files/bin-arm64").mkdirs()
            File(steam, "compatibilitytools.d/${arm.tool}/files/bin-arm64").mkdirs()
            assertEquals(listOf(x86, x64, droid),
                ComponentUpdater.fexRuns(listOf(x64), listOf(arm, x86, droid, droidArm)) { ComponentUpdater.x86Tool(steam, it) })
        } finally {
            java.nio.file.Files.walk(steam.toPath()).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(java.nio.file.Files::delete) }
        }
    }

    private fun proton(dir: String, valve: Boolean = false, version: String = "$dir-1") =
        ComponentsManager.Proton(dir, dir, File("/steam/compatibilitytools.d/$dir"), "/p/$dir", version, valve)

    @Test fun autoFollowsOnlyDroidDeckProton() {
        assertTrue(ComponentUpdates.follows(proton("DroidDeck-Proton-10.0-7")))
        assertFalse(ComponentUpdates.follows(proton("DroidDeck-Proton-10.0-7", valve = true)))
        assertFalse(ComponentUpdates.follows(proton("droiddeck-proton-arm64")))
        assertFalse(ComponentUpdates.follows(proton("droiddeck-proton-11-arm64")))
        assertFalse(ComponentUpdates.follows(proton("GE-Proton10-25")))
        assertFalse(ComponentUpdates.follows(proton("proton-cachyos-10.0-20251101-slr-arm64")))
    }

    @Test fun onlyAutosOwnBuildsInOtherProtonsAreHandedBack() {
        val dd = proton("DroidDeck-Proton-10.0-7")
        val ge = proton("GE-Proton10-25")
        val valve = proton("Proton - Experimental", valve = true)
        val choices = mapOf(
            dd.id to mapOf("dxvk" to ComponentsManager.Choice("DD-dxvk-3.1.1+190-nightly.wcp", false, dd.version)),
            ge.id to mapOf(
                "dxvk" to ComponentsManager.Choice("DD-dxvk-3.1.1+190-nightly.wcp", false, ge.version),
                "vkd3d" to ComponentsManager.Choice("vkd3d-proton-3.0-mine.wcp", false, ge.version),
                "fex" to ComponentsManager.Choice("DD-FEXCore-2611+3-nightly.wcp", false, "GE-Proton10-24"),
            ),
            valve.id to mapOf(
                "fex" to ComponentsManager.Choice("DD-FEXCore-2611+3-nightly.wcp", false, valve.version),
                "dxvk" to ComponentsManager.Choice("DD-dxvk-3.1.1+190-nightly.wcp", true, valve.version),
            ),
        )
        val placed = setOf("DD-dxvk-3.1.1+190-nightly.wcp", "DD-FEXCore-2611+3-nightly.wcp")
        assertEquals(
            setOf(ge.id to "dxvk", valve.id to "fex"),
            ComponentUpdates.strays(listOf(dd, ge, valve), choices, placed).map { (p, c) -> p.id to c }.toSet(),
        )
    }

    @Test fun aProtonMissingFromDiscoveryKeepsTheHandBackPending() {
        val dd = proton("DroidDeck-Proton-10.0-7")
        val ge = proton("GE-Proton10-25")
        val placed = setOf("DD-dxvk-3.1.1+190-nightly.wcp")
        val choices = mapOf(ge.id to mapOf("dxvk" to ComponentsManager.Choice("DD-dxvk-3.1.1+190-nightly.wcp", false, ge.version)))
        assertTrue(ComponentUpdates.unseen(listOf(dd), choices, placed))
        assertFalse(ComponentUpdates.unseen(listOf(dd, ge), choices, placed))
        assertFalse(ComponentUpdates.unseen(listOf(dd), choices, emptySet()))
    }

    @Test fun queuedAutoBuildsInOtherProtonsAreDroppedAndEverythingElseStays() {
        org.junit.Assume.assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val state = File(context.filesDir, "components/state.json").apply { parentFile?.mkdirs() }
        fun pkg(file: String, auto: Boolean = false) = JSONObject().put("kind", "package").put("file", file).put("label", file).apply { if (auto) put("auto", true) }
        state.writeText(JSONObject().put("queued", JSONObject()
            .put("GE-Proton10-25", JSONObject().put("dxvk", pkg("DD-dxvk-3.1.1+190-nightly.wcp")).put("vkd3d", pkg("vkd3d-proton-3.0-mine.wcp"))
                .put("fex", pkg("DD-FEXCore-2611+3-nightly.wcp", auto = true)))
            .put("proton-cachyos-10.0-arm64", JSONObject().put("dxvk", pkg("DD-dxvk-3.1.1+190-nightly.wcp")))
            .put("DroidDeck-Proton-10.0-7", JSONObject().put("dxvk", pkg("DD-dxvk-3.1.1+190-nightly.wcp")))).toString())
        val placed = setOf("DD-dxvk-3.1.1+190-nightly.wcp", "DD-FEXCore-2611+3-nightly.wcp")
        assertEquals(2, ComponentsManager.dropQueuedPackages(context, placed, ComponentUpdates::ownId))
        val queued = JSONObject(state.readText()).getJSONObject("queued")
        assertEquals(setOf("vkd3d", "fex"), queued.getJSONObject("GE-Proton10-25").keys().asSequence().toSet())
        assertFalse(queued.has("proton-cachyos-10.0-arm64"))
        assertTrue(queued.getJSONObject("DroidDeck-Proton-10.0-7").has("dxvk"))
    }

    @Test fun aQueuedSwapIsNotReplacedByTheHandBack() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val state = File(context.filesDir, "components/state.json").apply { parentFile?.mkdirs() }
        val queued = JSONObject().put("kind", "package").put("file", "vkd3d-proton-3.0-mine.wcp").put("label", "3.0")
        state.writeText(JSONObject().put("queued", JSONObject().put("GE-Proton10-25", JSONObject().put("vkd3d", queued))).toString())
        assertFalse(ComponentsManager.restoreUnlessQueued(context, "GE-Proton10-25", "vkd3d", "GE-Proton10-25"))
        val after = JSONObject(state.readText()).getJSONObject("queued").getJSONObject("GE-Proton10-25").getJSONObject("vkd3d")
        assertEquals("vkd3d-proton-3.0-mine.wcp", after.getString("file"))
    }

    @Test fun aSourceThatFailsToListKeepsItsPreviousPackages() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val release = ComponentsManager.DD_NIGHTLY
        val file = "DD-dxvk-arm64ec-3.1.1+198-nightly.wcp"
        val legacy = JSONObject().put("file", file).put("release", release).put("comp", "dxvk")
            .put("url", "https://github.com/Droid-Deck/DroidDeck-Components/releases/download/$release/$file")
            .put("size", 1).put("digest", "sha256:" + "0".repeat(64))
        File(context.filesDir, "components/catalog.json").apply {
            parentFile!!.mkdirs()
            writeText(JSONObject().put("items", JSONArray().put(legacy)).put("fetchedAt", 1).toString())
        }
        val refresher = ComponentsManager.catalogRefresher
        try {
            ComponentsManager.catalogRefresher = { _, _, _, _ -> error("offline") }
            val result = ComponentsManager.catalog(context, true, setOf("dxvk"))
            assertEquals(listOf(file), result.items.map { it.file })
            assertEquals(listOf("dxvk:${ComponentsManager.DD_COMPONENTS}"), result.failed)
        } finally {
            ComponentsManager.catalogRefresher = refresher
        }
    }

    @Test fun everyBuildAutoEverPlacedCountsAsItsOwn() {
        val state = JSONObject().put("lines", JSONObject()
            .put("dxvk", JSONObject().put("current", "b.wcp").put("previous", ComponentUpdates.ORIGINAL)
                .put("owned", JSONArray().put("a.wcp").put("b.wcp")).put("bad", JSONArray().put("c.wcp")))
            .put("fex", JSONObject().put("current", "f2.wcp").put("previous", "f1.wcp")))
        assertEquals(setOf("a.wcp", "b.wcp", "c.wcp", "f1.wcp", "f2.wcp"), ComponentUpdater.placed(state))
        assertEquals(emptySet<String>(), ComponentUpdater.placed(JSONObject()))
    }

    @Test fun theBuildsAutoAppliedAreListedPerProton() {
        val state = JSONObject().put("lines", JSONObject()
            .put("dxvk-arm64ec", JSONObject().put("current", "b.wcp").put("applied", JSONObject().put("dd-proton", "b.wcp").put("other", "")))
            .put("fex", JSONObject().put("applied", JSONObject().put("dd-proton", "f.wcp")))
            .put("vkd3d", JSONObject().put("current", "v.wcp")))
        assertEquals(mapOf("dd-proton" to setOf("b.wcp", "f.wcp")), ComponentUpdater.applied(state))
        assertEquals(emptyMap<String, Set<String>>(), ComponentUpdater.applied(JSONObject()))
    }

    @Test fun aBuildAutoMovedPastStillCountsUntilTheHandBackCompletes() {
        val first = JSONObject().put("lines", JSONObject().put("dxvk", JSONObject().put("current", "a.wcp")))
        val remembered = ComponentUpdater.placed(first)
        val later = JSONObject().put(ComponentUpdater.HAND_BACK_FILES, JSONArray(remembered.sorted()))
            .put("lines", JSONObject().put("dxvk", JSONObject().put("current", "c.wcp").put("previous", "b.wcp")))
        val placed = ComponentUpdater.placed(later)
        assertEquals(setOf("a.wcp", "b.wcp", "c.wcp"), placed)
        val proton = proton("GE-Proton10-25")
        val choices = mapOf(proton.id to mapOf("dxvk" to ComponentsManager.Choice("a.wcp", false, proton.version)))
        assertTrue(ComponentUpdates.unseen(emptyList(), choices, placed))
    }

    @Test fun onlyTheCurrentAndThePreviousBuildAndUserSelectionsAreKept() {
        assertEquals(setOf("b.wcp", "a.wcp", "mine.wcp"), ComponentUpdates.keep("b.wcp", "a.wcp", setOf("mine.wcp")))
        assertEquals(setOf("b.wcp"), ComponentUpdates.keep("b.wcp", ComponentUpdates.ORIGINAL, emptySet()))
    }

    private fun choice(file: String, auto: Boolean = false) = ComponentsManager.Choice(file, auto, "1")

    @Test fun aBuildTheUserPickedOnAProtonIsNeverReplacedByAuto() {
        val auto = setOf("DD-dxvk-3.1.1+188-nightly.wcp", "DD-dxvk-3.1.1+190-nightly.wcp")
        assertTrue(ComponentUpdates.manual(choice("DD-dxvk-gplasync-3.1.1+190-nightly.wcp"), null, auto))
        assertTrue(ComponentUpdates.manual(choice("DD-dxvk-3.1.1+188-nightly.wcp"), "DD-dxvk-3.1.1+190-nightly.wcp", auto))
        assertFalse(ComponentUpdates.manual(choice("DD-dxvk-3.1.1+190-nightly.wcp"), "DD-dxvk-3.1.1+190-nightly.wcp", auto))
        assertFalse(ComponentUpdates.manual(choice("DD-dxvk-3.1.1+188-nightly.wcp"), null, auto))
        assertFalse(ComponentUpdates.manual(choice("original 11-7.4"), null, auto))
        assertFalse(ComponentUpdates.manual(choice("dxvk-2.6.2-linux.wcp", auto = true), null, auto))
        assertFalse(ComponentUpdates.manual(null, null, auto))
    }

    @Test fun aQueuedSwapThatNeverRanLeavesTheOldAutoBuildToAuto() {
        val auto = setOf("DD-dxvk-3.1.1+188-nightly.wcp", "DD-dxvk-3.1.1+190-nightly.wcp")
        assertFalse(ComponentUpdates.manual(choice("DD-dxvk-3.1.1+188-nightly.wcp"), "DD-dxvk-3.1.1+188-nightly.wcp", auto, "DD-dxvk-3.1.1+190-nightly.wcp"))
        assertFalse(ComponentUpdates.manual(choice("DD-dxvk-3.1.1+190-nightly.wcp"), "DD-dxvk-3.1.1+188-nightly.wcp", auto, "DD-dxvk-3.1.1+190-nightly.wcp"))
        assertTrue(ComponentUpdates.manual(choice("DD-dxvk-3.1.1+186-nightly.wcp"), "DD-dxvk-3.1.1+188-nightly.wcp", auto, "DD-dxvk-3.1.1+190-nightly.wcp"))
    }

    @Test fun oldBuildsOfAnAutoLineAreDeletedButOtherFlavoursAndKeptBuildsStay() {
        val line = ComponentUpdates.line("dxvk", false)
        val stored = listOf(
            "DD-dxvk-3.1.1+186-nightly.wcp", "DD-dxvk-3.1.1+188-nightly.wcp", "DD-dxvk-3.1.1+190-nightly.wcp",
            "DD-dxvk-arm64ec-3.1.1+188-nightly.wcp", "DD-dxvk-gplasync-3.1.1+190-nightly.wcp", "dxvk-2.6.2-linux.wcp",
        )
        val keep = ComponentUpdates.keep("DD-dxvk-3.1.1+190-nightly.wcp", "DD-dxvk-3.1.1+188-nightly.wcp", emptySet())
        assertEquals(listOf("DD-dxvk-3.1.1+186-nightly.wcp"), ComponentUpdates.stale(line, emptySet(), stored, keep, "DD-dxvk-3.1.1+190-nightly.wcp"))
        assertEquals(listOf("DD-dxvk-3.1.1+184-nightly.wcp", "DD-dxvk-3.1.1+186-nightly.wcp"),
            ComponentUpdates.stale(line, setOf("DD-dxvk-3.1.1+184-nightly.wcp", "DD-dxvk-3.1.1+190-nightly.wcp"), stored, keep, "DD-dxvk-3.1.1+190-nightly.wcp"))
        assertEquals(emptyList<String>(), ComponentUpdates.stale(line, emptySet(), stored, keep + "DD-dxvk-3.1.1+186-nightly.wcp", "DD-dxvk-3.1.1+190-nightly.wcp"))
        assertEquals(emptyList<String>(), ComponentUpdates.stale(null, emptySet(), stored, keep, "DD-dxvk-3.1.1+190-nightly.wcp"))
    }

    @Test fun aNewerAutoBuildIsKeptUnlessItWasRolledBack() {
        val line = ComponentUpdates.line("dxvk", false)
        val owned = setOf("DD-dxvk-3.1.1+188-nightly.wcp", "DD-dxvk-3.1.1+192-nightly.wcp", "DD-dxvk-3.1.1+194-nightly.wcp")
        val current = "DD-dxvk-3.1.1+190-nightly.wcp"
        val keep = ComponentUpdates.keep(current, ComponentUpdates.ORIGINAL, emptySet())
        assertEquals(listOf("DD-dxvk-3.1.1+188-nightly.wcp", "DD-dxvk-3.1.1+194-nightly.wcp"),
            ComponentUpdates.stale(line, owned, emptyList(), keep, current, setOf("DD-dxvk-3.1.1+194-nightly.wcp")))
        assertEquals(listOf("DD-dxvk-3.1.1+188-nightly.wcp"), ComponentUpdates.stale(line, owned, emptyList(), keep, current))
    }

    @Test fun anImportBeforePruningTakesTheFileAwayFromAuto() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val updates = File(context.filesDir, "components/updates.json").apply { parentFile?.mkdirs() }
        updates.writeText(JSONObject().put("lines", JSONObject().put("dxvk", JSONObject()
            .put("current", "DD-dxvk-3.1.1+190-nightly.wcp")
            .put("owned", JSONArray(listOf("DD-dxvk-3.1.1+190-nightly.wcp", "DD-dxvk-3.1.1+194-nightly.wcp")))
            .put("bad", JSONArray(listOf("DD-dxvk-3.1.1+194-nightly.wcp"))))).toString())
        ComponentUpdater.disown(context, "DD-dxvk-3.1.1+194-nightly.wcp")
        val line = JSONObject(updates.readText()).getJSONObject("lines").getJSONObject("dxvk")
        val owned = (0 until line.getJSONArray("owned").length()).map { line.getJSONArray("owned").getString(it) }.toSet()
        assertEquals(setOf("DD-dxvk-3.1.1+190-nightly.wcp"), owned)
        val auto = ComponentUpdater.placed(JSONObject(updates.readText()))
        assertFalse("DD-dxvk-3.1.1+194-nightly.wcp" in auto)
        assertTrue(ComponentUpdates.manual(choice("DD-dxvk-3.1.1+194-nightly.wcp"), null, auto, "DD-dxvk-3.1.1+190-nightly.wcp"))
        val keep = ComponentUpdates.keep("DD-dxvk-3.1.1+190-nightly.wcp", ComponentUpdates.ORIGINAL, emptySet())
        assertEquals(emptyList<String>(), ComponentUpdates.stale(ComponentUpdates.line("dxvk", false), owned,
            listOf("DD-dxvk-3.1.1+194-nightly.wcp"), keep, "DD-dxvk-3.1.1+190-nightly.wcp", setOf("DD-dxvk-3.1.1+194-nightly.wcp")))
    }

    @Test fun aRolledBackBuildTheUserImportsAgainIsKept() {
        val line = ComponentUpdates.line("dxvk", false)
        val current = "DD-dxvk-3.1.1+190-nightly.wcp"
        val bad = setOf("DD-dxvk-3.1.1+194-nightly.wcp")
        val keep = ComponentUpdates.keep(current, ComponentUpdates.ORIGINAL, emptySet())
        assertEquals(listOf("DD-dxvk-3.1.1+194-nightly.wcp"),
            ComponentUpdates.stale(line, bad, listOf("DD-dxvk-3.1.1+194-nightly.wcp"), keep, current, bad))
        assertEquals(emptyList<String>(), ComponentUpdates.stale(line, emptySet(), listOf("DD-dxvk-3.1.1+194-nightly.wcp"), keep, current, bad))
    }

    @Test fun aNewerBuildTheUserStoredIsNotPrunedBeforeAutoCatchesUp() {
        val line = ComponentUpdates.line("dxvk", false)
        val stored = listOf("DD-dxvk-3.1.1+186-nightly.wcp", "DD-dxvk-3.1.1+192-nightly.wcp")
        val keep = ComponentUpdates.keep("DD-dxvk-3.1.1+190-nightly.wcp", ComponentUpdates.ORIGINAL, emptySet())
        assertEquals(listOf("DD-dxvk-3.1.1+186-nightly.wcp"), ComponentUpdates.stale(line, emptySet(), stored, keep, "DD-dxvk-3.1.1+190-nightly.wcp"))
        assertEquals(listOf("DD-dxvk-3.1.1+184-nightly.wcp"),
            ComponentUpdates.stale(line, setOf("DD-dxvk-3.1.1+184-nightly.wcp"), stored, emptySet(), ComponentUpdates.ORIGINAL))
    }

    @Test fun aPackageLeftSelectedOnARemovedProtonIsNoLongerKept() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        File(context.filesDir, "components/state.json").apply { parentFile?.mkdirs() }.writeText(JSONObject()
            .put("active", JSONObject().put("DroidDeck-Proton-11-7.4", JSONObject()
                .put("dxvk", JSONObject().put("file", "DD-dxvk-3.1.1+186-nightly.wcp").put("protonVersion", "11-7.4"))))
            .put("profiles", JSONObject().put("app:1", JSONObject().put("dxvk", "mine.wcp"))).toString())
        assertEquals(setOf("mine.wcp"), ComponentsManager.selectedPackages(context))
    }

    @Test fun pruningNeverDeletesAPackageAGameProfileSelected() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = File(context.filesDir, "components").apply { mkdirs() }
        File(dir, "state.json").writeText(JSONObject()
            .put("profiles", JSONObject().put("app:1", JSONObject().put("dxvk", "DD-dxvk-3.1.1+186-nightly.wcp"))).toString())
        val packages = File(dir, "packages").apply { mkdirs() }
        val kept = File(packages, "DD-dxvk-3.1.1+186-nightly.wcp").apply { writeText("x") }
        val old = File(packages, "DD-dxvk-3.1.1+184-nightly.wcp").apply { writeText("x") }
        assertFalse(ComponentsManager.deleteUnused(context, kept.name))
        assertTrue(kept.isFile)
        assertEquals("DD-dxvk-3.1.1+186-nightly.wcp", JSONObject(File(dir, "state.json").readText())
            .getJSONObject("profiles").getJSONObject("app:1").getString("dxvk"))
        assertTrue(ComponentsManager.deleteUnused(context, old.name))
        assertFalse(old.isFile)
        assertFalse(ComponentsManager.deleteUnused(context, old.name))
    }

    @Test fun aSelectionStaysLiveWhenAnotherInstallSharesItsProtonId() {
        fun p(version: String) = ComponentsManager.Proton("GE-Proton", "GE-Proton", File("/steam/$version"), "/p", version, false)
        val state = JSONObject().put("active", JSONObject().put("GE-Proton", JSONObject()
            .put("dxvk", JSONObject().put("file", "DD-dxvk-3.1.1+186-nightly.wcp").put("protonVersion", "2"))))
        assertTrue("DD-dxvk-3.1.1+186-nightly.wcp" in ComponentsManager.packagesInUse(state, listOf(p("1"), p("2"))))
        assertTrue("DD-dxvk-3.1.1+186-nightly.wcp" in ComponentsManager.packagesInUse(state, listOf(p("2"), p("1"))))
        assertFalse("DD-dxvk-3.1.1+186-nightly.wcp" in ComponentsManager.packagesInUse(state, listOf(p("1"))))
        val entry = state.getJSONObject("active").getJSONObject("GE-Proton").getJSONObject("dxvk")
        assertTrue(ComponentsManager.liveOnAny("active", entry, listOf(p("1"), p("2"))))
        assertFalse(ComponentsManager.liveOnAny("active", entry, listOf(p("1"))))
        assertFalse(ComponentsManager.liveOnAny("active", entry, null))
    }

    @Test fun aPackageIsArm64xOnlyWhenEveryGraphicsDllInItIs() {
        val owned = setOf("d3d11.dll", "dxgi.dll", "d3d9.dll")
        val hybrid = pe(0xaa64, true, true)
        val ec = pe(0x8664, true, true)
        assertTrue(ComponentUpdates.allArm64x(mapOf("d3d11.dll" to hybrid, "dxgi.dll" to hybrid, "openvr_api_dxvk.dll" to pe(0x8664, true, false)), owned))
        assertFalse(ComponentUpdates.allArm64x(mapOf("d3d11.dll" to hybrid, "dxgi.dll" to ec), owned))
        assertFalse(ComponentUpdates.allArm64x(mapOf("D3D9.DLL" to ec, "d3d11.dll" to hybrid), owned))
        assertFalse(ComponentUpdates.allArm64x(mapOf("openvr_api_dxvk.dll" to hybrid), owned))
        assertFalse(ComponentUpdates.allArm64x(emptyMap(), owned))
    }

    private fun wcp(context: Context, name: String, dlls: Map<String, ByteArray>) {
        val out = File(context.filesDir, "components/packages/$name").apply { parentFile!!.mkdirs() }
        TarArchiveOutputStream(ZstdOutputStream(out.outputStream())).use { tar ->
            for ((path, body) in dlls) {
                tar.putArchiveEntry(TarArchiveEntry(path).apply { size = body.size.toLong() })
                tar.write(body)
                tar.closeArchiveEntry()
            }
        }
    }

    @Test fun anImportWaitsForPruningAndLeavesTheFileTheUsers() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "DD-dxvk-3.1.1+194-nightly.wcp"
        File(context.filesDir, "components/updates.json").apply { parentFile?.mkdirs() }.writeText(JSONObject().put("lines", JSONObject()
            .put("dxvk", JSONObject().put("current", "DD-dxvk-3.1.1+190-nightly.wcp").put("owned", JSONArray(listOf(name))))).toString())
        wcp(context, "source.wcp", mapOf("profile.json" to JSONObject().put("type", "DXVK-Linux").put("versionName", "3.1.1+194").toString().toByteArray()))
        val source = File(context.filesDir, "source.wcp").also { File(context.filesDir, "components/packages/source.wcp").renameTo(it) }
        val lock = ComponentUpdater::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(ComponentUpdater)
        val held = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val pruning = Thread { synchronized(lock) { held.countDown(); release.await() } }.apply { start() }
        held.await()
        val importing = Thread { ComponentUpdater.importPackage(context, source, name) }.apply { start() }
        importing.join(300)
        assertTrue(importing.isAlive)
        assertFalse(File(context.filesDir, "components/packages/$name").exists())
        release.countDown()
        pruning.join()
        importing.join(5000)
        assertTrue(File(context.filesDir, "components/packages/$name").isFile)
        val state = JSONObject(File(context.filesDir, "components/updates.json").readText())
        assertEquals(0, state.getJSONObject("lines").getJSONObject("dxvk").getJSONArray("owned").length())
        assertFalse(name in ComponentUpdater.placed(state))
    }

    @Test fun aStoredPackageWithOneArm64ecOnlyDllIsNotArm64x() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = "files/lib/wine/dxvk/aarch64-windows"
        val hybrid = pe(0xaa64, true, true)
        wcp(context, "mixed.wcp", mapOf("$dir/d3d11.dll" to hybrid, "$dir/dxgi.dll" to pe(0x8664, true, true),
            "files/lib/wine/dxvk/i386-windows/d3d11.dll" to pe(0x14c, false, null)))
        wcp(context, "hybrid.wcp", mapOf("./$dir/d3d11.dll" to hybrid, "./$dir/dxgi.dll" to hybrid,
            "$dir/openvr_api_dxvk.dll" to pe(0x8664, true, false)))
        assertFalse(ComponentsManager.packageArm64x(context, "mixed.wcp", "dxvk"))
        assertTrue(ComponentsManager.packageArm64x(context, "hybrid.wcp", "dxvk"))
        assertFalse(ComponentsManager.packageArm64x(context, "hybrid.wcp", "vkd3d"))
        assertFalse(ComponentsManager.packageArm64x(context, "missing.wcp", "dxvk"))
    }
    @Test fun sourceQualifiedRejectionsKeepTheVersionCutoffWhenTheBadReleaseDisappears() {
        val line = ComponentUpdates.line("dxvk", false)
        fun item(version: String) = ComponentsManager.CatalogItem("${line.prefix}$version-nightly.wcp", line.comp, line.release,
            "", 1L, "sha256:${"a".repeat(64)}", repository = ComponentsManager.catalogRepository(line.release), localFile = "store-$version.wcp")
        val old = item("2.0")
        val rejected = item("2.1")
        val newer = item("2.2")
        assertNull(ComponentUpdates.pick(listOf(old), line, setOf(rejected.file, rejected.localFile)))
        assertEquals(newer, ComponentUpdates.pick(listOf(old, newer), line, setOf(rejected.file, rejected.localFile)))
    }

    @Test fun aRejectedForkBuildOnlySetsACutoffForItsOwnSource() {
        val line = ComponentUpdates.line("dxvk", true)
        val fork = "owner/fork"
        val official = ComponentsManager.catalogRepository(line.release)
        fun build(repo: String, version: String) = ComponentsManager.CatalogItem(
            "${line.prefix}$version-nightly.wcp", line.comp, line.release, "", 1L, "sha256:${"a".repeat(64)}",
            sourceId = repo, repository = repo, localFile = "${repo.substringAfter('/')}-${version}.wcp",
        )
        val rejected = build(fork, "9999")
        val oldFork = build(fork, "9998")
        val newFork = build(fork, "10000")
        val builtin = build(official, "2.0")
        val saved = JSONObject()
        ComponentUpdater.reject(saved, rejected.localFile, rejected.file, fork)
        ComponentUpdater.reject(saved, oldFork.localFile, oldFork.file, fork)
        val rejectedThrough = saved.getJSONObject("rejectedThrough")
        val cutoffs = rejectedThrough.keys().asSequence().associateWith { rejectedThrough.getString(it) }
        val bad = saved.getJSONArray("bad").let { rows -> (0 until rows.length()).mapTo(HashSet()) { rows.getString(it) } }
        assertEquals(mapOf(fork to rejected.file), cutoffs)
        assertEquals(setOf(rejected.localFile, oldFork.localFile), bad)
        assertEquals(builtin, ComponentUpdates.pick(listOf(oldFork.copy(localFile = "old-fork-rebuild.wcp"), rejected, builtin), line, bad, cutoffs))
        assertEquals(newFork, ComponentUpdates.pick(listOf(oldFork, newFork, builtin), line, bad, cutoffs))
        assertEquals(builtin, ComponentUpdates.pick(listOf(builtin), line, bad, cutoffs))
        assertEquals(builtin, ComponentUpdates.pick(listOf(rejected, builtin), line, bad))
    }

    @Test fun relistPrefersTheSameLineAndCanRecoverALegacyFilename() {
        val line = ComponentUpdates.line("dxvk", false)
        val file = "${line.prefix}2.0-nightly.wcp"
        val item = ComponentsManager.CatalogItem(file, line.comp, line.release, "", 1L, "sha256:${"a".repeat(64)}",
            sourceId = "official", repository = ComponentsManager.sourceBuiltIns("dxvk").last(), localFile = "qualified.wcp")
        val duplicate = item.copy(release = "Dxvk-Linux", assetId = 8L)
        assertEquals(item, ComponentUpdates.relist(listOf(duplicate, item), line, item.localFile))
        assertEquals(item, ComponentUpdates.relist(listOf(item.copy(repository = "custom/source"), item), line, file))
    }

}
