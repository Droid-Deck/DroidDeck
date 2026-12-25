package com.droiddeck.launcher.files

import android.view.KeyEvent
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import com.droiddeck.launcher.R
import com.droiddeck.launcher.ui.LocalPalette
import com.droiddeck.launcher.ui.qrBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal fun ShareDialog(dir: File, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val session by LanShare.session.collectAsState()
    var failed by remember { mutableStateOf(false) }
    val now = session
    OutlinedAlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (now == null) stringResource(R.string.fx_share) else stringResource(R.string.fx_share_on, now.root.name), fontSize = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            if (now == null) Text(if (failed) stringResource(R.string.fx_share_no_network) else stringResource(R.string.fx_share_text, dir.name))
            else Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(remember(now.address) { qrBitmap(now.address) }, null, Modifier.size(120.dp), filterQuality = FilterQuality.None)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(now.address, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.fx_share_pin) + "  " + now.pin, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.testTag("files-share-pin"))
                }
            }
        },
        confirmButton = {
            if (now == null) DialogButton(stringResource(R.string.fx_share_start)) { scope.launch { failed = !withContext(Dispatchers.IO) { LanShare.start(context, dir) } } }
            else DialogButton(stringResource(R.string.fx_share_stop)) { LanShare.stop(); onClose() }
        },
        dismissButton = { DialogButton(stringResource(R.string.common_close), onClick = onClose) },
    )
}

/** Sharing stays in sight for as long as it is on. */
@Composable
internal fun ShareStrip(onOpen: (File) -> Unit) {
    val session by LanShare.session.collectAsState()
    val now = session ?: return
    Bar(Modifier.testTag("files-sharing").clickable(role = Role.Button) { onOpen(now.root) }) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Filled.Wifi, null, tint = LocalPalette.current.good, modifier = Modifier.size(18.dp))
            Text(stringResource(R.string.fx_share_on, now.root.name) + " · " + now.address, color = MaterialTheme.colorScheme.onBackground, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** The lower screen's window hands Back to the explorer through here. */
internal object SessionFilesBack {
    var dispatcher: OnBackPressedDispatcher? = null

    /** False when the explorer has nowhere to go back to. */
    fun take(event: KeyEvent): Boolean {
        val open = dispatcher?.takeIf { it.hasEnabledCallbacks() } ?: return false
        if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) open.onBackPressed()
        return true
    }
}

/** The explorer on the lower screen while a game or the desktop runs above. */
@Composable
internal fun SessionFilesPanel() {
    val context = LocalContext.current
    val state = remember { ExplorerState.shared(context) }
    val life = LocalLifecycleOwner.current
    // This window has no activity behind it to send Back through.
    val back = remember(life) {
        object : OnBackPressedDispatcherOwner {
            override val onBackPressedDispatcher = OnBackPressedDispatcher(null)
            override val lifecycle: Lifecycle get() = life.lifecycle
        }
    }
    DisposableEffect(back) {
        SessionFilesBack.dispatcher = back.onBackPressedDispatcher
        onDispose { if (SessionFilesBack.dispatcher === back.onBackPressedDispatcher) SessionFilesBack.dispatcher = null }
    }
    CompositionLocalProvider(LocalOnBackPressedDispatcherOwner provides back) { ExplorerScreen(state, inTab = true) }
}
