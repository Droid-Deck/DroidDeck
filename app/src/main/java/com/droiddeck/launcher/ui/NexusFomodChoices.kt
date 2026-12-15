package com.droiddeck.launcher.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.droiddeck.launcher.R
import com.droiddeck.launcher.nexus.NexusFomod
import com.droiddeck.launcher.nexus.NexusInstaller

/** The steps of a mod's installer, one at a time, each option a switch; Install places the files the picks name. */
@Composable
internal fun NexusFomodChoices(choice: NexusInstaller.Choice) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val session = choice.session
    val steps = session.fomod.steps
    var step by remember(choice) { mutableIntStateOf(session.first() ?: 0) }
    // The session is plain data; this counter makes a pick redraw the switches it affects.
    var picks by remember(choice) { mutableIntStateOf(0) }
    var preview by remember(choice, step) {
        mutableStateOf(steps[step].groups.flatMapIndexed { g, group ->
            group.options.filterIndexed { o, _ -> session.isPicked(step, g, o) }
        }.firstNotNullOfOrNull { it.image } ?: session.fomod.image)
    }
    val visible = steps.indices.filter { session.visible(it) }
    val next = (step + 1 until steps.size).firstOrNull { session.visible(it) }
    val back = session.previous(step)
    Column(Modifier.fillMaxWidth().padding(top = 8.dp).testTag("nexus-fomod"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(steps[step].name.ifBlank { choice.mod.modName }, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = colors.onBackground)
        Text(stringResource(R.string.nexus_fomod_step, visible.indexOf(step) + 1, visible.size, choice.mod.modName), fontSize = 13.sp,
            color = colors.onSurfaceVariant)
        choice.image(preview)?.let { file ->
            BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                Box(Modifier.width(if (maxWidth < 640.dp) maxWidth else 360.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp))
                    .background(colors.surface)) {
                    AsyncImage(model = file, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.matchParentSize())
                }
            }
        }
        // Read once per pick, so the switches update in place and the focused one keeps focus.
        val shown = remember(step, picks) {
            steps[step].groups.mapIndexed { g, group ->
                group.options.indices.map { o -> Shown(session.kind(step, g, o), session.isPicked(step, g, o), session.canChange(step, g, o)) }
            }
        }
        steps[step].groups.forEachIndexed { g, group ->
            SettingsGroup(group.name.ifBlank { steps[step].name }, detail = stringResource(ruleText(group.rule)), tag = "nexus-fomod-group-$g") {
                group.options.forEachIndexed { o, option ->
                    val now = shown[g][o]
                    val label = kindText(now.kind)?.let { stringResource(it) }
                    val about = option.description.let { if (it.length > 280) it.take(280).substringBeforeLast(' ') + " …" else it }
                    SettingsRow(option.name, listOfNotNull(label, about.ifBlank { null }).joinToString("\n").ifEmpty { null }) {
                        ToggleSwitch(now.picked, enabled = now.changeable, label = option.name,
                            modifier = Modifier.testTag("nexus-fomod-$g-$o")) { on ->
                            session.set(step, g, o, on)
                            picks++
                            option.image?.let { preview = it }
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            SecondaryButton(stringResource(R.string.common_cancel), compact = true, modifier = Modifier.testTag("nexus-fomod-cancel")) {
                NexusInstaller.dismissChoice()
            }
            if (back != null) SecondaryButton(stringResource(R.string.common_back), compact = true, modifier = Modifier.testTag("nexus-fomod-back")) {
                step = back
            }
            val ready = session.ready(step)
            if (next != null) PrimaryButton(stringResource(R.string.nexus_fomod_next), enabled = ready, compact = true,
                modifier = Modifier.testTag("nexus-fomod-next")) { session.next(step)?.let { step = it } }
            else PrimaryButton(stringResource(R.string.nexus_install), enabled = ready && NexusInstaller.busy == null, compact = true,
                modifier = Modifier.testTag("nexus-fomod-install")) { NexusInstaller.choose(context, choice) }
        }
    }
}

private class Shown(val kind: NexusFomod.Kind, val picked: Boolean, val changeable: Boolean)

private fun ruleText(rule: NexusFomod.Rule) = when (rule) {
    NexusFomod.Rule.EXACTLY_ONE -> R.string.nexus_fomod_pick_one
    NexusFomod.Rule.AT_MOST_ONE -> R.string.nexus_fomod_pick_one_or_none
    NexusFomod.Rule.AT_LEAST_ONE -> R.string.nexus_fomod_pick_some
    NexusFomod.Rule.ALL -> R.string.nexus_fomod_pick_all
    NexusFomod.Rule.ANY -> R.string.nexus_fomod_pick_any
}

private fun kindText(kind: NexusFomod.Kind) = when (kind) {
    NexusFomod.Kind.REQUIRED -> R.string.nexus_fomod_required
    NexusFomod.Kind.RECOMMENDED -> R.string.nexus_fomod_recommended
    NexusFomod.Kind.NOT_USABLE -> R.string.nexus_fomod_not_usable
    else -> null
}
