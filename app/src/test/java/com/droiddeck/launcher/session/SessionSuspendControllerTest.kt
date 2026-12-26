package com.droiddeck.launcher.session

import com.droiddeck.launcher.core.SteamSleep
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionSuspendControllerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun everyWorkerThreadIsStoppedAfterTheRoot() {
        for (count in listOf(17, 68)) {
            val fixture = fixture(count)
            fixture.controller.freeze { assertTrue(it) }
            assertTrue(fixture.game.threads.all { it.state == 't' })
            assertTrue(fixture.signals.count { it.pid == GAME && it.signal == STOP } >= count)
            assertEquals(ROOT, fixture.signals.first { it.signal == STOP }.pid)
            assertTrue(fixture.now < 1000)
            assertEquals(1, fixture.audioSuspends)
        }
    }

    @Test fun pageOutRunsInPreloadedGuestsBeforeTheyStop() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        val urgent = fixture.signals.filter { it.signal == URG }
        assertEquals(listOf(GAME), urgent.map { it.pid })
        assertTrue(fixture.signals.indexOfFirst { it.signal == URG } < fixture.signals.indexOfFirst { it.signal == STOP })
        assertEquals(listOf<String?>("1"), fixture.held)
        assertEquals("2 0", fixture.control.readText())
        assertEquals(listOf(Triple(1, 1_000_000L, 3_000_000L)), fixture.pagedOut)
        assertEquals(0, fixture.unacknowledged)
        assertTrue(fixture.game.threads.all { it.state == 't' })
        assertFalse(File(fixture.control.parentFile, ".dd-zram.ack.$GAME").exists())
    }

    @Test fun unchangedSwapIsNotTakenForAFinishedPageOut() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.handlerStalls = true
        var stoppedEarly = false
        fixture.afterSleep = {
            if (fixture.now == 3000L) fixture.handlerStalls = false
            if (fixture.handlerStalls && fixture.signals.any { it.signal == STOP }) stoppedEarly = true
        }
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        assertFalse(stoppedEarly)
        assertEquals(0, fixture.unacknowledged)
    }

    @Test fun aTrimAcknowledgementIsNotTakenForAFinishedPageOut() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.handlerStalls = true
        val ack = File(fixture.control.parentFile, ".dd-zram.ack.$GAME")
        var stoppedEarly = false
        fixture.afterSleep = {
            if (fixture.now == 3000L) fixture.handlerStalls = false
            if (fixture.handlerStalls && fixture.signals.any { it.signal == URG }) ack.writeText("4096")
            if (fixture.handlerStalls && fixture.signals.any { it.signal == STOP }) stoppedEarly = true
        }
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        assertFalse(stoppedEarly)
        assertEquals(0, fixture.unacknowledged)
    }

    @Test fun replacedHandlerIsNotWaitedForPastTheStartWindow() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.handlerReplaced = true
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        assertEquals(1, fixture.unacknowledged)
        assertTrue(fixture.now in 2000L..3000L)
    }

    @Test fun cancelledFreezeRollsBackWithoutStopping() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.handlerStalls = true
        fixture.afterSleep = { if (fixture.now >= 500) fixture.controller.cancelFreeze() }
        fixture.controller.freeze(pageOut = true) { assertFalse(it) }
        assertFalse(fixture.signals.any { it.signal == STOP })
        assertTrue(fixture.game.threads.all { it.state == 'S' })
        assertEquals(1, fixture.audioResumes)
    }

    @Test fun noPageOutWithoutTheRequestOrTheControlFile() {
        val visible = fixture(17)
        visible.control.writeText("0")
        visible.controller.freeze { assertTrue(it) }
        assertFalse(visible.signals.any { it.signal == URG })
        assertEquals("0", visible.control.readText())
        val disabled = fixture(17)
        disabled.controller.freeze(pageOut = true) { assertTrue(it) }
        assertFalse(disabled.signals.any { it.signal == URG })
        assertTrue(disabled.pagedOut.isEmpty())
    }

    @Test fun resumeReadsThePagedOutMemoryBack() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        val before = fixture.signals.size
        fixture.controller.resume { assertTrue(it) }
        val resumed = fixture.signals.drop(before)
        assertEquals(listOf(GAME), resumed.filter { it.signal == URG }.map { it.pid })
        assertTrue(resumed.indexOfLast { it.signal == CONT } < resumed.indexOfFirst { it.signal == URG })
        assertEquals("2 0", fixture.control.readText())
        assertEquals(listOf(Triple(1, 0L, 3_000_000L)), fixture.pagedIn)
        assertTrue(fixture.game.threads.all { it.state == 'S' })
        val again = fixture.signals.size
        fixture.controller.freeze { assertTrue(it) }
        fixture.controller.resume { assertTrue(it) }
        assertFalse(fixture.signals.drop(again).any { it.signal == URG })
        assertEquals(1, fixture.pagedIn.size)
    }

    @Test fun headlessWakeDefersAudioAndPageInUntilThePlayerReturns() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        val before = fixture.signals.size
        fixture.controller.resume(readBack = false, resumeAudioOnWake = false) { assertTrue(it) }
        assertTrue(fixture.game.threads.all { it.state == 'S' })
        assertFalse(fixture.signals.drop(before).any { it.signal == URG })
        assertTrue(fixture.pagedIn.isEmpty())
        assertEquals(0, fixture.audioResumes)
        fixture.controller.resume { assertTrue(it) }
        assertEquals(1, fixture.audioResumes)
        assertEquals(1, fixture.pagedIn.size)
    }

    @Test fun refreezingAfterAHeadlessWakeKeepsAudioSuspended() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        fixture.controller.resume(readBack = false, resumeAudioOnWake = false) { assertTrue(it) }
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        assertTrue(fixture.game.threads.all { it.state == 't' })
        assertEquals(0, fixture.audioResumes)
        assertTrue(fixture.pagedIn.isEmpty())
        fixture.controller.resume { assertTrue(it) }
        assertEquals(1, fixture.audioResumes)
    }

    @Test fun failedHiddenRefreezeLeavesAudioAndPageInForTheNextVisibleWake() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        fixture.controller.resume(readBack = false, resumeAudioOnWake = false) { assertTrue(it) }
        fixture.neverStop = true
        fixture.controller.freeze(pageOut = true, resumeAudioOnFailure = false) { assertFalse(it) }
        assertEquals(0, fixture.audioResumes)
        assertTrue(fixture.pagedIn.isEmpty())
        fixture.controller.resume { assertTrue(it) }
        assertEquals(1, fixture.audioResumes)
        assertTrue(fixture.pagedIn.isNotEmpty())
    }

    @Test fun aLostGuestOnHeadlessWakeCannotBeClearedByRefreezing() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        fixture.readBackKills = true
        fixture.controller.resume(readBack = false, resumeAudioOnWake = false) { assertFalse(it) }
        assertTrue(fixture.controller.guestLost)
        assertEquals(0, fixture.audioResumes)
        val save = SessionService.AutomaticSave("auto")
        val failure = SessionSnapshots.Failure("the session did not wake up", untouched = true)
        assertEquals(SessionService.AutomaticSave.Outcome.WAKE_FAILED,
            save.outcome(failure, false, fixture.controller.guestLost, fixture.controller.restoreOutstanding))
    }

    @Test fun heldWebHelpersStayHeldThroughASuspend() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.addSecondSpiller()
        fixture.otherHeld = true
        fixture.other.threads.forEach { it.state = 't' }
        fixture.other.tracer = HELPER
        fixture.groups += Group(HELPER, OTHER, 0, mutableListOf(Task(HELPER, 5000, 'S')), comm = "zr-spill")
        fixture.sync()
        fun file(suffix: String) = File(fixture.control.parentFile, ".dd-zram.$suffix")
        file("asleep").writeText("$OTHER")
        file("hold.s$OTHER").writeText("4 3")
        file("ack.s$OTHER").writeText("1000")
        file("resume").writeText("3")
        SteamSleep.control = fixture.control
        try {
            fixture.controller.freeze(pageOut = true) { assertTrue(it) }
            assertEquals(listOf(GAME), fixture.signals.filter { it.signal == URG }.map { it.pid })
            assertTrue(fixture.now < 7000)
            fixture.controller.resume { assertTrue(it) }
            assertTrue(fixture.game.threads.all { it.state == 'S' })
            assertTrue(fixture.other.threads.all { it.state == 't' })
            assertTrue(file("asleep").isFile)
            assertEquals("3", file("resume").readText())
            file("restored.s$OTHER").writeText("3")
            fixture.controller.freeze(pageOut = true, spill = true) { }
            assertFalse(file("asleep").exists())
        } finally {
            SteamSleep.control = null
        }
    }

    @Test fun aSpillWritesThePreloadedGuestsToStorageBeforeTheyStop() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        assertEquals(listOf<String?>("4 0"), fixture.held)
        assertTrue(fixture.signals.indexOfFirst { it.signal == URG } < fixture.signals.indexOfFirst { it.signal == STOP })
        assertEquals(listOf(1 to 4_000_000L), fixture.spills)
        assertTrue(fixture.pagedOut.isEmpty())
        assertTrue(fixture.game.threads.all { it.state == 't' })
        assertFalse(File(fixture.control.parentFile, ".dd-zram.ack.$GAME").exists())
        assertFalse(File(fixture.control.parentFile, ".dd-zram.hold").exists())
    }

    @Test fun resumeMovesTheCounterBeforeContinuingAndWaitsForTheRestore() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        val before = fixture.signals.size
        var called = false
        fixture.controller.resume {
            // success is reported once the guest has its memory back and has left its tracing stop
            assertTrue(it)
            assertEquals(listOf(1 to 0), fixture.restores)
            assertTrue(fixture.game.threads.none { thread -> thread.state == 't' })
            called = true
        }
        assertTrue(called)
        assertEquals(listOf<String?>("1"), fixture.resumeAtContinue)
        assertFalse(fixture.signals.drop(before).any { it.signal == URG })
        assertEquals(listOf(1 to 0), fixture.restores)
        assertTrue(fixture.pagedIn.isEmpty())
        assertFalse(File(fixture.control.parentFile, ".dd-zram.restored.$GAME").exists())
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        fixture.controller.resume { assertTrue(it) }
        assertEquals(listOf<String?>("1", "2"), fixture.resumeAtContinue)
        assertEquals(2, fixture.restores.size)
    }

    @Test fun aRestoreThatOutlastsTheWaitIsWaitedForAgainByTheNextResume() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        fixture.restoreDelayMs = 60_000L
        fixture.controller.resume { assertFalse(it) }
        assertEquals(listOf(1 to 1), fixture.restores)
        assertTrue(fixture.game.threads.all { it.state == 't' })
        fixture.restoreDelayMs = 0L
        var called = false
        fixture.controller.resume {
            assertTrue(it)
            assertTrue(fixture.game.threads.none { thread -> thread.state == 't' })
            called = true
        }
        assertTrue(called)
        assertEquals(listOf(1 to 1, 1 to 0), fixture.restores)
    }

    @Test fun aResumeCountThatCannotBeWrittenFailsWhileASpillHasNotAnswered() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.spillSilent = true
        fixture.controller.freeze(pageOut = true, spill = true) { }
        File(fixture.control.parentFile, ".dd-zram.resume.new").mkdirs()
        fixture.controller.resume { assertFalse(it) }
        assertFalse(File(fixture.control.parentFile, ".dd-zram.resume").isFile)
    }

    @Test fun aSpillThatAnswersAfterTheWaitIsStillRestoredOnResume() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.spillSilent = true
        fixture.controller.freeze(pageOut = true, spill = true) { }
        fixture.spillSilent = false
        fixture.advance(1_000L)
        assertTrue(File(fixture.control.parentFile, ".dd-zram.ack.$GAME").isFile)
        fixture.controller.resume { assertTrue(it) }
        assertEquals(listOf(1 to 0), fixture.restores)
        assertTrue(fixture.pagedIn.isEmpty())
        assertTrue(fixture.game.threads.none { it.state == 't' || it.state == 'T' })
    }

    @Test fun aGuestWithoutTheSpillHandlerIsNotWaitedForOnResume() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.handlerReplaced = true
        fixture.controller.freeze(pageOut = true, spill = true) { }
        fixture.controller.resume { assertTrue(it) }
        assertTrue(fixture.restores.isEmpty())
    }

    @Test fun aSpillThatStartsAfterTheWaitFailsAResumeCountThatCannotBeWritten() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.handlerReplaced = true
        fixture.controller.freeze(pageOut = true, spill = true) { }
        File(fixture.control.parentFile, ".dd-zram.resume.new").mkdirs()
        fixture.controller.resume { assertFalse(it) }
    }

    @Test fun aSpillThatStartsAfterTheWaitIsReleasedByTheNextCount() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.handlerReplaced = true
        fixture.controller.freeze(pageOut = true, spill = true) { }
        fixture.startLateSpill()
        var called = false
        fixture.controller.resume {
            assertTrue(it)
            assertEquals(listOf(1 to 0), fixture.restores)
            assertEquals(4_000_000L, fixture.gameResident)
            assertEquals(1, fixture.readBacks)
            assertTrue(fixture.game.threads.none { thread -> thread.state == 't' || thread.state == 'T' })
            called = true
        }
        assertTrue(called)
    }

    @Test fun aLateSpillThatSeesTheNewCountIsCancelledWithoutAReadBack() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.handlerReplaced = true
        fixture.controller.freeze(pageOut = true, spill = true) { }
        fixture.lateSpillSeesTheCount = true
        fixture.startLateSpill()
        fixture.controller.resume { assertTrue(it) }
        assertEquals(listOf(1 to 0), fixture.restores)
        assertEquals(0, fixture.readBacks)
        assertEquals(4_000_000L, fixture.gameResident)
        assertTrue(fixture.pagedIn.isEmpty())
        assertFalse(File(fixture.control.parentFile, ".dd-zram.ack.$GAME").exists())
        assertTrue(fixture.game.threads.none { it.state == 't' || it.state == 'T' })
    }

    @Test fun aHelperThatReadsBackBeforeTheContinueStillResumes() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        fixture.restoreDelayMs = 0L
        fixture.controller.resume { assertTrue(it) }
        assertTrue(fixture.releasedBeforeContinue)
        assertEquals(listOf(1 to 0), fixture.restores)
        assertTrue(fixture.game.threads.none { it.state == 't' || it.state == 'T' })
    }

    @Test fun aLateSpillWithoutAnAcknowledgementFailsTheResumeUntilItsHelperLetsGo() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.handlerReplaced = true
        fixture.controller.freeze(pageOut = true, spill = true) { }
        fixture.ackFails = true
        fixture.startLateSpill()
        fixture.restoreDelayMs = 5_000L
        fixture.controller.resume { assertFalse(it) }
        assertTrue(fixture.game.threads.all { it.state == 't' })
        fixture.advance(5_000L)
        fixture.controller.resume { assertTrue(it) }
        assertEquals(1, fixture.readBacks)
        assertTrue(fixture.game.threads.none { it.state == 't' || it.state == 'T' })
    }

    @Test fun aReadBackWhoseMarkerCouldNotBeWrittenEndsWhenTheHelperLetsGo() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.game.tracer = HELPER
        fixture.sync()
        fixture.markerFails = true
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        val start = fixture.now
        fixture.controller.resume { assertTrue(it) }
        assertTrue(fixture.now - start < 5_000L)
        fixture.controller.freeze { assertTrue(it) }
        fixture.controller.resume { assertTrue(it) }
    }

    @Test fun aLateFallbackDoesNotNeedTheCountWritten() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.spillSilent = true
        fixture.controller.freeze(pageOut = true, spill = true) { }
        fixture.spillSilent = false
        fixture.spillFallsBack = true
        fixture.advance(1_000L)
        File(fixture.control.parentFile, ".dd-zram.resume.new").mkdirs()
        fixture.controller.resume { assertTrue(it) }
        assertEquals(1, fixture.pagedIn.size)
        assertTrue(fixture.game.threads.none { it.state == 't' || it.state == 'T' })
    }

    @Test fun aCancelledFreezeWhoseRestoreDoesNotFinishLeavesTheRollbackPending() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.restoreDelayMs = 60_000L
        fixture.afterSleep = { if (fixture.spills.isNotEmpty()) fixture.controller.cancelFreeze() }
        fixture.controller.freeze(pageOut = true, spill = true) { assertFalse(it) }
        assertTrue(fixture.controller.rollbackPending)
        assertEquals(listOf(1 to 1), fixture.restores)
        fixture.afterSleep = null
        fixture.restoreDelayMs = 0L
        fixture.controller.resume { assertTrue(it) }
        assertFalse(fixture.controller.rollbackPending)
    }

    @Test fun aSpilledGuestThatEndsWhileReadingBackFailsTheResume() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        fixture.restoreDelayMs = 60_000L
        fixture.afterSleep = {
            if (fixture.signals.any { it.signal == CONT } && fixture.game.threads.first().started == 2000L) {
                fixture.game.threads.first().started++
            }
        }
        fixture.controller.resume { assertFalse(it) }
        assertTrue(fixture.controller.guestLost)
    }

    @Test fun aLossWithAnotherSpillStillReadingBackKeepsBothTheRetryAndTheFailure() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.addSecondSpiller()
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        fixture.readBackKills = true
        fixture.controller.resume { assertFalse(it) }
        assertTrue(fixture.controller.guestLost)
        assertTrue(fixture.controller.restoreOutstanding)
        assertTrue(fixture.other.threads.all { it.state == 't' })
        fixture.releaseSecondSpiller()
        fixture.controller.resume { assertFalse(it) }
        assertTrue(fixture.controller.guestLost)
        assertFalse(fixture.controller.restoreOutstanding)
        fixture.controller.freeze { assertTrue(it) }
        assertFalse(fixture.controller.guestLost)
    }

    @Test fun aLossFoundOnlyByALaterAttemptStillFailsIt() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.addSecondSpiller()
        fixture.otherSilent = true
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        fixture.readBackKills = true
        // the unanswered second guest stays parked past the running check, so this attempt has no loss check
        fixture.controller.resume { assertFalse(it) }
        assertFalse(fixture.controller.guestLost)
        assertTrue(fixture.game.threads.all { it.state == 'Z' })
        fixture.releaseSecondSpiller()
        fixture.controller.resume { assertFalse(it) }
        assertTrue(fixture.controller.guestLost)
    }

    @Test fun aLateFallbackStaysSettledAcrossAttempts() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.addSecondSpiller()
        fixture.otherSilent = true
        fixture.spillSilent = true
        fixture.controller.freeze(pageOut = true, spill = true) { }
        fixture.onAudioResume = {
            File(fixture.control.parentFile, ".dd-zram.ack.$GAME").writeText("0")
            fixture.onAudioResume = null
        }
        // the second guest stays parked past the running check
        fixture.controller.resume { assertFalse(it) }
        fixture.game.threads.forEach { it.state = 'Z' }
        fixture.releaseSecondSpiller()
        fixture.controller.resume { assertTrue(it) }
        assertFalse(fixture.controller.guestLost)
    }

    @Test fun anAskedGuestWithoutAnAcknowledgementStaysWatchedUntilItHasAResult() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.handlerReplaced = true
        fixture.addSecondSpiller()
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        // the second guest's read-back outlasts the wait
        fixture.controller.resume { assertFalse(it) }
        assertFalse(fixture.controller.guestLost)
        fixture.game.threads.first().started++
        fixture.releaseSecondSpiller()
        fixture.controller.resume { assertFalse(it) }
        assertTrue(fixture.controller.guestLost)
    }

    @Test fun aMarkerFromAnEarlierSpillDoesNotCompleteTheNextOne() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        fixture.controller.resume { assertTrue(it) }
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        fixture.restoreDelayMs = 60_000L
        // the first spill's helper publishes its marker only now
        File(fixture.control.parentFile, ".dd-zram.restored.$GAME").writeText("0")
        fixture.controller.resume { assertFalse(it) }
        assertTrue(fixture.game.threads.all { it.state == 't' })
    }

    @Test fun aSpillHelperIsNeverAskedToSpill() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        val helper = Group(HELPER, GAME, 0, mutableListOf(Task(HELPER, 5000, 'S')), comm = "zr-spill")
        fixture.groups += helper
        fixture.sync()
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        assertEquals(listOf(GAME), fixture.signals.filter { it.signal == URG }.map { it.pid })
        fixture.controller.resume { assertTrue(it) }
        assertFalse(fixture.controller.guestLost)
    }

    @Test fun aGuestReleasedWithoutItsMarkerThatEndsLaterIsNotLost() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.addSecondSpiller()
        fixture.game.tracer = HELPER
        fixture.sync()
        fixture.markerFails = true
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        val start = fixture.now
        fixture.afterSleep = {
            if (fixture.now - start >= 3_000L && fixture.game.threads.first().started == 2000L) {
                fixture.game.threads.first().started++
            }
            if (fixture.now - start >= 4_000L && fixture.otherHeld) fixture.releaseSecondSpiller()
        }
        fixture.controller.resume { assertTrue(it) }
        assertFalse(fixture.controller.guestLost)
    }

    @Test fun anAskedGuestThatStartsAndEndsBeforeItIsTakenIsLost() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.handlerReplaced = true
        fixture.controller.freeze(pageOut = true, spill = true) { }
        fixture.onAudioResume = {
            File(fixture.control.parentFile, ".dd-zram.ack.$GAME").writeText("")
            fixture.game.threads.first().started++
            fixture.sync()
        }
        fixture.controller.resume { assertFalse(it) }
        assertTrue(fixture.controller.guestLost)
    }

    @Test fun aGuestLostInACancelledFreezesRollbackStaysLost() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.readBackKills = true
        fixture.afterSleep = { if (fixture.spills.isNotEmpty()) fixture.controller.cancelFreeze() }
        fixture.controller.freeze(pageOut = true, spill = true) { assertFalse(it) }
        assertTrue(fixture.controller.guestLost)
        fixture.afterSleep = null
        fixture.controller.resume { assertFalse(it) }
        assertTrue(fixture.controller.guestLost)
        assertFalse(fixture.controller.restoreOutstanding)
    }

    @Test fun aSpillThatStartsDuringTheResumeAndIsLostFailsIt() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.handlerReplaced = true
        fixture.controller.freeze(pageOut = true, spill = true) { }
        // after the resume took its snapshot, before it publishes the count
        fixture.onAudioResume = {
            fixture.startLateSpill()
            fixture.readBackKills = true
        }
        fixture.controller.resume { assertFalse(it) }
        assertTrue(fixture.controller.guestLost)
    }

    @Test fun aGuestThatFellBackLateAndEndedIsNotLost() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.spillSilent = true
        fixture.controller.freeze(pageOut = true, spill = true) { }
        fixture.onAudioResume = {
            File(fixture.control.parentFile, ".dd-zram.ack.$GAME").writeText("0")
            fixture.game.threads.forEach { it.state = 'Z' }
            fixture.sync()
        }
        fixture.controller.resume { assertTrue(it) }
        assertFalse(fixture.controller.guestLost)
    }

    @Test fun aSpilledGuestKilledByAFailedReadBackIsLostWhileStillAZombie() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.game.tracer = HELPER
        fixture.sync()
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        fixture.readBackKills = true
        fixture.controller.resume { assertFalse(it) }
        assertTrue(fixture.controller.guestLost)
        assertTrue(fixture.game.threads.all { it.state == 'Z' })
    }

    @Test fun theMarkerlessFallbackWaitsForEveryThreadToLeaveTheTrace() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.game.tracer = HELPER
        fixture.sync()
        fixture.markerFails = true
        fixture.workerStaysTraced = true
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        var called = false
        fixture.controller.resume {
            assertTrue(it)
            assertTrue(fixture.workerReleaseAt < 0)
            called = true
        }
        assertTrue(called)
    }

    @Test fun aRefreezeStopsAGuestThatOnlyItsHelperStillHolds() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        fixture.restoreDelayMs = 60_000L
        fixture.controller.resume { assertFalse(it) }
        val before = fixture.signals.size
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        assertTrue(fixture.signals.drop(before).count { it.pid == GAME && it.signal == STOP } >= 17)
        fixture.restoreDelayMs = 0L
        fixture.advance(1_000L)
        assertTrue(fixture.game.threads.all { it.state == 'T' })
        fixture.controller.resume { assertTrue(it) }
        assertTrue(fixture.game.threads.none { it.state == 't' || it.state == 'T' })
    }

    @Test fun aResumeThatCannotPublishItsCountKeepsTheFrozenTimeOwed() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.clock.writeBytes(shift(0L))
        fixture.handlerReplaced = true
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        val frozenAt = fixture.now
        val blocked = File(fixture.control.parentFile, ".dd-zram.resume.new").apply { mkdirs() }
        fixture.now += 90_000L
        fixture.controller.resume { assertFalse(it) }
        blocked.delete()
        fixture.now += 10_000L
        val resumedAt = fixture.now
        fixture.controller.resume { assertTrue(it) }
        assertEquals((resumedAt - frozenAt) * 1_000_000L, shift(fixture.clock))
    }

    @Test fun aRollbackThatCannotPublishItsCountStaysPendingUntilAResume() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        val blocked = File(fixture.control.parentFile, ".dd-zram.resume.new").apply { mkdirs() }
        fixture.afterSleep = { if (fixture.spills.isNotEmpty()) fixture.controller.cancelFreeze() }
        fixture.controller.freeze(pageOut = true, spill = true) { assertFalse(it) }
        assertTrue(fixture.controller.rollbackPending)
        assertTrue(fixture.resumeAtContinue.isEmpty())
        blocked.delete()
        fixture.afterSleep = null
        fixture.controller.resume { assertTrue(it) }
        assertFalse(fixture.controller.rollbackPending)
        assertEquals(listOf(1 to 0), fixture.restores)
    }

    @Test fun aLateFallbackToZramIsReadBack() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.spillSilent = true
        fixture.controller.freeze(pageOut = true, spill = true) { }
        fixture.spillSilent = false
        fixture.spillFallsBack = true
        fixture.advance(1_000L)
        fixture.controller.resume { assertTrue(it) }
        assertEquals(1, fixture.pagedIn.size)
    }

    @Test fun aGuestThatFellBackToZramResumesWhenTheCountCannotBeWritten() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.spillFallsBack = true
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        File(fixture.control.parentFile, ".dd-zram.resume.new").mkdirs()
        fixture.controller.resume { assertTrue(it) }
        assertTrue(fixture.game.threads.none { it.state == 't' || it.state == 'T' })
    }

    @Test fun aRestoreThatFinishedLateDoesNotHoldBackTheNextResume() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        fixture.restoreDelayMs = 60_000L
        fixture.controller.resume { assertFalse(it) }
        fixture.restoreDelayMs = 0L
        fixture.advance(1_000L)
        fixture.advance(100L)
        assertTrue(File(fixture.control.parentFile, ".dd-zram.restored.$GAME").isFile)
        fixture.spillFallsBack = true
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        fixture.controller.resume { assertTrue(it) }
    }

    @Test fun aGuestThatCouldNotSpillIsReadBackFromZram() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.spillFallsBack = true
        fixture.controller.freeze(pageOut = true, spill = true) { assertTrue(it) }
        assertEquals(listOf(0 to 0L), fixture.spills)
        val before = fixture.signals.size
        fixture.controller.resume { assertTrue(it) }
        assertEquals(listOf(GAME), fixture.signals.drop(before).filter { it.signal == URG }.map { it.pid })
        assertTrue(fixture.restores.isEmpty())
        assertEquals(1, fixture.pagedIn.size)
    }

    @Test fun aSpillCutShortByACancelledFreezeIsStillRestored() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.afterSleep = { if (fixture.spills.isNotEmpty()) fixture.controller.cancelFreeze() }
        fixture.controller.freeze(pageOut = true, spill = true) { assertFalse(it) }
        assertEquals(listOf<String?>("1"), fixture.resumeAtContinue)
        assertEquals(listOf(1 to 0), fixture.restores)
    }

    @Test fun theMonitorIsHeldOffWhilePagingOutAndReadingBack() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        val hold = File(fixture.control.parentFile, ".dd-zram.hold")
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        assertFalse(hold.exists())
        fixture.controller.resume { assertTrue(it) }
        assertFalse(hold.exists())
        assertEquals(listOf<String?>("1", "0 ${fixture.totalKb / 8}"), fixture.held)
    }

    @Test fun noReadBackAfterAFreezeWithoutPageOut() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.controller.freeze { assertTrue(it) }
        fixture.controller.resume { assertTrue(it) }
        assertFalse(fixture.signals.any { it.signal == URG })
        assertTrue(fixture.pagedIn.isEmpty())
    }

    @Test fun aTrimRequestInTheControlFileDoesNotReplaceThePageOut() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.afterSleep = { fixture.control.writeText("2 4096\n") }
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        fixture.controller.resume { assertTrue(it) }
        assertEquals(listOf<String?>("1", "0 ${fixture.totalKb / 8}"), fixture.held)
        assertEquals("2 0", fixture.control.readText())
        assertEquals(listOf(Triple(1, 1_000_000L, 3_000_000L)), fixture.pagedOut)
        assertEquals(listOf(Triple(1, 0L, 3_000_000L)), fixture.pagedIn)
    }

    @Test fun readBackIsSkippedWhenAvailableMemoryCannotTakeIt() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.availableKb = 3_500_000L
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        val before = fixture.signals.size
        fixture.controller.resume { assertTrue(it) }
        assertFalse(fixture.signals.drop(before).any { it.signal == URG })
        assertEquals(listOf<String?>("1"), fixture.held)
        assertEquals(listOf(Triple(0, 3_000_000L, 3_000_000L)), fixture.pagedIn)
    }

    @Test fun readBackTakesTheLargestProcessesThatFitTheAvailableMemory() {
        val fixture = fixture(17)
        fixture.addService(2_000_000L)
        fixture.control.writeText("0")
        fixture.availableKb = 7_000_000L
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        assertEquals(2, fixture.pagedOut.single().first)
        val before = fixture.signals.size
        fixture.controller.resume { assertTrue(it) }
        assertEquals(listOf(GAME), fixture.signals.drop(before).filter { it.signal == URG }.map { it.pid })
        assertEquals(listOf(Triple(1, 1_000_000L, 4_000_000L)), fixture.pagedIn)
        assertEquals(1_000_000L, fixture.service.swap)
    }

    @Test fun readBackAsksOnlyTheProcessesItChose() {
        val fixture = fixture(17)
        fixture.addService(2_000_000L)
        fixture.control.writeText("0")
        fixture.availableKb = 7_000_000L
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        fixture.shared.clear()
        fixture.controller.resume { assertTrue(it) }
        assertEquals(listOf<String?>("2 0"), fixture.shared)
        assertTrue(fixture.control.parentFile!!.listFiles()!!.none { it.name.startsWith(".dd-zram.hold") })
    }

    @Test fun aRequestDeliveredAfterTheReadBackAsksForNothing() {
        val fixture = fixture(17)
        fixture.addService(2_000_000L)
        fixture.control.writeText("0")
        fixture.availableKb = 7_000_000L
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        fixture.controller.resume { assertTrue(it) }
        assertEquals("2 0", fixture.requestSeenBy(SERVICE))
    }

    @Test fun aRequestDeliveredWhenNothingIsReadBackAsksForNothing() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.availableKb = 3_500_000L
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        fixture.controller.resume { assertTrue(it) }
        assertEquals("2 0", fixture.requestSeenBy(GAME))
    }

    @Test fun aControlThatCannotBeWrittenLeavesNoReadBackBehind() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        fixture.control.writeText("0")
        assertTrue(fixture.control.setReadOnly())
        assumeFalse(fixture.control.canWrite())
        fixture.controller.resume { assertTrue(it) }
        assertEquals("0", fixture.control.readText())
        assertEquals("2 0", fixture.requestSeenBy(GAME))
    }

    @Test fun aProcessTooLargeForTheBudgetDoesNotStopTheOthers() {
        val fixture = fixture(17)
        fixture.addService(2_000_000L)
        fixture.control.writeText("0")
        fixture.availableKb = 5_000_000L
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        val before = fixture.signals.size
        fixture.controller.resume { assertTrue(it) }
        assertEquals(listOf(SERVICE), fixture.signals.drop(before).filter { it.signal == URG }.map { it.pid })
        assertEquals(listOf(Triple(1, 3_000_000L, 4_000_000L)), fixture.pagedIn)
        assertEquals(0L, fixture.service.swap)
    }

    @Test fun readBackTakesEveryProcessWhenMemoryAllows() {
        val fixture = fixture(17)
        fixture.addService(2_000_000L)
        fixture.control.writeText("0")
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        val before = fixture.signals.size
        fixture.controller.resume { assertTrue(it) }
        assertEquals(setOf(GAME, SERVICE), fixture.signals.drop(before).filter { it.signal == URG }.map { it.pid }.toSet())
        assertEquals(listOf(Triple(2, 0L, 4_000_000L)), fixture.pagedIn)
    }

    @Test fun aSlowLargestProcessLeavesTimeForTheOthers() {
        val fixture = fixture(17)
        fixture.addService(2_000_000L)
        fixture.control.writeText("0")
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        fixture.readBackStepKb = 1_000L
        val before = fixture.now
        fixture.controller.resume { assertTrue(it) }
        assertTrue(fixture.gameSwapAtServiceRequest!! > 0L)
        assertTrue(fixture.serviceReadBackAt!! - before < 4_000L)
        assertEquals(0L, fixture.service.swap)
    }

    @Test fun readBackFinishesTheLargestProcessBeforeTheOthers() {
        val fixture = fixture(17)
        fixture.addService(2_000_000L)
        fixture.control.writeText("0")
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        val before = fixture.signals.size
        fixture.controller.resume { assertTrue(it) }
        assertEquals(listOf(GAME, SERVICE), fixture.signals.drop(before).filter { it.signal == URG }.map { it.pid })
        assertEquals(0L, fixture.gameSwapAtServiceRequest)
        assertEquals("0 ${fixture.totalKb / 8}", fixture.readBackRequest)
        assertEquals(listOf(Triple(2, 0L, 4_000_000L)), fixture.pagedIn)
    }

    @Test fun readBackNeedsTwiceTheSwapAvailable() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.availableKb = 5_500_000L
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        val before = fixture.signals.size
        fixture.controller.resume { assertTrue(it) }
        assertFalse(fixture.signals.drop(before).any { it.signal == URG })
        assertEquals(listOf(Triple(0, 3_000_000L, 3_000_000L)), fixture.pagedIn)
    }

    @Test fun readBackKeepsATenthOfMemTotalAvailable() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.totalKb = 40_000_000L
        fixture.availableKb = 6_500_000L
        fixture.controller.freeze(pageOut = true) { assertTrue(it) }
        val before = fixture.signals.size
        fixture.controller.resume { assertTrue(it) }
        assertFalse(fixture.signals.drop(before).any { it.signal == URG })
        assertEquals(listOf(Triple(0, 3_000_000L, 3_000_000L)), fixture.pagedIn)
    }

    @Test fun cancelledFreezeReadsBackWhatThePageOutAlreadyMoved() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.afterSleep = { if (fixture.now >= 200 && fixture.signals.none { it.signal == STOP }) fixture.controller.cancelFreeze() }
        fixture.controller.freeze(pageOut = true) { assertFalse(it) }
        assertFalse(fixture.signals.any { it.signal == STOP })
        assertEquals(2, fixture.signals.count { it.signal == URG })
        assertEquals(listOf<String?>("1", "0 ${fixture.totalKb / 8}"), fixture.held)
        assertEquals(1, fixture.pagedIn.single().first)
        assertEquals(0L, fixture.pagedIn.single().second)
        assertTrue(fixture.pagedIn.single().third > 0L)
    }

    @Test fun cancelledFreezeLeavesAPendingPageOutHandlerReadingBack() {
        val fixture = fixture(17)
        fixture.control.writeText("0")
        fixture.handlerStalls = true
        fixture.afterSleep = { if (fixture.now >= 500) fixture.controller.cancelFreeze() }
        fixture.controller.freeze(pageOut = true) { assertFalse(it) }
        assertEquals(2, fixture.signals.count { it.signal == URG })
        assertEquals(listOf<String?>("1", "0 ${fixture.totalKb / 8}"), fixture.held)
        assertEquals(Triple(1, 0L, 0L), fixture.pagedIn.single())
    }

    @Test fun cpuMustBeStableAcrossTwoCompleteSnapshots() {
        val fixture = fixture(17)
        var changes = 0
        fixture.afterSleep = {
            if (fixture.game.threads.all { it.state == 't' } && changes < 3) {
                fixture.game.threads.last().cpu++
                changes++
            }
        }
        fixture.controller.freeze { assertTrue(it) }
        assertEquals(3, changes)
        assertTrue(fixture.signals.count { it.pid == GAME && it.signal == STOP } >= 17)
    }

    @Test fun reusedTidAndNewThreadMustJoinTheStableInventory() {
        val fixture = fixture(17)
        var changed = false
        fixture.afterSleep = {
            if (!changed && fixture.game.threads.all { it.state == 't' }) {
                changed = true
                fixture.game.threads.last().apply { started++; state = 'S'; cpu = 0 }
                fixture.game.threads += Task(500, 9000, 'S')
            }
        }
        fixture.controller.freeze { assertTrue(it) }
        assertTrue(changed)
        assertTrue(fixture.game.threads.all { it.state == 't' })
        assertTrue(fixture.signals.count { it.pid == GAME && it.signal == STOP } >= 19)
    }

    @Test fun zombieLeaderDoesNotHideRunningWorkers() {
        val fixture = fixture(17)
        fixture.game.threads.first().state = 'Z'
        fixture.sync()
        fixture.controller.freeze { assertTrue(it) }
        assertEquals('Z', fixture.game.threads.first().state)
        assertTrue(fixture.game.threads.drop(1).all { it.state == 't' })
        assertTrue(fixture.signals.count { it.pid == GAME && it.signal == STOP } >= 16)
    }

    @Test fun lateReparentedTraceeIsDiscoveredAndResumed() {
        val fixture = fixture(17)
        val late = Group(600, 1, ROOT, mutableListOf(Task(600, 6000, 'S')))
        fixture.afterSleep = {
            if (fixture.root.threads.first().state == 'T' && late !in fixture.groups) fixture.groups += late
        }
        fixture.controller.freeze { assertTrue(it) }
        assertEquals('t', late.threads.first().state)
        fixture.controller.resume { assertTrue(it) }
        assertEquals('S', late.threads.first().state)
    }

    @Test fun descendantHelperKeepsRootStopAndResumeOrdering() {
        val fixture = fixture(17)
        val helper = Group(700, ROOT, 0, mutableListOf(Task(700, 7000, 'S')))
        fixture.groups += helper
        fixture.helpers += helper.pid
        fixture.sync()
        fixture.controller.freeze { assertTrue(it) }
        val stops = fixture.signals.filter { it.signal == STOP }
        assertTrue(stops.indexOfFirst { it.pid == ROOT } < stops.indexOfFirst { it.pid == helper.pid })
        val before = fixture.signals.size
        fixture.controller.resume { assertTrue(it) }
        assertEquals(listOf(ROOT, helper.pid, GAME), fixture.signals.drop(before).take(3).map { it.pid })
    }

    @Test fun retainedHelperDoesNotAdoptAReusedPidOnRefreeze() {
        val fixture = fixture(17)
        val helper = Group(700, 9000, 0, mutableListOf(Task(700, 7000, 'S')))
        fixture.groups += helper
        fixture.helpers += helper.pid
        fixture.sync()
        fixture.controller.freeze { assertTrue(it) }
        fixture.blockGameContinue = true
        fixture.controller.resume { assertFalse(it) }
        helper.threads.first().apply { started++; state = 'S' }
        fixture.sync()
        val before = fixture.signals.size
        fixture.controller.freeze { assertTrue(it) }
        assertFalse(fixture.signals.drop(before).any { it.pid == helper.pid })
    }

    @Test fun frozenTimeIsAddedToTheGuestClockBeforeItContinues() {
        val fixture = fixture(17)
        fixture.clock.writeBytes(shift(5_000_000L))
        fixture.controller.freeze { assertTrue(it) }
        fixture.clock.delete()
        fixture.clock.writeBytes(shift(5_000_000L))
        fixture.now += 90_000L
        fixture.controller.resume { assertTrue(it) }
        val expected = 5_000_000L + 90_000L * 1_000_000L
        assertEquals(5_000_000L, fixture.clockAtMapping)
        assertEquals(expected, fixture.clockAtContinue)
        assertEquals(expected, shift(fixture.clock))
        fixture.controller.resume { assertTrue(it) }
        assertEquals(expected, shift(fixture.clock))
        fixture.controller.freeze { assertTrue(it) }
        fixture.now += 1_000L
        fixture.controller.closeAndResume {}
        assertEquals(expected + 1_000L * 1_000_000L, shift(fixture.clock))
    }

    @Test fun rolledBackFreezeLeavesTheGuestClockAlone() {
        val fixture = fixture(17)
        fixture.clock.writeBytes(shift(0L))
        fixture.neverStop = true
        fixture.controller.freeze { assertFalse(it) }
        fixture.controller.resume { }
        assertEquals(0L, shift(fixture.clock))
    }

    @Test fun missingClockFileIsNotCreated() {
        val fixture = fixture(17)
        fixture.controller.freeze { assertTrue(it) }
        fixture.now += 5_000L
        fixture.controller.resume { assertTrue(it) }
        assertFalse(fixture.clock.exists())
    }

    @Test fun timeoutRollsBackAllKnownProcessesAndAudio() {
        val fixture = fixture(17)
        fixture.neverStop = true
        fixture.controller.freeze { assertFalse(it) }
        assertTrue(fixture.now <= 8100)
        assertEquals(ROOT, fixture.signals.first { it.signal == CONT }.pid)
        assertTrue(fixture.game.threads.all { it.state == 'S' })
        assertEquals(1, fixture.audioResumes)
    }

    @Test fun missingKnownStatCannotBeMistakenForAnExitedProcess() {
        val fixture = fixture(17)
        fixture.afterSleep = {
            if (fixture.root.threads.first().state == 'T') fixture.missingGameStat = true
        }
        fixture.controller.freeze { assertFalse(it) }
        assertEquals(1, fixture.audioResumes)
        fixture.missingGameStat = false
        fixture.sync()
        fixture.controller.resume { assertTrue(it) }
        assertTrue(fixture.game.threads.all { it.state == 'S' })
    }

    @Test fun unavailableOrEmptyThreadInventoryCannotReportSuccess() {
        for (empty in listOf(false, true)) {
            val fixture = fixture(17)
            fixture.emptyGameTasks = empty
            fixture.missingGameTasks = !empty
            fixture.sync()
            fixture.controller.freeze { assertFalse(it) }
            assertEquals(1, fixture.audioResumes)
            assertTrue(fixture.game.threads.all { it.state == 'S' })
        }
    }

    @Test fun disappearingRootFailsAndStillResumesKnownChildren() {
        val fixture = fixture(17)
        fixture.afterSleep = {
            if (fixture.root.threads.first().state == 'T') fixture.rootGone = true
        }
        fixture.controller.freeze { assertFalse(it) }
        assertTrue(fixture.game.threads.all { it.state == 'S' })
        assertEquals(1, fixture.audioResumes)
    }

    @Test fun replacementRootIsNeverStoppedOrContinued() {
        val fixture = fixture(17)
        var atReplacement = -1
        fixture.afterSleep = {
            if (atReplacement < 0 && fixture.root.threads.first().state == 'T') {
                atReplacement = fixture.signals.size
                fixture.root.threads.first().apply { started++; state = 'S' }
            }
        }
        fixture.controller.freeze { assertFalse(it) }
        assertTrue(atReplacement > 0)
        assertFalse(fixture.signals.drop(atReplacement).any { it.pid == ROOT })
        assertTrue(fixture.game.threads.all { it.state == 'S' })
    }

    @Test fun reusedChildPidIsNotContinuedDuringResume() {
        val fixture = fixture(17)
        fixture.controller.freeze { assertTrue(it) }
        fixture.game.threads.first().apply { started++; state = 'S' }
        fixture.game.parent = 1
        fixture.game.tracer = 0
        fixture.sync()
        val before = fixture.signals.size
        fixture.controller.resume { assertTrue(it) }
        assertFalse(fixture.signals.drop(before).any { it.pid == GAME })
    }

    @Test fun closeCancelsFreezeAndRestoresSavedRootAfterServiceClearsIt() {
        val executor = QueueExecutor()
        val fixture = fixture(68, executor)
        var closed = false
        var requested = false
        fixture.afterSleep = {
            if (!requested && fixture.root.threads.first().state == 'T') {
                requested = true
                fixture.rootPid = -1
                fixture.controller.closeAndResume { closed = true }
            }
        }
        fixture.controller.freeze { assertFalse(it) }
        executor.drain()
        assertTrue(closed)
        assertTrue(executor.isShutdown)
        assertTrue(fixture.game.threads.all { it.state == 'S' })
        assertEquals(1, fixture.audioResumes)
    }

    @Test fun successfulFreezeIsRecheckedAndAudioIsReassertedAfterFailedResume() {
        val fixture = fixture(17)
        fixture.controller.freeze { assertTrue(it) }
        fixture.blockGameContinue = true
        fixture.controller.resume { assertFalse(it) }
        assertEquals(1, fixture.audioResumes)
        fixture.blockGameContinue = false
        fixture.game.threads.last().state = 'S'
        fixture.sync()
        fixture.controller.freeze { assertTrue(it) }
        assertTrue(fixture.game.threads.all { it.state == 't' })
        assertEquals(2, fixture.audioSuspends)
    }

    @Test fun failedRollbackCanBeRefrozenAndAudioIsSuspendedAgain() {
        val fixture = fixture(17)
        fixture.neverStop = true
        fixture.blockGameContinue = true
        fixture.controller.freeze { assertFalse(it) }
        fixture.neverStop = false
        fixture.blockGameContinue = false
        fixture.controller.freeze { assertTrue(it) }
        assertTrue(fixture.game.threads.all { it.state == 't' })
        assertEquals(2, fixture.audioSuspends)
        assertEquals(1, fixture.audioResumes)
    }

    @Test fun repeatedFreezeResumeKeepsOriginalRootFirstOrdering() {
        val fixture = fixture(17)
        repeat(2) {
            fixture.controller.freeze { assertTrue(it) }
            val before = fixture.signals.size
            fixture.controller.resume { assertTrue(it) }
            assertEquals(ROOT, fixture.signals.drop(before).first().pid)
            assertTrue(fixture.game.threads.all { it.state == 'S' })
        }
        fixture.controller.freeze { assertTrue(it) }
        fixture.rootPid = -1
        var closed = false
        fixture.controller.closeAndResume { closed = true }
        assertTrue(closed)
        assertTrue(fixture.game.threads.all { it.state == 'S' })
    }

    @Test fun rejectedExecutorDoesNotFreezeOnTheCallingThread() {
        val executor = QueueExecutor().apply { shutdown() }
        val fixture = fixture(17, executor)
        fixture.controller.freeze { assertFalse(it) }
        assertTrue(fixture.signals.isEmpty())
        assertEquals(0, fixture.audioSuspends)
    }

    private fun shift(value: Long) = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()

    private fun shift(file: File) = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).long

    private fun fixture(count: Int, executor: QueueExecutor = InlineExecutor()) =
        Fixture(temporary.newFolder(), temporary.newFolder(), count, executor)

    private data class Task(val tid: Int, var started: Long, var state: Char, var cpu: Long = 0, var tracer: Int? = null)
    private data class Group(
        val pid: Int, var parent: Int, var tracer: Int, val threads: MutableList<Task>, val comm: String? = null,
    )
    private data class SentSignal(val pid: Int, val signal: Int)

    private class Paging(var resident: Long = 0L, var swap: Long = 0L, var out: Boolean = false, var into: Boolean = false)

    private class Fixture(val proc: File, tmp: File, count: Int, executor: QueueExecutor) {
        val root = Group(ROOT, 9000, 0, mutableListOf(Task(ROOT, 1000, 'S')))
        val game = Group(GAME, ROOT, ROOT, MutableList(count) { Task(GAME + it, 2000L + it, 'S') })
        val groups = mutableListOf(root, game)
        val other = Group(OTHER, ROOT, ROOT, mutableListOf(Task(OTHER, 4000, 'S')))
        var otherHeld = false
        var otherSilent = false

        val service = Paging()

        fun requestSeenBy(pid: Int): String? =
            listOf(".hold.$pid", ".hold", "").map { File(control.parentFile, "${control.name}$it") }.firstOrNull { it.isFile }?.readText()

        fun addService(residentKb: Long) {
            groups += Group(SERVICE, ROOT, 0, mutableListOf(Task(SERVICE, 3000, 'S')))
            service.resident = residentKb
            sync()
        }

        fun addSecondSpiller() {
            groups += other
            sync()
        }

        fun releaseSecondSpiller() {
            otherHeld = false
            other.threads.forEach { it.state = 'S' }
            File(control.parentFile, "${control.name}.restored.$OTHER").writeText(spilledBase ?: "0")
            sync()
        }
        val helpers = mutableListOf<Int>()
        val signals = mutableListOf<SentSignal>()
        val held = mutableListOf<String?>()
        val shared = mutableListOf<String?>()
        var rootPid = ROOT
        var now = 0L
        var audioSuspends = 0
        var audioResumes = 0
        var neverStop = false
        var blockGameContinue = false
        var missingGameStat = false
        var missingGameTasks = false
        var emptyGameTasks = false
        var rootGone = false
        var afterSleep: (() -> Unit)? = null
        var onAudioResume: (() -> Unit)? = null
        val control = File(tmp, ".dd-zram")
        val clock = File(tmp, ".dd-clock")
        var clockAtContinue: Long? = null
        var clockAtMapping: Long? = null
        val pagedOut = mutableListOf<Triple<Int, Long, Long>>()
        val pagedIn = mutableListOf<Triple<Int, Long, Long>>()
        var availableKb = 8_000_000L
        var readBackRequest: String? = null
        var readBackStepKb = 1_000_000L
        var gameSwapAtServiceRequest: Long? = null
        var serviceReadBackAt: Long? = null
        var totalKb = 16_000_000L
        private var gameResidentKb = 4_000_000L
        private var gameSwapKb = 0L
        private var pagingOut = false
        private var pagingIn = false
        var unacknowledged = -1
        var handlerStalls = false
        var handlerReplaced = false
        var spillFallsBack = false
        var spillSilent = false
        var restoreDelayMs = RESTORE_DELAY_MS
        val spills = mutableListOf<Pair<Int, Long>>()
        val restores = mutableListOf<Pair<Int, Int>>()
        val resumeAtContinue = mutableListOf<String?>()
        var lateSpillSeesTheCount = false
        var markerFails = false
        var workerStaysTraced = false
        var workerReleaseAt = -1L
        var readBackKills = false
        var readBacks = 0
        val gameResident get() = gameResidentKb
        private var spilling = false
        private var spilledBase: String? = null
        private var restoring = false
        private var restoredPending = false
        private var gameStopPending = false
        private var countSeenAt = -1L
        private var gameContinued = false
        var releasedBeforeContinue = false
        var ackFails = false
        private val resume = File(tmp, ".dd-zram.resume")
        private var continuing = false
        val controller = SessionSuspendController(
            { rootPid }, { helpers }, { audioSuspends++ }, { audioResumes++; onAudioResume?.invoke() },
            proc, ::signal, ::threadSignal, ::sleep, { now }, executor,
            zramControl = control,
            clockControl = clock,
            mapClockControl = { clockAtMapping = ByteBuffer.wrap(it.readBytes()).order(ByteOrder.LITTLE_ENDIAN).long },
            nowNanos = { now * 1_000_000L },
            pagedOut = { processes, unacknowledged, resident, swap, _, _ ->
                pagedOut += Triple(processes, resident, swap)
                this.unacknowledged = unacknowledged
            },
            pagedIn = { processes, swap, swapBefore, _, _ -> pagedIn += Triple(processes, swap, swapBefore) },
            spilled = { processes, spilledKb, _, _ -> spills += processes to spilledKb },
            restored = { processes, unacknowledged, _, _ -> restores += processes to unacknowledged },
        )

        init { sync() }

        private fun signal(pid: Int, signal: Int) {
            signals += SentSignal(pid, signal)
            helperStep()
            val sharedRequest = File(control.parentFile, "${control.name}.hold").takeIf { it.isFile }?.readText()
            val request = if (signal == URG) requestSeenBy(pid) else null
            if (signal == URG) shared += sharedRequest
            if (signal == URG) held += request
            val group = groups.first { it.pid == pid }
            if (signal == STOP) {
                continuing = false
                if (pid == ROOT) group.threads.forEach { it.state = 'T' }
                else group.threads.firstOrNull {
                    it.state !in listOf('T', 't', 'Z', 'X') && !(neverStop && it == game.threads.last())
                }?.state = 't'
            } else if (signal == URG && pid == OTHER) {
                // a second guest that spills at once and whose helper reads back only when the test lets it
                if (request?.startsWith("4") == true) {
                    if (!otherSilent) File(control.parentFile, "${control.name}.ack.$OTHER").writeText("1000")
                    otherHeld = true
                    other.threads.forEach { it.state = 't' }
                }
            } else if (signal == URG && pid == SERVICE) {
                if (request == "1") service.out = true
                if (request?.substringBefore(' ') == "0") {
                    service.into = true
                    gameSwapAtServiceRequest = gameSwapKb
                }
            } else if (signal == URG) {
                if (request?.startsWith("4") == true) {
                    if (!handlerReplaced) {
                        spilling = true
                        File(control.parentFile, "${control.name}.ack.$GAME").writeText("")
                    }
                    spilledBase = request.substringAfter(' ', "0").trim()
                }
                else if (request?.substringBefore(' ') == "0") { readBackRequest = request; pagingOut = false; pagingIn = true } else pagingOut = true
            } else if (signal == CONT) {
                if (pid == GAME) resumeAtContinue += resume.takeIf { it.isFile }?.readText()
                if (clockAtContinue == null && clock.isFile) {
                    clockAtContinue = ByteBuffer.wrap(clock.readBytes()).order(ByteOrder.LITTLE_ENDIAN).long
                }
                continuing = true
                if (pid == GAME) gameStopPending = false
                if (pid == GAME) gameContinued = true
                // a spilled guest stays in its tracing stop until its helper has read the memory back
                if (!(pid == GAME && (blockGameContinue || parked)) && !(pid == OTHER && otherHeld)) {
                    group.threads.forEach { if (it.state != 'Z') it.state = 'S' }
                }
            }
            sync()
        }

        private fun threadSignal(pid: Int, tid: Int, signal: Int) {
            signals += SentSignal(pid, signal)
            val task = groups.first { it.pid == pid }.threads.first { it.tid == tid }
            // held by the helper's trace: the stop stays pending until the helper detaches
            if (signal == STOP && pid == GAME && parked && task.state == 't') gameStopPending = true
            if (signal == STOP && task.state !in listOf('T', 't', 'Z', 'X') && !(neverStop && task == game.threads.last())) {
                task.state = 't'
            }
            sync()
        }

        private val parked get() = spilling || restoring

        private fun releaseGame() {
            countSeenAt = -1L
            game.threads.forEach { if (it.state != 'Z') it.state = if (gameStopPending) 'T' else 'S' }
        }

        fun advance(millis: Long) = sleep(millis)

        // the handler takes the spill request only now, after the controller stopped waiting for it
        fun startLateSpill() {
            handlerReplaced = false
            spilling = true
            if (!ackFails) File(control.parentFile, "${control.name}.ack.$GAME").writeText("")
        }

        // The helper reads back as soon as it sees a new count, SIGCONT or not; it detaches first and publishes
        // its marker on a later step.
        private fun helperStep() {
            val count = resume.takeIf { it.isFile }?.readText()?.trim() ?: "0"
            if (restoredPending) {
                restoredPending = false
                if (!markerFails) File(control.parentFile, "${control.name}.restored.$GAME").writeText(spilledBase ?: "0")
            }
            if (workerReleaseAt in 0..now) {
                game.threads.last().tracer = null
                workerReleaseAt = -1L
            }
            if (!restoring || count == spilledBase) return
            if (countSeenAt < 0) {
                countSeenAt = now
                gameContinued = false
            }
            if (now - countSeenAt < restoreDelayMs) return
            restoring = false
            if (readBackKills) {
                // the helper kills its owner on a failed read-back; nobody has reaped it yet
                game.tracer = 0
                game.threads.forEach { it.state = 'Z' }
                countSeenAt = -1L
                return
            }
            readBacks++
            gameResidentKb = 4_000_000L
            if (markerFails) game.tracer = 0
            if (markerFails && workerStaysTraced) {
                game.threads.last().tracer = HELPER
                workerReleaseAt = now + 3_000L
            }
            if (!gameContinued) releasedBeforeContinue = true
            releaseGame()
            restoredPending = true
        }

        private fun sleep(millis: Long) {
            now += millis
            val count = resume.takeIf { it.isFile }?.readText()?.trim() ?: "0"
            if (spilling && !spillSilent) {
                spilling = false
                val ack = File(control.parentFile, "${control.name}.ack.$GAME")
                if (lateSpillSeesTheCount && count != spilledBase) {
                    ack.writeText("-2")
                    releaseGame()
                } else if (spillFallsBack) {
                    gameSwapKb += gameResidentKb
                    gameResidentKb = 0L
                    ack.writeText("0")
                } else {
                    if (!ackFails) ack.writeText(gameResidentKb.toString())
                    gameResidentKb = 0L
                    restoring = true
                }
            }
            helperStep()
            if (pagingOut && !handlerReplaced) {
                File(control.parentFile, "${control.name}.ack.$GAME").apply { if (!exists()) writeText("") }
            }
            if (pagingOut && !handlerStalls && !handlerReplaced) {
                if (gameResidentKb > 1_000_000L) {
                    gameResidentKb -= 1_000_000L
                    gameSwapKb += 1_000_000L
                } else {
                    File(control.parentFile, "${control.name}.ack.$GAME").writeText("1")
                    pagingOut = false
                }
            }
            if (service.out) {
                service.resident -= 1_000_000L
                service.swap += 1_000_000L
                service.out = service.resident > 1_000_000L
                if (!service.out) File(control.parentFile, "${control.name}.ack.$SERVICE").writeText("1")
            }
            if (service.into) {
                serviceReadBackAt = now
                service.resident += service.swap
                service.swap = 0L
                service.into = false
            }
            if (pagingIn) {
                val moved = minOf(gameSwapKb, readBackStepKb)
                gameSwapKb -= moved
                gameResidentKb += moved
                if (gameSwapKb == 0L) pagingIn = false
            }
            if (root.threads.first().state != 'T' && !continuing && !parked) game.threads.forEach {
                if (it.state != 'Z') { it.state = 'S'; it.cpu++ }
            }
            afterSleep?.invoke()
            sync()
        }

        fun sync() {
            File(proc, "meminfo").writeText("MemTotal:\t$totalKb kB\nMemFree:\t1000 kB\nMemAvailable:\t$availableKb kB\n")
            for (group in groups) {
                val dir = File(proc, group.pid.toString())
                if (group == root && rootGone) { dir.deleteRecursively(); continue }
                dir.mkdirs()
                val stat = File(dir, "stat")
                if (group == game && missingGameStat) stat.delete()
                else stat.writeText(stat(group, group.threads.first()))
                File(dir, "status").writeText(
                    "TracerPid: ${group.tracer}\n" +
                        when (group.pid) {
                            GAME -> "VmRSS:\t$gameResidentKb kB\nVmSwap:\t$gameSwapKb kB\n"
                            SERVICE -> "VmRSS:\t${service.resident} kB\nVmSwap:\t${service.swap} kB\n"
                            else -> ""
                        },
                )
                if (group == game || group == other || group.pid == SERVICE || group.comm != null) File(dir, "maps").writeText("7f00000000-7f00001000 r-xp 00000000 fe:05 42  /usr/local/lib/libddsession.so\n")
                group.comm?.let { File(dir, "comm").writeText("$it\n") }
                val taskDir = File(dir, "task")
                if (group == game && missingGameTasks) { taskDir.deleteRecursively(); continue }
                taskDir.mkdirs()
                if (group == game && emptyGameTasks) { taskDir.listFiles().orEmpty().forEach { it.deleteRecursively() }; continue }
                for (task in group.threads) {
                    val entry = File(taskDir, task.tid.toString()).apply { mkdirs() }
                    File(entry, "stat").writeText(stat(group, task))
                    File(entry, "status").writeText("TracerPid: ${task.tracer ?: group.tracer}\n")
                }
            }
        }

        private fun stat(group: Group, task: Task): String {
            val fields = MutableList(20) { "0" }
            fields[0] = task.state.toString()
            fields[1] = group.parent.toString()
            fields[11] = task.cpu.toString()
            fields[19] = task.started.toString()
            return "${task.tid} (fixture (worker)) ${fields.joinToString(" ")}"
        }
    }

    private open class QueueExecutor : AbstractExecutorService() {
        private val queue = ArrayDeque<Runnable>()
        private var stopped = false
        override fun execute(command: Runnable) {
            if (stopped) throw RejectedExecutionException()
            queue.add(command)
        }
        fun drain() { while (queue.isNotEmpty()) queue.removeFirst().run() }
        override fun shutdown() { stopped = true }
        override fun shutdownNow(): MutableList<Runnable> {
            stopped = true
            return queue.toMutableList().also { queue.clear() }
        }
        override fun isShutdown() = stopped
        override fun isTerminated() = stopped && queue.isEmpty()
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = isTerminated
    }

    private class InlineExecutor : QueueExecutor() {
        override fun execute(command: Runnable) { super.execute(command); drain() }
    }

    private companion object {
        const val ROOT = 100
        const val GAME = 200
        const val STOP = 19
        const val CONT = 18
        const val URG = 23
        const val RESTORE_DELAY_MS = 300L
        const val HELPER = 300
        const val OTHER = 400
        const val SERVICE = 500
    }
}
