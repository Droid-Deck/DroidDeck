package com.droiddeck.launcher.gameport.whatsnew

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): app/app/gameport/whatsnew/ExpansionNotice.kt

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.droiddeck.launcher.gameport.di.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.droiddeck.launcher.R
import com.droiddeck.launcher.gameport.core.designsystem.BackdropDialog
import com.droiddeck.launcher.gameport.core.install.GameInstallRepository
import com.droiddeck.launcher.gameport.core.model.AuthState
import com.droiddeck.launcher.gameport.core.settings.UserSettings
import com.droiddeck.launcher.gameport.core.steam.SteamAuthRepository
import com.droiddeck.launcher.gameport.core.steam.SteamLibraryRepository
import com.droiddeck.launcher.gameport.di.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/**
 * Tells the player, once, which installed games may be missing their large files (see [com.droiddeck.launcher.gameport.core.model.ExpansionCheck]). Players of a game that did not start
 * cannot always be reached to be told to reinstall it, so the app says it itself, and each game's page then keeps a notice with the repair button.
 */
@HiltViewModel
class ExpansionNoticeViewModel @Inject constructor(
    private val settings: UserSettings,
    auth: SteamAuthRepository,
    installer: GameInstallRepository,
    library: SteamLibraryRepository,
) : ViewModel() {
    /** The names of the games to tell about, or empty when there is nothing to say (or it was said). */
    val games: StateFlow<List<String>> = combine(auth.authState, settings.expansionNoticeSeen, installer.expansionMayBeMissing, library.observeLibrary()) { signedIn, seen, ids, loaded ->
        if (signedIn !is AuthState.SignedIn || seen) emptyList()
        else loaded.games.filter { it.appId in ids }.map { it.name }.sortedBy { it.lowercase() }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun onUnderstood() = settings.markExpansionNoticeSeen()
}

@Composable
fun ExpansionNoticeHost(viewModel: ExpansionNoticeViewModel = hiltViewModel()) {
    val games = viewModel.games.collectAsStateWithLifecycle().value
    if (games.isEmpty()) return
    BackdropDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.gp_expansion_notice_title)) },
        text = { Text(stringResource(R.string.gp_expansion_notice_text, games.joinToString("\n") { "• $it" })) },
        confirmButton = { Button(onClick = viewModel::onUnderstood) { Text(stringResource(R.string.gp_expansion_notice_ok)) } },
    )
}
