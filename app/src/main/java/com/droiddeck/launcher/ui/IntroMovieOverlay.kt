package com.droiddeck.launcher.ui

import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import java.io.File

/**
 * The boot movie over the loading screen, played by the app while the session starts under it. It plays
 * once to its end; then it fades away over whatever is under it (the loading screen, or the session once
 * that is shown), or with [hold] keeps its last frame until the session is [ready].
 */
@Composable
fun IntroMovieOverlay(file: File, hold: Boolean, ready: Boolean, onGone: () -> Unit) {
    var finished by remember { mutableStateOf(false) }
    var aspect by remember { mutableStateOf(16f / 9f) }
    val alpha = remember { Animatable(1f) }
    val gone by rememberUpdatedState(onGone)
    val player = remember { MediaPlayer() }
    DisposableEffect(Unit) { onDispose { runCatching { player.release() } } }
    LaunchedEffect(finished, ready) {
        if (finished && (ready || !hold)) {
            alpha.animateTo(0f, tween(300))
            gone()
        }
    }
    Box(Modifier.fillMaxSize().alpha(alpha.value).background(Color.Black), contentAlignment = Alignment.Center) {
        AndroidView(
            modifier = Modifier.aspectRatio(aspect),
            factory = { context ->
                TextureView(context).apply {
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                            runCatching {
                                player.setSurface(Surface(texture))
                                player.setDataSource(file.path)
                                player.setOnVideoSizeChangedListener { _, w, h -> if (w > 0 && h > 0) aspect = w.toFloat() / h }
                                player.setOnCompletionListener { finished = true }
                                player.setOnErrorListener { _, _, _ -> finished = true; true }
                                player.setOnPreparedListener { it.start() }
                                player.prepareAsync()
                            }.onFailure { finished = true }
                        }
                        override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {}
                        override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean = true
                        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {}
                    }
                }
            },
        )
    }
}
