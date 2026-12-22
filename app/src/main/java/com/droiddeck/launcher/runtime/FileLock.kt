package com.droiddeck.launcher.runtime

import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.File
import java.io.IOException

/** The lock (flock) that the guest's scripts take too. */
internal object FileLock {
    /** Locks [file], a folder or a file that is made when missing; null while another program has it, or when it cannot be opened. */
    internal var take: (File) -> Closeable? = ::native

    private fun native(file: File): Closeable? {
        val mode = ParcelFileDescriptor.MODE_READ_ONLY or (if (file.isDirectory) 0 else ParcelFileDescriptor.MODE_CREATE)
        val opened = try { ParcelFileDescriptor.open(file, mode) } catch (e: IOException) { return null }
        if (flock(opened.fd) == 0) return opened
        opened.close()
        return null
    }

    @JvmStatic private external fun flock(fd: Int): Int

    init {
        try { System.loadLibrary("sdnative") } catch (e: UnsatisfiedLinkError) { android.util.Log.e("FileLock", "sdnative", e) }
    }
}
