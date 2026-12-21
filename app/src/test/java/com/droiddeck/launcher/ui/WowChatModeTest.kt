package com.droiddeck.launcher.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.droiddeck.launcher.session.SessionPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WowChatModeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private var cancels = 0

    private fun chat() = WowChat(context, { _, _ -> }, { cancels++ })

    @Before fun clear() {
        SessionPrefs.setWowChatInput(context, null)
        cancels = 0
    }

    @Test fun typingInTheGameIsStoredAndReadBack() {
        SessionPrefs.setWowChatInput(context, SessionPrefs.WOW_CHAT_GAME)
        assertEquals(SessionPrefs.WOW_CHAT_GAME, SessionPrefs.wowChatInput(context))
    }

    @Test fun inGameModeLeavesTheGameFieldAlone() {
        SessionPrefs.setWowChatInput(context, SessionPrefs.WOW_CHAT_GAME)
        val chat = chat()
        assertFalse(chat.takesGameField)
        chat.chatOpened()
        assertNull(chat.request)
        assertFalse(chat.asking)
        assertEquals(0, cancels)
    }

    @Test fun pickingTheGameFromTheDialogNeitherOpensATextBoxNorClosesTheGameChat() {
        val chat = chat()
        chat.chatOpened()
        assertTrue(chat.asking)
        chat.pick(SessionPrefs.WOW_CHAT_GAME, remember = true)
        assertFalse(chat.asking)
        assertNull(chat.request)
        assertEquals(0, cancels)
        assertEquals(SessionPrefs.WOW_CHAT_GAME, SessionPrefs.wowChatInput(context))
        assertFalse(chat.takesGameField)
    }

    @Test fun pickingTheGameOnceIsNotRemembered() {
        val chat = chat()
        chat.chatOpened()
        chat.pick(SessionPrefs.WOW_CHAT_GAME, remember = false)
        assertNull(chat.request)
        assertNull(SessionPrefs.wowChatInput(context))
        assertTrue(chat.takesGameField)
    }

    @Test fun switchingToTheGameClosesAnOpenTextBoxWithoutClosingTheGameChat() {
        SessionPrefs.setWowChatInput(context, SessionPrefs.WOW_CHAT_KEYBOARD)
        val chat = chat()
        chat.chatOpened()
        assertNotNull(chat.request)
        chat.choose(SessionPrefs.WOW_CHAT_GAME)
        assertNull(chat.request)
        assertEquals(0, cancels)
        assertFalse(chat.takesGameField)
    }

    @Test fun theAndroidKeyboardModeStillOpensTheTextBox() {
        SessionPrefs.setWowChatInput(context, SessionPrefs.WOW_CHAT_KEYBOARD)
        val chat = chat()
        assertTrue(chat.takesGameField)
        chat.chatOpened()
        assertNotNull(chat.request)
    }
}
