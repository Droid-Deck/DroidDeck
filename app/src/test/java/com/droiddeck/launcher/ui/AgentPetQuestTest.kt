package com.droiddeck.launcher.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class AgentPetQuestTest {
    @Test
    fun phonesKeepTheFloatingPetAndItsChat() {
        assertTrue(AgentPet.usesOverlayWindows(quest = false))
        assertFalse(AgentPet.chatInOwnWindow(quest = false))
    }

    @Test
    fun questUsesNoOverlayWindowsAndOpensTheChatAsItsOwnPanel() {
        assertFalse(AgentPet.usesOverlayWindows(quest = true))
        assertTrue(AgentPet.chatInOwnWindow(quest = true))
    }
}
