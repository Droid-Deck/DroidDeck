package com.droiddeck.launcher.ui

import android.app.Activity
import android.content.Context
import android.os.Environment
import android.os.StatFs
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.files.FilePickerActivity
import com.droiddeck.launcher.files.InAppFilePicker
import com.droiddeck.launcher.files.StorageRoot
import com.droiddeck.launcher.files.StorageRoots
import java.io.File

internal enum class PickKind(val extensions: Set<String>) {
    EXE(setOf("exe")),
    IMAGE(setOf("png", "jpg", "jpeg", "webp", "ico")),
}

internal class PickVolume(val root: File, val label: String, val removable: Boolean) {
    val free: Long get() = runCatching { StatFs(root.path).availableBytes }.getOrDefault(0L)
}

internal fun pickVolumes(context: Context): List<PickVolume> =
    pickVolumes(Environment.getExternalStorageDirectory(), context.getString(R.string.games_internal), StorageRoots.list(context))

internal fun pickVolumes(internal: File, internalLabel: String, roots: List<StorageRoot>): List<PickVolume> {
    val internalPath = internal.absolutePath.trimEnd('/')
    fun overlapsInternal(path: String) = path == internalPath || path.startsWith("$internalPath/") || internalPath.startsWith("$path/")
    return listOf(PickVolume(internal, internalLabel, removable = false)) +
        roots.filter { it.readable && !overlapsInternal(it.dir.absolutePath.trimEnd('/')) }
            .map { PickVolume(it.dir, it.label, removable = true) }
            .distinctBy { it.root.absolutePath }
}

/** Chooses a program or picture in the explorer. */
@Composable
internal fun ExePickerDialog(
    title: String, kind: PickKind = PickKind.EXE, start: File? = null,
    onAddAll: ((File, Boolean) -> Unit)? = null, onPick: (File) -> Unit, onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val all = stringResource(R.string.games_add_all).takeIf { onAddAll != null }
    var opened by rememberSaveable { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data.takeIf { result.resultCode == Activity.RESULT_OK }
        InAppFilePicker.pickedFile(data)?.let(onPick)
        data?.getStringExtra(FilePickerActivity.EXTRA_SELECTED_FOLDER)?.let { onAddAll?.invoke(File(it), data.getBooleanExtra(FilePickerActivity.EXTRA_SHOW_HIDDEN, false)) }
        onDismiss()
    }
    LaunchedEffect(Unit) {
        if (opened) return@LaunchedEffect
        opened = true
        picker.launch(InAppFilePicker.buildIntent(context, kind.extensions.toList(), title, start?.path).putExtra(FilePickerActivity.EXTRA_ALL_LABEL, all).putExtra(FilePickerActivity.EXTRA_FOR_GAMES, true))
    }
}

@Composable
internal fun DialogTitleRow(title: String, onClose: () -> Unit, leading: (@Composable () -> Unit)? = null) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        leading?.invoke()
        Text(title, fontSize = 15.sp, color = MaterialTheme.colorScheme.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        SmallIconButton(Icons.Filled.Close, stringResource(R.string.common_close), tint = MaterialTheme.colorScheme.error, onClick = onClose)
    }
}

@Composable
internal fun SmallIconButton(icon: ImageVector, description: String, tint: androidx.compose.ui.graphics.Color, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(32.dp).clip(Shape12)
            .background(if (hot) tint.copy(alpha = 0.15f) else androidx.compose.ui.graphics.Color.Transparent)
            .glideBorder(hot, Shape12, tint)
            .hoverable(src).clickable(interactionSource = src, indication = LocalIndication.current, role = Role.Button, onClick = onClick)
            .controllerConfirm(onClick = onClick)
            .semantics { contentDescription = description },
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(18.dp))
    }
}

@Composable
internal fun ListRow(
    enabled: Boolean = true, accent: Boolean = false, tall: Boolean = false, focus: FocusRequester? = null,
    onClick: () -> Unit, content: @Composable androidx.compose.foundation.layout.RowScope.(hot: Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src) && enabled
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxWidth().then(if (focus != null) Modifier.focusRequester(focus) else Modifier).clip(Shape12)
            .alpha(if (enabled) 1f else 0.4f)
            .background(if (hot) pal.signal.copy(alpha = 0.14f) else colors.surface.copy(alpha = 0.6f))
            .glideBorder(hot, Shape12, pal.signal, if (accent) pal.signal else pal.line)
            .then(
                if (enabled) Modifier.hoverable(src).clickable(interactionSource = src, indication = LocalIndication.current, role = Role.Button, onClick = onClick)
                    .controllerConfirm(onClick = onClick) else Modifier,
            )
            .padding(horizontal = 12.dp, vertical = if (tall) 11.dp else 9.dp),
    ) { content(hot) }
}

@Composable
internal fun PickerRow(
    icon: ImageVector?, name: String, detail: String?, tall: Boolean = false, file: Boolean = false, accent: Boolean = false,
    enabled: Boolean = true, focus: FocusRequester? = null, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    ListRow(enabled, accent, tall, focus, onClick) { hot ->
        if (icon != null) Icon(icon, null, tint = if (hot || file || accent) pal.signal else colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Text(name, fontSize = 14.sp, fontWeight = if (tall) FontWeight.SemiBold else FontWeight.Normal, color = colors.onBackground,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (detail != null) Text(detail, fontSize = 12.sp, color = colors.onSurfaceVariant, maxLines = 1, modifier = Modifier.padding(start = 8.dp))
    }
}
