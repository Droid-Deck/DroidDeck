package com.droiddeck.launcher.ui

import android.content.Context
import androidx.compose.ui.text.input.TextFieldValue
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
    private var returns = 0
    private var fieldRead: (String?) -> Unit = {}
    private val moved = mutableListOf<Pair<String, Boolean>>()

    private fun chat() = WowChat(context, { _, _ -> }, { cancels++ }, readField = { fieldRead = it },
        returnField = { returns++ }, moveDraft = { text, replace -> moved += text to replace })

    private fun openTextBox(): WowChat {
        SessionPrefs.setWowChatInput(context, SessionPrefs.WOW_CHAT_KEYBOARD)
        return chat().also { it.chatOpened() }
    }

    private fun WowChat.type(text: String) { request!!.value = TextFieldValue(text) }

    @Before fun clear() {
        SessionPrefs.setWowChatInput(context, null)
        cancels = 0
        returns = 0
        moved.clear()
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
        assertEquals(0, returns)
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
        assertEquals(1, returns)
        assertTrue(moved.isEmpty())
        assertFalse(chat.takesGameField)
    }

    @Test fun switchingToTheGameAfterTheFieldWasReadSendsItNothing() {
        for (text in listOf("/say hi", "", null)) {
            val chat = openTextBox()
            fieldRead(text)
            chat.choose(SessionPrefs.WOW_CHAT_GAME)
            assertNull(chat.request)
            assertEquals(0, returns)
            assertTrue(moved.isEmpty())
        }
    }

    @Test fun switchingToTheGameMovesTextTypedInTheTextBox() {
        val chat = openTextBox()
        fieldRead(null)
        chat.type("hello")
        chat.choose(SessionPrefs.WOW_CHAT_GAME)
        assertEquals(listOf("hello" to false), moved)
        assertEquals(0, returns)
        assertEquals(0, cancels)
    }

    @Test fun switchingToTheGameReplacesTheFieldWithItsEditedText() {
        for (edited in listOf("/say hi all", "")) {
            moved.clear()
            val chat = openTextBox()
            fieldRead("/say hi")
            chat.type(edited)
            chat.choose(SessionPrefs.WOW_CHAT_GAME)
            assertEquals(listOf(edited to true), moved)
            assertEquals(0, returns)
        }
    }

    @Test fun switchingToTheGameMovesTextTypedBeforeTheFieldWasRead() {
        val chat = openTextBox()
        chat.type("hello")
        chat.choose(SessionPrefs.WOW_CHAT_GAME)
        fieldRead("/say hi")
        assertEquals(listOf("hello" to false), moved)
        assertEquals(0, returns)
        assertNull(chat.request)
    }

    @Test fun aLineBreakInTheDraftIsMovedAsASpace() {
        for ((typed, expected) in listOf("hi\r\nall\n" to "hi all ", "\n" to " ")) {
            moved.clear()
            val chat = openTextBox()
            fieldRead(null)
            chat.type(typed)
            chat.choose(SessionPrefs.WOW_CHAT_GAME)
            assertEquals(listOf(expected to false), moved)
        }
    }

    @Test fun switchingToTheGameWithNoTextBoxOpenLeavesTheGameFieldAlone() {
        val chat = chat()
        chat.choose(SessionPrefs.WOW_CHAT_GAME)
        chat.choose(SessionPrefs.WOW_CHAT_GAME)
        assertEquals(0, returns)
        assertEquals(0, cancels)
    }

    @Test fun theAndroidKeyboardModeStillOpensTheTextBox() {
        SessionPrefs.setWowChatInput(context, SessionPrefs.WOW_CHAT_KEYBOARD)
        val chat = chat()
        assertTrue(chat.takesGameField)
        chat.chatOpened()
        assertNotNull(chat.request)
    }
}
