package com.droiddeck.launcher.ports

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.runtime.GuestCommand
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.stores.steam.SteamClient
import com.droiddeck.launcher.stores.steam.SteamLibraryFolders
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal object PortRedistDlls {
    private const val TAG = "PortRedistDlls"
    private const val MSITOOLS_DIR = "/usr/local/lib/droiddeck-msitools"
    private const val MACHINE_I386 = 0x014c
    private const val MACHINE_AMD64 = 0x8664
    private const val MAX_STUB_SCAN = 4096
    private const val MAX_CAB_DEPTH = 3

    private val BIT32 = Regex("""(?i)\b(32-bit|x86|win32)\b""")
    private val BIT64 = Regex("""(?i)\b(64-bit|x64|win64)\b""")
    private val WINE_MARKERS = listOf(
        "Wine builtin DLL".toByteArray(Charsets.US_ASCII),
        "Wine placeholder DLL".toByteArray(Charsets.US_ASCII),
    )
    private val GAME_REDIST_SUBDIRS = listOf("DirectX10", "_CommonRedist/DirectX", "redist", "Redist")

    fun supplyMissing(
        context: Context,
        need: PortCatalog.DataNeed?,
        source: File,
        target: File,
        cancelled: AtomicBoolean = AtomicBoolean(false),
    ): List<String> {
        if (need == null || !target.isDirectory || cancelled.get()) return emptyList()
        if (missingDllNames(need, target).isEmpty()) return emptyList()

        val root = LinuxRuntime.rootDir(context)
        val winComponentsRoot = File(root, "opt/droiddeck/wincomponents")
        val prefixDirs = mutableListOf<File>()
        val redistDirs = mutableListOf<File>()

        for (base in listOf(source, target)) {
            if (!base.isDirectory) continue
            for (sub in GAME_REDIST_SUBDIRS) {
                File(base, sub).takeIf { it.isDirectory }?.let(redistDirs::add)
            }
        }

        val libraries = runCatching { SteamClient.libraries(context) }.getOrNull().orEmpty()
        val sourceCanonical = canonicalPath(source)
        val installed = runCatching { SteamLibraryFolders.installed(libraries) }.getOrNull().orEmpty()
        val matchedApp = installed.entries.firstOrNull { (_, app) ->
            val dir = app.installDir ?: return@firstOrNull false
            val folder = canonicalPath(File(app.library.host, "steamapps/common/$dir"))
            sourceCanonical == folder || sourceCanonical.startsWith("$folder/")
        }
        val appId = matchedApp?.key
        for (lib in libraries) {
            if (appId != null) {
                File(lib.host, "steamapps/compatdata/$appId/pfx").takeIf { it.isDirectory }?.let(prefixDirs::add)
            }
            File(lib.host, "steamapps/common/Steamworks Shared/_CommonRedist/DirectX")
                .takeIf { it.isDirectory }?.let(redistDirs::add)
        }
        if (appId != null) {
            File(root, "root/.local/share/Steam/steamapps/compatdata/$appId/pfx")
                .takeIf { it.isDirectory }?.let(prefixDirs::add)
        }

        val supplied = supplyMissing(
            need = need,
            source = source,
            target = target,
            winComponentsRoot = winComponentsRoot.takeIf { it.isDirectory },
            prefixDirs = prefixDirs.distinctBy(::canonicalPath),
            redistDirs = redistDirs.distinctBy(::canonicalPath),
            extractFromCab = { cab, dllName, outDir ->
                extractWithCabextract(context, root, cab, dllName, outDir, cancelled)
            },
            cancelled = cancelled,
        )
        if (supplied.isNotEmpty()) {
            Log.i(TAG, "supplied ${supplied.size} redist DLL(s) into ${target.path}: ${supplied.joinToString()}")
        }
        return supplied
    }

    internal fun supplyMissing(
        need: PortCatalog.DataNeed,
        source: File,
        target: File,
        winComponentsRoot: File?,
        prefixDirs: List<File>,
        redistDirs: List<File>,
        extractFromCab: (cab: File, dllName: String, outDir: File) -> File?,
        cancelled: AtomicBoolean = AtomicBoolean(false),
    ): List<String> {
        val missing = missingDllNames(need, target)
        if (missing.isEmpty()) return emptyList()

        val prefer32 = want32Bit(need, source, target) ?: return emptyList()
        val supplied = mutableListOf<String>()
        val cabs = lazy { collectCabs(redistDirs) }

        for (dllName in missing) {
            if (cancelled.get()) break
            val found = findCaseInsensitive(source, dllName)?.takeIf { isNativeDll(it, prefer32) }
                ?: findInWinComponents(winComponentsRoot, dllName, prefer32)
                ?: findInPrefixes(prefixDirs, dllName, prefer32)
            if (found != null) {
                copyAtomically(found, File(target, dllName))
                supplied += dllName
                continue
            }
            val candidateCabs = rankCabs(cabs.value, dllName, prefer32)
            if (candidateCabs.isEmpty()) continue
            val scratch = Files.createTempDirectory("dd-port-cab-").toFile()
            try {
                for (cab in candidateCabs) {
                    if (cancelled.get()) break
                    val extracted = runCatching { extractFromCab(cab, dllName, scratch) }.getOrNull()
                    if (extracted != null && isNativeDll(extracted, prefer32)) {
                        copyAtomically(extracted, File(target, dllName))
                        supplied += dllName
                        break
                    }
                }
            } finally {
                scratch.deleteRecursively()
            }
        }
        return supplied
    }

    private fun namedIn(need: PortCatalog.DataNeed): List<String> =
        PortCatalog.spanNamesIn(need.label + "\n" + need.instructions)

    internal fun missingDllNames(need: PortCatalog.DataNeed, target: File): List<String> {
        val existing = target.listFiles().orEmpty()
            .filter { it.isFile && it.length() > 0 }
            .map { it.name.lowercase() }
            .toSet()
        return namedIn(need).filter { name ->
            name.endsWith(".dll", ignoreCase = true) &&
                '/' !in name && '\\' !in name && ".." !in name &&
                name.lowercase() !in existing
        }
    }

    internal fun want32Bit(need: PortCatalog.DataNeed, source: File, target: File): Boolean? {
        val namedMachines = namedIn(need)
            .filter { it.endsWith(".exe", ignoreCase = true) }
            .mapNotNull { name -> findCaseInsensitive(target, name) ?: findCaseInsensitive(source, name) }
            .mapNotNull(::peMachine)
            .filter { it == MACHINE_I386 || it == MACHINE_AMD64 }
            .distinct()
        if (namedMachines.size == 1) return namedMachines.single() == MACHINE_I386
        if (namedMachines.size > 1) return null
        val text = need.text
        val has32 = BIT32.containsMatchIn(text)
        val has64 = BIT64.containsMatchIn(text)
        if (has32 && !has64) return true
        if (has64 && !has32) return false
        for (dir in listOf(target, source)) {
            val machines = dir.listFiles().orEmpty()
                .filter { it.isFile && it.name.endsWith(".exe", ignoreCase = true) }
                .mapNotNull(::peMachine)
                .filter { it == MACHINE_I386 || it == MACHINE_AMD64 }
                .distinct()
            if (machines.size == 1) return machines.single() == MACHINE_I386
            if (machines.size > 1) return null
        }
        return null
    }

    internal fun isNativeDll(file: File, want32Bit: Boolean): Boolean {
        if (!file.isFile || file.length() < 64) return false
        val expected = if (want32Bit) MACHINE_I386 else MACHINE_AMD64
        val machine = peMachine(file) ?: return false
        if (machine != expected) return false
        return !isWineBuiltin(file)
    }

    internal fun peMachine(file: File): Int? = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            if (len < 0x40) return null
            val dos = ByteArray(0x40)
            raf.readFully(dos)
            if (dos[0] != 'M'.code.toByte() || dos[1] != 'Z'.code.toByte()) return null
            val peOffset = readLeInt(dos, 0x3c).toLong()
            if (peOffset < 0x40 || peOffset + 6 > len) return null
            raf.seek(peOffset)
            val sig = ByteArray(6)
            raf.readFully(sig)
            if (sig[0] != 'P'.code.toByte() || sig[1] != 'E'.code.toByte() || sig[2] != 0.toByte() || sig[3] != 0.toByte()) return null
            (sig[4].toInt() and 0xff) or ((sig[5].toInt() and 0xff) shl 8)
        }
    }.getOrNull()

    private fun isWineBuiltin(file: File): Boolean = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length().coerceAtMost(MAX_STUB_SCAN.toLong()).toInt()
            if (len < 64) return false
            val head = ByteArray(len)
            raf.readFully(head)
            WINE_MARKERS.any { marker -> containsBytes(head, marker) }
        }
    }.getOrDefault(false)

    private fun findInWinComponents(root: File?, dllName: String, want32Bit: Boolean): File? {
        if (root == null || !root.isDirectory) return null
        val subdir = if (want32Bit) "syswow64" else "system32"
        val dirs = root.listFiles().orEmpty()
            .filter { it.isDirectory && !it.name.startsWith(".") }
            .sortedBy { it.name }
        for (component in dirs) {
            val hit = findCaseInsensitive(File(component, subdir), dllName)
            if (hit != null && isNativeDll(hit, want32Bit)) return hit
        }
        return null
    }

    private fun findInPrefixes(prefixes: List<File>, dllName: String, want32Bit: Boolean): File? {
        val subdir = if (want32Bit) "drive_c/windows/syswow64" else "drive_c/windows/system32"
        for (pfx in prefixes) {
            val hit = findCaseInsensitive(File(pfx, subdir), dllName)
            if (hit != null && isNativeDll(hit, want32Bit)) return hit
        }
        return null
    }

    internal fun rankCabs(cabs: List<File>, dllName: String, want32Bit: Boolean): List<File> {
        val stem = dllName.substringBeforeLast('.').lowercase()
        val archWant = if (want32Bit) "x86" else "x64"
        val archWrong = if (want32Bit) "x64" else "x86"
        val keywords = buildList {
            add(stem)
            if (stem.startsWith("x3daudio")) {
                add("x3daudio")
                add("xaudio")
            } else if (stem.startsWith("xaudio") || stem.startsWith("xapofx")) {
                add("xaudio")
            }
            if (stem.startsWith("xact")) add("xact")
            if (stem.startsWith("xinput")) add("xinput")
        }
        return cabs.filter { cab ->
            val lower = cab.name.lowercase()
            archWrong !in lower && (archWant in lower || ("x86" !in lower && "x64" !in lower))
        }.sortedWith(compareByDescending<File> { cab ->
            val lower = cab.name.lowercase()
            when {
                stem in lower -> 2
                keywords.any { it in lower } -> 1
                else -> 0
            }
        }.thenBy { it.name.lowercase() })
            .filter { cab ->
                val lower = cab.name.lowercase()
                keywords.any { it in lower }
            }
    }

    private fun collectCabs(roots: List<File>): List<File> {
        val out = mutableListOf<File>()
        val seen = HashSet<String>()
        fun walk(dir: File, depth: Int) {
            if (depth > MAX_CAB_DEPTH || !dir.isDirectory) return
            for (child in dir.listFiles().orEmpty()) {
                when {
                    child.isFile && child.name.endsWith(".cab", ignoreCase = true) -> {
                        if (seen.add(canonicalPath(child))) out += child
                    }
                    child.isDirectory -> walk(child, depth + 1)
                }
            }
        }
        roots.forEach { walk(it, 0) }
        return out
    }

    private fun extractWithCabextract(
        context: Context,
        linuxRoot: File,
        cab: File,
        dllName: String,
        outDir: File,
        cancelled: AtomicBoolean,
    ): File? {
        if (!LinuxRuntime.isInstalled(context)) return null
        val work = File(outDir, "cab-" + UUID.randomUUID().toString().take(8)).apply { mkdirs() }
        val cabGuest = toGuestPath(linuxRoot, cab)
        val outGuest = toGuestPath(linuxRoot, work)
        val extraBinds = buildList {
            if (cabGuest == cab.absolutePath) cab.parentFile?.absolutePath?.let(::add)
            if (outGuest == work.absolutePath) add(work.absolutePath)
        }.distinct().ifEmpty { null }
        val argv = listOf(
            "/usr/bin/env",
            "LD_LIBRARY_PATH=$MSITOOLS_DIR",
            "$MSITOOLS_DIR/cabextract",
            "-q", "-L",
            "-d", outGuest,
            "-F", dllName,
            cabGuest,
        )
        val code = GuestCommand.run(
            context, argv,
            logName = "port-redist-cab",
            extraBinds = extraBinds,
            cancelled = cancelled,
        ) {}
        if (code != 0 || cancelled.get()) return null
        return findCaseInsensitive(work, dllName)
    }

    private fun toGuestPath(linuxRoot: File, file: File): String {
        val rootPath = canonicalPath(linuxRoot).trimEnd('/') + "/"
        val filePath = canonicalPath(file)
        return if (filePath.startsWith(rootPath)) "/" + filePath.removePrefix(rootPath) else file.absolutePath
    }

    private fun copyAtomically(src: File, dest: File) {
        val dir = dest.parentFile ?: return
        if (!dir.isDirectory) dir.mkdirs()
        val part = File.createTempFile(".dd-", ".part", dir)
        try {
            Files.copy(src.toPath(), part.toPath(), StandardCopyOption.REPLACE_EXISTING)
            Files.move(part.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            part.delete()
        }
    }

    private fun findCaseInsensitive(dir: File, name: String): File? {
        if (!dir.isDirectory) return null
        val exact = File(dir, name)
        if (exact.isFile) return exact
        return dir.listFiles().orEmpty().firstOrNull { it.isFile && it.name.equals(name, ignoreCase = true) }
    }

    private fun canonicalPath(file: File): String = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

    private fun readLeInt(b: ByteArray, offset: Int): Int =
        (b[offset].toInt() and 0xff) or
            ((b[offset + 1].toInt() and 0xff) shl 8) or
            ((b[offset + 2].toInt() and 0xff) shl 16) or
            ((b[offset + 3].toInt() and 0xff) shl 24)

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }
}
