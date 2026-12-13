package com.droiddeck.launcher.gameport.feature.game

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/game/app/gameport/feature/game/NewFeaturesDialog.kt

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.gameport.core.designsystem.BackdropDialog
import com.droiddeck.launcher.gameport.core.designsystem.GlassButton
import com.droiddeck.launcher.gameport.core.designsystem.KindBlue
import com.droiddeck.launcher.gameport.core.designsystem.infoGlass
import com.droiddeck.launcher.gameport.core.designsystem.glass
import com.droiddeck.launcher.gameport.core.model.ControlRef
import com.droiddeck.launcher.gameport.core.model.Hand
import com.droiddeck.launcher.gameport.core.settings.EyeSides
import com.droiddeck.launcher.gameport.core.designsystem.dialogMaxHeight
import com.droiddeck.launcher.gameport.core.settings.FeaturePage


/**
 * The window of the new pages: one page for the performance settings, one for the controllers, each with a drawing of what it looks like and short coloured lines. It is shown after
 * the news is validated, and found again in Settings > Help, so nobody passes by without seeing them.
 */
@Composable
fun NewFeaturesDialog(start: FeaturePage = FeaturePage.PERFORMANCE, onClose: () -> Unit) {
    var index by rememberSaveable { mutableIntStateOf(start.ordinal) }
    val page = FeaturePage.entries[index]
    val last = index == FeaturePage.entries.lastIndex
    BackdropDialog(
        onDismissRequest = onClose,
        maxHeight = dialogMaxHeight(),
        maxWidth = 620.dp,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(40.dp).clip(CircleShape).background(page.accent().copy(alpha = 0.2f)), contentAlignment = Alignment.Center) {
                    Icon(page.icon(), contentDescription = null, tint = page.accent(), modifier = Modifier.size(24.dp))
                }
                Text(stringResource(page.title()))
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(stringResource(page.subtitle()), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                when (page) {
                    FeaturePage.PERFORMANCE -> PerformanceDrawing()
                    FeaturePage.CONTROLLERS -> ControllersDrawing()
                }
                page.lines().forEach { line -> FeatureLine(line.icon, line.colour, line.title, line.text) }
            }
        },
        pinned = {
            // The dots tell where the player is among the pages.
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                FeaturePage.entries.forEach { entry ->
                    val on = entry == page
                    Box(Modifier.padding(horizontal = 4.dp).size(if (on) 10.dp else 8.dp).clip(CircleShape).background(if (on) entry.accent() else Color.White.copy(alpha = 0.3f)))
                }
            }
        },
        confirmButton = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (index > 0) GlassButton(onClick = { index -= 1 }, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Filled.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.gp_features_previous), maxLines = 1)
                }
                GlassButton(onClick = { if (last) onClose() else index += 1 }, modifier = Modifier.weight(1f)) {
                    Icon(if (last) Icons.Filled.Check else Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(if (last) R.string.gp_features_done else R.string.gp_features_next), maxLines = 1)
                }
            }
        },
    )
}

private class FeatureLineData(val icon: ImageVector, val colour: Color, val title: Int, val text: Int)

private fun FeaturePage.accent(): Color = when (this) { FeaturePage.PERFORMANCE -> KindBlue; FeaturePage.CONTROLLERS -> KindBlue }
private fun FeaturePage.icon(): ImageVector = when (this) { FeaturePage.PERFORMANCE -> Icons.Filled.Speed; FeaturePage.CONTROLLERS -> Icons.Filled.SportsEsports }
private fun FeaturePage.title(): Int = when (this) { FeaturePage.PERFORMANCE -> R.string.gp_features_perf_title; FeaturePage.CONTROLLERS -> R.string.gp_features_pad_title }
private fun FeaturePage.subtitle(): Int = when (this) { FeaturePage.PERFORMANCE -> R.string.gp_features_perf_subtitle; FeaturePage.CONTROLLERS -> R.string.gp_features_pad_subtitle }

