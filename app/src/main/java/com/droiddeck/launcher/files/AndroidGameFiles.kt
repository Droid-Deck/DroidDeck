package com.droiddeck.launcher.files

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import java.io.File

internal object AndroidGameFiles {
    private const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"

    fun intent(context: Context, dir: File): Intent? {
        if (!dir.isDirectory) return null
        val ownDocument = AppFilesProvider.gameDirectoryUri(context, dir)
        val uri = ownDocument ?: sharedDocumentUri(context, dir) ?: return null
        val view = viewIntent(uri, grantRead = ownDocument != null)
        // Only the system file manager receives our app's directory URI. No tree or write grants.
        val files = context.packageManager.queryIntentActivities(
            view, PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY,
        ).firstOrNull()?.activityInfo ?: return null
        view.component = ComponentName(files.packageName, files.name)
        return view
    }

    fun open(context: Context, dir: File): Boolean {
        val view = intent(context, dir) ?: return false
        return try {
            context.startActivity(view)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    internal fun viewIntent(uri: Uri, grantRead: Boolean): Intent =
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR).apply {
            if (grantRead) addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

    private fun sharedDocumentUri(context: Context, dir: File): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val volume = runCatching { context.getSystemService(StorageManager::class.java)?.getStorageVolume(dir) }.getOrNull()
            ?: return null
        val root = volume.directory ?: return null
        val id = sharedDocumentId(root, dir, if (volume.isPrimary) "primary" else volume.uuid ?: return null) ?: return null
        return DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE, id)
    }

    internal fun sharedDocumentId(root: File, dir: File, volume: String): String? = runCatching {
        val base = root.canonicalFile.toPath()
        val target = dir.canonicalFile.toPath()
        if (target == base || !target.startsWith(base)) return null
        val relative = base.relativize(target)
        if (relative.getName(0).toString().equals("Android", ignoreCase = true) &&
            relative.nameCount > 1 && relative.getName(1).toString().lowercase() in setOf("data", "obb", "sandbox")
        ) return null
        "$volume:$relative"
    }.getOrNull()
}
