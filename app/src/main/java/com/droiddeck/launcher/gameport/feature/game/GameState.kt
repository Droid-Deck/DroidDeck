package com.droiddeck.launcher.gameport.feature.game

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/game/app/gameport/feature/game/GameState.kt

import com.droiddeck.launcher.gameport.core.model.Library
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** The game stays "loading" while the library is still being scanned and it has not shown up yet. */
internal fun Flow<Library>.toGameState(appId: Int): Flow<GameUiState> = map { library ->
    // A game with no licence any more keeps its page while it is installed (see the view model), which only offers to uninstall it.
    val game = library.games.firstOrNull { it.appId == appId } ?: library.gone.firstOrNull { it.appId == appId }
    when {
        game != null -> GameUiState.Content(game)
        library.isScanning -> GameUiState.Loading
        else -> GameUiState.NotFound
    }
}
