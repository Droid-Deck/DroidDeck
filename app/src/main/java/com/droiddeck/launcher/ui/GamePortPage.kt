package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.droiddeck.launcher.gameport.GamePortGraph
import com.droiddeck.launcher.gameport.GamePortStartup
import com.droiddeck.launcher.gameport.app.GamePortApp
import com.droiddeck.launcher.gameport.core.designsystem.GamePortTheme

internal const val GAMEPORT_TAB = "gameport"

// GamePort's own screens, ported, in DroidDeck's tab: library, store, game pages, saves, downloads and settings.
@Composable
internal fun GamePortPage(s: FrontEndState, a: FrontEndActions, modifier: Modifier) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { GamePortStartup.markUsed(ctx) }
    val display by GamePortGraph.userSettings.display.collectAsState()
    Box(modifier) {
        GamePortTheme(accent = Color(display.accent), gradientStart = Color(display.gradientStart), gradientEnd = Color(display.gradientEnd)) {
            GamePortApp()
        }
    }
}
