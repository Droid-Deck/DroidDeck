package com.droiddeck.launcher.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.session.SessionPrefs
import java.io.File
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w960dp-h540dp-land-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LibraryMacFilterTest {
    @get:Rule val compose = createComposeRule()

    @After fun reset() {
        Steps.drop()
        LibraryView.source = LIBRARY_ALL
        LibraryView.macBuildOnly = false
    }

    @Test fun allGamesOffersTheMacFilter() = exercise(LIBRARY_ALL, "all")
    @Test @Config(qualifiers = "w411dp-h960dp-port-xhdpi")
    fun steamOffersTheMacFilterInPortrait() = exercise(Library.SOURCE_STEAM, "steam")

    private fun exercise(source: String, screenshot: String) {
        val context = RuntimeEnvironment.getApplication()
        SessionPrefs.setLibraryShowTitle(context, true)
        LibraryDisplay.load(context)
        File(context.filesDir, "steam-appinfo.json").writeText(
            """{"1562430":{"name":"DREDGE","mac":true},"440":{"name":"Team Fortress 2","mac":false}}"""
        )
        val games = listOf(Library.SteamGame(1562430, "DREDGE", null, "internal"), Library.SteamGame(440, "Team Fortress 2", null, "internal"))
        LibraryView.source = source
        compose.setContent { PreviewHost { FrontEndScreen(sampleState(games = games, navigate = "games"), sampleActions) } }
        compose.onNodeWithContentDescription("Filter · All").performClick()
        compose.onNodeWithText("Has a Mac build").assertExists()
        capture("$screenshot-menu")
        compose.onNodeWithText("Has a Mac build").performClick()
        compose.onNodeWithContentDescription("Filter · Has a Mac build").assertExists()
        compose.waitUntil(timeoutMillis = 10_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText("DREDGE")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Team Fortress 2").assertDoesNotExist()
        capture("$screenshot-filtered")
    }

    private fun capture(name: String) {
        compose.runOnIdle {
            val view = WindowInspector.getGlobalWindowViews().last()
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val out = File("build/preview-renders/mac-filter/$name.png")
            out.parentFile?.mkdirs()
            out.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }
}
