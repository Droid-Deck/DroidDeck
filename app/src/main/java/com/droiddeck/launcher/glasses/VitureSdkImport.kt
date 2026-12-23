package com.droiddeck.launcher.glasses

import android.content.Context
import java.io.Closeable
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID
import java.util.function.BooleanSupplier
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

internal object VitureSdkImport {
    internal data class Limits(
        val archiveBytes: Long = 128L * 1024 * 1024,
        val expandedBytes: Long = 256L * 1024 * 1024,
        val libraryBytes: Long = 64L * 1024 * 1024,
        val entries: Int = 4096,
        val elfMetadataBytes: Long = 32L * 1024 * 1024,
    )

    private val libraries = listOf("libglasses.so", "libcarina_vio.so", "libcloud_protocol.so")
    const val USB_LIBRARY = "libusb-1.0.so"
    private const val HEADER = "include/viture_version.h"
    private val notices = listOf("LICENSE", "NOTICE")
    private val requiredFiles = libraries + notices + "viture_version.h"
    private val paths = (libraries + USB_LIBRARY).associateBy { "android/arm64-v8a/$it" } +
        (HEADER to "viture_version.h")
    private val installLock = Any()
    private val activeStages = mutableSetOf<File>()
    private val activatedRoots = mutableSetOf<File>()
    private val stageName = Regex("stage-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    fun prepare(context: Context, input: InputStream): Prepared = prepare(root(context), input)

    internal fun prepare(root: File, input: InputStream, limits: Limits = Limits()): Prepared {
        val stage = synchronized(installLock) {
            if (!root.isDirectory && !root.mkdirs()) throw IOException("Could not create SDK storage.")
            File(root.canonicalFile, "stage-${UUID.randomUUID()}").also {
                if (!it.mkdir()) throw IOException("Could not create SDK staging folder.")
                activeStages.add(it)
            }
        }
        try {
            val archive = File(stage, "archive.zip")
            LimitedInputStream(input, limits.archiveBytes).use { source ->
                archive.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        checkInterrupted()
                        val size = source.read(buffer)
                        if (size < 0) break
                        output.write(buffer, 0, size)
                    }
                }
            }
            val archiveEntries = ZipFile(archive).use { zip ->
                if (zip.size() > limits.entries) invalid("The SDK archive contains too many files.")
                zip.entries().asSequence().map { it.name }.toList()
            }
            if (archiveEntries.toSet().size != archiveEntries.size) invalid("The SDK archive contains duplicate files.")
            val prefix = archiveEntries.singleOrNull { it == HEADER || it.endsWith("/$HEADER") }
                ?.removeSuffix(HEADER) ?: invalid("Select one complete VITURE Android SDK ZIP with a version header.")
            val noticeDirs = listOf(prefix, "${prefix}android/")
            val noticeDir = noticeDirs.singleOrNull { dir -> notices.any { dir + it in archiveEntries } }
                ?: invalid("The SDK must contain one set of LICENSE and NOTICE files.")
            val noticePaths = notices.associateBy { noticeDir + it }
            val found = mutableSetOf<String>()
            val seen = mutableSetOf<String>()
            var expanded = 0L
            var entries = 0
            ZipInputStream(archive.inputStream()).use { zip ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    checkInterrupted()
                    val entry = zip.nextEntry ?: break
                    if (++entries > limits.entries) invalid("The SDK archive contains too many files.")
                    val name = entry.name
                    if (!safePath(name)) invalid("The SDK archive contains an unsafe path.")
                    if (!seen.add(name)) invalid("The SDK archive contains duplicate files.")
                    val expected = paths.keys.singleOrNull { name == it || name.endsWith("/$it") }
                    if (expected != null && name != prefix + expected) invalid("SDK files must belong to one SDK folder.")
                    val outputName = expected?.let(paths::getValue) ?: noticePaths[name]
                    if (outputName != null && !found.add(outputName)) invalid("The SDK archive contains duplicate SDK files.")
                    val limit = if (outputName in libraries || outputName == USB_LIBRARY) limits.libraryBytes
                        else if (outputName != null) 1024L * 1024 else limits.expandedBytes
                    var size = 0L
                    val output = outputName?.let { File(stage, it).outputStream() }
                    try {
                        while (true) {
                            checkInterrupted()
                            val count = zip.read(buffer)
                            if (count < 0) break
                            size += count
                            expanded += count
                            if (size > limit || expanded > limits.expandedBytes) invalid("The SDK archive is too large.")
                            output?.write(buffer, 0, count)
                        }
                        output?.fd?.sync()
                    } finally { output?.close() }
                    zip.closeEntry()
                }
            }
            if (seen != archiveEntries.toSet()) invalid("The SDK archive directory is inconsistent.")
            if (!archive.delete()) throw IOException("Could not clear the staged SDK archive.")
            if (!found.containsAll(requiredFiles)) invalid("Select the complete VITURE Android SDK ZIP with ARM64 libraries, headers, LICENSE and NOTICE.")
            val version = version(File(stage, "viture_version.h").readText())
            if (!version.startsWith("2.4.")) invalid("This app supports VITURE Android SDK 2.4.x.")
            if (!File(stage, "LICENSE").readText().contains("VITURE") || File(stage, "NOTICE").length() == 0L)
                invalid("The SDK license or notices are missing.")
            val dependencies = libraries.flatMap { Elf.validate(File(stage, it), limits.elfMetadataBytes) }
            if (USB_LIBRARY in dependencies) {
                if (USB_LIBRARY !in found) invalid("This SDK requires the Android ARM64 $USB_LIBRARY library.")
                Elf.validate(File(stage, USB_LIBRARY), limits.elfMetadataBytes)
            } else if (found.remove(USB_LIBRARY) && !File(stage, USB_LIBRARY).delete()) {
                throw IOException("Could not remove the unused USB library.")
            }
            val manifest = Properties().apply {
                setProperty("version", version)
                for (name in found) setProperty(name, digest(File(stage, name)))
            }
            File(stage, "manifest.properties").outputStream().use { output ->
                manifest.store(output, null)
                output.fd.sync()
            }
            return Prepared(root, stage, version, found.filter { it.endsWith(".so") }.sumOf { File(stage, it).length() })
        } catch (error: Throwable) {
            synchronized(installLock) {
                activeStages.remove(stage)
                deleteStage(stage)
            }
            throw error
        }
    }

    // The RGB diagnostic has its own process and may load current during an import or removal.
    private fun <T> withInstallLock(root: File, action: () -> T): T = synchronized(installLock) {
        val path = root.canonicalFile
        RandomAccessFile(File(path.parentFile, path.name + ".lock"), "rw").use { lock ->
            lock.channel.lock().use { action() }
        }
    }

    fun loadForDiagnostic(context: Context, allowed: BooleanSupplier): Boolean =
        loadForDiagnostic(root(context), allowed) { VitureSdk.loadImported(it, allowed) }

    internal fun loadForDiagnostic(root: File, allowed: BooleanSupplier = BooleanSupplier { true },
        activate: (File) -> Boolean): Boolean = withInstallLock(root) {
        val current = File(root, "current")
        val pending = File(root, "activation.pending")
        // Recovery belongs to the app process, which knows which staging directories are in use.
        (Files.notExists(pending.toPath()) || activationCommitted(current, pending)) &&
            validInstall(current) && allowed.asBoolean && activate(current)
    }

    fun hasSavedSdk(context: Context): Boolean = hasSavedSdk(root(context))

    private fun hasSavedSdk(root: File): Boolean = withInstallLock(root) {
        recover(root)
        File(root, "current").exists()
    }

    fun remove(context: Context, allowed: () -> Boolean) = remove(root(context), allowed)

    internal fun remove(root: File, allowed: () -> Boolean = { true }) = withInstallLock(root) {
        check(allowed()) { "SDK removal authorization expired" }
        // Recovery must never promote a backup after the user removes the SDK.
        for (name in listOf("previous", "activation.pending", "current")) {
            val path = File(root, name)
            deleteStage(path)
            if (!Files.notExists(path.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("Could not remove the saved VITURE SDK.")
            }
        }
        activatedRoots.remove(root.canonicalFile)
        Unit
    }

    fun installedDirectory(context: Context): File? = installedDirectory(root(context))

    internal fun installedDirectory(root: File): File? = withInstallLock(root) {
        recover(root)
        val current = File(root, "current")
        if (validInstall(current)) current else null
    }

    private fun activationCommitted(current: File, pending: File): Boolean =
        File(current, "activation.committed").isFile || runCatching {
            pending.isFile && pending.length() == 1L && pending.inputStream().use { it.read() == 0 }
        }.getOrDefault(false)

    private fun recover(root: File) {
        val current = File(root, "current")
        val backup = File(root, "previous")
        val pending = File(root, "activation.pending")
        val committed = activationCommitted(current, pending)
        val activated = root.canonicalFile in activatedRoots || committed
        if (activated) {
            activatedRoots.add(root.canonicalFile)
            finishActivation(root, committed)
        } else if (pending.exists()) {
            if (current.exists() && !current.deleteRecursively()) throw IOException("Could not discard the interrupted SDK import.")
            if (!pending.delete()) throw IOException("Could not clear the interrupted SDK import.")
        }
        if (!activated && !current.exists() && backup.exists() && (!backup.isDirectory || !backup.renameTo(current)))
            throw IOException("Could not recover the previous SDK.")
        root.canonicalFile.listFiles()?.filter { stageName.matches(it.name) && it !in activeStages }
            ?.forEach(::deleteStage)
    }

    private fun finishActivation(root: File, committed: Boolean = false): Boolean {
        val pending = File(root, "activation.pending")
        val receipt = File(root, "current/activation.committed")
        if (pending.exists()) {
            val marked = committed || runCatching {
                pending.outputStream().use { output -> output.write(0); output.fd.sync() }
            }.isSuccess
            // Keep a fallback receipt with this SDK so it cannot commit a later replacement.
            if (!pending.delete()) return marked || runCatching { receipt.createNewFile() }.getOrDefault(false)
        }
        activatedRoots.remove(root.canonicalFile)
        receipt.delete()
        File(root, "previous").deleteRecursively()
        return true
    }

    private fun deleteStage(directory: File) {
        try {
            Files.walkFileTree(directory.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(directory: Path, error: IOException?): FileVisitResult {
                    if (error != null) throw error
                    Files.delete(directory)
                    return FileVisitResult.CONTINUE
                }
            })
        } catch (_: IOException) {
        }
    }

    private fun validInstall(directory: File): Boolean = runCatching {
        val record = File(directory, "manifest.properties")
        if (!record.isFile || record.length() > 8192) return false
        val manifest = Properties().apply { record.inputStream().use { load(it) } }
        val files = if (manifest.containsKey(USB_LIBRARY)) requiredFiles + USB_LIBRARY else requiredFiles
        manifest.getProperty("version")?.matches(Regex("2\\.4\\.\\d+")) == true && files.all { name ->
            val file = File(directory, name)
            file.isFile && file.length() in 1..(64L * 1024 * 1024) && manifest.getProperty(name) == digest(file)
        }
    }.getOrDefault(false)

    internal class Prepared internal constructor(
        private val root: File,
        val directory: File,
        val version: String,
        val libraryBytes: Long,
    ) : Closeable {
        private var consumed = false
        var persisted = false
            private set

        fun install(activate: (File) -> Boolean): File = withInstallLock(root) {
            check(!consumed) { "This SDK import has already been used." }
            checkInterrupted()
            if (!validInstall(directory)) invalid("The prepared SDK files have changed. Select the archive again.")
            recover(root)
            val current = File(root, "current")
            val backup = File(root, "previous")
            val pending = File(root, "activation.pending")
            if (pending.exists()) throw IOException("Could not finish the previous SDK import.")
            val canonicalRoot = root.canonicalFile
            if (backup.exists() && !backup.deleteRecursively()) throw IOException("Could not clear the previous SDK backup.")
            if (current.exists() && !current.renameTo(backup)) throw IOException("Could not preserve the installed SDK.")
            var promoted = false
            try {
                pending.outputStream().use { output -> output.write(1); output.fd.sync() }
                if (!directory.renameTo(current)) throw IOException("Could not install the SDK.")
                promoted = true
                activeStages.remove(directory)
                if (!activate(current)) throw IOException("This SDK could not be loaded on this device.")
            } catch (error: Throwable) {
                if (promoted) consumed = true
                try { recover(root) } catch (recovery: Throwable) { error.addSuppressed(recovery) }
                throw error
            }
            consumed = true
            activatedRoots.add(canonicalRoot)
            persisted = finishActivation(root)
            current
        }

        override fun close() = synchronized(installLock) {
            if (!consumed) {
                consumed = true
                activeStages.remove(directory)
                deleteStage(directory)
            }
            Unit
        }
    }

    private fun root(context: Context) = File(context.applicationContext.noBackupFilesDir, "viture-sdk")

    private fun safePath(name: String): Boolean = name.isNotEmpty() && name.length <= 1024 &&
        !name.startsWith('/') && !name.contains('\\') && !name.contains(':') && !name.contains('\u0000') &&
        name.trimEnd('/').split('/').none { it.isEmpty() || it == "." || it == ".." }

    private fun version(header: String): String = listOf("MAJOR", "MINOR", "PATCH").joinToString(".") { part ->
        val matches = Regex("(?m)^\\s*#define\\s+VITURE_VERSION_$part\\s+(\\d+)\\s*$").findAll(header).toList()
        if (matches.size != 1) invalid("The SDK version header is invalid.")
        matches.single().groupValues[1].toIntOrNull()?.toString() ?: invalid("The SDK version is invalid.")
    }

    private fun digest(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                checkInterrupted()
                val size = input.read(buffer)
                if (size < 0) break
                hash.update(buffer, 0, size)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("SDK import cancelled.")
    }

    private fun invalid(message: String): Nothing = throw IOException(message)

    private class LimitedInputStream(input: InputStream, private val limit: Long) : FilterInputStream(input) {
        private var total = 0L
        override fun read(): Int = `in`.read().also { if (it >= 0) count(1) }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            `in`.read(buffer, offset, length).also { if (it > 0) count(it) }
        private fun count(size: Int) {
            total += size
            if (total > limit) invalid("The SDK archive is too large.")
        }
    }

    internal object Elf {
        private data class Section(val type: Int, val offset: Long, val size: Long, val link: Int, val stride: Long)
        private val requiredSymbols = mapOf(
            "libglasses.so" to setOf(
                "GetVersionString",
                "xr_device_provider_create",
                "xr_device_provider_initialize",
                "xr_device_provider_start",
                "xr_device_provider_stop",
                "xr_device_provider_shutdown",
                "xr_device_provider_destroy",
                "xr_device_provider_get_device_type",
                "xr_device_provider_is_product_id_valid",
                "xr_device_provider_is_product_support_native_dof",
                "xr_device_provider_is_product_support_imu_frequency",
                "xr_device_provider_get_market_name",
                "xr_device_provider_register_state_callback",
                "xr_device_provider_register_imu_pose_callback",
                "xr_device_provider_open_imu",
                "xr_device_provider_close_imu",
                "xr_device_provider_register_callbacks_carina",
                "xr_device_provider_set_dof_type_carina",
                "xr_device_provider_get_gl_pose_carina",
                "xr_device_provider_set_film_mode",
                "xr_device_provider_get_display_mode",
                "xr_device_provider_set_display_mode",
                "xr_device_provider_get_brightness_level",
                "xr_device_provider_set_brightness_level",
                "xr_device_provider_get_volume_level",
                "xr_device_provider_set_volume_level",
                "xr_device_provider_get_glasses_version",
                "xr_device_provider_get_sn_hash",
                "xr_device_provider_native_get_mode",
                "xr_device_provider_native_set_mode",
                "xr_device_provider_native_get_dof",
                "xr_device_provider_native_set_dof",
                "xr_device_provider_native_get_display_mode",
                "xr_device_provider_native_set_display_mode",
                "xr_camera_provider_is_valid_camera",
                "xr_camera_provider_create",
                "xr_camera_provider_start",
                "xr_camera_provider_stop",
                "xr_camera_provider_destroy",
                "xr_camera_provider_is_streaming",
            ),
            USB_LIBRARY to setOf("libusb_init", "libusb_exit"),
            "libcarina_vio.so" to setOf("carina_init", "carina_start", "carina_stop", "carina_vio_get_gl_pose"),
        )

        fun validate(file: File, metadataLimit: Long = 32L * 1024 * 1024) = RandomAccessFile(file, "r").use { input ->
            var metadataBytes = 0L
            fun consumeMetadata(size: Long) {
                checkInterrupted()
                if (size < 0 || size > metadataLimit - metadataBytes) invalid("${file.name} has excessive ELF metadata.")
                metadataBytes += size
            }
            fun read(offset: Long, size: Int): ByteBuffer {
                checkInterrupted()
                if (offset < 0 || size < 0 || offset > input.length() - size) invalid("${file.name} is truncated.")
                val data = ByteArray(size)
                input.seek(offset)
                input.readFully(data)
                return ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            }
            val header = read(0, 64)
            if (header.getInt(0) != 0x464c457f || header.get(4).toInt() != 2 || header.get(5).toInt() != 1 ||
                header.get(6).toInt() != 1 || header.getShort(16).toInt() != 3 || header.getShort(18).toInt() != 183 ||
                header.getInt(20) != 1 || header.getShort(52).toInt() != 64)
                invalid("${file.name} is not an Android ARM64 shared library.")
            val programOffset = header.getLong(32)
            val programStride = header.getShort(54).toInt() and 0xffff
            val programCount = header.getShort(56).toInt() and 0xffff
            if (programStride != 56 || programCount !in 1..256) invalid("${file.name} has invalid program headers.")
            var loadable = false
            var dynamicOffset = -1L
            var dynamicSize = 0L
            repeat(programCount) { index ->
                val program = read(programOffset + index.toLong() * programStride, programStride)
                val type = program.getInt(0)
                if (type == 1 || type == 2) {
                    val offset = program.getLong(8)
                    val size = program.getLong(32)
                    if (offset < 0 || size < 0 || offset > input.length() - size || program.getLong(40) < size)
                        invalid("${file.name} has invalid program segments.")
                    if (type == 1) loadable = true
                    else {
                        if (dynamicOffset >= 0 || size < 16 || size % 16 != 0L)
                            invalid("${file.name} has an invalid dynamic segment.")
                        dynamicOffset = offset
                        dynamicSize = size
                    }
                }
            }
            if (!loadable) invalid("${file.name} has no loadable code.")
            if (dynamicOffset < 0) invalid("${file.name} has no dynamic segment.")
            val sectionOffset = header.getLong(40)
            val sectionStride = header.getShort(58).toInt() and 0xffff
            val sectionCount = header.getShort(60).toInt() and 0xffff
            if (sectionStride != 64 || sectionCount !in 1..4096) invalid("${file.name} has invalid section headers.")
            val sections = List(sectionCount) { index ->
                val section = read(sectionOffset + index.toLong() * sectionStride, sectionStride)
                Section(section.getInt(4), section.getLong(24), section.getLong(32), section.getInt(40), section.getLong(56))
            }
            fun bytes(section: Section): ByteBuffer {
                if (section.size !in 1..(8L * 1024 * 1024)) invalid("${file.name} has an invalid symbol table.")
                consumeMetadata(section.size)
                return read(section.offset, section.size.toInt())
            }
            fun strings(section: Section): ByteBuffer {
                val linked = sections.getOrNull(section.link) ?: invalid("${file.name} has invalid symbol strings.")
                if (linked.type != 3) invalid("${file.name} has invalid symbol strings.")
                return bytes(linked)
            }
            fun string(table: ByteBuffer, offset: Int): String {
                checkInterrupted()
                if (offset !in 0 until table.limit()) invalid("${file.name} has an invalid symbol name.")
                var end = offset
                while (end < table.limit() && table.get(end).toInt() != 0 && end - offset <= 4096) end++
                if (end == table.limit() || end - offset > 4096) invalid("${file.name} has an invalid symbol name.")
                consumeMetadata((end - offset).toLong())
                return String(table.array(), offset, end - offset, Charsets.UTF_8)
            }
            val required = requiredSymbols[file.name].orEmpty().toMutableSet()
            var hasSymbols = false
            for (section in sections.filter { it.type == 11 }) {
                if (section.stride != 24L || section.size % 24 != 0L) invalid("${file.name} has invalid exported symbols.")
                val symbols = bytes(section)
                val names = strings(section)
                for (offset in 0 until symbols.limit() step 24) {
                    checkInterrupted()
                    val info = symbols.get(offset + 4).toInt() and 0xff
                    val visibility = symbols.get(offset + 5).toInt() and 3
                    if (symbols.getShort(offset + 6).toInt() != 0 && info shr 4 in 1..2 &&
                        (info and 15) == 2 && visibility in listOf(0, 3)) {
                        hasSymbols = true
                        required.remove(string(names, symbols.getInt(offset)))
                    }
                }
            }
            if (!hasSymbols || required.isNotEmpty()) invalid("${file.name} does not provide the required VITURE SDK functions.")
            val dependencies = mutableSetOf<String>()
            var soname: String? = null
            for (section in sections.filter { it.type == 6 }) {
                if (section.offset != dynamicOffset || section.size != dynamicSize || section.stride != 16L) invalid("${file.name} has invalid dynamic metadata.")
                val dynamic = bytes(section)
                val names = strings(section)
                for (offset in 0 until dynamic.limit() step 16) {
                    val tag = dynamic.getLong(offset)
                    if (tag == 0L) break
                    if (tag != 1L && tag != 14L) continue
                    val index = dynamic.getLong(offset + 8)
                    if (index !in 0..Int.MAX_VALUE.toLong()) invalid("${file.name} has an invalid library name.")
                    val name = string(names, index.toInt())
                    if (tag == 14L) soname = name else dependencies.add(name)
                }
            }
            if (soname != file.name) invalid("${file.name} has an unexpected library identity.")
            dependencies
        }
    }
}
