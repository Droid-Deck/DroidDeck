package com.droiddeck.launcher.ui

import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyPress
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp-port", application = android.app.Application::class)
class AgentPetChatFocusTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Test fun keysStillReachTheEditorAfterTheChatClosesAndOpensAgain() {
        val open = mutableStateOf(true)
        val text = mutableStateOf("ab")
        val motion = PetMotion(RuntimeEnvironment.getApplication())
        compose.setContent {
            DroidDeckTheme {
                PetChat(open.value, motion, onClose = { open.value = false }, page = {
                    BasicTextField(text.value, { text.value = it }, Modifier.testTag("editor"))
                }) {}
            }
        }
        compose.onNodeWithTag("editor").performClick()
        open.value = false
        compose.waitForIdle()
        open.value = true
        compose.waitForIdle()

        compose.onNodeWithTag("editor").performKeyPress(KeyEvent(AndroidKeyEvent(AndroidKeyEvent.ACTION_DOWN, AndroidKeyEvent.KEYCODE_DEL)))
        compose.waitForIdle()

        assertEquals("a", text.value)
    }
}
