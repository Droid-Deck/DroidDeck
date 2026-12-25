package com.droiddeck.launcher.files

import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.CRC32

internal class FileFacts(val mode: String, val owner: String, val executable: Boolean) {
    companion object {
        fun read(file: File): FileFacts = try {
            val attributes = Files.readAttributes(file.toPath(), PosixFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            FileFacts(PosixFilePermissions.toString(attributes.permissions()), attributes.owner().name + ":" + attributes.group().name, file.canExecute())
        } catch (_: Exception) {
            FileFacts("", "", file.canExecute())
        }

        /** Bytes and number of files, not counting folders. */
        fun weigh(files: List<File>, cancelled: () -> Boolean): Pair<Long, Int> {
            var bytes = 0L
            var count = 0
            fun step(file: File) {
                if (cancelled()) throw CancellationException()
                if (!FileOps.isSymlink(file) && file.isDirectory) file.listFiles()?.forEach(::step) else {
                    count++
                    if (!FileOps.isSymlink(file)) bytes += file.length()
                }
            }
            files.forEach(::step)
            return bytes to count
        }

        /** All in one read, since reading is what takes the time. */
        fun checksums(file: File, cancelled: () -> Boolean = { false }): Map<String, String> {
            val crc = CRC32()
            val digests = listOf("MD5", "SHA-1", "SHA-256").associateWith { MessageDigest.getInstance(it) }
            FileInputStream(file).use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    if (cancelled()) throw CancellationException()
                    val read = input.read(buffer)
                    if (read < 0) break
                    crc.update(buffer, 0, read)
                    digests.values.forEach { it.update(buffer, 0, read) }
                }
            }
            return linkedMapOf("CRC32" to "%08x".format(crc.value)) + digests.mapValues { (_, digest) -> digest.digest().joinToString("") { "%02x".format(it) } }
        }
    }
}
