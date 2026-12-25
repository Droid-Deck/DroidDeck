package com.droiddeck.launcher.ui

import android.app.Application
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.droiddeck.launcher.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w1280dp-h1000dp")
class ComponentsPageProtonControlsTest {
    @get:Rule val compose = createRobolectricComposeRule()
    private val ctx get() = RuntimeEnvironment.getApplication()

    @Test fun activeDownloadShowsPauseAndCancelOnlyWhenCancellable() {
        val paused = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        val row = ProtonRow("droiddeck", "DroidDeck-Proton", "DroidDeck-Proton-11-11", queued = false, update = "DroidDeck-Proton-11-12")
        show(
            protons = ProtonsState(
                rows = listOf(row),
                busyId = "droiddeck",
                stage = "Downloading DroidDeck-Proton 11-12",
                percent = 45,
                cancellable = true,
            ),
            actions = ProtonsActions(onPause = paused::add, onCancel = cancelled::add),
        )
        compose.onNodeWithText(ctx.getString(R.string.stores_dl_pause)).performScrollTo().performClick()
        compose.onNodeWithText(ctx.getString(R.string.common_cancel)).performScrollTo().performClick()
        assertEquals(listOf("droiddeck"), paused)
        assertEquals(listOf("droiddeck"), cancelled)
    }

    @Test fun nonCancellableInstallStageHidesPauseAndCancel() {
        val row = ProtonRow("droiddeck", "DroidDeck-Proton", "DroidDeck-Proton-11-11", queued = false, update = "DroidDeck-Proton-11-12")
        show(
            protons = ProtonsState(
                rows = listOf(row),
                busyId = "droiddeck",
                stage = "Installing DroidDeck-Proton",
                percent = -1,
                cancellable = false,
            ),
        )
        compose.onNodeWithText("Installing DroidDeck-Proton").assertExists()
        compose.onNodeWithText(ctx.getString(R.string.stores_dl_pause)).assertDoesNotExist()
        compose.onNodeWithText(ctx.getString(R.string.common_cancel)).assertDoesNotExist()
    }

    @Test fun pausedDownloadShowsResumeAndCancel() {
        val resumed = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        val row = ProtonRow(
            id = "ge",
            name = "GE-Proton",
            installed = "GE-Proton11-10",
            queued = false,
            update = "GE-Proton11-12",
            paused = true,
            partialPercent = 42,
        )
        show(
            protons = ProtonsState(rows = listOf(row)),
            actions = ProtonsActions(onInstall = resumed::add, onCancel = cancelled::add),
        )
        compose.onNodeWithText(ctx.getString(R.string.proton_paused_percent_update, 42, "GE-Proton11-12")).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.stores_dl_resume)).performScrollTo().performClick()
        compose.onNodeWithText(ctx.getString(R.string.common_cancel)).performScrollTo().performClick()
        assertEquals(listOf("ge"), resumed)
        assertEquals(listOf("ge"), cancelled)
    }

    @Test fun queuedWithoutPauseKeepsCancelQueuedLabel() {
        val cancelled = mutableListOf<String>()
        val row = ProtonRow("anticheat", "Anti-Cheat", installed = null, queued = true)
        show(
            protons = ProtonsState(rows = listOf(row)),
            actions = ProtonsActions(onCancel = cancelled::add),
        )
        compose.onNodeWithText(ctx.getString(R.string.proton_cancel_queued)).performScrollTo().performClick()
        assertEquals(listOf("anticheat"), cancelled)
    }

    @Test fun automaticProtonUpdatesSwitchTogglesCallback() {
        val toggled = mutableListOf<Boolean>()
        show(
            protons = ProtonsState(),
            autoUpdates = true,
            onAutoUpdates = toggled::add,
        )
        compose.onNodeWithText(ctx.getString(R.string.proton_auto_updates_title)).performScrollTo().assertExists()
        compose.onNodeWithTag("setting-proton-auto-updates").performScrollTo().performClick()
        assertEquals(listOf(false), toggled)
    }

    private fun show(
        protons: ProtonsState,
        actions: ProtonsActions = ProtonsActions(),
        autoUpdates: Boolean = true,
        onAutoUpdates: (Boolean) -> Unit = {},
    ) {
        compose.setContent {
            DroidDeckTheme {
                ComponentsPage(
                    snapshot = null,
                    catalog = emptyList(),
                    catalogAt = 0,
                    protonId = null,
                    comp = PROTON_TAB,
                    checking = false,
                    busy = null,
                    downloads = emptyMap(),
                    onProton = {},
                    onViewProton = {},
                    onComp = {},
                    onSwap = {},
                    onRestore = {},
                    onCancelQueued = {},
                    onDeletePackage = {},
                    onDeleteOriginal = {},
                    onDownload = {},
                    onRefresh = {},
                    onImport = {},
                    onBack = {},
                    requestInitialFocus = false,
                    protons = protons,
                    protonActions = actions,
                    protonOptions = {
                        ProtonOptions(
                            syncBackend = "ntsync",
                            fexPreset = "default",
                            forceSsbs = false,
                            onSyncBackend = {},
                            onFexPreset = {},
                            onForceSsbs = {},
                            protonAutoUpdates = autoUpdates,
                            onProtonAutoUpdates = onAutoUpdates,
                        )
                    },
                )
            }
        }
    }
}
