package com.droiddeck.launcher.ui

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.droiddeck.launcher.R
import com.droiddeck.launcher.agent.AgentAttachments
import com.droiddeck.launcher.agent.AgentHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The device's photos, newest first, as MediaStore lets the app see them. */
internal object AgentPhotos {
    enum class Access { NONE, SELECTED, ALL }

    /** Android stops showing the request after repeated denials and answers it at once, so a denied request sends later ones to Settings. */
    var refused = false

    fun permissions(sdk: Int = Build.VERSION.SDK_INT): Array<String> = when {
        sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        sdk >= Build.VERSION_CODES.TIRAMISU -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    fun access(context: Context): Access {
        fun granted(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        val all = permissions().first()
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager() -> Access.ALL
            granted(all) -> Access.ALL
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) -> Access.SELECTED
            else -> Access.NONE
        }
    }

    class Photo(val uri: Uri, val name: String)

    fun recent(context: Context, limit: Int = 300): List<Photo> = runCatching {
        val images = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        context.contentResolver.query(
            images, arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME), null, null, "${MediaStore.Images.Media.DATE_ADDED} DESC",
        )?.use { c ->
            buildList {
                while (size < limit && c.moveToNext()) add(Photo(ContentUris.withAppendedId(images, c.getLong(0)), c.getString(1).orEmpty()))
            }
        }.orEmpty()
    }.getOrDefault(emptyList())
}

/**
 * Copies [uris] into the conversation's attachments off the main thread, then hands [onCopied] what was attached: nothing if the
 * conversation changed meanwhile or [current] says the copy was superseded.
 */
internal fun attachUris(context: Context, uris: List<Uri>, current: () -> Boolean = { true }, onCopied: (List<Pair<Uri, String>>) -> Unit = {}) {
    if (uris.isEmpty()) return
    val chat = AgentHost.chat
    Thread({
        val copied = uris.mapNotNull { uri -> AgentAttachments.copy(context, chat, listOf(uri)).firstOrNull()?.let { uri to it } }
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            val paths = copied.map { it.second }
            if (AgentHost.chat == chat && current()) {
                AgentAttachments.pending.addAll(paths)
                onCopied(copied)
            } else {
                AgentAttachments.discard(context, paths)
                onCopied(emptyList())
            }
        }
    }, "agent-attach").start()
}

/** Attaches what the running game shows, taken from its own surface so nothing drawn over it is in the picture. */
private fun attachGameFrame(context: Context) {
    val grab = AgentAttachments.gameFrame ?: return
    val chat = AgentHost.chat
    grab frame@{ frame ->
        if (frame == null) {
            Toast.makeText(context, R.string.agent_attach_game_failed, Toast.LENGTH_SHORT).show()
            return@frame
        }
        Thread({
            val path = AgentAttachments.saveFrame(context, chat, frame)
            frame.recycle()
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                when {
                    path == null -> Toast.makeText(context, R.string.agent_attach_game_failed, Toast.LENGTH_SHORT).show()
                    AgentHost.chat == chat -> AgentAttachments.pending.add(path)
                    else -> AgentAttachments.discard(context, listOf(path))
                }
            }
        }, "agent-game-frame").start()
    }
}

