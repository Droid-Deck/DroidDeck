package com.droiddeck.launcher.stores.gog

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal object GogEstimate {
    data class Size(val download: Long, val required: Long)
    private data class Chunk(val file: File, val offset: Long)

    fun range(file: File, offset: Long, size: Long, md5: String, cancelled: AtomicBoolean? = null): Boolean {
        if (cancelled?.get() == true || !file.isFile || offset < 0 || size < 0 || file.length() < offset + size || !GogFiles.isMd5Hex(md5)) return false
        return runCatching {
            RandomAccessFile(file, "r").use { input ->
                input.seek(offset)
                val digest = MessageDigest.getInstance("MD5"); val buffer = ByteArray(64 * 1024); var left = size
                while (left > 0) {
                    if (cancelled?.get() == true) return false
                    val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                    check(n > 0)
                    digest.update(buffer, 0, n)
                    left -= n
                }
                digest.digest().joinToString("") { "%02x".format(it) }.equals(md5, true)
            }
        }.getOrDefault(false)
    }

    fun calculate(folder: File, old: GogInstallRecord, target: GogInstallRecord, patches: JSONArray,
        reuseChunks: Boolean = true, cancelled: AtomicBoolean? = null, useStage: Boolean = true,
        removedFirst: Collection<String> = emptyList()): Size {
        val removed = removedFirst.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
        val base = folder.canonicalFile
        val listings = HashMap<File, Set<String>?>()
        val unlistedDirs = HashSet<File>()
        fun pathExists(relative: String): Boolean {
            val parts = relative.replace('\\', '/').split('/')
            var parent = base
            for (part in parts) {
                if (part.isEmpty() || part == "." || part == "..") return true
                val child = File(parent, part)
                val names = if (parent in listings) listings[parent] else {
                    val listed = parent.list()?.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
                    listings[parent] = listed
                    if (listed == null && Files.isDirectory(parent.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        unlistedDirs.add(parent)
                    }
                    listed
                }
                if (names != null) {
                    if (part.lowercase(Locale.ROOT) !in names) return false
                } else if (parent in unlistedDirs) {
                    if (!Files.exists(child.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
                } else {
                    return false
                }
                parent = child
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
        val stageDir = if (useStage) File(GogFiles.dir(folder), "stage") else null
        val stageListing = stageDir?.list()?.toHashSet()
        val checkStage = stageDir != null && (stageListing?.isNotEmpty() ?: Files.isDirectory(stageDir.toPath(), LinkOption.NOFOLLOW_LINKS))
        val md5 = if (checkStage) MessageDigest.getInstance("MD5") else null
        val patchByTarget = HashMap<String, JSONObject>(patches.length())
        for (patch in patches.objects()) {
            val targetPath = patch.optString("path_target").replace('\\', '/')
            if (targetPath.isNotEmpty()) patchByTarget.putIfAbsent(targetPath, patch)
        }
        var download = 0L; var required = 0L; var scratch = 0L
        // The engine copies a chunk from a file it finished earlier in the same run.
        val finished = HashSet<Pair<String, Long>>()
        fun finish(file: JSONObject) {
            if (reuseChunks) for (chunk in file.optJSONArray("chunks")?.objects().orEmpty()) finished.add(chunk.optString("md5").lowercase() to chunk.optLong("size"))
        }
        for (file in target.files.objects()) {
            if (cancelled?.get() == true) return Size(download, required)
            if (file.optBoolean("directory")) continue
            val path = file.getString("path")
            if (path.lowercase(Locale.ROOT) !in removed && pathExists(path) && GogFiles.matches(folder, file, cancelled)) { finish(file); continue }
            if (cancelled?.get() == true) return Size(download, required)
            val chunks = file.optJSONArray("chunks")?.objects().orEmpty()
            var stage: File? = null
            if (md5 != null) {
                md5.reset()
                val stamp = md5.digest(path.toByteArray()).joinToString("") { "%02x".format(it) }
                if (stageListing != null) {
                    if (stamp in stageListing) stage = File(stageDir, stamp)
                } else {
                    val candidate = File(stageDir, stamp)
                    if (Files.isRegularFile(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) stage = candidate
                }
            }
            var offset = 0L
            var cost = if (chunks.isEmpty()) file.getLong("size") else {
                var sum = 0L
                for (chunk in chunks) {
                    if (cancelled?.get() == true) return Size(download, required)
                    val size = chunk.getLong("size"); val hash = chunk.getString("md5")
                    var exists = false
                    if (reuseChunks) {
                        if (stage != null && range(stage, offset, size, hash, cancelled)) {
                            exists = true
                        } else if (cancelled?.get() == true) {
                            return Size(download, required)
                        } else if (hash.lowercase() to size in finished) {
                            exists = true
                        } else if (reusable.isNotEmpty()) {
                            for (candidate in reusable[hash.lowercase() to size].orEmpty()) {
                                if (cancelled?.get() == true) return Size(download, required)
                                if (range(candidate.file, candidate.offset, size, hash, cancelled)) {
                                    exists = true
                                    break
                                }
                                if (cancelled?.get() == true) return Size(download, required)
                            }
                        }
                    }
                    if (cancelled?.get() == true) return Size(download, required)
                    offset += size
                    if (!exists) sum += chunk.optLong("compressedSize")
                }
                sum
            }
            val patch = if (reuseChunks) patchByTarget[path] else null
            var patched = false
            if (patch != null) {
                if (cancelled?.get() == true) return Size(download, required)
                val sourcePath = patch.optString("path_source").replace('\\', '/')
                if (pathExists(sourcePath)) {
                    val source = GogFiles.inside(folder, sourcePath)
                    val delta = patch.getJSONArray("chunks").objects().sumOf { it.optLong("compressedSize") }
                    if (delta < cost && source.isFile) {
                        val sourceHash = GogFiles.hashOrNull(source, "MD5", cancelled)
                        if (cancelled?.get() == true) return Size(download, required)
                        if (sourceHash != null && sourceHash.equals(patch.getString("md5_source"), true)) { cost = delta; patched = true }
                    }
                }
            }
            finish(file)
            download = Math.addExact(download, cost)
            val stageLength = stage?.length() ?: 0L
            required = Math.addExact(required, maxOf(0, file.getLong("size") - stageLength))
            // One download at a time lies beside the file it goes into: a chunk, a patch, or a whole file without chunks.
            // A patch also lies there decoded while the target is written.
            val decoded = if (patched && patch != null) patch.getJSONArray("chunks").objects().sumOf { it.optLong("size") } else 0L
            scratch = maxOf(scratch, if (chunks.isEmpty() || patch != null) cost + decoded else chunks.maxOf { it.optLong("compressedSize") })
        }
        return Size(download, Math.addExact(required, scratch))
    }
}
