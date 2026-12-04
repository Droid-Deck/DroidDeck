package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-port", application = android.app.Application::class)
class GameTabBarTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Test fun narrowGameDetailsKeepEachTabInTheStrip() {
        compose.setContent {
            DroidDeckTheme {
                Box(Modifier.width(320.dp)) {
                    var selected by remember { mutableIntStateOf(0) }
                    GameTabBar(listOf("About", "Launch", "Install"), selected, { selected = it }, compact = true)
                }
            }
        }
        compose.onNodeWithTag("tab-menu").assertDoesNotExist()
        for (index in 0..2) {
            compose.onNodeWithTag("tab-$index").assertIsDisplayed().performClick().assertIsSelected()
        }
    }
}
