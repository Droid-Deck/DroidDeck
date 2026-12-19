package com.droiddeck.launcher.ui

import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionPickerStateTest {
    @Test
    fun closesOnlyForANewConfirmedGameWithACompanionPage() {
        val picker = CompanionPickerGame()
        assertFalse(picker.shouldClose(null, false, false, false))
        picker.observe(100)
        assertTrue(picker.shouldClose(100, true, false, false))
        val generation = picker.generation
        picker.observe(null)
        picker.observe(100)
        assertEquals(generation, picker.generation)
        assertFalse(picker.shouldClose(100, true, false, false))
        picker.observe(102)
        assertFalse(picker.shouldClose(102, false, false, false))
    }

    @Test
    fun reopeningTheSameGameAfterSteamHomeStartsANewVisit() {
        val picker = CompanionPickerGame()
        picker.observe(100)
        picker.manualToggle()
        assertFalse(picker.shouldClose(100, true, false, false))
        val firstVisit = picker.generation
        picker.observe(null, steamHome = true)
        assertNotEquals(firstVisit, picker.generation)
        picker.observe(100)
        assertTrue(picker.shouldClose(100, true, false, false))
    }

    @Test
    fun waitsForPackageWorkThenPreservesOnlyTheCurrentGamesNotice() {
        val picker = CompanionPickerGame()
        picker.observe(100)
        assertFalse(picker.shouldClose(100, true, true, false))
        assertFalse(picker.shouldClose(100, true, false, true))
        picker.observe(101)
        assertFalse(picker.shouldClose(101, true, true, false))
        assertTrue(picker.shouldClose(101, true, false, false))
    }

    @Test
    fun jobNoticeOnlyAppliesToTheVisitThatStartedIt() = runBlocking {
        val picker = CompanionPickerGame()
        picker.observe(100)
        val first = CompanionVisit(100, picker.generation)
        val jobs = CompanionJobs(this)
        val ownerThread = Thread.currentThread()
        var callbackThread: Thread? = null
        jobs.run("Package", first, onSuccess = { callbackThread = Thread.currentThread() }) { "Restart" }
        coroutineContext[Job]!!.children.toList().forEach { it.join() }
        assertSame(ownerThread, callbackThread)
        assertEquals("Restart", jobs.noticeFor(first))
        assertNull(jobs.noticeFor(CompanionVisit(101, picker.generation)))
        assertFalse(picker.shouldClose(100, true, false, jobs.noticeFor(first) != null))
        picker.observe(null, steamHome = true)
        picker.observe(100)
        val second = CompanionVisit(100, picker.generation)
        assertNull(jobs.noticeFor(second))
        assertTrue(picker.shouldClose(100, true, false, jobs.noticeFor(second) != null))
    }

    @Test
    fun deferredVisibilityRespectsGameAndNewerManualToggles() {
        val picker = CompanionPickerGame()
        picker.observe(100)
        val first = CompanionVisit(100, picker.generation)
        val revision = picker.toggleRevision
        assertTrue(picker.acceptsVisibility(first, revision))
        picker.manualToggle()
        assertFalse(picker.acceptsVisibility(first, revision))
        assertTrue(picker.acceptsVisibility(first, picker.toggleRevision))
        picker.observe(101)
        // The UI can still display 100 after the observed game has advanced to 101.
        assertFalse(picker.acceptsVisibility(CompanionVisit(100, picker.generation), picker.toggleRevision))
        assertFalse(picker.acceptsVisibility(first, picker.toggleRevision))
        assertTrue(picker.acceptsVisibility(CompanionVisit(101, picker.generation), picker.toggleRevision))
    }

    @Test
    fun preservesManualRequestsAcrossPanelChangesAndInvalidatesOldGameVisits() {
        val picker = CompanionPickerGame()
        picker.observe(100)
        val oldVisit = picker.generation
        picker.observe(101)
        picker.manualToggle()
        assertFalse(picker.shouldClose(101, true, false, false))
        picker.observe(100)
        assertNotEquals(oldVisit, picker.generation)
        assertTrue(picker.shouldClose(100, true, false, false))
    }
}
