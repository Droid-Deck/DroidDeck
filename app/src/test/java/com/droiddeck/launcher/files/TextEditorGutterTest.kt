package com.droiddeck.launcher.files

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import com.droiddeck.launcher.ui.createRobolectricComposeRule
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TextEditorGutterTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Test
    fun lineNumbersStayComposedAcrossAnEdit() {
        val context = RuntimeEnvironment.getApplication()
        val file = File(context.cacheDir, "gutter.txt").apply { writeText("hello") }

        compose.setContent { MaterialTheme { TextEditorScreen(file = file, onExit = {}) } }
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("1")).fetchSemanticsNodes().isNotEmpty()
        }

        compose.mainClock.autoAdvance = false
        compose.onNode(hasSetTextAction()).performTextInput("x")
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("1").assertExists()
    }
}
