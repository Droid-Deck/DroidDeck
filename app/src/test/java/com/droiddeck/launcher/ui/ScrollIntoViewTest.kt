package com.droiddeck.launcher.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalFoundationApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ScrollIntoViewTest {
    @get:Rule val compose = createRobolectricComposeRule()

    private var wanted by mutableStateOf(false)

    @Composable
    private fun Tabs(shown: Dp, scroll: ScrollState, reveal: suspend (BringIntoViewRequester) -> Unit) {
        Box(Modifier.size(shown).horizontalScroll(scroll)) {
            Row {
                repeat(6) { index ->
                    val requester = remember { BringIntoViewRequester() }
                    if (index == 5) LaunchedEffect(wanted) { if (wanted) reveal(requester) }
                    Box(Modifier.requiredSize(40.dp).bringIntoViewRequester(requester))
                }
            }
        }
    }

    private fun revealLastTab() {
        compose.waitForIdle()
        compose.runOnIdle { wanted = true }
        compose.waitForIdle()
    }

    @Test
    fun aTabInAHiddenPageCannotBeScrolledTo() {
        var refused: Throwable? = null
        compose.setContent {
            Tabs(0.dp, ScrollState(0)) { requester -> refused = runCatching { requester.bringIntoView() }.exceptionOrNull() }
        }
        revealLastTab()
        assertTrue("$refused", refused is IllegalStateException)
    }

    @Test
    fun revealingATabInAHiddenPageIsSkipped() {
        var done = false
        compose.setContent { Tabs(0.dp, ScrollState(0)) { it.scrollIntoView(); done = true } }
        revealLastTab()
        assertTrue(done)
    }

    @Test
    fun revealingATabOnAVisiblePageScrollsToIt() {
        val scroll = ScrollState(0)
        compose.setContent { Tabs(80.dp, scroll) { it.scrollIntoView() } }
        revealLastTab()
        assertTrue(scroll.maxValue > 0)
        assertEquals(scroll.maxValue, scroll.value)
    }
}
