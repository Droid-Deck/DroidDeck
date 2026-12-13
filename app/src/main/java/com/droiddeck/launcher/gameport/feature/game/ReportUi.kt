package com.droiddeck.launcher.gameport.feature.game

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/game/app/gameport/feature/game/ReportUi.kt

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import com.droiddeck.launcher.gameport.core.designsystem.BackdropDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.gameport.core.designsystem.GlassChip
import com.droiddeck.launcher.gameport.core.designsystem.SymptomPicker
import com.droiddeck.launcher.gameport.core.model.Symptom
import com.droiddeck.launcher.gameport.core.sync.ReportStatus
import com.droiddeck.launcher.gameport.core.sync.Suspicion

/** The longest description the field takes: what the report keeps (see ProblemReporter.MAX_DESCRIPTION). */
private const val MAX_DESCRIPTION_SHOWN = 2000

/** Where the problem report stands. */
internal sealed interface ReportProgress {
    data object Idle : ReportProgress

    data object Working : ReportProgress

    /** The report was made and handed to the sender; [status] is where it stands. */
    data class Done(val status: ReportStatus) : ReportProgress
}

/** What the game page needs to offer a problem report. */
internal class ReportActions(
    val suspicion: Suspicion?,
    val progress: ReportProgress,
    /** The description, what was ticked, the Discord name (empty for none), and whether the game's libraries go with the report. */
    val onSend: (String, Set<Symptom>, String, Boolean, Boolean) -> Unit,
    val onTicket: () -> Unit,
    val onDismissProblem: () -> Unit,
    val onResetProgress: () -> Unit,
    /** The Discord name given with an earlier report: it fills the field, so it is never asked again and can still be changed. */
    val discordName: String = "",
    /** A frame rate the device does not accept was taken off the game: the page says so, with the rates it accepts, until the note is closed. */
    val rateReset: com.droiddeck.launcher.gameport.core.model.RateReset? = null,
    val onDismissRateReset: () -> Unit = {},
    /** What the game's last run measured (null when it measured nothing), and the way to close the advice on the resolution it may lead to. */
    val lastRun: LastRun? = null,
    val onCloseResolutionAdvice: () -> Unit = {},
    /** The libraries that would go with the report (null while not known, or when the game is not installed). */
    val librariesPlan: suspend () -> com.droiddeck.launcher.gameport.core.model.LibraryChoice.Pick? = { null },
) {
    companion object {
        val None = ReportActions(null, ReportProgress.Idle, { _, _, _, _, _ -> }, {}, {}, {})
    }
}

