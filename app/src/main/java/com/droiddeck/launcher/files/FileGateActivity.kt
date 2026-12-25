package com.droiddeck.launcher.files

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.system.Os
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.droiddeck.launcher.R
import com.droiddeck.launcher.ui.DroidDeckTheme
import com.droiddeck.launcher.ui.LocalPalette
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File

/** Where other apps reach the explorer: to save files here, open an archive or folder, or choose a file for themselves. */
class FileGateActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        com.droiddeck.launcher.core.AppLanguage.applyTo(this, newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = com.droiddeck.launcher.core.AppUiPrefs.orientation(this)
        val request = intent ?: return finish()
        val incoming = FileGate.incoming(this, request)
        setContent {
            DroidDeckTheme(appScale = com.droiddeck.launcher.core.AppUiPrefs.scale(this)) {
                Surface(Modifier.fillMaxSize().systemBarsPadding(), color = MaterialTheme.colorScheme.background) {
                    when (request.action) {
                        Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> if (incoming.isEmpty()) finish() else SaveTo(incoming)
                        Intent.ACTION_GET_CONTENT -> ChooseFor(request)
                        Intent.ACTION_VIEW -> request.data?.let { Browse(it) } ?: finish()
                        else -> finish()
                    }
                }
            }
        }
    }

    @Composable
    private fun SaveTo(uris: List<Uri>) {
        var saving by remember { mutableStateOf<Long?>(null) }
        FileManagerScreen(
            pickMode = true, pickDirMode = true, initialDir = File(ExplorerState.INTERNAL, "Download").takeIf { it.isDirectory },
            pickerTitle = stringResource(R.string.fx_save_here), onExit = { finish() },
            onPick = { dir ->
                if (saving == null) {
                    val held = FileTaskService.hold(this, uris)
                    val task = FileTasks.submit(this, TaskSpec.Import(uris, dir))
                    if (held) finish() else saving = task
                }
            },
        )
        // Without the service the files can only be read for as long as this is open.
        saving?.let { task ->
            LaunchedEffect(task) {
                FileTasks.tasks.first { all -> all.none { it.id == task && !it.state.over } }
                finish()
            }
        }
    }

    @Composable
    private fun ChooseFor(request: Intent) {
        val types = request.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList() ?: listOfNotNull(request.type)
        FileManagerScreen(
            pickMode = true, pickerTitle = stringResource(R.string.fm_choose_file), onExit = { finish() }, pickTypes = types,
            onPick = { file ->
                val uri = SharedFiles.uri(this, file)
                setResult(RESULT_OK, Intent().setDataAndType(uri, FileKinds.mime(file.name)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = SharedFiles.clip(this@FileGateActivity, listOf(file)) })
                finish()
            },
        )
    }

    @Composable
    private fun Browse(uri: Uri) {
        val found by produceState<Result<File>?>(null, uri) { value = withContext(Dispatchers.IO) { runCatching { FileGate.resolve(this@FileGateActivity, uri) { !isActive } } } }
        val file = found?.getOrNull()
        when {
            found == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = LocalPalette.current.signal) }
            file == null -> OutlinedAlertDialog(onDismissRequest = { finish() }, text = { Text(stringResource(FileFault.of(found!!.exceptionOrNull()!!).text)) },
                confirmButton = { DialogButton(stringResource(R.string.common_ok)) { finish() } })
            else -> FileManagerScreen(initialDir = file, onExit = { finish() })
        }
    }
}

internal object FileGate {
    private const val STORAGE_DOCUMENTS = "com.android.externalstorage.documents"
    const val SPARE = 512L * 1024 * 1024
    const val CHECKED = 8L * 1024 * 1024

    /** A link into this app's own providers would be read with this app's access, and so hand its private files to the sender. */
    private fun ours(context: Context, uri: Uri): Boolean {
        val authority = uri.authority.orEmpty().substringAfterLast('@')
        return context.packageManager.resolveContentProvider(authority, PackageManager.MATCH_DISABLED_COMPONENTS)?.packageName == context.packageName
    }

