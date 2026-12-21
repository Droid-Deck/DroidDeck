package com.droiddeck.launcher.files

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract

/** Folders of the phone's shared storage picked for Linux, each kept by Android's persisted grant on its tree. */
object PhoneFolders {
    data class Folder(val uri: Uri, val path: String) {
        val name: String get() = path.substringAfterLast('/')
        val docId: String get() = DocumentsContract.getTreeDocumentId(uri)
    }

    private const val AUTHORITY = "com.android.externalstorage.documents"

    /** As many as the native userland's Go support maps (tools/nativeguest/gosys/gosys.c PH_MAX_MOUNTS). */
    const val MAX_FOLDERS = 20

    /** Keeps a folder's path and its /root/Storage name within gosys.c's PH_GUEST_MAX. */
    private const val MAX_PATH_BYTES = 240

    fun list(context: Context): List<Folder> = context.contentResolver.persistedUriPermissions
        .filter { it.isReadPermission }
        .mapNotNull { grant -> path(grant.uri)?.let { Folder(grant.uri, it) } }
        .distinctBy { it.path }
        .sortedBy { it.path.lowercase() }

    fun paths(context: Context): List<String> = list(context).map { it.path }

    /** Keeps [uri]'s grant; false when it is not a folder of the phone's storage. */
    fun add(context: Context, uri: Uri): Boolean {
        val path = path(uri) ?: return false
        val chosen = list(context)
        if (chosen.size >= MAX_FOLDERS && chosen.none { it.path == path }) return false
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        return runCatching { context.contentResolver.takePersistableUriPermission(uri, flags) }.isSuccess
    }

    fun remove(context: Context, folder: Folder) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { context.contentResolver.releasePersistableUriPermission(folder.uri, flags) }
    }

    /** The path Android gives tree [uri] ("primary:Documents" → /storage/emulated/0/Documents), or null. */
    fun path(uri: Uri): String? {
        if (uri.authority != AUTHORITY) return null
        val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
        val volume = id.substringBefore(':')
        val rest = id.substringAfter(':', "").trim('/')
        if (volume.isEmpty() || rest.isEmpty() || rest.split('/').any { it == ".." || it == "." }) return null
        // '|' separates the session's mounts, and tabs and line ends the bridge's requests
        if (rest.any { it == '|' || it == '\t' || it == '\n' }) return null
        val root = if (volume == "primary") Environment.getExternalStorageDirectory().path else "/storage/$volume"
        return "$root/$rest".takeIf { it.toByteArray().size <= MAX_PATH_BYTES }
    }
}
