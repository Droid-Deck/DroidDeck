package com.droiddeck.launcher.session

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SessionSnapshotsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var base: File

    @Before fun setUp() {
        base = SessionSnapshots.hostDir(app).apply { deleteRecursively(); mkdirs() }
    }

    @After fun tearDown() {
        SessionSnapshots.clearFrames()
        SessionSnapshots.held = null
        SessionSnapshots.rename = { from, to -> from.renameTo(to) }
        SessionSnapshots.endSave(base, "fA")
        base.deleteRecursively()
    }

    private fun slot(id: String, savedAt: Long, marker: String = "old", gameId: String? = null, auto: Boolean = false) = File(base, id).apply {
        mkdirs()
        File(this, "set").writeText(marker)
        File(this, "meta.json").writeText(
            JSONObject().put("build", com.droiddeck.launcher.BuildConfig.SOURCE_COMMIT).put("savedAt", savedAt)
                .apply {
                    if (gameId != null) put("gameId", gameId)
                    if (auto) put("auto", true)
                }.toString(),
        )
    }

    private fun dumped(id: String) = File(base, "$id.new").apply { mkdirs(); File(this, "set").writeText("new") }

    @Test fun aSavedVirtualPadComesBackWithItsRing() {
        val nodes = File(app.cacheDir, "nodes").apply { deleteRecursively(); mkdirs() }
        val pad = listOf(".uinput-event16", ".uinput-event16.uevent", "event16")
        (pad + listOf("event0", "ring0", ".ddsnap.12.0")).forEach { File(nodes, it).writeText(it) }

        assertNull(SessionSnapshots.keepInput(File(slot("fA", 1L), "input"), nodes))
        nodes.listFiles()!!.forEach { it.delete() }

        assertTrue(SessionSnapshots.putBackInput(app, "fA", nodes))
        assertEquals(pad.toSet(), nodes.list()!!.toSet())
        assertEquals(".uinput-event16", File(nodes, ".uinput-event16").readText())
    }

    @Test fun aStageDeletedByANewStartFailsTheSaveAndKeepsTheSlot() {
        slot("fA", 1L)
        File(base, "vk").apply { mkdirs(); File(this, "buffer").writeText("gpu") }
        val staged = SessionSnapshots.beginSave(base, "fA")
        SessionSnapshots.rename = { _, _ -> false }
        SessionSnapshots.clearStage(app)
        dumped("fA")

        val failure = SessionSnapshots.place(base, staged, "fA", System.currentTimeMillis(), 1, "42", null, File(base, "fA.input"))

        assertNotNull(failure)
        assertFalse(failure!!.untouched)
        assertFalse(File(base, "fA.new").exists())
        assertEquals("old", File(base, "fA/set").readText())
        SessionSnapshots.endSave(base, "fA")
        assertEquals(1L, SessionSnapshots.saved(app, "fA")?.savedAt)
    }

    @Test fun aStageMovedAsideByANewStartGoesIntoTheSlot() {
        slot("fA", 1L)
        File(base, "vk").apply { mkdirs(); File(this, "buffer").writeText("gpu") }
        val staged = SessionSnapshots.beginSave(base, "fA")
        SessionSnapshots.clearStage(app)
        dumped("fA")

        assertNull(SessionSnapshots.place(base, staged, "fA", System.currentTimeMillis(), 1, "42", null, File(base, "fA.input")))
        assertEquals("new", File(base, "fA/set").readText())
        assertEquals("gpu", File(base, "fA/vk/buffer").readText())
    }

    private fun place(id: String): SessionSnapshots.Failure? {
        val staged = SessionSnapshots.beginSave(base, id)
        dumped(id)
        return SessionSnapshots.place(base, staged, id, System.currentTimeMillis(), 1, "42", null, File(base, "$id.input"))
            .also { SessionSnapshots.endSave(base, id) }
    }

    @Test fun aSaveThatCannotBePutInPlaceKeepsTheOneItWasToReplace() {
        slot("fA", 1L)
        SessionSnapshots.rename = { from, to -> from.name != "fA.new" && from.renameTo(to) }
        assertTrue(place("fA")!!.untouched)
        assertEquals("old", File(base, "fA/set").readText())
        assertEquals(1L, SessionSnapshots.saved(app, "fA")?.savedAt)
        assertEquals(listOf("fA"), base.list()!!.toList())
        SessionSnapshots.rename = { from, to -> from.name != "fA" && from.renameTo(to) }
        assertTrue(place("fA")!!.untouched)
        assertEquals("old", File(base, "fA/set").readText())
        assertEquals(listOf("fA"), base.list()!!.toList())
    }

    @Test fun aSavePutInPlaceLeavesNothingOfTheOneItReplaced() {
        slot("fA", 1L)
        assertNull(place("fA"))
        assertEquals("new", File(base, "fA/set").readText())
        assertEquals(listOf("fA"), base.list()!!.toList())
    }

    @Test fun rollingSavesKeepManualHeldAndInProgressSlots() {
        slot("manual", 1L)
        slot("older", 2L, auto = true)
        slot("held", 3L, auto = true)
        slot("writing", 4L, auto = true)
        slot("latest", 5L, auto = true)
        SessionSnapshots.held = "held"
        SessionSnapshots.beginSave(base, "writing")
        SessionSnapshots.pruneAutomatic(app, "missing")
        SessionSnapshots.pruneAutomatic(app, "manual")
        assertTrue(File(base, "older").exists())
        SessionSnapshots.pruneAutomatic(app, "latest")
        assertEquals(setOf("held", "manual", "writing", "latest"), base.list()!!.toSet())
        SessionSnapshots.endSave(base, "writing")
        SessionSnapshots.held = null
        SessionSnapshots.pruneAutomatic(app, "latest")
        assertEquals(listOf("latest", "manual"), SessionSnapshots.all(app).map { it.id })
    }

    @Test fun endingAThawedAutomaticSessionConsumesItsSlot() {
        slot("manual", 1L)
        slot("auto", 2L, auto = true)
        val thawed = SessionSnapshots.reserve(app, "auto")
        assertTrue(thawed!!.auto)
        SessionSnapshots.markUsed(app)
        SessionSnapshots.held = null
        SessionSnapshots.sessionEnded(app, thawed)
        assertEquals(listOf("manual"), base.list()!!.toList())
    }

    @Test fun anAutomaticSaveCannotOverwriteAManualSlot() {
        slot("fA", 1L)
        val failure = SessionSnapshots.save(app, "fA", 1, 1, null, null, null, auto = true)
        assertTrue(failure!!.untouched && failure.final)
        assertEquals(1L, SessionSnapshots.saved(app, "fA")?.savedAt)
    }

    @Test fun aParentExitAfterRenameLeavesTheEarlierSlotRecoverable() {
        slot("fA.old", 1L)
        File(slot("fA", 2L, "new"), "set").delete()
        SessionSnapshots.sweep(app)
        assertEquals(1L, SessionSnapshots.saved(app, "fA")?.savedAt)
        assertEquals("old", File(base, "fA/set").readText())
    }

    @Test fun aSlotSetAsideWhenTheAppWasKilledComesBackAtTheNextStart() {
        slot("fA.old", 1L)
        slot("fB", 2L)
        slot("fB.old", 1L, "older")
        assertEquals(listOf("fB"), SessionSnapshots.all(app).map { it.id })
        SessionSnapshots.sweep(app)
        assertEquals(listOf("fB", "fA"), SessionSnapshots.all(app).map { it.id })
        assertEquals("old", File(base, "fB/set").readText())
        assertFalse(File(base, "fB.old").exists())
    }

    @Test fun aSaveThatReplacedAUsedSlotIsKeptWhenTheAppWasKilledBeforeTheMarkWasGone() {
        slot("fA", 2L, "new")
        slot("fA.old", 1L)
        File(base, "fA.used").writeText("1")
        SessionSnapshots.sweep(app)
        assertEquals(2L, SessionSnapshots.saved(app, "fA")?.savedAt)
        assertEquals("new", File(base, "fA/set").readText())
        assertFalse(File(base, "fA.old").exists())
    }

    @Test fun aUsedSlotThatWasSetAsideIsNeverOfferedAgain() {
        slot("fA.old", 1L)
        File(base, "fA.used").writeText("1")
        SessionSnapshots.rename = { _, _ -> false }
        SessionSnapshots.sweep(app)
        assertEquals(listOf("fA.old", "fA.used"), base.list()!!.sorted())
        SessionSnapshots.rename = { from, to -> from.renameTo(to) }
        SessionSnapshots.sweep(app)
        assertNull(SessionSnapshots.saved(app, "fA"))
        assertEquals(emptyList<String>(), base.list()!!.toList())
    }

    @Test fun aFinishedSaveIsUsedWhenTheAppWasKilledBeforeItWasInPlace() {
        slot("fA.old", 1L)
        slot("fA.new", 2L, "new")
        File(base, "fA.used").writeText("1")
        slot("fB.old", 1L)
        dumped("fB")
        SessionSnapshots.sweep(app)
        assertEquals(listOf(2L, 1L), SessionSnapshots.all(app).map { it.savedAt })
        assertEquals("new", File(base, "fA/set").readText())
        assertEquals("old", File(base, "fB/set").readText())
        assertEquals(listOf("fA", "fA.used", "fB"), base.list()!!.sorted())
    }

    @Test fun aFinishedSaveReplacesTheUsedSlotItWasMadeFrom() {
        slot("fA", 1L)
        slot("fA.new", 2L, "new")
        File(base, "fA.used").writeText("1")
        SessionSnapshots.rename = { from, to -> from.name != "fA.new" && from.renameTo(to) }
        SessionSnapshots.sweep(app)
        assertEquals("new", File(base, "fA.new/set").readText())
        SessionSnapshots.rename = { from, to -> from.renameTo(to) }
        SessionSnapshots.sweep(app)
        assertEquals(2L, SessionSnapshots.saved(app, "fA")?.savedAt)
        assertFalse(File(base, "fA.new").exists())
    }

    @Test fun anAbortedSaveCannotBePublishedByALaterSweep() {
        File(base, "vk").apply { mkdirs(); File(this, "buffer").writeText("gpu") }
        SessionSnapshots.rename = { from, to -> from.name != "fA.new" && from.renameTo(to) }
        assertTrue(place("fA")!!.untouched)
        SessionSnapshots.rename = { from, to -> from.renameTo(to) }
        SessionSnapshots.sessionEnded(app, null)
        SessionSnapshots.sweep(app)
        assertNull(SessionSnapshots.saved(app, "fA"))
        assertFalse(File(base, "fA.new").exists())
        assertEquals("gpu", File(base, "vk/buffer").readText())
    }

    @Test fun cancellingAtCommitRollsBackTheThawedSlotAndKeepsItsGpuPath() {
        val stage = File(slot("fA", 1L), "vk").apply { mkdirs(); File(this, "buffer").writeText("gpu") }
        java.nio.file.Files.createSymbolicLink(File(base, "vk").toPath(), stage.toPath())
        SessionSnapshots.reserve(app, "fA")
        SessionSnapshots.markUsed(app)
        val staged = SessionSnapshots.beginSave(base, "fA")
        dumped("fA")
        var published = false
        val failure = SessionSnapshots.place(base, staged, "fA", System.currentTimeMillis(), 1, "42", null, File(base, "fA.input")) {
            published = File(base, "fA/set").readText() == "new" && File(base, "fA/vk/buffer").readText() == "gpu"
            false
        }
        SessionSnapshots.endSave(base, "fA")
        assertTrue(published)
        assertTrue(failure!!.untouched)
        assertEquals("gpu", File(base, "vk/buffer").readText())
        assertEquals("old", File(base, "fA/set").readText())
        assertTrue(File(base, "fA.used").exists())
        assertFalse(File(base, "fA.new").exists())
        assertFalse(File(base, "fA.old").exists())
    }

    @Test fun onlyCommittingADifferentSlotRetiresTheThawedOrigin() {
        val stage = File(slot("fA", 1L), "vk").apply { mkdirs(); File(this, "buffer").writeText("gpu") }
        File(stage, "subdirectory").mkdir()
        java.nio.file.Files.createSymbolicLink(File(base, "vk").toPath(), stage.toPath())
        val origin = SessionSnapshots.reserve(app, "fA")
        val used = File(base, "fA.used")
        for (commit in listOf(false, true)) {
            val staged = SessionSnapshots.beginSave(base, "fB")
            dumped("fB")
            val failure = SessionSnapshots.place(base, staged, "fB", System.currentTimeMillis(), 1, "42", null,
                File(base, "fB.input"), auto = true) {
                assertFalse(used.exists())
                commit
            }
            SessionSnapshots.endSave(base, "fB")
            assertEquals(commit, failure == null)
            assertEquals(commit, used.exists())
            if (!commit) {
                assertEquals(origin, SessionSnapshots.saved(app, "fA"))
                assertEquals("gpu", File(base, "vk/buffer").readText())
                assertFalse(File(base, "fB").exists())
            }
        }
        SessionSnapshots.held = null
        SessionSnapshots.sessionEnded(app, origin)
        assertFalse(File(base, "fA").exists())
        assertFalse(used.exists())
        assertEquals("gpu", File(base, "fB/vk/buffer").readText())
    }

    @Test fun aThawedSessionThatEndsWithoutASaveTakesItsSlotAndNoOther() {
        slot("fA", 1L)
        slot("fB", 2L)
        val thawed = SessionSnapshots.reserve(app, "fA")
        SessionSnapshots.sessionEnded(app, thawed)
        assertTrue(File(base, "fA/set").exists())
        SessionSnapshots.held = null
        SessionSnapshots.sessionEnded(app, thawed)
        assertFalse(File(base, "fA").exists())
        assertEquals(listOf("fB"), SessionSnapshots.all(app).map { it.id })
    }

    @Test fun aFinishedSaveDoesNotReplaceASlotThatIsStillGood() {
        slot("fA", 1L)
        slot("fA.new", 2L, "new")
        SessionSnapshots.sweep(app)
        assertEquals(1L, SessionSnapshots.saved(app, "fA")?.savedAt)
        assertFalse(File(base, "fA.new").exists())
    }

    @Test fun aFailedRenameLeavesTheLiveSymlinkAndStageIntactForARetry() {
        val stage = File(slot("fA", 1L), "vk").apply { mkdirs(); File(this, "buffer").writeText("gpu") }
        java.nio.file.Files.createSymbolicLink(File(base, "vk").toPath(), stage.toPath())
        SessionSnapshots.rename = { from, to -> from.name != "fA.new" && from.renameTo(to) }
        assertTrue(place("fA")!!.untouched)
        assertTrue(java.nio.file.Files.isSymbolicLink(File(base, "vk").toPath()))
        assertEquals("gpu", File(base, "vk/buffer").readText())
        SessionSnapshots.rename = { from, to -> from.renameTo(to) }
        assertNull(place("fA"))
        assertEquals("gpu", File(base, "fA/vk/buffer").readText())
        assertNotNull(SessionSnapshots.saved(app, "fA"))
    }

    @Test fun theAutomaticFlagAndPausedPictureSurvivePublication() {
        slot("fA", 1L)
        assertFalse(SessionSnapshots.saved(app, "fA")!!.auto)
        SessionSnapshots.lastPausedFrame = byteArrayOf(1)
        SessionSnapshots.pendingFrame = byteArrayOf(2)
        assertEquals(2, SessionSnapshots.takeFrame()!!.single().toInt())
        val staged = SessionSnapshots.beginSave(base, "fB")
        dumped("fB")
        assertNull(SessionSnapshots.place(base, staged, "fB", System.currentTimeMillis(), 1, "42", null,
            File(base, "fB.input"), frame = SessionSnapshots.takeFrame(), auto = true))
        SessionSnapshots.endSave(base, "fB")
        val saved = SessionSnapshots.saved(app, "fB")!!
        assertTrue(saved.auto)
        assertEquals(1, saved.frame!!.readBytes().single().toInt())
        SessionSnapshots.clearFrames()
        assertNull(SessionSnapshots.takeFrame())
        assertNull(place("fB"))
        assertFalse(SessionSnapshots.saved(app, "fB")!!.auto)
    }

    @Test fun theDumperGetsCommitOnlyAfterPublicationAndAbortOnFailure() {
        for (success in listOf(true, false)) {
            val process = ProcessBuilder("sh", "-c", """
                echo 'ddsnap: ready'
                dd bs=1 count=1 of=reply 2>/dev/null
                test "$(cat reply)" = K || exit 75
                test -f fA/meta.json
            """.trimIndent()).directory(base).start()
            val staged = SessionSnapshots.beginSave(base, "fA")
            val fresh = dumped("fA")
            SessionSnapshots.rename = { from, to -> success && from.renameTo(to) }
            val failure = SessionSnapshots.awaitDump(process, SessionSnapshots.SaveControl(), StringBuilder(), fresh, {}) { commit ->
                SessionSnapshots.place(base, staged, "fA", System.currentTimeMillis(), 1, "42", null, File(base, "fA.input"), commit = commit)
            }
            SessionSnapshots.endSave(base, "fA")
            assertEquals(if (success) "K" else "A", File(base, "reply").readText())
            if (success) assertNull(failure) else assertTrue(failure!!.untouched)
        }
    }

    @Test fun cancellationDuringPlacementSendsAbort() {
        val process = ProcessBuilder("sh", "-c", """
            echo 'ddsnap: ready'
            dd bs=1 count=1 of=reply 2>/dev/null
            exit 75
        """.trimIndent()).directory(base).start()
        val control = SessionSnapshots.SaveControl()
        val failure = SessionSnapshots.awaitDump(process, control, StringBuilder(), dumped("fA"), {}) { commit ->
            control.cancelActiveSave()
            assertFalse(commit())
            null
        }
        assertEquals("A", File(base, "reply").readText())
        assertEquals("save cancelled", failure?.why)
        assertTrue(failure!!.untouched)
    }

    @Test fun aBrokenAbortPipePreservesThePlacementFailure() {
        val process = ProcessBuilder("sh", "-c", "exec 0<&-; echo 'ddsnap: ready'; exit 75").start()
        val expected = SessionSnapshots.noRoomFailure(0)
        val failure = SessionSnapshots.awaitDump(process, SessionSnapshots.SaveControl(), StringBuilder(), dumped("fA"), {}) {
            expected
        }
        assertEquals(expected, failure)
    }

    @Test fun aHungDumperIsTerminatedEvenAfterCommit() {
        val committed = CountDownLatch(1)
        val process = object : Process() {
            var killed = false
            override fun getInputStream() = "ddsnap: ready\n".byteInputStream()
            override fun getErrorStream() = "".byteInputStream()
            override fun getOutputStream() = object : OutputStream() {
                override fun write(b: Int) { check(b == 'K'.code) }
            }
            override fun waitFor(): Int = error("unbounded wait")
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
                check(committed.await(5, TimeUnit.SECONDS))
                return killed
            }
            override fun exitValue(): Int = if (killed) 137 else throw IllegalThreadStateException()
            override fun destroy() { killed = true }
            override fun destroyForcibly() = apply { destroy() }
        }
        val control = SessionSnapshots.SaveControl()
        val failure = SessionSnapshots.awaitDump(process, control, StringBuilder(), dumped("fA"), {}) { commit ->
            check(commit())
            committed.countDown()
            null
        }
        assertTrue(control.committed)
        assertTrue(process.killed)
        assertFalse(failure!!.untouched)
    }

    @Test fun aSetAsideOrUnfinishedSlotCannotBeAskedForByName() {
        slot("fA.old", 1L)
        slot("fB.new", 1L)
        assertNull(SessionSnapshots.reserve(app, "fA.old"))
        assertNull(SessionSnapshots.reserve(app, "fB.new"))
    }

    @Test fun aSlotThatCannotBePutBackYetIsTriedAgain() {
        slot("fA.old", 1L)
        SessionSnapshots.rename = { _, _ -> false }
        SessionSnapshots.sweep(app)
        assertEquals("old", File(base, "fA.old/set").readText())
        SessionSnapshots.rename = { from, to -> from.renameTo(to) }
        SessionSnapshots.sweep(app)
        assertEquals(1L, SessionSnapshots.saved(app, "fA")?.savedAt)
    }

    @Test fun aGameStartedAgainTakesItsSlotThatWasSetAside() {
        slot("fA.old", 1L, gameId = "42")
        slot("fB.old", 1L, gameId = "43")
        slot("fC.new", 1L, gameId = "42")
        assertEquals(listOf("fA", "fC"), SessionSnapshots.discardForGame(app, "42").sorted())
        assertEquals(listOf("fB.old"), base.list()!!.toList())
    }

    @Test fun aRetryDoesNotSaveASessionThatStartedInBetween() {
        SessionSnapshots.beginSave(base, "fA")
        SessionSnapshots.endSave(base, "fA")
        SessionSnapshots.clearStage(app)
        val failure = SessionSnapshots.save(app, "fA", 1, 1, "42", null, null, again = true)
        assertEquals("another session has started", failure?.why)
        assertTrue(failure!!.untouched && failure.final)
    }

    @Test fun aFailedSaveTakesItsOwnStageAway() {
        File(base, "vk").apply { mkdirs(); File(this, "buffer").writeText("gpu") }
        SessionSnapshots.beginSave(base, "fA")
        SessionSnapshots.endSave(base, "fA")
        SessionSnapshots.clearFailedStage(app)
        assertFalse(File(base, "vk").exists())
    }

    @Test fun aFailedSaveOfARestoredSessionTakesTheLinkedStageAway() {
        val kept = File(base, "gA/vk").apply { mkdirs() }
        java.nio.file.Files.createSymbolicLink(File(base, "vk").toPath(), kept.toPath())
        SessionSnapshots.beginSave(base, "gA")
        File(base, "vk/buffer").writeText("gpu")
        SessionSnapshots.endSave(base, "gA")
        SessionSnapshots.clearFailedStage(app)
        assertFalse(File(base, "vk").exists())
        assertEquals(emptyList<String>(), kept.list()?.toList().orEmpty())
    }

    @Test fun aFailedSaveOfARestoredSessionKeepsWhatItsSlotAlreadyHeld() {
        val kept = File(base, "gA/vk").apply { mkdirs() }
        File(kept, "held").apply { writeText("held"); setLastModified(1_000_000L) }
        File(kept, "rewritten").apply { writeText("held"); setLastModified(1_000_000L) }
        java.nio.file.Files.createSymbolicLink(File(base, "vk").toPath(), kept.toPath())
        SessionSnapshots.beginSave(base, "gA")
        File(base, "vk/rewritten").writeText("gpu")
        File(base, "vk/buffer").writeText("gpu")
        SessionSnapshots.endSave(base, "gA")
        SessionSnapshots.clearFailedStage(app)
        assertFalse(File(base, "vk").exists())
        assertEquals(listOf("held"), kept.list()?.toList())
        assertEquals("held", File(kept, "held").readText())
    }

    @Test fun aSecondAttemptStillClearsWhatTheFirstOneLeft() {
        val kept = File(base, "gA/vk").apply { mkdirs() }
        File(kept, "held").writeText("held")
        java.nio.file.Files.createSymbolicLink(File(base, "vk").toPath(), kept.toPath())
        SessionSnapshots.beginSave(base, "gA")
        File(base, "vk/buffer").writeText("gpu")
        SessionSnapshots.endSave(base, "gA")
        SessionSnapshots.beginSave(base, "gA", again = true)
        SessionSnapshots.endSave(base, "gA")
        SessionSnapshots.clearFailedStage(app)
        assertEquals(listOf("held"), kept.list()?.toList())
    }

    @Test fun aFailedSaveLeavesTheStageOfANewerSession() {
        File(base, "vk").apply { mkdirs(); File(this, "buffer").writeText("gpu") }
        SessionSnapshots.beginSave(base, "fA")
        SessionSnapshots.clearStage(app)
        File(base, "vk").apply { mkdirs(); File(this, "buffer").writeText("newer") }
        SessionSnapshots.endSave(base, "fA")
        SessionSnapshots.clearFailedStage(app)
        assertEquals("newer", File(base, "vk/buffer").readText())
    }

    @Test fun theSlotASaveIsReplacingIsNotTheNewestToThaw() {
        slot("fA", 2L)
        slot("fB", 1L)
        assertEquals("fA", SessionSnapshots.saved(app)?.id)
        SessionSnapshots.beginSave(base, "fA")
        assertEquals("fB", SessionSnapshots.saved(app)?.id)
        assertNull(SessionSnapshots.saved(app, "fA"))
    }

    @Test fun aDumpGivenUpBeforeItTouchedTheSessionLeavesItRunning() {
        val output = "ddsnap: pid 812 thread 815 could not be stepped to a safe point\nddsnap: nothing was saved\n"
        val untouched = SessionSnapshots.dumpFailure(75, output)
        assertTrue(untouched.untouched)
        assertEquals("ddsnap: nothing was saved", untouched.why)
        assertFalse(SessionSnapshots.dumpFailure(1, output).untouched)
        assertFalse(SessionSnapshots.dumpFailure(null, "").untouched)
        assertEquals("exit timeout", SessionSnapshots.dumpFailure(null, "").why)
    }

    @Test fun aSlotAThawedGameHasRunInIsGoneAtTheNextStart() {
        slot("fA", 1L)
        slot("fB", 2L)
        SessionSnapshots.held = "fA"
        SessionSnapshots.markUsed(app)
        // while that session lives the slot is still its own
        assertEquals(setOf("fA", "fB"), SessionSnapshots.all(app).map { it.id }.toSet())

        // the app was killed: nothing holds the slot at the next start
        SessionSnapshots.held = null
        assertEquals(setOf("fB"), SessionSnapshots.all(app).map { it.id }.toSet())
        assertNull(SessionSnapshots.saved(app, "fA"))
        SessionSnapshots.sweep(app)
        assertFalse(File(base, "fA").exists())
        assertFalse(File(base, "fA.used").exists())
        assertEquals(2L, SessionSnapshots.saved(app, "fB")?.savedAt)
    }

    @Test fun freezingAThawedSessionAgainMakesItsSlotNewAndUnused() {
        slot("fA", 1L)
        SessionSnapshots.held = "fA"
        SessionSnapshots.markUsed(app)
        assertTrue(File(base, "fA.used").exists())
        val staged = SessionSnapshots.beginSave(base, "fA")
        dumped("fA")
        assertNull(SessionSnapshots.place(base, staged, "fA", System.currentTimeMillis(), 1, "42", null, File(base, "fA.input")))
        SessionSnapshots.endSave(base, "fA")
        SessionSnapshots.held = null
        assertFalse(File(base, "fA.used").exists())
        assertNotNull(SessionSnapshots.saved(app, "fA"))
    }

    @Test fun aCancelledThawIsNotConsumedByAFrameThatComesAfterIt() {
        slot("fA", 1L)
        SessionSnapshots.held = "fA"
        SessionSnapshots.markUsed(app)
        SessionSnapshots.thawCancelled(app)
        assertFalse(File(base, "fA.used").exists())
        SessionSnapshots.markUsed(app)
        assertFalse(File(base, "fA.used").exists())
        SessionSnapshots.held = null
        assertNotNull(SessionSnapshots.saved(app, "fA"))
    }

    @Test fun aMarkMadeForAnEarlierThawDoesNotMarkTheSlotThatReplacedIt() {
        slot("fA", 1L)
        SessionSnapshots.held = "fA"
        val generation = SessionSnapshots.thawGeneration()
        val staged = SessionSnapshots.beginSave(base, "fA")
        dumped("fA")
        assertNull(SessionSnapshots.place(base, staged, "fA", System.currentTimeMillis(), 1, "42", null, File(base, "fA.input")))
        SessionSnapshots.endSave(base, "fA")
        // a first frame seen before the freeze, its mark made after the new snapshot is in place
        SessionSnapshots.markUsed(app, generation)
        assertFalse(File(base, "fA.used").exists())
        SessionSnapshots.held = null
        assertNotNull(SessionSnapshots.saved(app, "fA"))
    }

    @Test fun aMarkThatCannotBeWrittenPutsTheSlotAsideAndACancelBringsItBack() {
        slot("fA", 1L)
        SessionSnapshots.createMark = { false }
        try {
            SessionSnapshots.held = "fA"
            SessionSnapshots.markUsed(app)
            assertFalse(File(base, "fA.used").exists())
            // not offered while it is put aside, as after a kill
            assertNull(SessionSnapshots.saved(app, "fA"))
            assertFalse(File(base, "fA/meta.json").exists())

            SessionSnapshots.thawCancelled(app)
            assertTrue(File(base, "fA/meta.json").exists())
            SessionSnapshots.markUsed(app)
            assertTrue(File(base, "fA/meta.json").exists())
            SessionSnapshots.held = null
            assertNotNull(SessionSnapshots.saved(app, "fA"))
        } finally {
            SessionSnapshots.createMark = { it.createNewFile() }
            SessionSnapshots.held = null
        }
    }

    @Test fun aGameStartedAgainTakesItsFrozenSessionsAndOnlyThose() {
        slot("fSonic1", 1L, gameId = "584400")
        slot("fSonic2", 2L, gameId = "584400")
        slot("fGris", 3L, gameId = "683320")
        slot("fUi", 4L)
        assertEquals(listOf("fSonic2", "fSonic1"), SessionSnapshots.discardForGame(app, "584400"))
        assertEquals(setOf("fGris", "fUi"), SessionSnapshots.all(app).map { it.id }.toSet())
        assertFalse(File(base, "fSonic1").exists())
    }

    @Test fun theSlotARunningSessionWasThawedFromSurvivesItsOwnGame() {
        slot("fSonic", 1L, gameId = "584400")
        SessionSnapshots.held = "fSonic"
        assertEquals(emptyList<String>(), SessionSnapshots.discardForGame(app, "584400"))
        assertNotNull(SessionSnapshots.saved(app, "fSonic"))
        SessionSnapshots.held = null
    }

    @Test fun aMarkReadFromAFirstFrameThatStalledPastARefreezeDoesNotMarkTheNewSnapshot() {
        slot("fA", 1L)
        SessionSnapshots.held = "fA"
        val staged = SessionSnapshots.beginSave(base, "fA")
        dumped("fA")
        assertNull(SessionSnapshots.place(base, staged, "fA", System.currentTimeMillis(), 1, "42", null, File(base, "fA.input")))
        SessionSnapshots.endSave(base, "fA")
        // the callback only now reads the generation, which the replacement advanced, while the slot is still held
        val late = SessionSnapshots.thawGeneration()
        SessionSnapshots.markUsed(app, late)
        assertFalse(File(base, "fA.used").exists())
        SessionSnapshots.held = null
        assertNotNull(SessionSnapshots.saved(app, "fA"))
    }

    @Test fun aSlotIsChosenAndHeldInOneStepSoADiscardCannotTakeItBetween() {
        slot("fA", 1L)
        val reserved = SessionSnapshots.reserve(app, "fA")
        assertEquals("fA", reserved?.id)
        assertFalse(SessionSnapshots.purge(app, "fA"))
        assertTrue(File(base, "fA").exists())
        SessionSnapshots.held = null
        assertTrue(SessionSnapshots.purge(app, "fA"))
        // a discard that came first leaves nothing to hold
        assertNull(SessionSnapshots.reserve(app, "fA"))
        assertNull(SessionSnapshots.held)
    }

    @Test fun aDeletionForASessionThatHasEndedTakesNothing() {
        slot("fSonic", 1L, gameId = "584400")
        SessionSnapshots.held = null
        val generation = SessionSnapshots.thawGeneration()
        // the session ends (held cleared again) and another begins before the deletion thread gets to run
        SessionSnapshots.held = null
        assertEquals(emptyList<String>(), SessionSnapshots.discardForGame(app, "584400", generation))
        assertNotNull(SessionSnapshots.saved(app, "fSonic"))
        assertEquals(listOf("fSonic"), SessionSnapshots.discardForGame(app, "584400"))
    }

    @Test fun aRefusalOfTheSessionIsFinalAndAGiveUpIsOnlyUntouched() {
        val gaveUp = SessionSnapshots.dumpFailure(75, "ddsnap: thread 5 took signal 11; try again\n")
        assertTrue(gaveUp.untouched)
        assertFalse(gaveUp.final)
        val refused = SessionSnapshots.dumpFailure(76, "ddsnap: process 9 (x) has /dmabuf: mapped\n")
        assertTrue(refused.untouched)
        assertTrue(refused.final)
        val crashed = SessionSnapshots.dumpFailure(1, "ddsnap: write: -28\n")
        assertFalse(crashed.untouched)
        assertFalse(crashed.final)
    }

    @Test fun anInterruptedDumpCannotPublishARetryWithTemporaryThreadState() {
        val fresh = File(base, "test.new").apply { mkdirs() }
        for (exit in listOf(null, 137)) {
            assertFalse(SessionSnapshots.dumpFailure(exit, "", fresh).final)
        }
        assertTrue(SessionSnapshots.dumpFailure(77, "", fresh).final)
        File(fresh, "objects.data").createNewFile()
        for (exit in listOf(null, 137, 77)) {
            val interrupted = SessionSnapshots.dumpFailure(exit, "", fresh)
            assertFalse(interrupted.untouched)
            assertTrue(interrupted.final)
        }
        assertFalse(SessionSnapshots.dumpFailure(75, "", fresh).final)
        assertFalse(SessionSnapshots.dumpFailure(1, "", fresh).final)
    }

    @Test fun aSaveWithTooLittleStorageIsRefusedBeforeAnythingIsStopped() {
        assertFalse(SessionSnapshots.roomToSave(2L shl 30))
        assertTrue(SessionSnapshots.roomToSave(3L shl 30))
        val failure = SessionSnapshots.noRoomFailure(30L shl 20)
        assertTrue(failure.untouched)
        assertTrue(failure.why.contains("30 MB free"))
    }

    @Test fun aRetryAfterADumpThatEndedProcessesStaysDestructive() {
        val dumpFailed = SessionSnapshots.Failure("ddsnap: dump failed", untouched = false)
        val preflight = SessionSnapshots.Failure("the native userland is not available", untouched = true)
        assertFalse(SessionSnapshots.retried(dumpFailed, preflight)!!.untouched)
        assertTrue(SessionSnapshots.retried(preflight, preflight)!!.untouched)
        val refused = SessionSnapshots.dumpFailure(76, "")
        assertTrue(SessionSnapshots.retried(dumpFailed, refused)!!.final)
        assertNull(SessionSnapshots.retried(dumpFailed, null))
    }

    @Test fun aSnapshotKeepsTheKeyboardLayoutItWasSavedWith() {
        for (layout in listOf("{\"symbols\":\"x\"}", null)) {
            val staged = SessionSnapshots.beginSave(base, "fA")
            dumped("fA")
            assertNull(SessionSnapshots.place(base, staged, "fA", System.currentTimeMillis(), 1, "42", null, File(base, "fA.input"), keyboardLayout = layout))
            SessionSnapshots.endSave(base, "fA")
            assertEquals(layout, SessionSnapshots.saved(app, "fA")?.keyboardLayout)
        }
    }
}
