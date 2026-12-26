package com.droiddeck.launcher.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.droiddeck.launcher.R
import com.droiddeck.launcher.storage.Bucket
import com.droiddeck.launcher.storage.GameUsage
import com.droiddeck.launcher.storage.StorageReport
import com.droiddeck.launcher.storage.StorageState
import java.io.File
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w1280dp-h1000dp")
class StorageGameDataDedupViewTest {
    @get:Rule val compose = createRobolectricComposeRule()
    private val ctx get() = RuntimeEnvironment.getApplication()

    @Before fun resetBefore() {
        Steps.drop()
        StorageState.resetForTest()
    }

    @After fun resetAfter() {
        Steps.drop()
        StorageState.resetForTest()
    }

    private fun reportWithPrefixes(count: Int, prefixCount: Int = -1): StorageReport {
        val games = (1..count).map { i ->
            GameUsage(
                appId = 100 + i,
                name = "Game $i",
                art = null,
                library = "Internal",
                internal = true,
                lastPlayed = 0L,
                game = 100L * 1024 * 1024,
                prefix = 500L * 1024 * 1024,
                shaders = 0L,
                workshop = 0L,
                shaderDirs = emptyList(),
                prefixDir = File("/tmp/compatdata/${100 + i}"),
            )
        }
        return StorageReport(
            at = 1L,
            total = 64L * 1024 * 1024 * 1024,
            free = 32L * 1024 * 1024 * 1024,
            buckets = Bucket.entries.associateWith { 0L },
            prefixes = count * 500L * 1024 * 1024,
            shaders = 0L,
            workshop = 0L,
            flatpak = 0L,
            games = games,
            tools = emptyList(),
            leftovers = emptyList(),
            logs = emptyList(),
            logBytes = 0L,
            components = emptyList(),
            flatpakApps = emptyList(),
            flatpakRuntimes = 0L,
            kept = emptyList(),
            leftoversChecked = true,
            prefixCount = prefixCount,
        )
    }

    @Test fun dedupCardAppearsWithTwoOrMorePrefixesAndOpensConfirmation() {
        val report = reportWithPrefixes(3)
        compose.setContent {
            DroidDeckTheme {
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        GameDataView(report, sessionRunning = false, onCleanUp = {}, onBack = {})
                    }
                    StepsLayer(Offset.Zero)
                }
            }
        }
        compose.onNodeWithText(ctx.getString(R.string.storage_prefix_dedup_title)).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.storage_prefix_dedup_detail, 3)).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.storage_prefix_dedup_action)).assertIsEnabled().performScrollTo().performClick()
        compose.onNodeWithText(ctx.getString(R.string.storage_prefix_dedup_confirm, 3)).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.common_cancel)).performClick()
        assertFalse(StorageState.cleaning)
    }

    @Test fun dedupCardIsHiddenWithFewerThanTwoPrefixes() {
        val report = reportWithPrefixes(1)
        compose.setContent {
            DroidDeckTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    GameDataView(report, sessionRunning = false, onCleanUp = {}, onBack = {})
                }
            }
        }
        compose.onNodeWithText(ctx.getString(R.string.storage_prefix_dedup_title)).assertDoesNotExist()
    }

    @Test fun dedupActionIsDisabledWhileASessionIsRunning() {
        val report = reportWithPrefixes(2)
        compose.setContent {
            DroidDeckTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    GameDataView(report, sessionRunning = true, onCleanUp = {}, onBack = {})
                }
            }
        }
        compose.onNodeWithText(ctx.getString(R.string.storage_prefix_dedup_action)).assertIsNotEnabled()
    }

    @Test fun dedupCardUsesScannedPrefixCountWhenReportRowsHaveFewerPrefixes() {
        val report = reportWithPrefixes(count = 1, prefixCount = 2)
        compose.setContent {
            DroidDeckTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    GameDataView(report, sessionRunning = false, onCleanUp = {}, onBack = {})
                }
            }
        }
        compose.onNodeWithText(ctx.getString(R.string.storage_prefix_dedup_title)).assertExists()
        compose.onNodeWithText(ctx.getString(R.string.storage_prefix_dedup_detail, 2)).assertExists()
    }
}
