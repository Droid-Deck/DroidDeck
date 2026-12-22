package com.droiddeck.launcher.stores

import java.io.File
import java.io.FileInputStream

object StoreExe {
    private val SKIP = listOf("redist", "unins", "setup", "crash", "report", "helper", "dotnet", "vcredist", "directx", "eac", "easyanticheat", "battleye", "launcher", "updater", "config", "installer", "autorun")
    private val SKIP_DIRS = setOf("installer_resources", "redist", "_commonredist", "support")

    fun pick(folder: File, hint: String?, title: String): String {
        val hinted = hint?.takeIf { it.isNotBlank() }?.replace('\\', '/')?.trimStart('/')?.let { File(folder, it) }
        if (hinted != null && hinted.isFile) return relative(folder, hinted)
        val candidates = ArrayList<File>()
        collect(folder, candidates, 0)
        if (candidates.isEmpty()) return ""
        val key = title.lowercase().replace(Regex("[^a-z0-9]"), "")
        val best = candidates.firstOrNull { f ->
            val n = f.nameWithoutExtension.lowercase().replace(Regex("[^a-z0-9]"), "")
            n.isNotEmpty() && (n == key || (key.length >= 4 && key.startsWith(n)) || (n.length >= 4 && n.startsWith(key)))
        } ?: candidates.sortedWith(compareBy<File> { depth(folder, it) }.thenByDescending { it.length() }).first()
        return relative(folder, best)
    }

    private val SHARED_OBJECT = Regex("""\.so(\.|$)""")

    /** The x86 Linux program of a native build: an ELF executable, not a shared library or a helper. */
    fun pickLinux(folder: File, hint: String?, title: String): String {
        val hinted = hint?.takeIf { it.isNotBlank() }?.replace('\\', '/')?.trimStart('/')?.let { File(folder, it) }
        if (hinted != null && linuxCandidate(hinted) && inside(folder, hinted)) return relative(folder, hinted)
        val candidates = ArrayList<File>()
        collectLinux(folder, candidates, 0)
        if (candidates.isEmpty()) return ""
        val key = title.lowercase().replace(Regex("[^a-z0-9]"), "")
        fun name(f: File) = f.nameWithoutExtension.lowercase().replace(Regex("[^a-z0-9]"), "")
        val exact = candidates.filter { name(it).let { n -> n.isNotEmpty() && n == key } }
        val matches = exact.ifEmpty {
            candidates.filter { f ->
                val n = name(f)
                n.length >= 4 && key.length >= 4 && (key.startsWith(n) || n.startsWith(key))
            }
        }
        val best = matches.ifEmpty { candidates }
            .sortedWith(compareBy<File> { depth(folder, it) }.thenByDescending { is64(it) }.thenByDescending { it.length() }).first()
        return relative(folder, best)
    }

    /** Whether [f], with any links resolved, is inside [root]: a link out of the game folder is never the program. */
    internal fun inside(root: File, f: File): Boolean = runCatching {
        val base = root.canonicalPath
        f.canonicalPath.let { it == base || it.startsWith(base + File.separator) }
    }.getOrDefault(false)

    private fun is64(file: File): Boolean = runCatching { FileInputStream(file).use { it.skip(4); it.read() == 2 } }.getOrDefault(false)

    /** Whole words of a Linux file name that mark a helper rather than the game (so "Peace" is not "eac"). */
    private val LINUX_HELPER_WORDS = setOf(
        "redist", "uninstall", "uninstaller", "unins000", "setup", "installer", "crash", "crashreporter", "crashhandler",
        "unitycrashhandler32", "unitycrashhandler64", "crashpad", "report", "reporter", "helper", "updater", "launcher",
        "config", "dotnet", "vcredist", "directx", "eac", "easyanticheat", "battleye", "sandbox", "steamerrorreporter",
    )
    private val WORD_SPLIT = Regex("[^a-z0-9]+")

    private fun linuxHelper(lower: String): Boolean = lower.split(WORD_SPLIT).any { it in LINUX_HELPER_WORDS }

    private fun linuxCandidate(f: File): Boolean {
        if (!f.isFile || f.name.startsWith(".")) return false
        val lower = f.name.lowercase()
        return !SHARED_OBJECT.containsMatchIn(lower) && !linuxHelper(lower) && isX86Elf(f)
    }

