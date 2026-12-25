package com.droiddeck.launcher.storage

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale

/**
 * Hardlinks byte-identical, immutable Windows runtime and font files across Wine/Proton prefixes on the same
 * filesystem so multiple games do not store redundant copies of Mono, Gecko, .NET, WinSxS, font, or stock system
 * files. Never touches registry hives, user saves, ProgramData, Program Files, symlinks, Proton installs, or
 * DLLs swapped by DroidDeck, DXVK/VKD3D, upscalers, FEX, or game mods.
 */
object PrefixDedup {
    private const val TAG = "PrefixDedup"
    internal const val MIN_FILE_BYTES = 4096L
    internal const val TEMP_PREFIX = ".dd-dedup-"
    internal const val TEMP_SUFFIX = ".tmp"
    private const val MAX_DEPTH = 16
    internal var maxLinksPerInode: Long = 1000L

    private val FONT_EXTS = setOf("ttf", "ttc", "otf", "fon")
    private val SYSTEM_EXTS = setOf("dll", "exe", "drv", "ocx", "ax", "acm", "cpl", "tlb", "mui", "nls", "fon", "ttf", "ttc", "otf")
    private val RUNTIME_EXTS = setOf("dll", "exe", "tlb", "mui", "nls", "mdb", "so", "a", "ja", "xpt", "chk", "ttf", "ttc", "otf", "fon", "winmd")
    private val SYSTEM_DIRS = setOf("system32", "syswow64", "sysarm64")
    private val RUNTIME_DIRS = setOf("mono", "microsoft.net", "assembly", "winsxs")
    private val SKIP_SUBDIRS = setOf("config", "cache", "temp", "tmp", "logs", "log")

    // DLLs replaced or patched in-place by Proton, FEX, DXVK/VKD3D, upscalers, controller/audio shims, or game mods.
    private val DENIED_SYSTEM_NAMES = setOf(
        "libarm64ecfex.dll", "libwow64fex.dll",
        "d3d8.dll", "d3d9.dll", "d3d10.dll", "d3d10_1.dll", "d3d10core.dll", "d3d11.dll", "d3d12.dll", "d3d12core.dll",
        "dxgi.dll", "ddraw.dll", "ddraw_.dll", "opengl32.dll",
        "nvapi.dll", "nvapi64.dll", "nvngx.dll", "_nvngx.dll", "nvngx_dlss.dll", "libxess.dll", "wl_xess_official.dll", "openvr_api_dxvk.dll",
        "xinput1_1.dll", "xinput1_2.dll", "xinput1_3.dll", "xinput1_4.dll", "xinput9_1_0.dll", "xinputuap.dll",
        "dinput.dll", "dinput8.dll", "ws2_32.dll", "winedirectaudio.drv",
        "steamclient.dll", "steamclient64.dll", "lsteamclient.dll", "vrclient.dll", "vrclient_x64.dll", "openxr_loader.dll",
        "xgameruntime.dll", "windows.web.dll", "twinapi.appcore.dll", "wintypes.dll", "libnghttp2.dll",
        "version.dll", "winmm.dll", "winhttp.dll", "dbghelp.dll", "bink2w64.dll", "binkw32.dll", "dsound.dll",
    )
    private const val DENIED_SYSTEM_PREFIX = "dd-directcontroller-"
    private const val FOREIGN_ARCH_MARKER = ".foreign-arch"

    data class Result(val filesLinked: Int, val bytesReclaimed: Long, val prefixesScanned: Int, val filesFailed: Int = 0)

    internal data class FileStat(
        val dev: Long,
        val ino: Long,
        val size: Long,
        val mode: Int,
        val nlink: Long,
        val mtimeSec: Long,
        val mtimeNsec: Long,
        val regular: Boolean,
        val directory: Boolean,
        val diskBytes: Long,
    )

    private data class Inode(val dev: Long, val ino: Long)
    private data class GroupKey(val dev: Long, val size: Long, val mode: Int)

    private class Candidate(val prefix: String, val file: File, val stat: FileStat) {
        val inode: Inode = Inode(stat.dev, stat.ino)
        fun unchanged(now: FileStat): Boolean =
            now.regular && now.dev == stat.dev && now.ino == stat.ino && now.size == stat.size &&
                now.mode == stat.mode && now.mtimeSec == stat.mtimeSec && now.mtimeNsec == stat.mtimeNsec
    }

