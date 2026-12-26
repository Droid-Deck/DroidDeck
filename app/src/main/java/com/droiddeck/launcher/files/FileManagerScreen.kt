package com.droiddeck.launcher.files

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import java.io.File

/** The explorer in a window of its own, to look around in or to pick a file or folder with. */
@Composable
fun FileManagerScreen(
    pickMode: Boolean = false,
    pickDirMode: Boolean = false,
    pickExtensions: List<String> = emptyList(),
    initialDir: File? = null,
    pickerTitle: String? = null,
    pickTypes: List<String> = emptyList(),
    pickAll: String? = null,
    onPickAll: (File, Boolean) -> Unit = { _, _ -> },
    pickForGames: Boolean = false,
    onPick: ((File) -> Unit)? = null,
    onExit: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope { Dispatchers.Main.immediate }
    val state = remember(initialDir, pickMode) {
        ExplorerState(context, scope, initialDir, if (pickMode) PickRequest(pickDirMode, pickExtensions, pickerTitle, pickTypes, pickAll, onPickAll, pickForGames) { onPick?.invoke(it) } else null)
    }
    if (!pickMode) state.onAddGame = { GameHandoff.send(context, it) }
    DisposableEffect(state) { onDispose { state.close() } }
    ExplorerScreen(state, Modifier, onExit = onExit)
}
