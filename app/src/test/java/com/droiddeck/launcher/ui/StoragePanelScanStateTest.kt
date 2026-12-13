package com.droiddeck.launcher.ui

import android.os.Looper
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.droiddeck.launcher.R
import com.droiddeck.launcher.storage.Bucket
import com.droiddeck.launcher.storage.StorageReport
import com.droiddeck.launcher.storage.StorageState
import com.droiddeck.launcher.storage.StorageSummary
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h900dp-mdpi")
class StoragePanelScanStateTest {
    @get:Rule val compose = createRobolectricComposeRule()

    private val state = FrontEndState(
        installed = "r9", ready = true, available = null, busy = false, stage = "", percent = -1,
        desktopInstalled = true, offlineAccount = null, frameGenLabel = "",
        romsDir = null, logsEnabled = false, steamGames = emptyList(), emulators = emptyList(), running = null,
    )

    private val actions = FrontEndActions(
        onPlay = {}, onPlayDesktopUi = {}, onSteamGame = {}, onDesktop = {}, onEmulator = {},
        onRom = {}, onResume = {}, onSteamSettings = {}, onDesktopSettings = {},
        onInstallPackage = {}, onRemovePackage = {}, onRuntime = {}, onFrameGenPick = {},
        onProtons = {}, onComponents = {}, onPerformance = {},
        onRoms = {}, onFiles = {}, onLogs = {},
        onSetPhantomProcessLimit = { _, _ -> },
    )

    private fun sampleReport() = StorageReport(
        at = System.currentTimeMillis(),
        total = 64L shl 30,
        free = 32L shl 30,
        buckets = Bucket.entries.associateWith { 100L shl 20 },
        prefixes = 0L,
        shaders = 0L,
        workshop = 0L,
        flatpak = 0L,
        games = emptyList(),
        tools = emptyList(),
        leftovers = emptyList(),
        logs = emptyList(),
        logBytes = 985L shl 20,
        components = emptyList(),
        flatpakApps = emptyList(),
        flatpakRuntimes = 0L,
        kept = emptyList(),
        leftoversChecked = true,
    )

    private fun awaitCondition(predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.waitForIdle()
            if (predicate()) return
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
    }

    @Before fun resetBefore() {
        StorageState.resetForTest()
        StorageSummary.file(RuntimeEnvironment.getApplication().filesDir).delete()
    }

    @After fun resetAfter() {
        StorageState.resetForTest()
        StorageSummary.file(RuntimeEnvironment.getApplication().filesDir).delete()
    }

    @Test fun savedOverviewWithFailedScanShowsRetryOpensWaitingSectionAndRecovers() {
        val ctx = RuntimeEnvironment.getApplication()
        val live = sampleReport()
        val saved = StorageSummary.of(live)
        StorageState.setTestSnapshot(report = null, saved = saved)

        val shouldFail = AtomicBoolean(true)
        StorageState.scanner = {
            if (shouldFail.get()) throw IllegalStateException("disk unreadable")
            live
        }

        compose.setContent {
            DroidDeckTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    StoragePanel(state, actions)
                }
            }
        }

        awaitCondition { !StorageState.scanning && StorageState.scanError != null }

        compose.onNodeWithText(ctx.getString(R.string.storage_clean_up)).assertIsNotEnabled()
        compose.onNodeWithText(ctx.getString(R.string.storage_failed, "disk unreadable")).assertExists()

        // Opening a category while report == null shows its waiting header and retry UI instead of staying on Overview.
        compose.onAllNodesWithText(ctx.getString(R.string.storage_tools)).onLast().assertHasClickAction()
        compose.onAllNodesWithText(ctx.getString(R.string.storage_tools)).onLast().performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText(ctx.getString(R.string.storage_back)).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.storage_failed, "disk unreadable")).assertExists()

        shouldFail.set(false)
        compose.onNodeWithText(ctx.getString(R.string.store_try_again)).performClick()
        awaitCondition { !StorageState.scanning && StorageState.report != null }

        compose.onNodeWithText(ctx.getString(R.string.storage_in_use), ignoreCase = true).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.storage_back)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(ctx.getString(R.string.storage_clean_up)).assertIsEnabled()
    }

    @Test fun initialScanFailureWithoutSavedSummaryShowsRetryButton() {
        val ctx = RuntimeEnvironment.getApplication()
        StorageState.scanner = { throw IllegalStateException("permission denied") }

        compose.setContent {
            DroidDeckTheme {
                Column {
                    StoragePanel(state, actions)
                }
            }
        }

        awaitCondition { !StorageState.scanning && StorageState.scanError != null }

        compose.onNodeWithText(ctx.getString(R.string.storage_failed, "permission denied")).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.store_try_again)).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.storage_measuring)).assertDoesNotExist()
    }

    @Test fun liveOverviewShowsRescanErrorAndRecoversOnRetry() {
        val ctx = RuntimeEnvironment.getApplication()
        val live = sampleReport()
        StorageState.setTestSnapshot(report = live, saved = StorageSummary.of(live))

        val shouldFail = AtomicBoolean(true)
        StorageState.scanner = {
            if (shouldFail.get()) throw IllegalStateException("rescan timeout")
            live
        }

        compose.setContent {
            DroidDeckTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    StoragePanel(state, actions)
                }
            }
        }

        awaitCondition { !StorageState.scanning && StorageState.scanError != null }

        compose.onNodeWithText(ctx.getString(R.string.storage_clean_up)).assertIsEnabled()
        compose.onNodeWithText(ctx.getString(R.string.storage_failed, "rescan timeout")).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.store_try_again)).assertExists()

        shouldFail.set(false)
        compose.onNodeWithText(ctx.getString(R.string.store_try_again)).performClick()
        awaitCondition { !StorageState.scanning && StorageState.scanError == null }

        compose.onNodeWithText(ctx.getString(R.string.storage_failed, "rescan timeout")).assertDoesNotExist()
        compose.onNodeWithText(ctx.getString(R.string.storage_clean_up)).assertIsEnabled()
    }
}
