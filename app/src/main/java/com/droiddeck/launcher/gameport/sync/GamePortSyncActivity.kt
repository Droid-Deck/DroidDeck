package com.droiddeck.launcher.gameport.sync

import android.os.Bundle
import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.AppUiPrefs
import com.droiddeck.launcher.gameport.GamePortGraph
import com.droiddeck.launcher.gameport.core.sync.PendingConflict
import com.droiddeck.launcher.gameport.core.sync.PlayDecisions
import com.droiddeck.launcher.gameport.core.sync.Side
import com.droiddeck.launcher.gameport.core.sync.SideSummary
import com.droiddeck.launcher.ui.DroidDeckTheme
import com.droiddeck.launcher.ui.PrimaryButton
import com.droiddeck.launcher.ui.SecondaryButton
import java.util.Date
import kotlinx.coroutines.flow.map

// In front of a launching GamePort game while its saves and Steam's disagree, or while another device plays with the account. The patched
// game's hook opens it by the name of GamePort's own screen (an alias in the manifest) and says which game with the "pkg" extra.
class GamePortSyncActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        GamePortGraph.init(this)
        val pkg = intent.getStringExtra("pkg").orEmpty()
        val coordinator = GamePortGraph.cloudSyncCoordinator
        val decisions = GamePortGraph.playDecisions
        setContent {
            DroidDeckTheme(appScale = AppUiPrefs.scale(this)) {
                val conflict by remember { coordinator.conflicts.map { it[pkg]?.takeIf { p -> p.choice == null && !p.deferred } } }.collectAsState(null)
                val play by remember { decisions.pending.map { it[pkg]?.takeIf { p -> p.choice == null } } }.collectAsState(null)
                var seen by remember { mutableStateOf(false) }
                LaunchedEffect(conflict, play) { if (conflict != null || play != null) seen = true else if (seen) finish() }
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.85f)), contentAlignment = Alignment.Center) {
                    Column(Modifier.padding(32.dp), verticalArrangement = Arrangement.spacedBy(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        play?.let {
                            Heading(stringResource(R.string.gameport_play_title))
                            Body(stringResource(R.string.gameport_play_body))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                PrimaryButton(stringResource(R.string.gameport_play_anyway), main = true) { decisions.resolve(pkg, PlayDecisions.Choice.PLAY) }
                                SecondaryButton(stringResource(R.string.gameport_play_kick)) { decisions.resolve(pkg, PlayDecisions.Choice.KICK) }
                                SecondaryButton(stringResource(R.string.gameport_play_quit)) { decisions.resolve(pkg, PlayDecisions.Choice.QUIT) }
                            }
                        } ?: conflict?.let { c ->
                            Heading(stringResource(R.string.gameport_conflict_title))
                            Body(c.gameName)
                            Body(stringResource(R.string.gameport_conflict_body))
                            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                Version(stringResource(R.string.gameport_conflict_device), c.local, Modifier.weight(1f))
                                Version(stringResource(R.string.gameport_conflict_cloud), c.cloud, Modifier.weight(1f))
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                PrimaryButton(stringResource(R.string.gameport_conflict_keep_device), main = true) { coordinator.resolve(pkg, Side.LOCAL) }
                                SecondaryButton(stringResource(R.string.gameport_conflict_use_cloud)) { coordinator.resolve(pkg, Side.CLOUD) }
                                SecondaryButton(stringResource(R.string.gameport_conflict_later)) { coordinator.defer(pkg) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Heading(text: String) = Text(text, fontSize = 22.sp, color = MaterialTheme.colorScheme.onBackground)

@Composable
private fun Body(text: String) = Text(text, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Version(title: String, summary: SideSummary, modifier: Modifier) {
    val context = LocalContext.current
    Column(modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface, RoundedCornerShape(12.dp)).padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, fontSize = 15.sp, color = MaterialTheme.colorScheme.onBackground)
        Body(stringResource(R.string.gameport_conflict_files, summary.fileCount, Formatter.formatFileSize(context, summary.totalBytes)))
        val date = Date(summary.newestMillis)
        Body(DateFormat.getMediumDateFormat(context).format(date) + " " + DateFormat.getTimeFormat(context).format(date))
    }
}