    private class ChangedFileException : RuntimeException()

    @androidx.annotation.VisibleForTesting
    internal var statOf: (File) -> FileStat? = ::readStat

    private fun readStat(file: File): FileStat? {
        val path = file.toPath()
        if (Files.isSymbolicLink(path)) return null
        val st = runCatching { Os.lstat(file.path) }.getOrNull()
        if (st != null && (st.st_ino != 0L || st.st_nlink != 0L)) return statFromPosix(st)
        // Fallback for JVM unit-test environments where Robolectric's ShadowOs omits POSIX inode/nlink fields.
        return runCatching {
            val attrs = Files.readAttributes(path, "unix:dev,ino,size,mode,nlink,lastModifiedTime,isRegularFile,isDirectory", LinkOption.NOFOLLOW_LINKS)
            val regular = attrs["isRegularFile"] as? Boolean == true
            val directory = attrs["isDirectory"] as? Boolean == true
            val size = (attrs["size"] as? Number)?.toLong() ?: 0L
            val mtime = (attrs["lastModifiedTime"] as? java.nio.file.attribute.FileTime)?.toInstant()
            FileStat(
                dev = (attrs["dev"] as? Number)?.toLong() ?: 0L,
                ino = (attrs["ino"] as? Number)?.toLong() ?: 0L,
                size = size,
                mode = ((attrs["mode"] as? Number)?.toInt() ?: 0) and 0x1ff,
                nlink = (attrs["nlink"] as? Number)?.toLong() ?: 1L,
                mtimeSec = mtime?.epochSecond ?: 0L,
                mtimeNsec = mtime?.nano?.toLong() ?: 0L,
                regular = regular,
                directory = directory,
                diskBytes = if (regular) size else 0L,
            )
        }.getOrNull()
    }

    internal fun statFromPosix(st: android.system.StructStat): FileStat {
        val regular = OsConstants.S_ISREG(st.st_mode)
        val directory = OsConstants.S_ISDIR(st.st_mode)
        return FileStat(
            dev = st.st_dev,
            ino = st.st_ino,
            size = st.st_size,
            mode = st.st_mode and 0x1ff,
            nlink = st.st_nlink,
            mtimeSec = st.st_mtim.tv_sec,
            mtimeNsec = st.st_mtim.tv_nsec,
            regular = regular,
            directory = directory,
            diskBytes = if (regular) StorageScan.diskBytes(st) else 0L,
        )
    }

