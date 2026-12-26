package com.droiddeck.launcher.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.SessionPrefs

internal const val SUSPEND_NEVER_CONFIRM_TAG = "suspend-never-confirm"

/** Never also keeps a game running after the power button turns the screen off, so choosing it asks first. */
@Composable
internal fun SuspendPolicyRow(
    host: MenuHost, label: String, hint: String?, choices: List<Pair<String, String>>, selected: String,
    note: String, steam: Boolean, chipModifier: Modifier = Modifier, onPick: (String) -> Unit,
) {
    var confirming by remember { mutableStateOf(false) }
    var buttonsFocused by remember { mutableStateOf(false) }
    val chipFocus = remember { FocusRequester() }
    val close = {
        confirming = false
        if (buttonsFocused) runCatching { chipFocus.requestFocus() }
    }
    val never = selected == SessionPrefs.SUSPEND_NEVER
    ChoiceRow(host, "suspend", label, hint, choices, selected, note = note, chipModifier = chipModifier.focusRequester(chipFocus)) { picked ->
        confirming = picked == SessionPrefs.SUSPEND_NEVER && !never
        if (!confirming && !(never && picked == SessionPrefs.SUSPEND_NEVER)) onPick(picked)
    }
    if (!confirming && !never) return
    val compact = LocalCompactSettings.current
    val pal = LocalPalette.current
    Column(Modifier.fillMaxWidth().padding(horizontal = if (compact) 10.dp else 14.dp, vertical = if (compact) 6.dp else 10.dp)) {
        Text(stringResource(R.string.mode_suspend_never_warning), fontSize = if (compact) 11.sp else 12.5.sp,
            color = AttentionAmber, modifier = Modifier.testTag("suspend-never-warning"))
        if (confirming) {
            if (steam) Text(stringResource(R.string.mode_suspend_never_downloads), fontSize = if (compact) 11.sp else 12.5.sp,
                color = pal.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
            Row(Modifier.padding(top = 8.dp).onFocusChanged { buttonsFocused = it.hasFocus },
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SecondaryButton(stringResource(R.string.mode_suspend_never_confirm), compact = true,
                    modifier = Modifier.testTag(SUSPEND_NEVER_CONFIRM_TAG)) {
                    close()
                    onPick(SessionPrefs.SUSPEND_NEVER)
                }
                SecondaryButton(stringResource(R.string.common_cancel), compact = true,
                    modifier = Modifier.testTag("suspend-never-cancel")) { close() }
            }
        }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
}

@Composable
internal fun AdaptiveSuspendRows(
    host: MenuHost, snapshotsOn: Boolean, delaySeconds: Int, lowMemory: Boolean,
    onDelay: (Int) -> Unit, onLowMemory: (Boolean) -> Unit, track: (String) -> Modifier = { Modifier },
) {
    ChoiceRow(
        host, "adaptive-suspend", stringResource(R.string.mode_hibernate),
        stringResource(if (snapshotsOn) R.string.mode_hibernate_hint else R.string.mode_hibernate_requires_states),
        SessionPrefs.adaptiveSuspendDelays.map { seconds ->
            seconds to if (seconds == 0) stringResource(R.string.widgets_off)
                else stringResource(R.string.mode_hibernate_minutes, seconds / 60)
        },
        delaySeconds, enabled = snapshotsOn, note = stringResource(R.string.mode_hibernate_note),
        chipModifier = track("adaptive-suspend"), onPick = onDelay,
    )
    if (snapshotsOn && delaySeconds > 0) ToggleRow(
        host, "adaptive-low-memory", stringResource(R.string.mode_hibernate_low_memory),
        stringResource(R.string.mode_hibernate_low_memory_hint), lowMemory,
        chipModifier = track("adaptive-low-memory"), onChange = onLowMemory,
    )
}
