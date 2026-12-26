package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.droiddeck.launcher.session.SessionPrefs
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land", application = android.app.Application::class)
class SuspendPolicyRowTest {
    @get:Rule val compose = createRobolectricComposeRule()

    private val picks = mutableListOf<String>()

    private fun show(initial: String) {
        compose.setContent {
            DroidDeckTheme {
                var selected by remember { mutableStateOf(initial) }
                SuspendPolicyRow(
                    remember { MenuHost() }, "Background behavior", null,
                    listOf(SessionPrefs.SUSPEND_NATIVE to "Native", SessionPrefs.SUSPEND_AUTO to "Auto", SessionPrefs.SUSPEND_NEVER to "Never"),
                    selected, note = "", steam = true,
                ) { picks += it; selected = it }
            }
        }
    }

    private fun pick(label: String) {
        compose.onNodeWithTag("setting-suspend").performClick()
        compose.onNodeWithText(label).performClick()
        compose.waitForIdle()
    }

    @Test fun hibernationRequiresSaveStates() {
        compose.setContent {
            DroidDeckTheme {
                AdaptiveSuspendRows(remember { MenuHost() }, false, 120, true, {}, {})
            }
        }
        compose.onNodeWithTag("setting-adaptive-suspend").assertIsNotEnabled()
        compose.onAllNodesWithTag("setting-adaptive-low-memory").assertCountEquals(0)
    }

    @Test fun hibernationExposesTheMemorySwitchOnlyWithADelay() {
        var memory = true
        compose.setContent {
            DroidDeckTheme {
                var seconds by remember { mutableStateOf(0) }
                Column {
                    AdaptiveSuspendRows(remember { MenuHost() }, true, seconds, memory, { seconds = it }, { memory = it })
                }
            }
        }
        compose.onAllNodesWithTag("setting-adaptive-low-memory").assertCountEquals(0)
        compose.onNodeWithTag("setting-adaptive-suspend").requestFocus().assertIsFocused().performClick()
        for (value in listOf("1 min", "2 min", "5 min", "10 min")) compose.onNodeWithText(value).assertExists()
        compose.onNodeWithText("5 min").performClick()
        compose.onNodeWithTag("setting-adaptive-low-memory").requestFocus().assertIsFocused().performClick()
        assertEquals(false, memory)
        compose.onNodeWithTag("setting-adaptive-suspend").performClick()
        compose.onNodeWithText("Off").performClick()
        compose.onAllNodesWithTag("setting-adaptive-low-memory").assertCountEquals(0)
    }

    @Test fun neverWaitsForConfirmation() {
        show(SessionPrefs.SUSPEND_NATIVE)
        compose.onAllNodesWithTag("suspend-never-warning").assertCountEquals(0)
        pick("Never")
        assertEquals(emptyList<String>(), picks)
        compose.onNodeWithTag("suspend-never-confirm").performClick()
        assertEquals(listOf(SessionPrefs.SUSPEND_NEVER), picks)
        compose.onAllNodesWithTag("suspend-never-confirm").assertCountEquals(0)
        compose.onAllNodesWithTag("suspend-never-warning").assertCountEquals(1)
    }

    @Test fun cancelKeepsTheCurrentChoice() {
        show(SessionPrefs.SUSPEND_NATIVE)
        pick("Never")
        compose.onNodeWithTag("suspend-never-cancel").performClick()
        assertEquals(emptyList<String>(), picks)
        compose.onAllNodesWithTag("suspend-never-warning").assertCountEquals(0)
    }

    @Test fun aFocusedAnswerReturnsFocusToTheChoice() {
        show(SessionPrefs.SUSPEND_NATIVE)
        pick("Never")
        compose.onNodeWithTag("suspend-never-cancel").requestFocus().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("setting-suspend").assertIsFocused()
    }

    @Test fun pickingNeverAgainSavesNothing() {
        show(SessionPrefs.SUSPEND_NEVER)
        compose.onNodeWithTag("setting-suspend").performClick()
        compose.onAllNodesWithText("Never").onLast().performClick()
        compose.waitForIdle()
        assertEquals(emptyList<String>(), picks)
        compose.onAllNodesWithTag("suspend-never-confirm").assertCountEquals(0)
    }

    @Test fun otherChoicesApplyAtOnce() {
        show(SessionPrefs.SUSPEND_NEVER)
        compose.onAllNodesWithTag("suspend-never-warning").assertCountEquals(1)
        pick("Auto")
        assertEquals(listOf(SessionPrefs.SUSPEND_AUTO), picks)
        compose.onAllNodesWithTag("suspend-never-warning").assertCountEquals(0)
    }
}
