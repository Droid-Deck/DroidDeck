package com.droiddeck.launcher.files

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Hands single files to other apps. It is not exported, so a file is only readable through a grant made here. */
class ExplorerFileProvider : FileProvider()

/** Copies made to open or hand on. Each has a folder of its own, since whoever was given one can come back to it later. */
internal object OpenedCopies {
    const val HOME = "opened"
    private const val KEEP_MS = 86_400_000L

    fun folder(home: File, name: String = UUID.randomUUID().toString()): File {
        home.listFiles()?.filter { it.name != name && System.currentTimeMillis() - it.lastModified() > KEEP_MS }?.forEach { FileOps.delete(it) }
        return File(home, name).apply {
            mkdirs()
            setLastModified(System.currentTimeMillis())
        }
    }

    /** Whether [file] only stands in for one in an archive, a protected folder or another app. */
    fun isCopy(context: Context, file: File): Boolean =
        listOfNotNull(context.cacheDir, context.externalCacheDir).any { file.path.startsWith(it.path + File.separator) } && generateSequence(file.parentFile) { it.parentFile }.any { it.name == HOME }

    /** The same name for the same file, until that file changes. */
    fun name(source: File): String = MessageDigest.getInstance("SHA-256")
        .digest("${source.path}|${source.lastModified()}|${source.length()}".toByteArray()).joinToString("") { "%02x".format(it) }
}

/** Files going to other apps and coming from them. */
internal object SharedFiles {
    data class Incoming(val name: String, val size: Long, val modified: Long)

    fun uri(context: Context, file: File): Uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)

    fun view(context: Context, file: File, choose: Boolean = false): Boolean {
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri(context, file), FileKinds.mime(file.name))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or if (choose) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        return start(context, if (choose) Intent.createChooser(intent, null) else intent)
    }

    fun share(context: Context, files: List<File>): Boolean {
        if (files.isEmpty()) return false
        val uris = files.map { uri(context, it) }
        val send = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris.first())
            else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        send.type = FileKinds.commonMime(files.map { it.name })
        send.clipData = clip(context, files)
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return start(context, Intent.createChooser(send, null))
    }

    fun clip(context: Context, files: List<File>): ClipData {
        val types = files.map { FileKinds.mime(it.name) }.distinct().toTypedArray()
        return ClipData(files.first().name, types, ClipData.Item(uri(context, files.first()))).apply {
            files.drop(1).forEach { addItem(ClipData.Item(uri(context, it))) }
        }
    }

    fun start(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    /** The name comes from another app, so it is reduced to one plain file name. */
    fun describe(context: Context, uri: Uri): Incoming {
        var name: String? = null
        var size = -1L
        if (uri.scheme == ContentResolver.SCHEME_CONTENT) runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { row ->
                if (row.moveToFirst()) {
                    name = row.getString(0)
                    if (!row.isNull(1)) size = row.getLong(1)
                }
            }
        }
        val clean = FileNames.clean(name ?: uri.lastPathSegment.orEmpty())
        val ending = context.contentResolver.getType(uri)?.let { android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
        return Incoming(if (FileKinds.extension(clean).isEmpty() && ending != null) "$clean.$ending" else clean, size, 0L)
    }
}
