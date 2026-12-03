package com.droiddeck.launcher.ui

import android.app.Application
import android.view.MotionEvent
import android.view.InputDevice
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import android.view.View
import android.widget.FrameLayout
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.*
import com.droiddeck.launcher.assistant.AssistantController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "w960dp-h320dp-land")
class AssistantOverlayTest {
    @get:Rule val compose = createRobolectricComposeRule()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val controller = AssistantController(scope)

    @After fun tearDown() { scope.cancel() }

    @Test fun shortLandscapeWithLargeTextKeepsCloseAndSendReachable() {
        controller.setGame("steam:10", "Example")
        controller.updateDraft("Where is this material?")
        controller.open()
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 1.5f)) {
                DroidDeckTheme { AssistantOverlay(controller, onCapture = { null }) }
            }
        }
        compose.onNodeWithContentDescription("閉じる").assertIsDisplayed()
        compose.onNodeWithContentDescription("送信").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("AIサーバーに未接続です。接続設定を開いてください。", controller.state.value.error) }
        compose.onNodeWithContentDescription("閉じる").performClick()
        compose.runOnIdle {
            assertFalse(controller.state.value.visible)
            assertEquals("Where is this material?", controller.state.value.draft)
        }
    }

    @Test fun openingChatOrSelectingCaptureDoesNotCaptureAutomatically() {
        var captureCount = 0
        controller.setGame("steam:10", "Example")
        controller.open()
        compose.setContent { DroidDeckTheme { AssistantOverlay(controller, onCapture = { captureCount++; null }) } }
        compose.runOnIdle { controller.requestCapture(true) }
        compose.runOnIdle { assertEquals(0, captureCount) }
        compose.onNodeWithContentDescription("閉じる").performClick()
        compose.runOnIdle { assertEquals(0, captureCount) }
    }
    @Test fun nativeGameViewReceivesOutsideTouchesButNotChatTouches() {
        var gameDowns = 0
        lateinit var host: FrameLayout
        controller.setGame("steam:10", "Example")
        controller.open()
        compose.setContent {
            AndroidView(modifier = Modifier.fillMaxSize(), factory = { context ->
                FrameLayout(context).also { frame ->
                    host = frame
                    frame.addView(View(context).apply {
                        setOnTouchListener { _, event ->
                            if (event.actionMasked == MotionEvent.ACTION_DOWN) gameDowns++
                            true
                        }
                    }, FrameLayout.LayoutParams(-1, -1))
                    frame.addView(ComposeView(context).apply {
                        setContent { DroidDeckTheme { AssistantOverlay(controller, onCapture = { null }) } }
                    }, FrameLayout.LayoutParams(-1, -1))
                }
            })
        }
        compose.onNodeWithContentDescription("閉じる").assertIsDisplayed()
        compose.runOnIdle {
            fun tap(x: Float) {
                val y = host.height * 0.5f
                val down = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                val up = MotionEvent.obtain(0L, 1L, MotionEvent.ACTION_UP, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                try { host.dispatchTouchEvent(down); host.dispatchTouchEvent(up) }
                finally { down.recycle(); up.recycle() }
            }
            tap(10f)
            assertEquals(1, gameDowns)
            tap(host.width - 10f)
            assertEquals(1, gameDowns)
        }
    }

    @Test fun suggestionFillsTheDraftWithoutSending() {
        controller.setGame("steam:10", "Example")
        controller.open()
        compose.setContent { DroidDeckTheme { AssistantOverlay(controller, onCapture = { null }) } }
        compose.onNodeWithText("次はどこへ行けばいい？").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("次はどこへ行けばいい？", controller.state.value.draft)
            assertTrue(controller.state.value.messages.isEmpty())
        }
    }
}
