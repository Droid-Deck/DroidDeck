package com.droiddeck.launcher.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.droiddeck.launcher.R
import com.droiddeck.launcher.input.*
import com.droiddeck.launcher.session.SessionPrefs

/** The library as it is saved now, re-read whenever something else saves it. */
@Composable
internal fun rememberInputLibrary(): State<InputLibrary> {
    val context = LocalContext.current
    val library = remember { mutableStateOf(InputLibraries.read(context)) }
    DisposableEffect(context) {
        val preferences = context.getSharedPreferences("input-profiles", Context.MODE_PRIVATE)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == "library") library.value = InputLibraries.read(context) }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return library
}

/** A profile's name as players see it: the two built-in profiles keep their stored names in data but read as the standard ones. */
internal fun profileLabel(context: Context, profile: SavedInputProfile): String = when {
    profile.id == InputProfile.GAME && profile.name == "Game" -> context.getString(R.string.flow_profile_game)
    profile.id == InputProfile.DESKTOP && profile.name == "Desktop" -> context.getString(R.string.flow_profile_desktop)
    else -> profile.name
}

/** The session menu's Controls section: which profile applies, whether changes are for this game, and the two editors. */
@Composable
internal fun DrawerControlsGroup(host: MenuHost, a: DrawerActions, track: (String) -> Modifier) {
    val context = LocalContext.current
    val library by rememberInputLibrary()
    var forAll by remember { mutableStateOf(com.droiddeck.launcher.session.SessionState.inputForAllGames) }
    var failure by remember { mutableStateOf<String?>(null) }
    var clearing by remember { mutableStateOf<Pair<String, String>?>(null) }
    val game = a.inputGame
    val gameScope = game != null && !forAll
    fun update(role: InputRole? = null, change: (InputLibrary) -> InputLibrary) {
        runCatching { InputLibraries.update(context, change) }.onSuccess { a.onInputSelection(role) }
            .onFailure { failure = it.message ?: context.getString(R.string.input_save_failed) }
    }
    val gameKey = game?.first
    val scopeKey = gameKey.takeIf { gameScope }
    val active = library.profile(library.activeId(a.desktop, scopeKey))
    val changes = scopeKey?.let { library.gameChanges(a.desktop, it) } ?: 0
    val own = gameKey?.let { library.games[it] }
    val named = library.profiles.map { it.id to profileLabel(context, it) }
    val mixedId = quickMixedChoiceId(library)
    val sharedMixed = library.selection(a.desktop).parts.isNotEmpty()
    val activeLabel = profileLabel(context, active)
    val sharedLabel = profileLabel(context, library.profile(library.activeId(a.desktop)))
    val sharedSummary = if (sharedMixed) stringResource(R.string.input_quick_mixed, sharedLabel) else sharedLabel
    // The per-game choice follows or pins a whole profile; the live mix belongs to shared defaults.
    val profiles = if (gameScope) listOf(InputProfiles.AUTO to stringResource(R.string.flow_shared_defaults_of, sharedSummary)) + named
        else listOf(InputProfiles.AUTO to stringResource(R.string.flow_default_profile, profileLabel(context, library.profile(library.defaultId(a.desktop))))) +
            named + if (sharedMixed) listOf(mixedId to sharedSummary) else emptyList()
    val selected = if (gameScope) own?.profile ?: InputProfiles.AUTO else if (sharedMixed) mixedId else library.selection(a.desktop).profile
    val detail = listOfNotNull(if (gameScope && own?.profile != null) activeLabel else sharedSummary,
        if (changes > 0 && game != null) stringResource(R.string.flow_game_changes, changes) else null).joinToString(" · ")
    SettingsGroup(stringResource(R.string.flow_controls), key = "controller-input", detail = detail) {
        if (game != null) ChoiceRow(host, "input-scope", stringResource(R.string.flow_apply_to), null,
            listOf(false to game.second, true to stringResource(R.string.flow_shared_defaults)), forAll, chipModifier = track("input-scope")) {
            forAll = it; com.droiddeck.launcher.session.SessionState.inputForAllGames = it
        }
        ChoiceRow(host, "input-profile", stringResource(R.string.input_profile), null, profiles, selected, chipModifier = track("input-profile")) { id ->
            if (gameScope && game != null) update { it.withGameProfile(game.first, game.second, id.takeUnless { it == InputProfiles.AUTO }) }
            else if (id != mixedId) update { it.selectProfile(a.desktop, id) }
        }
        if (!gameScope) SharedInputRoleMix(host, a.desktop, library, track, ::update)
        val physical = if (gameScope && gameKey != null && own?.parts?.containsKey(InputRole.PHYSICAL) == true)
            stringResource(R.string.flow_game_changes, library.gameChanges(a.desktop, gameKey, InputRole.PHYSICAL))
            else profileLabel(context, active)
        ActionRow(stringResource(R.string.flow_buttons), physical, stringResource(R.string.flow_remap), a.onEditButtons,
            modifier = track("input-buttons").testTag("input-edit-buttons"))
        a.onEditLayout?.let { edit ->
            val layoutName = if (a.oscMode == SessionPrefs.OSC_STEAM_TOUCH && a.steam) stringResource(R.string.osc_steam_layout)
                else library.activeLayout(a.desktop, InputRole.PRIMARY, scopeKey)?.name?.let { name ->
                    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
                    name + " · " + stringResource(if (configuration.screenHeightDp > configuration.screenWidthDp) R.string.flow_portrait else R.string.flow_landscape)
                }
            ActionRow(stringResource(R.string.flow_layout), layoutName, stringResource(R.string.touch_edit_layout), edit,
                modifier = track("input-layout").testTag("input-edit-layout"))
        }
        if (gameKey != null && own != null) ActionRow(stringResource(R.string.flow_clear_overrides), stringResource(R.string.flow_clear_overrides_hint, game.second),
            stringResource(R.string.common_restore), { clearing = gameKey to game.second }, modifier = track("input-game-reset").testTag("input-game-reset"))
        ActionRow(stringResource(R.string.flow_all_settings), null, stringResource(R.string.ctrl_edit), a.onInputSettings,
            modifier = track("input-settings").testTag("input-profile-edit"))
    }
    clearing?.let { (key, name) -> AlertDialog(onDismissRequest = { clearing = null },
        title = { Text(stringResource(R.string.flow_clear_title, name)) },
        text = { Text(stringResource(R.string.flow_clear_body, name)) },
        confirmButton = { PadTextButton(onClick = { clearing = null; update { it.resetGame(key) } }, modifier = Modifier.testTag("input-game-reset-confirm")) {
            Text(stringResource(R.string.common_restore)) } },
        dismissButton = { PadTextButton(onClick = { clearing = null }) { Text(stringResource(R.string.common_cancel)) } }) }
    failure?.let { message -> AlertDialog(onDismissRequest = { failure = null }, title = { Text(stringResource(R.string.input_save_failed)) },
        text = { Text(message) }, confirmButton = { PadTextButton(onClick = { failure = null }) { Text(stringResource(R.string.common_ok)) } }) }
}
