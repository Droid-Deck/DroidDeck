package com.droiddeck.launcher.files

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.R
import com.droiddeck.launcher.ui.HeaderIconButton
import java.io.File

/** The Files tab. */
@Composable
internal fun FilesPage(onAddGame: (File) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val state = remember { ExplorerState.shared(context) }
    DisposableEffect(state, onAddGame) {
        state.onAddGame = onAddGame
        onDispose { if (state.onAddGame === onAddGame) state.onAddGame = state.handOff }
    }
    ExplorerScreen(state, modifier, inTab = true)
}

/** The second pane on the other screen. False when the person has turned it off there. */
@Composable
internal fun FilesPanel(onTiles: () -> Unit): Boolean {
    val context = LocalContext.current
    val state = remember { ExplorerState.shared(context) }
    if (!state.secondWanted) return false
    DisposableEffect(state) {
        state.secondScreen(true)
        onDispose { state.secondScreen(false) }
    }
    val side = state.sides[1]
    val tab = side.tab
    val sections = placeSections(state, tab)
    var places by remember { mutableStateOf(false) }
    val button = Modifier.size(48.dp)
    Column(Modifier.fillMaxSize().onPreviewKeyEvent { state.active = 1; false }
        .pointerInput(state) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial); state.active = 1 } }
        .padding(8.dp).testTag("files-second")) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            HeaderIconButton(stringResource(R.string.rail_more), Icons.Filled.Apps, "second-tiles", button, onClick = onTiles)
            Box {
                HeaderIconButton(stringResource(R.string.fm_rail_storage), Icons.Filled.Menu, "second-places", button) { state.active = 1; places = true }
                if (places) PlacesMenu(sections) { places = false }
            }
            HeaderIconButton(stringResource(R.string.fm_up_one_level), Icons.Filled.ArrowUpward, "second-up", button, Place.parent(tab.place, tab.root) != null) { state.active = 1; state.up() }
            Crumbs(state, tab, false, Modifier.weight(1f))
            HeaderIconButton(stringResource(R.string.fx_swap_panes), Icons.Filled.SwapVert, "second-swap", button) { state.swapSides() }
        }
        PaneFrame(state, side, crumbs = false, Modifier.weight(1f).fillMaxWidth())
        SelectionBar(state, tab)
        ClipBar(state, tab)
    }
    return true
}

/** Carries a program chosen in the stand-alone explorer to the launcher, inside this process only. */
internal object GameHandoff {
    @Volatile private var waiting: File? = null

    fun send(context: Context, file: File) {
        waiting = file
        context.startActivity(Intent(context, FrontEndActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    fun take(): File? = waiting.also { waiting = null }
}
