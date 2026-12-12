package com.droiddeck.launcher.files

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.ui.createRobolectricComposeRule
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Compose packs a single dimension into at most 18 bits (262143px), so a fixed document-height
// box throws while a naturally sized one composes. The editor relies on the latter.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TextEditorTallLayoutTest {
    @get:Rule val compose = createRobolectricComposeRule()

    private val tallDocument = buildString {
        repeat(20_000) { append("line ").append(it).append('\n') }
    }

    @Test
    fun naturallySizedTallDocumentComposes() {
        compose.setContent {
            Box(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    Box(Modifier.fillMaxWidth()) {
                        BasicTextField(
                            value = tallDocument,
                            onValueChange = {},
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun fixedHeightBeyondTheConstraintsLimitFails() {
        var failed = false
        try {
            compose.setContent { Box(Modifier.fillMaxWidth().height(300_000.dp)) }
            compose.waitForIdle()
        } catch (expected: IllegalArgumentException) {
            failed = true
        }
        assertTrue("a 300000px fixed height must exceed the representable limit", failed)
    }
}
