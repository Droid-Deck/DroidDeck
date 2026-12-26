package com.droiddeck.launcher.files

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.File
import java.io.FileInputStream

/** Decides what opening an entry does. */
internal object FileOpen {
    private const val TEXT_LIMIT = 4L * 1024 * 1024

    fun open(context: Context, state: ExplorerState, tab: PaneTab, entry: FileEntry) {
        state.supersede()
        when {
            entry.trashId != null -> state.dialog = ExplorerDialog.Trashed(entry)
            entry.isDirectory && entry.inner != null -> state.go(Place.Archive(entry.file, entry.inner), tab)
            entry.isDirectory -> state.go(Place.Folder(entry.file), tab)
            // Reading a pipe or a device can wait forever.
            entry.inner == null && !ProtectedFiles.covers(entry.file) && !entry.file.isFile -> state.notice = if (entry.file.exists()) FileFault.UNSUPPORTED else FileFault.MISSING
            state.pick != null -> pick(state, entry)
            entry.kind == FileKind.ARCHIVE && entry.inner == null && !ProtectedFiles.covers(entry.file) -> state.go(Place.Archive(entry.file), tab)
            else -> state.withFile(entry) { file -> show(context, state, tab, entry, file) }
        }
    }

    private fun pick(state: ExplorerState, entry: FileEntry) {
        val pick = state.pick ?: return
        if (pick.folders) return
        if (pick.accepts(entry.name)) state.withFile(entry) { pick.onPick(it) }
        else if (entry.kind == FileKind.ARCHIVE && entry.inner == null) state.go(Place.Archive(entry.file))
    }

    private fun show(context: Context, state: ExplorerState, tab: PaneTab, entry: FileEntry, file: File) {
        val beside = { kind: FileKind -> if (entry.inner == null && file == entry.file) tab.shown.filter { it.kind == kind && it.inner == null }.map { it.file } else listOf(file) }
        when (entry.kind) {
            FileKind.IMAGE -> if (entry.extension == "svg") state.dialog = ExplorerDialog.OpenWith(file)
                else beside(FileKind.IMAGE).let { state.viewer = Viewer.Images(it, it.indexOf(file).coerceAtLeast(0)) }
            FileKind.VIDEO -> state.viewer = Viewer.Media(listOf(file), 0)
            FileKind.AUDIO -> beside(FileKind.AUDIO).let { state.viewer = Viewer.Media(it, it.indexOf(file).coerceAtLeast(0)) }
            FileKind.PDF -> state.viewer = Viewer.Pdf(file)
            FileKind.TEXT -> state.viewer = Viewer.Text(file)
            FileKind.ANDROID_APP -> if (entry.extension == "apk") outside(context, state, file) else state.dialog = ExplorerDialog.OpenWith(file)
            FileKind.WINDOWS_APP, FileKind.LINUX_APP -> state.dialog = ExplorerDialog.OpenWith(file)
            else -> when {
                entry.extension == "url" -> state.inspect({ link(file) }) { address ->
                    if (address?.let { SharedFiles.start(context, Intent(Intent.ACTION_VIEW, it)) } != true) state.viewer = Viewer.Text(file)
                }
                else -> state.inspect({ looksLikeText(file) }) { text ->
                    if (text) state.viewer = Viewer.Text(file) else state.dialog = ExplorerDialog.OpenWith(file)
                }
            }
        }
    }

    fun outside(context: Context, state: ExplorerState, file: File, choose: Boolean = false) {
        if (!SharedFiles.view(context, file, choose)) state.dialog = ExplorerDialog.OpenWith(file)
    }

    /** The web address in a Windows internet shortcut. Anything but a web address is left alone. */
    internal fun link(file: File): Uri? = if (!file.isFile) null else runCatching {
        val head = ByteArray(8192)
        val read = FileInputStream(file).use { it.read(head) }.coerceAtLeast(0)
        String(head, 0, read, Charsets.UTF_8).lineSequence().firstOrNull { it.startsWith("URL=", ignoreCase = true) }?.substring(4)?.trim()
            ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }?.let(Uri::parse)
    }.getOrNull()

    internal fun looksLikeText(file: File): Boolean {
        if (!file.isFile || file.length() > TEXT_LIMIT) return false
        val head = ByteArray(4096)
        val read = runCatching { FileInputStream(file).use { it.read(head) } }.getOrDefault(-1)
        if (read < 0) return file.length() == 0L && file.canRead()
        return !editorIsBinary(head.copyOf(read)) && head.take(read).count { it in 1..8 || it in 14..31 } * 50 <= read
    }
}
