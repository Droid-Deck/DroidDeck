package com.droiddeck.launcher.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.ComponentsManager
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ComponentsPageFocusTest {
    @get:Rule val compose = createRobolectricComposeRule()
    private val ctx get() = RuntimeEnvironment.getApplication()

    private fun view(id: String, name: String) = ComponentsManager.ProtonView(
        proton = ComponentsManager.Proton(id, name, File(ctx.filesDir, id), "/$id", "1.0", false),
        components = emptyMap(), originals = emptyList(), inUseByGame = false,
    )

    private val snapshot get() = ComponentsManager.Snapshot(listOf(view("first", "First Proton"), view("second", "Second Proton")), emptyList())

    private class Calls { var viewed = "first"; var comp = PROTON_TAB; var defaults = 0 }

    private var back: androidx.activity.OnBackPressedDispatcher? = null

    private fun show(calls: Calls, protons: ProtonsState = ProtonsState()) {
        lateinit var inputMode: InputModeManager
        compose.setContent {
            back = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            DroidDeckTheme {
                inputMode = LocalInputModeManager.current
                var viewed by androidx.compose.runtime.remember { mutableStateOf(calls.viewed) }
                var comp by androidx.compose.runtime.remember { mutableStateOf(calls.comp) }
                ComponentsPage(
                    snapshot = snapshot, catalog = emptyList(), catalogAt = 0, protonId = viewed, comp = comp, checking = false, busy = null,
                    downloads = emptyMap(), onProton = { calls.defaults++ }, onViewProton = { viewed = it; calls.viewed = it },
                    onComp = { comp = it; calls.comp = it }, onSwap = {}, onRestore = {}, onCancelQueued = {}, onDeletePackage = {},
                    onDeleteOriginal = {}, onDownload = {}, onRefresh = {}, onImport = {}, onBack = {}, requestInitialFocus = false,
                    defaultProtonId = "first", protons = protons,
                )
            }
        }
        compose.runOnIdle { inputMode.requestInputMode(InputMode.Keyboard) }
    }

    private fun focused(): SemanticsNodeInteraction = compose.onNode(isFocused())

    private fun press(key: Key) {
        compose.onRoot().performKeyInput { pressKey(key) }
        compose.waitForIdle()
    }

    private fun downTo(text: String) {
        repeat(8) {
            if (compose.onAllNodes(isFocused() and hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()) return
            press(Key.DirectionDown)
        }
        focused().assert(hasText(text, substring = true))
    }

    @Test @Config(qualifiers = "w480dp-h900dp-port")
    fun aControllerReachesTheOpenedProtonsComponentsInPortraitAndOpensAnother() {
        val calls = Calls()
        show(calls)
        compose.onNode(hasText(ctx.getString(R.string.comp_proton)) and androidx.compose.ui.test.hasClickAction()).requestFocus().assertIsFocused()
        downTo("DXVK")
        press(Key.ButtonA)
        compose.runOnIdle { assertEquals("dxvk", calls.comp) }
        focused().assert(hasText("First Proton", substring = true))

        compose.runOnIdle { back!!.onBackPressed() }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(PROTON_TAB, calls.comp) }
        focused().assert(hasText("DXVK", substring = true))

        downTo("Second Proton")
        press(Key.ButtonA)
        compose.runOnIdle { assertEquals("second", calls.viewed) }
        focused().assert(hasText("DXVK", substring = true))
        compose.runOnIdle { assertEquals(0, calls.defaults) }
    }

    @Test @Config(qualifiers = "w1280dp-h800dp-land")
    fun aOnACardsMakeDefaultMakesItDefaultInsteadOfBrowsing() {
        val calls = Calls()
        show(calls)
        compose.onAllNodes(hasText(ctx.getString(R.string.comp_make_default)))[0].requestFocus().assertIsFocused()
        press(Key.ButtonA)
        compose.runOnIdle {
            assertEquals(1, calls.defaults)
            assertEquals("first", calls.viewed)
        }
        assertTrue(compose.onAllNodes(hasText("Second Proton")).fetchSemanticsNodes().isNotEmpty())
    }

    @Test @Config(qualifiers = "w960dp-h540dp-land") @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun everyRemoveOldButtonKeepsItsLabelReadable() {
        val names = listOf("GE-Proton", "DroidDeck-Proton", "DroidDeck-Bionic")
        show(Calls(), ProtonsState(rows = names.map { ProtonRow(it, it, "2", false, listOf("1", "2")) }))
        val sizes = names.map { name ->
            compose.onNode(hasText(ctx.getString(R.string.proton_remove_older, name))).fetchSemanticsNode().size
        }
        for (size in sizes) assertTrue("$sizes", size.width > size.height)
        assertEquals("$sizes", 1, sizes.map { it.height }.distinct().size)
    }
}
