package com.droiddeck.launcher.session

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhoneFolderIdsTest {
    @get:Rule val temp = TemporaryFolder()

    private fun pair(file: File, slot: Int): Pair<Long, Long> =
        ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).let { it.getLong(slot * 16) to it.getLong(slot * 16 + 8) }

    // the slots tools/tests/test_native_hook_phone_folders.py reads the hook's with
    @Test fun slotsAreTheHooks() {
        assertEquals(listOf(20251, 134, 26386), listOf(1L, 123456L, 0x7fffffff1234L).map(PhoneFolderIds::slotOf))
    }

    @Test fun aReplacementOfAReplacementHasTheFirstNumber() {
        val file = File(temp.root, "phonefolders.ids")
        val ids = PhoneFolderIds(file)
        assertTrue(ids.put(11, 10))
        assertTrue(ids.put(12, 11))
        assertEquals(PhoneFolderIds.SLOTS * 16L + PhoneFolderIds.FILES * 32L, file.length())
        assertEquals(11L to 10L, pair(file, PhoneFolderIds.slotOf(11)))
        assertEquals(12L to 10L, pair(file, PhoneFolderIds.slotOf(12)))
        ids.close()
    }

    @Test fun inodesOfOneSlotAreBothKept() {
        val file = File(temp.root, "phonefolders.ids")
        val ids = PhoneFolderIds(file)
        val slot = PhoneFolderIds.slotOf(1)
        val other = generateSequence(2L) { it + 1 }.first { PhoneFolderIds.slotOf(it) == slot }
        ids.put(1, 500)
        ids.put(other, 600)
        assertEquals(1L to 500L, pair(file, slot))
        assertEquals(other to 600L, pair(file, (slot + 1) % PhoneFolderIds.SLOTS))
        ids.close()
    }

    private fun entry(file: File, inode: Long): List<Long> {
        val table = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        val at = PhoneFolderIds.SLOTS * 16 + PhoneFolderIds.fileSlotOf(inode) * 32
        return (0 until 4).map { table.getLong(at + it * 8) }
    }

    @Test fun anOpenedFileIsShownAsItsPlaceholder() {
        val file = File(temp.root, "phonefolders.ids")
        val ids = PhoneFolderIds(file)
        ids.put(12, 11)
        assertTrue(ids.opened(7, 100, 12))
        assertEquals(listOf(7L, 100L, 11L, 0L), entry(file, 7))
        // the number went to another file of the phone since
        assertTrue(ids.opened(7, 100, 20))
        assertEquals(listOf(7L, 100L, 20L, 0L), entry(file, 7))
        ids.close()
    }

    @Test fun aWrittenFilesNextPlaceholderIsMarkedToo() {
        val file = File(temp.root, "phonefolders.ids")
        val ids = PhoneFolderIds(file)
        assertTrue(ids.replaced(30, 31, 5))
        assertEquals(PhoneFolderIds.REPLACED, entry(file, 30)[3])
        assertEquals(0L, entry(file, 31)[0])
        assertTrue(ids.written(31, 5))
        assertTrue(ids.replaced(31, 32, 5))
        assertEquals(listOf(31L, 5L, 0L, PhoneFolderIds.WRITING), entry(file, 31))
        assertEquals(listOf(32L, 5L, 0L, PhoneFolderIds.WRITING), entry(file, 32))
        ids.close()
    }

    @Test fun aNumberIsNotGivenToTwoFiles() {
        val file = File(temp.root, "phonefolders.ids")
        val ids = PhoneFolderIds(file)
        fun shown(inode: Long) = pair(file, PhoneFolderIds.slotOf(inode)).let { (key, number) -> if (key == inode) number else inode }
        assertTrue(ids.renew(40))
        assertEquals(40L, shown(40))
        ids.opened(7, 100, 40)
        // another placeholder got the inode, and another after that
        assertTrue(ids.renew(40))
        val second = shown(40)
        assertTrue(second > 0xffff_ffL)
        assertTrue(ids.renew(40))
        assertTrue(shown(40) !in setOf(40L, second))
        assertEquals(40L, entry(file, 7)[2])
        ids.close()
    }

    @Test fun aFullTableIsRefusedAndANewSessionStartsEmpty() {
        val file = File(temp.root, "phonefolders.ids")
        val ids = PhoneFolderIds(file)
        for (i in 1L..PhoneFolderIds.SLOTS / 2) assertTrue(ids.put(i, i + 1_000_000))
        assertFalse(ids.put(999_999, 5))
        ids.close()
        PhoneFolderIds(file).close()
        assertTrue(file.readBytes().all { it == 0.toByte() })
    }
}