private fun FeaturePage.lines(): List<FeatureLineData> = when (this) {
    FeaturePage.PERFORMANCE -> listOf(
        FeatureLineData(Icons.Filled.AspectRatio, KindBlue, R.string.gp_features_perf_size_title, R.string.gp_features_perf_size_text),
        FeatureLineData(Icons.Filled.Speed, KindBlue, R.string.gp_features_perf_levels_title, R.string.gp_features_perf_levels_text),
        FeatureLineData(Icons.Filled.CleaningServices, KindBlue, R.string.gp_features_perf_cache_title, R.string.gp_features_perf_cache_text),
        FeatureLineData(Icons.Filled.Lightbulb, KindBlue, R.string.gp_features_perf_advice_title, R.string.gp_features_perf_advice_text),
    )
    FeaturePage.CONTROLLERS -> listOf(
        FeatureLineData(Icons.Filled.SportsEsports, KindBlue, R.string.gp_features_pad_origin_title, R.string.gp_features_pad_origin_text),
        FeatureLineData(Icons.Filled.Check, KindBlue, R.string.gp_features_pad_auto_title, R.string.gp_features_pad_auto_text),
        FeatureLineData(Icons.Filled.Visibility, KindBlue, R.string.gp_features_pad_table_title, R.string.gp_features_pad_table_text),
        FeatureLineData(Icons.Filled.Save, KindBlue, R.string.gp_features_pad_presets_title, R.string.gp_features_pad_presets_text),
        FeatureLineData(Icons.AutoMirrored.Filled.Undo, KindBlue, R.string.gp_features_pad_undo_title, R.string.gp_features_pad_undo_text),
        FeatureLineData(Icons.Filled.Groups, KindBlue, R.string.gp_features_pad_community_title, R.string.gp_features_pad_community_text),
    )
}

/** One coloured line: the round icon, a bold title, and one short sentence. */
@Composable
private fun FeatureLine(icon: ImageVector, colour: Color, title: Int, text: Int) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(colour.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = colour, modifier = Modifier.size(20.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleSmall, color = colour)
            Text(stringResource(text), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** What the Performance page looks like, with its real cards: the image size, then the frame rate. Only to look at: nothing is saved. */
@Composable
private fun PerformanceDrawing() {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ResolutionBox(percent = 150, eyeSides = EyeSides(1832, 1920, 1832, 1920), onChosen = {})
        ChoiceBox(
            title = stringResource(R.string.gp_gameperf_refresh),
            legend = stringResource(R.string.gp_gameperf_refresh_legend),
            labels = listOf(stringResource(R.string.gp_gameperf_refresh_game), "72 Hz", "90 Hz"),
            selected = 2,
            onSelect = {},
            accent = KindBlue,
            fitLabels = true,
            icon = Icons.Filled.Speed,
        )
    }
}

/** What the controller page looks like, with its real keys: why the keys differ from game to game, then the keys of a game, green when linked and orange when they go nowhere. */
@Composable
private fun ControllersDrawing() {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val shape = RoundedCornerShape(16.dp)
        Column(Modifier.fillMaxWidth().infoGlass(shape).padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Filled.SportsEsports, contentDescription = null, tint = KindBlue, modifier = Modifier.size(24.dp))
                Text(stringResource(R.string.gp_controllers_game_table_b_title), style = MaterialTheme.typography.titleMedium)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CompactKey(ControlRef(Hand.LEFT, "thumbstick"), listOf(ControlRef(Hand.LEFT, "thumbstick")))
                CompactKey(ControlRef(Hand.LEFT, "view"), listOf(ControlRef(Hand.LEFT, "y")))
                CompactKey(ControlRef(Hand.RIGHT, "a"), listOf(ControlRef(Hand.RIGHT, "a")))
                CompactKey(ControlRef(Hand.RIGHT, "trigger"), listOf(ControlRef(Hand.RIGHT, "trigger")))
                CompactKey(ControlRef(Hand.LEFT, "bumper"), emptyList())
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                KeyLegend(KEY_LINKED, stringResource(R.string.gp_controllers_game_table_linked))
                KeyLegend(KEY_UNLINKED, stringResource(R.string.gp_controllers_game_table_unlinked))
            }
        }
        Row(
            Modifier.fillMaxWidth().glass(shape).padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(Icons.Filled.Groups, contentDescription = null, tint = KindBlue, modifier = Modifier.size(22.dp))
            Text(stringResource(R.string.gp_controllers_community_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            GlassButton(onClick = {}) {
                Icon(Icons.Filled.ThumbUp, contentDescription = null, modifier = Modifier.padding(end = 8.dp).size(18.dp))
                Text(stringResource(R.string.gp_controllers_vote), maxLines = 1)
            }
        }
    }
}
