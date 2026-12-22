package com.droiddeck.launcher.session

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * What programs are told of the files of the phone folders, in a table they all map and read without a lock
 * (tools/nativeguest/hook/phonefolders.c phone_shown_ino and phone_file, gosys.c ph_shown_ino and ph_file):
 * [SLOTS] pairs of 8 bytes, a placeholder's inode number and the one it is shown with, as a placeholder that
 * replaced another keeps its number; then [FILES] entries of 4 times 8 bytes, an inode number, its device, the
 * number an opened file is shown with, and whether a placeholder's file is written ([WRITING]). Both are hashed by the inode.
 */
internal class PhoneFolderIds(file: File) {
    private val shown = HashMap<Long, Long>()
    private val slots = HashMap<Pair<Long, Long>, Int>()
    private val writing = HashSet<Pair<Long, Long>>()
    private val given = HashSet<Long>()
    private var fresh = FIRST_FRESH
    private val table: RandomAccessFile

    init {
        // a new file: programs of an earlier session may still have theirs mapped
        val part = File(file.path + ".part")
        part.delete()
        table = RandomAccessFile(part, "rw")
        try {
            table.setLength(SLOTS * 16L + FILES * 32L)
            if (!part.renameTo(file)) throw java.io.IOException("could not make $file")
        } catch (e: Exception) {
            table.close()
            throw e
        }
    }

    private fun write(at: Long, value: Long) {
        table.seek(at)
        table.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array())
    }

    private fun free(slot: Long): Boolean {
        val taken = ByteArray(8)
        table.seek(slot)
        table.readFully(taken)
        return taken.all { it == 0.toByte() }
    }

    private fun show(inode: Long, number: Long): Boolean {
        val known = inode in shown
        if (!known && shown.size >= SLOTS / 2) return false
        var slot = slotOf(inode)
        while (!free(slot * 16L)) {
            table.seek(slot * 16L)
            if (known && java.lang.Long.reverseBytes(table.readLong()) == inode) break
            slot = (slot + 1) % SLOTS
        }
        // the number first: a pair is there once its inode is
        write(slot * 16L + 8, number)
        if (!known) write(slot * 16L, inode)
        shown[inode] = number
        return true
    }

    /** Has [inode] shown as [replaced] is. False when the table is full. */
    @Synchronized
    fun put(inode: Long, replaced: Long): Boolean = show(inode, shown[replaced] ?: replaced)

    /**
     * Has the new placeholder [inode] shown with a number of its own when an earlier one had the same: a program that
     * still has that one's file open would take the two for one file. False when the table is full.
     */
    @Synchronized
    fun renew(inode: Long): Boolean {
        if (inode !in shown && inode !in given) return true
        return show(inode, fresh++)
    }

    private fun slot(key: Pair<Long, Long>, most: Int): Long? {
        slots[key]?.let { return SLOTS * 16L + it * 32L }
        if (slots.size >= most) return null
        var slot = fileSlotOf(key.first)
        while (!free(SLOTS * 16L + slot * 32L)) slot = (slot + 1) % FILES
        return (SLOTS * 16L + slot * 32L).also {
            write(it + 8, key.second)
            slots[key] = slot
        }
    }

    /** Has the file [inode] of [device] shown as its placeholder [placeholder] is. False when the table is full. */
    @Synchronized
    fun opened(inode: Long, device: Long, placeholder: Long): Boolean {
        val key = inode to device
        val known = key in slots
        val at = slot(key, FILES / 2) ?: return false
        val number = shown[placeholder] ?: placeholder
        given += number
        write(at + 16, number)
        if (!known) write(at, inode)
        return true
    }

    /** Whether [written] has room for another file. */
    @Synchronized
    fun room(): Boolean = slots.size < FILES / 4 * 3

    /** Marks the placeholder [inode] of [device]: its size is to be asked for from now on. False when the table is full. */
    @Synchronized
    fun written(inode: Long, device: Long): Boolean {
        val key = inode to device
        if (!mark(key, WRITING)) return false
        writing += key
        return true
    }

    /** Marks [old], which the placeholder [new] takes the place of: who has looked at it looks at the new one. */
    @Synchronized
    fun replaced(old: Long, new: Long, device: Long): Boolean {
        if (old to device in writing) return written(new, device)
        return mark(old to device, REPLACED)
    }

    private fun mark(key: Pair<Long, Long>, state: Long): Boolean {
        val known = key in slots
        // some room is left for the files of an open that is being answered
        val at = slot(key, FILES / 8 * 7) ?: return false
        write(at + 24, state)
        if (!known) write(at, key.first)
        return true
    }

    fun close() = table.close()

    companion object {
        const val SLOTS = 32768
        const val FILES = 524288
        const val WRITING = 1L
        const val REPLACED = 2L

        // above the inode numbers a phone's storage has, and within 32 bits for programs that know no others
        private const val FIRST_FRESH = 0xF0000000L

        fun slotOf(inode: Long): Int = ((inode * -0x61c8864680b583ebL) ushr 49).toInt()
        fun fileSlotOf(inode: Long): Int = ((inode * -0x61c8864680b583ebL) ushr 45).toInt()
    }
}
