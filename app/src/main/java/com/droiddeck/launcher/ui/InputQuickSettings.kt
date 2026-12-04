package com.droiddeck.launcher.ui

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.droiddeck.launcher.R
import com.droiddeck.launcher.input.*

/** The mode sheet's controls: which profile this mode uses, and the way into every controller setting. */
@Composable
internal fun InputQuickSettings(host: MenuHost, desktop: Boolean, onChanged: (InputRole?) -> Unit = {}, onEdit: () -> Unit = {}, track: (String) -> Modifier = { Modifier }) {
    val context = LocalContext.current
    val library by rememberInputLibrary()
    var failure by remember { mutableStateOf<String?>(null) }
    val fallback = profileLabel(context, library.profile(library.defaultId(desktop)))
    val choices = listOf(InputProfiles.AUTO to stringResource(R.string.flow_default_profile, fallback)) +
        library.profiles.map { it.id to profileLabel(context, it) }
    ChoiceRow(host, "input-profile", stringResource(R.string.input_profile), null, choices,
        library.selection(desktop).profile, chipModifier = track("input-profile")) { id ->
        runCatching { InputLibraries.update(context) { it.selectProfile(desktop, id) } }.onSuccess { onChanged(null) }
            .onFailure { failure = it.message ?: context.getString(R.string.input_save_failed) }
    }
    ActionRow(stringResource(R.string.flow_all_settings), null, stringResource(R.string.ctrl_edit), onEdit,
        modifier = track("input-settings").testTag("input-profile-edit"))
    failure?.let { message -> AlertDialog(onDismissRequest = { failure = null }, title = { Text(stringResource(R.string.input_save_failed)) },
        text = { Text(message) }, confirmButton = { PadTextButton(onClick = { failure = null }) { Text(stringResource(R.string.common_ok)) } }) }
}
