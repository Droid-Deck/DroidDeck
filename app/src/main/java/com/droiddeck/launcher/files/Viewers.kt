package com.droiddeck.launcher.files

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.view.KeyEvent
import android.view.SurfaceView
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import coil.compose.AsyncImage
import com.droiddeck.launcher.R
import com.droiddeck.launcher.ui.HeaderIconButton
import com.droiddeck.launcher.ui.LocalPalette
import com.droiddeck.launcher.ui.focusGlide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile

@Composable
internal fun ViewerScreen(viewer: Viewer, state: ExplorerState, modifier: Modifier = Modifier, onExit: () -> Unit) {
    // One viewer can take the place of another, and must not start from its page or player.
    key(viewer) {
        when (viewer) {
            is Viewer.Text -> TextEditorScreen(viewer.file, onExit, modifier)
            is Viewer.Images -> ImageViewer(viewer, state, modifier, onExit)
            is Viewer.Media -> MediaViewer(viewer, state, modifier, onExit)
            is Viewer.Pdf -> PdfViewer(viewer.file, state, modifier, onExit)
            is Viewer.Hex -> HexViewer(viewer.file, state, modifier, onExit)
        }
    }
}

@Composable
private fun ViewerBar(file: File, detail: String, state: ExplorerState, onExit: () -> Unit) {
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        val button = Modifier.size(40.dp)
        HeaderIconButton(stringResource(R.string.fm_back), Icons.AutoMirrored.Filled.ArrowBack, "viewer-back", button, onClick = onExit)
        Text(file.name, color = MaterialTheme.colorScheme.onBackground, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
        if (detail.isNotEmpty()) Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, maxLines = 1, modifier = Modifier.padding(end = 6.dp))
        HeaderIconButton(stringResource(R.string.sync_share), Icons.Filled.Share, "viewer-share", button) { SharedFiles.share(context, listOf(file)) }
        HeaderIconButton(stringResource(R.string.fx_open_with), Icons.AutoMirrored.Filled.OpenInNew, "viewer-with", button) { state.viewer = null; state.dialog = ExplorerDialog.OpenWith(file) }
    }
}

@Composable
private fun Failed(modifier: Modifier = Modifier) = Text(stringResource(R.string.fx_cannot_show), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp, modifier = modifier.padding(24.dp))

