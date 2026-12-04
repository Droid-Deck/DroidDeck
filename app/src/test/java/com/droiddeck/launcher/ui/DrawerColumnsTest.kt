package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w800dp-h600dp")
class DrawerColumnsTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Test fun theComponentNoteStaysInItsGroupAndSixGroupsSplitEvenly() {
        val note = "Component note"
        val components = RuntimeEnvironment.getApplication().getString(R.string.drawer_page_components)
        compose.setContent {
            DroidDeckTheme {
                DrawerColumns(two = true) {
                    repeat(3) { index -> Box(Modifier.height(32.dp).testTag("left-$index")) }
                    DrawerComponentSettingsGroup(note) { Text("Component row") }
                    repeat(2) { index -> Box(Modifier.height(32.dp).testTag("right-$index")) }
                }
            }
        }
        val left = (0..2).map { compose.onNodeWithTag("left-$it").getUnclippedBoundsInRoot() }
        val right = (0..1).map { compose.onNodeWithTag("right-$it").getUnclippedBoundsInRoot() }
        val group = compose.onNodeWithText(components).getUnclippedBoundsInRoot()
        val footer = compose.onNodeWithText(note).getUnclippedBoundsInRoot()
        assertTrue(left.all { it.left == left.first().left })
        assertTrue(right.all { it.left == right.first().left && it.left > left.first().left })
        assertTrue(group.left >= right.first().left)
        assertTrue(footer.left >= right.first().left)
        assertTrue(footer.top >= group.bottom)
        assertTrue(right.first().top >= footer.bottom)
        assertTrue(left.zipWithNext().all { (first, next) -> first.bottom <= next.top })
    }
}
