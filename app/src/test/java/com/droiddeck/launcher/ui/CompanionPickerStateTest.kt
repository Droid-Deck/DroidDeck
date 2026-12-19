package com.droiddeck.launcher.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionPickerStateTest {
    @Test
    fun closesOnlyForANewConfirmedGameWithACompanionPage() {
        val picker = CompanionPickerGame()
        assertFalse(picker.shouldClose(null, false, false, null))
        picker.observe(100)
        assertTrue(picker.shouldClose(100, true, false, null))
        val generation = picker.generation
        picker.observe(null)
        picker.observe(100)
        assertEquals(generation, picker.generation)
        assertFalse(picker.shouldClose(100, true, false, null))
        picker.observe(102)
        assertFalse(picker.shouldClose(102, false, false, null))
    }

    @Test
    fun reopeningTheSameGameAfterSteamHomeStartsANewVisit() {
        val picker = CompanionPickerGame()
        picker.observe(100)
        picker.manualOpen()
        assertFalse(picker.shouldClose(100, true, false, null))
        val firstVisit = picker.generation
        picker.observe(null, steamHome = true)
        assertNotEquals(firstVisit, picker.generation)
        picker.observe(100)
        assertTrue(picker.shouldClose(100, true, false, null))
    }

    @Test
    fun waitsForPackageWorkThenPreservesOnlyTheCurrentGamesNotice() {
        val picker = CompanionPickerGame()
        picker.observe(100)
        assertFalse(picker.shouldClose(100, true, true, null))
        assertFalse(picker.shouldClose(100, true, false, 100))
        picker.observe(101)
        assertFalse(picker.shouldClose(101, true, true, null))
        assertTrue(picker.shouldClose(101, true, false, 100))
    }

    @Test
    fun preservesManualRequestsAcrossPanelChangesAndInvalidatesOldGameVisits() {
        val picker = CompanionPickerGame()
        picker.observe(100)
        val oldVisit = picker.generation
        picker.observe(101)
        picker.manualOpen()
        assertFalse(picker.shouldClose(101, true, false, null))
        picker.observe(100)
        assertNotEquals(oldVisit, picker.generation)
        assertTrue(picker.shouldClose(100, true, false, null))
    }
}
