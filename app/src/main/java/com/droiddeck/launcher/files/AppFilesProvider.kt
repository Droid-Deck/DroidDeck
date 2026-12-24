package com.droiddeck.launcher.files

import android.content.Context
import android.content.pm.ProviderInfo
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.SessionFiles
import com.droiddeck.launcher.session.SessionPerformanceLog
import com.droiddeck.launcher.session.SessionPrefs
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

class AppFilesProvider : DocumentsProvider() {
    private lateinit var base: File
    private lateinit var baseCanonical: String
    private lateinit var privatePaths: List<String>
    private lateinit var sessionLogDirectoryPath: String

    override fun attachInfo(context: Context, info: ProviderInfo) {
        super.attachInfo(context, info)
        base = context.dataDir
        baseCanonical = base.canonicalPath
        privatePaths = privatePaths(context)
        sessionLogDirectoryPath = SessionFiles.logDirectory(context).canonicalPath
    }

    override fun onCreate() = true

    override fun queryRoots(projection: Array<String>?): Cursor {
        val ctx = context!!
        val result = MatrixCursor(projection ?: ROOT_COLUMNS)
        result.newRow().apply {
            add(Root.COLUMN_ROOT_ID, ROOT_ID)
            add(Root.COLUMN_DOCUMENT_ID, base.absolutePath)
            add(Root.COLUMN_TITLE, titleFor(ctx))
            add(Root.COLUMN_SUMMARY, null)
            add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_SEARCH or Root.FLAG_SUPPORTS_IS_CHILD)
            add(Root.COLUMN_MIME_TYPES, "*/*")
            add(Root.COLUMN_AVAILABLE_BYTES, base.freeSpace)
            add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
        }
        return result
    }

    override fun queryDocument(documentId: String, projection: Array<String>?): Cursor =
        MatrixCursor(projection ?: DOCUMENT_COLUMNS).also { addRow(it, fileFor(documentId)) }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<String>?, sortOrder: String?): Cursor {
        val result = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        fileFor(parentDocumentId).listFiles()?.filter { inside(it) }?.forEach { addRow(result, it) }
        return result
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        ParcelFileDescriptor.open(fileFor(documentId), ParcelFileDescriptor.parseMode(mode))

    override fun openDocumentThumbnail(documentId: String, sizeHint: Point?, signal: CancellationSignal?): AssetFileDescriptor {
        val file = fileFor(documentId)
        return AssetFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), 0, file.length())
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val parent = fileFor(parentDocumentId)
        val name = displayName.substringAfterLast('/')
        var file = File(parent, name)
        var n = 2
        while (file.exists()) file = File(parent, "$name (${n++})")
        if (isPrivate(file)) throw FileNotFoundException("could not create ${file.path}")
        val made = try {
            if (mimeType == Document.MIME_TYPE_DIR) file.mkdir() else file.createNewFile()
        } catch (e: IOException) {
            false
        }
        if (!made) throw FileNotFoundException("could not create ${file.path}")
        return file.absolutePath
    }

    override fun deleteDocument(documentId: String) {
        val (file, reservation) = SessionPerformanceLog.withRecorderLock {
            val candidate = fileFor(documentId)
            if (candidate.canonicalPath == baseCanonical || holdsPrivate(candidate)) {
                throw FileNotFoundException("$documentId holds the app's private files")
            }
            val reserved = SessionPerformanceLog.reserveMutation(candidate)
                ?: throw FileNotFoundException("$documentId is being used by a protected operation")
            candidate to reserved
        }
        try {
            // Keep the original path occupied while deleting, but do not hold the recorder
            // monitor during recursive filesystem work.
            deleteTree(file.toPath())
        } catch (e: Exception) {
            throw FileNotFoundException("could not delete $documentId: ${e.message}").apply { initCause(e) }
        } finally {
            SessionPerformanceLog.releaseMutation(reservation)
        }
    }

    private fun deleteTree(root: Path) {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            Files.delete(root)
            return
        }
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    override fun removeDocument(documentId: String, parentDocumentId: String) = deleteDocument(documentId)

    override fun renameDocument(documentId: String, displayName: String): String {
        val candidate = fileFor(documentId)
        if (holdsPrivate(candidate)) throw FileNotFoundException("$documentId holds the app's private files")
        return SessionPerformanceLog.withRecorderLock {
            val file = fileFor(documentId)
            if (holdsPrivate(file)) {
                throw FileNotFoundException("$documentId holds the app's private files")
            }
            val target = File(file.parentFile, displayName.substringAfterLast('/'))
            if (target.exists() || isPrivate(target) || !file.renameTo(target)) throw FileNotFoundException("could not rename $documentId")
            target.absolutePath
        }
    }

    override fun moveDocument(sourceDocumentId: String, sourceParentDocumentId: String, targetParentDocumentId: String): String {
        val candidate = fileFor(sourceDocumentId)
        if (holdsPrivate(candidate)) throw FileNotFoundException("$sourceDocumentId holds the app's private files")
        return SessionPerformanceLog.withRecorderLock {
            val source = fileFor(sourceDocumentId)
            if (holdsPrivate(source)) {
                throw FileNotFoundException("$sourceDocumentId holds the app's private files")
            }
            val targetParent = fileFor(targetParentDocumentId)
            if (!targetParent.isDirectory) throw FileNotFoundException("$targetParentDocumentId is not a folder")
            val target = File(targetParent, source.name)
            if (target.exists() || isPrivate(target) || !source.renameTo(target)) throw FileNotFoundException("could not move $sourceDocumentId")
            target.absolutePath
        }
    }

    override fun getDocumentType(documentId: String): String = mimeOf(fileFor(documentId))

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        val parent = runCatching { fileFor(parentDocumentId).absolutePath }.getOrNull() ?: return false
        val child = runCatching { fileFor(documentId).absolutePath }.getOrNull() ?: return false
        return child == parent || child.startsWith("$parent/")
    }

    override fun findDocumentPath(parentDocumentId: String?, childDocumentId: String): DocumentsContract.Path {
        val parent = parentDocumentId?.let(::fileFor) ?: base
        val child = fileFor(childDocumentId)
        if (!child.toPath().startsWith(parent.toPath())) throw FileNotFoundException("Document is outside the requested folder")
        val ids = generateSequence(child) { if (it == parent) null else it.parentFile }
            .map { it.absolutePath }.toList().asReversed()
        return DocumentsContract.Path(if (parentDocumentId == null) ROOT_ID else null, ids)
    }

    override fun querySearchDocuments(rootId: String, query: String, projection: Array<String>?): Cursor {
        val result = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        val needle = query.lowercase()
        val pending = ArrayDeque(listOf(base))
        var visited = 0
        while (pending.isNotEmpty() && result.count < 50 && visited++ < 20000) {
            val f = pending.removeFirst()
            if (!inside(f)) continue
            if (f.isDirectory) f.listFiles()?.let { pending.addAll(it) }
            else if (f.name.lowercase().contains(needle)) addRow(result, f)
        }
        return result
    }

    private fun fileFor(documentId: String): File {
        val f = File(documentId)
        if (!f.isAbsolute || f.normalize().path != documentId || !inside(f)) throw FileNotFoundException("$documentId is outside the app's files")
        if (!f.exists()) throw FileNotFoundException("$documentId not found")
        return f
    }

    private fun inside(f: File): Boolean {
        val abs = f.absoluteFile.normalize().path
        if (abs != base.absolutePath && !abs.startsWith(base.absolutePath + "/")) return false
        val real = runCatching { f.canonicalPath }.getOrNull() ?: return false
        if (real != baseCanonical && !real.startsWith("$baseCanonical/")) return false
        return !isPrivate(f) && !SessionPerformanceLog.isReservedMutationOrDescendant(f)
    }

    private fun realName(f: File): String? = runCatching { f.canonicalFile.name }.getOrNull()

    private fun isPrivate(f: File): Boolean {
        val real = runCatching { f.canonicalPath }.getOrNull() ?: return true
        val paths = listOf(f.absoluteFile.normalize().path, real)
        val inSessionLogs = paths.any { it == sessionLogDirectoryPath || it.startsWith("$sessionLogDirectoryPath/") }
        if (inSessionLogs && (
                f.name == SessionPerformanceLog.FILE || realName(f) == SessionPerformanceLog.FILE ||
                f.name.endsWith(".opted-out") || realName(f)?.endsWith(".opted-out") == true ||
                f.name.endsWith(".recorder") || realName(f)?.endsWith(".recorder") == true ||
                f.name.startsWith(".") && (f.name.endsWith(".recording") || f.name.endsWith(".csv.pending")) ||
                realName(f)?.let { it.startsWith(".") && (it.endsWith(".recording") || it.endsWith(".csv.pending")) } == true
            )) return true
        return privatePaths.any { p -> paths.any { it == p || it.startsWith("$p/") } }
    }

    private fun holdsPrivate(f: File): Boolean {
        if (SessionPerformanceLog.hasReservedMutationUnder(f)) return true
        if (f.isDirectory && SessionPerformanceLog.hasActiveRecordingUnder(f)) return true
        val paths = listOfNotNull(f.absoluteFile.normalize().path, runCatching { f.canonicalPath }.getOrNull())
        if (paths.any { path -> path == sessionLogDirectoryPath || path.startsWith("$sessionLogDirectoryPath/") } &&
            paths.any { path -> path.split('/').any { it == SessionPerformanceLog.FILE } }) return true
        if (f.isDirectory && containsBenchmarkArtifact(f)) return true
        return privatePaths.any { p -> paths.any { path -> p.startsWith("$path/") } }
    }

    private fun containsBenchmarkArtifact(directory: File): Boolean {
        // Only inspect a direct child of the session log root, but include nested files
        // because moving that session folder would also move its private benchmark artifacts.
        if (directory.parentFile?.canonicalPath != sessionLogDirectoryPath) return false
        fun contains(dir: File): Boolean {
            val children = dir.listFiles() ?: return true
            return children.any { child ->
                if (child.isFile) {
                    child.name == SessionPerformanceLog.FILE || child.name.endsWith(".opted-out") || child.name.endsWith(".recorder") ||
                        child.name.startsWith(".") && (child.name.endsWith(".recording") || child.name.endsWith(".csv.pending"))
                } else if (child.isDirectory) {
                    contains(child)
                } else {
                    false
                }
            }
        }
        return contains(directory)
    }

    private fun addRow(result: MatrixCursor, file: File) {
        var flags = 0
        if (file.isDirectory) {
            if (file.canWrite()) flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
        } else if (file.canWrite()) {
            flags = flags or Document.FLAG_SUPPORTS_WRITE
        }
        if (file.absolutePath != base.absolutePath && file.parentFile?.canWrite() == true) {
            if (!holdsPrivate(file)) flags = flags or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_REMOVE or
                Document.FLAG_SUPPORTS_RENAME or Document.FLAG_SUPPORTS_MOVE
        }
        val mime = mimeOf(file)
        if (mime.startsWith("image/")) flags = flags or Document.FLAG_SUPPORTS_THUMBNAIL
        result.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, file.absolutePath)
            add(Document.COLUMN_DISPLAY_NAME, if (file.absolutePath == base.absolutePath) titleFor(context!!) else file.name)
            add(Document.COLUMN_SIZE, if (file.isDirectory) null else file.length())
            add(Document.COLUMN_MIME_TYPE, mime)
            add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
            add(Document.COLUMN_FLAGS, flags)
        }
    }

    private fun mimeOf(file: File): String {
        if (file.isDirectory) return Document.MIME_TYPE_DIR
        val ext = file.extension.lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    companion object {
        private const val ROOT_ID = "app"

        private val ROOT_COLUMNS = arrayOf(
            Root.COLUMN_ROOT_ID, Root.COLUMN_MIME_TYPES, Root.COLUMN_FLAGS, Root.COLUMN_ICON,
            Root.COLUMN_TITLE, Root.COLUMN_SUMMARY, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_AVAILABLE_BYTES,
        )
        private val DOCUMENT_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS, Document.COLUMN_SIZE,
        )

        private fun privatePaths(context: Context): List<String> {
            // The pairing identity, preferences, store logins and Steam's saved logins stay app-only.
            return listOf(
                context.noBackupFilesDir,
                File(context.dataDir, "shared_prefs"),
                context.getDatabasePath("x").parentFile!!,
                File(context.filesDir, "stores"),
                File(context.cacheDir, "share"),
                File(context.cacheDir, "diagnostic-exports"),
                File(context.cacheDir, "benchmark-exports"),
                File(SessionFiles.logDirectory(context), SessionPerformanceLog.BENCHMARKS_DIR),
                File(SessionPrefs.steamRoot(context, "arm64"), "config"),
                File(SessionPrefs.steamRoot(context, "x86_64"), "config"),
            ).flatMap { listOf(it.absoluteFile.normalize().path, runCatching { it.canonicalPath }.getOrDefault(it.path)) }.distinct()
        }

        internal fun gameDirectoryUri(context: Context, directory: File): Uri? {
            val canonical = runCatching { directory.canonicalFile }.getOrNull() ?: return null
            val files = runCatching { context.filesDir.canonicalFile }.getOrNull() ?: return null
            if (!canonical.isDirectory || !canonical.path.startsWith(files.path + "/")) return null
            if (privatePaths(context).any { p ->
                    canonical.path == p || canonical.path.startsWith("$p/") || p.startsWith(canonical.path + "/")
                }) return null
            val id = File(context.filesDir, canonical.path.removePrefix(files.path + "/")).absolutePath
            return DocumentsContract.buildDocumentUri("${context.packageName}.documents", id)
        }

        fun titleFor(context: Context): String {
            val name = context.getString(R.string.app_name)
            return when (context.packageName) {
                "com.tencent.ig" -> "$name PUBG"
                "com.antutu.benchmark.full" -> "$name AnTuTu"
                "com.ludashi.benchmark" -> "$name Ludashi"
                else -> name
            }
        }
    }
}