/** Left and right, on a pad or keyboard, go through the files. */
private fun Modifier.sideKeys(onSide: (Int) -> Unit): Modifier = onPreviewKeyEvent { event ->
    val key = event.nativeKeyEvent
    val by = when (key.keyCode) {
        KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_PAGE_UP -> -1
        KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_PAGE_DOWN -> 1
        else -> return@onPreviewKeyEvent false
    }
    if (key.action == KeyEvent.ACTION_DOWN) onSide(by)
    true
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ImageViewer(viewer: Viewer.Images, state: ExplorerState, modifier: Modifier, onExit: () -> Unit) {
    val pager = rememberPagerState(viewer.index) { viewer.files.size }
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    var zoomed by remember(pager.currentPage) { mutableStateOf(false) }
    val turn = { by: Int -> scope.launch { pager.animateScrollToPage((pager.currentPage + by).coerceIn(0, viewer.files.lastIndex)) }; Unit }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Column(modifier.sideKeys(turn)) {
        ViewerBar(viewer.files[pager.currentPage], if (viewer.files.size > 1) "${pager.currentPage + 1} / ${viewer.files.size}" else "", state, onExit)
        HorizontalPager(pager, Modifier.weight(1f).fillMaxWidth().background(Color.Black).focusRequester(focus).onPreviewKeyEvent { event ->
            val by = when (event.nativeKeyEvent.keyCode) { KeyEvent.KEYCODE_DPAD_LEFT -> -1; KeyEvent.KEYCODE_DPAD_RIGHT -> 1; else -> 0 }
            if (by != 0 && event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) turn(by)
            by != 0
        }.focusable().testTag("viewer-image"), userScrollEnabled = !zoomed) { page ->
            ZoomImage(viewer.files[page]) { if (page == pager.currentPage) zoomed = it }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ZoomImage(file: File, onZoomed: (Boolean) -> Unit) {
    var scale by remember(file) { mutableFloatStateOf(1f) }
    var offset by remember(file) { mutableStateOf(Offset.Zero) }
    var failed by remember(file) { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val width = constraints.maxWidth.toFloat()
        val height = constraints.maxHeight.toFloat()
        fun set(next: Float, move: Offset) {
            scale = next.coerceIn(1f, 8f)
            val x = width * (scale - 1) / 2
            val y = height * (scale - 1) / 2
            offset = if (scale == 1f) Offset.Zero else Offset((offset.x + move.x).coerceIn(-x, x), (offset.y + move.y).coerceIn(-y, y))
            onZoomed(scale > 1f)
        }
        val pinch = rememberTransformableState { zoom, pan, _ -> set(scale * zoom, pan) }
        if (failed) Failed() else AsyncImage(file, file.name, contentScale = ContentScale.Fit, onError = { failed = true },
            modifier = Modifier.fillMaxSize().transformable(pinch, canPan = { scale > 1f }).pointerInput(file) { detectTapGestures(onDoubleTap = { if (scale > 1f) set(1f, Offset.Zero) else set(2.5f, Offset.Zero) }) }
                .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y })
    }
}

@Composable
private fun MediaViewer(viewer: Viewer.Media, state: ExplorerState, modifier: Modifier, onExit: () -> Unit) {
    val context = LocalContext.current
    val player = remember(viewer) {
        ExoPlayer.Builder(context).setHandleAudioBecomingNoisy(true).build().apply {
            setAudioAttributes(androidx.media3.common.AudioAttributes.DEFAULT, true)
            setMediaItems(viewer.files.map { MediaItem.fromUri(android.net.Uri.fromFile(it)) }, viewer.index, 0L)
            playWhenReady = true
            prepare()
        }
    }
    var index by remember(player) { mutableIntStateOf(viewer.index) }
    var playing by remember(player) { mutableStateOf(true) }
    var shape by remember(player) { mutableStateOf<Float?>(null) }
    var failed by remember(player) { mutableStateOf(false) }
    var at by remember(player) { mutableLongStateOf(0L) }
    var length by remember(player) { mutableLongStateOf(0L) }
    var seeking by remember(player) { mutableStateOf<Float?>(null) }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying }
            override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                index = player.currentMediaItemIndex
                failed = false
                // A file that could not be played stops the player until it is prepared again.
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
            }
            override fun onVideoSizeChanged(size: VideoSize) { shape = if (size.width > 0 && size.height > 0) size.width * size.pixelWidthHeightRatio / size.height else null }
            override fun onPlayerError(error: PlaybackException) { failed = true }
        }
        val leaving = androidx.lifecycle.LifecycleEventObserver { _, event -> if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) player.pause() }
        player.addListener(listener)
        owner.lifecycle.addObserver(leaving)
        onDispose { owner.lifecycle.removeObserver(leaving); player.release() }
    }
    LaunchedEffect(player, playing) {
        while (true) {
            at = player.currentPosition
            length = player.duration.coerceAtLeast(0L)
            delay(if (playing) 250 else 1000)
        }
    }
    val file = viewer.files[index.coerceIn(viewer.files.indices)]
    val video = FileKinds.of(file.name) != FileKind.AUDIO
    Column(modifier.sideKeys { if (it < 0) player.seekToPreviousMediaItem() else player.seekToNextMediaItem() }) {
        ViewerBar(file, if (viewer.files.size > 1) "${index + 1} / ${viewer.files.size}" else "", state, onExit)
        Box(Modifier.weight(1f).fillMaxWidth().background(if (video) Color.Black else Color.Transparent), contentAlignment = Alignment.Center) {
            when {
                failed -> Failed()
                video -> AndroidView({ SurfaceView(it).also { view -> player.setVideoSurfaceView(view); view.keepScreenOn = true } }, Modifier.then(shape?.let { Modifier.aspectRatio(it) } ?: Modifier.fillMaxSize()).testTag("viewer-video"))
                else -> FileEntry.of(file)?.let { EntryArt(it, 160.dp) } ?: Icon(Icons.Filled.MusicNote, null, Modifier.size(96.dp))
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val button = Modifier.size(44.dp)
            if (viewer.files.size > 1) HeaderIconButton(stringResource(R.string.soundtracks_previous), Icons.Filled.SkipPrevious, "media-previous", button) { player.seekToPreviousMediaItem() }
            HeaderIconButton(stringResource(if (playing) R.string.soundtracks_pause else R.string.soundtracks_play), if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, "media-play", button) {
                if (playing) player.pause() else {
                    if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                    if (player.playbackState == Player.STATE_IDLE) { failed = false; player.prepare() }
                    player.play()
                }
            }
            if (viewer.files.size > 1) HeaderIconButton(stringResource(R.string.soundtracks_next), Icons.Filled.SkipNext, "media-next", button) { player.seekToNextMediaItem() }
            val shown = seeking?.let { (it * length).toLong() } ?: at
            Text(clock(shown), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
            Slider(if (length > 0) (shown.toFloat() / length).coerceIn(0f, 1f) else 0f, { seeking = it }, Modifier.weight(1f).focusGlide(), enabled = length > 0,
                onValueChangeFinished = { seeking?.let { player.seekTo((it * length).toLong()); at = (it * length).toLong() }; seeking = null })
            Text(clock(length), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
    }
}

internal fun clock(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/** Android's renderer opens one page at a time, so pages are drawn in turn. */
private class PdfPages(file: File) {
    private val handle = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = try { PdfRenderer(handle) } catch (e: Exception) { handle.close(); throw e }
    private val turn = Mutex()
    private var closed = false
    val count = renderer.pageCount

    /** A failure is one damaged page: the others can still be fine. */
    suspend fun draw(index: Int, width: Int): Result<Bitmap>? = withContext(Dispatchers.IO) {
        turn.withLock {
            if (closed) return@withLock null
            runCatching {
                renderer.openPage(index).use { page ->
                    val wide = width.coerceIn(1, 2400)
                    Bitmap.createBitmap(wide, (wide.toLong() * page.height / page.width.coerceAtLeast(1)).toInt().coerceIn(1, 8000), Bitmap.Config.ARGB_8888).also {
                        it.eraseColor(AndroidColor.WHITE)
                        page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    }
                }
            }
        }
    }

    suspend fun close() = turn.withLock {
        if (!closed) {
            closed = true
            renderer.close()
            handle.close()
        }
    }
}

@Composable
private fun PdfViewer(file: File, state: ExplorerState, modifier: Modifier, onExit: () -> Unit) {
    var pages by remember(file) { mutableStateOf<PdfPages?>(null) }
    var failed by remember(file) { mutableStateOf(false) }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    LaunchedEffect(file) {
        var opened: PdfPages? = null
        try {
            withContext(Dispatchers.IO) { opened = runCatching { PdfPages(file) }.getOrNull() }
            failed = opened == null
            pages = opened
            kotlinx.coroutines.awaitCancellation()
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { opened?.close() }
        }
    }
    LaunchedEffect(pages) { if (pages != null) runCatching { focus.requestFocus() } }
    val count = pages?.count ?: 0
    Column(modifier.sideKeys { by -> scope.launch { list.animateScrollToItem((list.firstVisibleItemIndex + by).coerceIn(0, (count - 1).coerceAtLeast(0))) } }) {
        ViewerBar(file, if (count > 0) "${list.firstVisibleItemIndex + 1} / $count" else "", state, onExit)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val width = with(LocalDensity.current) { minOf(maxWidth, 900.dp).toPx().toInt() }
            val open = pages
            if (failed) Failed() else if (open == null) CircularProgressIndicator(color = LocalPalette.current.signal) else LazyColumn(
                state = list, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxSize().focusRequester(focus).scrollKeys(list, scope).focusable().testTag("viewer-pdf"),
            ) {
                items(count) { index ->
                    val drawn by produceState<Result<Bitmap>?>(null, open, index, width) { value = open.draw(index, width) }
                    val page = drawn?.getOrNull()
                    val size = with(LocalDensity.current) { width.toDp() }
                    if (page == null) Box(Modifier.size(size, size * 1.41f), contentAlignment = Alignment.Center) {
                        if (drawn?.isFailure == true) Failed() else CircularProgressIndicator(color = LocalPalette.current.signal)
                    }
                    else Image(page.asImageBitmap(), null, Modifier.size(size, size * (page.height.toFloat() / page.width)))
                }
            }
        }
    }
}

private fun Modifier.scrollKeys(list: androidx.compose.foundation.lazy.LazyListState, scope: kotlinx.coroutines.CoroutineScope): Modifier = onPreviewKeyEvent { event ->
    val by = when (event.nativeKeyEvent.keyCode) { KeyEvent.KEYCODE_DPAD_DOWN -> 1; KeyEvent.KEYCODE_DPAD_UP -> -1; else -> 0 }
    val page = list.layoutInfo.viewportSize.height * 0.4f
    val go = by != 0 && if (by > 0) list.canScrollForward else list.canScrollBackward
    if (go && event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) scope.launch { list.scroll { scrollBy(page * by) } }
    go
}

@Composable
private fun HexViewer(file: File, state: ExplorerState, modifier: Modifier, onExit: () -> Unit) {
    val length = remember(file) { file.length() }
    val rows = ((length + 15) / 16).coerceAtMost(Int.MAX_VALUE.toLong() / 2).toInt()
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Column(modifier) {
        ViewerBar(file, FileOps.formatBytes(LocalContext.current, length), state, onExit)
        val blocks = (rows + HexBlock.ROWS - 1) / HexBlock.ROWS
        LazyColumn(state = list, modifier = Modifier.weight(1f).fillMaxWidth().horizontalScroll(rememberScrollState()).focusRequester(focus).scrollKeys(list, scope).focusable().testTag("viewer-hex")) {
            items(blocks) { index ->
                val text by produceState("", file, index) { value = withContext(Dispatchers.IO) { runCatching { HexBlock.read(file, index.toLong()) }.getOrDefault("") } }
                Text(text, color = MaterialTheme.colorScheme.onBackground, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 18.sp, softWrap = false,
                    minLines = if (index == blocks - 1) 1 else HexBlock.ROWS, modifier = Modifier.padding(horizontal = 12.dp))
            }
        }
    }
}

internal object HexBlock {
    const val ROWS = 16

    fun read(file: File, index: Long): String {
        val start = index * ROWS * 16
        val bytes = ByteArray(ROWS * 16)
        val count = RandomAccessFile(file, "r").use { input ->
            input.seek(start)
            var filled = 0
            while (filled < bytes.size) {
                val read = input.read(bytes, filled, bytes.size - filled)
                if (read < 0) break
                filled += read
            }
            filled
        }
        return (0 until count step 16).joinToString("\n") { row ->
            val line = bytes.copyOfRange(row, minOf(row + 16, count))
            "%08x  ".format(start + row) + (0 until 16).joinToString(" ") { if (it < line.size) "%02x".format(line[it]) else "  " } + "  " +
                line.joinToString("") { val c = it.toInt() and 0xff; if (c in 32..126) c.toChar().toString() else "." }
        }
    }
}
