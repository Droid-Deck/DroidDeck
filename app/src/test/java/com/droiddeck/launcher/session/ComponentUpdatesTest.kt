package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
        ComponentsManager.CatalogItem(file, comp, release, "https://github.com/Droid-Deck/DroidDeck-Components/releases/download/x/$file", 1, "sha256:" + "0".repeat(64))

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

    @Test fun choosingAutoAgainOffersARolledBackBuildAgainOnlyForThatComponent() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val updates = File(context.filesDir, "components/updates.json").apply { parentFile?.mkdirs() }
        val vkd3d = "DD-vkd3d-proton-arm64ec-3.1+30-nightly.wcp"
        val dxvk = "DD-dxvk-arm64ec-3.1.1+188-nightly.wcp"
        fun rolledBack(file: String) = JSONObject().put("current", "").put("previous", "").put("note", "rolled back")
            .put("bad", JSONArray().put(file)).put("booted", JSONObject().put("1", ""))
        updates.writeText(JSONObject().put("lines", JSONObject()
            .put("vkd3d-arm64ec", rolledBack(vkd3d)).put("dxvk-arm64ec", rolledBack(dxvk))).toString())
        fun line(key: String) = JSONObject(updates.readText()).getJSONObject("lines").getJSONObject(key)
        fun picked(comp: String) = line("$comp-arm64ec").optJSONArray("bad").let { bad ->
            ComponentUpdates.pick(catalog, ComponentUpdates.line(comp, true), (0 until (bad?.length() ?: 0)).map { bad!!.getString(it) }.toSet())?.file
        }
        assertNull(picked("vkd3d"))
        SessionPrefs.startAutoTakeOver(context, "vkd3d")
        ComponentUpdater.retry(context, "vkd3d")
        assertEquals(vkd3d, picked("vkd3d"))
        assertFalse(line("vkd3d-arm64ec").has("note"))
        assertTrue(line("vkd3d-arm64ec").getJSONObject("booted").has("1"))
        assertNull(picked("dxvk"))
        assertEquals("rolled back", line("dxvk-arm64ec").getString("note"))
    }

    @Test fun choosingAutoAgainForFexCoversBothItsWindowsAndLinuxBuilds() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val updates = File(context.filesDir, "components/updates.json").apply { parentFile?.mkdirs() }
        fun rolledBack(build: String) = JSONObject().put("current", "").put("note", "rolled back").put("bad", JSONArray().put(build))
        updates.writeText(JSONObject().put("fexLinux", rolledBack("2611-r3"))
            .put("lines", JSONObject().put("fex", rolledBack("DD-FEXCore-2611+3-nightly.wcp")).put("dxvk", rolledBack("DD-dxvk-3.1.1+190-nightly.wcp"))).toString())
        SessionPrefs.setFexChoice(context, FexCatalog.Choice(FexCatalog.PAIR, pair = "fex-2612-r24"))
        ComponentUpdater.retry(context, "fex")
        assertTrue(JSONObject(updates.readText()).getJSONObject("fexLinux").has("bad"))
        SessionPrefs.setFexChoice(context, FexCatalog.Choice(FexCatalog.AUTO, pair = "fex-2612-r24"))
        assertTrue(SessionPrefs.takeOverPending(context, "fex"))
        ComponentUpdater.retry(context, "fex")
        assertFalse(SessionPrefs.takeOverPending(context, "fex"))
        val state = JSONObject(updates.readText())
        assertFalse(state.getJSONObject("fexLinux").has("bad"))
        assertFalse(state.getJSONObject("lines").getJSONObject("fex").has("bad"))
        assertTrue(state.getJSONObject("lines").getJSONObject("dxvk").has("bad"))
    }

    private inner class Vkd3dProtons(vararg val dirs: String) {
        val context: Context = ApplicationProvider.getApplicationContext()
        val auto = "DD-vkd3d-proton-3.1+30-nightly.wcp"
        val older = "DD-vkd3d-proton-3.1+25-nightly.wcp"
        private val dll = "files/lib/wine/vkd3d-proton/aarch64-windows/d3d12.dll"
        private val updates = File(context.filesDir, "components/updates.json").apply { parentFile?.mkdirs() }

        init {
            for (dir in dirs) {
                fexProton(context, dir, "shipped")
                File(fexTool(context, dir), dll).apply { parentFile?.mkdirs() }.writeText("original")
            }
            store(auto)
            val flavors = JSONObject()
            for (p in ComponentsManager.protons(context)) flavors.put("${p.id}|${p.version}", JSONObject().put("vkd3d", false))
            updates.writeText(JSONObject().put("flavors", flavors).put("lines", JSONObject().put("vkd3d", JSONObject()
                .put("current", auto).put("previous", ComponentUpdates.ORIGINAL).put("owned", JSONArray().put(auto)))).toString())
            SessionPrefs.setComponentMode(context, "vkd3d", ComponentUpdates.AUTO)
            ComponentUpdater.ensure(context, false)
            for (dir in dirs) assertEquals(auto, installed(dir))
        }

        private fun store(name: String) = wcp(context, name, mapOf(
            "profile.json" to JSONObject().put("type", "VKD3D-Linux").put("versionName", name.removeSuffix(".wcp")).toString().toByteArray(),
            dll to name.toByteArray()))

        fun id(dir: String) = ComponentsManager.protons(context).first { it.dir.name == dir }.id

        fun installed(dir: String = dirs.first()): String = File(fexTool(context, dir), dll).readText()

        fun auto() {
            SessionPrefs.startAutoTakeOver(context, "vkd3d")
            ComponentUpdater.retry(context, "vkd3d")
            ComponentUpdater.ensure(context, false)
        }

        fun manual() {
            SessionPrefs.setComponentMode(context, "vkd3d", ComponentUpdates.MANUAL)
            ComponentUpdater.returnPicks(context, "vkd3d")
            ComponentUpdater.ensure(context, false)
        }

        fun pick(file: String, dir: String = dirs.first()) {
            store(file)
            ComponentsManager.chooseByHand(context, id(dir), "vkd3d") { ComponentsManager.swap(context, id(dir), file) }
        }

        fun pickOriginal(dir: String = dirs.first()) {
            val proton = ComponentsManager.protons(context).first { it.dir.name == dir }
            ComponentsManager.chooseByHand(context, proton.id, "vkd3d") { ComponentsManager.restore(context, proton.id, "vkd3d", ComponentsManager.safeName(proton.version)) }
        }
    }

    @Test fun autoUsesItsOwnBuildAndManualBringsThePickedOneBackOnEachProton() {
        val first = "DroidDeck-Proton-11-12.8"
        val second = "DroidDeck-Proton-11-12.7"
        val on = Vkd3dProtons(first, second)
        on.manual()
        on.pick(on.older)
        repeat(2) {
            on.auto()
            assertEquals(on.auto, on.installed(first))
            assertEquals(on.auto, on.installed(second))
            assertTrue(ComponentsManager.isStored(on.context, on.older))
            on.manual()
            assertEquals(on.older, on.installed(first))
            assertEquals(on.auto, on.installed(second))
        }
    }

    @Test fun theOriginalChosenInManualComesBackToo() {
        val dir = "DroidDeck-Proton-11-12.8"
        val on = Vkd3dProtons(dir)
        on.manual()
        on.pickOriginal()
        assertEquals("original", on.installed())
        on.auto()
        assertEquals(on.auto, on.installed())
        on.manual()
        assertEquals("original", on.installed())
    }

    @Test fun manualKeepsAutosBuildWhenNothingWasPickedOrThePickIsGone() {
        val on = Vkd3dProtons("DroidDeck-Proton-11-12.8")
        on.manual()
        assertEquals(on.auto, on.installed())
        on.pick(on.older)
        on.auto()
        ComponentsManager.deletePackage(on.context, on.older)
        on.manual()
        assertEquals(on.auto, on.installed())
    }

    @Test fun repeatedAndOutOfOrderSwitchesNeverLoseThePick() {
        val on = Vkd3dProtons("DroidDeck-Proton-11-12.8")
        on.manual()
        on.pick(on.older)
        ComponentUpdater.retry(on.context, "vkd3d")
        assertEquals(on.older, on.installed())
        on.auto()
        ComponentUpdater.retry(on.context, "vkd3d")
        ComponentUpdater.returnPicks(on.context, "vkd3d")
        assertEquals(on.auto, on.installed())
        on.manual()
        assertEquals(on.older, on.installed())
    }

    @Test fun switchesWhileTheProtonIsInUseEndUpOnTheLastChoice() {
        val on = Vkd3dProtons("DroidDeck-Proton-11-12.8")
        on.manual()
        on.pick(on.older)
        SessionState.savingSnapshot = true
        try {
            on.auto()
            assertEquals(on.older, on.installed())
            on.manual()
            assertTrue(ComponentsManager.queuedChoices(on.context).values.all { it.isEmpty() })
            on.auto()
        } finally {
            SessionState.savingSnapshot = false
        }
        ComponentsManager.applyQueued(on.context)
        assertEquals(on.auto, on.installed())
        SessionState.savingSnapshot = true
        try {
            on.manual()
            on.auto()
        } finally {
            SessionState.savingSnapshot = false
        }
        ComponentsManager.applyQueued(on.context)
        assertEquals(on.auto, on.installed())
        on.manual()
        assertEquals(on.older, on.installed())
    }

    @Test fun aPickFollowsTheBuildThatReplacesItsProton() {
        val old = "DroidDeck-Proton-11-12.7"
        val new = "DroidDeck-Proton-11-12.8"
        val on = Vkd3dProtons(old, new)
        on.manual()
        on.pick(on.older, old)
        on.pick(on.older, new)
        on.auto()
        val updates = File(on.context.filesDir, "components/updates.json")
        updates.writeText(JSONObject(updates.readText()).apply { getJSONObject("picks").getJSONObject("vkd3d").remove(on.id(new)) }.toString())
        ComponentUpdater.carryPicks(on.context, old, new)
        on.manual()
        assertEquals(on.older, on.installed(new))
    }

    private fun <T> whileInUse(block: () -> T): T {
        SessionState.savingSnapshot = true
        return try { block() } finally { SessionState.savingSnapshot = false }
    }

    private fun <T> whilePicksCannotBeSaved(context: Context, block: () -> T): T {
        val blocker = File(context.filesDir, "components/updates.json.new/held").apply { assertTrue(mkdirs()) }
        return try { block() } finally { assertTrue(blocker.delete() && blocker.parentFile!!.delete()) }
    }

    @Test fun aQueuedPickSurvivesWhenAutoCannotSaveIt() {
        val on = Vkd3dProtons("DroidDeck-Proton-11-12.8")
        on.manual()
        whileInUse { on.pick(on.older) }
        SessionPrefs.startAutoTakeOver(on.context, "vkd3d")
        assertFalse(whilePicksCannotBeSaved(on.context) { ComponentUpdater.retry(on.context, "vkd3d") })
        assertEquals(ComponentUpdates.MANUAL, SessionPrefs.componentMode(on.context, "vkd3d"))
        assertEquals(on.older, ComponentsManager.queuedChoices(on.context).values.single().getValue("vkd3d").file)
        whileInUse { on.auto() }
        ComponentsManager.applyQueued(on.context)
        assertEquals(on.auto, on.installed())
        on.manual()
        assertEquals(on.older, on.installed())
    }

    @Test fun aQueuedPickComesBackWhenOnlyTheLastSaveOfTheTakeOverFails() {
        val on = Vkd3dProtons("DroidDeck-Proton-11-12.8")
        on.manual()
        whileInUse { on.pick(on.older) }
        SessionPrefs.startAutoTakeOver(on.context, "vkd3d")
        val updates = File(on.context.filesDir, "components/updates.json")
        val blocker = File(on.context.filesDir, "components/updates.json.new/held")
        val failsAfterPicks = object : android.content.ContextWrapper(on.context) {
            override fun getFilesDir(): File = super.getFilesDir().also {
                if (updates.isFile && JSONObject(updates.readText()).optJSONObject("picks")?.has("vkd3d") == true) blocker.mkdirs()
            }
        }
        try {
            assertFalse(ComponentUpdater.retry(failsAfterPicks, "vkd3d"))
        } finally {
            assertTrue(blocker.delete() && blocker.parentFile!!.delete())
        }
        assertEquals(ComponentUpdates.MANUAL, SessionPrefs.componentMode(on.context, "vkd3d"))
        ComponentsManager.applyQueued(on.context)
        assertEquals(on.older, on.installed())
    }

    @Test fun choosingAutoAgainWhileItTakesOverKeepsTheHandPick() {
        val on = Vkd3dProtons("DroidDeck-Proton-11-12.8")
        on.manual()
        on.pick(on.older)
        SessionPrefs.startAutoTakeOver(on.context, "vkd3d")
        SessionPrefs.setComponentMode(on.context, "vkd3d", ComponentUpdates.AUTO)
        assertTrue(SessionPrefs.takeOverPending(on.context, "vkd3d"))
        assertTrue(ComponentUpdater.retry(on.context, "vkd3d"))
        ComponentUpdater.ensure(on.context, false)
        assertEquals(on.auto, on.installed())
        on.manual()
        assertEquals(on.older, on.installed())
        SessionPrefs.startAutoTakeOver(on.context, "vkd3d")
        SessionPrefs.setComponentMode(on.context, "vkd3d", ComponentUpdates.MANUAL)
        assertFalse(SessionPrefs.takeOverPending(on.context, "vkd3d"))
    }

    @Test fun aFinishedTakeOverLeavesANewerRequestPending() {
        val on = Vkd3dProtons("DroidDeck-Proton-11-12.8")
        on.manual()
        on.pick(on.older)
        SessionPrefs.startAutoTakeOver(on.context, "vkd3d")
        val first = SessionPrefs.takeOverRequest(on.context, "vkd3d")!!
        SessionPrefs.setComponentMode(on.context, "vkd3d", ComponentUpdates.MANUAL)
        SessionPrefs.startAutoTakeOver(on.context, "vkd3d")
        SessionPrefs.endTakeOver(on.context, "vkd3d", first)
        assertFalse(SessionPrefs.abandonTakeOver(on.context, "vkd3d", first))
        assertEquals(ComponentUpdates.AUTO, SessionPrefs.componentMode(on.context, "vkd3d"))
        assertTrue(SessionPrefs.takeOverPending(on.context, "vkd3d"))
        assertTrue(ComponentUpdater.retry(on.context, "vkd3d"))
        assertFalse(SessionPrefs.takeOverPending(on.context, "vkd3d"))
        ComponentUpdater.ensure(on.context, false)
        assertEquals(on.auto, on.installed())
    }

    @Test fun aBuildQueuedRightAfterChoosingManualWinsOverTheSavedPick() {
        val newer = "DD-vkd3d-proton-3.1+28-nightly.wcp"
        val on = Vkd3dProtons("DroidDeck-Proton-11-12.8")
        on.manual()
        on.pick(on.older)
        on.auto()
        SessionPrefs.setComponentMode(on.context, "vkd3d", ComponentUpdates.MANUAL)
        whileInUse {
            on.pick(newer)
            ComponentUpdater.returnPicks(on.context, "vkd3d")
        }
        ComponentsManager.applyQueued(on.context)
        assertEquals(newer, on.installed())
    }

    @Test fun autosBuildChosenByHandRightAfterChoosingManualIsAPickToo() {
        val on = Vkd3dProtons("DroidDeck-Proton-11-12.8")
        on.manual()
        on.pick(on.older)
        on.auto()
        SessionPrefs.setComponentMode(on.context, "vkd3d", ComponentUpdates.MANUAL)
        on.pick(on.auto)
        ComponentUpdater.returnPicks(on.context, "vkd3d")
        assertEquals(on.auto, on.installed())
        repeat(2) {
            on.auto()
            val picks = JSONObject(File(on.context.filesDir, "components/updates.json").readText()).getJSONObject("picks").getJSONObject("vkd3d")
            assertEquals(on.auto, picks.getString(on.id("DroidDeck-Proton-11-12.8")))
            on.manual()
            assertEquals(on.auto, on.installed())
        }
    }

    @Test fun aBuildPutInByAutoIsNoLongerAHandPick() {
        val on = Vkd3dProtons("DroidDeck-Proton-11-12.8")
        val id = on.id("DroidDeck-Proton-11-12.8")
        on.manual()
        on.pick(on.older)
        assertTrue(ComponentsManager.chosenByHand(on.context, id, "vkd3d"))
        ComponentsManager.swap(on.context, id, on.auto, auto = true)
        assertFalse(ComponentsManager.chosenByHand(on.context, id, "vkd3d"))
        on.pickOriginal()
        assertTrue(ComponentsManager.chosenByHand(on.context, id, "vkd3d"))
        ComponentsManager.undoAutoChoice(on.context, id, "vkd3d")
        assertTrue(ComponentsManager.chosenByHand(on.context, id, "vkd3d"))
    }

    @Test fun theOriginalStaysWhenAutoCannotRememberIt() {
        val on = Vkd3dProtons("DroidDeck-Proton-11-12.8")
        on.manual()
        on.pickOriginal()
        SessionPrefs.startAutoTakeOver(on.context, "vkd3d")
        assertFalse(whilePicksCannotBeSaved(on.context) { ComponentUpdater.retry(on.context, "vkd3d") })
        ComponentUpdater.ensure(on.context, false)
        assertEquals("original", on.installed())
    }

    @Test fun aCheckBeforeAutoTakesOverRemembersTheOriginalFirst() {
        val on = Vkd3dProtons("DroidDeck-Proton-11-12.8")
        on.manual()
        on.pickOriginal()
        SessionPrefs.startAutoTakeOver(on.context, "vkd3d")
        assertFalse(SessionPrefs.autoTakenOver(on.context, "vkd3d"))
        whilePicksCannotBeSaved(on.context) { ComponentUpdater.ensure(on.context, false) }
        assertEquals("original", on.installed())
        assertFalse(SessionPrefs.autoTakenOver(on.context, "vkd3d"))
        ComponentUpdater.ensure(on.context, false)
        assertEquals(on.auto, on.installed())
        assertTrue(SessionPrefs.autoTakenOver(on.context, "vkd3d"))
        on.manual()
        assertEquals("original", on.installed())
    }

    private fun Vkd3dProtons.failTwice(dir: String) {
        val updates = File(context.filesDir, "components/updates.json")
        updates.writeText(JSONObject(updates.readText()).apply {
            getJSONObject("lines").getJSONObject("vkd3d").put("booted", JSONObject().put("440", ComponentUpdates.ORIGINAL)).put("since", "0")
        }.toString())
        val tool = "/root/.local/share/Steam/compatibilitytools.d/$dir/proton"
        File(ComponentsManager.steamLogs(context).apply { mkdirs() }, "console_log.txt").writeText((1..2).joinToString("") { i ->
            "[2026-12-01 09:0$i:00] Game process added : AppID 440 \"$tool\"\n[2026-12-01 09:0$i:04] Game process removed: AppID 440 \"$tool\"\n"
        })
    }

    @Test fun launchesOfAPickedBuildAreNotHeldAgainstAuto() {
        val picked = "DroidDeck-Proton-11-12.8"
        val auto = "DroidDeck-Proton-11-12.7"
        val on = Vkd3dProtons(picked, auto)
        on.manual()
        on.pickOriginal(picked)
        SessionPrefs.startAutoTakeOver(on.context, "vkd3d")
        on.failTwice(picked)
        assertTrue(ComponentUpdater.retry(on.context, "vkd3d"))
        ComponentUpdater.ensure(on.context, false)
        assertEquals(on.auto, on.installed(picked))
        assertEquals(on.auto, on.installed(auto))
    }

    @Test fun noNewBuildReplacesTheOneWaitingToBeJudged() {
        val on = Vkd3dProtons("DroidDeck-Proton-11-12.8")
        val updates = File(on.context.filesDir, "components/updates.json")
        fun checked() = JSONObject(updates.readText()).has("note")
        on.manual()
        SessionPrefs.setComponentMode(on.context, "dxvk", ComponentUpdates.AUTO)
        updates.writeText(JSONObject(updates.readText()).apply { remove("note") }.toString())
        SessionPrefs.startAutoTakeOver(on.context, "vkd3d")
        whilePicksCannotBeSaved(on.context) { ComponentUpdater.ensure(on.context, true) }
        assertFalse(checked())
        assertTrue(ComponentUpdater.retry(on.context, "vkd3d"))
        ComponentUpdater.ensure(on.context, true)
        assertTrue(checked())
    }

    @Test fun launchesThatFailWhileAutoTakesOverStillRollTheBuildBack() {
        val dir = "DroidDeck-Proton-11-12.8"
        val on = Vkd3dProtons(dir)
        on.manual()
        SessionPrefs.startAutoTakeOver(on.context, "vkd3d")
        on.failTwice(dir)
        whilePicksCannotBeSaved(on.context) { ComponentUpdater.ensure(on.context, false) }
        assertEquals(on.auto, on.installed())
        ComponentUpdater.ensure(on.context, false)
        assertEquals("original", on.installed())
        assertTrue(ComponentUpdater.retry(on.context, "vkd3d"))
        ComponentUpdater.ensure(on.context, false)
        assertEquals("original", on.installed())
    }

    @Test fun aWorkingLaunchOnTheOriginalCountsWhenAutosFirstBuildFails() {
        val dir = "DroidDeck-Proton-11-12.8"
        val on = Vkd3dProtons(dir)
        val updates = File(on.context.filesDir, "components/updates.json")
        fun line(change: JSONObject.() -> Unit) = updates.writeText(JSONObject(updates.readText()).apply { getJSONObject("lines").getJSONObject("vkd3d").change() }.toString())
        val tool = "/root/.local/share/Steam/compatibilitytools.d/$dir/proton"
        val console = File(ComponentsManager.steamLogs(on.context).apply { mkdirs() }, "console_log.txt")
        fun run(from: String, to: String) =
            console.appendText("[2026-12-01 $from] Game process added : AppID 440 \"$tool\"\n[2026-12-01 $to] Game process removed: AppID 440 \"$tool\"\n")
        on.manual()
        on.pickOriginal()
        line { listOf("current", "previous", "applied", "booted", "owned").forEach(::remove) }
        run("08:00:00", "08:10:00")
        SessionPrefs.startAutoTakeOver(on.context, "vkd3d")
        ComponentUpdater.ensure(on.context, false)
        line { put("current", on.auto).put("previous", ComponentUpdates.ORIGINAL).put("since", "2026-12-01 08:10:00") }
        ComponentUpdater.ensure(on.context, false)
        assertEquals(on.auto, on.installed())
        run("09:01:00", "09:01:04")
        run("09:02:00", "09:02:04")
        ComponentUpdater.ensure(on.context, false)
        assertEquals("original", on.installed())
    }

    @Test fun theOriginalChosenRightAfterChoosingManualWinsOverTheSavedPick() {
        val on = Vkd3dProtons("DroidDeck-Proton-11-12.8")
        for (inUse in listOf(false, true)) {
            on.manual()
            on.pick(on.older)
            on.auto()
            assertEquals(on.auto, on.installed())
            SessionPrefs.setComponentMode(on.context, "vkd3d", ComponentUpdates.MANUAL)
            val choose = { on.pickOriginal(); ComponentUpdater.returnPicks(on.context, "vkd3d") }
            if (inUse) whileInUse(choose) else choose()
            ComponentsManager.applyQueued(on.context)
            assertEquals("original", on.installed())
        }
    }

    private fun carryOnto(chosen: Boolean) {
        val old = "DroidDeck-Proton-11-12.7"
        val new = "DroidDeck-Proton-11-12.8"
        val on = Vkd3dProtons(old, new)
        on.manual()
        on.pick(on.older, old)
        val target = ComponentsManager.protons(on.context).first { it.dir.name == new }
        if (chosen) on.pickOriginal(new) else {
            ComponentsManager.restore(on.context, target.id, "vkd3d", ComponentsManager.safeName(target.version))
            val updates = File(on.context.filesDir, "components/updates.json")
            updates.writeText(JSONObject(updates.readText()).apply {
                getJSONObject("lines").getJSONObject("vkd3d").getJSONObject("applied").remove(target.id)
            }.toString())
        }
        on.auto()
        assertEquals(on.auto, on.installed(new))
        on.manual()
        assertEquals("original", on.installed(new))
        on.auto()
        assertTrue(ComponentUpdater.carryPicks(on.context, old, new))
        on.manual()
        assertEquals(if (chosen) "original" else on.older, on.installed(new))
    }

    @Test fun aCarriedPickReplacesAnUntouchedOriginal() = carryOnto(chosen = false)

    @Test fun aCarriedPickLeavesAChosenOriginal() = carryOnto(chosen = true)

    @Test fun carryingAPickReportsWhenItCannotBeSaved() {
        val old = "DroidDeck-Proton-11-12.7"
        val on = Vkd3dProtons(old)
        on.manual()
        on.pick(on.older)
        on.auto()
        assertFalse(whilePicksCannotBeSaved(on.context) { ComponentUpdater.carryPicks(on.context, old, "DroidDeck-Proton-11-12.8") })
        assertTrue(ComponentUpdater.carryPicks(on.context, old, "DroidDeck-Proton-11-12.8"))
    }

    @Test fun choosingAutoAgainLeavesAnUnfinishedRollbackAlone() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val updates = File(context.filesDir, "components/updates.json").apply { parentFile?.mkdirs() }
        val bad = "DD-vkd3d-proton-arm64ec-3.1+30-nightly.wcp"
        updates.writeText(JSONObject().put("lines", JSONObject().put("vkd3d-arm64ec", JSONObject()
            .put("current", "").put("bad", JSONArray().put(bad)).put("restore", JSONObject().put("proton", bad)))).toString())
        SessionPrefs.startAutoTakeOver(context, "vkd3d")
        ComponentUpdater.retry(context, "vkd3d")
        assertTrue(bad in ComponentUpdater.placed(JSONObject(updates.readText())))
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
        val previous = JSONArray()
            .put(listed("DD-dxvk-arm64ec-3.1.1+198-nightly.wcp", ComponentsManager.DD_NIGHTLY))
            .put(listed("dxvk-3.1.1-linux.wcp", "Dxvk-Linux"))
        val into = JSONArray()
        ComponentsManager.keepSource(previous, ComponentsManager.DD_NIGHTLY, into)
        assertEquals(1, into.length())
        assertEquals("DD-dxvk-arm64ec-3.1.1+198-nightly.wcp", into.getJSONObject(0).getString("file"))
        ComponentsManager.keepSource(null, ComponentsManager.DD_NIGHTLY, into)
        assertEquals(1, into.length())
    }

    @Test fun aListingWithPackagesFromAnotherRepositoryKeepsAskingForARefresh() {
        val old = listed("dxvk-3.1.1-linux.wcp", "Dxvk-Linux", "https://github.com/The412Banner/Nightlies/releases/download/Dxvk-Linux/dxvk-3.1.1-linux.wcp")
        val current = JSONArray().put(listed("dxvk-3.2.1-linux.wcp", "Dxvk-Linux"))
        assertFalse(ComponentsManager.hasForeignItems(JSONObject().put("items", current)))
        assertTrue(ComponentsManager.hasForeignItems(JSONObject().put("items", JSONArray().put(old))))
        val into = JSONArray()
        ComponentsManager.keepSource(JSONArray().put(old).put(current.getJSONObject(0)), "Dxvk-Linux", into)
        assertTrue(ComponentsManager.hasForeignItems(JSONObject().put("items", into)))
    }

    private fun listed(file: String, release: String, url: String = "https://github.com/${ComponentsManager.DD_COMPONENTS}/releases/download/$release/$file") =
        JSONObject().put("file", file).put("release", release).put("url", url)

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

    @Test fun theX86WrapperAppliesThePublishedGraphicsRowsAndRestoresTheOriginals() {
      org.junit.Assume.assumeFalse(System.getProperty("os.name").startsWith("Windows"))
      val context = ApplicationProvider.getApplicationContext<Context>()
      val tool = fexTool(context, "Proton x86_64")
      val arm = fexTool(context, "Proton ARM")
      val steam = tool.parentFile!!.parentFile!!
      val home = steam.parentFile!!.parentFile!!.parentFile!!
      val table = File(home, ".local/share/droiddeck-components/desired.tsv")
      val graphics = mapOf("dxvk" to "dxvk/x86_64-windows/dxgi.dll", "vkd3d" to "vkd3d-proton/x86_64-windows/d3d12.dll")
      val app = "581320"
      for (dir in listOf(tool, arm)) {
        File(dir, "files/lib/wine").mkdirs()
        File(dir, "proton").writeText("")
        File(dir, "version").writeText("1 build\n")
      }
      File(tool, "files/lib/wine/x86_64-unix").mkdir()
      File(tool, "toolmanifest.vdf").writeText(""""manifest" { "commandline" "/proton %verb%" }""")
      for ((comp, relative) in graphics) {
        val dll = "files/lib/wine/$relative"
        File(tool, dll).apply { parentFile!!.mkdirs(); writeText("original $comp") }
        val profile = JSONObject().put("type", "${comp.uppercase()}-Linux")
        wcp(context, "$comp.wcp", mapOf(
          "profile.json" to profile.toString().toByteArray(),
          dll to "selected $comp".toByteArray(),
          dll.replace("x86_64", "i386") to "32-bit $comp".toByteArray(),
          dll.replace("x86_64", "aarch64") to "arm $comp".toByteArray(),
        ))
        ComponentsManager.setGameComponent(context, app, comp, "$comp.wcp") { false }
      }
      val rows = table.readLines().map { it.split('\t') }
      assertFalse(rows.any { it[1] == tool.name && "/aarch64-windows/" in it[4] })
      assertFalse(rows.any { it[1] == arm.name && "/x86_64-windows/" in it[4] })
      assertTrue(rows.any { it[1] == arm.name && it[0] == app && "/aarch64-windows/" in it[4] && it[6] != "-" })

      val generator = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, "tools/linuxfs/overlay/usr/local/bin/steam-compatibility") }.first { it.isFile }
      fun runGuest(vararg command: String, game: String = app, success: Boolean = true) {
        val log = File(home, "wrapper.log")
        val process = ProcessBuilder(*command).redirectErrorStream(true).redirectOutput(log).apply {
          environment().keys.retainAll(setOf("PATH", "LANG"))
          environment()["HOME"] = home.absolutePath
          environment()["STEAM_COMPAT_DATA_PATH"] = "/compatdata/$game"
        }.start()
        try {
          assertTrue("Wrapper timed out", process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS))
          assertEquals(log.readText(), success, process.exitValue() == 0)
        } finally {
          if (process.isAlive) process.destroyForcibly()
        }
      }
      runGuest(generator.path, steam.path)
      val wrapper = File(tool, "droiddeck-proton-wrap")
      wrapper.writeText(wrapper.readText().replace("/usr/local/bin/droiddeck-fex", "/bin/true"))
      fun launch(game: String = app, success: Boolean = true) {
        // The test host has no guest root mount.
        table.writeText(table.readText().replace("\t/root/", "\t${home.absolutePath}/"))
        runGuest("bash", wrapper.path, "waitforexitandrun", "game.exe", game = game, success = success)
      }
      launch()
      for ((comp, relative) in graphics) {
        assertEquals("selected $comp", File(tool, "files/lib/wine/$relative").readText())
        assertEquals("32-bit $comp", File(tool, "files/lib/wine/${relative.replace("x86_64", "i386")}").readText())
      }
      wcp(context, "arm-only.wcp", mapOf(
        "profile.json" to JSONObject().put("type", "DXVK-Linux").toString().toByteArray(),
        "files/lib/wine/dxvk/aarch64-windows/dxgi.dll" to "ARM".toByteArray(),
        "files/lib/wine/dxvk/i386-windows/dxgi.dll" to "shared".toByteArray(),
      ))
      val otherGame = "301"
      ComponentsManager.setGameComponent(context, otherGame, "dxvk", "arm-only.wcp") { false }
      launch(otherGame)
      assertEquals("original dxvk", File(tool, "files/lib/wine/dxvk/x86_64-windows/dxgi.dll").readText())
      assertEquals("shared", File(tool, "files/lib/wine/dxvk/i386-windows/dxgi.dll").readText())
      launch()
      for ((comp, relative) in graphics) {
        assertEquals("selected $comp", File(tool, "files/lib/wine/$relative").readText())
        ComponentsManager.setGameComponent(context, app, comp, null) { false }
      }
      launch()
      for ((comp, relative) in graphics) {
        assertEquals("original $comp", File(tool, "files/lib/wine/$relative").readText())
        assertFalse(File(tool, "files/lib/wine/${relative.replace("x86_64", "i386")}").exists())
      }
      val toolId = ComponentsManager.protons(context).single { it.dir == tool }.id
      ComponentsManager.swap(context, toolId, "dxvk.wcp")
      launch(otherGame)
      assertEquals("selected dxvk", File(tool, "files/lib/wine/dxvk/x86_64-windows/dxgi.dll").readText())
      assertEquals("shared", File(tool, "files/lib/wine/dxvk/i386-windows/dxgi.dll").readText())
      ComponentsManager.swap(context, toolId, "arm-only.wcp")
      launch()
      assertEquals("original dxvk", File(tool, "files/lib/wine/dxvk/x86_64-windows/dxgi.dll").readText())

      val extra = "files/lib/wine/dxvk/x86_64-windows/openvr_api_dxvk.dll"
      wcp(context, "with-vr.wcp", mapOf(
        "profile.json" to JSONObject().put("type", "DXVK-Linux").toString().toByteArray(),
        extra to "VR".toByteArray(),
      ))
      ComponentsManager.swap(context, toolId, "with-vr.wcp")
      val unrelated = File(tool, extra).resolveSibling("user.dll").apply { writeText("user") }
      val target = File(tool, extra)
      check(target.delete() && target.mkdir())
      launch(success = false)
      val journal = table.parentFile!!.listFiles()!!.single { it.extension == "pending" }
      assertTrue(extra in journal.readLines())
      check(target.delete())
      target.writeText("partial")
      ComponentsManager.restore(context, toolId, "dxvk", "build")
      launch()
      assertFalse(journal.exists())
      assertFalse(target.exists())
      assertEquals("user", unrelated.readText())
      assertEquals("original dxvk", File(tool, "files/lib/wine/dxvk/x86_64-windows/dxgi.dll").readText())

      val core = "files/lib/wine/dxvk/x86_64-windows/dxgi.dll"
      val overlong = core.replace("dxgi.dll", "x".repeat(256) + ".dll")
      wcp(context, "interrupted.wcp", mapOf(
        "profile.json" to JSONObject().put("type", "DXVK-Linux").toString().toByteArray(),
        core to "partial".toByteArray(), overlong to "extra".toByteArray(),
      ))
      ComponentsManager.reserveGuestTools().use { ComponentsManager.swap(context, toolId, "interrupted.wcp") }
      assertTrue(ComponentsManager.applyQueued(context) { false }.isEmpty())
      assertEquals("partial", File(tool, core).readText())
      ComponentsManager.cancelQueued(context, toolId, "dxvk")
      runGuest("bash", wrapper.path, "runinprefix", "game.exe", success = false)
      runGuest("bash", wrapper.path, "run", "game.exe", game = "0", success = false)
      assertEquals("partial", File(tool, core).readText())
      launch()
      assertEquals("original dxvk", File(tool, core).readText())
      runGuest("bash", wrapper.path, "runinprefix", "game.exe")
    }

    @Test fun aDirectGraphicsSwapDoesNotInstallOrRemoveTheOtherToolsDlls() {
      org.junit.Assume.assumeFalse(System.getProperty("os.name").startsWith("Windows"))
      val context = ApplicationProvider.getApplicationContext<Context>()
      val tool = fexTool(context, "Proton-x86_64")
      File(tool, "files/lib/wine/x86_64-unix").mkdirs()
      File(tool, "proton").writeText("")
      File(tool, "version").writeText("1 build\n")
      val graphics = "files/lib/wine/vkd3d-proton"
      val x64 = "$graphics/x86_64-windows/d3d12.dll"
      val arm = "$graphics/aarch64-windows/d3d12.dll"
      val unrelated = listOf("files/lib/wine/x86_64-windows/kernel32.dll",
        "files/lib/wine/dxvk/i386-windows/dxgi.dll", "files/bin/wine", "$graphics/x86_64-windows/row\textra.dll")
      File(tool, arm).apply { parentFile!!.mkdirs(); writeText("untouched") }
      wcp(context, "mixed.wcp", mapOf(
        "profile.json" to JSONObject().put("type", "VKD3D-Linux").toString().toByteArray(),
        x64 to "x64".toByteArray(), arm to "ARM".toByteArray(),
      ) + unrelated.associateWith { "unrelated".toByteArray() })
      ComponentsManager.setGameComponent(context, "101", "vkd3d", "mixed.wcp") { false }
      val table = File(tool.parentFile!!.parentFile!!.parentFile!!, "droiddeck-components/desired.tsv")
      val rows = table.readText()
      assertTrue(x64 in rows)
      unrelated.forEach { assertFalse(it in rows) }
      ComponentsManager.swap(context, tool.name, "mixed.wcp")
      unrelated.forEach { assertFalse(File(tool, it).exists()) }
      assertEquals("x64", File(tool, x64).readText())
      assertEquals("untouched", File(tool, arm).readText())
    }

    @Test fun queuedSwapAndRestoreStageBesideTheDllWhenItsDirectoryIsOnAnotherVolume() {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val tool = fexTool(context, "Proton-x86_64")
      val wine = File(tool, "files/lib/wine")
      File(wine, "x86_64-unix").mkdirs()
      File(tool, "proton").writeText("")
      File(tool, "version").writeText("1 build\n")
      val volume = File("/dev/shm")
      org.junit.Assume.assumeTrue(volume.isDirectory && volume.canWrite() &&
        Files.getFileStore(volume.toPath()) != Files.getFileStore(tool.toPath()))
      val card = Files.createTempDirectory(volume.toPath(), "dd-components-")
      val link = File(wine, "dxvk").toPath()
      try {
        Files.createSymbolicLink(link, card)
        val relative = "files/lib/wine/dxvk/x86_64-windows/dxgi.dll"
        val dll = File(tool, relative).apply { parentFile!!.mkdirs(); writeText("stock") }
        wcp(context, "selected.wcp", mapOf(
          "profile.json" to JSONObject().put("type", "DXVK-Linux").toString().toByteArray(),
          relative to "selected".toByteArray(),
        ))
        ComponentsManager.reserveGuestTools().use { ComponentsManager.swap(context, tool.name, "selected.wcp") }
        assertEquals(1, ComponentsManager.applyQueued(context).size)
        assertEquals("selected", dll.readText())
        ComponentsManager.restore(context, tool.name, "dxvk", "build")
        assertEquals("stock", dll.readText())
        assertEquals(listOf(dll.name), dll.parentFile!!.list()!!.toList())
      } finally {
        Files.deleteIfExists(link)
        card.toFile().deleteRecursively()
      }
    }

    @Test fun aGuestReservationDoesNotQueueAnUnusedArmTool() {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val tool = "DroidDeck-Proton-11-12.8"
      fexProton(context, tool, "original")
      fexPackage(context, "DD-FEXCore-2611+50-nightly.wcp", "selected")
      ComponentsManager.reserveGuestTools().use {
        ComponentsManager.swap(context, tool, "DD-FEXCore-2611+50-nightly.wcp")
        assertEquals("selected", File(fexTool(context, tool), fexDll).readText())
      }
    }

    @Test fun restoringAnX86DefaultKeepsThePendingTargetsCoveredOnlyForThatBuild() {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val tool = fexTool(context, "Proton-x86_64")
      val dll = "files/lib/wine/vkd3d-proton/x86_64-windows/d3d12.dll"
      val shared = dll.replace("x86_64", "i386")
      val extra = dll.replace("d3d12.dll", "vendor-addon.dll")
      for (dir in listOf(tool, fexTool(context, "Other"))) {
        File(dir, "files/lib/wine/x86_64-unix").mkdirs()
        File(dir, "proton").writeText("")
        File(dir, "version").writeText("1 build\n")
        File(dir, dll).apply { parentFile!!.mkdirs(); writeText("stock") }
      }
      wcp(context, "default.wcp", mapOf(
        "profile.json" to JSONObject().put("type", "VKD3D-Linux").toString().toByteArray(),
        dll to "selected".toByteArray(), shared to "shared".toByteArray(),
        extra to "auxiliary".toByteArray(),
      ))
      val root = com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context)
      val table = File(root, "root/.local/share/droiddeck-components/desired.tsv")
      fun rows() = table.readLines().map { it.split('\t') }
      ComponentsManager.swap(context, tool.name, "default.wcp")
      val pending = rows().map { it[4] }.toSet()
      assertTrue(pending.containsAll(listOf(dll, shared, extra)))

      ComponentsManager.restore(context, tool.name, "vkd3d", "build")
      assertNull(ComponentsManager.activeChoices(context)[tool.name]?.get("vkd3d"))
      assertEquals(pending, rows().map { it[4] }.toSet())
      assertTrue(table.delete())
      assertTrue(ComponentsManager.republish(context))
      val stock = rows()
      assertTrue(stock.all { it[0] == "*" && it[1] == tool.name && it[2] == "build" })
      assertEquals(pending, stock.map { it[4] }.toSet())
      val source = stock.single { it[4] == dll }[6]
      assertEquals("stock", File(root, source.removePrefix("/")).readText())
      assertEquals("-", stock.single { it[4] == shared }[6])
      assertEquals("-", stock.single { it[4] == extra }[6])

      File(tool, "version").writeText("1 newer\n")
      assertTrue(ComponentsManager.republish(context))
      assertTrue(rows().isEmpty())
    }

    @Test fun sameNameBuildsKeepIndependentRollbackTargetsIncludingLegacyAndStockFiles() {
      val context = ApplicationProvider.getApplicationContext<Context>()
      val first = fexTool(context, "Proton-x86_64")
      val steam = first.parentFile!!.parentFile!!
      val second = File(steam, "steamapps/common/${first.name}")
      val graphics = "files/lib/wine/dxvk/x86_64-windows"
      val stock = "$graphics/stock.dll"
      val extra = "$graphics/extra.dll"
      val legacy = "$graphics/legacy.dll"
      for ((tool, version) in listOf(first to "first", second to "second")) {
        File(tool, "files/lib/wine/x86_64-unix").mkdirs()
        File(tool, "proton").writeText("")
        File(tool, "version").writeText("1 $version\n")
        File(tool, stock).apply { parentFile!!.mkdirs(); writeText(version) }
      }
      wcp(context, "extra.wcp", mapOf(
        "profile.json" to JSONObject().put("type", "DXVK-Linux").toString().toByteArray(),
        extra to "selected".toByteArray(),
      ))
      val history = JSONObject().put(first.name, JSONObject().put("dxvk", JSONObject().put(legacy, "first")))
      File(context.filesDir, "components/state.json").writeText(JSONObject().put("x86PackageTargets", history).toString())
      ComponentsManager.setGameComponent(context, "101", "dxvk", "extra.wcp") { false }
      val table = File(steam.parentFile, "droiddeck-components/desired.tsv")
      val root = com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context)
      fun rows() = table.readLines().map { it.split('\t') }
      for (version in listOf("first", "second")) {
        val source = rows().single { it[0] == "101" && it[2] == version && it[4] == stock }[6]
        assertEquals(version, File(root, source.removePrefix("/")).readText())
      }
      ComponentsManager.setGameComponent(context, "101", "dxvk", null) { false }
      assertEquals(setOf("first", "second"), rows().filter { it[4] == extra && it[6] == "-" }.map { it[2] }.toSet())
      assertEquals("first", rows().single { it[4] == legacy && it[6] == "-" }[2])
    }

    @Test fun x86ToolWritesWaitForAllGuestsIncludingOneStillStarting() {
      org.junit.Assume.assumeFalse(System.getProperty("os.name").orEmpty().startsWith("Windows"))
      val context = ApplicationProvider.getApplicationContext<Context>()
      val tool = fexTool(context, "Proton-x86_64")
      val relative = "files/lib/wine/vkd3d-proton/x86_64-windows/d3d12.dll"
      val dll = File(tool, relative).apply { parentFile!!.mkdirs(); writeText("original") }
      File(tool, "files/lib/wine/x86_64-unix").mkdirs()
      File(tool, "proton").writeText("")
      File(tool, "version").writeText("1 build\n")
      wcp(context, "selected.wcp", mapOf(
        "profile.json" to JSONObject().put("type", "VKD3D-Linux").toString().toByteArray(),
        relative to "selected".toByteArray(),
      ))
      val first = ComponentsManager.reserveGuestTools()
      ComponentsManager.reserveGuestTools().use {
        first.close()
        ComponentsManager.swap(context, tool.name, "selected.wcp")
        assertEquals("original", dll.readText())
        assertTrue(ComponentsManager.applyQueued(context).isEmpty())
        assertEquals("original", dll.readText())
      }
      assertFalse(ComponentsManager.replaceUnlessQueued(context, tool.name) { error("discarded queued swap") })
      val archive = File(context.filesDir, "components/packages/selected.wcp")
      val saved = archive.readBytes()
      archive.writeText("incomplete")
      assertTrue(ComponentsManager.applyQueued(context).isEmpty())
      assertEquals("original", dll.readText())
      assertTrue(ComponentsManager.queuedChoices(context)[tool.name].orEmpty().containsKey("vkd3d"))
      archive.writeBytes(saved)
      val blocked = dll.resolveSibling("blocked.dll").apply { mkdir(); resolve("keep").writeText("user") }
      wcp(context, "selected.wcp", mapOf(
        "profile.json" to JSONObject().put("type", "VKD3D-Linux").toString().toByteArray(),
        relative to "selected".toByteArray(),
        relative.replace(dll.name, blocked.name) to "extra".toByteArray(),
      ))
      assertTrue(ComponentsManager.applyQueued(context).isEmpty())
      assertEquals("original", dll.readText())
      assertEquals("user", blocked.resolve("keep").readText())
      // The first rename succeeds, then the filesystem refuses an overlong final name.
      val overlong = relative.replace(dll.name, "x".repeat(256) + ".dll")
      val unrelated = File(tool, ".droiddeck-vkd3d.pending.tmp").apply { writeText("keep") }
      wcp(context, "selected.wcp", mapOf(
        "profile.json" to JSONObject().put("type", "VKD3D-Linux").toString().toByteArray(),
        relative to "partial".toByteArray(), overlong to "extra".toByteArray(),
      ))
      assertTrue(ComponentsManager.applyQueued(context).isEmpty())
      assertEquals("partial", dll.readText())
      val launch = File(tool.parentFile!!.parentFile!!.parentFile!!, "droiddeck-components")
      val rollback = File(launch, "desired.tsv").readLines().map { it.split('\t') }
      val original = rollback.single { it[0] == "*" && it[4] == relative }
      assertEquals("original", File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context), original[6].removePrefix("/")).readText())
      assertEquals("-", rollback.single { it[4] == overlong }[6])
      val marker = File(tool, ".droiddeck-vkd3d.pending")
      assertEquals("keep", unrelated.readText())
      assertEquals(setOf(relative, overlong), marker.readLines().toSet())
      archive.writeBytes(saved)
      assertEquals(1, ComponentsManager.applyQueued(context).size)
      // A narrower retry cannot confirm that an earlier auxiliary DLL was cleaned up.
      assertEquals(setOf(relative, overlong), marker.readLines().toSet())
      assertEquals("selected", dll.readText())
      assertTrue(ComponentsManager.replaceUnlessQueued(context, tool.name) { true })
      ComponentsManager.reserveGuestTools().use {
        ComponentsManager.restore(context, tool.name, "vkd3d", "build")
        assertEquals("selected", dll.readText())
        assertTrue(ComponentsManager.applyQueued(context).isEmpty())
      }
      assertFalse(ComponentsManager.replaceUnlessQueued(context, tool.name) { error("discarded queued restore") })
      val incoming = File(tool.parentFile, ".droiddeck-experimental-new/${tool.name}")
      check(incoming.mkdirs())
      ExperimentalProtons.restoreInterrupted(context, tool.parentFile!!) { error("forgot queued restore") }
      assertTrue(incoming.exists())
      assertEquals("selected", dll.readText())
      assertEquals(1, ComponentsManager.applyQueued(context).size)
      assertEquals("original", dll.readText())
      ComponentsManager.setGameComponent(context, "581320", "vkd3d", "selected.wcp") { false }
      val store = File(tool.parentFile!!.parentFile!!.parentFile!!, "droiddeck-components/store")
      val source = File(store, "selected/$relative")
      assertEquals("selected", source.readText())
      ComponentsManager.reserveGuestTools().use {
        ComponentsManager.setGameComponent(context, "581320", "vkd3d", null) { false }
        assertEquals("selected", source.readText())
      }
      ComponentsManager.cancelQueued(context, tool.name, "vkd3d")
      assertFalse(source.exists())
    }

    private fun wcp(context: Context, name: String, dlls: Map<String, ByteArray>) {
        val out = File(context.filesDir, "components/packages/$name").apply { parentFile!!.mkdirs() }
        TarArchiveOutputStream(ZstdOutputStream(out.outputStream())).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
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
}
