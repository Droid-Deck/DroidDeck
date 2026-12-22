package com.droiddeck.launcher.session

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The inode numbers the hook shows for placeholders that replaced another: the number of the first, so a file
 * keeps one. Read by phone_shown_ino (tools/nativeguest/hook/phonefolders.c) and gosys.c's ph_shown_ino, which
 * map [file]: [SLOTS] pairs of 8 bytes, the inode and the shown one, hashed by the inode.
 */
internal class PhoneFolderIds(file: File) {
    private val shown = HashMap<Long, Long>()
    private val table: RandomAccessFile

    init {
        // a new file: programs of an earlier session may still have theirs mapped
        val part = File(file.path + ".part")
        part.delete()
        table = RandomAccessFile(part, "rw")
        try {
            table.setLength(SLOTS * 16L)
            if (!part.renameTo(file)) throw java.io.IOException("could not make $file")
        } catch (e: Exception) {
            table.close()
            throw e
        }
    }

    /** Has [inode] shown as [replaced] is. False when the table is full. */
    @Synchronized
    fun put(inode: Long, replaced: Long): Boolean {
        if (shown.size >= SLOTS / 2) return false
        val number = shown[replaced] ?: replaced
        var slot = slotOf(inode)
        val taken = ByteArray(8)
        while (true) {
            table.seek(slot * 16L)
            table.readFully(taken)
            if (taken.all { it == 0.toByte() }) break
            slot = (slot + 1) % SLOTS
        }
        fun bytes(v: Long) = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()
        // the number first: a pair is there once its inode is
        table.seek(slot * 16L + 8)
        table.write(bytes(number))
        table.seek(slot * 16L)
        table.write(bytes(inode))
        shown[inode] = number
        return true
    }

    fun close() = table.close()

    companion object {
        const val SLOTS = 32768

        fun slotOf(inode: Long): Int = ((inode * -0x61c8864680b583ebL) ushr 49).toInt()
    }
}
