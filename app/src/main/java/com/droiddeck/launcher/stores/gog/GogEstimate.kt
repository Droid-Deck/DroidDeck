package com.droiddeck.launcher.stores.gog

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal object GogEstimate {
    data class Size(val download: Long, val required: Long)
    private data class Chunk(val file: File, val offset: Long)

    fun range(file: File, offset: Long, size: Long, md5: String): Boolean {
        if (!file.isFile || offset < 0 || size < 0 || file.length() < offset + size || !GogFiles.isMd5Hex(md5)) return false
        return runCatching {
            RandomAccessFile(file, "r").use { input ->
                input.seek(offset)
                val digest = MessageDigest.getInstance("MD5"); val buffer = ByteArray(64 * 1024); var left = size
                while (left > 0) { val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt()); check(n > 0); digest.update(buffer, 0, n); left -= n }
                digest.digest().joinToString("") { "%02x".format(it) }.equals(md5, true)
            }
        }.getOrDefault(false)
    }

    fun calculate(folder: File, old: GogInstallRecord, target: GogInstallRecord, patches: JSONArray,
        reuseChunks: Boolean = true, cancelled: AtomicBoolean? = null): Size {
        val base = folder.canonicalFile
        val listings = HashMap<File, Set<String>?>()
        fun pathExists(relative: String): Boolean {
            val parts = relative.replace('\\', '/').split('/')
            var parent = base
            for (part in parts) {
                if (part.isEmpty() || part == "." || part == "..") return true
                val names = listings.getOrPut(parent) {
                    parent.list()?.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
                } ?: return false
                if (part.lowercase(Locale.ROOT) !in names) return false
                parent = File(parent, part)
            }
            return true
        }
        val reusable = HashMap<Pair<String, Long>, MutableList<Chunk>>()
        for (file in old.files.objects()) {
            if (cancelled?.get() == true) return Size(0L, 0L)
            val path = file.getString("path")
            if (!pathExists(path)) continue
            val source = GogFiles.inside(folder, path); var offset = 0L
            for (chunk in file.optJSONArray("chunks")?.objects().orEmpty()) {
                reusable.getOrPut(chunk.optString("md5").lowercase() to chunk.optLong("size")) { ArrayList() }.add(Chunk(source, offset))
                offset += chunk.optLong("size")
            }
        }
        val stageDir = File(GogFiles.dir(folder), "stage")
        val stagedNames = stageDir.list()?.toHashSet().orEmpty()
        val md5 = if (stagedNames.isNotEmpty()) MessageDigest.getInstance("MD5") else null
        val patchByTarget = HashMap<String, JSONObject>(patches.length())
        for (patch in patches.objects()) {
            val targetPath = patch.optString("path_target").replace('\\', '/')
            if (targetPath.isNotEmpty()) patchByTarget.putIfAbsent(targetPath, patch)
        }
        var download = 0L; var required = 0L
        for (file in target.files.objects()) {
            if (cancelled?.get() == true) return Size(download, required)
            if (file.optBoolean("directory")) continue
            val path = file.getString("path")
            if (pathExists(path) && GogFiles.matches(folder, file)) continue
            val chunks = file.optJSONArray("chunks")?.objects().orEmpty()
            var stage: File? = null
            if (md5 != null) {
                md5.reset()
                val stamp = md5.digest(path.toByteArray()).joinToString("") { "%02x".format(it) }
                if (stamp in stagedNames) stage = File(stageDir, stamp)
            }
            var offset = 0L
            var cost = if (chunks.isEmpty()) file.getLong("size") else chunks.sumOf { chunk ->
                val size = chunk.getLong("size"); val hash = chunk.getString("md5")
                val exists = reuseChunks && (
                    (stage != null && range(stage, offset, size, hash)) ||
                    (reusable.isNotEmpty() && reusable[hash.lowercase() to size].orEmpty().any { range(it.file, it.offset, size, hash) })
                )
                offset += size
                if (exists) 0L else chunk.optLong("compressedSize")
            }
            val patch = if (reuseChunks) patchByTarget[path] else null
            if (patch != null) {
                val sourcePath = patch.optString("path_source").replace('\\', '/')
                if (pathExists(sourcePath)) {
                    val source = GogFiles.inside(folder, sourcePath)
                    val delta = patch.getJSONArray("chunks").objects().sumOf { it.optLong("compressedSize") }
                    if (delta < cost && source.isFile && GogFiles.hash(source).equals(patch.getString("md5_source"), true)) cost = delta
                }
            }
            download = Math.addExact(download, cost)
            val stageLength = stage?.length() ?: 0L
            required = Math.addExact(required, maxOf(0, file.getLong("size") - stageLength) + cost)
        }
        return Size(download, required)
    }
}
