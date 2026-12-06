package com.droiddeck.launcher.ui

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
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
    val selection = library.selection(desktop)
    val mixedId = quickMixedChoiceId(library)
    val isMixed = selection.parts.isNotEmpty()
    val active = profileLabel(context, library.profile(library.activeId(desktop)))
    val choices = listOf(InputProfiles.AUTO to stringResource(R.string.flow_default_profile, fallback)) +
        library.profiles.map { it.id to profileLabel(context, it) } +
        if (isMixed) listOf(mixedId to stringResource(R.string.input_quick_mixed, active)) else emptyList()

    fun update(role: InputRole?, change: (InputLibrary) -> InputLibrary) {
        runCatching { InputLibraries.update(context, change) }.onSuccess { onChanged(role) }
            .onFailure { failure = it.message ?: context.getString(R.string.input_save_failed) }
    }

    ChoiceRow(host, "input-profile", stringResource(R.string.input_profile), null, choices,
        if (isMixed) mixedId else selection.profile, chipModifier = track("input-profile")) { id ->
        if (id != mixedId) update(null) { it.selectProfile(desktop, id) }
    }
    SharedInputRoleMix(host, desktop, library, track, ::update)
    ActionRow(stringResource(R.string.flow_all_settings), null, stringResource(R.string.ctrl_edit), onEdit,
        modifier = track("input-settings").testTag("input-profile-edit"))
    failure?.let { message -> AlertDialog(onDismissRequest = { failure = null }, title = { Text(stringResource(R.string.input_save_failed)) },
        text = { Text(message) }, confirmButton = { PadTextButton(onClick = { failure = null }) { Text(stringResource(R.string.common_ok)) } }) }
}

// This summary is not a selectable profile, even if an imported library uses the nominal ID.
internal fun quickMixedChoiceId(library: InputLibrary): String =
    generateSequence("mixed") { "_$it" }.first { candidate ->
        candidate != InputProfiles.AUTO && library.profiles.none { it.id == candidate }
    }

internal fun quickRoleChoices(library: InputLibrary, role: InputRole): List<Pair<String, String>> {
    val layoutIds = if (role == InputRole.PHYSICAL) emptySet() else library.sharedLayouts(role).map { it.id }.toSet()
    return library.bindings.filter { binding ->
        !library.isGameOwnedBindings(binding.id) && (if (role == InputRole.PHYSICAL) binding.physical
        else !binding.physical && binding.layoutId?.let { it in layoutIds } == true)
    }.map { it.id to it.name }
}

/** Mode-local combinations belong to shared defaults, not to a game's pinned profile. */
@Composable
internal fun SharedInputRoleMix(
    host: MenuHost,
    desktop: Boolean,
    library: InputLibrary,
    track: (String) -> Modifier,
    update: (InputRole?, (InputLibrary) -> InputLibrary) -> Unit,
    inWindow: Boolean = false,
) {
    var expanded by rememberSaveable(desktop) { mutableStateOf(false) }
    var naming by rememberSaveable(desktop) { mutableStateOf(false) }
    val mixed = library.selection(desktop).parts.isNotEmpty()
    ActionRow(stringResource(R.string.input_quick_mix_parts), null,
        stringResource(if (expanded) R.string.common_hide else R.string.common_show), { expanded = !expanded },
        modifier = track("input-profile-expand").testTag("input-profile-expand"))
    if (expanded) {
        for (role in InputRole.entries) {
            val tag = "input-part-${role.name}"
            ChoiceRow(host, tag, roleLabel(role), null, quickRoleChoices(library, role),
                library.activePart(desktop, role).bindings, chipModifier = track(tag)) { id ->
                update(role) { it.selectPart(desktop, role, id) }
            }
        }
        if (mixed && !(inWindow && naming)) ActionRow(stringResource(R.string.input_save_combination), null,
            stringResource(R.string.gesture_save_changes), { naming = true },
            modifier = track("input-save-combination").testTag("input-save-combination"))
        if (mixed && inWindow && naming) {
            var name by rememberSaveable { mutableStateOf("") }
            DrawerInputPrompt(
                title = stringResource(R.string.input_save_combination),
                button = stringResource(R.string.gesture_save_changes),
                onConfirm = { update(null) { it.saveSelection(desktop, name) }; naming = false },
                onCancel = { naming = false },
                enabled = name.isNotBlank(),
                confirmModifier = track("input-save-combination-confirm").testTag("input-save-combination-confirm"),
                cancelModifier = track("input-save-combination-cancel").testTag("input-save-combination-cancel"),
            ) {
                OutlinedTextField(name, { name = it.take(80) }, singleLine = true,
                    label = { Text(stringResource(R.string.input_name)) },
                    modifier = track("input-save-combination-name").testTag("input-save-combination-name"))
            }
        }
    }
    if (naming && !inWindow) {
        var name by rememberSaveable { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { naming = false },
            title = { Text(stringResource(R.string.input_save_combination)) },
            text = { OutlinedTextField(name, { name = it.take(80) }, singleLine = true,
                label = { Text(stringResource(R.string.input_name)) }) },
            confirmButton = { PadTextButton(enabled = name.isNotBlank(), onClick = {
                update(null) { it.saveSelection(desktop, name) }
                naming = false
            }) { Text(stringResource(R.string.gesture_save_changes)) } },
            dismissButton = { PadTextButton(onClick = { naming = false }) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
}