    /**
     * Deduplicates eligible files across [prefixDirs] (each a compatdata/<id> directory containing `pfx/`).
     * [commit] runs each atomic rename under the caller's session lock and returns false to abort cleanly.
     */
    fun deduplicate(
        prefixDirs: List<File>,
        cancelled: () -> Boolean = { false },
        commit: (() -> Unit) -> Boolean = { it(); true },
        onProgress: (Int) -> Unit = {},
    ): Result {
        val uniquePrefixes = LinkedHashMap<String, File>()
        for (dir in prefixDirs) {
            val st = statOf(dir) ?: continue
            if (!st.directory) continue
            val key = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            uniquePrefixes.putIfAbsent(key, dir)
        }
        if (uniquePrefixes.size < 2) return Result(0, 0L, uniquePrefixes.size)

        val candidates = ArrayList<Candidate>()
        for ((prefixKey, prefix) in uniquePrefixes) {
            if (cancelled()) throw InterruptedIOException("cancelled")
            collectPrefix(prefixKey, prefix, candidates, cancelled)
        }

        val groups = candidates.groupBy { GroupKey(it.stat.dev, it.stat.size, it.stat.mode) }
            .values
            .filter { group ->
                group.mapTo(HashSet()) { it.prefix }.size >= 2 &&
                    group.mapTo(HashSet()) { it.inode }.size >= 2
            }
        if (groups.isEmpty()) {
            onProgress(100)
            return Result(0, 0L, uniquePrefixes.size)
        }

        val inodesToHash = LinkedHashMap<Inode, Candidate>()
        for (group in groups) {
            for (c in group) inodesToHash.putIfAbsent(c.inode, c)
        }
        val totalBytes = inodesToHash.values.sumOf { it.stat.size }.coerceAtLeast(1L)
        var hashedBytes = 0L
        var lastPct = -1
        fun report(pct: Int) {
            val clamped = pct.coerceIn(0, 100)
            if (clamped != lastPct) {
                lastPct = clamped
                onProgress(clamped)
            }
        }
        report(0)

        val hashes = HashMap<Inode, String>(inodesToHash.size)
        val buf = ByteArray(1 shl 16)
        var filesFailed = 0
        for ((inode, rep) in inodesToHash) {
            if (cancelled()) throw InterruptedIOException("cancelled")
            val digest = hashFile(rep.file, buf, cancelled) { read ->
                hashedBytes += read
                report((hashedBytes * 90 / totalBytes).toInt())
            }
            if (digest != null) hashes[inode] = digest else filesFailed++
        }

        var filesLinked = 0
        var bytesReclaimed = 0L
        val remainingLinks = HashMap<Inode, Long>()
        var seq = 0L
        val totalGroups = groups.size.coerceAtLeast(1)

        groups.forEachIndexed { index, group ->
            if (cancelled()) throw InterruptedIOException("cancelled")
            val byHash = group.mapNotNull { c -> hashes[c.inode]?.let { it to c } }.groupBy({ it.first }, { it.second })
            for ((_, matches) in byHash) {
                if (matches.mapTo(HashSet()) { it.prefix }.size < 2 ||
                    matches.mapTo(HashSet()) { it.inode }.size < 2
                ) continue
                val ordered = matches.sortedWith(compareByDescending<Candidate> { it.stat.nlink }.thenBy { it.file.path })
                var canonical = ordered.first()
                var canonicalLinks = canonical.stat.nlink
                var canonicalPrefixes = matches.filter { it.inode == canonical.inode }.mapTo(HashSet()) { it.prefix }
                for (dup in ordered.drop(1)) {
                    if (cancelled()) throw InterruptedIOException("cancelled")
                    if (dup.inode == canonical.inode || dup.prefix in canonicalPrefixes) continue
                    if (canonicalLinks >= maxLinksPerInode) {
                        canonical = dup
                        canonicalLinks = dup.stat.nlink
                        canonicalPrefixes = matches.filter { it.inode == canonical.inode }.mapTo(HashSet()) { it.prefix }
                        continue
                    }
                    val canonNow = statOf(canonical.file)
                    if (canonNow == null || !canonical.unchanged(canonNow)) break
                    val dupNow = statOf(dup.file)
                    if (dupNow == null || !dup.unchanged(dupNow)) continue

                    val parent = dup.file.parentFile ?: continue
                    val staged = File(parent, "$TEMP_PREFIX${seq++}$TEMP_SUFFIX")
                    try {
                        staged.delete()
                        Files.createLink(staged.toPath(), canonical.file.toPath())
                    } catch (e: Exception) {
                        staged.delete()
                        if (isTooManyLinks(e)) {
                            canonical = dup
                            canonicalLinks = dup.stat.nlink
                            canonicalPrefixes = matches.filter { it.inode == canonical.inode }.mapTo(HashSet()) { it.prefix }
                        } else {
                            filesFailed++
                            Log.w(TAG, "skipping ${dup.file}: ${e.message}")
                        }
                        continue
                    }
                    try {
                        val ok = commit {
                            val canonCheck = statOf(canonical.file)
                            val dupCheck = statOf(dup.file)
                            if (canonCheck == null || !canonical.unchanged(canonCheck) ||
                                dupCheck == null || !dup.unchanged(dupCheck)
                            ) throw ChangedFileException()
                            Files.move(staged.toPath(), dup.file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                        }
                        if (!ok) throw InterruptedIOException("cancelled")
                        filesLinked++
                        canonicalLinks++
                        canonicalPrefixes.add(dup.prefix)
                        val left = (remainingLinks[dup.inode] ?: dup.stat.nlink) - 1L
                        remainingLinks[dup.inode] = left
                        if (left <= 0L) bytesReclaimed += dup.stat.diskBytes
                    } catch (_: ChangedFileException) {
                        Log.i(TAG, "skipped changed file during dedup: ${dup.file}")
                    } catch (e: InterruptedIOException) {
                        throw e
                    } catch (e: Exception) {
                        filesFailed++
                        Log.w(TAG, "could not replace ${dup.file}: ${e.message}")
                    } finally {
                        if (staged.exists()) staged.delete()
                    }
                }
            }
            report(90 + ((index + 1) * 10 / totalGroups))
        }
        report(100)
        return Result(filesLinked, bytesReclaimed, uniquePrefixes.size, filesFailed)
    }

    private fun isTooManyLinks(error: Throwable): Boolean {
        var cur: Throwable? = error
        while (cur != null) {
            if (cur is ErrnoException && cur.errno == OsConstants.EMLINK) return true
            if (cur.message?.contains("Too many links", ignoreCase = true) == true) return true
            cur = cur.cause
        }
        return false
    }

    private fun collectPrefix(prefixKey: String, prefixDir: File, out: MutableList<Candidate>, cancelled: () -> Boolean) {
        val pfx = File(prefixDir, "pfx")
        if (statOf(pfx)?.directory != true) return
        val driveC = findChildDir(pfx, "drive_c") ?: return
        val windows = findChildDir(driveC, "windows") ?: return
        val children = windows.listFiles() ?: return
        for (child in children.sortedBy { it.name }) {
            if (cancelled()) throw InterruptedIOException("cancelled")
            if (statOf(child)?.directory != true) continue
            val lower = child.name.lowercase(Locale.ROOT)
            when {
                lower == "fonts" -> scanDir(prefixKey, child, out, FONT_EXTS, recursive = false, systemFilter = false, depth = 0, cancelled = cancelled)
                lower in SYSTEM_DIRS -> {
                    scanDir(prefixKey, child, out, SYSTEM_EXTS, recursive = false, systemFilter = true, depth = 0, cancelled = cancelled)
                    findChildDir(child, "gecko")?.let { gecko ->
                        scanDir(prefixKey, gecko, out, RUNTIME_EXTS, recursive = true, systemFilter = false, depth = 0, cancelled = cancelled)
                    }
                }
                lower in RUNTIME_DIRS -> scanDir(prefixKey, child, out, RUNTIME_EXTS, recursive = true, systemFilter = false, depth = 0, cancelled = cancelled)
            }
        }
    }

    private fun findChildDir(parent: File, wantedLower: String): File? =
        parent.listFiles()?.firstOrNull { it.name.lowercase(Locale.ROOT) == wantedLower && statOf(it)?.directory == true }

    private fun scanDir(
        prefixKey: String,
        dir: File,
        out: MutableList<Candidate>,
        extensions: Set<String>,
        recursive: Boolean,
        systemFilter: Boolean,
        depth: Int,
        cancelled: () -> Boolean,
    ) {
        if (depth > MAX_DEPTH) return
        val entries = dir.listFiles() ?: return
        for (entry in entries.sortedBy { it.name }) {
            if (cancelled()) throw InterruptedIOException("cancelled")
            val name = entry.name
            val st = statOf(entry) ?: continue
            if (st.regular && name.startsWith(TEMP_PREFIX) && name.endsWith(TEMP_SUFFIX)) {
                entry.delete()
                continue
            }
            if (st.directory) {
                if (recursive && name.lowercase(Locale.ROOT) !in SKIP_SUBDIRS) {
                    scanDir(prefixKey, entry, out, extensions, recursive = true, systemFilter = false, depth = depth + 1, cancelled = cancelled)
                }
                continue
            }
            if (!st.regular || st.size < MIN_FILE_BYTES) continue
            if (!eligibleFileName(name, extensions, systemFilter)) continue
            out += Candidate(prefixKey, entry, st)
        }
    }

    internal fun eligibleFileName(name: String, extensions: Set<String>, systemFilter: Boolean): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        if (FOREIGN_ARCH_MARKER in lower) return false
        val ext = lower.substringAfterLast('.', "")
        if (ext !in extensions) return false
        if (systemFilter) {
            if (lower in DENIED_SYSTEM_NAMES) return false
            if (lower.startsWith(DENIED_SYSTEM_PREFIX)) return false
        }
        return true
    }

    private fun hashFile(file: File, buf: ByteArray, cancelled: () -> Boolean, onRead: (Int) -> Unit): String? = try {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            while (true) {
                if (cancelled()) throw InterruptedIOException("cancelled")
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) {
                    md.update(buf, 0, n)
                    onRead(n)
                }
            }
        }
        val bytes = md.digest()
        val hex = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xff
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0f]
        }
        String(hex)
    } catch (e: InterruptedIOException) {
        throw e
    } catch (e: IOException) {
        Log.w(TAG, "could not hash $file: ${e.message}")
        null
    }
}
