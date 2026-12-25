package com.droiddeck.launcher.files

import android.os.Build
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import kotlin.math.abs

internal data class FileStamp(
    val key: Any?,
    val size: Long,
    val modifiedNs: Long,
    val isFile: Boolean,
    val isDirectory: Boolean,
) {
    val modifiedMs: Long get() = Math.floorDiv(modifiedNs, NS_PER_MS)

    fun settled(nowMs: Long): Boolean =
        abs(nowMs - modifiedMs) >= if (modifiedNs % NS_PER_SECOND == 0L) WHOLE_SECOND_SETTLE_MS else SETTLE_MS

    companion object {
        private const val NS_PER_MS = 1_000_000L
        private const val NS_PER_SECOND = 1_000_000_000L
        private const val SETTLE_MS = 50L
        private const val WHOLE_SECOND_SETTLE_MS = 2_000L

        fun read(file: File): FileStamp? = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) fromStat(file) else fromAttributes(file)
        } catch (_: Exception) {
            null
        }

        private fun fromStat(file: File): FileStamp {
            val stat = Os.stat(file.path)
            return FileStamp(
                key = stat.st_dev to stat.st_ino,
                size = stat.st_size,
                modifiedNs = stat.st_mtim.tv_sec * NS_PER_SECOND + stat.st_mtim.tv_nsec,
                isFile = OsConstants.S_ISREG(stat.st_mode),
                isDirectory = OsConstants.S_ISDIR(stat.st_mode),
            )
        }

        private fun fromAttributes(file: File): FileStamp {
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            return FileStamp(
                key = attrs.fileKey(),
                size = attrs.size(),
                modifiedNs = attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS),
                isFile = attrs.isRegularFile,
                isDirectory = attrs.isDirectory,
            )
        }
    }
}