/** Shown in place of the keyboard: recent photos to tap onto the message, and the system picker for anything else. */
@Composable
internal fun AgentPhotoTray(height: Dp, copies: SnapshotStateMap<Uri, String>, copying: SnapshotStateMap<Uri, Any>, onFiles: (() -> Unit)?) {
    val context = LocalContext.current
    val pal = LocalPalette.current
    var access by remember { mutableStateOf(AgentPhotos.access(context)) }
    var photos by remember { mutableStateOf<List<AgentPhotos.Photo>?>(null) }
    var reloads by remember { mutableStateOf(0) }
    // A window no activity owns (the floating pet's chat) cannot ask for a permission, so it sends the user to the app's settings.
    val launcher = if (LocalActivityResultRegistryOwner.current != null) {
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            AgentAttachments.picking = false
            access = AgentPhotos.access(context)
            if (access == AgentPhotos.Access.NONE) AgentPhotos.refused = true
            reloads++
        }
    } else null
    val request = {
        if (launcher != null && !AgentPhotos.refused) {
            AgentAttachments.pick { launcher.launch(AgentPhotos.permissions()) }
        } else {
            val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(details) }
        }
        Unit
    }
    // Access can change in Settings, and new pictures arrive, while the app is in the background.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                access = AgentPhotos.access(context)
                reloads++
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(access, reloads) {
        photos = if (access == AgentPhotos.Access.NONE) emptyList() else withContext(Dispatchers.IO) { AgentPhotos.recent(context) }
    }
    LazyVerticalGrid(
        GridCells.Adaptive(96.dp),
        Modifier.fillMaxWidth().height(height).padding(top = 8.dp).testTag("agent-photo-tray"),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (AgentAttachments.gameFrame != null) item {
            TrayTile(Icons.Outlined.PhotoCamera, stringResource(R.string.agent_attach_game), "agent-game-frame") { attachGameFrame(context) }
        }
        if (onFiles != null) item { TrayTile(Icons.Outlined.FolderOpen, stringResource(R.string.agent_attach_files), "agent-attach-files", onFiles) }
        if (access != AgentPhotos.Access.ALL) item {
            TrayTile(
                Icons.Outlined.PhotoLibrary,
                stringResource(if (access == AgentPhotos.Access.NONE) R.string.agent_photos_allow else R.string.agent_photos_more),
                "agent-photos-allow",
                onClick = request,
            )
        }
        val list = photos
        if (list != null && list.isEmpty() && access != AgentPhotos.Access.NONE) item(span = { GridItemSpan(maxLineSpan) }) {
            Text(
                stringResource(R.string.agent_photos_empty), fontSize = 13.sp, color = pal.onSurfaceVariant, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(16.dp),
            )
        }
        items(list.orEmpty(), key = { it.uri.toString() }) { photo ->
            val uri = photo.uri
            val path = copies[uri]
            val selected = path != null && path in AgentAttachments.pending
            Box(
                Modifier.aspectRatio(1f).clip(Shape12).background(pal.surfaceVariant)
                    .then(if (selected) Modifier.border(3.dp, pal.primary, Shape12) else Modifier)
                    .clickable {
                        when {
                            selected -> AgentAttachments.pending.remove(path)
                            path != null && AgentAttachments.host(context, path).exists() -> AgentAttachments.pending.add(path)
                            uri in copying -> Unit
                            else -> {
                                // Leaving the conversation clears the markers, so a copy started before that is no longer current even back in it.
                                val copy = Any()
                                copying[uri] = copy
                                attachUris(context, listOf(uri), current = { copying[uri] === copy }) { copied ->
                                    copied.forEach { (u, p) -> copies[u] = p }
                                    if (copying[uri] === copy) copying.remove(uri)
                                }
                            }
                        }
                    }.semantics {
                        contentDescription = photo.name
                        this.selected = selected
                    }.testTag("agent-photo"),
            ) {
                AsyncImage(
                    model = ImageRequest.Builder(context).data(uri).size(320).build(), contentDescription = null,
                    contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
                )
                if (selected) Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).size(22.dp).clip(CircleShape).background(pal.primary),
                ) {
                    Icon(Icons.Outlined.Check, null, tint = pal.onPrimary, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

@Composable
private fun TrayTile(icon: ImageVector, label: String, tag: String, onClick: () -> Unit) {
    val pal = LocalPalette.current
    Column(
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
        modifier = Modifier.aspectRatio(1f).clip(Shape12).background(pal.surfaceVariant).clickable(onClick = onClick).padding(8.dp).testTag(tag),
    ) {
        Icon(icon, null, tint = pal.onBackground, modifier = Modifier.size(26.dp))
        Text(
            label, fontSize = 12.sp, color = pal.onBackground, textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}
