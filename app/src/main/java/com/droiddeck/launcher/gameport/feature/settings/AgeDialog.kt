package com.droiddeck.launcher.gameport.feature.settings

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/settings/app/gameport/feature/settings/AgeDialog.kt

import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import com.droiddeck.launcher.gameport.di.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.droiddeck.launcher.gameport.core.designsystem.BackdropDialog
import com.droiddeck.launcher.gameport.core.model.AgePolicy
import com.droiddeck.launcher.gameport.core.settings.AgeStore
import com.droiddeck.launcher.gameport.di.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow

@HiltViewModel
class AgeViewModel @Inject constructor(private val store: AgeStore) : ViewModel() {
    val said: StateFlow<Boolean?> = store.said
    val canSeeAdult: StateFlow<Boolean> = store.canSeeAdult

    fun onAnswer(adult: Boolean) = store.answer(adult)
}

/** Asks once whether the player is an adult, as long as the question was not answered. The settings page has the switch to change the answer. */
@Composable
fun AgeAsk(viewModel: AgeViewModel = hiltViewModel()) {
    val said by viewModel.said.collectAsStateWithLifecycle()
    if (said != null) return
    BackdropDialog(
        // The question is answered, not closed.
        onDismissRequest = {},
        title = { Text(stringResource(R.string.gp_age_title)) },
        text = { Text(stringResource(R.string.gp_age_text, AgePolicy.ADULT_AGE)) },
        confirmButton = { Button(onClick = { viewModel.onAnswer(true) }) { Text(stringResource(R.string.gp_age_yes, AgePolicy.ADULT_AGE)) } },
        dismissButton = { OutlinedButton(onClick = { viewModel.onAnswer(false) }) { Text(stringResource(R.string.gp_age_no)) } },
    )
}
