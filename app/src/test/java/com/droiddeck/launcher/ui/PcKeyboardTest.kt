package com.droiddeck.launcher.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.droiddeck.launcher.R
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PcKeyboardTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Test fun presentationCanHideOnlyTheAndroidKeyboardAction() {
        val context = RuntimeEnvironment.getApplication()
        val presentation = mutableStateOf(true)
        var closed = false
        var switched = false
        compose.setContent {
            PcKeyboard(sendKey = { _, _ -> },
                onAndroidKeyboard = if (presentation.value) null else ({ switched = true }),
                onClose = { closed = true })
        }
        compose.onNodeWithText(context.getString(R.string.pckb_android)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.pckb_hide)).performClick()
        assertTrue(closed)
        compose.runOnIdle { presentation.value = false }
        compose.onNodeWithText(context.getString(R.string.pckb_android)).performClick()
        assertTrue(switched)
    }
}
