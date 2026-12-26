package com.droiddeck.launcher.ui

import android.os.Looper
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h900dp-mdpi")
class StorageDesktopViewTest {
    @get:Rule val compose = createRobolectricComposeRule()

    private fun state(
        desktopPresent: Boolean = true,
        busy: Boolean = false,
        stage: String = "",
        percent: Int = -1,
        runtimeActionsBlocked: Boolean = false,
    ) = FrontEndState(
        installed = "r9", ready = true, available = null, busy = busy, stage = stage, percent = percent,
        desktopInstalled = desktopPresent, desktopPresent = desktopPresent, offlineAccount = null, frameGenLabel = "",
        romsDir = null, logsEnabled = false, steamGames = emptyList(), emulators = emptyList(), running = null,
        runtimeActionsBlocked = runtimeActionsBlocked,
    )

    private fun actions(onRemoveDesktop: () -> Unit = {}) = FrontEndActions(
        onPlay = {}, onPlayDesktopUi = {}, onSteamGame = {}, onDesktop = {}, onEmulator = {},
        onRom = {}, onResume = {}, onSteamSettings = {}, onDesktopSettings = {},
        onInstallPackage = {}, onRemovePackage = {}, onRuntime = {}, onFrameGenPick = {},
        onProtons = {}, onComponents = {}, onPerformance = {},
        onRoms = {}, onFiles = {}, onLogs = {}, onRemoveDesktop = onRemoveDesktop,
        onSetPhantomProcessLimit = { _, _ -> },
    )

    private fun report(desktopPresent: Boolean = true, desktopBytes: Long = 1_800_000_000L, flatpak: Long = 0L) = StorageReport(
        at = System.currentTimeMillis(),
        total = 64L shl 30,
        free = 32L shl 30,
        buckets = Bucket.entries.associateWith {
            when (it) {
                Bucket.DESKTOP -> desktopBytes + flatpak
                else -> 100L shl 20
            }
        },
        prefixes = 0L,
        shaders = 0L,
        workshop = 0L,
        flatpak = flatpak,
        games = emptyList(),
        tools = emptyList(),
        leftovers = emptyList(),
        logs = emptyList(),
        logBytes = 0L,
        components = emptyList(),
        flatpakApps = emptyList(),
        flatpakRuntimes = 0L,
        kept = emptyList(),
        leftoversChecked = true,
        desktopPresent = desktopPresent,
        desktopBytes = desktopBytes,
    )

    @Before fun resetBefore() {
        StorageState.resetForTest()
        StorageSummary.file(RuntimeEnvironment.getApplication().filesDir).delete()
    }

    @After fun resetAfter() {
        StorageState.resetForTest()
        StorageSummary.file(RuntimeEnvironment.getApplication().filesDir).delete()
    }

    @Test fun desktopRowConfirmsBeforeCallingRemoveDesktop() {
        val ctx = RuntimeEnvironment.getApplication()
        val removed = AtomicInteger(0)
        compose.setContent {
            DroidDeckTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DesktopView(report(), state(), actions { removed.incrementAndGet() }) {}
                }
            }
        }

        compose.onNodeWithText(ctx.getString(R.string.content_linux_desktop_hint)).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.storage_uninstall)).assertIsEnabled().performClick()
        compose.onNodeWithText(ctx.getString(R.string.desktop_uninstall_title)).assertExists()
        assertEquals(0, removed.get())

        compose.onNodeWithText(ctx.getString(R.string.common_cancel)).performClick()
        compose.onNodeWithText(ctx.getString(R.string.desktop_uninstall_title)).assertDoesNotExist()
        assertEquals(0, removed.get())

        compose.onNodeWithText(ctx.getString(R.string.storage_uninstall)).performClick()
        compose.onAllNodesWithText(ctx.getString(R.string.storage_uninstall)).onLast().performClick()
        assertEquals(1, removed.get())
    }

    @Test fun desktopRowHidesWhenDesktopIsAbsent() {
        val ctx = RuntimeEnvironment.getApplication()
        compose.setContent {
            DroidDeckTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DesktopView(report(desktopPresent = false, desktopBytes = 0L), state(desktopPresent = false), actions()) {}
                }
            }
        }

        compose.onNodeWithText(ctx.getString(R.string.content_linux_desktop_hint)).assertDoesNotExist()
        compose.onNodeWithText(ctx.getString(R.string.storage_desktop_none)).assertExists()
    }

    @Test fun desktopRowDisablesUninstallAndShowsProgressWhileBusy() {
        val ctx = RuntimeEnvironment.getApplication()
        val stage = ctx.getString(R.string.desktop_removing)
        compose.setContent {
            DroidDeckTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DesktopView(report(), state(busy = true, stage = stage, percent = 45, runtimeActionsBlocked = false), actions()) {}
                }
            }
        }

        compose.onNodeWithText(ctx.getString(R.string.setup_runtime_progress, stage, 45)).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.storage_uninstall)).assertIsNotEnabled()
    }

    @Test fun desktopRowDisablesUninstallWhileRuntimeActionsBlocked() {
        val ctx = RuntimeEnvironment.getApplication()
        compose.setContent {
            DroidDeckTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DesktopView(report(), state(busy = false, runtimeActionsBlocked = true), actions()) {}
                }
            }
        }

        compose.onNodeWithText(ctx.getString(R.string.storage_uninstall)).assertIsNotEnabled()
    }

    @Test fun overviewShowsDesktopSizeAndRefreshesWhenRemovalFinishes() {
        val ctx = RuntimeEnvironment.getApplication()
        val scans = AtomicInteger(0)
        val initial = report()
        val after = report(desktopPresent = false, desktopBytes = 0L)
        StorageState.setTestSnapshot(report = initial, saved = StorageSummary.of(initial))
        StorageState.scanner = {
            if (scans.incrementAndGet() == 1) initial else after
        }
        var currentState by mutableStateOf(state(busy = true, stage = ctx.getString(R.string.desktop_removing)))

        compose.setContent {
            DroidDeckTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    StoragePanel(currentState, actions())
                }
            }
        }

        fun await(condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < deadline && !condition()) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.waitForIdle()
                Thread.sleep(10)
            }
            shadowOf(Looper.getMainLooper()).idle()
            compose.waitForIdle()
        }

        await { scans.get() >= 1 && !StorageState.scanning }
        compose.onAllNodesWithText(ctx.getString(R.string.rail_desktop)).onLast().performScrollTo().assertExists()
        compose.onAllNodesWithText(ctx.getString(R.string.content_linux_desktop), substring = true).onFirst().assertExists()

        val scansBefore = scans.get()
        currentState = state(desktopPresent = false, busy = false)
        await { scans.get() > scansBefore && StorageState.report === after && !StorageState.scanning }
        assertTrue(scans.get() > scansBefore)
        assertEquals(after, StorageState.report)
        assertTrue(compose.onAllNodesWithText(ctx.getString(R.string.content_linux_desktop), substring = true).fetchSemanticsNodes().isEmpty())
    }
}
