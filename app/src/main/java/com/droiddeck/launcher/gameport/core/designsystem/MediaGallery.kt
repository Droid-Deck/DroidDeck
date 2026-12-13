package com.droiddeck.launcher.gameport.core.designsystem

import com.droiddeck.launcher.R

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/designsystem/app/gameport/core/designsystem/MediaGallery.kt

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.droiddeck.launcher.gameport.core.model.AppMedia
import com.droiddeck.launcher.gameport.core.model.Art
import com.droiddeck.launcher.gameport.core.model.MediaTrailer

/** One thing to look at on the page of a game: a trailer or a screenshot. */
private sealed interface MediaItem {
    data class Trailer(val trailer: MediaTrailer) : MediaItem

    data class Shot(val path: String) : MediaItem
}

/** The trailers, then the screenshots, as thumbnails in a row. A click opens the viewer on the one chosen. */
@Composable
fun MediaGallery(appId: Int, media: AppMedia) {
    val items = remember(media) { media.t.map { MediaItem.Trailer(it) } + media.s.map { MediaItem.Shot(it) } }
    var open by rememberSaveable { mutableStateOf<Int?>(null) }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        itemsIndexed(items) { index, item ->
            val shape = RoundedCornerShape(12.dp)
            Box(Modifier.size(width = 224.dp, height = 126.dp).clip(shape).clickable { open = index }) {
                when (item) {
                    is MediaItem.Trailer -> {
                        GameImage(art = Art(item.trailer.thumbnail), contentDescription = null, modifier = Modifier.fillMaxSize())
                        Box(Modifier.align(Alignment.Center).size(44.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = stringResource(R.string.gp_storemedia_trailer), tint = Color.White, modifier = Modifier.size(28.dp))
                        }
                    }
                    is MediaItem.Shot -> GameImage(art = Art(media.screenshotThumbnail(appId, item.path)), contentDescription = null, modifier = Modifier.fillMaxSize())
                }
            }
        }
    }
    open?.let { start -> MediaViewer(appId, media, items, start, onClose = { open = null }) }
}

/** The picture or the trailer on the whole screen, with the arrows to go from one to the next. */
@Composable
private fun MediaViewer(appId: Int, media: AppMedia, items: List<MediaItem>, start: Int, onClose: () -> Unit) {
    var index by remember { mutableIntStateOf(start.coerceIn(0, items.lastIndex)) }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            when (val item = items[index]) {
                is MediaItem.Shot -> GameImage(
                    art = Art(media.screenshotFull(appId, item.path), listOf(media.screenshotThumbnail(appId, item.path))),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit,
                )
                is MediaItem.Trailer -> TrailerPlayer(item.trailer, Modifier.fillMaxSize())
            }
            Row(Modifier.align(Alignment.TopEnd).padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                // The sound of the trailers: one button, whose icon says what a click does, the same on the store's page and on a game's.
                if (items[index] is MediaItem.Trailer) {
                    val context = LocalContext.current
                    val muted = TrailerSound.isMuted(context)
                    GlassIconButton(onClick = { TrailerSound.toggle(context) }) {
                        Icon(
                            if (muted) Icons.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                            contentDescription = stringResource(if (muted) R.string.gp_storemedia_unmute else R.string.gp_storemedia_mute),
                            tint = Color.White,
                        )
                    }
                }
                GlassIconButton(onClick = onClose) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.gp_storemedia_close), tint = Color.White)
                }
            }
            if (items.size > 1) {
                Row(Modifier.align(Alignment.BottomCenter).padding(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    GlassIconButton(onClick = { index = (index - 1 + items.size) % items.size }) {
                        Icon(Icons.Filled.ChevronLeft, contentDescription = stringResource(R.string.gp_storemedia_previous), tint = Color.White)
                    }
                    Text("${index + 1} / ${items.size}", color = Color.White, style = MaterialTheme.typography.titleMedium)
                    GlassIconButton(onClick = { index = (index + 1) % items.size }) {
                        Icon(Icons.Filled.ChevronRight, contentDescription = stringResource(R.string.gp_storemedia_next), tint = Color.White)
                    }
                }
            }
        }
    }
}

/**
 * Plays the trailer with Media3's player: its stream first (the picture and the sound, which Steam keeps as two renditions), then the short loop if the stream cannot be played.
 * Each trailer has its own player, made when it is shown and released when it goes: the arrow to the next one starts it from nothing instead of handing a second address to a player
 * that was still busy with the first. The sound follows [TrailerSound]; it stops when the page leaves the screen (another app, a game).
 */
@Composable
private fun TrailerPlayer(trailer: MediaTrailer, modifier: Modifier) {
    val context = LocalContext.current
    val sources = remember(trailer) { trailer.sources }
    var source by remember(trailer) { mutableIntStateOf(0) }
    var failed by remember(trailer) { mutableStateOf(sources.isEmpty()) }
    if (failed) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.gp_storemedia_unplayable), color = Color.White, modifier = Modifier.fillMaxWidth().padding(32.dp))
        }
        return
    }
    val player = remember(trailer) {
        ExoPlayer.Builder(context)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .build()
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (source < sources.lastIndex) source++ else failed = true
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }
    LaunchedEffect(player, source) {
        player.setMediaItem(androidx.media3.common.MediaItem.fromUri(sources[source]))
        player.prepare()
        player.playWhenReady = true
    }
    val muted = TrailerSound.isMuted(context)
    LaunchedEffect(player, muted) { player.volume = if (muted) 0f else 1f }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(player, lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) player.pause() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    AndroidView(
        modifier = modifier,
        factory = { PlayerView(it) },
        update = { view -> view.player = player },
        onRelease = { it.player = null },
    )
}
