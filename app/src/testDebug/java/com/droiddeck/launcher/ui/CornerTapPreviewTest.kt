package com.droiddeck.launcher.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w960dp-h540dp-land-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CornerTapPreviewTest {
    @get:Rule val compose = createComposeRule()

    @Test fun narrowPaneStacksTheSwitchEvenOnAWideScreen() = checkLayout(411)
    @Test fun fullWidthRowStartsAtThePaneBreakpoint() = checkLayout(520)

    private fun checkLayout(width: Int) {
        val preview = previewCases.single { it.name == "controller-corner-tap" }
        compose.setContent { Box(Modifier.width(width.dp)) { preview.content() } }
        val title = RuntimeEnvironment.getApplication().getString(R.string.input_corner_tap)
        val label = compose.onNodeWithText(title).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val toggle = compose.onNodeWithTag("setting-corner-tap").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        if (width.dp < NarrowPaneWidth) assertTrue(toggle.top >= label.bottom)
        else assertTrue(toggle.left >= label.right)
    }
}