    /**
     * An x86 or x86-64 ELF program, which FEX runs: class 1 or 2 matching the machine, a complete header and program
     * header table, type EXEC or DYN (a position-independent executable, static or not), and an entry point inside the
     * file data of an executable loadable segment. A shared library has no entry point and is not one.
     */
    internal fun isX86Elf(file: File): Boolean = runCatching {
        java.io.RandomAccessFile(file, "r").use { raf ->
            val head = ByteArray(64)
            val read = raf.read(head)
            if (read < 52) return@use false
            if (head[0] != 0x7F.toByte() || head[1] != 'E'.code.toByte() || head[2] != 'L'.code.toByte() || head[3] != 'F'.code.toByte()) return@use false
            if (head[5].toInt() != 1) return@use false
            val elfClass = head[4].toInt()
            if (elfClass != 1 && elfClass != 2) return@use false
            val wide = elfClass == 2
            val b = java.nio.ByteBuffer.wrap(head).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val type = b.getShort(16).toInt() and 0xFFFF
            val machine = b.getShort(18).toInt() and 0xFFFF
            if (machine != (if (wide) 0x3E else 0x03)) return@use false
            if ((type != 2 && type != 3) || read < (if (wide) 64 else 52)) return@use false
            val entry = if (wide) b.getLong(24) else (b.getInt(24).toLong() and 0xFFFFFFFFL)
            if (entry == 0L) return@use false
            val phoff = if (wide) b.getLong(32) else (b.getInt(28).toLong() and 0xFFFFFFFFL)
            val phentsize = b.getShort(if (wide) 54 else 42).toInt() and 0xFFFF
            val phnum = b.getShort(if (wide) 56 else 44).toInt() and 0xFFFF
            if (phentsize != (if (wide) 56 else 32) || phnum == 0 || phnum > 256) return@use false
            val table = ByteArray(phentsize * phnum)
            raf.seek(phoff)
            if (raf.read(table) < table.size) return@use false
            val t = java.nio.ByteBuffer.wrap(table).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val size = raf.length()
            (0 until phnum).any { i ->
                val at = i * phentsize
                if (t.getInt(at) != 1) return@any false
                val flags = if (wide) t.getInt(at + 4) else t.getInt(at + 24)
                if (flags and 1 == 0) return@any false
                val offset = if (wide) t.getLong(at + 8) else (t.getInt(at + 4).toLong() and 0xFFFFFFFFL)
                val vaddr = if (wide) t.getLong(at + 16) else (t.getInt(at + 8).toLong() and 0xFFFFFFFFL)
                val filesz = if (wide) t.getLong(at + 32) else (t.getInt(at + 16).toLong() and 0xFFFFFFFFL)
                val into = entry - vaddr
                into in 0 until filesz && offset + into < size
            }
        }
    }.getOrDefault(false)

    private fun collectLinux(dir: File, out: MutableList<File>, depth: Int, root: File = dir) {
        if (depth > 4) return
        val files = dir.listFiles() ?: return
        for (f in files) if (linuxCandidate(f) && inside(root, f)) out.add(f)
        for (f in files) if (f.isDirectory && !f.name.startsWith(".") && f.name.lowercase() !in SKIP_DIRS) collectLinux(f, out, depth + 1, root)
    }

    private fun collect(dir: File, out: MutableList<File>, depth: Int) {
        if (depth > 4) return
        val files = dir.listFiles() ?: return
        for (f in files) {
            if (f.isFile && f.name.endsWith(".exe", ignoreCase = true)) {
                val lower = f.name.lowercase()
                if (SKIP.none { lower.contains(it) }) out.add(f)
            }
        }
        for (f in files) if (f.isDirectory && !f.name.startsWith(".") && f.name.lowercase() !in SKIP_DIRS) collect(f, out, depth + 1)
    }

    private fun depth(root: File, f: File): Int = relative(root, f).count { it == '/' }

    fun relative(root: File, f: File): String =
        f.absolutePath.removePrefix(root.absolutePath).trimStart('/').replace('\\', '/')
}
