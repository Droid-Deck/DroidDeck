package com.droiddeck.launcher.gameport.feature.game

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/game/app/gameport/feature/game/ControllerCommunityGroup.kt

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.HelpOutline
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.gameport.core.designsystem.BackdropDialog
import com.droiddeck.launcher.gameport.core.designsystem.DangerTextButton
import com.droiddeck.launcher.gameport.core.designsystem.GlassButton
import com.droiddeck.launcher.gameport.core.designsystem.GlassIconButton
import com.droiddeck.launcher.gameport.core.designsystem.glass
import com.droiddeck.launcher.gameport.core.model.ControlRef
import com.droiddeck.launcher.gameport.core.model.ControllerAnswer
import com.droiddeck.launcher.gameport.core.model.ControllerMapping

/** The window of the vote: the question, the three answers (the one given is marked), and the note that the last answer counts. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VoteDialog(page: ControllerFeedbackPage, enabled: Boolean, onDismiss: () -> Unit) {
    BackdropDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.gp_controllers_vote_question)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.gp_controllers_vote_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ControllerAnswer.entries.forEach { answer -> AnswerButton(answer, selected = page.answer == answer, enabled = enabled) { page.onAnswer(answer); onDismiss() } }
                }
            }
        },
        confirmButton = {},
        dismissButton = { DangerTextButton(onClick = onDismiss) { Text(stringResource(R.string.gp_game_settings_cancel)) } },
    )
}

/** The button that opens the vote, labelled "Vote" or "Change vote" once an answer exists. */
@Composable
private fun VoteButton(page: ControllerFeedbackPage, enabled: Boolean, onClick: () -> Unit) {
    // The one action of the card is the one filled button of the page.
    androidx.compose.material3.Button(
        onClick = onClick,
        enabled = enabled,
        colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = Color.White.copy(alpha = 0.92f), contentColor = Color(0xFF14192A)),
    ) {
        Icon(Icons.Filled.ThumbUp, contentDescription = null, modifier = Modifier.padding(end = 8.dp).size(18.dp))
        Text(stringResource(if (page.answer == null) R.string.gp_controllers_vote else R.string.gp_controllers_vote_change), maxLines = 1)
    }
}

/** The state of the vote, in a line: the answer given, or that there is none for the current mapping. */
@Composable
private fun VoteState(page: ControllerFeedbackPage) {
    val answer = page.answer
    if (answer == null) Text(stringResource(R.string.gp_controllers_vote_none), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(Icons.Filled.Check, contentDescription = null, tint = answer.tint(), modifier = Modifier.size(16.dp))
        Text(stringResource(R.string.gp_controllers_vote_given, answer.label()), style = MaterialTheme.typography.bodySmall)
    }
}

/** One "Community" group, the explanation, the vote button and its state, then the mappings players say work. */
@Composable
internal fun CommunityGroup(mapping: ControllerMapping, page: ControllerFeedbackPage, currentText: String, onApply: (Map<ControlRef, List<ControlRef>>) -> Unit) {
    var voting by rememberSaveable { mutableStateOf(false) }
    if (voting) VoteDialog(page, enabled = currentText.isNotEmpty()) { voting = false }
    Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(16.dp)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Filled.Groups, contentDescription = null, tint = com.droiddeck.launcher.gameport.core.designsystem.KindBlue, modifier = Modifier.size(22.dp))
            Text(stringResource(R.string.gp_controllers_community_title), style = MaterialTheme.typography.titleMedium)
        }
        Text(stringResource(R.string.gp_controllers_community_intro), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            VoteButton(page, currentText.isNotEmpty()) { voting = true }
            VoteState(page)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
        if (page.community.isEmpty()) Text(stringResource(R.string.gp_controllers_community_empty), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        page.community.forEach { received -> CommunityRow(mapping, received, isCurrent = received.mapping == currentText, onApply = onApply) }
    }
}
