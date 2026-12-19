package com.droiddeck.launcher.files

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import com.droiddeck.launcher.R
import com.droiddeck.launcher.ui.createRobolectricComposeRule
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

// The find/replace fields reserve their height from a fixed 44.dp shell, so at a large fontScale
// the scaled line no longer fits inside the Material3 input padding and gets clipped vertically.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TextEditorFontScaleTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Test
    fun searchFieldsGrowWithFontScaleInsteadOfClipping() {
        val context = RuntimeEnvironment.getApplication()
        val density = context.resources.displayMetrics.density
        val file = File(context.cacheDir, "font-scale.txt").apply { writeText("hello\n") }

        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 2f)) {
                MaterialTheme { TextEditorScreen(file = file, onExit = {}) }
            }
        }
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription(context.getString(R.string.fm_edit_find)).performClick()
        compose.waitForIdle()

        val fieldsByTop = compose.onAllNodes(hasSetTextAction())
            .fetchSemanticsNodes()
            .sortedBy { it.boundsInRoot.top }
        assertEquals("editor plus find and replace fields", 3, fieldsByTop.size)
        val searchFields = fieldsByTop.take(2).map { it.boundsInRoot.height }
        val shell = 44 * density
        searchFields.forEachIndexed { index, height ->
            assertTrue(
                "search field #$index is ${height}px, stuck at the ${shell}px shell at fontScale=2",
                height > shell,
            )
        }
    }
}