    fun incoming(context: Context, intent: Intent): List<Uri> {
        val sent = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)).orEmpty()
            else -> emptyList()
        }
        // A plain path from another app would be read with this app's access, not the sender's.
        return sent.filter { it.scheme == "content" && !ours(context, it) }
    }

    /** The folder or archive behind [uri]: itself when this app can reach it, or a copy. */
    fun resolve(context: Context, uri: Uri, cancelled: () -> Boolean = { false }): File {
        path(uri)?.let(::File)?.takeIf { shared(it) && it.exists() }?.let { return it.also(::refuseClosed) }
        if (uri.scheme != "content" || ours(context, uri)) throw FileFaultException(FileFault.NO_ACCESS)
        // Some apps can only stream what they offer, and refuse this.
        val real = runCatching { context.contentResolver.openFileDescriptor(uri, "r")?.use { File(Os.readlink("/proc/self/fd/" + it.fd)) } }.getOrNull()
        val about = SharedFiles.describe(context, uri)
        if (real != null && shared(real) && real.canRead() && opensAlike(about.name, real)) return real
        val folder = OpenedCopies.folder(File(context.cacheDir, OpenedCopies.HOME))
        try {
            return (context.contentResolver.openInputStream(uri) ?: throw FileFaultException(FileFault.MISSING)).use { keep(it, File(folder, about.name), about.size, cancelled) { folder.usableSpace } }
        } catch (e: Throwable) {
            FileOps.delete(folder)
            throw e
        }
    }

    /** Another app's folder is only open to the shell this app may have, which is not for a sender to use. */
    internal fun refuseClosed(file: File, guarded: (File) -> Boolean = ProtectedFiles::covers) {
        if ((guarded(file) || guarded(file.canonicalFile)) && if (file.isDirectory) file.list() == null else !file.canRead()) throw FileFaultException(FileFault.NO_ACCESS, file.path)
    }

    /** An archive is told by its name, which the sender can keep apart from the file. */
    internal fun opensAlike(name: String, real: File): Boolean = FileKinds.of(name) != FileKind.ARCHIVE || FileKinds.of(real.name) == FileKind.ARCHIVE && ArchiveFormat.of(name) == ArchiveFormat.of(real.name)

    /** Whoever sends this decides how much there is, so it stops while there is still room for everything else. */
    internal fun keep(input: java.io.InputStream, copy: File, size: Long, cancelled: () -> Boolean = { false }, free: () -> Long): File {
        if (size > free() - SPARE) throw FileFaultException(FileFault.NO_SPACE)
        copy.outputStream().use { output ->
            val buffer = ByteArray(256 * 1024)
            var unchecked = 0L
            while (true) {
                val read = input.read(buffer)
                if (cancelled()) throw CancellationException()
                if (read < 0) break
                unchecked += read
                if (unchecked >= CHECKED) {
                    if (free() < SPARE) throw FileFaultException(FileFault.NO_SPACE)
                    unchecked = 0
                }
                output.write(buffer, 0, read)
            }
        }
        return copy
    }

    internal fun path(uri: Uri): String? = when {
        uri.scheme == "file" -> uri.path
        uri.authority == STORAGE_DOCUMENTS -> runCatching {
            val id = if (uri.pathSegments.firstOrNull() == "tree" && uri.pathSegments.size < 4) DocumentsContract.getTreeDocumentId(uri) else DocumentsContract.getDocumentId(uri)
            val volume = id.substringBefore(':')
            (if (volume == "primary") ExplorerState.INTERNAL else "/storage/$volume") + "/" + id.substringAfter(':', "")
        }.getOrNull()?.trimEnd('/')
        else -> null
    }

    /** Only shared storage may be opened by path, never this app's own files. */
    private fun shared(file: File): Boolean = runCatching { file.canonicalPath }.getOrDefault("").let { it.startsWith("/storage/") || it.startsWith("/mnt/media_rw/") }
}
