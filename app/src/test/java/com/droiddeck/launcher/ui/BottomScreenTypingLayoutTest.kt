package com.droiddeck.launcher.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.ImeOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xxhdpi", application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BottomScreenTypingLayoutTest {
    @get:Rule val compose = createRobolectricComposeRule()

    private val digits = AnnotatedString((0 until 100).joinToString("") { (it % 10).toString() })

    @Test fun shortTextIsShownWhole() {
        val shown = FieldWindow(2).filter(AnnotatedString("abc"))
        assertEquals("abc", shown.text.text)
        assertEquals(2, shown.offsetMapping.originalToTransformed(2))
        assertEquals(3, shown.offsetMapping.transformedToOriginal(3))
    }

    @Test fun longTextShowsTheEndAfterAPaste() {
        val shown = FieldWindow(100, size = 10).filter(digits)
        assertEquals(digits.text.takeLast(10), shown.text.text)
        assertEquals(10, shown.offsetMapping.originalToTransformed(100))
        assertEquals(0, shown.offsetMapping.originalToTransformed(0))
        assertEquals(90, shown.offsetMapping.transformedToOriginal(0))
        assertEquals(100, shown.offsetMapping.transformedToOriginal(10))
    }

    @Test fun longTextFollowsTheCursor() {
        val shown = FieldWindow(50, size = 10).filter(digits)
        assertEquals(digits.text.substring(45, 55), shown.text.text)
        assertEquals(5, shown.offsetMapping.originalToTransformed(50))
        assertEquals(52, shown.offsetMapping.transformedToOriginal(7))
        assertEquals(10, shown.offsetMapping.originalToTransformed(99))
    }

    @Test fun windowNeverSplitsASurrogatePair() {
        val text = AnnotatedString("😀".repeat(20))
        listOf(0, 7, 13, 20, 40).forEach { cursor ->
            val shown = FieldWindow(cursor, size = 9).filter(text).text.text
            assertEquals(false, Character.isLowSurrogate(shown.first()))
            assertEquals(false, Character.isHighSurrogate(shown.last()))
        }
    }

    @Test fun secretTextStaysMaskedInTheWindow() {
        val shown = FieldWindow(100, PasswordVisualTransformation(), 10).filter(digits)
        assertEquals("•".repeat(10), shown.text.text)
        assertEquals(95, shown.offsetMapping.transformedToOriginal(5))
    }

    @Test fun longPasteIntoTheFieldLaysOutAndSendsWhole() {
        longPasteLaysOutAndSendsWhole(ImeOptions(singleLine = true, imeAction = ImeAction.Send))
    }

    @Test fun longPasteIntoAMultiLineFieldLaysOut() {
        longPasteLaysOutAndSendsWhole(ImeOptions(singleLine = false))
    }

    @Test fun longPasteIntoASecretFieldIsCapped() {
        longPasteLaysOutAndSendsWhole(
            ImeOptions(singleLine = true, keyboardType = KeyboardType.Password),
            "W".repeat(FieldWindow.SECRET_LIMIT),
        )
    }

    @Test fun shortSecretFieldIsAPasswordNode() {
        val options = ImeOptions(singleLine = true, keyboardType = KeyboardType.Password)
        val request = TypingRequest(TextFieldValue("hunter2"), options, {}, {})
        compose.setContent {
            DroidDeckTheme { TypingPanel(request, showKeyboard = false, onDone = {}) }
        }
        compose.onNodeWithTag("dual-typing-field")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
    }

    private fun longPasteLaysOutAndSendsWhole(options: ImeOptions, expected: String = "W".repeat(40_000)) {
        val pasted = "W".repeat(40_000)
        var captured: TextFieldValue? = null
        val request = TypingRequest(TextFieldValue(), options, { captured = it }, {})
        var sent: String? = null
        compose.setContent {
            DroidDeckTheme {
                TypingPanel(request, showKeyboard = false, onDone = { sent = request.value.text })
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("dual-typing-field").performTextReplacement(pasted)
        compose.waitForIdle()
        compose.onNodeWithTag("dual-typing-done").performClick()
        compose.waitForIdle()
        assertEquals(expected, captured?.text)
        assertEquals(expected, request.value.text)
        assertEquals(expected, sent)
    }
}