@Composable
internal fun ReportDialog(gameName: String, report: ReportActions, onClose: () -> Unit) {
    var description by rememberSaveable { mutableStateOf("") }
    var codes by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val symptoms = Symptom.parse(codes)
    // The name is filled in from the last report, so it is never asked again; what is typed here replaces it when the report is sent.
    var discord by rememberSaveable(report.discordName) { mutableStateOf(report.discordName) }
    // The game's libraries can go in the same report; the project then needs a Discord name to talk about them.
    val plan by produceState<com.droiddeck.launcher.gameport.core.model.LibraryChoice.Pick?>(null) { value = report.librariesPlan() }
    var withLibraries by rememberSaveable { mutableStateOf(false) }
    // A report is not always a failure: a game that works can still send one (its controls, a detail). Said here, the answer stays "it works" instead of becoming "it did not work".
    var works by rememberSaveable { mutableStateOf(false) }
    val libraries = withLibraries && plan?.included?.isNotEmpty() == true
    val nameMissing = libraries && com.droiddeck.launcher.gameport.core.model.DiscordName.clean(discord).isEmpty()
    // Once the report has reached the project the window stays, so the Discord button can be reached: the close button ends it.
    val progress = report.progress
    val sent = progress is ReportProgress.Done && progress.status == ReportStatus.SENT
    BackdropDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.gp_report_title)) },
        text = {
            if (sent) Column(verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                com.droiddeck.launcher.gameport.core.designsystem.ReportSentMark()
                Text(stringResource(R.string.gp_report_sent_discord))
                com.droiddeck.launcher.gameport.core.designsystem.DiscordButton()
            } else Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.gp_report_message, gameName))
                // The long list of what the report holds is there on request, so the window is not a wall of text.
                var showContents by rememberSaveable { mutableStateOf(false) }
                com.droiddeck.launcher.gameport.core.designsystem.GlassChip(
                    label = stringResource(if (showContents) R.string.gp_report_contents_hide else R.string.gp_report_contents_show),
                    onClick = { showContents = !showContents },
                    leading = { Icon(Icons.Filled.Info, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    verticalPadding = 8.dp,
                )
                if (showContents) Text(stringResource(R.string.gp_report_contents), color = MaterialTheme.colorScheme.onSurfaceVariant)
                com.droiddeck.launcher.gameport.core.designsystem.GlassChip(
                    label = stringResource(if (works) R.string.gp_report_works_on else R.string.gp_report_works_off),
                    onClick = { works = !works },
                    leading = { Icon(if (works) Icons.Filled.CheckCircle else Icons.Filled.Info, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    verticalPadding = 8.dp,
                )
                SymptomPicker(selected = symptoms, onToggle = { symptom -> codes = Symptom.toggled(symptoms, symptom).map { it.code } })
                // Optional, and said to matter: the files show how the game ran, only the player knows what was seen.
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it.take(MAX_DESCRIPTION_SHOWN) },
                    label = { Text(stringResource(R.string.gp_report_description_label)) },
                    supportingText = { Text(stringResource(R.string.gp_report_description_why)) },
                    minLines = 2,
                    maxLines = 5,
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(20.dp),
                    colors = com.droiddeck.launcher.gameport.core.designsystem.glassTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                // Optional, and kept for the next time: the way for the project to talk to the player about their answers.
                com.droiddeck.launcher.gameport.core.designsystem.LibrariesTick(plan, withLibraries, onCheckedChange = { withLibraries = it })
                if (libraries) com.droiddeck.launcher.gameport.core.designsystem.DiscordNameField(discord, { discord = it }, label = R.string.gp_discord_name_label_required)
                else com.droiddeck.launcher.gameport.core.designsystem.DiscordNameField(discord, { discord = it })
            }
        },
        maxHeight = com.droiddeck.launcher.gameport.core.designsystem.dialogMaxHeight(),
        // The outcome and the two buttons stay in view whatever the height of the window: the form scrolls above them, so the button to send is never out of sight.
        pinned = if (sent) null else {
            {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    when (val progress = report.progress) {
                        ReportProgress.Idle -> Unit
                        ReportProgress.Working -> {
                            Text(stringResource(R.string.gp_report_working))
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                        is ReportProgress.Done -> {
                            ReportOutcome(progress.status)
                            // A report that did not go is the case where the Discord is the way left to be heard.
                            com.droiddeck.launcher.gameport.core.designsystem.DiscordButton()
                        }
                    }
                    // The two buttons share the width of the window.
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                        Button(onClick = { report.onSend(description, symptoms, discord, libraries, works) }, enabled = report.progress != ReportProgress.Working && !nameMissing, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.gp_report_send)) }
                        OutlinedButton(onClick = report.onTicket, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.gp_report_ticket)) }
                    }
                }
            }
        },
        confirmButton = { OutlinedButton(onClick = onClose) { Text(stringResource(R.string.gp_report_close)) } },
    )
}

/** What became of the report the player sent. */
@Composable
private fun ReportOutcome(status: ReportStatus) {
    val (text, error) = when (status) {
        ReportStatus.SENT -> R.string.gp_report_status_sent to false
        ReportStatus.WAITING -> R.string.gp_report_status_waiting to false
        ReportStatus.REFUSED, ReportStatus.OFF -> R.string.gp_report_status_refused to true
        ReportStatus.UNAVAILABLE -> R.string.gp_report_status_unavailable to true
    }
    if (error) Text(stringResource(text), color = MaterialTheme.colorScheme.error) else GlassChip(stringResource(text))
}
