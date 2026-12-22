package com.droiddeck.launcher.session

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.util.UUID

/** File calls that android.system.Os does not have, or not on every Android this app runs on. */
internal object NativeFiles {
    private const val NOREPLACE = 1
    private const val EXCHANGE = 2

    init {
        System.loadLibrary("sdnative")
    }

    /** A kernel lease (F_SETLEASE): 0, or the error, EAGAIN while the file is open for writing anywhere. */
    @JvmStatic external fun take(fd: Int): Int

    /** Whether no one has come to open the file for writing since [take]. */
    @JvmStatic external fun kept(fd: Int): Boolean

    @JvmStatic external fun release(fd: Int)

    /** Seconds and nanoseconds of the file's modification and change times. */
    @JvmStatic external fun times(fd: Int): LongArray?

    /** Gives [to] the access and modification times of [from], to the nanosecond: 0, or the error. */
    @JvmStatic external fun copyTimes(from: Int, to: Int): Int

    /** renameat2: 0, or the error; ENOSYS where Android does not let apps call it. */
    @JvmStatic private external fun rename(from: String, to: String, flags: Int): Int

    /** Gives [from] the name [to] when nothing has it: 0, or the error, EEXIST when something does. */
    fun renameNew(from: File, to: File): Int {
        val error = rename(from.path, to.path, NOREPLACE)
        if (error != OsConstants.ENOSYS) return error
        if (runCatching { Os.lstat(to.path) }.isSuccess) return OsConstants.EEXIST
        return try {
            Os.rename(from.path, to.path)
            0
        } catch (e: ErrnoException) {
            e.errno
        }
    }

    /** Has [a] and [b] change names in one step; false when either is not there. */
    fun swap(a: File, b: File): Boolean {
        val error = rename(a.path, b.path, EXCHANGE)
        if (error == 0) return true
        if (error == OsConstants.ENOENT) return false
        if (error != OsConstants.ENOSYS) throw ErrnoException("rename", error)
        val between = File(a.parentFile, ".dd-part-" + UUID.randomUUID())
        if (!b.renameTo(between)) return false
        Os.rename(a.path, b.path)
        Os.rename(between.path, a.path)
        return true
    }

    /** Gives [part] the name [file]. True when something had it, which is then at [part]. */
    fun swapIn(part: File, file: File): Boolean {
        while (true) {
            when (val error = renameNew(part, file)) {
                0 -> return false
                OsConstants.EEXIST -> if (swap(part, file)) return true
                else -> throw ErrnoException("rename", error)
            }
        }
    }
}
