package com.droiddeck.launcher.files

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import coil.compose.AsyncImage
import com.droiddeck.launcher.ui.LocalPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

internal val IMAGE_THUMB_EXTS = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")

internal fun kindIcon(kind: FileKind): ImageVector = when (kind) {
    FileKind.FOLDER -> Icons.Filled.Folder
    FileKind.IMAGE -> Icons.Filled.Image
    FileKind.VIDEO -> Icons.Filled.VideoFile
    FileKind.AUDIO -> Icons.Filled.AudioFile
    FileKind.TEXT -> Icons.Filled.Description
    FileKind.PDF -> Icons.Filled.PictureAsPdf
    FileKind.ARCHIVE -> Icons.Filled.FolderZip
    FileKind.ANDROID_APP -> Icons.Filled.Android
    FileKind.WINDOWS_APP -> Icons.Filled.DesktopWindows
    FileKind.LINUX_APP -> Icons.Filled.Terminal
    FileKind.ROM -> Icons.Filled.SportsEsports
    FileKind.DISC -> Icons.Filled.Album
    FileKind.SAVE -> Icons.Filled.Save
    FileKind.FONT -> Icons.Filled.TextFields
    FileKind.OTHER -> Icons.AutoMirrored.Filled.InsertDriveFile
}

/** Pictures drawn from the files themselves: app icons, video frames and album covers. */
private object Thumbs {
    private const val SIDE = 192
    private val made = LruCache<String, Any>(160)
    private val turns = Semaphore(2)
    private val NONE = Any()

    fun known(entry: FileEntry): Bitmap? = made.get(key(entry)) as? Bitmap

    suspend fun load(context: Context, entry: FileEntry): Bitmap? {
        made.get(key(entry))?.let { return it as? Bitmap }
        return turns.withPermit {
            withContext(Dispatchers.IO) {
                val bitmap = runCatching { make(context, entry) }.getOrNull()
                made.put(key(entry), bitmap ?: NONE)
                bitmap
            }
        }
    }

    private fun key(entry: FileEntry) = entry.key + ":" + entry.modified

    private fun make(context: Context, entry: FileEntry): Bitmap? = when (entry.kind) {
        FileKind.WINDOWS_APP -> if (entry.extension == "exe") PeIconExtractor.extract(entry.file) else null
        FileKind.ANDROID_APP -> if (entry.extension == "apk") {
            context.packageManager.getPackageArchiveInfo(entry.file.path, 0)?.applicationInfo?.let { info ->
                info.sourceDir = entry.file.path
                info.publicSourceDir = entry.file.path
                info.loadIcon(context.packageManager).toBitmap(SIDE, SIDE)
            }
        } else null
        FileKind.VIDEO -> frame(entry.file)
        FileKind.AUDIO -> cover(entry.file)
        else -> null
    }

    private fun <T> reading(file: File, block: (MediaMetadataRetriever) -> T): T {
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(file.path)
            return block(reader)
        } finally {
            reader.release()
        }
    }

    private fun frame(file: File): Bitmap? = reading(file) { reader ->
        if (android.os.Build.VERSION.SDK_INT >= 27) reader.getScaledFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, SIDE * 2, SIDE * 2)
        else reader.getFrameAtTime(1_000_000)?.let { Bitmap.createScaledBitmap(it, SIDE * 2, SIDE * 2 * it.height / it.width.coerceAtLeast(1), true) }
    }

    private fun cover(file: File): Bitmap? = reading(file) { it.embeddedPicture }?.let { bytes ->
        val size = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
        val scale = generateSequence(1) { it * 2 }.first { size.outWidth / it <= SIDE * 2 }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = scale })
    }
}

@Composable
internal fun EntryArt(entry: FileEntry, size: Dp, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val kind = entry.kind
    // An archive's or a protected folder's files would have to be unpacked or copied first.
    val direct = entry.inner == null && !ProtectedFiles.covers(entry.file)
    var failed by remember(entry.key, entry.modified) { mutableStateOf(false) }
    var art by remember(entry.key, entry.modified) { mutableStateOf(if (direct) Thumbs.known(entry) else null) }
    var pending by remember(entry.key) { mutableStateOf(true) }
    val drawn = direct && (kind == FileKind.WINDOWS_APP || kind == FileKind.ANDROID_APP || kind == FileKind.VIDEO || kind == FileKind.AUDIO)
    if (drawn && art == null) LaunchedEffect(entry.key, entry.modified) { art = Thumbs.load(context, entry) }
    val shape = RoundedCornerShape(if (size > 40.dp) 8.dp else 5.dp)
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        val shown = art
        when {
            direct && kind == FileKind.IMAGE && entry.extension in IMAGE_THUMB_EXTS && !failed -> {
                if (pending) Icon(kindIcon(kind), null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(size * 0.86f))
                AsyncImage(entry.file, null, contentScale = ContentScale.Crop, onSuccess = { pending = false }, onError = { failed = true }, modifier = Modifier.size(size).clip(shape))
            }
            shown != null -> Image(shown.asImageBitmap(), null, contentScale = if (kind == FileKind.VIDEO || kind == FileKind.AUDIO) ContentScale.Crop else ContentScale.Fit,
                modifier = Modifier.size(size).clip(shape))
            else -> Icon(kindIcon(kind), null, tint = if (kind == FileKind.FOLDER) LocalPalette.current.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(size * 0.86f))
        }
    }
}
